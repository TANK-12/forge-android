package app.forge.phone;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Paired mode's network side (Relay task 666): a phone pairs with a released
 * Forge's phone link (phone/hub.py with PHONE_AUTH=paired) the way Devices,
 * Phones describes it. Plain Java with no Android classes, so the laptop's
 * JDK runs this same code against a real hub (phone/tests/test_apk_link.py).
 *
 * The hub's certificate is this computer's own, which no phone knows. The
 * first handshake sends nothing: it only reads the certificate, whose check
 * code must match the one Devices shows. From then on every connection
 * trusts exactly that certificate (its SHA-256), never the system's list.
 * Only home-network, loopback and Tailscale address literals are accepted,
 * never a name, so nothing off the home network is ever asked.
 */
public final class Link {
  public static final int HUB_PORT = 9464;
  public static final String COOKIE = "__Host-forge-phone";
  static final String PREAUTH = "__Host-forge-phone-login";
  static final int TIMEOUT = 8000;
  static final int BODY_LIMIT = 1_000_000;
  static final String B32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";

  private Link() {}

  /** What went wrong, in words for the phone's screen. */
  public static final class Failure extends Exception {
    public Failure(String message) {
      super(message);
    }
  }

  /** A pairing that worked: the address, the pinned certificate, the token. */
  public static final class Paired {
    public final String host;
    public final String fingerprint;
    public final String token;

    Paired(String host, String fingerprint, String token) {
      this.host = host;
      this.fingerprint = fingerprint;
      this.token = token;
    }
  }

  /** An owner username+password login: pinned cert, session token, and peer cluster info. */
  public static final class OwnerLogin {
    public final String host;
    public final String fingerprint;
    public final String token;
    public final String computer;
    public final String peersJson;
    public final boolean deviceSession;

    OwnerLogin(String host, String fingerprint, String token, String computer, String peersJson, boolean deviceSession) {
      this.host = host;
      this.fingerprint = fingerprint;
      this.token = token;
      this.computer = computer;
      this.peersJson = peersJson;
      this.deviceSession = deviceSession;
    }
  }

  /** A hub reply: status, body and the cookies it set. */
  public static final class Reply {
    public final int status;
    public final String body;
    final List<String> cookies;

    Reply(int status, String body, List<String> cookies) {
      this.status = status;
      this.body = body;
      this.cookies = cookies;
    }

    String cookie(String name) {
      for (String line : cookies) {
        String first = line.split(";", 2)[0].trim();
        if (first.startsWith(name + "=")) return first.substring(name.length() + 1);
      }
      return "";
    }
  }

  // -- addresses -------------------------------------------------------------

  /** Test-only port override when running under the laptop's JVM test harness. */
  static int hubPort() {
    if (Boolean.getBoolean("forge.test.loopback")) {
      int p = Integer.getInteger("forge.test.port", HUB_PORT);
      if (p >= 1024 && p <= 65535) return p;
    }
    return HUB_PORT;
  }

  static boolean isHubPortSuffix(String tail) {
    return tail.equals(":" + HUB_PORT) || tail.equals(":" + hubPort());
  }

  /**
   * The address in its one written form (dotted decimal, or RFC 5952 IPv6
   * without brackets), the form the WebView also reads it in, or null unless
   * it is a private (10/8, 172.16/12, 192.168/16, IPv6 fc00::/7), IPv4
   * link-local or Tailscale (100.64/10, the address the hub's own home-network
   * rule allows too) address literal. Loopback only on an emulator, where
   * the test computer is reached through it (on a phone it is the phone
   * itself). A pasted https://ADDRESS:9464/ is accepted.
   */
  public static String homeAddress(String text) {
    String s = text == null ? "" : text.trim().toLowerCase(Locale.ROOT);
    if (s.startsWith("https://")) s = s.substring(8);
    int slash = s.indexOf('/');
    if (slash >= 0) s = s.substring(0, slash);
    if (s.startsWith("[")) {
      int end = s.indexOf(']');
      if (end < 0 || !(s.substring(end + 1).isEmpty() || isHubPortSuffix(s.substring(end + 1)))) {
        return null;
      }
      s = s.substring(1, end);
    } else if (s.indexOf(':') > 0 && s.indexOf(':') == s.lastIndexOf(':')
        && isHubPortSuffix(s.substring(s.indexOf(':')))) {
      s = s.substring(0, s.indexOf(':'));
    }
    byte[] b = bytesOf(s);
    if (b == null) return null; // only literals: a name would need a lookup
    int a0 = b[0] & 0xff, a1 = b[1] & 0xff;
    boolean ok;
    if (b.length == 4) {
      String lit = written(b);
      ok = (a0 == 127 && (loopbackOk || isRegisteredTunnelHost(lit)))
          || a0 == 10 || (a0 == 172 && a1 >= 16 && a1 <= 31)
          || (a0 == 192 && a1 == 168) || (a0 == 169 && a1 == 254)
          || (a0 == 100 && a1 >= 64 && a1 <= 127);
    } else {
      boolean loop = true;
      for (int i = 0; i < 15; i++) loop &= b[i] == 0;
      ok = (loop && b[15] == 1 && loopbackOk) || (a0 & 0xfe) == 0xfc;
    }
    return ok ? written(b) : null;
  }

  /** Loopback counts as home only on an emulator (Main sets it) or in the laptop's test. */
  public static boolean loopbackOk = Boolean.getBoolean("forge.test.loopback");

  /** Active Forge Link local tunnel loopback IPs (127.42.X.Y) registered by ForgeLink. */
  private static final Set<String> ACTIVE_TUNNEL_HOSTS = ConcurrentHashMap.newKeySet();

