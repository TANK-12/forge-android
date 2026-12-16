package app.forge.phone;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.ConnectivityManager;
import android.net.Uri;
import android.util.Log;
import app.forge.look.Themes;
import app.forge.phone.WallpaperPacks.HttpStatusException;
import app.forge.phone.WallpaperPacks.Pack;
import app.forge.phone.WallpaperPacks.Picture;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * App-scoped local wallpaper library, cloud pack downloader and GitHub repo
 * importer for standalone Android runs (shared by both Forge for Android
 * offline mode and standalone forge-wallpapers.apk — Relay task 2156).
 *
 * Serves the exact same JSON shapes that apps/wallpapers/static/app.js expects
 * from apps/wallpapers/web_app.py so one frontend codebase works everywhere.
 */
final class WallpapersStore {
  private static final String TAG = "ForgeWallpapers";
  private static final String PREFS = "forge_wallpapers_store";
  private static final String KEY_DOWNLOADS = "pack_downloads";
  private static final String KEY_FAVS = "favourites";
  private static final String KEY_REPOS = "github_repos";
  private static final String KEY_CURRENT = "current_wall";
  private static final String CLOUD_MANIFEST =
      "https://raw.githubusercontent.com/TANK-12/forge-wallpapers/main/manifest.json";
  static final int MAX_IMAGE_BYTES = 100 * 1024 * 1024;
  private static final long MAX_ZIP_BYTES = 4L * 1024 * 1024 * 1024;
  private static final long MAX_DECOMPRESSED_BYTES = 6L * 1024 * 1024 * 1024;
  private static final int MAX_REPO_IMAGES = 10_000;
  private static final long MIN_FREE_STORAGE_BYTES = 150L * 1024 * 1024;
  private static final int CONNECT_TIMEOUT_MS = 12_000;
  private static final int READ_TIMEOUT_MS = 25_000;
  private static final long STALL_TIMEOUT_MS = 35_000L;
  private static final long TOTAL_JOB_TIMEOUT_MS = 30L * 60_000L;
  private static final int DHASH_MAX_DIST = 4;
  private static final Pattern GH_REPO_RE =
      Pattern.compile("(?:https?://github\\.com/)?([A-Za-z0-9._-]+)/([A-Za-z0-9._-]+?)(?:\\.git)?(?:/.*)?$");
  private static final Pattern VARIANT_RE =
      Pattern.compile("^(.*?)[-_](phone|tablet|pc|desktop|mobile)(?:[-_](landscape|portrait))?$",
          Pattern.CASE_INSENSITIVE);

  private static volatile WallpapersStore instance;

  static WallpapersStore get(Context context) {
    if (instance == null) {
      synchronized (WallpapersStore.class) {
        if (instance == null) {
          instance = new WallpapersStore(context.getApplicationContext());
        }
      }
    }
    return instance;
  }

  private static final class JobState extends WallpaperPacks.Job {
    boolean scheduled;
    boolean restored;

    JSONObject toJson() throws JSONException {
      return new JSONObject()
          .put("state", state)
          .put("done", done)
          .put("total", total)
          .put("saved", saved)
          .put("problem", problem);
    }
  }

  /** Enforces a hard byte cap and cancellation flag directly on the HTTP stream. */
  private static final class CappedInputStream extends FilterInputStream {
    private final long maxBytes;
    private final AtomicBoolean stop;
    private long readBytes = 0;

    CappedInputStream(InputStream in, long maxBytes, AtomicBoolean stop) {
      super(in);
      this.maxBytes = maxBytes;
      this.stop = stop;
    }

    @Override public int read() throws IOException {
      if (stop.get()) throw new IOException("stopped");
      int b = super.read();
      if (b >= 0 && ++readBytes > maxBytes) throw new IOException("download exceeded size cap");
      return b;
    }

    @Override public int read(byte[] b, int off, int len) throws IOException {
      if (stop.get()) throw new IOException("stopped");
      int n = super.read(b, off, len);
      if (n > 0) {
        readBytes += n;
        if (readBytes > maxBytes) throw new IOException("download exceeded size cap");
      }
      return n;
    }

    long bytesRead() {
      return readBytes;
    }
  }

  private final Context app;
  private final File rootDir;
  private final File hashCacheFile;
  private final SharedPreferences prefs;
  private final Map<String, JobState> jobs = new LinkedHashMap<>();
  private final ExecutorService workers = Executors.newFixedThreadPool(2);
  private final ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor();
  private final Map<String, String[]> hashCache = new ConcurrentHashMap<>();
  private final Map<String, Set<String>> duplicateAliases = new ConcurrentHashMap<>();
  private volatile boolean hashCacheLoaded = false;
  private volatile boolean hashCacheDirty = false;
  private volatile Catalogue catalogue;
  private volatile long cloudFetchedAt = 0;
  private volatile String cloudManifestStatus = "unknown"; // ok, missing, offline, unknown

  private WallpapersStore(Context context) {
    app = context.getApplicationContext();
    rootDir = new File(app.getFilesDir(), "wallpapers");
    rootDir.mkdirs();
    hashCacheFile = new File(rootDir, ".content_hashes.json");
    prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    restoreDownloads();
  }

  File rootDir() {
    return rootDir;
  }

  /** Read favourites set from SharedPreferences. */
  Set<String> favourites() {
    Set<String> out = new HashSet<>();
    String raw = prefs.getString(KEY_FAVS, "[]");
    try {
      JSONArray a = new JSONArray(raw);
      for (int i = 0; i < a.length(); i++) {
        String s = a.optString(i, "");
        if (!s.isEmpty()) out.add(s);
      }
    } catch (JSONException ignored) {
    }
    return out;
  }

  synchronized Set<String> setFavourite(String name, boolean on) {
    Set<String> favs = favourites();
    if (name != null && !name.isEmpty()) {
      if (on) {
        favs.add(name);
      } else {
        favs.remove(name);
        Set<String> aliases = duplicateAliases.get(name);
        if (aliases != null) favs.removeAll(aliases);
      }
    }
    saveFavouritesLocked(favs);
    return favs;
  }

  private synchronized void saveFavouritesLocked(Set<String> favs) {
    JSONArray a = new JSONArray();
    for (String s : favs) a.put(s);
    prefs.edit().putString(KEY_FAVS, a.toString()).apply();
  }

  void setCurrent(String name) {
    if (name != null) prefs.edit().putString(KEY_CURRENT, name).apply();
  }

  String current() {
    return prefs.getString(KEY_CURRENT, "");
  }

  private static boolean isImageName(String name) {
    String low = name.toLowerCase(Locale.US);
    return low.endsWith(".jpg") || low.endsWith(".jpeg")
        || low.endsWith(".png") || low.endsWith(".webp");
  }

  private static boolean hasImageMagic(byte[] head) {
    if (head == null || head.length < 12) return false;
    if ((head[0] & 0xff) == 0xff && (head[1] & 0xff) == 0xd8 && (head[2] & 0xff) == 0xff) return true;
    if ((head[0] & 0xff) == 0x89 && head[1] == 'P' && head[2] == 'N' && head[3] == 'G') return true;
    if (head[0] == 'R' && head[1] == 'I' && head[2] == 'F' && head[3] == 'F'
        && head[8] == 'W' && head[9] == 'E' && head[10] == 'B' && head[11] == 'P') return true;
    return false;
  }

  private static boolean isAllowedRemoteHost(String urlStr) {
    if (urlStr == null || !urlStr.startsWith("https://")) return false;
    Uri u = Uri.parse(urlStr);
    String host = u.getHost();
    if (host == null) return false;
    String low = host.toLowerCase(Locale.US);
    return "raw.githubusercontent.com".equals(low)
        || "github.com".equals(low)
        || "codeload.github.com".equals(low);
  }

