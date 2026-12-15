/* Forge Theme's wallpapers for other parts of the app (task 1322): the main
   Forge app's start page picks a theme for the live wallpaper, or sets a
   theme's picture as a plain still wallpaper (home screen, lock screen or
   both), which every tablet allows with no live wallpaper screen. */
package app.forge.theme;

import android.app.WallpaperInfo;
import android.app.WallpaperManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.util.DisplayMetrics;
import android.util.Log;
import app.forge.look.Background;
import app.forge.look.Themes;
import java.io.IOException;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

public final class Walls {
  /** Whether Forge particles is the live wallpaper now. */
  public static boolean active(Context c) {
    try {
      WallpaperInfo info = WallpaperManager.getInstance(c).getWallpaperInfo();
      return info != null && c.getPackageName().equals(info.getPackageName())
          && ThemeWallpaper.class.getName().equals(info.getServiceName());
    } catch (RuntimeException e) {
      return false;
    }
  }

  /** The theme picked now (its id). */
  public static String theme(Context c) {
    return Prefs.read(c).theme;
  }

  /** Pick a theme for the wallpaper and widgets; false for a theme this build lacks. */
  public static boolean use(Context c, String id) {
    if (!known(c, id)) return false;
    if (!Prefs.store(c).edit().putString(Prefs.THEME, id).commit()) return false;
    Widgets.refreshAll(c);
    return true;
  }

  private static boolean isSafeLocalFile(String fileName) {
    return fileName != null && !fileName.isEmpty() && !fileName.contains("/")
        && !fileName.contains("\\") && !fileName.contains("..");
  }

  /** Point Forge Particles live wallpaper at an app-internal wallpaper file in filesDir/wallpapers/. */
  public static boolean setLocalPicture(Context c, String fileName, String particleKind) {
    if (!isSafeLocalFile(fileName)) return false;
    android.content.SharedPreferences.Editor ed = Prefs.store(c).edit()
        .putString(Prefs.PICTURE, "local:" + fileName)
        .putLong("picture_rev", System.nanoTime());
    if (particleKind != null && !particleKind.isEmpty() && isValidKind(c, particleKind)) {
      ed.putString(Prefs.KIND, particleKind);
    }
    boolean ok = ed.commit();
    if (ok) Widgets.refreshAll(c);
    return ok;
  }

  private static boolean isValidKind(Context c, String kind) {
    if ("theme".equals(kind) || "off".equals(kind)) return true;
    for (Themes.Kind k : Themes.kinds(c)) {
      if (k.key.equals(kind)) return true;
    }
    return false;
  }

  /** Read Forge Theme's particle & live wallpaper settings as JSON for the unified UI. */
  public static JSONObject readLookJson(Context c) {
    Prefs p = Prefs.read(c);
    Themes.Theme t = p.theme(c);
    JSONObject o = new JSONObject();
    try {
      o.put("theme", p.theme)
          .put("picture", p.picture)
          .put("kind", p.kind)
          .put("resolved_kind", p.kindFor(t))
          .put("amount", p.amount)
          .put("size", p.size)
          .put("speed", p.speed)
          .put("dim", p.dim)
          .put("fps", p.fps)
          .put("sound", p.sound)
          .put("taps", p.taps)
          .put("active", active(c));
      JSONArray kinds = new JSONArray();
      for (Themes.Kind k : Themes.kinds(c)) {
        kinds.put(new JSONObject().put("key", k.key).put("label", k.label));
      }
      o.put("kinds", kinds);
    } catch (JSONException ignored) {
    }
    return o;
  }

