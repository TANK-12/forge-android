package app.forge.phone;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityManager;
import android.app.WallpaperManager;
import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.PowerManager;
import android.provider.MediaStore;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;
import app.forge.look.LiveWall;
import app.forge.theme.ThemeActivity;
import app.forge.theme.ThemeWallpaper;
import app.forge.theme.Walls;
import app.forge.visualiser.PlayerActivity;
import app.forge.visualiser.VizWallpaper;
import app.forge.visualiser.WallPick;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Unified standalone Android host for Wallpapers + Widgets + Particles
 * (Relay task 2156).
 *
 * Serves the exact same apps/wallpapers/static/{index.html,app.css,app.js} and
 * shared/ scripts over https://wallpapers.local/ with zero fork, reusing
 * app.forge.theme (live particles wallpaper + Clock/Particles/Music widgets),
 * app.forge.visualiser (music visualiser + live wallpaper + widget), and
 * WidgetStudio + CustomWidget (custom home-screen widget maker).
 *
 * Works both inside Forge for Android (app.forge.phone) and as the launcher of
 * the lean standalone APK (app.forge.wallpapers).
 */
public final class WallpapersActivity extends Activity {
  static final String HOST = "wallpapers.local";
  private static final int FILE_PICK = 91;
  private static final int REQ_AUDIO = 92;

  private WebView web;
  private WallpapersStore store;
  private ValueCallback<Uri[]> fileCallback;
  private final AtomicBoolean settingWall = new AtomicBoolean(false);