  public static void registerTunnelHost(String host) {
    if (host != null && !host.isEmpty()) ACTIVE_TUNNEL_HOSTS.add(host);
  }

  public static void unregisterTunnelHost(String host) {
    if (host != null) ACTIVE_TUNNEL_HOSTS.remove(host);
  }

  public static void clearTunnelHosts() {
    ACTIVE_TUNNEL_HOSTS.clear();
  }

  public static boolean isRegisteredTunnelHost(String host) {
    return host != null && ACTIVE_TUNNEL_HOSTS.contains(host);
  }

  /** Whether a normalized host is a Tailscale MagicDNS name (*.ts.net, RFC 1123 labels). */
  public static boolean isTailscaleName(String host) {
    return host != null && host.length() <= 253
        && host.matches("([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.){2,}ts\\.net");
  }

  /** Whether text is a 64-character hex SHA-256 certificate fingerprint. */
  public static boolean isFingerprint(String text) {
    return text != null && text.matches("[0-9a-fA-F]{64}");
  }

  /**
   * Owner login address: any private LAN / Tailscale IP accepted by homeAddress(),
   * or a Tailscale MagicDNS name (*.ts.net). Public internet hosts are refused.
   */
  public static String ownerAddress(String text) {
    String home = homeAddress(text);
    if (home != null) return home;
    String s = text == null ? "" : text.trim().toLowerCase(Locale.ROOT);
    if (s.startsWith("https://")) s = s.substring(8);
    int slash = s.indexOf('/');
    if (slash >= 0) s = s.substring(0, slash);
    if (s.indexOf(':') > 0 && s.indexOf(':') == s.lastIndexOf(':')
        && isHubPortSuffix(s.substring(s.indexOf(':')))) {
      s = s.substring(0, s.indexOf(':'));
    }
    if (isTailscaleName(s)) return s;
    return null;
  }

  /** An address's one written form: what Chromium's URL parser makes of it. */
  static String written(byte[] b) {
    if (b.length == 4) return (b[0] & 0xff) + "." + (b[1] & 0xff) + "." + (b[2] & 0xff) + "." + (b[3] & 0xff);
    int[] g = new int[8];
    for (int i = 0; i < 8; i++) g[i] = ((b[2 * i] & 0xff) << 8) | (b[2 * i + 1] & 0xff);
    int best = -1, bestLen = 1; // the longest run of two or more zero groups, the first on a tie
    for (int i = 0; i < 8; ) {
      int j = i;
      while (j < 8 && g[j] == 0) j++;
      if (j - i > bestLen) {
        best = i;
        bestLen = j - i;
      }
      i = j == i ? i + 1 : j;
    }
    StringBuilder out = new StringBuilder();
    for (int i = 0; i < 8; i++) {
      if (i == best) {
        out.append("::");
        i += bestLen - 1;
        continue;
      }
      if (out.length() > 0 && out.charAt(out.length() - 1) != ':') out.append(':');
      out.append(Integer.toHexString(g[i]));
    }
    return out.toString();
  }

  /** An IPv4 or IPv6 literal's bytes, parsed here (never a lookup), or null. */
  static byte[] bytesOf(String s) {
    if (s.matches("(\\d{1,3}\\.){3}\\d{1,3}")) {
      byte[] out = new byte[4];
      String[] parts = s.split("\\.");
      for (int i = 0; i < 4; i++) {
        // a leading zero reads as octal in a URL (010 is 8): refuse it
        if (parts[i].length() > 1 && parts[i].startsWith("0")) return null;
        int v = Integer.parseInt(parts[i]);
        if (v > 255) return null;
        out[i] = (byte) v;
      }
      return out;
    }
    if (!s.matches("[0-9a-f:]{2,39}") || s.indexOf("::") != s.lastIndexOf("::")) return null;
    String[] halves = s.split("::", -1);
    String[] head = halves[0].isEmpty() ? new String[0] : halves[0].split(":", -1);
    String[] tail = halves.length < 2 || halves[1].isEmpty() ? new String[0] : halves[1].split(":", -1);
    int groups = head.length + tail.length;
    if (halves.length == 1 ? groups != 8 : groups > 7) return null;
    byte[] out = new byte[16];
    for (int i = 0; i < head.length + tail.length; i++) {
      String g = i < head.length ? head[i] : tail[i - head.length];
      if (g.isEmpty() || g.length() > 4) return null;
      int v = Integer.parseInt(g, 16);
      int at = i < head.length ? i : 8 - tail.length + (i - head.length);
      out[2 * at] = (byte) (v >> 8);
      out[2 * at + 1] = (byte) v;
    }
    return out;
  }

  static String urlHost(String host) {
    return host.contains(":") ? "[" + host + "]" : host;
  }

  public static String origin(String host) {
    return "https://" + urlHost(host) + ":" + hubPort();
  }

  // -- certificates ------------------------------------------------------------

  public static String fingerprint(byte[] der) {
    StringBuilder out = new StringBuilder();
    for (byte x : sha256(der)) out.append(String.format("%02x", x & 0xff));
    return out.toString();
  }

  /** shared/forge_devices.check_code: base32 of the first 10 bytes, in fours. */
  public static String checkCode(byte[] der) {
    byte[] d = sha256(der);
    StringBuilder raw = new StringBuilder();
    int bits = 0, value = 0;
    for (int i = 0; i < 10; i++) {
      value = (value << 8) | (d[i] & 0xff);
      bits += 8;
      while (bits >= 5) {
        raw.append(B32.charAt((value >> (bits - 5)) & 31));
        bits -= 5;
      }
    }
    return raw.substring(0, 4) + "-" + raw.substring(4, 8) + "-" + raw.substring(8, 12)
        + "-" + raw.substring(12, 16);
  }

