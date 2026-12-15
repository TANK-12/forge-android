package app.forge.phone;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Forge Link native client & tunnel engine (FORGE-LINK-v1, Relay task 2159).
 *
 * Plain Java 17 + standard JCA (compatible with Android API 26+ and desktop JDK
 * with zero third-party jars) so the exact same code runs inside Forge for
 * Android, Forge Wallpapers, and the laptop's JDK interop tests.
 *
 * Wire-compatible with shared/forge_link_mesh.py (Python) and
 * Forge-Rust/products/forge-link (Rust):
 * - Static EC P-256 identity keypair (never leaves the device).
 * - SIGMA-I mutual-authenticated ephemeral P-256 ECDH + ECDSA-P256-SHA256
 *   (64-byte IEEE P1363) + HKDF-SHA256 + AES-256-GCM + 64-bit replay window.
 * - Direct LAN UDP -> STUN + Cloudflare rendezvous NAT hole-punched UDP ->
 *   encrypted control-relay fallback (control/hub/updates only; game video UDP
 *   is strictly direct peer-to-peer).
 * - Deterministic per-peer loopback IP (127.42.X.Y) so multiple paired PCs keep
 *   isolated ports, WebView cookies and pinned TLS certificates.
 */
public final class ForgeLink {
  public static final String DEFAULT_RENDEZVOUS = "https://forge-link-7j4.pages.dev";
  public static final int[] GAME_TCP_PORTS = {47984, 47989, 48010};
  public static final int[] GAME_UDP_PORTS = {47998, 47999, 48000, 48002, 48010};

  static final byte[] MAGIC = {'F', 'L', '1'};
  static final byte MSG_INIT = 0x01;
  static final byte MSG_RESP = 0x02;
  static final byte MSG_DATA = 0x03;
  static final byte MSG_PUNCH = 0x04;

  static final byte CH_KEEPALIVE = 0x04;
  static final byte CH_UDP = 0x10;
  static final byte CH_TCP_OPEN = 0x20;
  static final byte CH_TCP_DATA = 0x21;
  static final byte CH_TCP_ACK = 0x22;
  static final byte CH_TCP_FIN = 0x23;
  static final byte CH_TCP_RST = 0x24;
  static final byte CH_PING = 0x30;
  static final byte CH_PONG = 0x31;

  static final int MAX_UDP_FRAG_PAYLOAD = 1410;
  static final int TCP_CHUNK_SIZE = 1080;
  static final int TCP_WINDOW_BYTES = 262_144;

  private static final SecureRandom RNG = new SecureRandom();
  private static final Set<String> ACTIVE_TUNNEL_IPS = ConcurrentHashMap.newKeySet();
  private static final Map<String, PeerTunnel> TUNNELS = new ConcurrentHashMap<>();

  private ForgeLink() {}

  /** Register/check deterministic loopback IPs belonging to active Forge Link tunnels. */
  public static boolean isTunnelAddress(String host) {
    return host != null && ACTIVE_TUNNEL_IPS.contains(host);
  }

  public static String loopbackForPeer(String peerId) {
    byte[] raw = hexDecode(peerId);
    if (raw == null || raw.length < 2) return null;
    int o3 = 1 + ((raw[0] & 0xff) % 253);
    int o4 = 1 + ((raw[1] & 0xff) % 253);
    return "127.42." + o3 + "." + o4;
  }

  public static PeerTunnel activeTunnel(String peerId) {
    return peerId == null ? null : TUNNELS.get(peerId);
  }

  public static PeerTunnel activeTunnelByLoopback(String host) {
    if (host == null) return null;
    for (PeerTunnel t : TUNNELS.values()) {
      if (host.equals(t.loopbackIp)) return t;
    }
    return null;
  }

  public static void stopAllTunnels() {
    for (PeerTunnel t : new ArrayList<>(TUNNELS.values())) {
      t.close();
    }
    TUNNELS.clear();
    ACTIVE_TUNNEL_IPS.clear();
    Link.clearTunnelHosts();
  }

  // -- encoding & P-256 crypto -------------------------------------------------

  public static String b64u(byte[] data) {
    return Base64.getUrlEncoder().withoutPadding().encodeToString(data);
  }

  public static byte[] unb64u(String text) {
    if (text == null) return new byte[0];
    String clean = text.trim();
    int pad = (4 - (clean.length() % 4)) % 4;
    StringBuilder sb = new StringBuilder(clean);
    for (int i = 0; i < pad; i++) sb.append('=');
    return Base64.getUrlDecoder().decode(sb.toString());
  }

  public static String hexEncode(byte[] b) {
    StringBuilder out = new StringBuilder(b.length * 2);
    for (byte x : b) out.append(String.format(Locale.ROOT, "%02x", x & 0xff));
    return out.toString();
  }

  public static byte[] hexDecode(String hex) {
    if (hex == null || (hex.length() & 1) != 0) return null;
    byte[] out = new byte[hex.length() / 2];
    for (int i = 0; i < out.length; i++) {
      int hi = Character.digit(hex.charAt(2 * i), 16);
      int lo = Character.digit(hex.charAt(2 * i + 1), 16);
      if (hi < 0 || lo < 0) return null;
      out[i] = (byte) ((hi << 4) | lo);
    }
    return out;
  }

