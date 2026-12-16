package app.forge.phone;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

/** Keep user-requested downloads in the foreground even when the gallery closes. */
public final class WallpaperDownloads extends Service {
  private static final String CHANNEL = "wallpaper_downloads";
  private static final int NOTIFICATION = 2198;
  private final Handler handler = new Handler(Looper.getMainLooper());
  private WallpapersStore store;
  private NotificationManager notifications;
  private ConnectivityManager connectivity;
  private final ConnectivityManager.NetworkCallback routes = new ConnectivityManager.NetworkCallback() {
    @Override public void onLost(Network network) {
      store.networkLost();
    }
  };
  private int latestStart;
  private int lastCount;

  @Override public void onCreate() {
    super.onCreate();
    store = WallpapersStore.get(this);
    connectivity = getSystemService(ConnectivityManager.class);
    connectivity.registerDefaultNetworkCallback(routes);
    notifications = getSystemService(NotificationManager.class);
    notifications.createNotificationChannel(new NotificationChannel(
        CHANNEL, "Wallpaper downloads", NotificationManager.IMPORTANCE_LOW));
  }

  private Notification notification(int count) {
    Intent open = new Intent(this, WallpapersActivity.class)
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP)
        .putExtra("pane", "collections");
    PendingIntent content = PendingIntent.getActivity(this, 0, open,
        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    return new Notification.Builder(this, CHANNEL)
        .setSmallIcon(android.R.drawable.stat_sys_download)
        .setContentTitle("Downloading wallpapers")
        .setContentText(count == 1 ? "1 pack left" : count + " packs left")
        .setContentIntent(content)
        .setOnlyAlertOnce(true)
        .setOngoing(true)
        .setProgress(0, 0, true)
        .build();
  }

  @Override public int onStartCommand(Intent intent, int flags, int startId) {
    latestStart = startId;
    lastCount = store.activeDownloads();
    startForeground(NOTIFICATION, notification(lastCount));
    store.runPending();
    handler.removeCallbacks(check);
    handler.post(check);
    return START_STICKY;
  }

  private final Runnable check = new Runnable() {
    @Override public void run() {
      int count = store.activeDownloads();
      if (count == 0) {
        if (stopSelfResult(latestStart)) stopForeground(STOP_FOREGROUND_REMOVE);
        return;
      }
      if (count != lastCount) {
        lastCount = count;
        notifications.notify(NOTIFICATION, notification(count));
      }
      handler.postDelayed(this, 1000L);
    }
  };

  @Override public void onDestroy() {
    handler.removeCallbacks(check);
    connectivity.unregisterNetworkCallback(routes);
    super.onDestroy();
  }

  @Override public IBinder onBind(Intent intent) {
    return null;
  }
}