  /** Validate and save a partial JSON patch into Forge Theme's preferences. */
  public static JSONObject saveLookJson(Context c, JSONObject patch) {
    if (patch == null) return readLookJson(c);
    android.content.SharedPreferences.Editor ed = Prefs.store(c).edit();
    if (patch.has("theme")) {
      String id = patch.optString("theme", "");
      if (known(c, id)) ed.putString(Prefs.THEME, id);
    }
    if (patch.has("picture")) {
      String pic = patch.optString("picture", "theme");
      if ("theme".equals(pic) || "none".equals(pic)
          || (pic.startsWith("local:") && isSafeLocalFile(pic.substring(6)))) {
        ed.putString(Prefs.PICTURE, pic);
        ed.putLong("picture_rev", System.nanoTime());
      }
    }
    if (patch.has("kind")) {
      String k = patch.optString("kind", "theme");
      if (isValidKind(c, k)) ed.putString(Prefs.KIND, k);
    }
    if (patch.has("amount")) {
      float v = (float) Math.max(0.25, Math.min(2.5, patch.optDouble("amount", 1.0)));
      ed.putFloat(Prefs.AMOUNT, v);
    }
    if (patch.has("size")) {
      float v = (float) Math.max(0.5, Math.min(2.0, patch.optDouble("size", 1.0)));
      ed.putFloat(Prefs.SIZE, v);
    }
    if (patch.has("speed")) {
      float v = (float) Math.max(0.25, Math.min(3.0, patch.optDouble("speed", 1.0)));
      ed.putFloat(Prefs.SPEED, v);
    }
    if (patch.has("dim")) {
      float v = (float) Math.max(0.0, Math.min(0.7, patch.optDouble("dim", 0.12)));
      ed.putFloat(Prefs.DIM, v);
    }
    if (patch.has("fps")) {
      int fps = Math.max(15, Math.min(120, patch.optInt("fps", 60)));
      ed.putInt(Prefs.FPS, fps);
    }
    if (patch.has("sound")) {
      String s = patch.optString("sound", "off");
      if ("off".equals(s) || "phone".equals(s) || "mic".equals(s) || "demo".equals(s)) {
        ed.putString(Prefs.SOUND, s);
      }
    }
    if (patch.has("taps")) {
      ed.putBoolean(Prefs.TAPS, patch.optBoolean("taps", true));
    }
    ed.commit();
    Widgets.refreshAll(c);
    return readLookJson(c);
  }

  static boolean known(Context c, String id) {
    if (id == null) return false;
    for (Themes.Theme t : Themes.all(c)) if (t.id.equals(id)) return true;
    return false;
  }

  /** The theme's picture (or its colours), dimmed as in the settings, as a still
      wallpaper. which: WallpaperManager.FLAG_SYSTEM, FLAG_LOCK or both. Slow
      (decodes and hands over a screen-sized picture): call it off the main
      thread. Returns null when done, else what went wrong in plain words. */
  public static String still(Context c, String id, int which) {
    if (!known(c, id)) return "That theme is not in this version of Forge.";
    Prefs p = Prefs.read(c);
    Themes.Theme t = Themes.get(c, id);
    WallpaperManager wm = WallpaperManager.getInstance(c);
    if (!wm.isWallpaperSupported() || !wm.isSetWallpaperAllowed()) {
      return "This tablet does not let apps change the wallpaper.";
    }
    DisplayMetrics d = c.getResources().getDisplayMetrics();
    // the long side both ways, so the picture fills the screen either way up
    int side = Math.min(3200, Math.max(d.widthPixels, d.heightPixels));
    Background bg = new Background(c);
    Bitmap frame = null;
    try {
      bg.load(side, side, "theme", t, p.dim);
      bg.offset(0.5f);
      frame = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888);
      bg.draw(new Canvas(frame));
      wm.setBitmap(frame, null, true, which);
      return null;
    } catch (IOException | RuntimeException | OutOfMemoryError e) {
      Log.w("ForgeTheme", "still wallpaper", e);
      return "The picture could not be set: " + e.getClass().getSimpleName() + ".";
    } finally {
      bg.release();
      if (frame != null) frame.recycle();
    }
  }

  private Walls() {}
}