  static byte[] sha256(byte[]... parts) {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      for (byte[] p : parts) md.update(p);
      return md.digest();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  static ECParameterSpec p256Spec() {
    try {
      AlgorithmParameters params = AlgorithmParameters.getInstance("EC");
      params.init(new ECGenParameterSpec("secp256r1"));
      return params.getParameterSpec(ECParameterSpec.class);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  static KeyPair generateP256() {
    try {
      KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
      kpg.initialize(new ECGenParameterSpec("secp256r1"), RNG);
      return kpg.generateKeyPair();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  static byte[] toUnsigned32(BigInteger v) {
    byte[] src = v.toByteArray();
    byte[] dst = new byte[32];
    if (src.length == 32) return src;
    if (src.length > 32) {
      System.arraycopy(src, src.length - 32, dst, 0, 32);
    } else {
      System.arraycopy(src, 0, dst, 32 - src.length, src.length);
    }
    return dst;
  }

  static byte[] pubToRaw(PublicKey pub) {
    ECPoint w = ((ECPublicKey) pub).getW();
    byte[] out = new byte[65];
    out[0] = 0x04;
    System.arraycopy(toUnsigned32(w.getAffineX()), 0, out, 1, 32);
    System.arraycopy(toUnsigned32(w.getAffineY()), 0, out, 33, 32);
    return out;
  }

  static PublicKey pubFromRaw(byte[] raw) throws Exception {
    if (raw == null || raw.length != 65 || raw[0] != 0x04) {
      throw new IllegalArgumentException("Expected 65-byte uncompressed P-256 public key");
    }
    BigInteger x = new BigInteger(1, Arrays.copyOfRange(raw, 1, 33));
    BigInteger y = new BigInteger(1, Arrays.copyOfRange(raw, 33, 65));
    ECPublicKeySpec spec = new ECPublicKeySpec(new ECPoint(x, y), p256Spec());
    return KeyFactory.getInstance("EC").generatePublic(spec);
  }

  static byte[] derToFixed64(byte[] der) {
    if (der.length < 8 || der[0] != 0x30) throw new IllegalArgumentException("bad DER sig");
    int idx = 2;
    if ((der[1] & 0x80) != 0) idx = 2 + (der[1] & 0x7f);
    if (der[idx] != 0x02) throw new IllegalArgumentException("bad DER r");
    int rLen = der[idx + 1] & 0xff;
    byte[] rBytes = Arrays.copyOfRange(der, idx + 2, idx + 2 + rLen);
    idx += 2 + rLen;
    if (der[idx] != 0x02) throw new IllegalArgumentException("bad DER s");
    int sLen = der[idx + 1] & 0xff;
    byte[] sBytes = Arrays.copyOfRange(der, idx + 2, idx + 2 + sLen);
    byte[] out = new byte[64];
    System.arraycopy(toUnsigned32(new BigInteger(1, rBytes)), 0, out, 0, 32);
    System.arraycopy(toUnsigned32(new BigInteger(1, sBytes)), 0, out, 32, 32);
    return out;
  }

  static byte[] fixed64ToDer(byte[] fixed) {
    byte[] r = new BigInteger(1, Arrays.copyOfRange(fixed, 0, 32)).toByteArray();
    byte[] s = new BigInteger(1, Arrays.copyOfRange(fixed, 32, 64)).toByteArray();
    int total = 2 + r.length + 2 + s.length;
    ByteArrayOutputStream out = new ByteArrayOutputStream(total + 2);
    out.write(0x30);
    out.write(total);
    out.write(0x02);
    out.write(r.length);
    out.write(r, 0, r.length);
    out.write(0x02);
    out.write(s.length);
    out.write(s, 0, s.length);
    return out.toByteArray();
  }

  static byte[] ecdsaSignFixed(PrivateKey priv, byte[] msg) {
    try {
      Signature sig = Signature.getInstance("SHA256withECDSA");
      sig.initSign(priv, RNG);
      sig.update(msg);
      return derToFixed64(sig.sign());
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  static boolean ecdsaVerifyFixed(PublicKey pub, byte[] sig64, byte[] msg) {
    if (sig64 == null || sig64.length != 64) return false;
    try {
      Signature sig = Signature.getInstance("SHA256withECDSA");
      sig.initVerify(pub);
      sig.update(msg);
      return sig.verify(fixed64ToDer(sig64));
    } catch (Exception e) {
      return false;
    }
  }

  static byte[] ecdh(PrivateKey priv, PublicKey pub) throws Exception {
    KeyAgreement ka = KeyAgreement.getInstance("ECDH");
    ka.init(priv);
    ka.doPhase(pub, true);
    return ka.generateSecret();
  }

  static byte[] hmacSha256(byte[] key, byte[]... parts) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(key, "HmacSHA256"));
      for (byte[] p : parts) mac.update(p);
      return mac.doFinal();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  static byte[] hkdfSha256(byte[] salt, byte[] ikm, byte[] info) {
    byte[] prk = hmacSha256(salt, ikm);
    return hmacSha256(prk, info, new byte[] {0x01});
  }

  static byte[] aesGcmEncrypt(byte[] key32, byte[] nonce12, byte[] aad, byte[] pt) throws Exception {
    Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
    c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key32, "AES"), new GCMParameterSpec(128, nonce12));
    if (aad != null) c.updateAAD(aad);
    return c.doFinal(pt);
  }

  static byte[] aesGcmDecrypt(byte[] key32, byte[] nonce12, byte[] aad, byte[] ct) throws Exception {
    Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
    c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key32, "AES"), new GCMParameterSpec(128, nonce12));
    if (aad != null) c.updateAAD(aad);
    return c.doFinal(ct);
  }

  // -- Identity ----------------------------------------------------------------

  public static final class Identity {
    public final PrivateKey priv;
    public final PublicKey pub;
    public final byte[] pubRaw;
    public final String pubB64;
    public final byte[] peerIdBytes;
    public final String peerId;
    public final String privPkcs8B64;

    private Identity(PrivateKey priv, PublicKey pub) {
      this.priv = priv;
      this.pub = pub;
      this.pubRaw = pubToRaw(pub);
      this.pubB64 = b64u(pubRaw);
      this.peerIdBytes = Arrays.copyOf(sha256(pubRaw), 16);
      this.peerId = hexEncode(peerIdBytes);
      this.privPkcs8B64 = b64u(priv.getEncoded());
    }

    public static Identity generate() {
      KeyPair kp = generateP256();
      return new Identity(kp.getPrivate(), kp.getPublic());
    }

    public static Identity load(String privPkcs8B64, String pubB64) throws Exception {
      KeyFactory kf = KeyFactory.getInstance("EC");
      PrivateKey priv = kf.generatePrivate(new PKCS8EncodedKeySpec(unb64u(privPkcs8B64)));
      PublicKey pub = pubFromRaw(unb64u(pubB64));
      return new Identity(priv, pub);
    }
  }

  // -- Replay window & Session -------------------------------------------------

  static final class ReplayWindow {
    private long highest = -1;
    private long bitmap = 0;

    synchronized boolean accept(long counter) {
      if (counter < 0) return false;
      if (counter > highest) {
        long shift = counter - highest;
        bitmap = shift >= 64 ? 1L : ((bitmap << shift) | 1L);
        highest = counter;
        return true;
      }
      long delta = highest - counter;
      if (delta >= 64) return false;
      long bit = 1L << delta;
      if ((bitmap & bit) != 0) return false;
      bitmap |= bit;
      return true;
    }
  }

  static final class Session {
    final String peerId;
    final int localSid;
    final int remoteSid;
    final boolean isInitiator;
    final byte[] sendKey;
    final byte[] recvKey;
    final AtomicLong sendCounter = new AtomicLong(0);
    final ReplayWindow replay = new ReplayWindow();

    Session(String peerId, int localSid, int remoteSid, boolean isInitiator,
        byte[] sendKey, byte[] recvKey) {
      this.peerId = peerId;
      this.localSid = localSid;
      this.remoteSid = remoteSid;
      this.isInitiator = isInitiator;
      this.sendKey = sendKey;
      this.recvKey = recvKey;
    }

    byte[] encryptFrame(byte[] plaintext) throws Exception {
      long ctr = sendCounter.getAndIncrement();
      ByteBuffer hdr = ByteBuffer.allocate(16);
      hdr.put(MAGIC).put(MSG_DATA).putInt(remoteSid).putLong(ctr);
      byte[] header = hdr.array();
      ByteBuffer nb = ByteBuffer.allocate(12);
      nb.putInt(isInitiator ? 1 : 2).putLong(ctr);
      byte[] ct = aesGcmEncrypt(sendKey, nb.array(), header, plaintext);
      byte[] out = new byte[16 + ct.length];
      System.arraycopy(header, 0, out, 0, 16);
      System.arraycopy(ct, 0, out, 16, ct.length);
      return out;
    }

    byte[] decryptFrame(byte[] pkt) {
      if (pkt == null || pkt.length < 32) return null;
      if (pkt[0] != 'F' || pkt[1] != 'L' || pkt[2] != '1' || pkt[3] != MSG_DATA) return null;
      ByteBuffer bb = ByteBuffer.wrap(pkt, 4, 12);
      int dstSid = bb.getInt();
      long ctr = bb.getLong();
      if (dstSid != localSid) return null;
      ByteBuffer nb = ByteBuffer.allocate(12);
      nb.putInt(isInitiator ? 2 : 1).putLong(ctr);
      try {
        byte[] pt = aesGcmDecrypt(recvKey, nb.array(),
            Arrays.copyOfRange(pkt, 0, 16), Arrays.copyOfRange(pkt, 16, pkt.length));
        if (!replay.accept(ctr)) return null;
        return pt;
      } catch (Exception e) {
        return null;
      }
    }
  }

  static final class PendingInit {
    final String peerId;
    final int localSid;
    final PrivateKey ephPriv;
    final byte[] header113;

    PendingInit(String peerId, int localSid, PrivateKey ephPriv, byte[] header113) {
      this.peerId = peerId;
      this.localSid = localSid;
      this.ephPriv = ephPriv;
      this.header113 = header113;
    }
  }

  static Object[] buildHandshakeInit(Identity ident, String targetPeerId) {
    KeyPair eph = generateP256();
    byte[] ephPubRaw = pubToRaw(eph.getPublic());
    int localSid = RNG.nextInt(0x7ffffffe) + 1;
    long tsMs = System.currentTimeMillis();
    byte[] targetBytes = hexDecode(targetPeerId);
    if (targetBytes == null || targetBytes.length != 16) {
      throw new IllegalArgumentException("Invalid target peer_id");
    }
    ByteBuffer hdr = ByteBuffer.allocate(113);
    hdr.put(MAGIC).put(MSG_INIT).putInt(localSid).put(ident.peerIdBytes)
        .put(targetBytes).putLong(tsMs).put(ephPubRaw);
    byte[] header113 = hdr.array();
    byte[] signMsg = new byte[9 + 113];
    System.arraycopy("FL1-INIT\0".getBytes(StandardCharsets.US_ASCII), 0, signMsg, 0, 9);
    System.arraycopy(header113, 0, signMsg, 9, 113);
    byte[] sig = ecdsaSignFixed(ident.priv, signMsg);
    byte[] pkt = new byte[177];
    System.arraycopy(header113, 0, pkt, 0, 113);
    System.arraycopy(sig, 0, pkt, 113, 64);
    return new Object[] {pkt, new PendingInit(targetPeerId, localSid, eph.getPrivate(), header113)};
  }

  static Session processHandshakeResp(PendingInit pending, byte[] pkt, String peerPubB64) {
    if (pkt == null || pkt.length != 157) return null;
    if (pkt[0] != 'F' || pkt[1] != 'L' || pkt[2] != '1' || pkt[3] != MSG_RESP) return null;
    ByteBuffer bb = ByteBuffer.wrap(pkt, 4, 8);
    int remoteSid = bb.getInt();
    int recvSid = bb.getInt();
    if (remoteSid == 0 || recvSid != pending.localSid) return null;
    byte[] ephPubRRaw = Arrays.copyOfRange(pkt, 12, 77);
    try {
      PublicKey peerStatic = pubFromRaw(unb64u(peerPubB64));
      PublicKey peerEph = pubFromRaw(ephPubRRaw);
      byte[] shared = ecdh(pending.ephPriv, peerEph);
      ByteBuffer thIn = ByteBuffer.allocate(113 + 73);
      thIn.put(pending.header113).putInt(remoteSid).putInt(recvSid).put(ephPubRRaw);
      byte[] th = sha256(thIn.array());
      byte[] kI2r = hkdfSha256(th, shared, "forge-link-v1-i2r".getBytes(StandardCharsets.US_ASCII));
      byte[] kR2i = hkdfSha256(th, shared, "forge-link-v1-r2i".getBytes(StandardCharsets.US_ASCII));
      byte[] kCfm = hkdfSha256(th, shared, "forge-link-v1-cfm".getBytes(StandardCharsets.US_ASCII));
      byte[] sigR = aesGcmDecrypt(kCfm, new byte[12],
          Arrays.copyOfRange(pkt, 0, 77), Arrays.copyOfRange(pkt, 77, 157));
      byte[] verifyMsg = new byte[9 + 32];
      System.arraycopy("FL1-RESP\0".getBytes(StandardCharsets.US_ASCII), 0, verifyMsg, 0, 9);
      System.arraycopy(th, 0, verifyMsg, 9, 32);
      if (!ecdsaVerifyFixed(peerStatic, sigR, verifyMsg)) return null;
      return new Session(pending.peerId, pending.localSid, remoteSid, true, kI2r, kR2i);
    } catch (Exception e) {
      return null;
    }
  }

  static byte[] buildPunch(String fromPeerId, String toPeerId) {
    ByteBuffer bb = ByteBuffer.allocate(40);
    bb.put(MAGIC).put(MSG_PUNCH).put(hexDecode(fromPeerId)).put(hexDecode(toPeerId));
    byte[] n = new byte[4];
    RNG.nextBytes(n);
    bb.put(n);
    return bb.array();
  }

  // -- STUN RFC 5389 -----------------------------------------------------------

  static String parseStunXorMapped(byte[] buf, int len, byte[] expectedTxId) {
    if (buf == null || len < 20 || expectedTxId == null || expectedTxId.length != 12) return null;
    int cookie = 0x2112A442;
    ByteBuffer rb = ByteBuffer.wrap(buf, 0, len);
    int mtype = rb.getShort() & 0xffff;
    int mlen = rb.getShort() & 0xffff;
    int mcookie = rb.getInt();
    byte[] rtx = new byte[12];
    rb.get(rtx);
    if (mtype != 0x0101 || mcookie != cookie || !Arrays.equals(expectedTxId, rtx)) return null;
    int pos = 20;
    int end = Math.min(len, 20 + mlen);
    while (pos + 4 <= end) {
      int atype = ((buf[pos] & 0xff) << 8) | (buf[pos + 1] & 0xff);
      int alen = ((buf[pos + 2] & 0xff) << 8) | (buf[pos + 3] & 0xff);
      int voff = pos + 4;
      pos += 4 + ((alen + 3) & ~3);
      if (atype == 0x0020 && alen >= 8 && voff + 8 <= end && buf[voff + 1] == 0x01) {
        int xport = (((buf[voff + 2] & 0xff) << 8) | (buf[voff + 3] & 0xff)) ^ (cookie >>> 16);
        int xip = ByteBuffer.wrap(buf, voff + 4, 4).getInt() ^ cookie;
        return ((xip >>> 24) & 0xff) + "." + ((xip >>> 16) & 0xff) + "."
            + ((xip >>> 8) & 0xff) + "." + (xip & 0xff) + ":" + xport;
      }
    }
    return null;
  }

  static List<String> localLanEndpoints(int port) {
    List<String> out = new ArrayList<>();
    if (port <= 0) return out;
    try {
      java.util.Enumeration<NetworkInterface> nics = NetworkInterface.getNetworkInterfaces();
      while (nics != null && nics.hasMoreElements()) {
        NetworkInterface nic = nics.nextElement();
        if (!nic.isUp() || nic.isLoopback()) continue;
        java.util.Enumeration<InetAddress> addrs = nic.getInetAddresses();
        while (addrs.hasMoreElements()) {
          InetAddress a = addrs.nextElement();
          if (!(a instanceof Inet4Address) || a.isLoopbackAddress() || a.isLinkLocalAddress()) continue;
          byte[] raw = a.getAddress();
          int b0 = raw[0] & 0xff, b1 = raw[1] & 0xff;
          if (b0 == 100 && b1 >= 64 && b1 <= 127) continue; // skip CGNAT / Tailscale
          if (b0 == 10 || (b0 == 172 && b1 >= 16 && b1 <= 31) || (b0 == 192 && b1 == 168)) {
            String ep = a.getHostAddress() + ":" + port;
            if (!out.contains(ep) && out.size() < 6) out.add(ep);
          }
        }
      }
    } catch (Exception ignored) {
      // best effort
    }
    return out;
  }

  static int extractIntField(String json, String key) {
    if (json == null || key == null) return 0;
    Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(\\d+)").matcher(json);
    if (!m.find()) return 0;
    try {
      return Integer.parseInt(m.group(1));
    } catch (NumberFormatException e) {
      return 0;
    }
  }

  // -- Signed Rendezvous Client (matches sites/link/functions/v1/[[path]].js) --

  static String canonicalJson(Object val) {
    if (val == null) return "null";
    if (val instanceof String) return Link.quote((String) val);
    if (val instanceof Number || val instanceof Boolean) return String.valueOf(val);
    if (val instanceof List<?>) {
      StringBuilder sb = new StringBuilder("[");
      List<?> list = (List<?>) val;
      for (int i = 0; i < list.size(); i++) {
        if (i > 0) sb.append(',');
        sb.append(canonicalJson(list.get(i)));
      }
      return sb.append(']').toString();
    }
    if (val instanceof Map<?, ?>) {
      TreeMap<String, Object> sorted = new TreeMap<>();
      for (Map.Entry<?, ?> e : ((Map<?, ?>) val).entrySet()) {
        sorted.put(String.valueOf(e.getKey()), e.getValue());
      }
      StringBuilder sb = new StringBuilder("{");
      boolean first = true;
      for (Map.Entry<String, Object> e : sorted.entrySet()) {
        if (!first) sb.append(',');
        first = false;
        sb.append(Link.quote(e.getKey())).append(':').append(canonicalJson(e.getValue()));
      }
      return sb.append('}').toString();
    }
    return Link.quote(String.valueOf(val));
  }

  static String rendezvousPost(Identity ident, String baseUrl, String path, Map<String, Object> fields) {
    if (baseUrl == null || baseUrl.isEmpty()) return "";
    long ts = System.currentTimeMillis() / 1000L;
    Map<String, Object> payload = new TreeMap<>(fields);
    payload.put("peer_id", ident.peerId);
    payload.put("pubkey", ident.pubB64);
    payload.put("ts", ts);
    String phash = hexEncode(sha256(canonicalJson(payload).getBytes(StandardCharsets.UTF_8)));
    String msg = "v1\n" + path + "\n" + ident.peerId + "\n" + ts + "\n" + phash;
    payload.put("sig", b64u(ecdsaSignFixed(ident.priv, msg.getBytes(StandardCharsets.UTF_8))));
    String body = canonicalJson(payload);
    HttpURLConnection c = null;
    try {
      URL u = new URL(baseUrl.replaceAll("/+$", "") + "/v1/" + path);
      c = (HttpURLConnection) u.openConnection();
      c.setRequestMethod("POST");
      c.setConnectTimeout(6000);
      c.setReadTimeout(8000);
      c.setRequestProperty("Content-Type", "application/json");
      c.setRequestProperty("User-Agent", "ForgeLink-Android/1");
      c.setDoOutput(true);
      try (OutputStream out = c.getOutputStream()) {
        out.write(body.getBytes(StandardCharsets.UTF_8));
      }
      int status = c.getResponseCode();
      InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
      return in == null ? "" : Link.read(in);
    } catch (IOException e) {
      return "";
    } finally {
      if (c != null) c.disconnect();
    }
  }

  static InetSocketAddress parseEndpoint(String ep) {
    if (ep == null || ep.isEmpty()) return null;
    int colon = ep.lastIndexOf(':');
    if (colon <= 0) return null;
    String host = ep.substring(0, colon).replaceAll("^\\[|\\]$", "");
    try {
      int port = Integer.parseInt(ep.substring(colon + 1));
      if (port < 1 || port > 65535) return null;
      return new InetSocketAddress(InetAddress.getByName(host), port);
    } catch (Exception e) {
      return null;
    }
  }

  static List<String> extractStrings(String json, String arrayKey) {
    List<String> out = new ArrayList<>();
    if (json == null) return out;
    Matcher m = Pattern.compile("\"" + Pattern.quote(arrayKey) + "\"\\s*:\\s*\\[(.*?)\\]").matcher(json);
    if (!m.find()) return out;
    Matcher item = Pattern.compile("\"([^\"]+)\"").matcher(m.group(1));
    while (item.find()) out.add(item.group(1));
    return out;
  }

  static List<String> extractRelayBlobs(String json) {
    List<String> out = new ArrayList<>();
    if (json == null) return out;
    Matcher m = Pattern.compile("\"blob_b64\"\\s*:\\s*\"([A-Za-z0-9_-]+)\"").matcher(json);
    while (m.find()) out.add(m.group(1));
    return out;
  }

  static int extractMaxRelayId(String json, int current) {
    if (json == null) return current;
    int idx = json.indexOf("\"relay\"");
    if (idx < 0) return current;
    Matcher m = Pattern.compile("\"id\"\\s*:\\s*(\\d+)").matcher(json.substring(idx));
    int best = current;
    while (m.find()) {
      int v = Integer.parseInt(m.group(1));
      if (v > best) best = v;
    }
    return best;
  }

  // -- Active Peer Tunnel (UDP fast-path + Reliable TCP mux + Relay fallback) --

  public static final class PeerTunnel {
    public final Identity ident;
    public final String peerId;
    public final String peerPubB64;
    public final String rendezvousUrl;
    public final String loopbackIp;
    public final boolean allowDirect;

    private final DatagramSocket udpSock;
    private final List<InetSocketAddress> knownEndpoints = Collections.synchronizedList(new ArrayList<>());
    private volatile InetSocketAddress activeAddr;
    private volatile boolean viaRelay;
    private volatile Session session;
    private volatile PendingInit pendingInit;
    private volatile CountDownLatch connectLatch = new CountDownLatch(1);
    private volatile boolean running = true;
    private final List<byte[]> relayOutbox = Collections.synchronizedList(new ArrayList<>());
    private final Map<Integer, TcpStream> streams = new ConcurrentHashMap<>();
    private final AtomicInteger nextStreamId = new AtomicInteger(1 + RNG.nextInt(1_000_000));
    private final AtomicInteger nextFragId = new AtomicInteger(1);
    private final AtomicInteger nextPingId = new AtomicInteger(1);
    private final Map<Integer, long[]> pingWait = new ConcurrentHashMap<>();
    private final Map<Integer, CountDownLatch> pingLatches = new ConcurrentHashMap<>();
    private final List<ServerSocket> tcpServers = Collections.synchronizedList(new ArrayList<>());
    private final Map<Integer, DatagramSocket> localUdpSocks = new ConcurrentHashMap<>();
    private final Map<Long, InetSocketAddress> localUdpFlows = new ConcurrentHashMap<>();
    private final Map<String, Integer> localUdpFlowRev = new ConcurrentHashMap<>();
    private final AtomicInteger nextFlowId = new AtomicInteger(1);
    private final Map<String, FragSlot> fragBuf = new ConcurrentHashMap<>();
    private volatile int afterRelay = 0;

    static final class FragSlot {
      final long ts = System.currentTimeMillis();
      final int cnt;
      final byte[][] parts;
      int have = 0;

      FragSlot(int cnt) {
        this.cnt = cnt;
        this.parts = new byte[cnt][];
      }
    }

    static final class TcpStream {
      final int id;
      final Socket sock;
      final OutputStream out;
      final InputStream in;
      int sendNext = 0;
      volatile int sendUnacked = 0;
      int recvNext = 0;
      final Map<Integer, Seg> unacked = new ConcurrentHashMap<>();
      final Map<Integer, byte[]> ooo = new ConcurrentHashMap<>();
      volatile boolean finSent = false;
      volatile boolean finRecv = false;
      volatile int finSeq = -1;
      volatile boolean closed = false;
      final int remotePort;
      volatile boolean openAcked = false;
      volatile long openSentMs = System.currentTimeMillis();
      volatile int openTries = 0;
      volatile long finSentMs = 0L;
      volatile int finTries = 0;
      volatile boolean finAcked = false;

      TcpStream(int id, int remotePort, Socket sock) throws IOException {
        this.id = id;
        this.remotePort = remotePort;
        this.sock = sock;
        this.out = sock.getOutputStream();
        this.in = sock.getInputStream();
      }
    }

    static final class Seg {
      final byte[] data;
      volatile long sentMs;
      volatile int tries;

      Seg(byte[] data, long sentMs) {
        this.data = data;
        this.sentMs = sentMs;
      }
    }

    public PeerTunnel(Identity ident, String peerId, String peerPubB64, String rendezvousUrl,
        List<String> endpoints, boolean allowDirect) throws IOException {
      this.ident = ident;
      this.peerId = peerId;
      this.peerPubB64 = peerPubB64;
      this.rendezvousUrl = rendezvousUrl == null ? "" : rendezvousUrl;
      this.loopbackIp = loopbackForPeer(peerId);
      this.allowDirect = allowDirect;
      this.udpSock = new DatagramSocket(0);
      try {
        udpSock.setReceiveBufferSize(2 * 1024 * 1024);
        udpSock.setSendBufferSize(2 * 1024 * 1024);
      } catch (IOException ignored) {
        // best effort
      }
      if (endpoints != null) {
        for (String ep : endpoints) {
          InetSocketAddress isa = parseEndpoint(ep);
          if (isa != null) knownEndpoints.add(isa);
        }
      }
      ACTIVE_TUNNEL_IPS.add(loopbackIp);
      Link.registerTunnelHost(loopbackIp);
      TUNNELS.put(peerId, this);
      Thread rx = new Thread(this::udpRecvLoop, "fl-udp-rx-" + peerId.substring(0, 6));
      rx.setDaemon(true);
      rx.start();
      Thread maint = new Thread(this::maintenanceLoop, "fl-maint-" + peerId.substring(0, 6));
      maint.setDaemon(true);
      maint.start();
    }

    private final Set<Integer> exposedTcpPorts = ConcurrentHashMap.newKeySet();
    private volatile byte[] pendingStunTx;
    private volatile CountDownLatch pendingStunLatch;
    private volatile String pendingStunResult;
    private volatile long lastRelayActivityMs = System.currentTimeMillis();

    private String stunDiscoverViaLoop() {
      if (rendezvousUrl.startsWith("http://127.") || rendezvousUrl.startsWith("http://localhost")) {
        return "";
      }
      byte[] txId = new byte[12];
      RNG.nextBytes(txId);
      int cookie = 0x2112A442;
      ByteBuffer req = ByteBuffer.allocate(20);
      req.putShort((short) 0x0001).putShort((short) 0).putInt(cookie).put(txId);
      byte[] reqBytes = req.array();
      String[][] servers = {{"stun.cloudflare.com", "3478"}, {"stun.l.google.com", "19302"}};
      for (String[] s : servers) {
        try {
          pendingStunResult = null;
          pendingStunTx = txId;
          pendingStunLatch = new CountDownLatch(1);
          InetAddress addr = InetAddress.getByName(s[0]);
          udpSock.send(new DatagramPacket(reqBytes, reqBytes.length, addr, Integer.parseInt(s[1])));
          if (pendingStunLatch.await(1000, TimeUnit.MILLISECONDS) && pendingStunResult != null) {
            return pendingStunResult;
          }
        } catch (Exception ignored) {
          // try next STUN server
        } finally {
          pendingStunTx = null;
          pendingStunLatch = null;
        }
      }
      return "";
    }

    public String currentPath() {
      if (session == null) return "disconnected";
      return viaRelay ? "relay" : "direct";
    }

    public String connect(int timeoutMs, boolean forceRelay) throws IOException {
      if (session != null && ((!forceRelay && !viaRelay) || (forceRelay && viaRelay))) {
        return currentPath();
      }
      connectLatch = new CountDownLatch(1);
      Object[] built = buildHandshakeInit(ident, peerId);
      byte[] initPkt = (byte[]) built[0];
      pendingInit = (PendingInit) built[1];

      // 1. Try direct LAN / known endpoints first.
      if (allowDirect && !forceRelay && !knownEndpoints.isEmpty()) {
        for (InetSocketAddress ep : new ArrayList<>(knownEndpoints)) {
          try {
            udpSock.send(new DatagramPacket(initPkt, initPkt.length, ep));
          } catch (IOException ignored) {
            // continue
          }
        }
        try {
          if (connectLatch.await(Math.min(1500, timeoutMs), TimeUnit.MILLISECONDS)) {
            return "direct";
          }
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }

      // 2. Rendezvous knock + NAT hole punch.
      if (!rendezvousUrl.isEmpty()) {
        String stun = allowDirect && !forceRelay ? stunDiscoverViaLoop() : "";
        Map<String, Object> fields = new HashMap<>();
        fields.put("to_peer", peerId);
        fields.put("stun_addr", stun);
        fields.put("udp_port", udpSock.getLocalPort());
        fields.put("lan", allowDirect ? localLanEndpoints(udpSock.getLocalPort()) : Collections.emptyList());
        fields.put("init_b64", "");
        String ans = rendezvousPost(ident, rendezvousUrl, "knock", fields);
        boolean online = Pattern.compile("\"online\"\\s*:\\s*true").matcher(ans).find();
        if (allowDirect && !forceRelay && online) {
          List<InetSocketAddress> cands = new ArrayList<>();
          for (String lanEp : extractStrings(ans, "lan")) {
            InetSocketAddress isa = parseEndpoint(lanEp);
            if (isa != null && !cands.contains(isa)) cands.add(isa);
          }
          String stunEp = Link.field(ans, "stun_addr");
          InetSocketAddress stIsa = parseEndpoint(stunEp);
          if (stIsa != null && !cands.contains(stIsa)) cands.add(stIsa);
          String obsIp = Link.field(ans, "observed_ip");
          int obsPort = extractIntField(ans, "udp_port");
          if (obsIp != null && !obsIp.isEmpty() && obsPort > 0) {
            InetSocketAddress obsIsa = parseEndpoint(obsIp + ":" + obsPort);
            if (obsIsa != null && !cands.contains(obsIsa)) cands.add(obsIsa);
          }
          byte[] punch = buildPunch(ident.peerId, peerId);
          for (int round = 0; round < 3; round++) {
            // Fresh ephemeral init with strictly newer ts_ms per hole-punch round.
            built = buildHandshakeInit(ident, peerId);
            initPkt = (byte[]) built[0];
            pendingInit = (PendingInit) built[1];
            for (InetSocketAddress ep : cands) {
              try {
                udpSock.send(new DatagramPacket(punch, punch.length, ep));
                udpSock.send(new DatagramPacket(initPkt, initPkt.length, ep));
              } catch (IOException ignored) {
                // continue
              }
            }
            try {
              if (connectLatch.await(600, TimeUnit.MILLISECONDS)) return "direct";
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          }
        }

        // 3. Fallback: encrypted control relay (control/hub/updates only).
        // Fresh init packet ensures strictly newer ts_ms even if a direct init landed earlier.
        built = buildHandshakeInit(ident, peerId);
        initPkt = (byte[]) built[0];
        pendingInit = (PendingInit) built[1];
        viaRelay = true;
        lastRelayActivityMs = System.currentTimeMillis();
        Map<String, Object> rf = new HashMap<>();
        rf.put("to_peer", peerId);
        rf.put("blobs_b64", Collections.singletonList(b64u(initPkt)));
        rendezvousPost(ident, rendezvousUrl, "relay/send", rf);
        long deadline = System.currentTimeMillis() + Math.max(3000, timeoutMs);
        while (running && System.currentTimeMillis() < deadline) {
          if (session != null) return "relay";
          pollRelayOnce();
          if (session != null) return "relay";
          try {
            Thread.sleep(150);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            break;
          }
        }
      }
      throw new IOException("Could not reach peer over Forge Link.");
    }

    public double pingMs(int timeoutMs) throws IOException {
      if (session == null) connect(timeoutMs, false);
      int id = nextPingId.getAndIncrement();
      CountDownLatch latch = new CountDownLatch(1);
      long[] out = new long[] {System.nanoTime(), -1L};
      pingWait.put(id, out);
      pingLatches.put(id, latch);
      ByteBuffer bb = ByteBuffer.allocate(14);
      bb.put(CH_PING).putInt(id).putLong(System.nanoTime()).put((byte) 0);
      sendEncrypted(bb.array(), true);
      try {
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
          throw new IOException("Forge Link ping timed out.");
        }
        return (out[1] - out[0]) / 1_000_000.0;
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IOException("Ping interrupted");
      } finally {
        pingWait.remove(id);
        pingLatches.remove(id);
      }
    }

    public int exposeTcpIfNeeded(int port) throws IOException {
      if (exposedTcpPorts.contains(port)) return port;
      return exposeTcp(port, port);
    }

    public int exposeUdpIfNeeded(int port) throws IOException {
      if (localUdpSocks.containsKey(port)) return port;
      return exposeUdp(port, port);
    }

    public int exposeTcp(int remotePort) throws IOException {
      return exposeTcp(remotePort, remotePort);
    }

    public int exposeTcp(int remotePort, int localPort) throws IOException {
      ServerSocket ss = new ServerSocket();
      ss.setReuseAddress(true);
      ss.bind(new InetSocketAddress(InetAddress.getByName(loopbackIp), localPort));
      tcpServers.add(ss);
      int boundPort = ss.getLocalPort();
      exposedTcpPorts.add(boundPort);
      Thread acceptThread = new Thread(() -> {
        while (running && !ss.isClosed()) {
          try {
            Socket cli = ss.accept();
            cli.setTcpNoDelay(true);
            handleLocalTcp(cli, remotePort);
          } catch (IOException e) {
            if (!running) break;
          }
        }
      }, "fl-tcp-" + boundPort);
      acceptThread.setDaemon(true);
      acceptThread.start();
      return boundPort;
    }

    public int exposeUdp(int remotePort) throws IOException {
      return exposeUdp(remotePort, remotePort);
    }

    public int exposeUdp(int remotePort, int localPort) throws IOException {
      DatagramSocket ds = new DatagramSocket(new InetSocketAddress(InetAddress.getByName(loopbackIp), localPort));
      try {
        ds.setReceiveBufferSize(2 * 1024 * 1024);
        ds.setSendBufferSize(2 * 1024 * 1024);
      } catch (IOException ignored) {
        // best effort
      }
      localUdpSocks.put(remotePort, ds);
      int boundPort = ds.getLocalPort();
      Thread t = new Thread(() -> {
        byte[] buf = new byte[4096];
        while (running && !ds.isClosed()) {
          try {
            DatagramPacket dp = new DatagramPacket(buf, buf.length);
            ds.receive(dp);
            InetSocketAddress src = new InetSocketAddress(dp.getAddress(), dp.getPort());
            String rkey = remotePort + ":" + src;
            Integer flowId = localUdpFlowRev.get(rkey);
            if (flowId == null) {
              flowId = nextFlowId.getAndIncrement();
              localUdpFlowRev.put(rkey, flowId);
              long fkey = (((long) remotePort) << 32) | (flowId & 0xffffffffL);
              localUdpFlows.put(fkey, src);
            }
            sendUdpDatagram(remotePort, flowId, Arrays.copyOf(dp.getData(), dp.getLength()));
          } catch (IOException e) {
            if (!running) break;
          }
        }
      }, "fl-udp-fwd-" + boundPort);
      t.setDaemon(true);
      t.start();
      return boundPort;
    }

    private void handleLocalTcp(Socket cli, int remotePort) {
      Thread t = new Thread(() -> {
        TcpStream st = null;
        try {
          if (session == null) connect(8000, false);
          int sid = nextStreamId.getAndIncrement();
          st = new TcpStream(sid, remotePort, cli);
          streams.put(sid, st);
          st.openSentMs = System.currentTimeMillis();
          ByteBuffer open = ByteBuffer.allocate(7);
          open.put(CH_TCP_OPEN).putInt(sid).putShort((short) remotePort);
          sendEncrypted(open.array(), true);

          byte[] buf = new byte[TCP_CHUNK_SIZE];
          while (running && !st.closed) {
            while (running && !st.closed && (st.sendNext - st.sendUnacked) >= TCP_WINDOW_BYTES) {
              try {
                Thread.sleep(5);
              } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
              }
            }
            int n = st.in.read(buf);
            if (n < 0) {
              st.finSent = true;
              st.finSentMs = System.currentTimeMillis();
              ByteBuffer fin = ByteBuffer.allocate(9);
              fin.put(CH_TCP_FIN).putInt(sid).putInt(st.sendNext);
              sendEncrypted(fin.array(), true);
              break;
            }
            byte[] chunk = Arrays.copyOf(buf, n);
            int seq = st.sendNext;
            st.sendNext += n;
            st.unacked.put(seq, new Seg(chunk, System.currentTimeMillis()));
            ByteBuffer df = ByteBuffer.allocate(9 + n);
            df.put(CH_TCP_DATA).putInt(sid).putInt(seq).put(chunk);
            sendEncrypted(df.array(), true);
          }
        } catch (IOException e) {
          if (st != null && !st.closed) {
            ByteBuffer rst = ByteBuffer.allocate(5);
            rst.put(CH_TCP_RST).putInt(st.id);
            sendEncrypted(rst.array(), true);
            closeStream(st);
          } else {
            try {
              cli.close();
            } catch (IOException ignored) {
              // ignore
            }
          }
        }
      }, "fl-stream");
      t.setDaemon(true);
      t.start();
    }

    private void sendUdpDatagram(int dstPort, int flowId, byte[] payload) {
      if (viaRelay) return; // Never push game UDP over Cloudflare control relay.
      if (payload.length <= MAX_UDP_FRAG_PAYLOAD) {
        ByteBuffer bb = ByteBuffer.allocate(11 + payload.length);
        bb.put(CH_UDP).putShort((short) dstPort).putInt(flowId)
            .putShort((short) 0).put((byte) 0).put((byte) 1).put(payload);
        sendEncrypted(bb.array(), false);
        return;
      }
      int fragId = nextFragId.getAndIncrement() & 0xffff;
      if (fragId == 0) fragId = 1;
      int cnt = (payload.length + MAX_UDP_FRAG_PAYLOAD - 1) / MAX_UDP_FRAG_PAYLOAD;
      if (cnt > 16) return;
      for (int idx = 0; idx < cnt; idx++) {
        int off = idx * MAX_UDP_FRAG_PAYLOAD;
        int len = Math.min(MAX_UDP_FRAG_PAYLOAD, payload.length - off);
        ByteBuffer bb = ByteBuffer.allocate(11 + len);
        bb.put(CH_UDP).putShort((short) dstPort).putInt(flowId)
            .putShort((short) fragId).put((byte) idx).put((byte) cnt)
            .put(payload, off, len);
        sendEncrypted(bb.array(), false);
      }
    }

    private void sendEncrypted(byte[] inner, boolean allowRelay) {
      Session s = session;
      if (s == null) return;
      if (viaRelay && !allowRelay) return;
      try {
        byte[] pkt = s.encryptFrame(inner);
        if (!viaRelay && allowDirect && activeAddr != null) {
          udpSock.send(new DatagramPacket(pkt, pkt.length, activeAddr));
        } else if (!rendezvousUrl.isEmpty()) {
          lastRelayActivityMs = System.currentTimeMillis();
          relayOutbox.add(pkt);
        }
      } catch (Exception ignored) {
        // retransmit loop handles recovery
      }
    }

    private void udpRecvLoop() {
      byte[] buf = new byte[4096];
      while (running && !udpSock.isClosed()) {
        try {
          DatagramPacket dp = new DatagramPacket(buf, buf.length);
          udpSock.receive(dp);
          byte[] pkt = Arrays.copyOf(dp.getData(), dp.getLength());
          byte[] stunTx = pendingStunTx;
          if (stunTx != null && pkt.length >= 20 && pkt[0] == 0x01 && pkt[1] == 0x01) {
            String mapped = parseStunXorMapped(pkt, pkt.length, stunTx);
            if (mapped != null) {
              pendingStunResult = mapped;
              CountDownLatch l = pendingStunLatch;
              if (l != null) l.countDown();
              continue;
            }
          }
          InetSocketAddress src = new InetSocketAddress(dp.getAddress(), dp.getPort());
          onRawPacket(pkt, src, false);
        } catch (SocketTimeoutException ignored) {
          // continue
        } catch (IOException e) {
          if (!running) break;
        }
      }
    }

    private void onRawPacket(byte[] pkt, InetSocketAddress src, boolean fromRelay) {
      if (pkt == null || pkt.length < 4 || pkt[0] != 'F' || pkt[1] != 'L' || pkt[2] != '1') return;
      byte mtype = pkt[3];
      if (mtype == MSG_RESP && pkt.length == 157) {
        PendingInit pi = pendingInit;
        if (pi != null) {
          Session s = processHandshakeResp(pi, pkt, peerPubB64);
          if (s != null) {
            pendingInit = null;
            session = s;
            if (src != null && !fromRelay) {
              activeAddr = src;
              viaRelay = false;
            } else if (fromRelay && activeAddr == null) {
              viaRelay = true;
            }
            connectLatch.countDown();
          }
        }
        return;
      }
      if (mtype == MSG_DATA && pkt.length >= 32) {
        Session s = session;
        if (s == null) return;
        byte[] pt = s.decryptFrame(pkt);
        if (pt == null) return;
        if (src != null && !fromRelay) {
          activeAddr = src;
          viaRelay = false;
        }
        onInnerFrame(pt);
      }
    }

    private void onInnerFrame(byte[] frame) {
      if (frame.length == 0) return;
      byte ch = frame[0];
      if (ch == CH_PONG && frame.length >= 14) {
        int id = ByteBuffer.wrap(frame, 1, 4).getInt();
        long[] slot = pingWait.get(id);
        CountDownLatch latch = pingLatches.get(id);
        if (slot != null && latch != null) {
          slot[1] = System.nanoTime();
          latch.countDown();
        }
        return;
      }
      if (ch == CH_UDP && frame.length >= 11) {
        ByteBuffer bb = ByteBuffer.wrap(frame, 1, 10);
        int dstPort = bb.getShort() & 0xffff;
        int flowId = bb.getInt();
        int fragId = bb.getShort() & 0xffff;
        int fragIdx = bb.get() & 0xff;
        int fragCnt = bb.get() & 0xff;
        byte[] chunk = Arrays.copyOfRange(frame, 11, frame.length);
        byte[] payload;
        if (fragCnt == 1) {
          payload = chunk;
        } else if (fragCnt > 1 && fragIdx < fragCnt) {
          String fkey = flowId + ":" + fragId;
          FragSlot slot = fragBuf.computeIfAbsent(fkey, k -> new FragSlot(fragCnt));
          if (slot.parts[fragIdx] == null) {
            slot.parts[fragIdx] = chunk;
            slot.have++;
          }
          if (slot.have < slot.cnt) return;
          fragBuf.remove(fkey);
          ByteArrayOutputStream combined = new ByteArrayOutputStream();
          for (byte[] p : slot.parts) combined.write(p, 0, p.length);
          payload = combined.toByteArray();
        } else {
          return;
        }
        DatagramSocket localDs = localUdpSocks.get(dstPort);
        long flKey = (((long) dstPort) << 32) | (flowId & 0xffffffffL);
        InetSocketAddress cli = localUdpFlows.get(flKey);
        if (localDs != null && cli != null) {
          try {
            localDs.send(new DatagramPacket(payload, payload.length, cli));
          } catch (IOException ignored) {
            // drop
          }
        }
        return;
      }
      if (frame.length < 5) return;
      int sid = ByteBuffer.wrap(frame, 1, 4).getInt();
      TcpStream st = streams.get(sid);
      if (st == null || st.closed) return;
      if (ch == CH_TCP_RST) {
        closeStream(st);
        return;
      }
      if (ch == CH_TCP_ACK && frame.length >= 13) {
        int ackSeq = ByteBuffer.wrap(frame, 5, 4).getInt();
        st.openAcked = true;
        if (ackSeq > st.sendUnacked) {
          st.sendUnacked = ackSeq;
          for (Integer seq : new ArrayList<>(st.unacked.keySet())) {
            Seg seg = st.unacked.get(seq);
            if (seg != null && seq + seg.data.length <= ackSeq) st.unacked.remove(seq);
          }
        }
        if (st.finSent && st.unacked.isEmpty() && ackSeq >= st.sendNext) {
          st.finAcked = true;
        }
        return;
      }
      if (ch == CH_TCP_DATA && frame.length >= 9) {
        int seq = ByteBuffer.wrap(frame, 5, 4).getInt();
        byte[] data = Arrays.copyOfRange(frame, 9, frame.length);
        synchronized (st) {
          if (seq + data.length > st.recvNext) {
            if (seq < st.recvNext) {
              data = Arrays.copyOfRange(data, st.recvNext - seq, data.length);
              seq = st.recvNext;
            }
            st.ooo.putIfAbsent(seq, data);
            drainOoo(st);
          }
          sendAck(st);
        }
        return;
      }
      if (ch == CH_TCP_FIN && frame.length >= 9) {
        int finSeq = ByteBuffer.wrap(frame, 5, 4).getInt();
        synchronized (st) {
          st.finRecv = true;
          st.finSeq = finSeq;
          drainOoo(st);
          sendAck(st);
        }
      }
    }

    private void drainOoo(TcpStream st) {
      while (!st.closed && st.ooo.containsKey(st.recvNext)) {
        byte[] chunk = st.ooo.remove(st.recvNext);
        st.recvNext += chunk.length;
        try {
          st.out.write(chunk);
          st.out.flush();
        } catch (IOException e) {
          closeStream(st);
          return;
        }
      }
      if (st.finRecv && st.finSeq >= 0 && st.recvNext >= st.finSeq) {
        try {
          st.sock.shutdownOutput();
        } catch (IOException ignored) {
          // ignore
        }
        if (st.finSent && st.unacked.isEmpty()) closeStream(st);
      }
    }

    private void sendAck(TcpStream st) {
      ByteBuffer ack = ByteBuffer.allocate(13);
      ack.put(CH_TCP_ACK).putInt(st.id).putInt(st.recvNext).putInt(TCP_WINDOW_BYTES);
      sendEncrypted(ack.array(), true);
    }

    private void closeStream(TcpStream st) {
      if (st.closed) return;
      st.closed = true;
      streams.remove(st.id);
      try {
        st.sock.close();
      } catch (IOException ignored) {
        // ignore
      }
    }

    private void pollRelayOnce() {
      if (rendezvousUrl.isEmpty()) return;
      Map<String, Object> f = new HashMap<>();
      f.put("after_knock", 0);
      f.put("after_relay", afterRelay);
      String ans = rendezvousPost(ident, rendezvousUrl, "poll", f);
      if (ans.isEmpty()) return;
      afterRelay = extractMaxRelayId(ans, afterRelay);
      for (String b64 : extractRelayBlobs(ans)) {
        lastRelayActivityMs = System.currentTimeMillis();
        onRawPacket(unb64u(b64), null, true);
      }
    }

    private void maintenanceLoop() {
      long lastPoll = 0;
      long lastKeepalive = System.currentTimeMillis();
      while (running) {
        long now = System.currentTimeMillis();
        // 1. Retransmit unacked TCP segments.
        long rto = viaRelay ? 450 : 120;
        for (TcpStream st : new ArrayList<>(streams.values())) {
          if (st.closed) continue;
          if (!st.openAcked && now - st.openSentMs >= rto * Math.min(4, 1 + st.openTries)) {
            if (st.openTries >= 8) {
              closeStream(st);
              continue;
            }
            ByteBuffer open = ByteBuffer.allocate(7);
            open.put(CH_TCP_OPEN).putInt(st.id).putShort((short) st.remotePort);
            sendEncrypted(open.array(), true);
            st.openSentMs = now;
            st.openTries++;
          }
          for (Map.Entry<Integer, Seg> e : st.unacked.entrySet()) {
            Seg seg = e.getValue();
            if (now - seg.sentMs >= rto * Math.min(4, 1 + seg.tries)) {
              if (seg.tries >= 12) {
                closeStream(st);
                break;
              }
              ByteBuffer df = ByteBuffer.allocate(9 + seg.data.length);
              df.put(CH_TCP_DATA).putInt(st.id).putInt(e.getKey()).put(seg.data);
              sendEncrypted(df.array(), true);
              seg.sentMs = now;
              seg.tries++;
            }
          }
          if (st.finSent && !st.finAcked && st.unacked.isEmpty()
              && now - st.finSentMs >= rto * Math.min(4, 1 + st.finTries)) {
            if (st.finTries >= 6) {
              st.finAcked = true;
            } else {
              ByteBuffer fin = ByteBuffer.allocate(9);
              fin.put(CH_TCP_FIN).putInt(st.id).putInt(st.sendNext);
              sendEncrypted(fin.array(), true);
              st.finSentMs = now;
              st.finTries++;
            }
          }
          if (st.finSent && st.finRecv && st.unacked.isEmpty()) closeStream(st);
        }
        // 2. Flush queued encrypted control-relay batches.
        if (!rendezvousUrl.isEmpty() && !relayOutbox.isEmpty()) {
          List<String> batch = new ArrayList<>();
          synchronized (relayOutbox) {
            int n = Math.min(16, relayOutbox.size());
            for (int i = 0; i < n; i++) batch.add(b64u(relayOutbox.remove(0)));
          }
          if (!batch.isEmpty()) {
            lastRelayActivityMs = now;
            Map<String, Object> rf = new HashMap<>();
            rf.put("to_peer", peerId);
            rf.put("blobs_b64", batch);
            rendezvousPost(ident, rendezvousUrl, "relay/send", rf);
          }
        }
        // 3. Poll relay while in relay mode (back off when idle to preserve free-tier quota).
        if (viaRelay && !rendezvousUrl.isEmpty()) {
          long relayIdle = now - lastRelayActivityMs;
          long pollGap = !streams.isEmpty() || relayIdle < 30_000 ? 220 : 15_000;
          if (now - lastPoll >= pollGap) {
            lastPoll = now;
            pollRelayOnce();
          }
        }
        // 4. Direct keepalive & stale fragment expiry.
        if (!viaRelay && session != null && now - lastKeepalive >= 20_000) {
          lastKeepalive = now;
          sendEncrypted(new byte[] {CH_KEEPALIVE}, false);
        }
        for (String fk : new ArrayList<>(fragBuf.keySet())) {
          FragSlot fs = fragBuf.get(fk);
          if (fs != null && now - fs.ts > 500) fragBuf.remove(fk);
        }
        try {
          Thread.sleep(30);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          break;
        }
      }
    }

    public void close() {
      running = false;
      TUNNELS.remove(peerId);
      ACTIVE_TUNNEL_IPS.remove(loopbackIp);
      Link.unregisterTunnelHost(loopbackIp);
      for (ServerSocket ss : tcpServers) {
        try {
          ss.close();
        } catch (IOException ignored) {
          // ignore
        }
      }
      tcpServers.clear();
      for (DatagramSocket ds : localUdpSocks.values()) ds.close();
      localUdpSocks.clear();
      for (TcpStream st : new ArrayList<>(streams.values())) closeStream(st);
      udpSock.close();
    }
  }

  /**
   * JDK CLI harness for cross-language interop & off-LAN update-check proof:
   *   gen-id
   *   connect-hub PRIV PUB PEER_ID PEER_PUB ENDPOINT RV_URL HUB_PIN TOKEN [relay]
   */
  public static void main(String[] args) throws Exception {
    if (args.length < 1) System.exit(64);
    switch (args[0]) {
      case "gen-id": {
        Identity id = Identity.generate();
        System.out.println(id.peerId + "\n" + id.pubB64 + "\n" + id.privPkcs8B64);
        break;
      }
      case "ping": {
        Identity id = Identity.load(args[1], args[2]);
        String peerId = args[3], peerPub = args[4], ep = args[5], rv = "-".equals(args[6]) ? "" : args[6];
        boolean forceRelay = args.length > 7 && "relay".equals(args[7]);
        List<String> eps = "-".equals(ep) ? Collections.emptyList() : Collections.singletonList(ep);
        PeerTunnel t = new PeerTunnel(id, peerId, peerPub, rv, eps, !forceRelay);
        try {
          String path = t.connect(10_000, forceRelay);
          double ms = t.pingMs(5000);
          System.out.println(String.format(Locale.ROOT, "{\"ok\":true,\"path\":\"%s\",\"rtt_ms\":%.3f,\"loopback\":\"%s\"}",
              path, ms, t.loopbackIp));
        } finally {
          t.close();
        }
        break;
      }
      case "check-update": {
        // Real end-to-end proof: connect over Forge Link (direct or relay),
        // expose Phone Hub on deterministic 127.42.X.Y:9464, call Link.get("/hub/api/phone-app")
        // AND download + SHA-256 verify /hub/api/phone-app/forge.apk!
        Identity id = Identity.load(args[1], args[2]);
        String peerId = args[3], peerPub = args[4], ep = args[5], rv = "-".equals(args[6]) ? "" : args[6];
        String certPin = args[7], token = args[8];
        boolean forceRelay = args.length > 9 && "relay".equals(args[9]);
        List<String> eps = "-".equals(ep) ? Collections.emptyList() : Collections.singletonList(ep);
        PeerTunnel t = new PeerTunnel(id, peerId, peerPub, rv, eps, !forceRelay);
        try {
          String path = t.connect(10_000, forceRelay);
          double ping = t.pingMs(5000);
          int localPort = t.exposeTcp(Link.hubPort(), Link.hubPort());
          long t0 = System.nanoTime();
          Link.Reply meta = Link.get(t.loopbackIp, certPin, "/hub/api/phone-app", token);
          double metaMs = (System.nanoTime() - t0) / 1_000_000.0;
          if (meta.status != 200) {
            System.out.println("{\"ok\":false,\"status\":" + meta.status + ",\"body\":" + Link.quote(meta.body) + "}");
            System.exit(2);
          }
          String wantSha = Link.field(meta.body, "sha256");
          String version = Link.field(meta.body, "version_name");
          long dlStart = System.nanoTime();
          javax.net.ssl.HttpsURLConnection conn = Link.open(Link.origin(t.loopbackIp) + "/hub/api/phone-app/forge.apk", certPin);
          conn.setRequestProperty("Cookie", Link.COOKIE + "=" + token);
          conn.setReadTimeout(60_000);
          int dlStatus = conn.getResponseCode();
          MessageDigest md = MessageDigest.getInstance("SHA-256");
          long bytes = 0;
          try (InputStream in = conn.getInputStream()) {
            byte[] buf = new byte[65536];
            for (int n; (n = in.read(buf)) > 0; ) {
              md.update(buf, 0, n);
              bytes += n;
            }
          } finally {
            conn.disconnect();
          }
          double dlMs = (System.nanoTime() - dlStart) / 1_000_000.0;
          String gotSha = hexEncode(md.digest());
          boolean match = wantSha != null && wantSha.equalsIgnoreCase(gotSha);
          System.out.println(String.format(Locale.ROOT,
              "{\"ok\":%s,\"path\":\"%s\",\"loopback\":\"%s\",\"port\":%d,\"ping_ms\":%.3f,\"meta_ms\":%.2f,\"dl_status\":%d,\"dl_bytes\":%d,\"dl_ms\":%.2f,\"version\":%s,\"sha_match\":%s}",
              match, path, t.loopbackIp, localPort, ping, metaMs, dlStatus, bytes, dlMs, Link.quote(version == null ? "" : version), match));
          if (!match) System.exit(3);
        } finally {
          t.close();
        }
        break;
      }
      default:
        System.exit(64);
    }
  }
}