  private static List<String> colourHints(String name) {
    String low = name.toLowerCase(Locale.US);
    List<String> tags = new ArrayList<>();
    if (low.contains("crimson") || low.contains("red") || low.contains("rose") || low.contains("ruby") || low.contains("ember")) tags.add("red");
    if (low.contains("peach") || low.contains("gold") || low.contains("amber") || low.contains("orange") || low.contains("sunset") || low.contains("autumn")) tags.add("orange");
    if (low.contains("yellow") || low.contains("sun")) tags.add("yellow");
    if (low.contains("green") || low.contains("emerald") || low.contains("forest") || low.contains("jade") || low.contains("mint")) tags.add("green");
    if (low.contains("cyan") || low.contains("teal") || low.contains("aqua") || low.contains("ice")) tags.add("cyan");
    if (low.contains("blue") || low.contains("midnight") || low.contains("cobalt") || low.contains("ocean") || low.contains("night")) tags.add("blue");
    if (low.contains("purple") || low.contains("violet") || low.contains("lavender") || low.contains("amethyst")) tags.add("purple");
    if (low.contains("pink") || low.contains("sakura") || low.contains("cherry") || low.contains("blossom")) tags.add("pink");
    if (low.contains("rainbow") || low.contains("prism") || low.contains("neon") || low.contains("aurora")) tags.add("rainbow");
    if (low.contains("dark") || low.contains("black") || low.contains("obsidian") || low.contains("shadow") || low.contains("noir")) tags.add("dark");
    return tags;
  }

  private static JSONArray colourFamiliesJson() throws JSONException {
    String[][] fams = {
        {"red", "Crimson / Red", "#e04856"},
        {"orange", "Gold / Peach", "#f0a054"},
        {"yellow", "Yellow", "#e8cf58"},
        {"green", "Green", "#4ec77a"},
        {"cyan", "Cyan / Teal", "#46c2d4"},
        {"blue", "Blue", "#5a93f0"},
        {"purple", "Purple", "#9c70f0"},
        {"pink", "Pink", "#e87db4"},
        {"rainbow", "Rainbow", "linear-gradient(135deg,#e04856,#f0a054,#4ec77a,#5a93f0,#9c70f0)"},
        {"dark", "Dark", "#3a4052"},
    };
    JSONArray arr = new JSONArray();
    for (String[] f : fams) {
      arr.put(new JSONObject().put("id", f[0]).put("label", f[1]).put("swatch", f[2]));
    }
    return arr;
  }

  private static String prettyFolder(String folder) {
    if ("themes".equals(folder)) return "Forge Themes";
    if ("my-picks".equals(folder)) return "My Picks";
    String s = folder.replaceFirst("^\\d{4}-\\d{2}-\\d{2}-", "").replace('-', ' ').replace('_', ' ').trim();
    if (s.isEmpty()) return folder;
    StringBuilder out = new StringBuilder();
    for (String part : s.split("\\s+")) {
      if (part.isEmpty()) continue;
      if (out.length() > 0) out.append(' ');
      out.append(Character.toUpperCase(part.charAt(0))).append(part.substring(1));
    }
    return out.toString();
  }

  /** Build the /api/wallpapers response from bundled Forge themes + local downloaded packs,
   *  deduplicated across all sources by content hash (SHA-256 + perceptual dHash). */
  JSONObject wallpapersJson() throws JSONException {
    Set<String> favs = favourites();
    List<JSONObject> rows = new ArrayList<>();
    Map<String, Integer> rawFolderCounts = new LinkedHashMap<>();

    scanLocalDir(rootDir, "", favs, rows, rawFolderCounts);

    for (Themes.Theme t : Themes.all(app)) {
      if (t.wall == null || t.wall.isEmpty()) continue;
      String name = "themes/" + new File(t.wall).getName();
      int[] dims = probeAssetDims(t.wall);
      JSONObject row = new JSONObject()
          .put("name", name)
          .put("label", t.label)
          .put("kind", "picture")
          .put("section", "themes")
          .put("folder", "themes")
          .put("width", dims[0])
          .put("height", dims[1])
          .put("bytes", dims[2])
          .put("mtime", 1700000000L)
          .put("favourite", favs.contains(name))
          .put("picked", false)
          .put("small", false)
          .put("colors", new JSONArray(colourHints(t.label + " " + t.wall)));
      rows.add(row);
    }

    int duplicatesHidden = deduplicateRows(rows);
    attachVariants(rows);

    Map<String, Integer> folderCounts = new LinkedHashMap<>();
    int uniqueCount = 0;
    for (JSONObject r : rows) {
      if (r.has("duplicate_of") && !r.isNull("duplicate_of")) continue;
      if (r.has("variant_of") && !r.isNull("variant_of")) continue;
      uniqueCount++;
      String folder = r.optString("folder", "");
      if (!folder.isEmpty()) {
        folderCounts.put(folder, folderCounts.getOrDefault(folder, 0) + 1);
      }
    }

    JSONArray wallpapersArr = new JSONArray();
    for (JSONObject r : rows) wallpapersArr.put(r);

    JSONArray foldersArr = new JSONArray();
    for (Map.Entry<String, Integer> e : folderCounts.entrySet()) {
      foldersArr.put(new JSONObject()
          .put("id", e.getKey())
          .put("label", prettyFolder(e.getKey()))
          .put("count", e.getValue()));
    }

    JSONArray sectionsArr = new JSONArray();
    sectionsArr.put(new JSONObject().put("id", "picks").put("label", "My picks").put("about", "Imported or downloaded sets"));
    sectionsArr.put(new JSONObject().put("id", "themes").put("label", "Forge themes").put("about", "Built-in Forge wallpapers"));
    sectionsArr.put(new JSONObject().put("id", "stills").put("label", "Wallpapers").put("about", "Downloaded packs and repos"));

    return new JSONObject()
        .put("wallpapers", wallpapersArr)
        .put("moving", new JSONArray())
        .put("sections", sectionsArr)
        .put("folders", foldersArr)
        .put("colour_families", colourFamiliesJson())
        .put("monitors", new JSONArray())
        .put("monitor_wallpapers", new JSONObject())
        .put("forge", current())
        .put("desktop", current())
        .put("desktop_path", "")
        .put("forge_follows_desktop", false)
        .put("live", "")
        .put("folder", "On this device")
        .put("unique_count", uniqueCount)
        .put("duplicates_hidden", duplicatesHidden)
        .put("index", new JSONObject().put("running", false).put("done", uniqueCount).put("total", rows.size()).put("error", ""));
  }

  // --- Cross-source content-hash deduplication (SHA-256 + 64-bit dHash) ------

  private synchronized void ensureHashCacheLoaded() {
    if (hashCacheLoaded) return;
    hashCacheLoaded = true;
    if (!hashCacheFile.isFile()) return;
    try (InputStream in = new FileInputStream(hashCacheFile)) {
      byte[] raw = readAll(in, 4 * 1024 * 1024);
      JSONObject doc = new JSONObject(new String(raw, StandardCharsets.UTF_8));
      Iterator<String> it = doc.keys();
      while (it.hasNext()) {
        String k = it.next();
        JSONObject v = doc.optJSONObject(k);
        if (v != null) {
          hashCache.put(k, new String[] {v.optString("sha256", ""), v.optString("dhash", "")});
        }
      }
    } catch (Exception ignored) {
    }
  }

  private synchronized void flushHashCache() {
    if (!hashCacheDirty) return;
    hashCacheDirty = false;
    try {
      JSONObject doc = new JSONObject();
      for (Map.Entry<String, String[]> e : hashCache.entrySet()) {
        String[] pair = e.getValue();
        doc.put(e.getKey(), new JSONObject().put("sha256", pair[0]).put("dhash", pair[1]));
      }
      File tmp = new File(rootDir, ".content_hashes.json.tmp");
      try (FileOutputStream fos = new FileOutputStream(tmp)) {
        fos.write(doc.toString().getBytes(StandardCharsets.UTF_8));
      }
      if (!tmp.renameTo(hashCacheFile)) {
        tmp.delete();
      }
    } catch (Exception ignored) {
    }
  }

  private String[] hashesForRow(JSONObject row) {
    ensureHashCacheLoaded();
    String name = row.optString("name", "");
    String cacheKey = name.startsWith("themes/")
        ? "asset:" + name
        : "local:" + name + "|" + row.optLong("bytes", 0) + "|" + row.optLong("mtime", 0);
    String[] cached = hashCache.get(cacheKey);
    if (cached != null && !cached[0].isEmpty()) return cached;

    String sha = "";
    try (InputStream in = openImageStream(name)) {
      if (in != null) sha = sha256Hex(in);
    } catch (IOException ignored) {
    }
    String dhash = computeDHashHex(name);
    String[] pair = new String[] {sha, dhash};
    if (!sha.isEmpty()) {
      hashCache.put(cacheKey, pair);
      hashCacheDirty = true;
    }
    return pair;
  }

