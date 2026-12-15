package app.forge.phone;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.util.Log;
import app.forge.look.Themes;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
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
  private static final String KEY_FAVS = "favourites";
  private static final String KEY_REPOS = "github_repos";
  private static final String KEY_CURRENT = "current_wall";
  private static final String CLOUD_MANIFEST =
      "https://raw.githubusercontent.com/TANK-12/forge-wallpapers/main/manifest.json";
  static final int MAX_IMAGE_BYTES = 20 * 1024 * 1024;
  private static final long MAX_ZIP_BYTES = 260L * 1024 * 1024;
  private static final long MAX_DECOMPRESSED_BYTES = 520L * 1024 * 1024;
  private static final int MAX_REPO_IMAGES = 300;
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

  static final class JobState {
    volatile String state = "waiting"; // waiting, downloading, unpacking, done, failed, stopped
    volatile long done = 0;
    volatile long total = 0;
    volatile int saved = 0;
    volatile String problem = "";
    final AtomicBoolean stop = new AtomicBoolean(false);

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
  private final SharedPreferences prefs;
  private final Map<String, JobState> jobs = new ConcurrentHashMap<>();
  private volatile JSONObject cachedManifest = null;
  private volatile long cloudFetchedAt = 0;

  private WallpapersStore(Context context) {
    app = context.getApplicationContext();
    rootDir = new File(app.getFilesDir(), "wallpapers");
    rootDir.mkdirs();
    prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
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
      if (on) favs.add(name);
      else favs.remove(name);
    }
    JSONArray a = new JSONArray();
    for (String s : favs) a.put(s);
    prefs.edit().putString(KEY_FAVS, a.toString()).apply();
    return favs;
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

  /** Build the /api/wallpapers response from bundled Forge themes + local downloaded packs. */
  JSONObject wallpapersJson() throws JSONException {
    Set<String> favs = favourites();
    List<JSONObject> rows = new ArrayList<>();
    Map<String, Integer> folderCounts = new LinkedHashMap<>();

    scanLocalDir(rootDir, "", favs, rows, folderCounts);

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
      folderCounts.put("themes", folderCounts.getOrDefault("themes", 0) + 1);
    }

    attachVariants(rows);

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
        .put("index", new JSONObject().put("running", false).put("done", rows.size()).put("total", rows.size()).put("error", ""));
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
    if (data.length > MAX_IMAGE_BYTES) throw new IOException("picture is over 20 MB");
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

  private JSONObject fetchCloudManifest() {
    long now = System.currentTimeMillis();
    if (cachedManifest != null && (now - cloudFetchedAt) < 120_000L) {
      return cachedManifest;
    }
    try {
      byte[] raw = httpGetBytes(CLOUD_MANIFEST, 2 * 1024 * 1024, new AtomicBoolean(false));
      JSONObject doc = new JSONObject(new String(raw, StandardCharsets.UTF_8));
      if (doc.optJSONArray("sets") != null) {
        cachedManifest = doc;
        cloudFetchedAt = now;
        return doc;
      }
    } catch (Exception e) {
      Log.w(TAG, "cloud manifest fetch skipped: " + e.getMessage());
    }
    return cachedManifest != null ? cachedManifest : new JSONObject();
  }

  private static List<String[]> cloudSetFiles(JSONObject setObj) {
    List<String[]> out = new ArrayList<>();
    JSONArray walls = setObj.optJSONArray("wallpapers");
    if (walls != null) {
      for (int i = 0; i < walls.length(); i++) {
        JSONObject w = walls.optJSONObject(i);
        if (w == null) continue;
        JSONObject sizes = w.optJSONObject("sizes");
        if (sizes == null) continue;
        Iterator<String> keys = sizes.keys();
        while (keys.hasNext()) {
          String szKey = keys.next();
          JSONObject info = sizes.optJSONObject(szKey);
          if (info == null) continue;
          String rel = info.optString("path", "");
          if (!rel.isEmpty()) {
            out.add(new String[] {rel, String.valueOf(info.optLong("bytes", 0))});
          }
        }
      }
    }
    return out;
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
    JSONObject manifest = fetchCloudManifest();
    String rawBase = manifest.optString("raw_base", "").replaceAll("/+$", "");
    JSONArray sets = manifest.optJSONArray("sets");
    if (sets != null) {
      for (int i = 0; i < sets.length(); i++) {
        JSONObject s = sets.optJSONObject(i);
        if (s == null) continue;
        String id = s.optString("id", "");
        if (id.isEmpty()) continue;
        String into = safeFolder(s.optString("folder", id));
        int here = countImagesIn(new File(rootDir, into));
        List<String[]> files = cloudSetFiles(s);
        int totalPics = files.isEmpty() ? s.optInt("count", 0) : files.size();
        long totalBytes = s.optLong("bytes", 0);
        if (totalBytes <= 0) {
          for (String[] f : files) {
            try { totalBytes += Long.parseLong(f[1]); } catch (NumberFormatException ignored) {}
          }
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
            .put("here", here)
            .put("have", totalPics > 0 && here >= totalPics)
            .put("cover_url", coverUrl)
            .put("colour_tags", s.optJSONArray("colour_tags") != null ? s.optJSONArray("colour_tags") : new JSONArray())
            .put("sizes", sizesArr);
        JobState j = jobs.get("cloud:" + id);
        if (j != null) item.put("job", j.toJson());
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
      JobState j = jobs.get(id);
      if (j != null) item.put("job", j.toJson());
      reposOut.put(item);
    }

    JSONArray suggested = new JSONArray();
    suggested.put(new JSONObject()
        .put("label", "ML4W Wallpapers")
        .put("url", "https://github.com/mylinuxforwork/wallpaper")
        .put("about", "Large curated Linux & desktop wallpaper collection"));
    suggested.put(new JSONObject()
        .put("label", "Forge Wallpapers")
        .put("url", "https://github.com/TANK-12/forge-wallpapers")
        .put("about", "Emerson's Forge wallpaper sets"));

    return new JSONObject()
        .put("collections", new JSONArray())
        .put("cloud_packs", cloudOut)
        .put("github_repos", reposOut)
        .put("suggested_repos", suggested);
  }

  JSONObject addGithubRepos(String rawUrls, boolean download) throws JSONException {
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
    for (String id : toStart) startDownload(id);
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
    jobs.remove(id);
    return found;
  }

  boolean startDownload(final String packId) {
    JobState existing = jobs.get(packId);
    if (existing != null && ("downloading".equals(existing.state) || "unpacking".equals(existing.state))) {
      return true;
    }
    final JobState job = new JobState();
    jobs.put(packId, job);
    new Thread(() -> {
      try {
        if (packId.startsWith("cloud:")) {
          downloadCloudPack(packId.substring(6), job);
        } else if (packId.startsWith("gh:")) {
          downloadGithubZip(packId, job);
        } else {
          job.state = "failed";
          job.problem = "Unknown pack";
        }
      } catch (Exception e) {
        job.state = job.stop.get() ? "stopped" : "failed";
        job.problem = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
      }
    }, "forge-pack-dl").start();
    return true;
  }

  void stopDownload(String packId) {
    JobState j = jobs.get(packId);
    if (j != null) {
      j.stop.set(true);
      j.state = "stopped";
    }
  }

  void removePack(String packId) {
    stopDownload(packId);
    String into = null;
    if (packId.startsWith("cloud:")) {
      String rawId = packId.substring(6);
      JSONArray sets = fetchCloudManifest().optJSONArray("sets");
      if (sets != null) {
        for (int i = 0; i < sets.length(); i++) {
          JSONObject s = sets.optJSONObject(i);
          if (s != null && rawId.equals(s.optString("id"))) {
            into = safeFolder(s.optString("folder", rawId));
            break;
          }
        }
      }
      if (into == null) into = safeFolder(rawId);
    } else if (packId.startsWith("gh:")) {
      JSONArray saved = savedGithubRepos();
      for (int i = 0; i < saved.length(); i++) {
        JSONObject r = saved.optJSONObject(i);
        if (r != null && packId.equals(r.optString("id"))) {
          into = safeFolder(r.optString("into", packId));
          break;
        }
      }
    }
    if (into == null || into.isEmpty()) return;
    File dir = new File(rootDir, into);
    if (dir.isDirectory()) {
      File[] files = dir.listFiles();
      if (files != null) {
        for (File f : files) {
          if (f.isFile() && isImageName(f.getName())) f.delete();
        }
      }
      dir.delete();
    }
    jobs.remove(packId);
  }

  private void downloadCloudPack(String id, JobState job) throws Exception {
    JSONObject manifest = fetchCloudManifest();
    String rawBase = manifest.optString("raw_base", "").replaceAll("/+$", "");
    JSONArray sets = manifest.optJSONArray("sets");
    JSONObject target = null;
    if (sets != null) {
      for (int i = 0; i < sets.length(); i++) {
        JSONObject s = sets.optJSONObject(i);
        if (s != null && id.equals(s.optString("id"))) {
          target = s;
          break;
        }
      }
    }
    if (target == null) throw new IOException("Pack not found in cloud catalog");
    String into = safeFolder(target.optString("folder", id));
    File destDir = new File(rootDir, into);
    destDir.mkdirs();

    List<String[]> files = cloudSetFiles(target);
    if (files.isEmpty()) throw new IOException("Pack has no downloadable files");
    if (!isAllowedRemoteHost(rawBase)) throw new IOException("Unsupported cloud pack host");

    job.state = "downloading";
    long total = target.optLong("bytes", 0);
    if (total <= 0) {
      for (String[] f : files) {
        try { total += Long.parseLong(f[1]); } catch (NumberFormatException ignored) {}
      }
    }
    job.total = total;
    for (String[] entry : files) {
      if (job.stop.get()) { job.state = "stopped"; return; }
      String relPath = entry[0].replaceAll("^/+", "");
      String fname = new File(relPath).getName();
      if (fname.isEmpty() || !isImageName(fname)) continue;
      File out = new File(destDir, fname);
      if (out.isFile() && out.length() > 0) {
        job.done += out.length();
        job.saved++;
        continue;
      }
      String url = rawBase + "/" + relPath;
      if (!isAllowedRemoteHost(url)) continue;
      byte[] bytes = httpGetBytes(url, MAX_IMAGE_BYTES, job.stop);
      if (!hasImageMagic(bytes)) continue;
      try (FileOutputStream fos = new FileOutputStream(out)) {
        fos.write(bytes);
      }
      job.done += bytes.length;
      job.saved++;
    }
    job.state = "done";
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
    downloadZipInto(target.optString("url", ""), destDir, job);
  }

  private void downloadZipInto(String urlStr, File destDir, JobState job) throws Exception {
    if (!isAllowedRemoteHost(urlStr)) throw new IOException("Only GitHub HTTPS downloads are allowed");
    job.state = "downloading";
    HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
    c.setConnectTimeout(15000);
    c.setReadTimeout(45000);
    c.setInstanceFollowRedirects(true);
    try {
      int code = c.getResponseCode();
      if (code != 200) throw new IOException("GitHub answered HTTP " + code);
      long len = c.getContentLengthLong();
      if (len > MAX_ZIP_BYTES) throw new IOException("Repository archive exceeds 260 MB limit");
      if (len > 0) job.total = len;
      job.state = "unpacking";
      byte[] buf = new byte[32768];
      long totalDecompressed = 0;
      CappedInputStream capped = new CappedInputStream(c.getInputStream(), MAX_ZIP_BYTES, job.stop);
      try (ZipInputStream zis = new ZipInputStream(capped)) {
        ZipEntry entry;
        while ((entry = zis.getNextEntry()) != null) {
          if (job.stop.get()) { job.state = "stopped"; return; }
          job.done = capped.bytesRead();
          if (entry.isDirectory()) continue;
          String base = new File(entry.getName()).getName();
          boolean keep = !base.isEmpty() && !base.startsWith(".") && isImageName(base)
              && job.saved < MAX_REPO_IMAGES;
          File out = keep ? new File(destDir, base) : null;
          if (out != null && out.isFile() && out.length() > 0) {
            keep = false;
            job.saved++;
          }
          ByteArrayOutputStream imgBuf = keep ? new ByteArrayOutputStream() : null;
          int n;
          boolean tooBig = false;
          while ((n = zis.read(buf)) > 0) {
            if (job.stop.get()) { job.state = "stopped"; return; }
            totalDecompressed += n;
            job.done = capped.bytesRead();
            if (totalDecompressed > MAX_DECOMPRESSED_BYTES) {
              throw new IOException("archive exceeded unpacked size cap");
            }
            if (imgBuf != null) {
              if (imgBuf.size() + n > MAX_IMAGE_BYTES) {
                imgBuf = null;
                tooBig = true;
              } else {
                imgBuf.write(buf, 0, n);
              }
            }
          }
          if (!keep || tooBig || imgBuf == null || out == null) continue;
          byte[] bytes = imgBuf.toByteArray();
          if (!hasImageMagic(bytes)) continue;
          try (FileOutputStream fos = new FileOutputStream(out)) {
            fos.write(bytes);
          }
          job.saved++;
        }
      }
      job.done = capped.bytesRead();
      job.state = "done";
    } finally {
      c.disconnect();
    }
  }

  private static byte[] httpGetBytes(String urlStr, int maxBytes, AtomicBoolean stop) throws IOException {
    if (!urlStr.startsWith("https://")) throw new IOException("HTTPS required");
    HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
    c.setConnectTimeout(15000);
    c.setReadTimeout(30000);
    c.setInstanceFollowRedirects(true);
    try {
      if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode());
      long len = c.getContentLengthLong();
      if (len > maxBytes) throw new IOException("file too large");
      try (InputStream in = new CappedInputStream(c.getInputStream(), maxBytes, stop)) {
        return readAll(in, maxBytes);
      }
    } finally {
      c.disconnect();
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