  @Override protected void onCreate(Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    store = WallpapersStore.get(this);
    web = new WebView(this);
    WebSettings s = web.getSettings();
    s.setJavaScriptEnabled(true);
    s.setDomStorageEnabled(true);
    s.setAllowFileAccess(false);
    s.setAllowContentAccess(false);
    s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
    web.addJavascriptInterface(new Bridge(), "ForgeAndroid");
    web.setWebViewClient(new LocalClient());
    web.setWebChromeClient(new WebChromeClient() {
      @Override public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> cb,
          FileChooserParams params) {
        if (fileCallback != null) fileCallback.onReceiveValue(null);
        fileCallback = cb;
        Intent pick = new Intent(Intent.ACTION_GET_CONTENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("image/*")
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
          startActivityForResult(Intent.createChooser(pick, "Import wallpapers"), FILE_PICK);
          return true;
        } catch (RuntimeException e) {
          fileCallback = null;
          return false;
        }
      }
    });
    setContentView(web);
    web.loadUrl(startUrlFor(getIntent()));
  }

  @Override protected void onResume() {
    super.onResume();
    store.resumeDownloads();
  }

  @Override protected void onNewIntent(Intent intent) {
    super.onNewIntent(intent);
    setIntent(intent);
    if (web != null && !isDestroyed()) web.loadUrl(startUrlFor(intent));
  }

  private String startUrlFor(Intent intent) {
    String hash = "";
    if (intent != null) {
      String action = intent.getAction();
      String pane = intent.getStringExtra("pane");
      if (CustomWidget.ACTION_EDIT.equals(action) || "studio".equals(pane) || "widgets".equals(pane)) {
        hash = "#widgets";
      } else if ("collections".equals(pane)) {
        hash = "#collections";
      } else if ("particles".equals(pane)) {
        hash = "#particles";
      }
    }
    if (hash.isEmpty() && store.showDownloads()) hash = "#collections";
    return "https://" + HOST + "/?standalone=1" + hash;
  }

  @Override protected void onActivityResult(int req, int res, Intent data) {
    super.onActivityResult(req, res, data);
    if (req != FILE_PICK || fileCallback == null) return;
    Uri[] uris = null;
    if (res == RESULT_OK && data != null) {
      if (data.getClipData() != null) {
        int n = data.getClipData().getItemCount();
        uris = new Uri[n];
        for (int i = 0; i < n; i++) uris[i] = data.getClipData().getItemAt(i).getUri();
      } else if (data.getData() != null) {
        uris = new Uri[] {data.getData()};
      }
    }
    fileCallback.onReceiveValue(uris);
    fileCallback = null;
  }

  @Override public void onBackPressed() {
    if (web != null && web.canGoBack()) web.goBack();
    else super.onBackPressed();
  }

  @Override protected void onDestroy() {
    if (fileCallback != null) {
      fileCallback.onReceiveValue(null);
      fileCallback = null;
    }
    if (web != null) {
      web.removeJavascriptInterface("ForgeAndroid");
      web.destroy();
      web = null;
    }
    super.onDestroy();
  }

  private void emitWallpaperResult(boolean ok, String where, String message) {
    runOnUiThread(() -> {
      if (web == null || isDestroyed() || isFinishing()) return;
      try {
        String detail = new JSONObject()
            .put("ok", ok).put("where", where).put("message", message).toString();
        web.evaluateJavascript(
            "window.dispatchEvent(new CustomEvent('forge-android-wallpaper',{detail:" + detail + "}))",
            null);
      } catch (JSONException ignored) {
      }
    });
  }

  /** Local asset + API router for https://wallpapers.local/. */
  private final class LocalClient extends WebViewClient {
    @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
      Uri u = req.getUrl();
      if (u != null && HOST.equalsIgnoreCase(u.getHost())) return false;
      if (u != null && ("https".equalsIgnoreCase(u.getScheme()) || "http".equalsIgnoreCase(u.getScheme()))) {
        try {
          startActivity(new Intent(Intent.ACTION_VIEW, u));
        } catch (RuntimeException ignored) {
        }
        return true;
      }
      return true;
    }

    @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
      Uri u = req.getUrl();
      if (u == null || !HOST.equalsIgnoreCase(u.getHost())) return null;
      String path = u.getPath() == null ? "/" : u.getPath();
      try {
        if (path.startsWith("/api/")) return handleApi(path, u);
        if (path.equals("/") || path.equals("/index.html")) return assetResponse("wallpapers/index.html", "text/html");
        if (path.startsWith("/shared/")) return assetResponse("shared/" + path.substring(8), mimeOf(path));
        if (path.startsWith("/walls/")) return assetResponse("walls/" + path.substring(7), mimeOf(path));
        String clean = path.startsWith("/") ? path.substring(1) : path;
        if (!clean.contains("..")) return assetResponse("wallpapers/" + clean, mimeOf(clean));
      } catch (Exception e) {
        return jsonResp(500, "{\"detail\":" + Link.quote(String.valueOf(e.getMessage())) + "}");
      }
      return jsonResp(404, "{\"detail\":\"Not found\"}");
    }

    private WebResourceResponse handleApi(String path, Uri u) throws Exception {
      if ("/api/runtime".equals(path)) {
        String ver = Updates.installedName(WallpapersActivity.this);
        if (ver == null || ver.isEmpty()) ver = "0.29";
        ForgeLink.Identity flId = ForgeLinkService.loadOrCreateIdentity(getApplicationContext());
        return jsonResp(200, new JSONObject()
            .put("standalone", true)
            .put("os", "android")
            .put("session", "android")
            .put("desktop_offered", false)
            .put("version", ver)
            .put("forge_link_ready", true)
            .put("forge_link_peer_id", flId.peerId)
            .toString());
      }
      if ("/api/wallpapers".equals(path)) {
        return jsonResp(200, store.wallpapersJson().toString());
      }
      if ("/api/monitors".equals(path)) {
        return jsonResp(200, "{\"monitors\":[],\"wallpapers\":{}}");
      }
      if ("/api/particles".equals(path)) {
        JSONObject kinds = new JSONObject();
        for (app.forge.look.Themes.Kind k : app.forge.look.Themes.kinds(WallpapersActivity.this)) {
          kinds.put(k.key, k.label);
        }
        return jsonResp(200, new JSONObject().put("kinds", kinds).put("picks", new JSONObject()).toString());
      }
      if ("/api/look".equals(path)) {
        return jsonResp(200, "{\"dim\":{\"value\":0.12,\"min\":0,\"max\":0.7,\"step\":0.02},\"wall_blur\":{\"value\":0,\"min\":0,\"max\":40,\"step\":1}}");
      }
      if ("/api/desktop-particles".equals(path)) {
        return jsonResp(200, "{\"on\":false,\"offered\":false}");
      }
      if ("/api/slideshow".equals(path)) {
        return jsonResp(200, "{\"values\":{\"wall_slideshow_minutes\":\"0\",\"wall_slideshow_from\":\"all\",\"wall_slideshow_section\":\"\",\"wall_slideshow_order\":\"shuffle\",\"wall_slideshow_to\":\"both\"},\"choices\":{},\"sections\":[],\"pool\":0,\"moving\":false,\"section_gone\":false}");
      }
      if ("/api/collections".equals(path)) {
        return jsonResp(200, store.collectionsJson().toString());
      }
      if ("/api/thumb".equals(path) || "/api/preview".equals(path) || "/api/download".equals(path)) {
        String name = u.getQueryParameter("name");
        int maxSide = "/api/thumb".equals(path) ? 480 : "/api/preview".equals(path) ? 1600 : 0;
        byte[] data = store.readImageBytes(name, maxSide);
        if (data == null) return jsonResp(404, "{\"detail\":\"Picture not found\"}");
        String mime = maxSide > 0 ? "image/jpeg" : mimeOf(name == null ? "" : name);
        return new WebResourceResponse(mime, null, 200, "OK", noCacheHeaders(), new ByteArrayInputStream(data));
      }
      return jsonResp(404, "{\"detail\":\"Endpoint not available in standalone Android mode\"}");
    }
  }

  private WebResourceResponse assetResponse(String assetPath, String mime) {
    try {
      InputStream in = getAssets().open(assetPath);
      return new WebResourceResponse(mime, "utf-8", 200, "OK", noCacheHeaders(), in);
    } catch (IOException e) {
      return jsonResp(404, "{\"detail\":\"Asset missing\"}");
    }
  }

  private static Map<String, String> noCacheHeaders() {
    Map<String, String> h = new HashMap<>();
    h.put("Cache-Control", "no-store");
    return h;
  }

  private static WebResourceResponse jsonResp(int code, String body) {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    return new WebResourceResponse("application/json", "utf-8", code, code == 200 ? "OK" : "Error",
        noCacheHeaders(), new ByteArrayInputStream(bytes));
  }

  private static String mimeOf(String path) {
    String low = path.toLowerCase(Locale.US);
    if (low.endsWith(".html")) return "text/html";
    if (low.endsWith(".css")) return "text/css";
    if (low.endsWith(".js")) return "application/javascript";
    if (low.endsWith(".json")) return "application/json";
    if (low.endsWith(".svg")) return "image/svg+xml";
    if (low.endsWith(".png")) return "image/png";
    if (low.endsWith(".webp")) return "image/webp";
    return "image/jpeg";
  }

  /** Unified ForgeAndroid bridge shared between WallpapersActivity and Main.java. */
  final class Bridge {
    @JavascriptInterface public boolean isStandaloneWallpapers() {
      return true;
    }

    @JavascriptInterface public String profile() {
      StringBuilder out = new StringBuilder("{");
      ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
      ActivityManager.MemoryInfo mem = new ActivityManager.MemoryInfo();
      if (am != null) am.getMemoryInfo(mem);
      out.append("\"memory_gb\":").append(Math.round(mem.totalMem / 1073741824.0 * 10) / 10.0);
      out.append(",\"cores\":").append(Runtime.getRuntime().availableProcessors());
      out.append(",\"low_ram\":").append(am != null && am.isLowRamDevice());
      PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
      out.append(",\"power_save\":").append(pm != null && pm.isPowerSaveMode());
      out.append(",\"android\":").append(Build.VERSION.SDK_INT);
      out.append(",\"tablet\":").append(getResources().getConfiguration().smallestScreenWidthDp >= 600);
      return out.append("}").toString();
    }

    @JavascriptInterface public boolean canSetWallpaper() {
      try {
        WallpaperManager wm = WallpaperManager.getInstance(WallpapersActivity.this);
        return wm != null && wm.isWallpaperSupported() && wm.isSetWallpaperAllowed();
      } catch (RuntimeException e) {
        return false;
      }
    }

    @JavascriptInterface public void setWallpaper(final String url, final String rawWhere) {
      final String where = "home".equals(rawWhere) ? "home" : "lock".equals(rawWhere) ? "lock" : "both";
      final String name = Uri.parse(url == null ? "" : url).getQueryParameter("name");
      if (name == null || name.isEmpty()) {
        emitWallpaperResult(false, where, "No wallpaper selected.");
        return;
      }
      if (!settingWall.compareAndSet(false, true)) {
        emitWallpaperResult(false, where, "Already setting a wallpaper — wait a moment.");
        return;
      }
      final int which = "lock".equals(where) ? WallpaperManager.FLAG_LOCK
          : "home".equals(where) ? WallpaperManager.FLAG_SYSTEM
          : WallpaperManager.FLAG_SYSTEM | WallpaperManager.FLAG_LOCK;
      final String doneMsg = "lock".equals(where) ? "Set on the lock screen."
          : "home".equals(where) ? "Set on the home screen."
          : "Set on the home and lock screens.";
      new Thread(() -> {
        Bitmap bmp = null;
        try {
          byte[] bytes = store.readImageBytes(name, 3200);
          if (bytes == null) throw new IOException("picture not found");
          bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
          if (bmp == null) throw new IOException("could not decode picture");
          WallpaperManager.getInstance(WallpapersActivity.this).setBitmap(bmp, null, true, which);
          store.setCurrent(name);
          runOnUiThread(() -> {
            if (!isDestroyed() && !isFinishing()) {
              Toast.makeText(WallpapersActivity.this, doneMsg, Toast.LENGTH_LONG).show();
            }
          });
          emitWallpaperResult(true, where, doneMsg);
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
          String err = "Could not set wallpaper: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
          emitWallpaperResult(false, where, err);
        } finally {
          if (bmp != null) bmp.recycle();
          settingWall.set(false);
        }
      }, "forge-local-wall").start();
    }

    @JavascriptInterface public void setLiveWallpaper(final String url, final String kind) {
      final String name = (url != null && !url.isEmpty()) ? Uri.parse(url).getQueryParameter("name") : null;
      new Thread(() -> {
        try {
          if (name != null && !name.isEmpty()) {
            String saved = store.saveAsLivePicture(name);
            if (saved != null) Walls.setLocalPicture(WallpapersActivity.this, saved, kind);
          } else if (kind != null && !kind.isEmpty()) {
            Walls.saveLookJson(WallpapersActivity.this, new JSONObject().put("kind", kind));
          }
          runOnUiThread(() -> {
            if (isDestroyed() || isFinishing()) return;
            if (Walls.active(WallpapersActivity.this)) {
              Toast.makeText(WallpapersActivity.this, "Live particles wallpaper updated.", Toast.LENGTH_SHORT).show();
              emitWallpaperResult(true, "live", "Live particles wallpaper updated.");
            } else {
              int opened = LiveWall.open(WallpapersActivity.this,
                  new ComponentName(WallpapersActivity.this, ThemeWallpaper.class)).kind;
              emitWallpaperResult(opened != LiveWall.NONE, "live",
                  opened != LiveWall.NONE ? "Confirm Forge Particles in Android's wallpaper picker."
                      : "This device has no live wallpaper picker Forge can open.");
            }
          });
        } catch (Exception e) {
          emitWallpaperResult(false, "live", "Could not apply live wallpaper: " + e.getMessage());
        }
      }, "forge-live-wall").start();
    }

    @JavascriptInterface public String saveToDownloads(String name) {
      try {
        byte[] data = store.readImageBytes(name, 0);
        if (data == null || data.length == 0) {
          return "{\"ok\":false,\"message\":\"Picture not found.\"}";
        }
        String file = new File(name == null ? "wallpaper.jpg" : name).getName();
        String mime = mimeOf(file);
        if (Build.VERSION.SDK_INT >= 29) {
          ContentValues cv = new ContentValues();
          cv.put(MediaStore.Downloads.DISPLAY_NAME, file);
          cv.put(MediaStore.Downloads.MIME_TYPE, mime);
          cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Forge Wallpapers");
          Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
          if (uri == null) return "{\"ok\":false,\"message\":\"Could not create file in Downloads.\"}";
          try (OutputStream out = getContentResolver().openOutputStream(uri)) {
            if (out == null) return "{\"ok\":false,\"message\":\"Could not write file in Downloads.\"}";
            out.write(data);
          }
          return "{\"ok\":true,\"message\":\"Saved to Downloads / Forge Wallpapers.\"}";
        }
        File dir = getExternalFilesDir(Environment.DIRECTORY_PICTURES);
        if (dir == null) dir = getFilesDir();
        dir.mkdirs();
        File dst = new File(dir, file);
        try (FileOutputStream fos = new FileOutputStream(dst)) {
          fos.write(data);
        }
        return "{\"ok\":true,\"message\":\"Saved picture to device storage.\"}";
      } catch (IOException | RuntimeException e) {
        return "{\"ok\":false,\"message\":" + Link.quote("Could not save: " + e.getMessage()) + "}";
      }
    }

    @JavascriptInterface public String deleteLocalPick(String name) {
      boolean ok = store.deleteLocalPick(name);
      return ok ? "{\"ok\":true}" : "{\"ok\":false,\"detail\":\"Only pictures in My picks can be removed.\"}";
    }

    @JavascriptInterface public String setFavourite(String name, boolean on) {
      JSONArray arr = new JSONArray();
      for (String s : store.setFavourite(name, on)) arr.put(s);
      try {
        return new JSONObject().put("favourites", arr).toString();
      } catch (JSONException e) {
        return "{\"favourites\":[]}";
      }
    }

    @JavascriptInterface public String packAction(String packId, String action) {
      try {
        if ("get".equals(action)) store.startDownload(packId, false);
        else if ("retry".equals(action)) store.startDownload(packId, true);
        else if ("stop".equals(action)) store.stopDownload(packId);
        else if ("remove".equals(action)) store.removePack(packId);
        else if ("forget".equals(action)) store.forgetGithubRepo(packId);
        return "{\"ok\":true}";
      } catch (Exception e) {
        return "{\"ok\":false,\"detail\":" + Link.quote(String.valueOf(e.getMessage())) + "}";
      }
    }

    @JavascriptInterface public String addGithubRepos(String urls) {
      try {
        return store.addGithubRepos(urls, true).toString();
      } catch (Exception e) {
        return "{\"added\":[],\"errors\":[" + Link.quote(String.valueOf(e.getMessage())) + "],\"started\":false}";
      }
    }

    @JavascriptInterface public String uploadBase64(String fileName, String b64) {
      long maxB64 = (WallpapersStore.MAX_IMAGE_BYTES * 4L / 3L) + 64L;
      if (b64 == null || b64.isEmpty() || b64.length() > maxB64) {
        return "{\"ok\":false,\"detail\":\"picture is over 100 MB\"}";
      }
      try {
        byte[] data = android.util.Base64.decode(b64, android.util.Base64.DEFAULT);
        String saved = store.saveUpload(fileName, data);
        return new JSONObject().put("ok", true).put("name", saved).toString();
      } catch (Exception | OutOfMemoryError e) {
        return "{\"ok\":false,\"detail\":" + Link.quote(String.valueOf(e.getMessage())) + "}";
      }
    }

    @JavascriptInterface public String getParticles() {
      return Walls.readLookJson(WallpapersActivity.this).toString();
    }

    @JavascriptInterface public String saveParticles(String json) {
      try {
        JSONObject patch = new JSONObject(json);
        String snd = patch.optString("sound", "");
        if (("phone".equals(snd) || "mic".equals(snd))
            && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
          runOnUiThread(() -> {
            if (!isDestroyed() && !isFinishing()) {
              requestPermissions(new String[] {Manifest.permission.RECORD_AUDIO}, REQ_AUDIO);
            }
          });
        }
        return Walls.saveLookJson(WallpapersActivity.this, patch).toString();
      } catch (JSONException e) {
        return Walls.readLookJson(WallpapersActivity.this).toString();
      }
    }

    @JavascriptInterface public String getWidgets() {
      return WidgetKit.presetsJson(WallpapersActivity.this).toString();
    }

    @JavascriptInterface public String addWidget(String kind) {
      String cls = kind == null ? null : WidgetKit.WIDGET_MAP.get(kind);
      if (cls == null) return "{\"ok\":false,\"message\":\"Unknown widget.\"}";
      AppWidgetManager m = getSystemService(AppWidgetManager.class);
      boolean asked = false;
      try {
        asked = m != null && m.isRequestPinAppWidgetSupported()
            && m.requestPinAppWidget(new ComponentName(WallpapersActivity.this, cls), null, null);
      } catch (RuntimeException e) {
        asked = false;
      }
      String msg = asked
          ? "Android opened its widget placement prompt."
          : "Long-press an empty spot on your home screen, tap Widgets, then Forge Wallpapers.";
      return "{\"ok\":" + asked + ",\"message\":" + Link.quote(msg) + "}";
    }

    @JavascriptInterface public String studioState() {
      return WidgetStudio.studioJson(WallpapersActivity.this).toString();
    }

    @JavascriptInterface public String studioSave(String json) {
      try {
        JSONObject clean = WidgetStudio.saveDesign(WallpapersActivity.this, new JSONObject(json), -1);
        MediaBridge.syncActive(WallpapersActivity.this);
        return new JSONObject().put("ok", true).put("design", clean).toString();
      } catch (JSONException e) {
        return "{\"ok\":false,\"error\":\"Invalid widget design\"}";
      }
    }

    @JavascriptInterface public String studioDelete(String id) {
      WidgetStudio.deleteDesign(WallpapersActivity.this, id);
      return "{\"ok\":true}";
    }

    @JavascriptInterface public String studioPin(String designId, String size) {
      WidgetStudio.setPendingPinDesign(WallpapersActivity.this, designId);
      Class<?> cls = CustomWidget.providerForSize(size);
      AppWidgetManager m = getSystemService(AppWidgetManager.class);
      boolean asked = false;
      try {
        asked = m != null && m.isRequestPinAppWidgetSupported()
            && m.requestPinAppWidget(new ComponentName(WallpapersActivity.this, cls), null, null);
      } catch (RuntimeException e) {
        asked = false;
      }
      String msg = asked
          ? "Android opened its widget placement prompt."
          : "Long-press your home screen, tap Widgets, then pick Forge custom (" + (size == null ? "card" : size) + ").";
      return "{\"ok\":" + asked + ",\"message\":" + Link.quote(msg) + "}";
    }

    @JavascriptInterface public void openTheme() {
      runOnUiThread(() -> {
        if (!isDestroyed() && !isFinishing()) {
          startActivity(new Intent(WallpapersActivity.this, ThemeActivity.class));
        }
      });
    }

    @JavascriptInterface public void openVisualiser() {
      runOnUiThread(() -> {
        if (!isDestroyed() && !isFinishing()) {
          startActivity(new Intent(WallpapersActivity.this, PlayerActivity.class));
        }
      });
    }

    @JavascriptInterface public void setVisualiserLive(final String lookId) {
      runOnUiThread(() -> {
        if (isDestroyed() || isFinishing()) return;
        if (lookId != null && !lookId.isEmpty()) WallPick.use(WallpapersActivity.this, lookId);
        if (WallPick.active(WallpapersActivity.this)) {
          Toast.makeText(WallpapersActivity.this, "Visualiser live wallpaper updated.", Toast.LENGTH_SHORT).show();
        } else {
          LiveWall.open(WallpapersActivity.this, new ComponentName(WallpapersActivity.this, VizWallpaper.class));
        }
      });
    }
  }
}