  private static String sha256Hex(InputStream in) throws IOException {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      byte[] buf = new byte[32768];
      int n;
      while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
      byte[] digest = md.digest();
      StringBuilder sb = new StringBuilder(digest.length * 2);
      for (byte b : digest) sb.append(String.format(Locale.US, "%02x", b & 0xff));
      return sb.toString();
    } catch (NoSuchAlgorithmException e) {
      return "";
    }
  }

  private static String sha256File(File f) {
    try (InputStream in = new FileInputStream(f)) {
      return sha256Hex(in);
    } catch (IOException e) {
      return "";
    }
  }

  private String computeDHashHex(String name) {
    Bitmap bmp = null;
    Bitmap small = null;
    try {
      BitmapFactory.Options o = new BitmapFactory.Options();
      o.inJustDecodeBounds = true;
      try (InputStream probe = openImageStream(name)) {
        if (probe == null) return "";
        BitmapFactory.decodeStream(probe, null, o);
      }
      if (o.outWidth <= 0 || o.outHeight <= 0) return "";
      int sample = 1;
      int big = Math.max(o.outWidth, o.outHeight);
      while (big / (sample * 2) >= 64) sample *= 2;
      o.inJustDecodeBounds = false;
      o.inSampleSize = sample;
      o.inPreferredConfig = Bitmap.Config.ARGB_8888;
      try (InputStream in = openImageStream(name)) {
        if (in == null) return "";
        bmp = BitmapFactory.decodeStream(in, null, o);
      }
      if (bmp == null) return "";
      small = Bitmap.createScaledBitmap(bmp, 9, 8, true);
      long bits = 0L;
      int idx = 0;
      for (int y = 0; y < 8; y++) {
        for (int x = 0; x < 8; x++) {
          int c1 = small.getPixel(x, y);
          int c2 = small.getPixel(x + 1, y);
          int l1 = (((c1 >> 16) & 0xff) * 30 + ((c1 >> 8) & 0xff) * 59 + (c1 & 0xff) * 11);
          int l2 = (((c2 >> 16) & 0xff) * 30 + ((c2 >> 8) & 0xff) * 59 + (c2 & 0xff) * 11);
          if (l1 > l2) bits |= (1L << idx);
          idx++;
        }
      }
      return String.format(Locale.US, "%016x", bits);
    } catch (Exception | OutOfMemoryError e) {
      return "";
    } finally {
      if (small != null && small != bmp) small.recycle();
      if (bmp != null) bmp.recycle();
    }
  }

  private static int sourcePriority(JSONObject row) {
    String folder = row.optString("folder", "");
    if ("themes".equals(folder)) return 2;
    if ("my-picks".equals(folder)) return 1;
    if (folder.startsWith("gh-")) return 0;
    return 3; // named cloud pack / curated set folders win over gh-* repo dumps
  }

  private static int compareCanonical(JSONObject a, JSONObject b) {
    long areaA = (long) a.optInt("width", 0) * a.optInt("height", 0);
    long areaB = (long) b.optInt("width", 0) * b.optInt("height", 0);
    long maxArea = Math.max(areaA, areaB);
    if (maxArea > 0 && Math.abs(areaA - areaB) > maxArea / 20) {
      return Long.compare(areaB, areaA); // significantly higher resolution wins
    }
    int prioCmp = Integer.compare(sourcePriority(b), sourcePriority(a));
    if (prioCmp != 0) return prioCmp;
    int bytesCmp = Long.compare(b.optLong("bytes", 0), a.optLong("bytes", 0));
    if (bytesCmp != 0) return bytesCmp;
    return a.optString("name", "").compareToIgnoreCase(b.optString("name", ""));
  }

  /** Deduplicate rows across all sources (built-in themes, cloud packs, GitHub
   *  imports, local my-picks) by exact SHA-256 and perceptual 64-bit dHash. */
  private int deduplicateRows(List<JSONObject> rows) throws JSONException {
    int n = rows.size();
    if (n < 2) return 0;
    String[] shas = new String[n];
    long[] dhashes = new long[n];
    boolean[] hasDhash = new boolean[n];
    double[] aspects = new double[n];
    int[] parent = new int[n];
    for (int i = 0; i < n; i++) {
      parent[i] = i;
      JSONObject r = rows.get(i);
      String[] pair = hashesForRow(r);
      shas[i] = pair[0];
      if (pair[1] != null && pair[1].length() == 16) {
        try {
          dhashes[i] = Long.parseUnsignedLong(pair[1], 16);
          hasDhash[i] = true;
        } catch (NumberFormatException ignored) {
        }
      }
      int w = r.optInt("width", 0);
      int h = r.optInt("height", 0);
      aspects[i] = (w > 0 && h > 0) ? ((double) w / (double) h) : 0.0;
    }
    flushHashCache();

    // 1. Exact SHA-256 matches in O(N)
    Map<String, Integer> firstBySha = new HashMap<>();
    for (int i = 0; i < n; i++) {
      if (shas[i] == null || shas[i].isEmpty()) continue;
      Integer first = firstBySha.get(shas[i]);
      if (first == null) firstBySha.put(shas[i], i);
      else ufUnion(parent, first, i);
    }

    // 2. Perceptual dHash matches (catches re-encoded gallery / WhatsApp copies)
    for (int i = 0; i < n; i++) {
      if (!hasDhash[i] || aspects[i] <= 0.0) continue;
      for (int j = i + 1; j < n; j++) {
        if (!hasDhash[j] || aspects[j] <= 0.0) continue;
        if (ufFind(parent, i) == ufFind(parent, j)) continue;
        double ratio = Math.max(aspects[i] / aspects[j], aspects[j] / aspects[i]);
        if (ratio > 1.08) continue;
        if (Long.bitCount(dhashes[i] ^ dhashes[j]) <= DHASH_MAX_DIST) {
          ufUnion(parent, i, j);
        }
      }
    }

    Map<Integer, List<Integer>> groups = new LinkedHashMap<>();
    for (int i = 0; i < n; i++) {
      groups.computeIfAbsent(ufFind(parent, i), k -> new ArrayList<>()).add(i);
    }

    int hidden = 0;
    Map<String, Set<String>> newAliases = new HashMap<>();
    Set<String> persistedFavs = favourites();
    boolean favsMigrated = false;
    for (List<Integer> members : groups.values()) {
      if (members.size() < 2) continue;
      int bestIdx = members.get(0);
      for (int k = 1; k < members.size(); k++) {
        int idx = members.get(k);
        if (compareCanonical(rows.get(idx), rows.get(bestIdx)) < 0) {
          bestIdx = idx;
        }
      }
      JSONObject primary = rows.get(bestIdx);
      String primaryName = primary.optString("name", "");
      boolean anyFav = primary.optBoolean("favourite", false);
      Set<String> mergedColors = new HashSet<>();
      Set<String> aliasSet = new HashSet<>();
      JSONArray pc = primary.optJSONArray("colors");
      if (pc != null) {
        for (int c = 0; c < pc.length(); c++) mergedColors.add(pc.optString(c));
      }
      for (int idx : members) {
        if (idx == bestIdx) continue;
        JSONObject dup = rows.get(idx);
        String dupName = dup.optString("name", "");
        if (!dupName.isEmpty()) aliasSet.add(dupName);
        if (dup.optBoolean("favourite", false)) anyFav = true;
        if (persistedFavs.remove(dupName)) favsMigrated = true;
        JSONArray dc = dup.optJSONArray("colors");
        if (dc != null) {
          for (int c = 0; c < dc.length(); c++) mergedColors.add(dc.optString(c));
        }
        dup.put("duplicate_of", primaryName);
        hidden++;
      }
      if (anyFav) {
        if (persistedFavs.add(primaryName)) favsMigrated = true;
      }
      primary.put("favourite", anyFav);
      if (!mergedColors.isEmpty()) {
        primary.put("colors", new JSONArray(mergedColors));
      }
      if (!primaryName.isEmpty() && !aliasSet.isEmpty()) {
        newAliases.put(primaryName, aliasSet);
      }
    }
    duplicateAliases.clear();
    duplicateAliases.putAll(newAliases);
    if (favsMigrated) {
      saveFavouritesLocked(persistedFavs);
    }
    return hidden;
  }

  private static int ufFind(int[] parent, int i) {
    while (parent[i] != i) {
      parent[i] = parent[parent[i]];
      i = parent[i];
    }
    return i;
  }

  private static void ufUnion(int[] parent, int a, int b) {
    int ra = ufFind(parent, a);
    int rb = ufFind(parent, b);
    if (ra != rb) parent[rb] = ra;
  }

  private void scanLocalDir(File dir, String relPrefix, Set<String> favs,
      List<JSONObject> rows, Map<String, Integer> folderCounts) throws JSONException {
    File[] children = dir.listFiles();
    if (children == null) return;
    Arrays.sort(children, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
    for (File f : children) {
      String fn = f.getName();
      if (fn.startsWith(".") || fn.startsWith("_")) continue;
      String rel = relPrefix.isEmpty() ? fn : relPrefix + "/" + fn;
      if (f.isDirectory()) {
        scanLocalDir(f, rel, favs, rows, folderCounts);
      } else if (f.isFile() && isImageName(fn)) {
        String folder = rel.contains("/") ? rel.substring(0, rel.indexOf('/')) : "my-picks";
        int[] dims = probeFileDims(f);
        String section = "my-picks".equals(folder) ? "picks" : "stills";
        JSONObject row = new JSONObject()
            .put("name", rel)
            .put("kind", "picture")
            .put("section", section)
            .put("folder", folder)
            .put("width", dims[0])
            .put("height", dims[1])
            .put("bytes", f.length())
            .put("mtime", f.lastModified() / 1000L)
            .put("favourite", favs.contains(rel))
            .put("picked", "my-picks".equals(folder))
            .put("small", false)
            .put("colors", new JSONArray(colourHints(rel)));
        rows.add(row);
        folderCounts.put(folder, folderCounts.getOrDefault(folder, 0) + 1);
      }
    }
  }

  private void attachVariants(List<JSONObject> rows) throws JSONException {
    Map<String, Map<String, JSONObject>> groups = new HashMap<>();
    for (JSONObject r : rows) {
      if (r.has("duplicate_of") && !r.isNull("duplicate_of")) continue;
      String name = r.optString("name", "");
      int slash = name.lastIndexOf('/');
      String dir = slash >= 0 ? name.substring(0, slash + 1) : "";
      String file = slash >= 0 ? name.substring(slash + 1) : name;
      int dot = file.lastIndexOf('.');
      String stem = dot > 0 ? file.substring(0, dot) : file;
      Matcher m = VARIANT_RE.matcher(stem);
      if (!m.matches()) continue;
      String base = dir + m.group(1).toLowerCase(Locale.US);
      String kind = m.group(2).toLowerCase(Locale.US);
      if ("desktop".equals(kind)) kind = "pc";
      if ("mobile".equals(kind)) kind = "phone";
      groups.computeIfAbsent(base, k -> new LinkedHashMap<>()).put(kind, r);
    }
    for (Map<String, JSONObject> map : groups.values()) {
      if (map.size() < 2) continue;
      JSONObject primary = map.get("phone");
      if (primary == null) primary = map.get("tablet");
      if (primary == null) primary = map.values().iterator().next();
      JSONObject vObj = new JSONObject();
      for (Map.Entry<String, JSONObject> e : map.entrySet()) {
        vObj.put(e.getKey(), e.getValue().optString("name"));
        if (e.getValue() != primary) {
          e.getValue().put("variant_of", primary.optString("name"));
        }
      }
      primary.put("variants", vObj);
    }
  }

  private int[] probeAssetDims(String assetPath) {
    try (InputStream in = app.getAssets().open(assetPath)) {
      BitmapFactory.Options o = new BitmapFactory.Options();
      o.inJustDecodeBounds = true;
      BitmapFactory.decodeStream(in, null, o);
      return new int[] {Math.max(0, o.outWidth), Math.max(0, o.outHeight), 0};
    } catch (IOException e) {
      return new int[] {0, 0, 0};
    }
  }

  private static int[] probeFileDims(File f) {
    try {
      BitmapFactory.Options o = new BitmapFactory.Options();
      o.inJustDecodeBounds = true;
      BitmapFactory.decodeFile(f.getAbsolutePath(), o);
      return new int[] {Math.max(0, o.outWidth), Math.max(0, o.outHeight)};
    } catch (RuntimeException e) {
      return new int[] {0, 0};
    }
  }

  File resolveLocalFile(String name) {
    if (name == null || name.isEmpty() || name.contains("..") || name.startsWith("/") || name.contains("\\")) {
      return null;
    }
    File f = new File(rootDir, name);
    try {
      String canonRoot = rootDir.getCanonicalPath() + File.separator;
      String canonFile = f.getCanonicalPath();
      if (!canonFile.startsWith(canonRoot)) return null;
      return f.isFile() ? f : null;
    } catch (IOException e) {
      return null;
    }
  }

  InputStream openImageStream(String name) throws IOException {
    if (name == null || name.isEmpty() || name.contains("..")) return null;
    if (name.startsWith("themes/")) {
      String file = name.substring("themes/".length());
      if (file.contains("/") || file.contains("\\")) return null;
      return app.getAssets().open("walls/" + file);
    }
    File f = resolveLocalFile(name);
    return f != null ? new FileInputStream(f) : null;
  }

  byte[] readImageBytes(String name, int maxSide) throws IOException {
    if (maxSide <= 0) {
      try (InputStream in = openImageStream(name)) {
        if (in == null) return null;
        return readAll(in, MAX_IMAGE_BYTES);
      }
    }
    BitmapFactory.Options o = new BitmapFactory.Options();
    o.inJustDecodeBounds = true;
    try (InputStream probe = openImageStream(name)) {
      if (probe == null) return null;
      BitmapFactory.decodeStream(probe, null, o);
    }
    if (o.outWidth <= 0 || o.outHeight <= 0) return null;
    int sample = 1;
    int big = Math.max(o.outWidth, o.outHeight);
    while (big / (sample * 2) >= maxSide) sample *= 2;
    o.inJustDecodeBounds = false;
    o.inSampleSize = sample;
    Bitmap bmp;
    try (InputStream in = openImageStream(name)) {
      if (in == null) return null;
      bmp = BitmapFactory.decodeStream(in, null, o);
    }
    if (bmp == null) return null;
    try {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      bmp.compress(Bitmap.CompressFormat.JPEG, 86, out);
      return out.toByteArray();
    } finally {
      bmp.recycle();
    }
  }

  /** Copy a wallpaper into a versioned file under filesDir/wallpapers/ for ThemeWallpaper live mode. */
  String saveAsLivePicture(String name) throws IOException {
    byte[] bytes = readImageBytes(name, 2600);
    if (bytes == null || bytes.length == 0) return null;
    String fresh = "_live_wall_" + System.currentTimeMillis() + ".jpg";
    File dst = new File(rootDir, fresh);
    try (FileOutputStream fos = new FileOutputStream(dst)) {
      fos.write(bytes);
    }
    cleanupOldLiveWalls(fresh);
    setCurrent(name);
    return fresh;
  }

  private void cleanupOldLiveWalls(String keepName) {
    File[] list = rootDir.listFiles();
    if (list == null) return;
    for (File f : list) {
      String fn = f.getName();
      if (fn.startsWith("_live_wall") && fn.endsWith(".jpg") && !fn.equals(keepName)) {
        f.delete();
      }
    }
  }

  /** Save an uploaded gallery picture into my-picks/. */
  String saveUpload(String rawName, byte[] data) throws IOException {
    if (data == null || data.length == 0) throw new IOException("empty file");
    if (data.length > MAX_IMAGE_BYTES) throw new IOException("picture is over 100 MB");
    if (!hasImageMagic(data)) throw new IOException("not a JPG, PNG or WebP image");
    String ext = (data[0] & 0xff) == 0x89 ? ".png"
        : (data[0] == 'R' && data[1] == 'I') ? ".webp" : ".jpg";
    String stem = rawName == null ? "pick" : rawName.replaceAll("\\.[^.]+$", "")
        .replaceAll("[^A-Za-z0-9._-]+", "-").replaceAll("^-+|-+$", "");
    if (stem.isEmpty()) stem = "pick";
    if (stem.length() > 60) stem = stem.substring(0, 60);
    File dir = new File(rootDir, "my-picks");
    dir.mkdirs();
    File out = new File(dir, stem + ext);
    int n = 1;
    while (out.exists()) {
      out = new File(dir, stem + "-" + (n++) + ext);
    }
    try (FileOutputStream fos = new FileOutputStream(out)) {
      fos.write(data);
    }
    return "my-picks/" + out.getName();
  }

  /** Remove an imported photo from my-picks/. */
  boolean deleteLocalPick(String name) {
    if (name == null || !name.startsWith("my-picks/")) return false;
    File f = resolveLocalFile(name);
    if (f == null) return false;
    boolean ok = f.delete();
    if (ok) setFavourite(name, false);
    return ok;
  }

  // --- Cloud Packs & GitHub Repo Importer ------------------------------------

  /** Hold one catalogue for the life of a queue, including while offline. */
  private static final class Catalogue {
    final JSONObject manifest;
    final Map<String, Pack> packs = new LinkedHashMap<>();

    Catalogue(JSONObject source, File root) throws JSONException {
      manifest = source;
      JSONArray sets = source.getJSONArray("sets");
      String base = source.getString("raw_base").replaceAll("/+$", "");
      if (!isAllowedRemoteHost(base)) throw new JSONException("Unknown wallpaper source");
      Set<String> folders = new HashSet<>();
      for (int index = 0; index < sets.length(); index++) {
        JSONObject set = sets.getJSONObject(index);
        String id = set.getString("id");
        String folder = set.optString("folder", id);
        if (id.isEmpty() || id.equals("*") || !folder.equals(safeFolder(folder))
            || folder.equals("my-picks") || folder.startsWith("gh-")
            || !folders.add(folder) || packs.containsKey("cloud:" + id)) {
          throw new JSONException("Invalid wallpaper folder");
        }
        Pack pack = new Pack(new File(root, folder));
        Set<String> names = new HashSet<>();
        JSONArray walls = set.getJSONArray("wallpapers");
        for (int pos = 0; pos < walls.length(); pos++) {
          JSONObject sizes = walls.getJSONObject(pos).getJSONObject("sizes");
          Iterator<String> keys = sizes.keys();
          while (keys.hasNext()) {
            JSONObject info = sizes.getJSONObject(keys.next());
            String path = info.getString("path").replaceAll("^/+", "");
            String name = new File(path).getName();
            long bytes = info.getLong("bytes");
            if (!isImageName(name) || name.startsWith(".") || !names.add(name)
                || bytes < 12 || bytes > MAX_IMAGE_BYTES || path.contains("..")) {
              throw new JSONException("Invalid wallpaper entry");
            }
            pack.add(new Picture(new File(pack.directory, name), base + "/" + path, bytes,
                info.optInt("width"), info.optInt("height"), info.optString("sha256")));
          }
        }
        if (pack.pictures.isEmpty()) throw new JSONException("Empty wallpaper set");
        packs.put("cloud:" + id, pack);
      }
    }
  }

  private synchronized Catalogue fetchCloudManifest() {
    long now = System.currentTimeMillis();
    long lifetime = "ok".equals(cloudManifestStatus) ? 120_000L : 15_000L;
    if (now >= cloudFetchedAt && now - cloudFetchedAt < lifetime) return catalogue;
    if (catalogue == null) {
      String saved = app.getSharedPreferences("wallpaper_catalogue", Context.MODE_PRIVATE)
          .getString("manifest", null);
      if (saved != null) {
        try {
          catalogue = new Catalogue(new JSONObject(saved), rootDir);
        } catch (JSONException ignored) {
          // Fetch a fresh catalogue if the saved one is unreadable.
        }
      }
    }
    if (catalogue != null && activeDownloads() > 0) return catalogue;
    if (!connected()) {
      cloudManifestStatus = "offline";
      return catalogue;
    }
    try {
      byte[] raw = httpGetBytes(CLOUD_MANIFEST, 2 * 1024 * 1024);
      String text = new String(raw, StandardCharsets.UTF_8);
      Catalogue fresh = new Catalogue(new JSONObject(text), rootDir);
      synchronized (jobs) {
        if (activeDownloads() == 0 || catalogue == null) {
          catalogue = fresh;
          app.getSharedPreferences("wallpaper_catalogue", Context.MODE_PRIVATE)
              .edit().putString("manifest", text).commit();
        }
      }
      cloudManifestStatus = "ok";
    } catch (IOException | JSONException e) {
      cloudManifestStatus = e instanceof HttpStatusException && ((HttpStatusException) e).code == 404
          ? "missing" : "offline";
      Log.w(TAG, "Could not refresh wallpaper packs", e);
    }
    cloudFetchedAt = System.currentTimeMillis();
    return catalogue;
  }

  /** Current sets declare byte length and dimensions. Check a digest too when provided. */
  private static boolean matchesPicture(File file, Picture picture) {
    try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
      byte[] header = new byte[12];
      input.readFully(header);
      if (!hasImageMagic(header)) return false;
      if ((header[0] & 255) == 255) {
        input.seek(picture.bytes - 2);
        if (input.readUnsignedShort() != 0xffd9) return false;
      }
    } catch (IOException error) {
      return false;
    }
    BitmapFactory.Options options = new BitmapFactory.Options();
    options.inJustDecodeBounds = true;
    BitmapFactory.decodeFile(file.getPath(), options);
    return options.outWidth > 0 && options.outHeight > 0
        && (picture.width == 0 || options.outWidth == picture.width)
        && (picture.height == 0 || options.outHeight == picture.height)
        && (picture.sha256.isEmpty() || picture.sha256.equalsIgnoreCase(sha256File(file)));
  }

  private JSONArray savedGithubRepos() {
    try {
      return new JSONArray(prefs.getString(KEY_REPOS, "[]"));
    } catch (JSONException e) {
      return new JSONArray();
    }
  }

  private synchronized void saveGithubRepos(JSONArray arr) {
    prefs.edit().putString(KEY_REPOS, arr.toString()).commit();
  }

  private int countImagesIn(File dir) {
    if (dir == null || !dir.isDirectory()) return 0;
    int n = 0;
    File[] list = dir.listFiles();
    if (list == null) return 0;
    for (File f : list) {
      if (f.isFile() && isImageName(f.getName())) n++;
    }
    return n;
  }

  JSONObject collectionsJson() throws JSONException {
    JSONArray cloudOut = new JSONArray();
    Catalogue current = fetchCloudManifest();
    JSONObject manifest = current == null ? new JSONObject() : current.manifest;
    String rawBase = manifest.optString("raw_base", "").replaceAll("/+$", "");
    JSONArray sets = manifest.optJSONArray("sets");
    if (sets != null) {
      for (int i = 0; i < sets.length(); i++) {
        JSONObject s = sets.optJSONObject(i);
        if (s == null) continue;
        String id = s.optString("id", "");
        if (id.isEmpty()) continue;
        String into = safeFolder(s.optString("folder", id));
        String key = "cloud:" + id;
        Pack pack = current.packs.get(key);
        // Capture state before inspecting files. If a last rename races this scan,
        // the active snapshot keeps the next poll scheduled.
        JSONObject status = null;
        boolean active = false;
        synchronized (jobs) {
          JobState job = jobs.get(key);
          if (job != null) {
            status = job.toJson();
            active = job.isActive();
          }
        }
        List<Picture> missing = pack.missing(WallpapersStore::matchesPicture);
        int totalPics = pack.pictures.size();
        int here = totalPics - missing.size();
        long totalBytes = pack.bytes;
        long remaining = WallpaperPacks.size(missing);
        if (active && status.optLong("total") == totalBytes) {
          remaining = Math.min(remaining, Math.max(0, totalBytes - status.optLong("done")));
        }
        String coverRel = s.optString("cover", "");
        String coverUrl = (!rawBase.isEmpty() && !coverRel.isEmpty())
            ? rawBase + "/" + coverRel.replaceAll("^/+", "")
            : s.optString("cover_url", "");
        JSONArray sizesArr = s.optJSONArray("available_sizes");
        if (sizesArr == null) sizesArr = s.optJSONArray("sizes");
        if (sizesArr == null) sizesArr = new JSONArray("[\"phone\"]");
        JSONObject item = new JSONObject()
            .put("id", "cloud:" + id)
            .put("label", s.optString("name", s.optString("title", prettyFolder(into))))
            .put("about", s.optString("description", ""))
            .put("into", into)
            .put("pictures", totalPics)
            .put("bytes", totalBytes)
            .put("remaining", remaining)
            .put("here", here)
            .put("have", totalPics > 0 && here >= totalPics)
            .put("cover_url", coverUrl)
            .put("colour_tags", s.optJSONArray("colour_tags") != null ? s.optJSONArray("colour_tags") : new JSONArray())
            .put("sizes", sizesArr);
        if (status != null && !missing.isEmpty() && !"done".equals(status.optString("state"))) {
          status.put("done", totalBytes - remaining).put("total", totalBytes).put("saved", here);
          item.put("job", status);
        }
        cloudOut.put(item);
      }
    }

    JSONArray reposOut = new JSONArray();
    JSONArray saved = savedGithubRepos();
    for (int i = 0; i < saved.length(); i++) {
      JSONObject r = saved.optJSONObject(i);
      if (r == null) continue;
      String id = r.optString("id", "");
      String into = safeFolder(r.optString("into", id));
      int here = countImagesIn(new File(rootDir, into));
      JSONObject item = new JSONObject()
          .put("id", id)
          .put("label", r.optString("label", id))
          .put("by", r.optString("by", ""))
          .put("source", r.optString("source", ""))
          .put("into", into)
          .put("here", here)
          .put("have", here > 0)
          .put("pictures", here)
          .put("bytes", 0);
      JobState j = downloadState(id);
      if (j != null) item.put("job", j.toJson());
      reposOut.put(item);
    }

    JSONArray suggested = new JSONArray();
    suggested.put(new JSONObject()
        .put("label", "ML4W Wallpapers")
        .put("url", "https://github.com/mylinuxforwork/wallpaper")
        .put("about", "Large curated Linux & desktop wallpaper collection")
        .put("available", true));
    boolean forgeMissing = "missing".equals(cloudManifestStatus);
    JSONObject forgeSug = new JSONObject()
        .put("label", "Forge Wallpapers")
        .put("url", "https://github.com/TANK-12/forge-wallpapers")
        .put("about", "Curated Forge wallpaper sets")
        .put("available", !forgeMissing);
    if (forgeMissing) {
      forgeSug.put("status", "not published yet");
    }
    suggested.put(forgeSug);

    return new JSONObject()
        .put("collections", new JSONArray())
        .put("cloud_packs", cloudOut)
        .put("cloud_status", cloudManifestStatus)
        .put("available_bytes", availableBytes())
        .put("github_repos", reposOut)
        .put("suggested_repos", suggested);
  }

  JSONObject addGithubRepos(String rawUrls, boolean download) throws JSONException, IOException {
    JSONArray saved = savedGithubRepos();
    Set<String> existing = new HashSet<>();
    for (int i = 0; i < saved.length(); i++) {
      JSONObject o = saved.optJSONObject(i);
      if (o != null) existing.add(o.optString("id", ""));
    }
    JSONArray added = new JSONArray();
    JSONArray errors = new JSONArray();
    List<String> toStart = new ArrayList<>();
    for (String line : (rawUrls == null ? "" : rawUrls).split("[\\r\\n,]+")) {
      String trimmed = line.trim();
      if (trimmed.isEmpty()) continue;
      Matcher m = GH_REPO_RE.matcher(trimmed);
      if (!m.matches()) {
        errors.put("Not a GitHub repo link: " + trimmed);
        continue;
      }
      String owner = m.group(1);
      String repo = m.group(2);
      if (".".equals(owner) || "..".equals(owner) || ".".equals(repo) || "..".equals(repo)) {
        errors.put("Invalid GitHub repo name: " + trimmed);
        continue;
      }
      String id = "gh:" + owner.toLowerCase(Locale.US) + "/" + repo.toLowerCase(Locale.US);
      String into = safeFolder("gh-" + owner.toLowerCase(Locale.US) + "-" + repo.toLowerCase(Locale.US));
      if (!existing.contains(id)) {
        JSONObject entry = new JSONObject()
            .put("id", id)
            .put("label", owner + "/" + repo)
            .put("by", owner)
            .put("source", "https://github.com/" + owner + "/" + repo)
            .put("url", "https://codeload.github.com/" + owner + "/" + repo + "/zip/HEAD")
            .put("into", into);
        saved.put(entry);
        existing.add(id);
        added.put(entry);
      }
      if (download) toStart.add(id);
    }
    // Persist synchronously BEFORE spawning download threads so they always find the repo entry.
    saveGithubRepos(saved);
    for (String id : toStart) startDownload(id, false);
    return new JSONObject().put("added", added).put("errors", errors).put("started", !toStart.isEmpty());
  }

  boolean forgetGithubRepo(String id) {
    removePack(id);
    JSONArray saved = savedGithubRepos();
    JSONArray kept = new JSONArray();
    boolean found = false;
    for (int i = 0; i < saved.length(); i++) {
      JSONObject o = saved.optJSONObject(i);
      if (o != null && id.equals(o.optString("id"))) {
        found = true;
      } else if (o != null) {
        kept.put(o);
      }
    }
    saveGithubRepos(kept);
    return found;
  }

  private boolean connected() {
    ConnectivityManager network = app.getSystemService(ConnectivityManager.class);
    return network != null && network.getActiveNetwork() != null;
  }

  private long availableBytes() {
    return Math.max(0L, rootDir.getUsableSpace() - MIN_FREE_STORAGE_BYTES);
  }

  /** Only unfinished work and failures need to survive process death. Files are the checkpoints. */
  private void restoreDownloads() {
    try {
      JSONObject saved = new JSONObject(prefs.getString(KEY_DOWNLOADS, "{}"));
      Iterator<String> keys = saved.keys();
      while (keys.hasNext()) {
        String id = keys.next();
        JobState job = new JobState();
        JSONObject entry = saved.getJSONObject(id);
        job.restored = true;
        job.startedAt = entry.optLong("started");
        job.problem = entry.optString("failure");
        if (!job.problem.isEmpty()) job.state = "failed";
        jobs.put(id, job);
      }
    } catch (JSONException ignored) {
      // The catalogue can reconstruct every installed file without this queue.
    }
  }

  private void saveDownloadsLocked() {
    JSONObject saved = new JSONObject();
    try {
      for (Map.Entry<String, JobState> entry : jobs.entrySet()) {
        JobState job = entry.getValue();
        if (!job.isActive() && !"failed".equals(job.state)) continue;
        JSONObject record = new JSONObject().put("started", job.startedAt);
        if ("failed".equals(job.state)) record.put("failure", job.problem);
        saved.put(entry.getKey(), record);
      }
    } catch (JSONException impossible) {
      throw new IllegalStateException(impossible);
    }
    prefs.edit().putString(KEY_DOWNLOADS, saved.toString()).commit();
  }

  int activeDownloads() {
    synchronized (jobs) {
      int count = 0;
      for (JobState job : jobs.values()) if (job.isActive()) count++;
      return count;
    }
  }

  boolean showDownloads() {
    synchronized (jobs) {
      for (JobState job : jobs.values()) {
        if (job.isActive() || "failed".equals(job.state)) return true;
      }
      return false;
    }
  }

  private JobState downloadState(String id) {
    synchronized (jobs) {
      return jobs.get(id);
    }
  }

  void resumeDownloads() {
    synchronized (jobs) {
      for (JobState job : jobs.values()) {
        if (job.isActive() && !job.scheduled) {
          startServiceLocked();
          return;
        }
      }
    }
  }

  private void startServiceLocked() {
    try {
      app.startForegroundService(new Intent(app, WallpaperDownloads.class));
    } catch (IllegalStateException | SecurityException denied) {
      for (JobState job : jobs.values()) {
        if (job.scheduled || !job.isActive()) continue;
        job.problem = "Open Forge and tap Retry to resume.";
        job.state = "failed";
      }
      saveDownloadsLocked();
    }
  }

  /** The bridge calls this while the user is in the app. Repeated taps join the same queue. */
  void startDownload(String id, boolean failedOnly) throws IOException {
    synchronized (jobs) {
      Map<String, JobState> additions = new LinkedHashMap<>();
      if (id.startsWith("gh:")) {
        JobState previous = jobs.get(id);
        if (previous == null || !previous.isActive()) additions.put(id, new JobState());
      } else {
        Catalogue current = catalogue;
        boolean all = "cloud:*".equals(id);
        if (current == null || (!all && !current.packs.containsKey(id))) {
          throw new IOException("Refresh the wallpaper packs and try again.");
        }
        long required = 0;
        for (Map.Entry<String, Pack> entry : current.packs.entrySet()) {
          String key = entry.getKey();
          JobState previous = jobs.get(key);
          if (previous != null && previous.isActive()) {
            // Restored waiting jobs have no counters until their first worker starts.
            required += previous.total > 0 ? Math.max(0L, previous.total - previous.done)
                : WallpaperPacks.size(entry.getValue().missing(WallpapersStore::matchesPicture));
            continue;
          }
          if (!all && !key.equals(id)) continue;
          if (failedOnly && (previous == null || !"failed".equals(previous.state))) continue;
          Pack pack = entry.getValue();
          List<Picture> missing = pack.missing(WallpapersStore::matchesPicture);
          if (missing.isEmpty()) continue;
          long bytes = WallpaperPacks.size(missing);
          required += bytes;
          JobState job = new JobState();
          job.total = pack.bytes;
          job.done = pack.bytes - bytes;
          job.saved = pack.pictures.size() - missing.size();
          additions.put(key, job);
        }
        if (!additions.isEmpty() && required > availableBytes()) {
          throw new IOException("Free up space on this device and try again.");
        }
      }
      if (additions.isEmpty()) return;
      jobs.putAll(additions);
      saveDownloadsLocked();
      startServiceLocked();
    }
  }

  /** Only a foreground service may release work to the two download threads. */
  void runPending() {
    synchronized (jobs) {
      for (Map.Entry<String, JobState> entry : jobs.entrySet()) {
        JobState job = entry.getValue();
        if (job.scheduled || !job.isActive()) continue;
        job.scheduled = true;
        String id = entry.getKey();
        workers.execute(() -> runDownload(id, job));
      }
    }
  }

  void networkLost() {
    synchronized (jobs) {
      for (Map.Entry<String, JobState> entry : jobs.entrySet()) {
        if (entry.getKey().startsWith("cloud:")) entry.getValue().interruptTransfer();
      }
    }
  }

  private void runDownload(String id, JobState job) {
    synchronized (jobs) {
      if (jobs.get(id) != job || job.stop.get()) return;
      job.touch();
      if (job.startedAt == 0) job.startedAt = job.lastProgressAt;
      job.state = "downloading";
      saveDownloadsLocked();
    }
    ScheduledFuture<?> watch = watchdog.scheduleWithFixedDelay(() -> {
      long now = System.currentTimeMillis();
      boolean stalled = now - job.lastProgressAt > STALL_TIMEOUT_MS;
      if (now - job.startedAt > TOTAL_JOB_TIMEOUT_MS || (stalled && !id.startsWith("cloud:"))) {
        job.timedOut.set(true);
        job.cancel();
        job.abortConn();
      } else if (stalled) {
        job.interruptTransfer();
      }
    }, 2, 2, TimeUnit.SECONDS);
    String failure = "";
    boolean offline = false;
    try {
      if (System.currentTimeMillis() - job.startedAt > TOTAL_JOB_TIMEOUT_MS) {
        throw new SocketTimeoutException();
      }
      if (id.startsWith("cloud:")) {
        Catalogue current = fetchCloudManifest();
        Pack pack = current == null ? null : current.packs.get(id);
        if (pack == null) throw new HttpStatusException(404);
        if (job.restored) {
          // A killed process cannot run the transfer's finally block.
          synchronized (job) {
            job.check();
            File[] parts = pack.directory.listFiles((dir, name) ->
                name.startsWith(".download-") && name.endsWith(".part"));
            if (parts != null) for (File part : parts) part.delete();
          }
        }
        WallpaperPacks.download(pack, job, MIN_FREE_STORAGE_BYTES,
            WallpapersStore::matchesPicture, WallpaperPacks::fetch);
      } else {
        downloadGithubZip(id, job);
      }
    } catch (Exception | OutOfMemoryError error) {
      failure = friendlyDownloadError(error);
      offline = error instanceof IOException && id.startsWith("cloud:")
          && WallpaperPacks.transientFailure((IOException) error) && !connected();
    } finally {
      watch.cancel(false);
      job.activeConn = null;
      synchronized (jobs) {
        if (jobs.get(id) == job) {
          if (job.timedOut.get()) failure = "Download timed out. Tap Retry to resume.";
          job.problem = failure;
          job.state = failure.isEmpty() ? "done" : "failed";
          if (offline) {
            // One exhausted retry budget is enough when there is no network.
            for (Map.Entry<String, JobState> entry : jobs.entrySet()) {
              JobState pending = entry.getValue();
              if (entry.getKey().startsWith("cloud:") && "waiting".equals(pending.state)) {
                pending.cancel();
                pending.problem = failure;
                pending.state = "failed";
              }
            }
          }
          saveDownloadsLocked();
        }
      }
    }
  }

  private static String friendlyDownloadError(Throwable error) {
    if (error instanceof OutOfMemoryError) return "Not enough memory for this download.";
    if (error instanceof WallpaperPacks.StorageException) return "Free up space and tap Retry.";
    if (error instanceof WallpaperPacks.PictureException) return "Picture could not be verified. Try again later.";
    if (error instanceof HttpStatusException) {
      int code = ((HttpStatusException) error).code;
      if (code == 404) return "Some files are unavailable. Try again later.";
      if (code == 403 || code == 429) return "GitHub is busy. Try again in a few minutes.";
      return "The server could not send the files. Try again later.";
    }
    if (error instanceof SocketTimeoutException) return "Download timed out. Tap Retry to resume.";
    if (error instanceof IOException) return "Download interrupted. Check your connection and tap Retry.";
    return "Could not finish this download. Tap Retry to resume.";
  }

  void stopDownload(String packId) {
    synchronized (jobs) {
      for (Map.Entry<String, JobState> entry : jobs.entrySet()) {
        String id = entry.getKey();
        if (!id.equals(packId) && !("cloud:*".equals(packId) && id.startsWith("cloud:"))) continue;
        JobState job = entry.getValue();
        if (!job.isActive()) continue;
        job.cancel();
        // Detach the cancelled worker before a new tap can reuse this ID.
        JobState stopped = new JobState();
        stopped.state = "stopped";
        entry.setValue(stopped);
        if (job.activeConn != null) new Thread(job::abortConn, "forge-pack-stop").start();
      }
      saveDownloadsLocked();
    }
  }

  void removePack(String packId) {
    synchronized (jobs) {
      stopDownload(packId);
      File directory = null;
      if (packId.startsWith("cloud:")) {
        Catalogue current = catalogue;
        Pack pack = current == null ? null : current.packs.get(packId);
        if (pack == null) return;
        directory = pack.directory;
        for (Picture picture : pack.pictures) picture.file.delete();
      } else if (packId.startsWith("gh:")) {
        prefs.edit().remove("archive_" + packId).apply();
        JSONArray saved = savedGithubRepos();
        for (int i = 0; i < saved.length(); i++) {
          JSONObject repo = saved.optJSONObject(i);
          if (repo != null && packId.equals(repo.optString("id"))) {
            directory = new File(rootDir, safeFolder(repo.optString("into", packId)));
            break;
          }
        }
      }
      if (directory == null) return;
      File[] files = directory.listFiles();
      if (files != null) {
        for (File file : files) {
          String name = file.getName();
          if (file.isFile() && (name.endsWith(".part")
              || (packId.startsWith("gh:") && isImageName(name)))) file.delete();
        }
      }
      directory.delete();
      jobs.remove(packId);
      saveDownloadsLocked();
    }
  }

  private void downloadGithubZip(String id, JobState job) throws Exception {
    JSONArray saved = savedGithubRepos();
    JSONObject target = null;
    for (int i = 0; i < saved.length(); i++) {
      JSONObject r = saved.optJSONObject(i);
      if (r != null && id.equals(r.optString("id"))) {
        target = r;
        break;
      }
    }
    if (target == null) throw new IOException("Repository not found");
    File destDir = new File(rootDir, safeFolder(target.optString("into", id)));
    destDir.mkdirs();
    downloadZipInto(target.optString("url", ""), destDir, job, "archive_" + id);
  }

  private void downloadZipInto(String urlStr, File destDir, JobState job, String cacheKey) throws Exception {
    if (!isAllowedRemoteHost(urlStr)) throw new IOException("Only GitHub HTTPS downloads are allowed");
    job.check();
    job.state = "downloading";
    job.touch();
    HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
    c.setConnectTimeout(CONNECT_TIMEOUT_MS);
    c.setReadTimeout(READ_TIMEOUT_MS);
    c.setInstanceFollowRedirects(true);
    String tag = WallpaperPacks.repositoryTag(destDir, prefs.getString(cacheKey, ""));
    if (!tag.isEmpty()) c.setRequestProperty("If-None-Match", tag);
    job.activeConn = c;
    try {
      job.check();
      int code = c.getResponseCode();
      if (code == HttpURLConnection.HTTP_NOT_MODIFIED && !tag.isEmpty()) return;
      if (code != 200) throw new HttpStatusException(code);
      job.touch();
      long len = c.getContentLengthLong();
      if (len > MAX_ZIP_BYTES) throw new IOException("Repository archive exceeds 4 GB safety limit");
      if (len > 0) job.total = len;
      job.state = "unpacking";
      byte[] buf = new byte[32768];
      long totalDecompressed = 0;
      CappedInputStream capped = new CappedInputStream(c.getInputStream(), MAX_ZIP_BYTES, job.stop);
      try (ZipInputStream zis = new ZipInputStream(capped)) {
        ZipEntry entry;
        while ((entry = zis.getNextEntry()) != null) {
          job.check();
          long readNow = capped.bytesRead();
          if (readNow != job.done) {
            job.done = readNow;
            job.touch();
          }
          if (entry.isDirectory()) continue;
          String entryPath = entry.getName().replace('\\', '/');
          String base = new File(entryPath).getName();
          boolean keep = !base.isEmpty() && !base.startsWith(".") && isImageName(base)
              && job.saved < MAX_REPO_IMAGES;
          if (keep && destDir.getUsableSpace() < MIN_FREE_STORAGE_BYTES) {
            throw new WallpaperPacks.StorageException();
          }
          File part = keep ? File.createTempFile(".import-", ".part", destDir) : null;
          FileOutputStream partOut = null;
          byte[] head = new byte[12];
          int headLen = 0;
          long imgBytes = 0;
          boolean tooBig = false;
          MessageDigest md = null;
          if (keep) {
            try { md = MessageDigest.getInstance("SHA-256"); } catch (NoSuchAlgorithmException ignored) {}
            partOut = new FileOutputStream(part);
          }
          boolean renamed = false;
          try {
            int n;
            while ((n = zis.read(buf)) > 0) {
              job.check();
              totalDecompressed += n;
              job.done = capped.bytesRead();
              job.touch();
              if (totalDecompressed > MAX_DECOMPRESSED_BYTES) {
                throw new IOException("archive exceeded unpacked size cap");
              }
              if (partOut != null) {
                imgBytes += n;
                if (imgBytes > MAX_IMAGE_BYTES) {
                  tooBig = true;
                  partOut.close();
                  partOut = null;
                  if (part != null) part.delete();
                } else {
                  if (headLen < head.length) {
                    int take = Math.min(n, head.length - headLen);
                    System.arraycopy(buf, 0, head, headLen, take);
                    headLen += take;
                  }
                  if (md != null) md.update(buf, 0, n);
                  partOut.write(buf, 0, n);
                }
              }
            }
            if (partOut != null) {
              partOut.close();
              partOut = null;
            }
            if (!keep || tooBig || part == null || headLen < 12 || !hasImageMagic(head)) {
              continue;
            }
            String newSha = "";
            if (md != null) {
              byte[] dig = md.digest();
              StringBuilder sb = new StringBuilder(dig.length * 2);
              for (byte b : dig) sb.append(String.format(Locale.US, "%02x", b & 0xff));
              newSha = sb.toString();
            }
            File out = uniqueDestFile(destDir, base, newSha);
            if (out == null) {
              // Identical file already present in this folder
              job.saved++;
              job.touch();
              continue;
            }
            synchronized (job) {
              job.check();
              if (!part.renameTo(out)) throw new WallpaperPacks.StorageException();
              renamed = true;
              job.saved++;
              job.touch();
            }
          } finally {
            if (partOut != null) {
              try { partOut.close(); } catch (IOException ignored) {}
            }
            if (part != null && !renamed) {
              part.delete();
            }
          }
        }
      }
      job.done = capped.bytesRead();
      job.touch();
      String etag = c.getHeaderField("ETag");
      String stamp = WallpaperPacks.repositoryStamp(destDir);
      synchronized (job) {
        job.check();
        if (job.saved > 0 && etag != null && !stamp.isEmpty()) {
          prefs.edit().putString(cacheKey, stamp + " " + etag).apply();
        } else {
          prefs.edit().remove(cacheKey).apply();
        }
      }
    } finally {
      job.activeConn = null;
      c.disconnect();
    }
  }

  /** Pick destination file inside destDir; returns null if an existing file has
   *  the exact same SHA-256 content, otherwise finds a non-colliding name so
   *  images in different subfolders with the same basename are never dropped. */
  private static File uniqueDestFile(File destDir, String base, String newSha) {
    File direct = new File(destDir, base);
    if (!direct.exists()) return direct;
    if (!newSha.isEmpty() && newSha.equals(sha256File(direct))) return null;
    int dot = base.lastIndexOf('.');
    String stem = dot > 0 ? base.substring(0, dot) : base;
    String ext = dot > 0 ? base.substring(dot) : "";
    for (int i = 2; i < 1000; i++) {
      File cand = new File(destDir, stem + "-" + i + ext);
      if (!cand.exists()) return cand;
      if (!newSha.isEmpty() && newSha.equals(sha256File(cand))) return null;
    }
    return null;
  }

  private static byte[] httpGetBytes(String urlStr, int maxBytes) throws IOException {
    if (!isAllowedRemoteHost(urlStr)) throw new IOException("Unsupported wallpaper source");
    HttpURLConnection connection = (HttpURLConnection) new URL(urlStr).openConnection();
    connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
    connection.setReadTimeout(READ_TIMEOUT_MS);
    connection.setInstanceFollowRedirects(false);
    try {
      int code = connection.getResponseCode();
      if (code != 200) throw new HttpStatusException(code);
      if (connection.getContentLengthLong() > maxBytes) throw new IOException("file too large");
      try (InputStream input = connection.getInputStream()) {
        return readAll(input, maxBytes);
      }
    } finally {
      connection.disconnect();
    }
  }

  private static byte[] readAll(InputStream in, int maxBytes) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buf = new byte[32768];
    int total = 0;
    int n;
    while ((n = in.read(buf)) > 0) {
      total += n;
      if (total > maxBytes) throw new IOException("file too large");
      out.write(buf, 0, n);
    }
    return out.toByteArray();
  }

  private static String safeFolder(String raw) {
    String s = (raw == null ? "pack" : raw).replaceAll("[^A-Za-z0-9._-]+", "-")
        .replaceAll("^[.-]+|[.-]+$", "");
    return s.isEmpty() ? "pack" : s;
  }
}
