package app.forge.phone;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Over-the-air updates (Relay task 1316). Forge asks the places a newer build
 * of itself may be: each paired computer (its phone link's GET
 * /hub/api/phone-app, over that computer's pinned certificate and sign-in),
 * the owner's laptop over Tailscale, and the Forge for Android release on
 * GitHub (a forge-android.json beside forge.apk in the latest release). The
 * newest verified release wins. Reuse installed bytes where possible, then
 * verify the complete signed APK and ask Android for install confirmation.
 */
final class Updates {
  static final String PACKAGE = "app.forge.phone";
  static final String SITE_JSON =
      "https://github.com/TANK-12/forge-android/releases/latest/download/forge-android.json";
  static final String SITE_APK = "https://github.com/TANK-12/forge-android/releases/download/";
  static final String HUB_JSON = "/hub/api/phone-app";
  static final long MAX_APK = 200L * 1024 * 1024;
  static final long AUTO_EVERY = 12L * 60 * 60 * 1000;
  static final String DONE = "app.forge.phone.UPDATE_DONE";

  private Updates() {}

  /** Read only the signed text, even for offers restored from preferences. */
  static final class Offer {
    final String kind, host, where, name, sha256, notes, signed, signature;
    final long code, size;
    final String base, patch;
    final long patchSize;
    boolean onSite;

    Offer(Context c, String kind, String host, String where, JSONObject envelope) throws JSONException {
      this.kind = kind;
      this.host = host;
      this.where = where;
      signed = envelope.getString("signed");
      signature = envelope.getString("signature");
      byte[] cert = certificate(c);
      if (cert == null || !ApkDelta.trusted(cert, signed, signature)) throw new JSONException("signature");
      JSONObject release = new JSONObject(signed);
      code = release.getLong("version_code");
      name = release.getString("version_name");
      size = release.getLong("size");
      sha256 = release.getString("sha256");
      notes = release.optString("notes", "");
      if (!PACKAGE.equals(release.getString("package")) || !PACKAGE.equals(c.getPackageName())
          || !ApkDelta.hex(ApkDelta.sha().digest(cert)).equals(release.getString("signer"))
          || !name.matches("[0-9]+(\\.[0-9]+)+") || !sha256.matches("[0-9a-f]{64}")
          || code < 1 || size <= 0 || size > MAX_APK) throw new JSONException("invalid release");
      JSONObject match = null;
      long installed = installedCode(c);
      JSONArray patches = release.optJSONArray("patches");
      if (patches != null) {
        for (int i = 0; i < patches.length(); i++) {
          JSONObject candidate = patches.getJSONObject(i);
          if (candidate.getLong("code") == installed) match = candidate;
        }
      }
      base = match == null ? "" : match.getString("base");
      patch = match == null ? "" : match.getString("sha256");
      patchSize = match == null ? 0 : match.getLong("size");
      if (match != null && (!base.matches("[0-9a-f]{64}") || !patch.matches("[0-9a-f]{64}")
          || patchSize <= 0 || patchSize >= size)) throw new JSONException("invalid patch");
    }

    JSONObject saved() throws JSONException {
      return new JSONObject().put("kind", kind).put("host", host).put("where", where)
          .put("signed", signed).put("signature", signature).put("on_site", onSite);
    }

    static Offer saved(Context c) {
      try {
        JSONObject value = new JSONObject(prefs(c).getString("update_offer", "{}"));
        Offer offer = new Offer(c, value.getString("kind"), value.optString("host"), value.optString("where"), value);
        offer.onSite = value.optBoolean("on_site");
        return offer.code > installedCode(c) && !refused(c).contains(offer.sha256) ? offer : null;
      } catch (JSONException e) {
        return null;
      }
    }

    File file(Context c) {
      return new File(directory(c), sha256 + ".apk");
    }

    String mode(Context c) {
      if (file(c).length() == size) return "ready";
      if (patch.isEmpty() || patch.equals(prefs(c).getString("update_full", ""))) return "full";
      return "delta";
    }

    File part(Context c, String mode) {
      return new File(directory(c), ("delta".equals(mode) ? patch : sha256) + ".part");
    }

    long bytes(String mode) {
      return "delta".equals(mode) ? patchSize : "ready".equals(mode) ? 0 : size;
    }

    JSONObject display(Context c) throws JSONException {
      String mode = mode(c);
      long total = bytes(mode);
      return new JSONObject().put("where", where).put("version_name", name).put("size", size)
          .put("notes", notes).put("sha256", sha256).put("mode", mode).put("transfer", total)
          .put("saved", Math.min(total, part(c, mode).length()));
    }
  }

  /** Something that stopped a check or an update, in words for the person. */
  static final class Stop extends Exception {
    final boolean badFile; // the file itself was wrong, not a dropped line: skip that build next time

    Stop(String words) {
      this(words, false);
    }

    Stop(String words, boolean badFile) {
      super(words);
      this.badFile = badFile;
    }
  }

  /** Builds whose file was wrong once (by SHA-256): a check passes them over for another source's. */
  static Set<String> refused(Context c) {
    return new HashSet<>(prefs(c).getStringSet("update_refused", new HashSet<>()));
  }

  static void refuse(Context c, Offer o) {
    Set<String> s = refused(c);
    s.add(o.sha256);
    prefs(c).edit().putStringSet("update_refused", s).remove("update_offer").apply();
  }

  @SuppressWarnings("deprecation")
  static byte[] certificate(Context c) {
    int flags = Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
    try {
      Set<Signature> keys = signers(c.getPackageManager().getPackageInfo(c.getPackageName(), flags));
      return keys.size() == 1 ? keys.iterator().next().toByteArray() : null;
    } catch (PackageManager.NameNotFoundException e) {
      return null;
    }
  }

  static SharedPreferences prefs(Context c) {
    return c.getSharedPreferences("forge", Context.MODE_PRIVATE);
  }

  @SuppressWarnings("deprecation")
  static long installedCode(Context c) {
    try {
      PackageInfo p = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
      return Build.VERSION.SDK_INT >= 28 ? p.getLongVersionCode() : p.versionCode;
    } catch (PackageManager.NameNotFoundException e) {
      return 0;
    }
  }

  /** Installed over an older Forge (rather than fresh), as Android counts it. */
  static boolean updatedOver(Context c) {
    try {
      PackageInfo p = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
      return p.lastUpdateTime > p.firstInstallTime;
    } catch (PackageManager.NameNotFoundException e) {
      return false;
    }
  }

  static String installedName(Context c) {
    try {
      return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
    } catch (PackageManager.NameNotFoundException e) {
      return "";
    }
  }

  /** One paired computer to ask: its address, pinned certificate, sign-in, name, and optional Forge Link coordinates. */
  static final class Computer {
    final String host, pin, token, name, linkPeer, linkPub, linkRv;
    final List<String> linkEndpoints;

    Computer(String host, String pin, String token, String name) {
      this(host, pin, token, name, "", "", "", null);
    }

    Computer(String host, String pin, String token, String name,
        String linkPeer, String linkPub, String linkRv) {
      this(host, pin, token, name, linkPeer, linkPub, linkRv, null);
    }

    Computer(String host, String pin, String token, String name,
        String linkPeer, String linkPub, String linkRv, List<String> linkEndpoints) {
      this.host = host;
      this.pin = pin;
      this.token = token;
      this.name = name;
      this.linkPeer = linkPeer == null ? "" : linkPeer;
      this.linkPub = linkPub == null ? "" : linkPub;
      this.linkRv = (linkRv == null || linkRv.isEmpty()) ? ForgeLink.DEFAULT_RENDEZVOUS : linkRv;
      this.linkEndpoints = linkEndpoints == null ? java.util.Collections.emptyList() : linkEndpoints;
    }
  }

  private static String ensureTunnelHost(Context c, Computer pc) {
    if (pc.linkPeer.isEmpty() || pc.linkPub.isEmpty()) return null;
    try {
      ForgeLink.PeerTunnel t = ForgeLink.activeTunnel(pc.linkPeer);
      if (t == null) {
        ForgeLink.Identity id = ForgeLinkService.loadOrCreateIdentity(c);
        t = new ForgeLink.PeerTunnel(id, pc.linkPeer, pc.linkPub, pc.linkRv, pc.linkEndpoints, true);
        t.connect(8000, false);
        t.exposeTcpIfNeeded(Link.HUB_PORT);
      }
      return t.loopbackIp;
    } catch (IOException ignored) {
      return null;
    }
  }

  /**
   * Ask every source (on a background thread). The newest build above this
   * one, or null; what each source said lands in said (for the page).
   */
  static Offer check(Context c, List<Computer> computers, String owner, String ownerCookie,
      List<String> said) {
    long have = installedCode(c);
    List<Offer> found = new ArrayList<>();
    for (Computer pc : computers) {
      String where = pc.name.isEmpty() ? pc.host : pc.name;
      if (pc.token.isEmpty()) {
        said.add(where + ": not signed in");
        continue;
      }
      try {
        Link.Reply r = Link.get(pc.host, pc.pin, HUB_JSON, pc.token);
        found.add(offer(c, r.status, r.body, "computer", pc.host, where, said));
      } catch (Link.Failure f) {
        String via = ensureTunnelHost(c, pc);
        if (via != null) {
          try {
            Link.Reply r = Link.get(via, pc.pin, HUB_JSON, pc.token);
            ForgeLink.PeerTunnel tun = ForgeLink.activeTunnel(pc.linkPeer);
            boolean relayed = tun != null && "relay".equals(tun.currentPath());
            String tag = relayed ? " (Forge Link relay)" : " (Forge Link)";
            found.add(offer(c, r.status, r.body, "computer", pc.host, where + tag, said));
            continue;
          } catch (Link.Failure ignored) {
            // fall through to unreachable note
          }
        }
        said.add(where + ": does not answer");
      }
    }
    if (!owner.isEmpty() && ownerCookie != null && !ownerCookie.isEmpty()) {
      try {
        HttpsURLConnection h = web("https://" + owner + ":" + Link.HUB_PORT + HUB_JSON, false);
        h.setRequestProperty("Cookie", ownerCookie);
        found.add(offer(c, h.getResponseCode(), body(h), "owner", owner, "your laptop", said));
      } catch (IOException e) {
        said.add("your laptop: does not answer");
      }
    }
    try {
      HttpsURLConnection h = web(SITE_JSON, true);
      found.add(offer(c, h.getResponseCode(), body(h), "site", "", "the Forge release site", said));
    } catch (IOException e) {
      said.add("the Forge release site: not reachable");
    }
    Set<String> refused = refused(c);
    Offer best = null;
    for (Offer o : found) {
      if (o == null || o.code <= have) continue;
      if (refused.contains(o.sha256)) {
        said.add(o.where + ": its " + o.name + " was refused before, so it is skipped");
        continue;
      }
      // Prefer direct LAN, direct Forge Link, or GitHub Releases over a rate-limited
      // control-only relay when both offer the same version (large 75+ MB APKs).
      boolean oRelayedBulk = o.where.contains("(Forge Link relay)") && o.size > 512 * 1024;
      boolean bestRelayedBulk = best != null && best.where.contains("(Forge Link relay)") && best.size > 512 * 1024;
      if (best == null || o.code > best.code || (o.code == best.code && bestRelayedBulk && !oRelayedBulk)) {
        best = o;
      }
    }
    boolean current = false;
    for (Offer o : found) {
      if (o == null) continue;
      if (o.code == have) current = true;
      if (best != null && !"site".equals(best.kind) && "site".equals(o.kind)
          && best.sha256.equals(o.sha256) && best.patch.equals(o.patch)) best.onSite = true;
    }
    prefs(c).edit().putBoolean("update_current", current && best == null).apply();
    return best;
  }

  static Offer offer(Context c, int status, String body, String kind, String host, String where, List<String> said) {
    if (status == 404) {
      said.add(where + ": has no phone build");
      return null;
    }
    if (status != 200) {
      said.add(where + ": answered " + status);
      return null;
    }
    try {
      JSONObject o = new JSONObject(body);
      if (o.optBoolean("none")) {
        said.add(where + ": has no phone build");
        return null;
      }
      Offer got = new Offer(c, kind, host, where, o);
      said.add(where + ": has " + got.name);
      return got;
    } catch (JSONException e) {
      said.add(where + ": could not verify the release");
      return null;
    }
  }

  /** A plain https request (the owner's laptop over Tailscale, the release site): system trust. */
  static HttpsURLConnection web(String url, boolean redirects) throws IOException {
    URL u = new URL(url);
    if (!"https".equals(u.getProtocol())) throw new IOException("not https");
    HttpsURLConnection h = (HttpsURLConnection) u.openConnection();
    h.setInstanceFollowRedirects(redirects); // https to https only, by HttpURLConnection's own rule
    h.setUseCaches(false);
    h.setConnectTimeout(Link.TIMEOUT);
    h.setReadTimeout(Link.TIMEOUT * 2);
    h.setRequestProperty("Accept", "application/json");
    return h;
  }

  static String body(HttpsURLConnection h) throws IOException {
    try {
      int code = h.getResponseCode();
      InputStream in = code >= 400 ? h.getErrorStream() : h.getInputStream();
      return in == null ? "" : Link.read(in);
    } finally {
      h.disconnect();
    }
  }

  static File directory(Context c) {
    return new File(c.getCacheDir(), "update");
  }

  /** Only this updater's own temporary files, never wallpaper or application storage. */
  static void clean(Context c, File keep) {
    File[] files = directory(c).listFiles();
    if (files == null) return;
    for (File file : files) {
      if (!file.equals(keep) && file.getName().matches("forge\\.apk|[0-9a-f]{64}\\.(part|apk|tmp)")) {
        file.delete();
      }
    }
  }

  /** URLs are derived locally. Never forward paired credentials to a release URL. */
  static HttpsURLConnection open(Context c, Offer o, Computer pc, String cookie, String name)
      throws IOException {
    HttpsURLConnection request;
    String path = HUB_JSON + "/" + name;
    if ("computer".equals(o.kind)) {
      if (pc == null || pc.token.isEmpty()) throw new IOException("No longer paired");
      String host = pc.host;
      if (o.where.contains("(Forge Link") || host.startsWith("127.42.")) {
        String via = ensureTunnelHost(c, pc);
        if (via != null) host = via;
      }
      request = Link.open(Link.origin(host) + path, pc.pin);
      request.setRequestProperty("Cookie", Link.COOKIE + "=" + pc.token);
    } else if ("owner".equals(o.kind)) {
      if (cookie == null || cookie.isEmpty()) throw new IOException("Not signed in");
      request = web("https://" + o.host + ":" + Link.HUB_PORT + path, false);
      request.setRequestProperty("Cookie", cookie);
    } else if ("site".equals(o.kind)) {
      request = web(SITE_APK + "v" + o.name + "/" + name, true);
    } else {
      throw new IOException("Unknown source");
    }
    request.setRequestProperty("Accept", "application/octet-stream");
    return request;
  }

  /** A failed delta never authorizes a full transfer. The next tap must name that choice. */
  static File fetch(Context c, Offer o, String mode, Computer pc, String cookie, ApkDelta.Progress progress)
      throws Stop {
    if (!mode.equals(o.mode(c)) || o.code <= installedCode(c)) {
      throw new Stop("The available update changed. Check the size and try again.");
    }
    File dir = directory(c), ready = o.file(c), part = o.part(c, mode);
    if (!dir.isDirectory() && !dir.mkdirs()) throw new Stop("No space for this update.");
    if ("ready".equals(mode)) {
      vet(c, ready, o);
      return ready;
    }
    boolean delta = "delta".equals(mode);
    File base = new File(c.getApplicationInfo().sourceDir);
    File output = delta ? new File(dir, o.sha256 + ".tmp") : part;
    clean(c, part);
    long needed = o.bytes(mode) - part.length() + (delta ? o.size : 0);
    if (dir.getUsableSpace() < needed + (8L << 20)) throw new Stop("Free some space and try again.");
    try {
      if (delta && !o.base.equals(ApkDelta.hash(base))) throw new ApkDelta.Invalid("Different base");
      String name = delta ? o.patch + ".fdp" : "forge.apk";
      try {
        ApkDelta.download(part, o.bytes(mode), delta ? o.patch : o.sha256,
            () -> open(c, o, pc, cookie, name), progress);
      } catch (ApkDelta.Missing e) {
        if (!delta || !o.onSite) throw e;
        // An older hub can lack the patch route. Only retry the very same signed patch.
        ApkDelta.download(part, o.patchSize, o.patch,
            () -> web(SITE_APK + "v" + o.name + "/" + name, true), progress);
      }
      if (delta) ApkDelta.apply(base, part, output, o.size);
      if (delta && (output.length() != o.size || !o.sha256.equals(ApkDelta.hash(output)))) {
        throw new ApkDelta.Invalid("Reconstruction failed");
      }
      if (!output.renameTo(ready)) throw new IOException("Could not keep update");
      if (delta) part.delete();
    } catch (ApkDelta.Invalid e) {
      part.delete();
      if (!delta) throw new Stop("The full update was unavailable or damaged. Check for updates again.");
      prefs(c).edit().putString("update_full", o.patch).apply();
      throw new Stop("The small update was unavailable or could not be verified. Nothing was installed.");
    } catch (IOException e) {
      throw new Stop("The update paused. Check your connection and storage, then try again.");
    } finally {
      if (delta) output.delete();
    }
    vet(c, ready, o);
    return ready;
  }

  /** Android's own reading of the file: this app, a newer version, the same signing key. */
  @SuppressWarnings("deprecation")
  static void vet(Context c, File apk, Offer offer) throws Stop {
    try {
      if (apk.length() != offer.size || !offer.sha256.equals(ApkDelta.hash(apk))) {
        apk.delete();
        throw new Stop("The saved update changed. Please try again.");
      }
    } catch (IOException e) {
      throw new Stop("Could not read the saved update. Try again.");
    }
    PackageManager pm = c.getPackageManager();
    int flags = Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
    PackageInfo got = pm.getPackageArchiveInfo(apk.getPath(), flags);
    if (got == null) throw new Stop("The update is not an app Android can read.", true);
    if (!c.getPackageName().equals(got.packageName)) throw new Stop("The update is another app, not Forge.", true);
    long code = Build.VERSION.SDK_INT >= 28 ? got.getLongVersionCode() : got.versionCode;
    if (code != offer.code || !offer.name.equals(got.versionName) || code <= installedCode(c)) {
      throw new Stop("This file is not the expected newer version of Forge.", true);
    }
    Set<Signature> theirs = signers(got), ours;
    try {
      ours = signers(pm.getPackageInfo(c.getPackageName(), flags));
    } catch (PackageManager.NameNotFoundException e) {
      ours = new HashSet<>();
    }
    // Android refuses another key anyway; said here first, in plain words
    if (ours.isEmpty() || !theirs.equals(ours)) {
      throw new Stop("The update is signed by someone else, so Android would not put it over this Forge.", true);
    }
  }

  @SuppressWarnings("deprecation")
  static Set<Signature> signers(PackageInfo p) {
    Signature[] all = null;
    if (Build.VERSION.SDK_INT >= 28 && p.signingInfo != null) all = p.signingInfo.getApkContentsSigners();
    else if (p.signatures != null) all = p.signatures;
    return all == null ? new HashSet<>() : new HashSet<>(Arrays.asList(all));
  }

  /** Hand the checked file to Android's package installer; Done hears how it went. */
  static void install(Context c, File apk) throws Stop {
    PackageInstaller installer = c.getPackageManager().getPackageInstaller();
    PackageInstaller.SessionParams params =
        new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
    params.setAppPackageName(c.getPackageName());
    params.setSize(apk.length());
    if (Build.VERSION.SDK_INT >= 31) {
      params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED);
    }
    int id;
    try {
      id = installer.createSession(params);
    } catch (IOException | RuntimeException e) {
      throw new Stop("Android's installer is busy. Try again in a moment.");
    }
    try (PackageInstaller.Session s = installer.openSession(id)) {
      try (OutputStream out = s.openWrite("forge.apk", 0, apk.length()); InputStream in = new FileInputStream(apk)) {
        Main.copy(in, out);
        s.fsync(out);
      }
      Intent done = new Intent(c, Done.class).setAction(DONE);
      int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
      s.commit(PendingIntent.getBroadcast(c, id, done, flags).getIntentSender());
    } catch (IOException | RuntimeException e) {
      try {
        installer.abandonSession(id);
      } catch (RuntimeException ignored) {
        // already gone
      }
      throw new Stop("The update could not be handed to Android's installer.");
    }
  }

  /** What Android's installer says: ask the person to confirm, or how it ended. */
  public static final class Done extends BroadcastReceiver {
    static volatile Main page;
    static volatile boolean front; // Forge on screen: Android lets it show the install question
    static volatile Intent pending; // the question, kept for when Forge is open again

    @Override
    public void onReceive(Context c, Intent intent) {
      int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
      if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
        Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
        if (confirm != null) {
          confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
          if (!front) {
            // Android quietly blocks a question from an app out of sight; asked on return
            pending = confirm;
            tell("{\"update\":\"confirm\"}");
            return;
          }
          try {
            c.startActivity(confirm);
            tell("{\"update\":\"confirm\"}");
            return;
          } catch (RuntimeException e) {
            // falls through to the words below
          }
        }
        tell("{\"update\":\"failed\",\"error\":\"Android did not show its install question. Try again.\"}");
        return;
      }
      pending = null;
      if (status == PackageInstaller.STATUS_SUCCESS) {
        clean(c, null);
        tell("{\"update\":\"installed\"}");
        return;
      }
      String why;
      switch (status) {
        case PackageInstaller.STATUS_FAILURE_ABORTED:
          why = "The update was cancelled. Forge stays as it is.";
          break;
        case PackageInstaller.STATUS_FAILURE_CONFLICT:
        case PackageInstaller.STATUS_FAILURE_INCOMPATIBLE:
          why = "Android would not put this build over Forge (another signing key or an older Android).";
          break;
        case PackageInstaller.STATUS_FAILURE_STORAGE:
          why = "This device has no room for the update.";
          break;
        default:
          why = "Android's installer stopped the update.";
      }
      tell("{\"update\":\"failed\",\"error\":" + Link.quote(why) + "}");
    }

    static void tell(String json) {
      Main m = page;
      if (m != null) m.answer(json);
    }
  }
}
