package app.forge.phone;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.DownloadManager;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.net.http.SslCertificate;
import android.net.http.SslError;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.PowerManager;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.SslErrorHandler;
import android.webkit.URLUtil;
import android.webkit.CookieManager;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;
import android.widget.Toast;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Forge on the phone: one WebView. The start page and the apps that run on
 * the phone alone come from this APK's own files, each on its own made-up
 * https origin (start.offline.forge, focus.offline.forge, ...) that never
 * reaches the network. The laptop's phone hub opens at the saved address;
 * its sign-in is the laptop's. No password is kept in the app; a paired
 * computer's sign-in token stays in the WebView's own cookie store.
 *
 * ForgeAndroid.profile() tells a page how strong this phone is (memory,
 * processor, Android's thermal status, battery and battery saver; nothing
 * that names the phone or its owner), so Forge scales its heavy features to
 * it (shared/perf/device.json, Relay task 596). A page's fullscreen request
 * (a game) fills the screen with the system bars hidden; Back leaves it.
 *
 * Two ways to a computer (Relay tasks 666 & 2159). Paired, the usual one: a
 * Forge computer's phone link on home Wi-Fi or over Forge Link (end-to-end
 * encrypted P2P UDP, no Tailscale required). The start page takes its address,
 * check code and pairing code (typed, pasted, from a forge-phone://pair link
 * the camera opens, or an address found on Wi-Fi); Link.java pins the
 * computer's own certificate by the check code and pairs, while exchanging
 * Forge Link public keys for away-from-home connections. Several computers
 * stay paired side by side, each with its own token in WebView's cookie store
 * and its own pin in this app's private settings; only that certificate is
 * accepted for that address. Optional legacy Tailscale (.ts.net) stays
 * available if the user enables it.
 */
public class Main extends Activity {
  static final String LOCAL = ".offline.forge";
  static final String START = "start" + LOCAL;
  static final int HUB_PORT = 9464;
  static final int DARK = Color.rgb(15, 17, 21);
  static final int PANEL = Color.rgb(23, 26, 33);
  static final int TEXT = Color.rgb(231, 233, 238);
  static final int MUTED = Color.rgb(162, 171, 192);
  static final int ACCENT = Color.rgb(230, 163, 200);
  boolean pageGone;
  WebView web;
  LinearLayout bar;
  LinearLayout barSwitch;
  TextView barTitle;
  final List<Uri> sharing = new ArrayList<>();
  SharedPreferences prefs;
  ValueCallback<Uri[]> picking;
  FrameLayout root;
  View full;
  WebChromeClient.CustomViewCallback fullDone;
  HardwareProfile.Monitor hardwareMonitor;

