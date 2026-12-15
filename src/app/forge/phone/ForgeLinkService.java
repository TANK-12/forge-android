package app.forge.phone;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;

/**
 * Foreground service keeping Forge Link's encrypted peer-to-peer UDP/TCP
 * tunnel sockets alive while Artemis (or another app) is in the foreground
 * (Android API 34+ specialUse foreground service; Relay task 2159).
 */
public final class ForgeLinkService extends Service {
  static final String CHANNEL = "forge_link";
  static final int NOTIF_ID = 2159;
  static final String ACTION_START = "app.forge.phone.FORGE_LINK_START";
  static final String ACTION_STOP = "app.forge.phone.FORGE_LINK_STOP";

  static synchronized ForgeLink.Identity loadOrCreateIdentity(Context context) {
    SharedPreferences prefs = context.getSharedPreferences("forge_link", Context.MODE_PRIVATE);
    String priv = prefs.getString("priv_pkcs8", "");
    String pub = prefs.getString("pub_raw", "");
    if (!priv.isEmpty() && !pub.isEmpty()) {
      try {
        return ForgeLink.Identity.load(priv, pub);
      } catch (Exception ignored) {
        // regenerate below if corrupted
      }
    }
    ForgeLink.Identity id = ForgeLink.Identity.generate();
    prefs.edit()
        .putString("priv_pkcs8", id.privPkcs8B64)
        .putString("pub_raw", id.pubB64)
        .putString("peer_id", id.peerId)
        .apply();
    return id;
  }

  static void startTunnel(Context context, String peerId, String peerPub, String rendezvous,
      String pcName, List<String> endpoints, boolean gamePorts, int[] extraTcpPorts) {
    Intent intent = new Intent(context, ForgeLinkService.class).setAction(ACTION_START)
        .putExtra("peer_id", peerId)
        .putExtra("peer_pub", peerPub)
        .putExtra("rendezvous", rendezvous == null ? ForgeLink.DEFAULT_RENDEZVOUS : rendezvous)
        .putExtra("pc_name", pcName == null || pcName.isEmpty() ? "Your PC" : pcName)
        .putExtra("game_ports", gamePorts);
    if (endpoints != null) {
      intent.putStringArrayListExtra("endpoints", new ArrayList<>(endpoints));
    }
    if (extraTcpPorts != null && extraTcpPorts.length > 0) {
      intent.putExtra("extra_tcp", extraTcpPorts);
    }
    if (Build.VERSION.SDK_INT >= 26) {
      context.startForegroundService(intent);
    } else {
      context.startService(intent);
    }
  }

  static void stopAll(Context context) {
    ForgeLink.stopAllTunnels();
    context.stopService(new Intent(context, ForgeLinkService.class));
  }

  private void ensureForeground(String pcName) {
    if (Build.VERSION.SDK_INT >= 26) {
      NotificationManager nm = getSystemService(NotificationManager.class);
      if (nm != null) {
        NotificationChannel ch = new NotificationChannel(
            CHANNEL, "Forge Link", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("Keeps your encrypted connection to paired computers active while playing.");
        nm.createNotificationChannel(ch);
      }
    }
    Intent open = new Intent(this, Main.class).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
    int piFlags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
    Notification.Builder b = Build.VERSION.SDK_INT >= 26
        ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
    Notification n = b.setContentTitle("Forge Link connected")
        .setContentText("Encrypted tunnel active for " + (pcName == null || pcName.isEmpty() ? "your PC" : pcName))
        .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
        .setOngoing(true)
        .setContentIntent(PendingIntent.getActivity(this, 0, open, piFlags))
        .build();
    if (Build.VERSION.SDK_INT >= 34) {
      startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
    } else {
      startForeground(NOTIF_ID, n);
    }
  }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    if (intent == null || ACTION_STOP.equals(intent.getAction())) {
      ForgeLink.stopAllTunnels();
      stopForeground(true);
      stopSelf();
      return START_NOT_STICKY;
    }
    String pcName = intent.getStringExtra("pc_name");
    ensureForeground(pcName);
    final String peerId = intent.getStringExtra("peer_id");
    final String peerPub = intent.getStringExtra("peer_pub");
    final String rv = intent.getStringExtra("rendezvous");
    final ArrayList<String> eps = intent.getStringArrayListExtra("endpoints");
    final boolean gamePorts = intent.getBooleanExtra("game_ports", false);
    final int[] extraTcp = intent.getIntArrayExtra("extra_tcp");
    if (peerId == null || peerId.isEmpty() || peerPub == null || peerPub.isEmpty()) {
      return START_NOT_STICKY;
    }
    new Thread(() -> {
      try {
        ForgeLink.PeerTunnel t = ForgeLink.activeTunnel(peerId);
        if (t == null) {
          ForgeLink.Identity id = loadOrCreateIdentity(getApplicationContext());
          t = new ForgeLink.PeerTunnel(id, peerId, peerPub, rv, eps, true);
          t.connect(8000, false);
          t.exposeTcp(Link.HUB_PORT, Link.HUB_PORT);
        }
        if (gamePorts) {
          for (int port : ForgeLink.GAME_TCP_PORTS) {
            try { t.exposeTcp(port, port); } catch (IOException ignored) { /* already bound */ }
          }
          for (int port : ForgeLink.GAME_UDP_PORTS) {
            try { t.exposeUdp(port, port); } catch (IOException ignored) { /* already bound */ }
          }
        }
        if (extraTcp != null) {
          for (int port : extraTcp) {
            if (port != Link.HUB_PORT && port >= 1024) {
              try { t.exposeTcp(port, port); } catch (IOException ignored) { /* already bound */ }
            }
          }
        }
      } catch (IOException ignored) {
        // callers fall back cleanly and display status
      }
    }, "forge-link-svc").start();
    return START_STICKY;
  }

  @Override
  public void onDestroy() {
    ForgeLink.stopAllTunnels();
    super.onDestroy();
  }

  @Override
  public IBinder onBind(Intent intent) {
    return null;
  }
}