  /** A typed check code with case, spaces and dashes taken out. */
  public static String plainCode(String text) {
    return (text == null ? "" : text).toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "");
  }

  static byte[] sha256(byte[] data) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(data);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  static void setSni(SSLSocket socket, String host) {
    if (host == null || bytesOf(host) != null) return;
    try {
      SSLParameters params = socket.getSSLParameters();
      params.setServerNames(Collections.singletonList(new SNIHostName(host)));
      socket.setSSLParameters(params);
    } catch (IllegalArgumentException ignored) {
      // malformed host name: skip SNI rather than crashing the thread
    }
  }

  /** The certificate host:port presents, from a handshake that sends nothing else. */
  public static byte[] peek(String host, int port) throws Failure {
    final byte[][] seen = new byte[1][];
    X509TrustManager look = new X509TrustManager() {
      @Override
      public void checkClientTrusted(X509Certificate[] chain, String type) throws CertificateException {
        throw new CertificateException("not a server");
      }

      @Override
      public void checkServerTrusted(X509Certificate[] chain, String type) throws CertificateException {
        if (chain == null || chain.length == 0) throw new CertificateException("no certificate");
        seen[0] = chain[0].getEncoded(); // compared with the check code or saved pin by the caller
      }

      @Override
      public X509Certificate[] getAcceptedIssuers() {
        return new X509Certificate[0];
      }
    };
    try {
      SSLContext ctx = SSLContext.getInstance("TLS");
      ctx.init(null, new TrustManager[] {look}, null);
      byte[] rawIp = bytesOf(host);
      InetSocketAddress target = rawIp != null
          ? new InetSocketAddress(InetAddress.getByAddress(rawIp), port)
          : new InetSocketAddress(host, port);
      java.net.Socket raw = new java.net.Socket();
      try {
        raw.connect(target, TIMEOUT);
        raw.setSoTimeout(TIMEOUT);
      } catch (IOException e) {
        try {
          raw.close();
        } catch (IOException ignored) {
          // already failed
        }
        throw e;
      }
      try (SSLSocket socket = (SSLSocket) ctx.getSocketFactory().createSocket(raw, host, port, true)) {
        setSni(socket, host);
        socket.startHandshake();
      }
    } catch (IOException | java.security.GeneralSecurityException e) {
      if (seen[0] == null) throw new Failure(unreachable());
    }
    if (seen[0] == null) throw new Failure(unreachable());
    return seen[0];
  }

  /**
   * Verify a *.ts.net host using the system CA trust store and standard HTTPS
   * hostname verification (SNI + RFC 6125 endpoint identification). Sends no
   * HTTP data; returns the verified leaf certificate's DER bytes.
   */
  static byte[] verifySystemTrusted(String connectHost, int port, String expectedHost) throws Failure {
    if (!isTailscaleName(expectedHost)) {
      throw new Failure("Only .ts.net addresses can be verified by Tailscale HTTPS. Nothing was sent.");
    }
    try {
      SSLContext ctx = SSLContext.getDefault();
      byte[] rawIp = bytesOf(connectHost);
      InetSocketAddress target = rawIp != null
          ? new InetSocketAddress(InetAddress.getByAddress(rawIp), port)
          : new InetSocketAddress(connectHost, port);
      java.net.Socket raw = new java.net.Socket();
      try {
        raw.connect(target, TIMEOUT);
        raw.setSoTimeout(TIMEOUT);
      } catch (IOException e) {
        try {
          raw.close();
        } catch (IOException ignored) {
          // already failed
        }
        throw e;
      }
      try (SSLSocket socket = (SSLSocket) ctx.getSocketFactory().createSocket(raw, expectedHost, port, true)) {
        SSLParameters params = socket.getSSLParameters();
        params.setEndpointIdentificationAlgorithm("HTTPS");
        params.setServerNames(Collections.singletonList(new SNIHostName(expectedHost)));
        socket.setSSLParameters(params);
        socket.startHandshake();
        SSLSession session = socket.getSession();
        Certificate[] peer = session.getPeerCertificates();
        if (peer == null || peer.length == 0) {
          throw new javax.net.ssl.SSLPeerUnverifiedException("no certificate");
        }
        return peer[0].getEncoded();
      }
    } catch (javax.net.ssl.SSLException e) {
      if (!wrongCertificate(e) && closedEarly(e)) throw new Failure(unreachable());
      throw new Failure("Could not verify a Tailscale HTTPS certificate for " + expectedHost
          + ". Nothing was sent. Enter the computer's 16-character check code (shown in"
          + " Devices, Phones or Relay settings) to verify it.");
    } catch (java.security.GeneralSecurityException | IllegalArgumentException e) {
      throw new Failure("Could not verify a Tailscale HTTPS certificate for " + expectedHost
          + ". Nothing was sent. Enter the computer's 16-character check code (shown in"
          + " Devices, Phones or Relay settings) to verify it.");
    } catch (IOException e) {
      throw new Failure(unreachable());
    }
  }

  static String unreachable() {
    return "The computer does not answer. Check that Forge is open there with the"
        + " phone link on (Devices, Phones), and that this phone is on the same Wi-Fi.";
  }

  /** A socket factory that trusts one certificate only, by its SHA-256. */
  public static SSLSocketFactory pinned(final String fingerprint) {
    X509TrustManager pin = new X509TrustManager() {
      @Override
      public void checkClientTrusted(X509Certificate[] chain, String type) throws CertificateException {
        throw new CertificateException("not a server");
      }

      @Override
      public void checkServerTrusted(X509Certificate[] chain, String type) throws CertificateException {
        if (chain == null || chain.length == 0
            || !MessageDigest.isEqual(
                fingerprint(chain[0].getEncoded()).getBytes(StandardCharsets.US_ASCII),
                fingerprint.getBytes(StandardCharsets.US_ASCII))) {
          throw new CertificateException("not the paired computer's certificate");
        }
      }

      @Override
      public X509Certificate[] getAcceptedIssuers() {
        return new X509Certificate[0];
      }
    };
    try {
      SSLContext ctx = SSLContext.getInstance("TLS");
      ctx.init(null, new TrustManager[] {pin}, null);
      return ctx.getSocketFactory();
    } catch (java.security.GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  // -- the hub's own API -----------------------------------------------------------

  /** A connection to an https URL that trusts only the pinned certificate (no redirects, no cache). */
  public static HttpsURLConnection open(String url, String fingerprint) throws IOException {
    URL u = new URL(url);
    if (!"https".equals(u.getProtocol())) throw new IOException("not https");
    HttpsURLConnection c = (HttpsURLConnection) u.openConnection();
    c.setSSLSocketFactory(pinned(fingerprint));
    c.setHostnameVerifier((name, session) -> true); // the pin stands in for the name
    c.setInstanceFollowRedirects(false);
    c.setUseCaches(false);
    c.setConnectTimeout(TIMEOUT);
    c.setReadTimeout(TIMEOUT * 2);
    return c;
  }

  /** Whether a failed handshake was the certificate not matching the pin. */
  public static boolean wrongCertificate(Throwable e) {
    for (Throwable t = e; t != null; t = t.getCause()) {
      if (t instanceof CertificateException) return true;
    }
    return false;
  }

  /** The other side hung up during the handshake (Java's and Android's words for it). */
  static boolean closedEarly(Throwable e) {
    for (Throwable t = e; t != null; t = t.getCause()) {
      if (t instanceof java.io.EOFException || t instanceof java.net.SocketException) return true;
      String m = t.getMessage() == null ? "" : t.getMessage().toLowerCase(Locale.ROOT);
      if (m.contains("closed by peer") || m.contains("terminated the handshake")
          || m.contains("connection reset")) return true;
    }
    return false;
  }

  /** One request to the hub over the pinned certificate (no redirects, no cache). */
  public static Reply request(String method, String host, String fingerprint, String path,
      String cookie, String csrf, String json) throws Failure {
    HttpsURLConnection c = null;
    try {
      c = open(origin(host) + path, fingerprint);
      c.setRequestMethod(method);
      c.setRequestProperty("Accept", "application/json");
      if (cookie != null && !cookie.isEmpty()) c.setRequestProperty("Cookie", cookie);
      if (json != null) {
        c.setRequestProperty("Origin", origin(host));
        c.setRequestProperty("Content-Type", "application/json");
        if (csrf != null) c.setRequestProperty("X-CSRF-Token", csrf);
        byte[] data = json.getBytes(StandardCharsets.UTF_8);
        c.setDoOutput(true);
        try (OutputStream out = c.getOutputStream()) {
          out.write(data);
        }
      }
      int status = c.getResponseCode();
      InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
      String body = in == null ? "" : read(in);
      List<String> cookies = new java.util.ArrayList<>();
      for (Map.Entry<String, List<String>> h : c.getHeaderFields().entrySet()) {
        if (h.getKey() != null && h.getKey().equalsIgnoreCase("set-cookie")) cookies.addAll(h.getValue());
      }
      return new Reply(status, body, cookies);
    } catch (javax.net.ssl.SSLException e) {
      // cut off before any certificate (Forge closed behind a forwarder, another
      // program on the port): nothing there to talk to, said as such
      if (!wrongCertificate(e) && closedEarly(e)) throw new Failure(unreachable());
      if (!wrongCertificate(e)) {
        throw new Failure("The secure connection to the computer at " + host + " failed. Try again.");
      }
      throw new Failure("The computer at " + host + " answered with another certificate than"
          + " the one this phone paired with. If Forge was set up again there, forget it here"
          + " and pair again with a new code.");
    } catch (IOException e) {
      throw new Failure(unreachable());
    } finally {
      if (c != null) c.disconnect();
    }
  }

  static String read(InputStream in) throws IOException {
    try (InputStream src = in) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buf = new byte[8192];
      for (int n; (n = src.read(buf)) > 0; ) {
        out.write(buf, 0, n);
        if (out.size() > BODY_LIMIT) throw new IOException("too large");
      }
      return out.toString("UTF-8");
    }
  }

  /**
   * Pair with the computer at address: its certificate must give the check
   * code typed (or scanned), then the pairing code from Devices goes in with
   * a name for this phone. Returns the token for the phone's cookie.
   */
  public static Paired pair(String address, String check, String code, String name) throws Failure {
    String host = homeAddress(address);
    if (host == null) {
      throw new Failure("Type the computer's home-network address as Devices shows it,"
          + " like 192.168.1.20. Addresses outside the home network are not used.");
    }
    if (plainCode(check).length() != 16) {
      throw new Failure("The check code is 16 letters and digits, as Devices shows it.");
    }
    byte[] der = peek(host, hubPort());
    if (!MessageDigest.isEqual(plainCode(checkCode(der)).getBytes(StandardCharsets.US_ASCII),
        plainCode(check).getBytes(StandardCharsets.US_ASCII))) {
      throw new Failure("The check code does not match: this is not your computer, or the"
          + " code was mistyped. Nothing was sent.");
    }
    String fp = fingerprint(der);
    Reply boot = request("GET", host, fp, "/hub/api/bootstrap", null, null, null);
    String pre = boot.cookie(PREAUTH);
    if (boot.status != 200 || pre.isEmpty()) throw new Failure(said(boot));
    if (!"paired".equals(field(boot.body, "mode"))) {
      throw new Failure("That address is set up for Forge account sign-in, not a pairing code."
          + " Use Sign in with your Forge account below.");
    }
    String body = "{\"code\":" + quote(code == null ? "" : code) + ",\"name\":"
        + quote(name == null ? "" : name) + "}";
    Reply r = request("POST", host, fp, "/hub/api/login", PREAUTH + "=" + pre, pre, body);
    String token = r.cookie(COOKIE);
    if (r.status != 200 || token.isEmpty()) throw new Failure(said(r));
    return new Paired(host, fp, token);
  }

  /**
   * Verify the owner hub's certificate before sending any credentials.
   * Accepts: (1) an explicit 16-character check code matching the presented
   * certificate, (2) a previously pinned SHA-256 fingerprint for this host, or
   * (3) a system-CA-trusted HTTPS certificate for a *.ts.net MagicDNS name.
   */
  static String verifyOwnerCertificate(String host, String check, String trustedFingerprint) throws Failure {
    String wantCheck = plainCode(check);
    boolean hasCheck = check != null && !check.trim().isEmpty();
    if (hasCheck && wantCheck.length() != 16) {
      throw new Failure("The check code is 16 letters and digits, as shown on your computer"
          + " (Devices, Phones or Relay settings). Nothing was sent.");
    }
    String wantPin = trustedFingerprint == null ? "" : trustedFingerprint.trim().toLowerCase(Locale.ROOT);
    if (!wantPin.isEmpty() && !isFingerprint(wantPin)) wantPin = "";
    boolean tsName = isTailscaleName(host);

    if (!hasCheck && wantPin.isEmpty() && !tsName) {
      throw new Failure("Enter this computer's 16-character check code (shown in Devices,"
          + " Phones or Relay settings) before signing in, so your password is only sent to"
          + " your computer. Nothing was sent.");
    }

    if (hasCheck) {
      byte[] der = peek(host, hubPort());
      if (!MessageDigest.isEqual(
          plainCode(checkCode(der)).getBytes(StandardCharsets.US_ASCII),
          wantCheck.getBytes(StandardCharsets.US_ASCII))) {
        throw new Failure("The check code does not match: this is not your computer, or the"
            + " code was mistyped. Nothing was sent.");
      }
      return fingerprint(der);
    }

    if (!wantPin.isEmpty()) {
      byte[] der = peek(host, hubPort());
      String seen = fingerprint(der);
      if (MessageDigest.isEqual(
          seen.getBytes(StandardCharsets.US_ASCII),
          wantPin.getBytes(StandardCharsets.US_ASCII))) {
        return wantPin;
      }
      if (tsName) {
        try {
          return fingerprint(verifySystemTrusted(host, hubPort(), host));
        } catch (Failure ignored) {
          // fall through to the pinned-certificate mismatch error
        }
      }
      throw new Failure("The computer at " + host + " answered with another certificate than"
          + " the one this device trusts. Nothing was sent. If Forge was set up again there,"
          + " enter its 16-character check code (or forget the computer first).");
    }

    return fingerprint(verifySystemTrusted(host, hubPort(), host));
  }

  /**
   * Sign in to an owner Phone Hub (PHONE_AUTH=owner) over home Wi-Fi or Tailscale
   * after verifying the computer's certificate (requires a system-trusted *.ts.net
   * HTTPS cert when called without a check code or pinned fingerprint).
   */
  public static OwnerLogin login(String address, String username, String password) throws Failure {
    return login(address, username, password, null, null);
  }

  /**
   * Sign in to an owner Phone Hub (PHONE_AUTH=owner) over home Wi-Fi or Tailscale
   * using username and password, verifying the server certificate via check code,
   * previously pinned fingerprint, or system-trusted *.ts.net HTTPS before sending
   * any credentials.
   */
  public static OwnerLogin login(String address, String username, String password,
      String check, String trustedFingerprint) throws Failure {
    return login(address, username, password, check, trustedFingerprint, null);
  }

  interface OwnerProof {
    String sign(String pin, String challenge);
  }

  static OwnerLogin login(String address, String username, String password,
      String check, String trustedFingerprint, OwnerProof proof) throws Failure {
    String host = ownerAddress(address);
    if (host == null) {
      throw new Failure("Enter your computer's Wi-Fi address, Forge Link address, or optional .ts.net name.");
    }
    if (username == null || username.trim().isEmpty() || password == null || password.isEmpty()) {
      throw new Failure("Enter both your username and password.");
    }
    String fp = verifyOwnerCertificate(host, check, trustedFingerprint);
    Reply boot = request("GET", host, fp, "/hub/api/bootstrap", null, null, null);
    String pre = boot.cookie(PREAUTH);
    if (boot.status != 200 || pre.isEmpty()) throw new Failure(said(boot));
    if (!"owner".equals(field(boot.body, "mode"))) {
      throw new Failure("That computer is not running owner sign-in mode.");
    }
    boolean remember = proof != null && "p256-v1".equals(field(boot.body, "device_login"));
    String device = remember ? ",\"device\":" + proof.sign(fp, pre) : "";
    String body = "{\"username\":" + quote(username.trim()) + ",\"password\":" + quote(password) + device + "}";
    Reply r = request("POST", host, fp, "/hub/api/login", PREAUTH + "=" + pre, pre, body);
    String token = r.cookie(COOKIE);
    if (r.status != 200 || token.isEmpty()) throw new Failure(said(r));
    String comp = field(r.body, "computer");
    String peersJson = "{}";
    try {
      Reply peers = get(host, fp, "/hub/api/peers", token);
      if (peers.status == 200 && peers.body != null && !peers.body.isEmpty()) peersJson = peers.body;
    } catch (Failure ignored) {
      // single computer works even if peers endpoint is unavailable
    }
    return new OwnerLogin(host, fp, token, comp == null ? "" : comp, peersJson,
        remember && "p256-v1".equals(field(r.body, "device_login")));
  }

  /**
   * Send one file to the computer's inbox (phone/hub.py /hub/api/inbox; the
   * computer's owner allows it per device in Devices, Phones). The body
   * streams from in; length is -1 when unknown. Returns the hub's reply.
   */
  public static Reply upload(String host, String fingerprint, String token, String name,
      InputStream in, long length) throws Failure {
    Reply boot = get(host, fingerprint, "/hub/api/bootstrap", token);
    String csrf = field(boot.body, "csrf");
    if (boot.status == 401 || (boot.status == 200 && csrf == null)) {
      throw new Failure("The computer at " + host + " no longer knows this device. Pair it again on the start page.");
    }
    if (boot.status != 200 || csrf == null) throw new Failure(said(boot));
    HttpsURLConnection c = null;
    try {
      c = open(origin(host) + "/hub/api/inbox?name=" + java.net.URLEncoder.encode(name, "UTF-8"), fingerprint);
      c.setReadTimeout(120_000);
      c.setRequestMethod("POST");
      c.setRequestProperty("Accept", "application/json");
      c.setRequestProperty("Cookie", COOKIE + "=" + token);
      c.setRequestProperty("Origin", origin(host));
      c.setRequestProperty("Content-Type", "application/octet-stream");
      c.setRequestProperty("X-CSRF-Token", csrf);
      c.setDoOutput(true);
      if (length >= 0) c.setFixedLengthStreamingMode(length);
      else c.setChunkedStreamingMode(65536);
      long count = 0;
      try (OutputStream out = c.getOutputStream()) {
        byte[] buf = new byte[65536];
        for (int n; (n = in.read(buf)) > 0; ) {
          count += n;
          // the sharing app's size was wrong, or the file changed while sending
          if (length >= 0 && count > length) throw new Failure(name + " changed while it was being sent. Share it again.");
          out.write(buf, 0, n);
        }
        if (length >= 0 && count != length) throw new Failure(name + " changed while it was being sent. Share it again.");
      } catch (IOException e) {
        // the computer may have refused it part way (too large, no room, not allowed): say its words
        int refused = -1;
        try {
          refused = c.getResponseCode();
        } catch (IOException again) {
          // no answer at all
        }
        if (refused < 400) throw e;
        InputStream back = c.getErrorStream();
        return new Reply(refused, back == null ? "" : read(back), new ArrayList<>());
      }
      int status = c.getResponseCode();
      InputStream back = status >= 400 ? c.getErrorStream() : c.getInputStream();
      return new Reply(status, back == null ? "" : read(back), new ArrayList<>());
    } catch (javax.net.ssl.SSLException e) {
      throw new Failure(wrongCertificate(e)
          ? "The computer at " + host + " answered with another certificate than the one this device paired with."
          : "The secure connection to the computer at " + host + " failed. Try again.");
    } catch (IOException e) {
      throw new Failure("The file could not reach the computer at " + host + ". Check the Wi-Fi and try again.");
    } finally {
      if (c != null) c.disconnect();
    }
  }

  public interface Progress {
    void saved(long count, long total);
  }

  static long number(String json, String key) throws Failure {
    Matcher match = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(\\d+)").matcher(json);
    if (!match.find()) throw new Failure("The computer sent an invalid transfer reply.");
    try { return Long.parseLong(match.group(1)); }
    catch (NumberFormatException error) { throw new Failure("The computer sent an invalid file size."); }
  }

  /** Bounded chunks, durable offsets and the same pinned certificate on every retry. */
  public static Reply uploadResumable(String host, String fingerprint, String token, String name,
      InputStream in, long length, String id, String checksum, Progress progress) throws Failure {
    if (length < 0) return upload(host, fingerprint, token, name, in, length);
    Reply boot = get(host, fingerprint, "/hub/api/bootstrap", token);
    String csrf = field(boot.body, "csrf");
    if (boot.status != 200 || csrf == null) throw new Failure(said(boot));
    Reply state = request("POST", host, fingerprint, "/hub/api/transfers", COOKIE + "=" + token,
        csrf, "{\"id\":" + quote(id) + ",\"name\":" + quote(name) + ",\"size\":" + length + "}");
    // Installed computers on the preceding release still accept the original Send protocol.
    if (state.status == 404) return upload(host, fingerprint, token, name, in, length);
    if (state.status != 200) return state;
    long offset = number(state.body, "offset");
    if (offset > length) throw new Failure("The saved send position is invalid.");
    try {
      long skipped = 0;
      byte[] buffer = new byte[1024 * 1024];
      while (skipped < offset) {
        int count = in.read(buffer, 0, (int) Math.min(buffer.length, offset - skipped));
        if (count < 0) throw new Failure("The original file changed. Share it again.");
        skipped += count;
      }
      progress.saved(offset, length);
      while (offset < length) {
        int count = 0, want = (int) Math.min(buffer.length, length - offset);
        while (count < want) {
          int read = in.read(buffer, count, want - count);
          if (read < 0) throw new Failure("The original file changed. Share it again.");
          count += read;
        }
        byte[] original = java.util.Arrays.copyOf(buffer, count);
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (java.util.zip.GZIPOutputStream gzip = new java.util.zip.GZIPOutputStream(compressed)) {
          gzip.write(original);
        }
        boolean small = compressed.size() < count * 0.9;
        byte[] payload = small ? compressed.toByteArray() : original;
        Reply reply = null;
        Failure failure = null;
        for (int attempt = 0; attempt < 3; attempt++) {
          try {
            reply = sendChunk(host, fingerprint, token, csrf, id, offset, payload,
                fingerprint(original), small ? "gzip" : "identity");
            failure = null;
            if (reply.status < 500) break;
          } catch (Failure error) { failure = error; }
        }
        if (failure != null) throw failure;
        if (reply == null || reply.status != 200) return reply == null ? state : reply;
        long saved = number(reply.body, "offset");
        if (saved != offset + count) throw new Failure("The saved send position is invalid.");
        offset = saved;
        progress.saved(offset, length);
      }
      Reply done = request("POST", host, fingerprint, "/hub/api/transfers/" + id + "/finish",
          COOKIE + "=" + token, csrf, "{}");
      if (done.status == 200 && !checksum.equals(field(done.body, "sha256"))) {
        throw new Failure("The received file checksum differs. The original is still on this device.");
      }
      return done;
    } catch (IOException error) {
      throw new Failure("The file send paused. Share the same file again to resume.");
    }
  }

  static Reply sendChunk(String host, String pin, String token, String csrf, String id,
      long offset, byte[] payload, String digest, String compression) throws Failure {
    HttpsURLConnection connection = null;
    try {
      connection = open(origin(host) + "/hub/api/transfers/" + id + "/chunk?offset=" + offset, pin);
      connection.setRequestMethod("PUT");
      connection.setReadTimeout(120_000);
      connection.setRequestProperty("Cookie", COOKIE + "=" + token);
      connection.setRequestProperty("Origin", origin(host));
      connection.setRequestProperty("X-CSRF-Token", csrf);
      connection.setRequestProperty("Content-Type", "application/octet-stream");
      connection.setRequestProperty("X-Content-SHA256", digest);
      connection.setRequestProperty("X-Forge-Compression", compression);
      connection.setFixedLengthStreamingMode(payload.length);
      connection.setDoOutput(true);
      try (OutputStream out = connection.getOutputStream()) { out.write(payload); }
      int status = connection.getResponseCode();
      InputStream back = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
      return new Reply(status, back == null ? "" : read(back), new ArrayList<>());
    } catch (IOException error) {
      throw new Failure("The secure file send paused. Retry to resume from saved progress.");
    } finally { if (connection != null) connection.disconnect(); }
  }

  /**
   * Home-network addresses near own (this device's IPv4 on the Wi-Fi, its
   * /24) where something takes a connection on the phone link's port. Only
   * a TCP connect: nothing is sent, so a stranger's device learns nothing.
   * The check code still proves which computer an address is.
   */
  public static List<String> scan(byte[] own, int waitMs) {
    return scan(own, waitMs, javax.net.SocketFactory.getDefault());
  }

  /** scan() with the sockets made by `factory` (on Android, the Wi-Fi network's). */
  public static List<String> scan(byte[] own, int waitMs, javax.net.SocketFactory factory) {
    List<String> found = java.util.Collections.synchronizedList(new ArrayList<>());
    if (own == null || own.length != 4) return found;
    String mine = written(own);
    ExecutorService pool = Executors.newFixedThreadPool(48);
    for (int i = 1; i < 255; i++) {
      final byte[] b = {own[0], own[1], own[2], (byte) i};
      final String at = written(b);
      if (at.equals(mine) || homeAddress(at) == null) continue;
      pool.execute(() -> {
        try (java.net.Socket s = factory.createSocket()) {
          s.connect(new InetSocketAddress(InetAddress.getByAddress(b), hubPort()), waitMs);
          found.add(at);
        } catch (IOException e) {
          // nothing there
        }
      });
    }
    pool.shutdown();
    try {
      pool.awaitTermination(waitMs * 8L + 2000, TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    pool.shutdownNow();
    List<String> out = new ArrayList<>(found);
    out.sort((x, y) -> Integer.compare(bytesOf(x)[3] & 0xff, bytesOf(y)[3] & 0xff));
    return out;
  }

  /**
   * The first of these addresses where the computer with this certificate
   * answers, or null (task 1322: a paired computer the router gave a new
   * address is found again by its certificate). A full TLS handshake through
   * the pinned factory, so the address must hold the certificate's private key,
   * not just show a copy of it; nothing is sent after the handshake.
   */
  public static String findPinned(List<String> candidates, String fingerprint) {
    if (fingerprint == null || fingerprint.isEmpty()) return null;
    SSLSocketFactory pin = pinned(fingerprint.toLowerCase(Locale.ROOT));
    for (String at : candidates) {
      byte[] b = bytesOf(at);
      if (b == null && !isTailscaleName(at)) continue;
      java.net.Socket raw = new java.net.Socket();
      try {
        InetSocketAddress target = b != null
            ? new InetSocketAddress(InetAddress.getByAddress(b), hubPort())
            : new InetSocketAddress(at, hubPort());
        raw.connect(target, TIMEOUT);
        raw.setSoTimeout(TIMEOUT);
        try (SSLSocket socket = (SSLSocket) pin.createSocket(raw, at, hubPort(), true)) {
          setSni(socket, at);
          socket.startHandshake();
          return at;
        }
      } catch (IOException | RuntimeException e) {
        try {
          raw.close();
        } catch (IOException ignored) {
          // nothing there, or not this computer
        }
      }
    }
    return null;
  }

  /** GET a hub path as the paired phone. */
  public static Reply get(String host, String fingerprint, String path, String token) throws Failure {
    return request("GET", host, fingerprint, path, COOKIE + "=" + token, null, null);
  }

  /** Sign out: the computer forgets this phone (best effort). */
  public static void signOut(String host, String fingerprint, String token) throws Failure {
    Reply boot = get(host, fingerprint, "/hub/api/bootstrap", token);
    String csrf = field(boot.body, "csrf");
    if (boot.status != 200 || csrf == null) return;
    request("POST", host, fingerprint, "/hub/api/logout", COOKIE + "=" + token, csrf, "{}");
  }

  /** The hub's own words for a refusal ({"detail": ...} or plain text). */
  static String said(Reply r) {
    String detail = field(r.body, "detail");
    if (detail != null && !detail.isEmpty()) return detail;
    String text = r.body == null ? "" : r.body.trim();
    if (!text.isEmpty() && text.length() < 200 && !text.startsWith("{")) return text;
    return "The computer said no (" + r.status + "). Try again with a new code from Devices.";
  }

  /** A top-level string field of a small JSON object (enough for the hub's replies). */
  static String field(String json, String key) {
    if (json == null) return null;
    Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(json);
    if (!m.find()) return null;
    String raw = m.group(1);
    StringBuilder out = new StringBuilder();
    for (int i = 0; i < raw.length(); i++) {
      char ch = raw.charAt(i);
      if (ch != '\\' || i + 1 >= raw.length()) {
        out.append(ch);
        continue;
      }
      char e = raw.charAt(++i);
      if (e == 'u' && i + 4 < raw.length()) {
        out.append((char) Integer.parseInt(raw.substring(i + 1, i + 5), 16));
        i += 4;
      } else {
        out.append(e == 'n' ? '\n' : e == 't' ? '\t' : e);
      }
    }
    return out.toString();
  }

  /** A JSON string literal. */
  public static String quote(String s) {
    StringBuilder out = new StringBuilder("\"");
    for (char ch : s.toCharArray()) {
      if (ch == '"' || ch == '\\') out.append('\\').append(ch);
      else if (ch < 0x20 || ch == 0x2028 || ch == 0x2029) out.append(String.format("\\u%04x", (int) ch));
      else out.append(ch);
    }
    return out.append('"').toString();
  }

  /**
   * The laptop's check of this code (phone/tests/test_apk_link.py):
   *   pair ADDRESS CHECK CODE NAME   prints host, fingerprint and token lines
   *   get HOST FINGERPRINT TOKEN PATH   prints the status and body
   *   signout HOST FINGERPRINT TOKEN
   *   address TEXT   prints the accepted address or "refused"
   *   scan OWN_IPV4   prints the addresses near it that take a phone-link connection
   *   upload HOST FINGERPRINT TOKEN NAME FILE   prints the inbox's status and body
   *   send HOST FINGERPRINT TOKEN FILE   the Send button's resumable upload (task 1817);
   *     -Dforge.test.stopAt=BYTES quits with 3 once that much is saved (a closed app)
   */
  public static void main(String[] args) {
    try {
      switch (args[0]) {
        case "pair":
          Paired p = pair(args[1], args[2], args[3], args[4]);
          System.out.println(p.host + "\n" + p.fingerprint + "\n" + p.token);
          break;
        case "login": {
          String checkArg = args.length > 4 && !"-".equals(args[4]) ? args[4] : null;
          String pinArg = args.length > 5 && !"-".equals(args[5]) ? args[5] : null;
          OwnerLogin ol = login(args[1], args[2], args[3], checkArg, pinArg);
          System.out.println(ol.host + "\n" + ol.fingerprint + "\n" + ol.token + "\n" + ol.peersJson);
          break;
        }
        case "verify-ts": {
          byte[] verified = verifySystemTrusted(args[1], hubPort(), args[2]);
          System.out.println(fingerprint(verified));
          break;
        }
        case "get":
          Reply r = get(args[1], args[2], args[4], args[3]);
          System.out.println(r.status + "\n" + r.body);
          break;
        case "signout":
          signOut(args[1], args[2], args[3]);
          break;
        case "scan":
          for (String at : scan(bytesOf(args[1]), 300)) System.out.println(at);
          break;
        case "upload":
          java.io.File f = new java.io.File(args[5]);
          try (InputStream in = new java.io.FileInputStream(f)) {
            Reply u = upload(args[1], args[2], args[3], args[4], in, f.length());
            System.out.println(u.status + "\n" + u.body);
          } catch (IOException e) {
            System.out.println("failure: " + e.getMessage());
            System.exit(2);
          }
          break;
        case "send": {
          java.io.File file = new java.io.File(args[4]);
          long stopAt = Long.getLong("forge.test.stopAt", -1L);
          try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            try (InputStream source = new java.io.FileInputStream(file)) {
              byte[] block = new byte[1024 * 1024];
              for (int count; (count = source.read(block)) > 0;) digest.update(block, 0, count);
            }
            StringBuilder sum = new StringBuilder();
            for (byte value : digest.digest()) sum.append(String.format("%02x", value & 255));
            String id = fingerprint((file.getName() + "\n" + file.length() + "\n" + sum)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            try (InputStream in = new java.io.FileInputStream(file)) {
              Reply sent = uploadResumable(args[1], args[2], args[3], file.getName(), in,
                  file.length(), id, sum.toString(), (saved, total) -> {
                    System.err.println("saved " + saved + " of " + total);
                    if (stopAt >= 0 && saved >= stopAt) {
                      System.out.println("stopped " + saved);
                      System.exit(3);
                    }
                  });
              System.out.println(sent.status + "\n" + sent.body);
            }
          } catch (IOException | java.security.NoSuchAlgorithmException e) {
            System.out.println("failure: " + e.getMessage());
            System.exit(2);
          }
          break;
        }
        case "find":
          String at = findPinned(java.util.Arrays.asList(args).subList(2, args.length), args[1]);
          System.out.println(at == null ? "none" : at);
          break;
        case "address":
          String a = homeAddress(args[1]);
          System.out.println(a == null ? "refused" : a);
          break;
        default:
          System.exit(64);
      }
    } catch (Failure f) {
      System.out.println("failure: " + f.getMessage());
      System.exit(2);
    }
  }
}