  @Override
  protected void onCreate(Bundle saved) {
    super.onCreate(saved);
    prefs = getSharedPreferences("forge", MODE_PRIVATE);
    migrate();
    noteUpdated();
    Updates.Done.page = this;
    Link.loopbackOk = JobsWidget.emulator();
    getWindow().setStatusBarColor(DARK);
    getWindow().setNavigationBarColor(DARK);
    web = new WebView(this);
    web.setBackgroundColor(DARK);
    WebSettings s = web.getSettings();
    s.setJavaScriptEnabled(true);
    s.setDomStorageEnabled(true);
    s.setMediaPlaybackRequiresUserGesture(false);
    s.setAllowFileAccess(false);
    s.setAllowContentAccess(false);
    CookieManager.getInstance().setAcceptCookie(true);
    web.setWebViewClient(new Client());
    web.setWebChromeClient(new Chrome());
    web.setDownloadListener((url, agent, disposition, mime, length) -> download(url, agent, disposition, mime));
    web.addJavascriptInterface(new Device(), "ForgeAndroid");
    hardwareMonitor = new HardwareProfile.Monitor(this, profileJson ->
        runOnUiThread(() -> {
          Uri cur = Uri.parse(web.getUrl() == null ? "" : web.getUrl());
          if ("https".equals(cur.getScheme()) && cur.getHost() != null && cur.getHost().endsWith(LOCAL)) {
            web.evaluateJavascript("window.forgeHardwareChanged && forgeHardwareChanged(" + profileJson + ")", null);
          }
        }));
    LinearLayout column = new LinearLayout(this);
    column.setOrientation(LinearLayout.VERTICAL);
    column.addView(makeBar(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));
    column.addView(web, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
    root = new FrameLayout(this);
    root.addView(column, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    setContentView(root);
    // a share is taken once: not again when Android brings the app back after
    // closing it, or from the recent apps list (the files would go twice)
    if (saved == null && (getIntent().getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0) {
      takeShare(getIntent());
    }
    String jobs = jobsPage(getIntent());
    String offline = offlinePage(getIntent());
    String edit = studioEditPage(getIntent());
    if (jobs != null) openJobs(jobs);
    else if (edit != null) web.loadUrl(edit);
    else if (offline != null) web.loadUrl(offline);
    else if (saved != null && !saved.getBoolean("forge_page_gone")) web.restoreState(saved);
    else web.loadUrl(startUrl(saved != null ? null : getIntent()));
    if (saved != null && saved.getBoolean("forge_page_gone")) {
      Toast.makeText(this, "That page stopped on the tablet (often too little memory), so Forge started again.", Toast.LENGTH_LONG).show();
    }
  }

  @Override
  protected void onNewIntent(Intent intent) {
    super.onNewIntent(intent);
    setIntent(intent);
    String jobs = jobsPage(intent);
    String offline = offlinePage(intent);
    String edit = studioEditPage(intent);
    if (jobs != null) openJobs(jobs);
    else if (edit != null) web.loadUrl(edit);
    else if (offline != null) web.loadUrl(offline);
    else if (pairLink(intent) != null || takeShare(intent)) web.loadUrl(startUrl(intent));
  }

  /** CustomWidget ✎ tap: open Forge Studio focused on that widget's design. */
  String studioEditPage(Intent intent) {
    if (intent == null || !CustomWidget.ACTION_EDIT.equals(intent.getAction())) return null;
    if ((intent.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return null;
    String id = intent.getStringExtra("design_id");
    int wid = intent.getIntExtra("widget_id", -1);
    intent.setAction(Intent.ACTION_MAIN);
    if (id != null && id.matches("[a-z0-9_-]{1,40}")) {
      return startUrl(null) + "&edit=" + Uri.encode(id) + "&widget=" + wid + "#studio";
    }
    return startUrl(null) + "#studio";
  }

  /** QuickForgeWidget / NextUpWidget / CustomWidget tap: an offline Forge app or start workspace pane. */
  String offlinePage(Intent intent) {
    if (intent == null || !QuickForgeWidget.OPEN_OFFLINE.equals(intent.getAction())) return null;
    if ((intent.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return null;
    String app = intent.getStringExtra("app");
    String pane = intent.getStringExtra("pane");
    intent.setAction(Intent.ACTION_MAIN);
    if (app != null && app.matches("[a-z0-9-]{1,32}")) {
      return "https://" + app + LOCAL + "/";
    }
    if (pane != null && pane.matches("home|apps|studio|wallpaper|computers|settings")) {
      return startUrl(null) + "#" + pane;
    }
    return null;
  }

  void openJobs(String url) {
    JSONObject entry = computerAt(Uri.parse(url));
    if (entry != null && entry.optBoolean("owner")) switchComputer(entry, "#relay");
    else web.loadUrl(url);
  }

  /** The Forge jobs widget's tap: that paired computer's Jobs page (no other address). */
  String jobsPage(Intent intent) {
    if (intent == null || !JobsWidget.OPEN.equals(intent.getAction())) return null;
    // back from recents after the app was closed: the old tap, not a new one
    if ((intent.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return null;
    String host = intent.getStringExtra("host");
    intent.setAction(Intent.ACTION_MAIN); // once: not again when the activity is made again
    JSONObject c = computer(host);
    if (c == null) return null;
    return Link.origin(host) + (c.optBoolean("owner") ? "/#relay" : "/#jobs");
  }

  // -- the jobs widget (Relay task 1301) -------------------------------------------

  final android.os.Handler ticks = new android.os.Handler(android.os.Looper.getMainLooper());
  final Runnable tick = new Runnable() {
    @Override
    public void run() {
      if (WidgetKit.allRemoteWidgetIds(Main.this).length > 0) JobsWidget.refreshSoon(Main.this, false);
      ticks.postDelayed(this, 2 * 60 * 1000L);
    }
  };

  @Override
  protected void onResume() {
    super.onResume();
    web.onResume();
    Updates.Done.front = true;
    Intent ask = Updates.Done.pending; // the installer's question, held while Forge was out of sight
    if (ask != null) {
      Updates.Done.pending = null;
      try {
        startActivity(ask);
      } catch (RuntimeException e) {
        answer("{\"update\":\"failed\",\"error\":\"Android did not show its install question. Try again.\"}");
      }
    }
    resumeUpdate();
    wallBack();
    answer("{\"resumed\":true}"); // the home page reads the theme and updates again
    // Cookie reads and widget redraws make several synchronous system calls.
    // Queue them behind the first draw, and cancel if we leave before it.
    root.postOnAnimation(afterFirstFrame);
  }

  final Runnable afterFirstFrame = () -> ticks.post(this::refreshWidgetsIfVisible);

  void refreshWidgetsIfVisible() {
    if (!Updates.Done.front || Updates.Done.page != this) return;
    // the widget signs in with each computer's token, copied from the WebView's
    // cookie store (where the pairing put it) into this app's own store
    JSONArray list = computers();
    for (int i = 0; i < list.length(); i++) {
      JSONObject c = list.optJSONObject(i);
      String host = c == null ? "" : c.optString("host");
      String token = host.isEmpty() ? "" : token(host);
      if (!token.isEmpty()) JobsWidget.keepToken(this, host, token);
    }
    ticks.removeCallbacks(tick);
    ticks.post(tick); // ask now, and every 2 minutes while the app is open
    if (hardwareMonitor != null) hardwareMonitor.attach();
    WidgetKit.redrawLocalWidgets(this);
  }

  @Override
  protected void onPause() {
    super.onPause();
    Updates.Done.front = false;
    root.removeCallbacks(afterFirstFrame);
    ticks.removeCallbacks(tick);
    if (hardwareMonitor != null) hardwareMonitor.detach();
    web.onPause(); // the home page's moving parts rest while Forge is out of sight
  }

  @Override
  protected void onDestroy() {
    if (Updates.Done.page == this) Updates.Done.page = null;
    super.onDestroy();
  }

  @Override
  public void onConfigurationChanged(Configuration newConfig) {
    super.onConfigurationChanged(newConfig);
    showBar(web.getUrl());
    if (hardwareMonitor != null) hardwareMonitor.emitIfChanged();
  }

  // -- the visualiser and the wallpaper, folded in (task 1316) ---------------------

  void openVisualiser() {
    startActivity(new Intent(this, app.forge.visualiser.PlayerActivity.class));
  }

  void openTheme() {
    startActivity(new Intent(this, app.forge.theme.ThemeActivity.class));
  }

  void openWallpapersStudio() {
    startActivity(new Intent(this, WallpapersActivity.class));
  }

  /** The Forge theme picked in Wallpaper and widgets (its colours and picture), for the home page. */
  WebResourceResponse lookJson() {
    String id = getSharedPreferences("look", MODE_PRIVATE).getString("theme", "midnight");
    try {
      JSONArray all = new JSONArray(app.forge.look.Themes.read(this, "themes.json"));
      JSONObject pick = null;
      for (int i = 0; i < all.length(); i++) {
        JSONObject t = all.optJSONObject(i);
        if (t == null) continue;
        if (pick == null || id.equals(t.optString("id"))) pick = t;
        if (id.equals(t.optString("id"))) break;
      }
      if (pick == null) return json("{}");
      SharedPreferences look = getSharedPreferences("look", MODE_PRIVATE);
      String picture = look.getString("picture", "theme");
      if ("none".equals(picture)) pick.put("wall", "");
      else if (picture != null && picture.startsWith("content://")) pick.put("wall", "home-picture");
      String kind = look.getString("kind", "theme");
      if (!"theme".equals(kind)) pick.put("particles", kind);
      app.forge.look.Pacer pacer = new app.forge.look.Pacer(this);
      pacer.setWanted(look.getInt("fps", 60));
      int fps = pacer.fps();
      pick.put("particle_kind", kind).put("particle_amount", look.getFloat("amount", 1f))
          .put("particle_size", look.getFloat("size", 1f))
          .put("particle_speed", look.getFloat("speed", 1f))
          .put("particle_fps", fps).put("animations", fps > 0)
          .put("click_sparks", look.getBoolean("taps", true))
          .put("dim", look.getFloat("dim", 0.12f));
      return json(pick.toString());
    } catch (IOException | JSONException e) {
      return json("{}");
    }
  }

  // -- wallpapers and widgets from the start page (task 1322) ---------------------

  static final String THEME_WALL = "app.forge.theme.ThemeWallpaper";
  static final String VIZ_WALL = "app.forge.visualiser.VizWallpaper";

  /** What the wallpaper is now and what each Forge wallpaper shows, for the
      start page's Wallpapers section. */
  WebResourceResponse wallsJson() {
    String now = "still";
    try {
      android.app.WallpaperInfo info = android.app.WallpaperManager.getInstance(this).getWallpaperInfo();
      if (info != null) {
        boolean mine = getPackageName().equals(info.getPackageName());
        now = mine && THEME_WALL.equals(info.getServiceName()) ? "theme"
            : mine && VIZ_WALL.equals(info.getServiceName()) ? "visualiser" : "other";
      }
    } catch (RuntimeException e) {
      now = "unknown";
    }
    android.appwidget.AppWidgetManager widgets = getSystemService(android.appwidget.AppWidgetManager.class);
    try {
      JSONObject o = new JSONObject()
          .put("now", now)
          .put("allowed", android.app.WallpaperManager.getInstance(this).isWallpaperSupported()
              && android.app.WallpaperManager.getInstance(this).isSetWallpaperAllowed())
          .put("theme", app.forge.theme.Walls.theme(this))
          .put("look", app.forge.visualiser.WallPick.look(this))
          .put("pin", widgets != null && widgets.isRequestPinAppWidgetSupported())
          // task 1330: what "Set as live wallpaper" opens here (confirm, list, app or none)
          .put("live", app.forge.look.LiveWall.word(app.forge.look.LiveWall.way(this,
              new android.content.ComponentName(this, THEME_WALL))));
      // task 1334: exactly where to tap, in the tablet's own names, for each wallpaper
      JSONObject steps = new JSONObject();
      for (String[] w : new String[][] {{"theme", THEME_WALL}, {"visualiser", VIZ_WALL}}) {
        app.forge.look.LiveWall.Plan plan =
            app.forge.look.LiveWall.plan(this, new android.content.ComponentName(this, w[1]));
        steps.put(w[0], new org.json.JSONArray(plan.steps()));
        if (w[0].equals("theme")) o.put("live_app", plan.app).put("live_section", plan.section);
      }
      o.put("live_steps", steps);
      SharedPreferences look = getSharedPreferences("look", MODE_PRIVATE);
      app.forge.look.Pacer pacer = new app.forge.look.Pacer(this);
      pacer.setWanted(look.getInt("fps", 60));
      int fps = pacer.fps();
      String vizWallStatus = app.forge.visualiser.WallPick.status(this);
      String diagnostics = "Forge " + Updates.installedName(this) + "\n"
          + app.forge.look.LiveWall.diagnostics(this, new ComponentName(this, THEME_WALL))
          + "\nVisualiser wallpaper engine: " + (vizWallStatus.isEmpty() ? "not started yet" : vizWallStatus)
          + "\n" + WidgetKit.diagnostics(this)
          + "\nParticle kind: " + look.getString("kind", "theme")
          + "\nAmount: " + look.getFloat("amount", 1f)
          + "; size: " + look.getFloat("size", 1f)
          + "; speed: " + look.getFloat("speed", 1f)
          + "\nFrame limit: " + fps + "; " + pacer.why()
          + "\nSelected service does not by itself prove moving frames.";
      o.put("result", app.forge.look.LiveWall.result(this))
          .put("diagnostics", diagnostics)
          .put("widgets", WidgetKit.presetsJson(this))
          .put("media_access", MediaBridge.isAccessEnabled(this));
      return json(o.toString());
    } catch (JSONException e) {
      return json("{}");
    }
  }

  /** Use a Forge live wallpaper: a theme with particles, or a visualiser look.
      When that wallpaper is already the one in use, it changes at once with no
      system screen; otherwise Android's own screen asks to confirm (apps cannot
      set a live wallpaper by themselves), once. */
  /** The live wallpaper pick waiting on Android's confirm: kind and the pick before it. */
  SharedPreferences wallpaperPick() {
    return getSharedPreferences("wallpaper_pick", MODE_PRIVATE);
  }

  void clearWallpaperPick(String kind) {
    wallpaperPick().edit().remove(kind + "_before").remove(kind + "_requested").commit();
  }

  void wallLive(String kind, String id, boolean next) {
    boolean viz = "visualiser".equals(kind);
    String requestedKind = viz ? "visualiser" : "theme";
    String before = wallpaperPick().getString(requestedKind + "_before", null);
    if (before == null) before = viz ? app.forge.visualiser.WallPick.look(this) : app.forge.theme.Walls.theme(this);
    // Keep each kind's original choice across retries and unreadable system state.
    if (!wallpaperPick().edit().putString(requestedKind + "_before", before)
        .putString(requestedKind + "_requested", id).commit()) return;
    boolean known = viz ? app.forge.visualiser.WallPick.use(this, id) : app.forge.theme.Walls.use(this, id);
    if (!known) { wallBack(); answer("{\"resumed\":true}"); return; }
    boolean active = viz ? app.forge.visualiser.WallPick.active(this) : app.forge.theme.Walls.active(this);
    if (active) {
      clearWallpaperPick(requestedKind);
      Toast.makeText(this, "Wallpaper changed", Toast.LENGTH_SHORT).show();
      answer("{\"resumed\":true}");
      return;
    }
    // task 1330: the tablet's own wallpaper screen, however its maker named it

    // it says where to tap there itself (task 1334)
    ComponentName service = new ComponentName(this, viz ? VIZ_WALL : THEME_WALL);
    int opened = (next ? app.forge.look.LiveWall.openNext(this, service)
        : app.forge.look.LiveWall.open(this, service)).kind;
    if (opened != app.forge.look.LiveWall.NONE) return;
    wallBack();
    answer("{\"resumed\":true}");
  }

  /** A theme's picture as a plain wallpaper on the home screen, the lock screen or both. */
  void wallStill(String id, String where) {
    int which = "lock".equals(where) ? android.app.WallpaperManager.FLAG_LOCK
        : "home".equals(where) ? android.app.WallpaperManager.FLAG_SYSTEM
        : android.app.WallpaperManager.FLAG_SYSTEM | android.app.WallpaperManager.FLAG_LOCK;
    String done = "lock".equals(where) ? "Set on the lock screen"
        : "home".equals(where) ? "Set on the home screen" : "Set on the home and lock screens";
    Toast.makeText(this, "Setting the picture...", Toast.LENGTH_SHORT).show();
    new Thread(() -> {
      String err = app.forge.theme.Walls.still(this, id, which);
      runOnUiThread(() -> {
        Toast.makeText(this, err == null ? done : err, Toast.LENGTH_LONG).show();
        app.forge.look.LiveWall.recordResult(this, err == null
            ? "Still picture applied. This does not enable animation." : err);
        answer("{\"resumed\":true}");
      });
    }, "forge-still-wallpaper").start();
  }

  /** Put a Forge widget on the home screen: Android shows its own Add box. */
  void widgetAdd(String kind) {
    String cls = kind == null ? null : WIDGETS.get(kind);
    if (cls == null) return;
    android.appwidget.AppWidgetManager m = getSystemService(android.appwidget.AppWidgetManager.class);
    boolean asked = false;
    try {
      asked = m != null && m.isRequestPinAppWidgetSupported()
          && m.requestPinAppWidget(new android.content.ComponentName(this, cls), null, null);
    } catch (RuntimeException e) {
      asked = false;
    }
    if (asked) {
      answer("{\"widget_add\":{\"ok\":true,\"kind\":" + Link.quote(kind)
          + ",\"message\":\"Android opened its widget placement prompt. If your launcher does not show one, long-press the home screen, tap Widgets, then Forge.\"}}");
    } else {
      String msg = "This home screen adds widgets itself: long-press an empty spot on the home screen, tap Widgets, then Forge.";
      Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
      answer("{\"widget_add\":{\"ok\":false,\"kind\":" + Link.quote(kind) + ",\"message\":" + Link.quote(msg) + "}}");
    }
  }

  void openMediaAccess() {
    try {
      startActivity(MediaBridge.accessSettingsIntent());
    } catch (ActivityNotFoundException e) {
      Toast.makeText(this, "Open Android Settings, Notifications, Notification access, then enable Forge.", Toast.LENGTH_LONG).show();
    }
  }

  /** Pin a custom Studio widget design onto the home screen via Android's AppWidgetManager. */
  void studioPin(String designId, String size) {
    WidgetStudio.setPendingPinDesign(this, designId);
    Class<?> cls = CustomWidget.providerForSize(size);
    android.appwidget.AppWidgetManager m = getSystemService(android.appwidget.AppWidgetManager.class);
    boolean asked = false;
    try {
      asked = m != null && m.isRequestPinAppWidgetSupported()
          && m.requestPinAppWidget(new android.content.ComponentName(this, cls), null, null);
    } catch (RuntimeException e) {
      asked = false;
    }
    if (asked) {
      answer("{\"widget_add\":{\"ok\":true,\"kind\":\"custom\",\"message\":\"Android opened its widget placement prompt.\"}}");
    } else {
      String msg = "Long-press an empty spot on your home screen, tap Widgets, then Forge, and pick Forge custom (" + (size == null ? "card" : size) + ").";
      Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
      answer("{\"widget_add\":{\"ok\":false,\"kind\":\"custom\",\"message\":" + Link.quote(msg) + "}}");
    }
  }

  static String reqHeader(WebResourceRequest req, String lowerName) {
    Map<String, String> h = req == null ? null : req.getRequestHeaders();
    if (h == null) return null;
    for (Map.Entry<String, String> e : h.entrySet()) {
      if (lowerName.equalsIgnoreCase(e.getKey())) return e.getValue();
    }
    return null;
  }

  static boolean sameOriginFetch(WebResourceRequest req, String customHeader) {
    if (req == null || !"GET".equals(req.getMethod())) return false;
    if (!"1".equals(reqHeader(req, customHeader))) return false;
    String site = reqHeader(req, "sec-fetch-site");
    return site == null || "same-origin".equals(site);
  }

  WebResourceResponse studioSave(Uri uri, WebResourceRequest req) {
    if (!sameOriginFetch(req, "x-forge-studio")) return json(403, "Studio requests must come from Forge");
    try {
      String raw = uri.getQueryParameter("design");
      int wid = -1;
      try { wid = Integer.parseInt(uri.getQueryParameter("widget")); } catch (RuntimeException ignored) {}
      JSONObject clean = WidgetStudio.saveDesign(this, raw == null ? new JSONObject() : new JSONObject(raw), wid);
      JobsWidget.plan(this);
      MediaBridge.syncActive(this);
      JSONObject out = new JSONObject()
          .put("ok", true)
          .put("design", clean)
          .put("studio", WidgetStudio.studioJson(this));
      return json(out.toString());
    } catch (JSONException e) {
      return json(400, "Invalid widget design");
    }
  }

  WebResourceResponse studioDelete(Uri uri, WebResourceRequest req) {
    if (!sameOriginFetch(req, "x-forge-studio")) return json(403, "Studio requests must come from Forge");
    WidgetStudio.deleteDesign(this, uri.getQueryParameter("id"));
    try {
      return json(new JSONObject().put("ok", true).put("studio", WidgetStudio.studioJson(this)).toString());
    } catch (JSONException e) {
      return json("{}");
    }
  }

  WebResourceResponse studioCustom(Uri uri, WebResourceRequest req) {
    if (!sameOriginFetch(req, "x-forge-studio")) return json(403, "Studio requests must come from Forge");
    try {
      String raw = uri.getQueryParameter("custom");
      JSONObject saved = WidgetStudio.saveAppCustom(this, raw == null ? new JSONObject() : new JSONObject(raw));
      return json(new JSONObject().put("ok", true).put("app_custom", saved).toString());
    } catch (JSONException e) {
      return json(400, "Invalid customisation");
    }
  }

  WebResourceResponse forgeMediaState(Uri uri, WebResourceRequest req) {
    if (!sameOriginFetch(req, "x-forge-media")) return json(403, "Media state restricted to Forge apps");
    String incoming = uri.getQueryParameter("state");
    if (incoming != null && !incoming.isEmpty()) {
      WidgetStudio.updateForgeMedia(this, incoming);
    }
    return json(WidgetStudio.forgeMediaState(this).toString());
  }

  WebResourceResponse forgeMediaKey(Uri uri, WebResourceRequest req) {
    if (!sameOriginFetch(req, "x-forge-media")) return json(403, "Media keys restricted to Forge apps");
    String key = uri.getQueryParameter("key");
    boolean ok = key != null && key.matches("prev|play|pause|next") && MediaBridge.control(this, key);
    return json("{\"ok\":" + ok + "}");
  }

  /** The start page's widget names and their classes (from WidgetKit declarative presets). */
  static final Map<String, String> WIDGETS = WidgetKit.WIDGET_MAP;

  // -- updates over the air (task 1316) -------------------------------------------

  static volatile boolean checking, fetching;
  static final long WAIT_FOR_ALLOW = 15L * 60 * 1000; // back from "allow" later than this: tap Update again

  /** After an update: remember which version came before, for the home page's note. */
  void noteUpdated() {
    long now = Updates.installedCode(this), seen = prefs.getLong("seen_code", 0);
    SharedPreferences.Editor e = prefs.edit().putLong("seen_code", now);
    if (now > seen) {
      Updates.clean(this, null);
      e.remove("update_waiting_at").remove("update_waiting_sha").remove("update_full")
          .remove("update_offer").remove("update_checked").remove("update_current");
    }
    if (seen != 0 && now > seen) e.putString("updated_from", prefs.getString("seen_name", "")).putLong("updated_at", System.currentTimeMillis());
    if (seen == 0 && Updates.updatedOver(this)) e.putString("updated_from", "").putLong("updated_at", System.currentTimeMillis());
    e.putString("seen_name", Updates.installedName(this)).apply();
  }

  List<Updates.Computer> pcs() {
    List<Updates.Computer> out = new ArrayList<>();
    JSONArray list = computers();
    for (int i = 0; i < list.length(); i++) {
      JSONObject c = list.optJSONObject(i);
      String host = c == null ? "" : c.optString("host");
      if (host.isEmpty()) continue;
      out.add(new Updates.Computer(host, c.optString("pin"), token(host), c.optString("name"),
          c.optString("link_peer"), c.optString("link_pub"), c.optString("link_rv"), linkEndpointsOf(c)));
    }
    return out;
  }

  String ownerCookie() {
    return laptop().isEmpty() ? null : CookieManager.getInstance().getCookie("https://" + laptop() + ":" + HUB_PORT);
  }

  /** Ask every source for a newer Forge; the page hears {"update":"checked"} and reads /update.json. */
  void checkUpdates() {
    if (checking || fetching) return;
    checking = true;
    List<Updates.Computer> pcs = pcs();
    String owner = laptop(), cookie = ownerCookie();
    prefs.edit().putBoolean("update_current", false).apply();
    answer("{\"update\":\"checking\"}");
    new Thread(() -> {
      List<String> said = new ArrayList<>();
      Updates.Offer found;
      try {
        found = Updates.check(this, pcs, owner, cookie, said);
      } catch (RuntimeException e) {
        said.add("the check stopped part way (" + e.getClass().getSimpleName() + ")");
        found = null;
      }
      Updates.Offer o = found;
      runOnUiThread(() -> {
        checking = false;
        SharedPreferences.Editor e = prefs.edit().putLong("update_checked", System.currentTimeMillis())
            .putString("update_said", new JSONArray(said).toString());
        Updates.Offer previous = offer();
        if (o != null && (previous == null || o.code >= previous.code)) {
          try {
            e.putString("update_offer", o.saved().toString());
            // Recheck a repaired patch unless a full download is already in progress.
            if (o.part(this, "full").length() == 0) e.remove("update_full");
          } catch (JSONException ignored) {
            // Keep the previous signed offer if this one cannot be saved.
          }
        }
        e.apply();
        Updates.Done.tell("{\"update\":\"checked\"}");
      });
    }).start();
  }

  Updates.Offer offer() {
    return Updates.Offer.saved(this);
  }

  /** Fetch, check and hand the offered build to Android's installer. */
  void installUpdate(Uri request) {
    Updates.Offer o = offer();
    if (fetching || checking) return;
    if (o == null || !o.sha256.equals(request.getQueryParameter("sha"))
        || !o.mode(this).equals(request.getQueryParameter("mode"))) {
      answer("{\"update\":\"checked\"}");
      return;
    }
    String mode = request.getQueryParameter("mode");
    fetching = true;
    JSONObject c = "computer".equals(o.kind) ? computer(o.host) : null;
    Updates.Computer pc = c == null ? null : new Updates.Computer(o.host, c.optString("pin"), token(o.host),
        c.optString("name"), c.optString("link_peer"), c.optString("link_pub"), c.optString("link_rv"), linkEndpointsOf(c));
    String cookie = o.host.equals(laptop()) ? ownerCookie() : null;
    answer("{\"update\":\"preparing\"}");
    new Thread(() -> {
      try {
        File f = Updates.fetch(this, o, mode, pc, cookie, (done, size) -> {
          if (done == size) Updates.Done.tell("{\"update\":\"verifying\"}");
          else Updates.Done.tell("{\"update\":\"downloading\",\"done\":" + done + ",\"size\":" + size + "}");
        });
        runOnUiThread(() -> handOver(f, o));
      } catch (Updates.Stop s) {
        updateFailed(o, s);
      } catch (RuntimeException e) {
        updateFailed(o, new Updates.Stop("The update stopped part way. Try again."));
      }
    }).start();
  }

  /** A download or a file that went wrong: a bad file is passed over by the next check. */
  void updateFailed(Updates.Offer o, Updates.Stop s) {
    if (s.badFile && o != null) Updates.refuse(this, o);
    String why = s.getMessage() + (s.badFile ? " Check for updates again to look for another copy." : "");
    runOnUiThread(() -> {
      fetching = false;
      Updates.Done.tell("{\"update\":\"failed\",\"error\":" + Link.quote(why) + "}");
    });
  }

  /** Android asks once whether Forge may install apps; after that the installer asks to confirm. */
  void handOver(File f, Updates.Offer o) {
    Main page = Updates.Done.page;
    if (page != this) {
      if (page == null) fetching = false;
      else page.handOver(f, o);
      return;
    }
    if (!getPackageManager().canRequestPackageInstalls()) {
      prefs.edit().putLong("update_waiting_at", System.currentTimeMillis())
          .putString("update_waiting_sha", o.sha256).apply();
      fetching = false;
      answer("{\"update\":\"allow\"}");
      try {
        startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:" + getPackageName())));
      } catch (ActivityNotFoundException e) {
        answer("{\"update\":\"failed\",\"error\":\"Open Settings, Apps, Forge, Install unknown apps, allow it, then tap Update again.\"}");
      }
      return;
    }
    prefs.edit().remove("update_waiting_at").remove("update_waiting_sha").apply();
    new Thread(() -> {
      try {
        Updates.install(this, f);
        answer("{\"update\":\"handed\"}");
      } catch (Updates.Stop s) {
        answer("{\"update\":\"failed\",\"error\":" + Link.quote(s.getMessage()) + "}");
      }
      runOnUiThread(() -> fetching = false);
    }).start();
  }

  /** Back from Android's "install unknown apps" switch: carry on with the checked file. */
  void resumeUpdate() {
    long asked = prefs.getLong("update_waiting_at", 0);
    if (asked == 0 || fetching) return;
    Updates.Offer o = offer();
    if (System.currentTimeMillis() - asked > WAIT_FOR_ALLOW || o == null
        || !o.sha256.equals(prefs.getString("update_waiting_sha", "")) || !o.file(this).isFile()) {
      prefs.edit().remove("update_waiting_at").remove("update_waiting_sha").apply();
      return;
    }
    File f = o.file(this);
    if (!getPackageManager().canRequestPackageInstalls()) return;
    fetching = true;
    new Thread(() -> {
      try {
        Updates.vet(this, f, o);
        runOnUiThread(() -> handOver(f, o));
      } catch (Updates.Stop s) {
        prefs.edit().remove("update_waiting_at").apply();
        updateFailed(o, s);
      } catch (RuntimeException e) {
        prefs.edit().remove("update_waiting_at").apply();
        runOnUiThread(() -> fetching = false);
      }
    }).start();
  }

  /** This Forge, the newer one found (if any), when and what was last asked; a due check starts. */
  WebResourceResponse updateJson() {
    long checked = prefs.getLong("update_checked", 0);
    boolean due = !fetching && System.currentTimeMillis() - checked > Updates.AUTO_EVERY;
    if (due) runOnUiThread(this::checkUpdates);
    Updates.Offer o = offer();
    JSONObject out = new JSONObject();
    try {
      out.put("version", Updates.installedName(this)).put("code", Updates.installedCode(this))
          .put("checked", checked).put("checking", checking || due).put("fetching", fetching)
          .put("current", prefs.getBoolean("update_current", false))
          .put("offer", o == null ? JSONObject.NULL : o.display(this))
          .put("said", new JSONArray(prefs.getString("update_said", "[]")))
          .put("updated_from", prefs.getString("updated_from", ""))
          .put("updated_at", prefs.getLong("updated_at", 0));
    } catch (JSONException e) {
      return json("{}");
    }
    return json(out.toString());
  }

  int dp(int v) {
    return Math.round(v * getResources().getDisplayMetrics().density);
  }

  /** The thin bar over a computer's or an app's pages: back to the start page, the name, reload. */
  View makeBar() {
    bar = new LinearLayout(this);
    bar.setOrientation(LinearLayout.HORIZONTAL);
    bar.setGravity(Gravity.CENTER_VERTICAL);
    bar.setBackgroundColor(PANEL);
    TextView home = barButton("‹  Forge", "Back to the start page and your computers");
    home.setTextColor(ACCENT);
    home.setTypeface(Typeface.DEFAULT_BOLD);
    home.setOnClickListener(v -> web.loadUrl(startUrl(null)));
    barTitle = new TextView(this);
    barTitle.setTextColor(MUTED);
    barTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
    barTitle.setSingleLine(true);
    barTitle.setEllipsize(TextUtils.TruncateAt.END);
    barTitle.setPadding(dp(8), 0, dp(8), 0);
    TextView reload = barButton("↻", "Reload");
    reload.setOnClickListener(v -> web.reload());
    barSwitch = new LinearLayout(this);
    barSwitch.setOrientation(LinearLayout.HORIZONTAL);
    barSwitch.setGravity(Gravity.CENTER_VERTICAL);
    bar.addView(home, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
    bar.addView(barTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    bar.addView(barSwitch, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
    bar.addView(reload, new LinearLayout.LayoutParams(dp(56), ViewGroup.LayoutParams.MATCH_PARENT));
    bar.setVisibility(View.GONE);
    return bar;
  }

  void switchComputer(JSONObject entry) {
    switchComputer(entry, "#relay");
  }

  /** Switch the WebView to a saved computer, probing its LAN, Forge Link, and alternate addresses. */
  void switchComputer(JSONObject entry, final String targetHash) {
    if (entry == null) return;
    String curHost = entry.optString("host");
    String pin = entry.optString("pin");
    String tok = token(curHost);
    List<String> candidates = new ArrayList<>();
    if (!curHost.isEmpty() && !curHost.startsWith("169.254.")) candidates.add(curHost);
    JSONArray alts = entry.optJSONArray("alts");
    if (alts != null) {
      for (int i = 0; i < alts.length(); i++) {
        String a = alts.optString(i);
        if (!a.isEmpty() && !a.startsWith("169.254.") && !candidates.contains(a)) candidates.add(a);
      }
    }
    if (candidates.isEmpty() && !curHost.isEmpty()) candidates.add(curHost);
    Toast.makeText(this, "Switching to " + (entry.optString("name").isEmpty() ? curHost : entry.optString("name")) + "…", Toast.LENGTH_SHORT).show();
    final String navHash = (targetHash == null || targetHash.isEmpty()) ? "#relay" : targetHash;
    new Thread(() -> {
      String live = Link.findPinned(candidates, pin);
      if (live == null) live = ensureForgeLinkFor(entry, tok);
      final String chosen = live != null ? live : candidates.get(0);
      String session = tok;
      if (live != null && entry.optBoolean("owner")) {
        try {
          if (tok.isEmpty() || Link.get(chosen, pin, "/hub/api/state", tok).status == 401) {
            session = resumeOwner(entry, chosen);
          }
        } catch (Link.Failure ignored) {
          // The hub can still present its ordinary sign-in page.
        }
      }
      final String current = session;
      runOnUiThread(() -> {
        if (computer(curHost) == null) return;
        if (!chosen.equals(curHost) && !current.isEmpty()) moveComputer(curHost, chosen, current);
        web.loadUrl(Link.origin(chosen) + "/" + navHash);
      });
    }, "forge-switch-pc").start();
  }

  TextView barButton(String text, String about) {
    TextView b = new TextView(this);
    b.setText(text);
    b.setContentDescription(about);
    b.setTextColor(TEXT);
    b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
    b.setGravity(Gravity.CENTER);
    b.setPadding(dp(16), 0, dp(16), 0);
    b.setClickable(true);
    b.setFocusable(true);
    TypedValue ripple = new TypedValue();
    getTheme().resolveAttribute(android.R.attr.selectableItemBackground, ripple, true);
    b.setBackgroundResource(ripple.resourceId);
    return b;
  }

  /** Show the bar on every page but the start page, named for where it is. */
  void showBar(String url) {
    Uri uri = Uri.parse(url == null ? "" : url);
    String host = uri.getHost() == null ? "" : uri.getHost();
    if (host.equals(START) || host.isEmpty()) {
      bar.setVisibility(View.GONE);
      return;
    }
    JSONObject c = computerAt(uri);
    String title;
    if (c != null) title = c.optString("name", "").isEmpty() ? c.optString("host") : c.optString("name");
    else if (host.endsWith(LOCAL)) title = "On this device";
    else title = host;
    barTitle.setText(title);
    barSwitch.removeAllViews();
    JSONArray allPcs = computers();
    if (allPcs.length() > 1) {
      for (int i = 0; i < allPcs.length(); i++) {
        JSONObject item = allPcs.optJSONObject(i);
        if (item == null) continue;
        String ih = item.optString("host");
        String displayName = item.optString("name").trim();
        String shortLbl = displayName.isEmpty() ? ih : displayName;
        boolean active = c != null && ih.equals(c.optString("host"));
        TextView btn = barButton(shortLbl, "Switch to " + shortLbl);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        btn.setPadding(dp(10), 0, dp(10), 0);
        btn.setTextColor(active ? ACCENT : MUTED);
        btn.setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        if (!active) {
          final JSONObject targetEntry = item;
          btn.setOnClickListener(v -> switchComputer(targetEntry));
        }
        btn.setSingleLine(true);
        barSwitch.addView(btn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
      }
      // Keep Back and Reload reachable with long names or a large system font.
      // Tablets keep direct switches when there is room for every label.
      int unbounded = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
      barSwitch.measure(unbounded, unbounded);
      int width = dp(getResources().getConfiguration().screenWidthDp);
      if (barSwitch.getMeasuredWidth() + dp(300) > width) {
        barSwitch.removeAllViews();
        TextView choose = barButton("PCs ▾", "Switch computer");
        choose.setSingleLine(true);
        choose.setPadding(dp(8), 0, dp(8), 0);
        choose.setOnClickListener(view -> {
          PopupMenu menu = new PopupMenu(this, view);
          JSONArray saved = computers();
          for (int i = 0; i < saved.length(); i++) {
            JSONObject item = saved.optJSONObject(i);
            if (item == null) continue;
            String address = item.optString("host");
            String label = item.optString("name").trim();
            menu.getMenu().add(label.isEmpty() ? address : label)
                .setEnabled(c == null || !address.equals(c.optString("host")))
                .setOnMenuItemClickListener(selected -> {
                  switchComputer(item);
                  return true;
                });
          }
          menu.show();
        });
        barSwitch.addView(choose, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
      }
    }
    bar.setVisibility(full == null ? View.VISIBLE : View.GONE);
  }

  /** A scanned or tapped forge-phone://pair?host=&check=&code= link, or null. */
  static Uri pairLink(Intent intent) {
    Uri data = intent == null ? null : intent.getData();
    if (data == null || !"forge-phone".equals(data.getScheme()) || !"pair".equals(data.getHost())) return null;
    return data;
  }

  /** Files shared to Forge from another app (the share sheet); true when there were some. */
  boolean takeShare(Intent intent) {
    if (intent == null) return false;
    List<Uri> got = new ArrayList<>();
    if (Intent.ACTION_SEND.equals(intent.getAction())) {
      Uri one = intent.getParcelableExtra(Intent.EXTRA_STREAM);
      if (one != null) got.add(one);
    } else if (Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())) {
      ArrayList<Uri> many = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
      if (many != null) got.addAll(many);
    }
    got.removeIf(u -> u == null || !"content".equals(u.getScheme()));
    if (got.isEmpty()) return false;
    sharing.clear();
    sharing.addAll(got.subList(0, Math.min(got.size(), 50)));
    return true;
  }

  /** The start page, with a pairing link's fields filled in (it never leaves the app). */
  String startUrl(Intent intent) {
    StringBuilder url = new StringBuilder("https://" + START + "/?owner=" + Uri.encode(laptop()));
    Uri link = pairLink(intent);
    if (link != null) {
      for (String k : new String[] {"host", "check", "code"}) {
        String v = link.getQueryParameter(k);
        if (v != null && v.length() < 80) url.append("&pair_").append(k).append('=').append(Uri.encode(v));
      }
    }
    return url.toString();
  }

  @Override
  protected void onSaveInstanceState(Bundle out) {
    super.onSaveInstanceState(out);
    // after a page crash the WebView is destroyed and holds nothing to save:
    // the new window opens the start page (not the app that just crashed)
    if (pageGone) out.putBoolean("forge_page_gone", true);
    else web.saveState(out);
  }

  @Override
  public void onBackPressed() {
    if (full != null) leaveFull();
    else if (web.canGoBack()) web.goBack();
    else if (!onStart(web)) web.loadUrl(startUrl(null));
    else super.onBackPressed();
  }

  String laptop() {
    return prefs.getString("host", "");
  }

  // -- the paired computers ------------------------------------------------------

  /** Every paired computer: [{host, pin, name, may}], in the order they were paired. */
  JSONArray computers() {
    try {
      return new JSONArray(prefs.getString("computers", "[]"));
    } catch (JSONException e) {
      return new JSONArray();
    }
  }

  void saveComputers(JSONArray list) {
    prefs.edit().putString("computers", list.toString()).apply();
  }

  /** 0.3 kept one computer as "home" and "pin": it becomes the first of the list. */
  void migrate() {
    String home = prefs.getString("home", ""), pin = prefs.getString("pin", "");
    if (home.isEmpty()) return;
    JSONArray list = computers();
    try {
      if (computer(home) == null && !pin.isEmpty()) list.put(new JSONObject().put("host", home).put("pin", pin).put("name", ""));
    } catch (JSONException e) {
      return;
    }
    saveComputers(list);
    prefs.edit().remove("home").remove("pin").apply();
  }

  JSONObject computer(String host) {
    if (host == null || host.isEmpty()) return null;
    JSONArray list = computers();
    for (int i = 0; i < list.length(); i++) {
      JSONObject c = list.optJSONObject(i);
      if (c == null) continue;
      if (host.equals(c.optString("host"))) return c;
      JSONArray alts = c.optJSONArray("alts");
      if (alts != null) {
        for (int j = 0; j < alts.length(); j++) {
          if (host.equals(alts.optString(j))) return c;
        }
      }
    }
    return null;
  }

  String pinFor(String host) {
    JSONObject c = computer(host);
    return c == null ? "" : c.optString("pin", "");
  }

  static java.util.Set<String> entryHosts(JSONObject c) {
    java.util.Set<String> hosts = new java.util.HashSet<>();
    if (c == null) return hosts;
    String h = c.optString("host");
    if (!h.isEmpty()) hosts.add(h);
    JSONArray alts = c.optJSONArray("alts");
    if (alts != null) {
      for (int i = 0; i < alts.length(); i++) {
        String a = alts.optString(i);
        if (!a.isEmpty()) hosts.add(a);
      }
    }
    return hosts;
  }

  /** Change or add one computer's entry (by host, alts or node_id), keeping the others. */
  synchronized void putComputer(JSONObject entry) {
    JSONArray list = computers(), out = new JSONArray();
    boolean put = false;
    String entryNode = entry.optString("node_id");
    java.util.Set<String> wantHosts = entryHosts(entry);
    for (int i = 0; i < list.length(); i++) {
      JSONObject c = list.optJSONObject(i);
      if (c == null) continue;
      boolean sameHost = c.optString("host").equals(entry.optString("host"));
      boolean sameNode = !entryNode.isEmpty() && entryNode.equals(c.optString("node_id"));
      boolean sharesAddr = false;
      for (String ch : entryHosts(c)) {
        if (wantHosts.contains(ch)) {
          sharesAddr = true;
          break;
        }
      }
      if (sameHost || sameNode || sharesAddr) {
        if (!put) {
          out.put(entry);
          put = true;
        }
      } else {
        out.put(c);
      }
    }
    if (!put) out.put(entry);
    saveComputers(out);
  }

  synchronized void dropComputer(String host) {
    JSONArray list = computers(), out = new JSONArray();
    for (int i = 0; i < list.length(); i++) {
      JSONObject c = list.optJSONObject(i);
      if (c != null && !c.optString("host").equals(host)) out.put(c);
    }
    saveComputers(out);
  }

  static String bare(String host) {
    return host != null && host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
  }

  /** The paired computer an https address is on (any of its ports), or null. */
  JSONObject computerAt(Uri uri) {
    if (uri == null || !"https".equals(uri.getScheme())) return null;
    return computer(bare(uri.getHost()));
  }

  boolean ours(Uri uri) {
    String host = uri.getHost();
    if (host == null || !"https".equals(uri.getScheme())) return false;
    return host.endsWith(LOCAL) || (!laptop().isEmpty() && host.equals(laptop())) || computerAt(uri) != null;
  }

  /** A paired computer's token from the WebView's cookie store ("" when none). */
  static String token(String host) {
    String all = CookieManager.getInstance().getCookie(Link.origin(host));
    if (all == null) return "";
    for (String part : all.split(";")) {
      String p = part.trim();
      if (p.startsWith(Link.COOKIE + "=")) return p.substring(Link.COOKIE.length() + 1);
    }
    return "";
  }

  void dropToken(String host) {
    if (host.isEmpty()) return;
    CookieManager cm = CookieManager.getInstance();
    cm.setCookie(Link.origin(host), Link.COOKIE + "=; Path=/; Secure; HttpOnly; SameSite=Strict; Max-Age=0");
    cm.flush();
  }

  static boolean onStart(WebView view) {
    Uri now = Uri.parse(view.getUrl() == null ? "" : view.getUrl());
    return START.equals(now.getHost());
  }

  /** Tell the start page how a pairing, a forget or a sending went. */
  void answer(String json) {
    runOnUiThread(() -> {
      if (onStart(web)) web.evaluateJavascript("window.forgeAnswer && forgeAnswer(" + json + ")", null);
    });
  }

  /** Exchange Forge Link public keys over an already-authenticated pinned hub connection. */
  void pairForgeLinkAsync(String host, String pin, String tok, String deviceName) {
    if (host == null || host.isEmpty() || pin == null || pin.isEmpty() || tok == null || tok.isEmpty()) return;
    new Thread(() -> {
      try {
        ForgeLink.Identity id = ForgeLinkService.loadOrCreateIdentity(getApplicationContext());
        Link.Reply boot = Link.get(host, pin, "/hub/api/bootstrap", tok);
        String csrf = Link.field(boot.body, "csrf");
        if (boot.status != 200 || csrf == null) return;
        String payload = "{\"pubkey\":" + Link.quote(id.pubB64)
            + ",\"name\":" + Link.quote(deviceName == null || deviceName.isEmpty() ? Build.MODEL : deviceName) + "}";
        Link.Reply r = Link.request("POST", host, pin, "/hub/api/link/pair",
            Link.COOKIE + "=" + tok, csrf, payload);
        if (r.status != 200) return;
        JSONObject resp = new JSONObject(r.body);
        JSONObject comp = resp.optJSONObject("computer");
        if (comp == null) return;
        String lp = comp.optString("peer_id");
        String lpub = comp.optString("pubkey");
        String lrv = comp.optString("rendezvous", ForgeLink.DEFAULT_RENDEZVOUS);
        String lname = comp.optString("name");
        JSONArray llan = comp.optJSONArray("lan");
        JSONArray lappPorts = comp.optJSONArray("app_ports");
        if (lp.isEmpty() || lpub.isEmpty()) return;
        runOnUiThread(() -> {
          JSONObject existing = computer(host);
          if (existing == null) return;
          try {
            existing.put("link_peer", lp).put("link_pub", lpub).put("link_rv", lrv);
            if (llan != null && llan.length() > 0) existing.put("link_lan", llan);
            if (lappPorts != null && lappPorts.length() > 0) existing.put("link_app_ports", lappPorts);
            if (!lname.isEmpty() && existing.optString("name").isEmpty()) existing.put("name", lname);
            putComputer(existing);
          } catch (JSONException ignored) {
            // keep existing pairing
          }
        });
      } catch (Exception ignored) {
        // older computer without /hub/api/link/pair still works over LAN
      }
    }, "forge-link-pair").start();
  }

  static List<String> linkEndpointsOf(JSONObject entry) {
    List<String> eps = new ArrayList<>();
    if (entry == null) return eps;
    JSONArray arr = entry.optJSONArray("link_lan");
    if (arr != null) {
      for (int i = 0; i < arr.length(); i++) {
        String ep = arr.optString(i).trim();
        if (!ep.isEmpty() && !eps.contains(ep)) eps.add(ep);
      }
    }
    String host = entry.optString("host", "").trim();
    if (!host.isEmpty() && !host.startsWith("127.") && !host.endsWith(".ts.net") && !host.contains(":")) {
      String fallback = host + ":49152";
      if (!eps.contains(fallback)) eps.add(fallback);
    }
    return eps;
  }

  private final java.util.Set<String> autoPairedHosts = java.util.Collections.newSetFromMap(
      new java.util.concurrent.ConcurrentHashMap<>());

  static int[] linkAppPortsOf(JSONObject entry) {
    if (entry == null) return new int[0];
    JSONArray arr = entry.optJSONArray("link_app_ports");
    if (arr == null || arr.length() == 0) return new int[0];
    List<Integer> list = new ArrayList<>();
    for (int i = 0; i < arr.length(); i++) {
      int p = arr.optInt(i, 0);
      if (p >= 1024 && p <= 65535 && p != Link.HUB_PORT && !list.contains(p)) list.add(p);
    }
    int[] out = new int[list.size()];
    for (int i = 0; i < list.size(); i++) out[i] = list.get(i);
    return out;
  }

  /** Bring up a Forge Link tunnel to a paired computer and return its deterministic loopback IP, or null. */
  String ensureForgeLinkFor(JSONObject entry, String tok) {
    if (entry == null) return null;
    String lp = entry.optString("link_peer");
    String lpub = entry.optString("link_pub");
    if (lp.isEmpty() || lpub.isEmpty()) return null;
    String lrv = entry.optString("link_rv", ForgeLink.DEFAULT_RENDEZVOUS);
    List<String> eps = linkEndpointsOf(entry);
    int[] appPorts = linkAppPortsOf(entry);
    try {
      ForgeLink.PeerTunnel t = ForgeLink.activeTunnel(lp);
      if (t == null) {
        ForgeLink.Identity id = ForgeLinkService.loadOrCreateIdentity(getApplicationContext());
        t = new ForgeLink.PeerTunnel(id, lp, lpub, lrv, eps, true);
        t.connect(8000, false);
        t.exposeTcpIfNeeded(Link.HUB_PORT);
      }
      for (int p : appPorts) {
        try { t.exposeTcpIfNeeded(p); } catch (IOException ignored) { /* best effort */ }
      }
      try {
        ForgeLinkService.startTunnel(this, lp, lpub, lrv, entry.optString("name", "Your PC"), eps, false, appPorts);
      } catch (RuntimeException ignored) {
        // Android 12+ may refuse background FGS start; in-process tunnel still works
      }
      if (tok != null && !tok.isEmpty()) {
        CookieManager.getInstance().setCookie(Link.origin(t.loopbackIp),
            Link.COOKIE + "=" + tok + "; Path=/; Secure; HttpOnly; SameSite=Strict; Max-Age=15552000");
        CookieManager.getInstance().flush();
      }
      return t.loopbackIp;
    } catch (IOException ignored) {
      return null;
    }
  }

  void pair(String host, String check, String code, String name) {
    new Thread(() -> {
      try {
        Link.Paired p = Link.pair(host, check, code, name);
        runOnUiThread(() -> {
          JSONObject old = computer(p.host);
          JSONObject entry = new JSONObject();
          try {
            entry.put("host", p.host).put("pin", p.fingerprint).put("name", old == null ? "" : old.optString("name"));
          } catch (JSONException e) {
            answer("{\"ok\":false,\"error\":\"The pairing could not be saved\"}");
            return;
          }
          putComputer(entry);
          web.clearSslPreferences(); // drop any cached proceed decision for an older cert
          CookieManager cm = CookieManager.getInstance();
          // answered once the cookie is really stored: the start page reads it at once (0.3 showed
          // an empty form until a restart)
          JobsWidget.keepToken(this, p.host, p.token);
          JobsWidget.refreshSoon(this, true);
          pairForgeLinkAsync(p.host, p.fingerprint, p.token, name);
          cm.setCookie(Link.origin(p.host), Link.COOKIE + "=" + p.token
              + "; Path=/; Secure; HttpOnly; SameSite=Strict; Max-Age=15552000", stored -> {
                cm.flush();
                answer("{\"ok\":true,\"host\":" + Link.quote(p.host) + "}");
              });
        });
      } catch (Link.Failure f) {
        answer("{\"ok\":false,\"error\":" + Link.quote(f.getMessage()) + "}");
      }
    }).start();
  }

  void loginOwner(String address, String username, String password, String check) {
    final boolean returnToPlay = web.getUrl() != null && web.getUrl().contains("play-login=1");
    String normalized = Link.ownerAddress(address);
    final String trustedPin = normalized == null ? "" : pinFor(normalized);
    new Thread(() -> {
      try {
        ForgeLink.Identity id = ForgeLinkService.loadOrCreateIdentity(getApplicationContext());
        Link.OwnerLogin ol = Link.login(address, username, password, check, trustedPin,
            (pin, challenge) -> DeviceLogin.proof(id, pin, challenge, "enrol", Build.MODEL));
        runOnUiThread(() -> {
          CookieManager cm = CookieManager.getInstance();
          List<String> cookieHosts = new ArrayList<>();
          cookieHosts.add(ol.host);
          boolean savedPrimary = false;
          try {
            JSONObject peersDoc = new JSONObject(ol.peersJson);
            String primaryId = peersDoc.optString("self_id");
            JSONArray peers = peersDoc.optJSONArray("peers");
            if (peers != null) {
              for (int i = 0; i < peers.length(); i++) {
                JSONObject p = peers.optJSONObject(i);
                if (p == null) continue;
                String pid = p.optString("id");
                String plabel = p.optString("label");
                String ppin = p.optString("pin");
                JSONArray phosts = p.optJSONArray("hosts");
                List<String> validHosts = new ArrayList<>();
                if (p.optBoolean("self") || pid.equals(primaryId)) validHosts.add(ol.host);
                if (phosts != null) {
                  for (int j = 0; j < phosts.length(); j++) {
                    String cand = Link.ownerAddress(phosts.optString(j));
                    if (cand != null && !validHosts.contains(cand)) validHosts.add(cand);
                  }
                }
                List<String> nonLinkLocal = new ArrayList<>();
                for (String vh : validHosts) {
                  if (!vh.startsWith("169.254.")) nonLinkLocal.add(vh);
                }
                if (!nonLinkLocal.isEmpty()) validHosts = nonLinkLocal;
                String rawPin = (p.optBoolean("self") || pid.equals(primaryId)) ? ol.fingerprint : ppin;
                String usePin = rawPin == null ? "" : rawPin.trim().toLowerCase(Locale.ROOT);
                if (validHosts.isEmpty() || !Link.isFingerprint(usePin)) continue;
                String mainHost = validHosts.get(0);
                JSONObject entry = new JSONObject()
                    .put("host", mainHost)
                    .put("pin", usePin)
                    .put("name", plabel)
                    .put("node_id", pid)
                    .put("owner", true)
                    .put("alts", new JSONArray(validHosts))
                    .put("may", new JSONArray("[\"remote\",\"media\",\"send\",\"jobs\"]"));
                putComputer(entry);
                if (mainHost.equals(ol.host) || validHosts.contains(ol.host)
                    || p.optBoolean("self") || pid.equals(primaryId)) savedPrimary = true;
                // Each trusted PC issues its own cookie after proof of the phone key.
                // Older hubs still use their shared session across the cluster.
                if (ol.deviceSession) {
                  if (usePin.equals(ol.fingerprint)) JobsWidget.keepToken(this, ol.host, ol.token);
                  continue;
                }
                for (String vh : validHosts) {
                  if (!cookieHosts.contains(vh)) cookieHosts.add(vh);
                  JobsWidget.keepToken(this, vh, ol.token);
                }
              }
            }
            if (!savedPrimary) {
              JSONObject prev = computer(ol.host);
              JSONObject fallback = new JSONObject()
                  .put("host", ol.host)
                  .put("pin", ol.fingerprint)
                  .put("name", ol.computer.isEmpty() && prev != null ? prev.optString("name") : ol.computer)
                  .put("owner", true)
                  .put("alts", new JSONArray().put(ol.host))
                  .put("may", new JSONArray("[\"remote\",\"media\",\"send\",\"jobs\"]"));
              if (prev != null && !prev.optString("node_id").isEmpty()) {
                fallback.put("node_id", prev.optString("node_id"));
              }
              putComputer(fallback);
              JobsWidget.keepToken(this, ol.host, ol.token);
            }
          } catch (JSONException e) {
            answer("{\"owner_login\":false,\"error\":\"Could not save sign-in details\"}");
            return;
          }
          web.clearSslPreferences(); // drop any cached proceed decision for an older cert
          String cookieAttr = "; Path=/; Secure; HttpOnly; SameSite=Strict; Max-Age=2592000";
          for (int i = 0; i < cookieHosts.size(); i++) {
            final String ch = cookieHosts.get(i);
            final boolean isLast = (i == cookieHosts.size() - 1);
            cm.setCookie(Link.origin(ch), Link.COOKIE + "=" + ol.token + cookieAttr, stored -> {
              if (isLast) {
                cm.flush();
                JobsWidget.refreshSoon(this, true);
                pairForgeLinkAsync(ol.host, ol.fingerprint, ol.token, Build.MODEL);
                JSONArray allSaved = computers();
                for (int pi = 0; pi < allSaved.length(); pi++) {
                  JSONObject pe = allSaved.optJSONObject(pi);
                  if (pe == null) continue;
                  String ph = pe.optString("host");
                  String pp = pe.optString("pin");
                  if (!ph.isEmpty() && !ph.equals(ol.host) && !pp.isEmpty()
                      && pe.optBoolean("owner") && cookieHosts.contains(ph)) {
                    pairForgeLinkAsync(ph, pp, ol.token, Build.MODEL);
                  }
                }
                answer("{\"owner_login\":true,\"host\":" + Link.quote(ol.host) + "}");
                web.loadUrl(returnToPlay ? "https://" + START + "/?play-host=" + Uri.encode(ol.host) + "#play" : Link.origin(ol.host) + "/#relay");
              }
            });
          }
        });
      } catch (Link.Failure f) {
        answer("{\"owner_login\":false,\"error\":" + Link.quote(f.getMessage()) + "}");
      }
    }, "forge-owner-login").start();
  }

  void forget(String host) {
    JSONObject existing = computer(host);
    final List<String> allHosts = new ArrayList<>();
    allHosts.add(host);
    if (existing != null) {
      String primary = existing.optString("host");
      if (!primary.isEmpty() && !allHosts.contains(primary)) allHosts.add(primary);
      JSONArray alts = existing.optJSONArray("alts");
      if (alts != null) {
        for (int i = 0; i < alts.length(); i++) {
          String a = alts.optString(i);
          if (!a.isEmpty() && !allHosts.contains(a)) allHosts.add(a);
        }
      }
    }
    String pin = pinFor(host), token = token(host);
    if (pin.isEmpty()) return;
    new Thread(() -> {
      try {
        String current = token;
        if (existing != null && existing.optBoolean("owner")
            && (token.isEmpty() || Link.get(host, pin, "/hub/api/state", token).status == 401)) {
          current = DeviceLogin.resume(ForgeLinkService.loadOrCreateIdentity(getApplicationContext()), host, pin);
        }
        if (!current.isEmpty()) Link.signOut(host, pin, current);
      } catch (Link.Failure f) {
        // The computer is away. Forget there still works from another signed-in device.
      }
      // Keep a live tunnel until the sign-out request has used it.
      if (existing != null && !existing.optString("link_peer").isEmpty()) {
        ForgeLink.PeerTunnel tunnel = ForgeLink.activeTunnel(existing.optString("link_peer"));
        if (tunnel != null) tunnel.close();
      }
      runOnUiThread(() -> {
        for (String h : allHosts) {
          dropToken(h);
          JobsWidget.forget(this, h);
        }
        GameStream.forget(this, allHosts, pin);
        dropComputer(allHosts.get(0));
        if (existing != null && !existing.optString("host").isEmpty()) {
          dropComputer(existing.optString("host"));
        }
        JobsWidget.drawAll(this);
        JobsWidget.plan(this);
        web.clearSslPreferences(); // no proceed decision for the old certificate stays
        answer("{\"ok\":true,\"forgot\":" + Link.quote(host) + "}");
      });
    }).start();
  }

  /** Send the files shared to Forge to one paired computer's inbox, one by one. */
  void send(String host) {
    String pin = pinFor(host), token = token(host);
    List<Uri> files = new ArrayList<>(sharing);
    if (pin.isEmpty() || files.isEmpty()) return;
    ContentResolver cr = getContentResolver();
    new Thread(() -> {
      int done = 0;
      String error = null;
      for (Uri u : files) {
        String name = "shared-file";
        long size = -1;
        try (Cursor c = cr.query(u, new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
          if (c != null && c.moveToFirst()) {
            if (!c.isNull(0)) name = c.getString(0);
            if (!c.isNull(1)) size = c.getLong(1);
          }
        } catch (RuntimeException e) {
          // a provider without names: the computer gets "shared-file"
        }
        answer("{\"sending\":" + (done + 1) + ",\"of\":" + files.size() + ",\"name\":" + Link.quote(name) + "}");
        try (InputStream in = cr.openInputStream(u)) {
          if (in == null) throw new IOException("unreadable");
          java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
          try (InputStream source = cr.openInputStream(u)) {
            if (source == null) throw new IOException("unreadable");
            byte[] block = new byte[1024 * 1024];
            for (int count; (count = source.read(block)) > 0;) digest.update(block, 0, count);
          }
          StringBuilder checksum = new StringBuilder();
          for (byte value : digest.digest()) checksum.append(String.format("%02x", value & 255));
          String transferId = Link.fingerprint((name + "\n" + size + "\n" + checksum).getBytes(java.nio.charset.StandardCharsets.UTF_8));
          String sendingName = name;
          int sendingNumber = done + 1;
          Link.Reply r = Link.uploadResumable(host, pin, token, name, in, size,
              transferId, checksum.toString(), (saved, total) -> answer("{\"sending\":" + sendingNumber
                  + ",\"of\":" + files.size() + ",\"name\":" + Link.quote(sendingName)
                  + ",\"saved\":" + saved + ",\"total\":" + total + "}"));
          if (r.status != 200) {
            error = Link.said(r);
            break;
          }
          done++;
        } catch (Link.Failure f) {
          error = f.getMessage();
          break;
        } catch (java.security.NoSuchAlgorithmException e) {
          error = "This device cannot check the file checksum.";
          break;
        } catch (IOException | RuntimeException e) {
          error = "This device could not read " + name + ".";
          break;
        }
      }
      int sent = done;
      String why = error;
      runOnUiThread(() -> {
        // only the files this send took: a share that came in meanwhile stays
        sharing.removeAll(files.subList(0, why == null ? files.size() : sent));
        answer("{\"ok\":" + (why == null) + ",\"sent\":" + sent + ",\"host\":" + Link.quote(host)
            + (why == null ? "" : ",\"error\":" + Link.quote(why)) + "}");
      });
    }).start();
  }

  static WebResourceResponse json(String body) {
    WebResourceResponse r = reply(200, "application/json", body);
    Map<String, String> h = new HashMap<>();
    h.put("Cache-Control", "no-store");
    r.setResponseHeaders(h);
    return r;
  }

  /** The start page's list: paired computers (no pins), the owner's address, files waiting. */
  WebResourceResponse computersJson() {
    JSONArray list = computers(), out = new JSONArray();
    for (int i = 0; i < list.length(); i++) {
      JSONObject c = list.optJSONObject(i);
      if (c == null) continue;
      try {
        out.put(new JSONObject().put("host", c.optString("host")).put("name", c.optString("name"))
            .put("owner", c.optBoolean("owner"))
            .put("node_id", c.optString("node_id"))
            .put("may", c.optJSONArray("may") == null ? new JSONArray() : c.optJSONArray("may")));
      } catch (JSONException e) {
        // skipped
      }
    }
    String body = "{\"computers\":" + out + ",\"owner\":" + Link.quote(laptop())
        + ",\"sharing\":" + sharing.size() + "}";
    return json(body);
  }

  /** Only the native client can answer a saved owner's challenge, over pinned TLS. */
  String resumeOwner(JSONObject entry, String host) throws Link.Failure {
    if (!entry.optBoolean("owner")) return "";
    String pin = entry.optString("pin");
    ForgeLink.Identity id = ForgeLinkService.loadOrCreateIdentity(getApplicationContext());
    String fresh = DeviceLogin.resume(id, host, pin);
    if (fresh.isEmpty()) return "";
    JSONObject saved = computer(entry.optString("host"));
    if (saved == null || !saved.optBoolean("owner") || !pin.equals(saved.optString("pin"))) return "";
    CookieManager cm = CookieManager.getInstance();
    cm.setCookie(Link.origin(host), Link.COOKIE + "=" + fresh
        + "; Path=/; Secure; HttpOnly; SameSite=Strict; Max-Age=2592000");
    cm.flush();
    JobsWidget.keepToken(this, host, fresh);
    return fresh;
  }

  /** One paired computer's view for the start page: its apps, name and what it lets this device do. */
  WebResourceResponse hubJson(String host) {
    // only the start page's own cards may start a look for a moved computer
    return json(hubBody(host, null, startShown));
  }

  /** Whether the start page is the page shown (set as each page starts loading). */
  volatile boolean startShown;

  /** hubJson's answer; `look`: when the computer does not answer, look for it at a new address. */
  String hubBody(String host, String known, boolean look) {
    JSONObject c = computer(host);
    if (c == null) return "{\"paired\":false}";
    String pin = c.optString("pin"), token = known != null ? known : token(host);
    String head = "{\"paired\":true,\"host\":" + Link.quote(host);
    try {
      Link.Reply r = token.isEmpty() ? null : Link.get(host, pin, "/hub/api/apps", token);
      if ((r == null || r.status == 401) && startShown && c.optBoolean("owner")) {
        token = resumeOwner(c, host);
        if (!token.isEmpty()) r = Link.get(host, pin, "/hub/api/apps", token);
      }
      if (r == null || r.status == 401) return head + ",\"signed_out\":true}";
      if (r.status != 200) return head + ",\"error\":" + Link.quote(Link.said(r)) + "}";
      try { // the computer's own name and what its owner lets this device do, kept for offline use
        JSONObject hub = new JSONObject(r.body);
        JSONObject entry = computer(host);
        if (entry != null) {
          // Only a paired hub lists its other addresses; merge them, never wipe saved ones.
          JSONArray addresses = hub.optJSONArray("addresses");
          if (addresses != null && addresses.length() > 0) {
            java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
            for (JSONArray list : new JSONArray[] {addresses, entry.optJSONArray("alts")}) {
              for (int i = 0; list != null && i < list.length(); i++) {
                String address = list.optString(i, "");
                if (!address.isEmpty() && seen.size() < 16) seen.add(address);
              }
            }
            entry.put("alts", new JSONArray(seen));
          }
          entry.put("name", hub.optString("computer", entry.optString("name")));
          entry.put("may", hub.optJSONArray("may") == null ? new JSONArray() : hub.optJSONArray("may"));
          putComputer(entry);
          if (entry.optString("link_peer").isEmpty() && autoPairedHosts.add(host)) {
            pairForgeLinkAsync(host, pin, token, Build.MODEL);
          }
        }
      } catch (JSONException e) {
        // an older Forge: no name, nothing extra allowed
      }
      return head + ",\"hub\":" + r.body + "}";
    } catch (Link.Failure f) {
      String at = look ? movedTo(host, token) : null;
      if (at != null) return "{\"moved_from\":" + Link.quote(host) + "," + hubBody(at, token, false).substring(1);
      return head + ",\"error\":" + Link.quote(f.getMessage()) + "}";
    }
  }

  /** When each address was last looked for or moved to (once a minute at most). */
  private static final Map<String, Long> lookedFor = new HashMap<>();

  /**
   * A paired computer that no longer answers at its Wi-Fi address may have
   * been given another one by the router: look on this Wi-Fi for the same
   * certificate and move the pairing there (task 1322), so it reconnects with
   * no new pairing. Only for plain home-network IPv4 addresses (not a
   * Tailscale one: that computer is away, not moved). The new address, or null.
   */
  String movedTo(String host, String token) {
    JSONObject c = computer(host);
    if (c == null) return null;
    // First check saved alternate addresses (e.g. Tailscale 100.x <-> home LAN IP)
    JSONArray alts = c.optJSONArray("alts");
    if (alts != null && alts.length() > 0) {
      List<String> altList = new ArrayList<>();
      for (int i = 0; i < alts.length(); i++) {
        String cand = alts.optString(i);
        if (!cand.isEmpty() && !cand.equals(host)) altList.add(cand);
      }
      String foundAlt = Link.findPinned(altList, c.optString("pin"));
      if (foundAlt != null) {
        moveComputer(host, foundAlt, token);
        return foundAlt;
      }
    }
    // Try Forge Link away-from-home tunnel before scanning local Wi-Fi.
    String flHost = ensureForgeLinkFor(c, token);
    if (flHost != null) {
      String foundFl = Link.findPinned(java.util.Collections.singletonList(flHost), c.optString("pin"));
      if (foundFl != null) {
        if (!foundFl.equals(host)) {
          // Preserve the original LAN address in alts so returning home still works directly.
          try {
            JSONArray savedAlts = c.optJSONArray("alts");
            java.util.LinkedHashSet<String> merged = new java.util.LinkedHashSet<>();
            if (!host.startsWith("127.42.")) merged.add(host);
            for (int i = 0; savedAlts != null && i < savedAlts.length(); i++) {
              String a = savedAlts.optString(i, "");
              if (!a.isEmpty()) merged.add(a);
            }
            if (!merged.isEmpty()) {
              c.put("alts", new JSONArray(merged));
              putComputer(c);
            }
          } catch (JSONException ignored) {
            // keep existing alts
          }
          moveComputer(host, foundFl, token);
        }
        return foundFl;
      }
    }
    byte[] b = Link.bytesOf(host);
    if (b == null || b.length != 4 || Link.homeAddress(host) == null) return null;
    if ((b[0] & 0xff) == 100 || (b[0] & 0xff) == 127) return null; // Tailscale, or loopback (tests)
    synchronized (lookedFor) {
      Long last = lookedFor.get(host);
      long now = android.os.SystemClock.elapsedRealtime();
      if (last != null && now - last < 60_000) return null;
      lookedFor.put(host, now);
    }
    OnWifi w = onWifi();
    if (w == null) return null;
    List<String> there = new ArrayList<>();
    for (String at : Link.scan(w.own, 400, w.net.getSocketFactory())) {
      if (!at.equals(host) && computer(at) == null) there.add(at);
    }
    String at = Link.findPinned(there, c.optString("pin"));
    if (at == null) return null;
    synchronized (lookedFor) { // no look straight back from the new address
      lookedFor.put(at, android.os.SystemClock.elapsedRealtime());
    }
    moveComputer(host, at, token);
    return at;
  }

  /** The pairing with `old` now lives at `at`: its entry (in its place), token and widgets. */
  void moveComputer(String old, String at, String token) {
    boolean keepOldAlt = false;
    synchronized (this) {
      JSONArray list = computers(), out = new JSONArray();
      for (int i = 0; i < list.length(); i++) {
        JSONObject c = list.optJSONObject(i);
        if (c == null) continue;
        if (old.equals(c.optString("host"))) {
          JSONArray alts = c.optJSONArray("alts");
          if (alts != null) {
            for (int j = 0; j < alts.length(); j++) {
              if (old.equals(alts.optString(j))) keepOldAlt = true;
            }
          }
          try {
            c.put("host", at);
          } catch (JSONException e) {
            return;
          }
        }
        out.put(c);
      }
      saveComputers(out);
    }
    if (old.equals(laptop())) prefs.edit().putString("host", at).apply();
    CookieManager cm = CookieManager.getInstance();
    if (!token.isEmpty()) {
      cm.setCookie(Link.origin(at), Link.COOKIE + "=" + token
          + "; Path=/; Secure; HttpOnly; SameSite=Strict; Max-Age=15552000");
    }
    if (!keepOldAlt) dropToken(old);
    JobsWidget.moved(this, old, at, token);
    if (keepOldAlt && !token.isEmpty()) JobsWidget.keepToken(this, old, token);
  }

  /** This device's IPv4 address on the Wi-Fi (or a cable) and that network. */
  static final class OnWifi {
    final byte[] own;
    final Network net;

    OnWifi(byte[] own, Network net) {
      this.own = own;
      this.net = net;
    }
  }

  /**
   * The Wi-Fi (or a cable), not whatever network is active: with Tailscale or
   * another VPN on, or on mobile data, the active one is not the home network.
   */
  OnWifi onWifi() {
    try {
      ConnectivityManager cm = getSystemService(ConnectivityManager.class);
      for (Network n : cm.getAllNetworks()) {
        NetworkCapabilities caps = cm.getNetworkCapabilities(n);
        LinkProperties lp = cm.getLinkProperties(n);
        if (caps == null || lp == null || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue;
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            && !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) continue;
        for (LinkAddress la : lp.getLinkAddresses()) {
          if (la.getAddress() instanceof Inet4Address) return new OnWifi(la.getAddress().getAddress(), n);
        }
      }
    } catch (RuntimeException e) {
      return null;
    }
    return null;
  }

  /** Addresses on this Wi-Fi that answer on the phone link's port (Link.scan); the probes go out on that network. */
  WebResourceResponse scanJson() {
    OnWifi w = onWifi();
    if (w == null) return json("{\"found\":[],\"error\":\"This device is not on a Wi-Fi network.\"}");
    JSONArray found = new JSONArray();
    for (String at : Link.scan(w.own, 400, w.net.getSocketFactory())) {
      JSONObject c = computer(at);
      try {
        found.put(new JSONObject().put("host", at).put("paired", c != null).put("name", c == null ? "" : c.optString("name")));
      } catch (JSONException e) {
        // skipped
      }
    }
    return json("{\"found\":" + found + ",\"own\":" + Link.quote(Link.written(w.own)) + "}");
  }

  /** The certificate's DER bytes (Android 10 has getX509Certificate, older ones the saved state). */
  static byte[] der(SslCertificate cert) {
    try {
      if (Build.VERSION.SDK_INT >= 29) return cert.getX509Certificate().getEncoded();
      return SslCertificate.saveState(cert).getByteArray("x509-certificate");
    } catch (Exception e) {
      return null;
    }
  }

  void download(String url, String agent, String disposition, String mime) {
    Uri uri = Uri.parse(url);
    if (!ours(uri)) return;
    if (computerAt(uri) != null) {
      homeDownload(url, disposition, mime);
      return;
    }
    DownloadManager.Request r = new DownloadManager.Request(uri);
    // The session cookie only goes with the hub's own file downloads, which
    // never redirect; DownloadManager would carry it across a redirect.
    if (uri.getHost().equals(laptop()) && uri.getPort() == HUB_PORT
        && "/hub/api/file".equals(uri.getPath())) {
      r.addRequestHeader("Cookie", CookieManager.getInstance().getCookie(url));
    }
    r.addRequestHeader("User-Agent", agent);
    r.setMimeType(mime);
    r.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
    String name = uri.getQueryParameter("where");
    name = name == null ? "forge-download" : name.substring(name.lastIndexOf('/') + 1);
    try {
      if (Build.VERSION.SDK_INT >= 29) {
        r.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
      } else { // Android 8 and 9 need a storage permission for the shared folder
        r.setDestinationInExternalFilesDir(this, Environment.DIRECTORY_DOWNLOADS, name);
      }
      ((DownloadManager) getSystemService(DOWNLOAD_SERVICE)).enqueue(r);
    } catch (RuntimeException e) {
      Toast.makeText(this, "The download could not start", Toast.LENGTH_LONG).show();
    }
  }

  /**
   * A file from the paired computer, fetched here over its pinned certificate
   * with its cookie (DownloadManager would trust neither) into Downloads.
   */
  void homeDownload(String url, String disposition, String mime) {
    String pin = pinFor(bare(Uri.parse(url).getHost())), cookie = CookieManager.getInstance().getCookie(url);
    String name = URLUtil.guessFileName(url, disposition, mime).replace('/', '_');
    Toast.makeText(this, "Downloading " + name, Toast.LENGTH_SHORT).show();
    new Thread(() -> {
      String said;
      try {
        HttpsURLConnection c = Link.open(url, pin);
        try {
          if (cookie != null) c.setRequestProperty("Cookie", cookie);
          if (c.getResponseCode() != 200) throw new IOException("answered " + c.getResponseCode());
          try (InputStream in = c.getInputStream()) {
            said = "Saved " + name + " in " + save(name, mime, in);
          }
        } finally {
          c.disconnect();
        }
      } catch (IOException | RuntimeException e) {
        said = "The download could not finish";
      }
      String done = said;
      runOnUiThread(() -> Toast.makeText(Main.this, done, Toast.LENGTH_LONG).show());
    }).start();
  }

  /** Write a download into the shared Downloads folder (Forge's own on Android 8 and 9); says where. */
  String save(String name, String mime, InputStream in) throws IOException {
    if (Build.VERSION.SDK_INT < 29) { // the shared folder needs a storage permission there
      File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
      if (dir == null) throw new IOException("no storage");
      try (OutputStream out = new FileOutputStream(new File(dir, name))) {
        copy(in, out);
      }
      return "Forge's files";
    }
    ContentResolver files = getContentResolver();
    ContentValues v = new ContentValues();
    v.put(MediaStore.Downloads.DISPLAY_NAME, name);
    if (mime != null && !mime.isEmpty()) v.put(MediaStore.Downloads.MIME_TYPE, mime);
    v.put(MediaStore.Downloads.IS_PENDING, 1);
    Uri item = files.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
    if (item == null) throw new IOException("no Downloads entry");
    try (OutputStream out = files.openOutputStream(item)) {
      if (out == null) throw new IOException("no Downloads entry");
      copy(in, out);
    } catch (IOException e) {
      files.delete(item, null, null);
      throw e;
    }
    v.clear();
    v.put(MediaStore.Downloads.IS_PENDING, 0);
    files.update(item, v, null, null);
    return "Downloads";
  }

  static void copy(InputStream in, OutputStream out) throws IOException {
    byte[] buf = new byte[65536];
    for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
  }

  static final String DOWNLOAD_LINKS = "window.forgeDownloads || (window.forgeDownloads = true,"
      + " document.addEventListener('click', (e) => {"
      + " const a = e.target.closest && e.target.closest('a[download][href]');"
      + " if (!a || a.origin !== location.origin || e.defaultPrevented) return;"
      + " e.preventDefault(); location.href = a.href; }))";

  class Client extends WebViewClient {
    /** A page that runs out of memory (a very big PDF on the tablet) takes WebView's page
     * process with it; Forge starts its window again instead of closing. */
    @Override
    public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
      if (view.getParent() instanceof ViewGroup) ((ViewGroup) view.getParent()).removeView(view);
      view.destroy();
      if (view == web) {
        pageGone = true;
        recreate();
      }
      return true;
    }

    @Override
    public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
      Uri uri = request.getUrl();
      String path = uri.getPath() == null ? "" : uri.getPath();
      // Lazily expose proxied Forge app ports (Mission Control, etc.) when browsing over Forge Link.
      if (uri.getHost() != null && ForgeLink.isTunnelAddress(uri.getHost())) {
        int uport = uri.getPort();
        if (uport >= 1024 && uport <= 65535 && uport != Link.HUB_PORT) {
          ForgeLink.PeerTunnel activeTun = ForgeLink.activeTunnelByLoopback(uri.getHost());
          if (activeTun != null) {
            try { activeTun.exposeTcpIfNeeded(uport); } catch (IOException ignored) { /* best effort */ }
          }
        }
      }
      if ("/forge-download".equals(path) && uri.getHost() != null && uri.getHost().endsWith(LOCAL)) {
        if (request.isForMainFrame() && sameOfflinePage(view, uri)) pickOfflineExport(uri);
        return true;
      }
      if (START.equals(uri.getHost())
          && path.matches("/(visualiser|theme|wallpapers-studio|update-check|update-install|wall-live|wall-still|widget-add|media-access|studio-pin)")) {
        // the visualiser, wallpapers and widgets, studio pin, and updates: from the start page only
        if (onStart(view) && request.isForMainFrame()) {
          if (path.equals("/visualiser")) openVisualiser();
          else if (path.equals("/theme")) openTheme();
          else if (path.equals("/wallpapers-studio")) openWallpapersStudio();
          else if (path.equals("/update-check")) checkUpdates();
          else if (path.equals("/wall-live")) wallLive(uri.getQueryParameter("kind"), uri.getQueryParameter("id"), "true".equals(uri.getQueryParameter("next")));
          else if (path.equals("/wall-still")) wallStill(uri.getQueryParameter("id"), uri.getQueryParameter("where"));
          else if (path.equals("/widget-add")) widgetAdd(uri.getQueryParameter("kind"));
          else if (path.equals("/studio-pin")) studioPin(uri.getQueryParameter("id"), uri.getQueryParameter("size"));
          else if (path.equals("/media-access")) openMediaAccess();
          else installUpdate(uri);
        }
        return true;
      }
      if (START.equals(uri.getHost()) && (path.equals("/stream-pair") || path.equals("/stream-open"))) {
        if (onStart(view) && request.isForMainFrame())
          new GameStream(Main.this).open(uri.getQueryParameter("host"), uri.getQueryParameter("app"), path.equals("/stream-pair"));
        return true;
      }
      if (START.equals(uri.getHost())
          && (path.equals("/pair") || path.equals("/open") || path.equals("/forget") || path.equals("/send"))) {
        // Only the start page itself may pair, open, forget or send to a computer.
        if (!onStart(view) || !request.isForMainFrame()) return true;
        String host = uri.getQueryParameter("host");
        if (path.equals("/pair")) {
          pair(host, uri.getQueryParameter("check"), uri.getQueryParameter("code"), uri.getQueryParameter("name"));
        } else if (computer(host) == null) {
          return true;
        } else if (path.equals("/forget")) {
          forget(host);
        } else if (path.equals("/send")) {
          send(host);
        } else {
          String to = uri.getQueryParameter("to");
          // the computer's own Forge page, at a section of it (#remote, #files, #send, #relay, #apps)
          String hash = to != null && to.matches("[a-z]{1,12}") ? "#" + to : "";
          JSONObject targetPc = computer(host);
          JSONArray targetAlts = targetPc != null ? targetPc.optJSONArray("alts") : null;
          boolean hasForgeLink = targetPc != null && !targetPc.optString("link_peer").isEmpty();
          if ((targetAlts != null && targetAlts.length() > 0) || hasForgeLink
              || (targetPc != null && targetPc.optBoolean("owner"))) {
            switchComputer(targetPc, hash);
          } else {
            view.loadUrl(Link.origin(host) + "/" + hash);
          }
        }
        return true;
      }
      if (START.equals(uri.getHost()) && "/connect".equals(uri.getPath())) {
        // Only the start page's own form may set the laptop, and only to a
        // tailnet name: another page cannot point the app somewhere else.
        Uri from = Uri.parse(view.getUrl() == null ? "" : view.getUrl());
        String host = uri.getQueryParameter("host");
        if (START.equals(from.getHost()) && request.isForMainFrame()
            && host != null && host.toLowerCase().matches("([a-z0-9-]{1,63}\\.){2,}ts\\.net")) {
          prefs.edit().putString("host", host.toLowerCase()).apply(); // the owner's way
          view.loadUrl("https://" + host.toLowerCase() + ":" + HUB_PORT + "/");
        }
        return true;
      }
      // A switch from a saved owner hub gets the same pinned login as the native bar.
      if (request.isForMainFrame() && uri.getPort() == HUB_PORT && "/".equals(uri.getPath())
          && uri.getQuery() == null && view.getUrl() != null) {
        Uri from = Uri.parse(view.getUrl());
        JSONObject current = computerAt(from), target = computerAt(uri);
        if (from.getPort() == HUB_PORT && current != null && current.optBoolean("owner")
            && target != null && target.optBoolean("owner")
            && !current.optString("pin").equals(target.optString("pin"))) {
          String section = uri.getFragment();
          switchComputer(target, section != null && section.matches("[a-z]{1,12}") ? "#" + section : "#relay");
          return true;
        }
      }
      if (computerAt(uri) != null && onStart(view) && request.isForMainFrame()) {
        // From the start page the computer's cookie (SameSite=Strict) would not
        // go: a link there is cross-site. Opened by the app itself, it does.
        view.loadUrl(uri.toString());
        return true;
      }
      if (ours(uri)) return false;
      if (!request.isForMainFrame() && !request.hasGesture()) return true;
      try {
        startActivity(new Intent(Intent.ACTION_VIEW, uri)); // anything else: the phone's browser
      } catch (ActivityNotFoundException e) {
        Toast.makeText(Main.this, "No app on this phone opens that link", Toast.LENGTH_LONG).show();
      }
      return true;
    }

    @Override
    public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
      activeUrl = url == null ? "" : url;
      startShown = url != null && START.equals(Uri.parse(url).getHost());
    }

    @Override
    public void doUpdateVisitedHistory(WebView view, String url, boolean reload) {
      activeUrl = url == null ? "" : url;
      startShown = url != null && START.equals(Uri.parse(url).getHost());
      showBar(url);
    }

    @Override
    public void onPageFinished(WebView view, String url) {
      showBar(url);
      // A download link (<a download>) on the paired computer's pages makes the
      // WebView fetch the file outside its pinned certificate, and it fails
      // without a word; opened as a plain link, the file comes to download().
      if (url != null && computerAt(Uri.parse(url)) != null) view.evaluateJavascript(DOWNLOAD_LINKS, null);
    }

    @Override
    public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
      // Each paired computer's own certificate, at its own address, and no other.
      Uri uri = Uri.parse(error.getUrl() == null ? "" : error.getUrl());
      JSONObject c = computerAt(uri);
      String pin = c == null ? "" : c.optString("pin", "");
      byte[] der = error.getCertificate() == null ? null : der(error.getCertificate());
      if (!pin.isEmpty() && der != null
          && MessageDigest.isEqual(Link.fingerprint(der).getBytes(StandardCharsets.US_ASCII),
              pin.getBytes(StandardCharsets.US_ASCII))) {
        handler.proceed();
      } else {
        handler.cancel();
        if (c != null) {
          Toast.makeText(Main.this, "Not the certificate this device paired with: forget the computer and pair again.", Toast.LENGTH_LONG).show();
        }
      }
    }

    @Override
    public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
      Uri uri = request.getUrl();
      String host = uri.getHost();
      if (host == null || !host.endsWith(LOCAL)) return null;
      String app = host.substring(0, host.length() - LOCAL.length());
      String path = uri.getPath() == null ? "/" : uri.getPath();
      if (!app.matches("[a-z0-9-]+") || path.contains("..")) return reply(404, "text/plain", "Nothing here");
      if (app.equals("start") && path.equals("/stream.json")) {
        if (!sameOriginFetch(request, "x-forge-stream"))
          return reply(403, "text/plain", "Open Play from Forge Home.");
        return new GameStream(Main.this).state(uri.getQueryParameter("host"));
      }
      if (app.equals("start") && path.equals("/computers.json")) return computersJson();
      if (app.equals("start") && path.equals("/hub.json")) return hubJson(uri.getQueryParameter("host"));
      if (app.equals("start") && path.equals("/scan.json")) return scanJson();
      if (app.equals("start") && path.equals("/update.json")) return updateJson();
      if (app.equals("start") && path.equals("/look.json")) return lookJson();
      if (app.equals("start") && path.equals("/home-picture")) {
        String picture = getSharedPreferences("look", MODE_PRIVATE).getString("picture", "");
        if (picture != null && picture.startsWith("content://")) {
          try {
            android.net.Uri pictureUri = android.net.Uri.parse(picture);
            return new WebResourceResponse(getContentResolver().getType(pictureUri), null,
                getContentResolver().openInputStream(pictureUri));
          } catch (IOException | SecurityException error) {
            return reply(404, "text/plain", "Picture unavailable");
          }
        }
        return reply(404, "text/plain", "No custom picture");
      }
      if (app.equals("start") && path.equals("/walls.json")) return wallsJson();
      if (app.equals("start") && path.equals("/studio.json")) return json(WidgetStudio.studioJson(Main.this).toString());
      if (app.equals("start") && path.equals("/studio-save")) return studioSave(uri, request);
      if (app.equals("start") && path.equals("/studio-delete")) return studioDelete(uri, request);
      if (app.equals("start") && path.equals("/studio-custom")) return studioCustom(uri, request);
      if (path.equals("/forge-hardware.json")) {
        if (!sameOriginFetch(request, "x-forge-hardware")) return json(403, "Hardware profile restricted to Forge");
        return json(HardwareProfile.currentJson(Main.this).toString());
      }
      if (path.equals("/forge-media-state")) return forgeMediaState(uri, request);
      if (path.equals("/forge-media-key")) return forgeMediaKey(uri, request);
      if (path.equals("/forge-public-fetch") && !app.equals("start")) return publicFetch(app, uri, request);
      if (path.startsWith("/api/")) return reply(503, "application/json", "{\"error\":\"offline\"}");
      if (path.endsWith("/")) path += "index.html";
      String base = app.equals("start") ? "start" : "offline/" + app + "/www";
      // bundles several offline apps load (Pyodide, pdf.js) are kept once in the APK,
      // under shared/, for the apps whose registry entry names them (build.sh, task 1340)
      if (!app.equals("start") && sharedMount(app, path)) base = "shared";
      // the theme pictures (Forge Theme's walls) behind the home page's top, and the
      // visualiser's list of looks for its tile; themes and looks for Wallpapers
      if (app.equals("start") && (path.matches("/walls/[a-z0-9._-]+\\.(jpg|png|webp)")
          || path.equals("/visualiser/looks.json") || path.equals("/visualiser/presets.json")
          || path.equals("/themes.json"))) base = "";
      try {
        InputStream in = getAssets().open(base.isEmpty() ? path.substring(1) : base + path);
        WebResourceResponse r = new WebResourceResponse(type(path), "utf-8", in);
        Map<String, String> h = new HashMap<>();
        h.put("Content-Security-Policy", "connect-src 'self'; object-src 'none'");
        h.put("Cache-Control", "no-cache");
        // an offline app's own headers from phone_apps.json (build_offline.py writes
        // them to www/forge-offline-headers.json): the AI app's model download
        // (connect-src) and its threads (COOP/COEP), task 1325
        if (!app.equals("start")) h.putAll(appHeaders(app));
        r.setResponseHeaders(h);
        return r;
      } catch (IOException e) {
        return reply(404, "text/plain", "Nothing here");
      }
    }
  }

  final Map<String, Map<String, String>> headerCache = new HashMap<>();

  /** The extra response headers an offline app asks for (none when it has no file). */
  synchronized Map<String, String> appHeaders(String app) {
    Map<String, String> got = headerCache.get(app);
    if (got != null) return got;
    got = new HashMap<>();
    try (InputStream in = getAssets().open("offline/" + app + "/www/forge-offline-headers.json")) {
      ByteArrayOutputStream buf = new ByteArrayOutputStream();
      byte[] chunk = new byte[4096];
      for (int n; (n = in.read(chunk)) > 0; ) buf.write(chunk, 0, n);
      JSONObject o = new JSONObject(buf.toString("UTF-8"));
      for (Iterator<String> k = o.keys(); k.hasNext(); ) {
        String name = k.next();
        got.put(name, o.getString(name));
      }
    } catch (IOException | JSONException e) {
      // no file: the default headers only
    }
    headerCache.put(app, got);
    return got;
  }

  /** The path is under one of the app's shared mounts (forge-offline-native.json "shared"). */
  boolean sharedMount(String app, String path) {
    JSONArray mounts = nativeOptions(app).optJSONArray("shared");
    if (mounts == null) return false;
    for (int i = 0; i < mounts.length(); i++) {
      String mount = mounts.optString(i, "");
      if (mount.matches("/[a-z0-9_-]+") && path.startsWith(mount + "/")) return true;
    }
    return false;
  }

  final Map<String, JSONObject> nativeCache = new HashMap<>();

  /** What phone features an offline app's registry entry allows (build_offline.py writes
   * them to www/forge-offline-native.json); empty when it asks for none. */
  synchronized JSONObject nativeOptions(String app) {
    JSONObject got = nativeCache.get(app);
    if (got != null) return got;
    got = new JSONObject();
    try (InputStream in = getAssets().open("offline/" + app + "/www/forge-offline-native.json")) {
      ByteArrayOutputStream buf = new ByteArrayOutputStream();
      byte[] chunk = new byte[4096];
      for (int n; (n = in.read(chunk)) > 0; ) buf.write(chunk, 0, n);
      got = new JSONObject(buf.toString("UTF-8"));
    } catch (IOException | JSONException e) {
      // no file: nothing native
    }
    nativeCache.put(app, got);
    return got;
  }

  /** A public page or picture for an app allowed public_fetch (Shelf saving an article):
   * the bytes, with the address it landed on and its type in X-Forge-Url and X-Forge-Type. */
  WebResourceResponse publicFetch(String app, Uri uri, WebResourceRequest request) {
    JSONObject allowed = nativeOptions(app).optJSONObject("public_fetch");
    if (allowed == null || !"GET".equals(request.getMethod()))
      return json(404, "This app cannot fetch web pages");
    // Only the app's own page may ask: another page's fetch or <img> cannot
    // send this header without a CORS preflight, which is never answered.
    Map<String, String> sent = request.getRequestHeaders();
    String site = null, mark = null;
    if (sent != null)
      for (Map.Entry<String, String> e : sent.entrySet()) {
        if ("x-forge-fetch".equalsIgnoreCase(e.getKey())) mark = e.getValue();
        if ("sec-fetch-site".equalsIgnoreCase(e.getKey())) site = e.getValue();
      }
    if (!"1".equals(mark) || (site != null && !"same-origin".equals(site)))
      return json(403, "Only this app's own page can fetch web pages");
    String address = uri.getQueryParameter("url");
    if (address == null || address.length() > 8000) return json(400, "That is not a web address");
    double mb = allowed.optDouble("max_mb", 8);
    try {
      double asked = Double.parseDouble(uri.getQueryParameter("max_mb"));
      if (asked > 0 && asked < mb) mb = asked;
    } catch (NullPointerException | NumberFormatException e) {
      // the app's own limit
    }
    try {
      PublicFetch.Got got = PublicFetch.fetch(address, (long) (mb * 1024 * 1024));
      WebResourceResponse r = new WebResourceResponse("application/octet-stream", null,
          new ByteArrayInputStream(got.body));
      Map<String, String> h = new HashMap<>();
      h.put("X-Forge-Url", got.url);
      h.put("X-Forge-Type", got.type);
      h.put("Cache-Control", "no-store");
      h.put("X-Content-Type-Options", "nosniff");
      r.setResponseHeaders(h);
      return r;
    } catch (PublicFetch.Refused e) {
      return json(e.status, e.getMessage());
    }
  }

  static WebResourceResponse json(int code, String detail) {
    WebResourceResponse r = new WebResourceResponse("application/json", "utf-8",
        new ByteArrayInputStream(("{\"detail\":" + JSONObject.quote(detail) + "}")
            .getBytes(StandardCharsets.UTF_8)));
    r.setStatusCodeAndReasonPhrase(code, code < 400 ? "OK" : "Refused");
    return r;
  }

  static WebResourceResponse reply(int code, String type, String body) {
    WebResourceResponse r = new WebResourceResponse(type, "utf-8",
        new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
    r.setStatusCodeAndReasonPhrase(code, code == 503 ? "Offline" : "Not Found");
    return r;
  }

  static String type(String path) {
    String p = path.toLowerCase();
    if (p.endsWith(".html")) return "text/html";
    if (p.endsWith(".js") || p.endsWith(".mjs")) return "text/javascript";
    if (p.endsWith(".css")) return "text/css";
    if (p.endsWith(".json")) return "application/json";
    if (p.endsWith(".wasm")) return "application/wasm";
    if (p.endsWith(".svg")) return "image/svg+xml";
    if (p.endsWith(".png")) return "image/png";
    if (p.endsWith(".jpg") || p.endsWith(".jpeg")) return "image/jpeg";
    if (p.endsWith(".webp")) return "image/webp";
    if (p.endsWith(".woff2")) return "font/woff2";
    if (p.endsWith(".mp3")) return "audio/mpeg";
    if (p.endsWith(".ogg")) return "audio/ogg";
    if (p.endsWith(".wav")) return "audio/wav";
    return "application/octet-stream";
  }

  void leaveFull() {
    if (full == null) return;
    root.removeView(full);
    full = null;
    getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
    web.setVisibility(View.VISIBLE);
    showBar(web.getUrl());
    if (fullDone != null) fullDone.onCustomViewHidden();
    fullDone = null;
  }

  /** Coarse device profile for shared/forge_device.js (detailed specs use same-origin /forge-hardware.json). */
  class Device {
    @JavascriptInterface
    public String profile() {
      StringBuilder out = new StringBuilder("{");
      ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
      ActivityManager.MemoryInfo mem = new ActivityManager.MemoryInfo();
      if (am != null) am.getMemoryInfo(mem);
      out.append("\"memory_gb\":").append(Math.round(mem.totalMem / 1073741824.0 * 10) / 10.0);
      out.append(",\"cores\":").append(Runtime.getRuntime().availableProcessors());
      out.append(",\"low_ram\":").append(am != null && am.isLowRamDevice());
      PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
      out.append(",\"power_save\":").append(pm != null && pm.isPowerSaveMode());
      if (Build.VERSION.SDK_INT >= 29 && pm != null) out.append(",\"thermal\":").append(pm.getCurrentThermalStatus());
      HardwareProfile.Snapshot hs = HardwareProfile.capture(Main.this);
      if (hs.battery >= 0 && hs.battery <= 100) {
        out.append(",\"battery\":").append(hs.battery);
        out.append(",\"charging\":").append(hs.charging);
      }
      out.append(",\"android\":").append(Build.VERSION.SDK_INT);
      out.append(",\"tablet\":").append(getResources().getConfiguration().smallestScreenWidthDp >= 600);
      return out.append("}").toString();
    }

    @JavascriptInterface
    public void ownerSignIn(final String host, final String username, final String password, final String check) {
      runOnUiThread(() -> {
        if (!onStart(web)) return;
        loginOwner(host, username, password, check);
      });
    }

    @JavascriptInterface
    public boolean canSetWallpaper() {
      try {
        android.app.WallpaperManager wm = android.app.WallpaperManager.getInstance(Main.this);
        return wm != null && wm.isWallpaperSupported() && wm.isSetWallpaperAllowed();
      } catch (RuntimeException e) {
        return false;
      }
    }

    @JavascriptInterface
    public void setWallpaper(final String url, final String where) {
      runOnUiThread(() -> setRemoteWallpaper(url, where));
    }

    @JavascriptInterface
    public void setLiveWallpaper(final String url, final String kind) {
      runOnUiThread(() -> setRemoteLiveWallpaper(url, kind));
    }

    @JavascriptInterface
    public String getParticles() {
      if (!isTrustedOrigin()) return "{}";
      return app.forge.theme.Walls.readLookJson(Main.this).toString();
    }

    @JavascriptInterface
    public String saveParticles(final String json) {
      if (!isTrustedOrigin()) return "{}";
      try {
        JSONObject patch = new JSONObject(json);
        String snd = patch.optString("sound", "");
        if (("phone".equals(snd) || "mic".equals(snd))
            && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
          runOnUiThread(() -> {
            if (!isDestroyed() && !isFinishing()) {
              requestPermissions(new String[] {android.Manifest.permission.RECORD_AUDIO}, 92);
            }
          });
        }
        return app.forge.theme.Walls.saveLookJson(Main.this, patch).toString();
      } catch (JSONException e) {
        return app.forge.theme.Walls.readLookJson(Main.this).toString();
      }
    }

    @JavascriptInterface
    public String getWidgets() {
      if (!isTrustedOrigin()) return "[]";
      return WidgetKit.presetsJson(Main.this).toString();
    }

    @JavascriptInterface
    public String addWidget(final String kind) {
      if (!isTrustedOrigin()) return "{\"ok\":false,\"message\":\"Untrusted origin\"}";
      String cls = kind == null ? null : WIDGETS.get(kind);
      if (cls == null) return "{\"ok\":false,\"message\":\"Unknown widget\"}";
      android.appwidget.AppWidgetManager m = getSystemService(android.appwidget.AppWidgetManager.class);
      boolean asked = false;
      try {
        asked = m != null && m.isRequestPinAppWidgetSupported()
            && m.requestPinAppWidget(new ComponentName(Main.this, cls), null, null);
      } catch (RuntimeException e) {
        asked = false;
      }
      String msg = asked
          ? "Android opened its widget placement prompt."
          : "Long-press an empty spot on your home screen, tap Widgets, then Forge.";
      return "{\"ok\":" + asked + ",\"message\":" + Link.quote(msg) + "}";
    }

    @JavascriptInterface
    public String studioState() {
      if (!isTrustedOrigin()) return "{}";
      return WidgetStudio.studioJson(Main.this).toString();
    }

    @JavascriptInterface
    public String studioSave(final String json) {
      if (!isTrustedOrigin()) return "{\"ok\":false,\"error\":\"Untrusted origin\"}";
      try {
        JSONObject clean = WidgetStudio.saveDesign(Main.this, new JSONObject(json), -1);
        JobsWidget.plan(Main.this);
        MediaBridge.syncActive(Main.this);
        return new JSONObject().put("ok", true).put("design", clean).toString();
      } catch (JSONException e) {
        return "{\"ok\":false,\"error\":\"Invalid widget design\"}";
      }
    }

    @JavascriptInterface
    public String studioDelete(final String id) {
      if (!isTrustedOrigin()) return "{\"ok\":false}";
      WidgetStudio.deleteDesign(Main.this, id);
      return "{\"ok\":true}";
    }

    @JavascriptInterface
    public String studioPin(final String designId, final String size) {
      if (!isTrustedOrigin()) return "{\"ok\":false,\"message\":\"Untrusted origin\"}";
      WidgetStudio.setPendingPinDesign(Main.this, designId);
      Class<?> cls = CustomWidget.providerForSize(size);
      android.appwidget.AppWidgetManager m = getSystemService(android.appwidget.AppWidgetManager.class);
      boolean asked = false;
      try {
        asked = m != null && m.isRequestPinAppWidgetSupported()
            && m.requestPinAppWidget(new ComponentName(Main.this, cls), null, null);
      } catch (RuntimeException e) {
        asked = false;
      }
      String msg = asked
          ? "Android opened its widget placement prompt."
          : "Long-press your home screen, tap Widgets, then Forge, and pick Forge custom (" + (size == null ? "card" : size) + ").";
      return "{\"ok\":" + asked + ",\"message\":" + Link.quote(msg) + "}";
    }

    @JavascriptInterface
    public void openTheme() {
      runOnUiThread(() -> { if (isTrustedOrigin()) Main.this.openTheme(); });
    }

    @JavascriptInterface
    public void openVisualiser() {
      runOnUiThread(() -> { if (isTrustedOrigin()) Main.this.openVisualiser(); });
    }

    @JavascriptInterface
    public void setVisualiserLive(final String lookId) {
      runOnUiThread(() -> {
        if (!isTrustedOrigin()) return;
        if (lookId != null && !lookId.isEmpty()) app.forge.visualiser.WallPick.use(Main.this, lookId);
        if (app.forge.visualiser.WallPick.active(Main.this)) {
          Toast.makeText(Main.this, "Visualiser live wallpaper updated.", Toast.LENGTH_SHORT).show();
        } else {
          app.forge.look.LiveWall.open(Main.this, new ComponentName(Main.this, VIZ_WALL));
        }
      });
    }
  }

  volatile String activeUrl = "";

  boolean isTrustedOrigin() {
    if (activeUrl == null || activeUrl.isEmpty()) return false;
    Uri u = Uri.parse(activeUrl);
    return ours(u);
  }

  /** Download a wallpaper from the connected Forge computer and activate Forge Particles live wallpaper over it. */
  void setRemoteLiveWallpaper(final String rawUrl, final String rawKind) {
    String currentStr = web == null ? null : web.getUrl();
    if (currentStr == null) return;
    Uri current = Uri.parse(currentStr);
    if (!ours(current)) return;
    if (rawUrl == null || rawUrl.isEmpty()) {
      if (rawKind != null && !rawKind.isEmpty()) {
        try {
          app.forge.theme.Walls.saveLookJson(this, new JSONObject().put("kind", rawKind));
        } catch (JSONException ignored) {}
      }
      if (app.forge.theme.Walls.active(this)) {
        Toast.makeText(this, "Live particles wallpaper updated.", Toast.LENGTH_SHORT).show();
        emitWallpaperResult(true, "live", "Live particles wallpaper updated.");
      } else {
        int opened = app.forge.look.LiveWall.open(this, new ComponentName(this, THEME_WALL)).kind;
        emitWallpaperResult(opened != app.forge.look.LiveWall.NONE, "live",
            opened != app.forge.look.LiveWall.NONE
                ? "Confirm Forge Particles in Android's wallpaper picker."
                : "This device has no live wallpaper picker Forge can open.");
      }
      return;
    }
    String curHost = current.getHost();
    if (curHost == null || curHost.endsWith(LOCAL)) {
      emitWallpaperResult(false, "live", "Wallpapers can only be set from a connected Forge computer.");
      return;
    }
    String resolved;
    try {
      resolved = new java.net.URI(currentStr).resolve(rawUrl).toString();
    } catch (IllegalArgumentException | java.net.URISyntaxException e) {
      emitWallpaperResult(false, "live", "Invalid wallpaper address.");
      return;
    }
    final Uri target = Uri.parse(resolved);
    String targetHost = target.getHost();
    if (!ours(target) || targetHost == null || targetHost.endsWith(LOCAL)
        || !targetHost.equalsIgnoreCase(curHost)) {
      emitWallpaperResult(false, "live", "Refused: picture must come from this Forge computer.");
      return;
    }
    if (!settingWallpaper.compareAndSet(false, true)) {
      emitWallpaperResult(false, "live", "Already setting a wallpaper — wait a moment.");
      return;
    }
    final String pin = computerAt(target) != null ? pinFor(bare(target.getHost())) : "";
    final String cookie = CookieManager.getInstance().getCookie(resolved);
    Toast.makeText(this, "Preparing live particles wallpaper…", Toast.LENGTH_SHORT).show();
    new Thread(() -> {
      try {
        HttpsURLConnection c = pin.isEmpty()
            ? (HttpsURLConnection) new java.net.URL(resolved).openConnection()
            : Link.open(resolved, pin);
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        byte[] bytes;
        try {
          if (cookie != null && !cookie.isEmpty()) c.setRequestProperty("Cookie", cookie);
          if (c.getResponseCode() != 200) throw new IOException("server answered " + c.getResponseCode());
          ByteArrayOutputStream buf = new ByteArrayOutputStream();
          byte[] chunk = new byte[32768];
          int total = 0;
          try (InputStream in = c.getInputStream()) {
            for (int n; (n = in.read(chunk)) > 0; ) {
              total += n;
              if (total > 24 * 1024 * 1024) throw new IOException("picture is over 24 MB");
              buf.write(chunk, 0, n);
            }
          }
          bytes = buf.toByteArray();
        } finally {
          c.disconnect();
        }
        android.graphics.BitmapFactory.Options opts = new android.graphics.BitmapFactory.Options();
        opts.inJustDecodeBounds = true;
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
        if (opts.outWidth <= 0 || opts.outHeight <= 0) {
          throw new IOException("could not decode picture");
        }
        java.io.File dir = new java.io.File(getFilesDir(), "wallpapers");
        dir.mkdirs();
        String fresh = "_live_wall_" + System.currentTimeMillis() + ".jpg";
        java.io.File dst = new java.io.File(dir, fresh);
        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(dst)) {
          fos.write(bytes);
        }
        java.io.File[] oldFiles = dir.listFiles();
        if (oldFiles != null) {
          for (java.io.File f : oldFiles) {
            String fn = f.getName();
            if (fn.startsWith("_live_wall") && fn.endsWith(".jpg") && !fn.equals(fresh)) f.delete();
          }
        }
        app.forge.theme.Walls.setLocalPicture(Main.this, fresh, rawKind);
        runOnUiThread(() -> {
          if (app.forge.theme.Walls.active(Main.this)) {
            Toast.makeText(Main.this, "Live particles wallpaper updated.", Toast.LENGTH_LONG).show();
            emitWallpaperResult(true, "live", "Live particles wallpaper updated.");
          } else {
            int opened = app.forge.look.LiveWall.open(Main.this, new ComponentName(Main.this, THEME_WALL)).kind;
            emitWallpaperResult(opened != app.forge.look.LiveWall.NONE, "live",
                opened != app.forge.look.LiveWall.NONE
                    ? "Confirm Forge Particles in Android's wallpaper picker."
                    : "This device has no live wallpaper picker Forge can open.");
          }
        });
      } catch (IOException | RuntimeException e) {
        final String err = "Could not set live wallpaper: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        runOnUiThread(() -> emitWallpaperResult(false, "live", err));
      } finally {
        settingWallpaper.set(false);
      }
    }, "forge-remote-live-wallpaper").start();
  }

  final java.util.concurrent.atomic.AtomicBoolean settingWallpaper =
      new java.util.concurrent.atomic.AtomicBoolean(false);

  /** Fetch an image from the current Forge computer origin and set it as Android Home/Lock wallpaper. */
  void setRemoteWallpaper(final String rawUrl, final String rawWhere) {
    final String where = "home".equals(rawWhere) ? "home" : "lock".equals(rawWhere) ? "lock" : "both";
    String currentStr = web == null ? null : web.getUrl();
    if (currentStr == null || rawUrl == null || rawUrl.isEmpty()) return;
    Uri current = Uri.parse(currentStr);
    String curHost = current.getHost();
    if (!ours(current) || curHost == null || curHost.endsWith(LOCAL)) {
      emitWallpaperResult(false, where, "Wallpapers can only be set from a connected Forge computer.");
      return;
    }
    String resolved;
    try {
      resolved = new java.net.URI(currentStr).resolve(rawUrl).toString();
    } catch (IllegalArgumentException | java.net.URISyntaxException e) {
      emitWallpaperResult(false, where, "Invalid wallpaper address.");
      return;
    }
    final Uri target = Uri.parse(resolved);
    String targetHost = target.getHost();
    if (!ours(target) || targetHost == null || targetHost.endsWith(LOCAL)
        || !targetHost.equalsIgnoreCase(curHost)) {
      emitWallpaperResult(false, where, "Refused: picture must come from this Forge computer.");
      return;
    }
    final android.app.WallpaperManager wm = android.app.WallpaperManager.getInstance(this);
    if (wm == null || !wm.isWallpaperSupported() || !wm.isSetWallpaperAllowed()) {
      emitWallpaperResult(false, where, "This device does not allow apps to change the wallpaper.");
      return;
    }
    if (!settingWallpaper.compareAndSet(false, true)) {
      emitWallpaperResult(false, where, "Already setting a wallpaper — wait a moment.");
      return;
    }
    final int which = "lock".equals(where) ? android.app.WallpaperManager.FLAG_LOCK
        : "home".equals(where) ? android.app.WallpaperManager.FLAG_SYSTEM
        : android.app.WallpaperManager.FLAG_SYSTEM | android.app.WallpaperManager.FLAG_LOCK;
    final String doneMsg = "lock".equals(where) ? "Set on the lock screen."
        : "home".equals(where) ? "Set on the home screen."
        : "Set on the home and lock screens.";
    final String pin = computerAt(target) != null ? pinFor(bare(target.getHost())) : "";
    final String cookie = CookieManager.getInstance().getCookie(resolved);
    Toast.makeText(this, "Setting phone wallpaper…", Toast.LENGTH_SHORT).show();
    new Thread(() -> {
      android.graphics.Bitmap bmp = null;
      try {
        HttpsURLConnection c = pin.isEmpty()
            ? (HttpsURLConnection) new java.net.URL(resolved).openConnection()
            : Link.open(resolved, pin);
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        byte[] bytes;
        try {
          if (cookie != null && !cookie.isEmpty()) c.setRequestProperty("Cookie", cookie);
          if (c.getResponseCode() != 200) throw new IOException("server answered " + c.getResponseCode());
          ByteArrayOutputStream buf = new ByteArrayOutputStream();
          byte[] chunk = new byte[32768];
          int total = 0;
          try (InputStream in = c.getInputStream()) {
            for (int n; (n = in.read(chunk)) > 0; ) {
              total += n;
              if (total > 24 * 1024 * 1024) throw new IOException("picture is over 24 MB");
              buf.write(chunk, 0, n);
            }
          }
          bytes = buf.toByteArray();
        } finally {
          c.disconnect();
        }
        android.graphics.BitmapFactory.Options opts = new android.graphics.BitmapFactory.Options();
        opts.inJustDecodeBounds = true;
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
        if (opts.outWidth <= 0 || opts.outHeight <= 0) {
          throw new IOException("could not decode picture");
        }
        int sample = 1;
        int maxSide = Math.max(opts.outWidth, opts.outHeight);
        while (maxSide / sample > 3200) sample *= 2;
        opts.inJustDecodeBounds = false;
        opts.inSampleSize = sample;
        bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
        if (bmp == null) throw new IOException("could not decode picture");
        wm.setBitmap(bmp, null, true, which);
        runOnUiThread(() -> {
          Toast.makeText(Main.this, doneMsg, Toast.LENGTH_LONG).show();
          emitWallpaperResult(true, where, doneMsg);
        });
      } catch (IOException | RuntimeException | OutOfMemoryError e) {
        final String err = "Could not set wallpaper: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        runOnUiThread(() -> {
          Toast.makeText(Main.this, err, Toast.LENGTH_LONG).show();
          emitWallpaperResult(false, where, err);
        });
      } finally {
        if (bmp != null) bmp.recycle();
        settingWallpaper.set(false);
      }
    }, "forge-remote-wallpaper").start();
  }

  void emitWallpaperResult(boolean ok, String where, String message) {
    if (web == null) return;
    Uri cur = Uri.parse(web.getUrl() == null ? "" : web.getUrl());
    if (!ours(cur)) return;
    try {
      String detail = new JSONObject()
          .put("ok", ok)
          .put("where", where)
          .put("message", message)
          .toString();
      web.evaluateJavascript(
          "window.dispatchEvent(new CustomEvent('forge-android-wallpaper',{detail:" + detail + "}))",
          null);
    } catch (JSONException ignored) {}
  }

  class Chrome extends WebChromeClient {
    @Override
    public void onShowCustomView(View view, CustomViewCallback done) {
      if (full != null) {
        done.onCustomViewHidden();
        return;
      }
      full = view;
      fullDone = done;
      root.addView(view, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
      web.setVisibility(View.INVISIBLE);
      bar.setVisibility(View.GONE);
      getWindow().getDecorView().setSystemUiVisibility(
          View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
              | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    @Override
    public void onHideCustomView() {
      leaveFull();
    }

    @Override
    public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
      if (picking != null) picking.onReceiveValue(null);
      picking = callback;
      try {
        startActivityForResult(params.createIntent(), 7);
      } catch (Exception e) {
        picking = null;
        return false;
      }
      return true;
    }
  }

  /**
   * Back from Android's live wallpaper screen (onResume; not a result, since
   * that screen may run in its own task and answer "cancelled" at once): if
   * the Forge wallpaper was not set after all, the pick goes back to what it
   * was, so the theme and the widgets that follow it do not change by
   * themselves.
   */
  void wallBack() {
    // task 1334: on now, or exactly where to tap again
    String said = app.forge.look.LiveWall.back(this);
    if (said != null) Toast.makeText(this, said, Toast.LENGTH_LONG).show();
    SharedPreferences pending = wallpaperPick();
    for (String kind : new String[] {"theme", "visualiser"}) {
      String before = pending.getString(kind + "_before", null);
      if (before == null) continue;
      boolean visualiser = "visualiser".equals(kind);
      int status = app.forge.look.LiveWall.state(this,
          new ComponentName(this, visualiser ? VIZ_WALL : THEME_WALL));
      if (status == -1) continue;
      if (status == 0 && !before.isEmpty()) {
        boolean restored = visualiser ? app.forge.visualiser.WallPick.use(this, before)
            : app.forge.theme.Walls.use(this, before);
        if (!restored) continue;
      }
      // Both use() methods commit before the recovery marker goes away.
      clearWallpaperPick(kind);
    }
  }

  @Override
  protected void onActivityResult(int code, int result, Intent data) {
    if (code == 7 && picking != null) {
      picking.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(result, data));
      picking = null;
    }
    if (code == 8 && exportId != null) {
      if (result == RESULT_OK && data != null && data.getData() != null
          && exportPage.equals(web.getUrl())) {
        try {
          java.io.OutputStream output = getContentResolver().openOutputStream(data.getData(), "w");
          if (output == null) throw new java.io.IOException("No output stream");
          copyOfflineExport(output, exportId, exportPage, exportBytes, 0, 0);
        } catch (java.io.IOException | RuntimeException e) {
          Toast.makeText(this, "The file could not be saved. Try Download again.", Toast.LENGTH_LONG).show();
        }
      }
      exportId = null;
    }
    super.onActivityResult(code, result, data);
  }

  String exportId, exportPage;
  long exportBytes;

  boolean sameOfflinePage(WebView view, Uri destination) {
    Uri source = Uri.parse(view.getUrl() == null ? "" : view.getUrl());
    return "https".equals(source.getScheme()) && "https".equals(destination.getScheme())
        && destination.getHost().equals(source.getHost()) && !START.equals(source.getHost());
  }

  /** The local page owns the bytes. Android's picker owns the destination, so
   * an offline app never receives permission to read arbitrary phone files. */
  void pickOfflineExport(Uri uri) {
    String id = uri.getQueryParameter("id"), name = uri.getQueryParameter("name");
    if (id == null || !id.matches("[a-f0-9]{32}") || name == null || name.length() > 160
        || name.contains("/") || name.contains("\\")) return;
    String type = uri.getQueryParameter("type");
    try {
      exportBytes = Long.parseLong(uri.getQueryParameter("bytes"));
      if (exportBytes <= 0 || exportBytes > 200L * 1024 * 1024) return;
    } catch (NumberFormatException e) { return; }
    Intent pick = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
        .setType(type != null && type.matches("[a-zA-Z0-9.+-]+/[a-zA-Z0-9.+-]+") ? type : "application/octet-stream")
        .putExtra(Intent.EXTRA_TITLE, name);
    exportId = id;
    exportPage = web.getUrl();
    try {
      startActivityForResult(pick, 8);
    } catch (ActivityNotFoundException e) {
      exportId = null;
      Toast.makeText(this, "This tablet has no file picker to save the export", Toast.LENGTH_LONG).show();
    }
  }

  void copyOfflineExport(java.io.OutputStream output, String id, String page, long expected, int chunk, long bytes) {
    if (!page.equals(web.getUrl())) {
      try { output.close(); } catch (java.io.IOException ignored) { }
      return;
    }
    String expression = "window.ForgeOffline ? ForgeOffline.exportChunk(" + JSONObject.quote(id) + "," + chunk + ") : null";
    web.evaluateJavascript(expression, value -> {
      try {
        if (value == null || "null".equals(value)) {
          if (bytes != expected) throw new java.io.IOException("Export incomplete");
          output.close();
          Toast.makeText(this, "File saved", Toast.LENGTH_LONG).show();
          return;
        }
        String encoded = new JSONArray("[" + value + "]").getString(0);
        byte[] part = android.util.Base64.decode(encoded, android.util.Base64.DEFAULT);
        if (part.length > 49152 || bytes + part.length > expected) throw new java.io.IOException("Export too big");
        output.write(part);
        web.post(() -> copyOfflineExport(output, id, page, expected, chunk + 1, bytes + part.length));
      } catch (java.io.IOException | JSONException | IllegalArgumentException e) {
        try { output.close(); } catch (java.io.IOException ignored) { }
        Toast.makeText(this, "The file could not be saved. Try Download again.", Toast.LENGTH_LONG).show();
      }
    });
  }
}
