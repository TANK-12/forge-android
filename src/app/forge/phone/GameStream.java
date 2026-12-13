package app.forge.phone;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.webkit.WebResourceResponse;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Native handoff to Artemis. Pairing credentials never enter the start page. */
final class GameStream {
  static final String CLIENT = "com.limelight.noir";
  final Main main;

  GameStream(Main main) { this.main = main; }

  static String message(Throwable error) {
    return error.getMessage() == null ? "Request failed." : error.getMessage();
  }

  static String ticketKey(JSONObject computer, String host) {
    String pin = computer == null ? "" : computer.optString("pin");
    return pin.isEmpty() ? host : "ticket:" + pin;
  }

  static void forget(Main main, List<String> hosts, String pin) {
    SharedPreferences.Editor editor = main.getSharedPreferences("streaming", 0).edit();
    if (pin != null && !pin.isEmpty()) editor.remove("ticket:" + pin);
    for (String host : hosts) {
      editor.remove(host);
      editor.remove("ready:" + host);
    }
    editor.apply();
  }

  boolean installed() {
    try {
      main.getPackageManager().getPackageInfo(CLIENT, 0);
      return true;
    } catch (android.content.pm.PackageManager.NameNotFoundException error) {
      return false;
    }
  }

  JSONObject computer(String host) throws Link.Failure {
    JSONObject computer = main.computer(host);
    if (computer == null || !computer.optBoolean("owner"))
      throw new Link.Failure("Sign in to this computer with your Forge username and password first.");
    return computer;
  }

  Link.Reply transmit(String host, String pin, String token, String path, String body)
      throws Link.Failure, JSONException {
    if (body == null) return Link.get(host, pin, path, token);
    Link.Reply boot = Link.get(host, pin, "/hub/api/bootstrap", token);
    if (boot.status != 200) return boot;
    String csrf = new JSONObject(boot.body).optString("csrf");
    return Link.request("POST", host, pin, path, Link.COOKIE + "=" + token, csrf, body);
  }

  JSONObject request(String[] hostRef, String path, String body) throws Link.Failure, JSONException {
    String host = hostRef[0];
    JSONObject computer = computer(host);
    String pin = computer.optString("pin"), token = main.token(host);
    Link.Reply reply;
    try {
      reply = transmit(host, pin, token, path, body);
    } catch (Link.Failure error) {
      String moved = main.movedTo(host, token);
      if (moved == null || moved.equals(host)) throw error;
      hostRef[0] = moved;
      reply = transmit(moved, pin, main.token(moved), path, body);
    }
    if (reply.status != 200) throw new Link.Failure(Link.said(reply));
    return new JSONObject(reply.body);
  }

  String ticket(JSONObject computer, String host) {
    SharedPreferences prefs = main.getSharedPreferences("streaming", 0);
    String value = prefs.getString(ticketKey(computer, host), "");
    return value.isEmpty() ? prefs.getString(host, "") : value;
  }

  WebResourceResponse state(String host) {
    try {
      String[] active = {host};
      JSONObject state = request(active, "/hub/api/streaming", null);
      String hostUuid = state.optString("uuid");
      boolean completed = true;
      try {
        completed = complete(active, hostUuid);
      } catch (Link.Failure error) {
        // Keep the library and reconnect button available after expired setup.
        completed = false;
        state.put("setup_error", message(error));
      }
      SharedPreferences prefs = main.getSharedPreferences("streaming", 0);
      boolean ready = completed && (
          (!hostUuid.isEmpty() && prefs.getBoolean("ready:" + hostUuid, false))
          || prefs.getBoolean("ready:" + active[0], false));
      state.put("ready", ready);
      state.put("installed", installed());
      state.put("host", active[0]);
      return Main.json(state.toString());
    } catch (Link.Failure | JSONException error) {
      return Main.json("{\"error\":" + Link.quote(message(error)) + ",\"installed\":" + installed() + "}");
    }
  }

  boolean complete(String[] hostRef, String hostUuid) throws Link.Failure, JSONException {
    JSONObject computer = computer(hostRef[0]);
    String pending = ticket(computer, hostRef[0]);
    if (pending.isEmpty()) return true;
    JSONObject body = new JSONObject().put("ticket", pending);
    JSONObject result = request(hostRef, "/hub/api/streaming/pair/complete", body.toString());
    if (!result.optBoolean("paired")) return false;
    SharedPreferences.Editor editor = main.getSharedPreferences("streaming", 0).edit()
        .remove(ticketKey(computer, hostRef[0]))
        .remove(hostRef[0])
        .putBoolean("ready:" + hostRef[0], true);
    if (hostUuid != null && !hostUuid.isEmpty()) editor.putBoolean("ready:" + hostUuid, true);
    editor.commit();
    return true;
  }

  void open(String host, String app, boolean pair) {
    if (!installed()) {
      main.answer("{\"stream_error\":\"Install Artemis first, then return to Forge.\"}");
      return;
    }
    new Thread(() -> {
      try {
        String[] active = {host};
        Intent intent;
        Intent addComputer = null;
        if (pair) {
          JSONObject result = request(active, "/hub/api/streaming/pair", "{}");
          Uri uri = Uri.parse(result.getString("uri"));
          // An authenticated hub may issue a pairing link, never an arbitrary intent.
          if (!"art".equals(uri.getScheme()) || uri.getPort() != 47989
              || Link.ownerAddress(uri.getHost()) == null
              || uri.getQueryParameter("pin") == null || uri.getQueryParameter("passphrase") == null)
            throw new Link.Failure("The computer returned an invalid pairing link.");
          JSONObject computer = computer(active[0]);
          main.getSharedPreferences("streaming", 0).edit()
              .putString(ticketKey(computer, active[0]), result.getString("ticket"))
              .remove(active[0])
              .putBoolean("ready:" + active[0], false)
              .commit();
          // Keep the OTP in PcView while the user adds the prefilled PC.
          // Artemis 20.2.6 closes its OTP link screen before its add worker
          // finishes; returning from a plain add screen avoids that race.
          intent = new Intent(Intent.ACTION_MAIN)
              .setClassName(CLIENT, "com.limelight.PcView")
              .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK)
              .putExtra("hostname", uri.getHost())
              .putExtra("port", uri.getPort())
              .putExtra("pin", uri.getQueryParameter("pin"))
              .putExtra("passphrase", uri.getQueryParameter("passphrase"));
          // An empty query prefills the address without Artemis's OTP dialog.
          addComputer = new Intent(Intent.ACTION_VIEW,
              Uri.parse("art://" + uri.getEncodedAuthority() + "?")).setPackage(CLIENT);
        } else {
          JSONObject state = request(active, "/hub/api/streaming", null);
          String hostUuid = state.getString("uuid");
          if (!complete(active, hostUuid))
            throw new Link.Failure("Finish connecting in Artemis, then return to Forge and tap Refresh.");
          JSONArray apps = state.getJSONArray("apps");
          String appName = null;
          for (int i = 0; i < apps.length(); i++) {
            JSONObject item = apps.getJSONObject(i);
            if (item.optString("uuid").equals(app)) {
              appName = item.optString("name");
              break;
            }
          }
          if (appName == null) throw new Link.Failure("That game is no longer listed. Refresh the shelf.");
          // Artemis reserves art:// for adding hosts. Its exported shortcut
          // activity accepts these same extras from Android game launchers.
          intent = new Intent(Intent.ACTION_MAIN)
              .setClassName(CLIENT, "com.limelight.ShortcutTrampoline")
              .putExtra("UUID", hostUuid)
              .putExtra("AppUUID", app);
          if (!appName.isEmpty()) intent.putExtra("AppName", appName);
        }
        final Intent[] targets = addComputer == null
            ? new Intent[] {intent} : new Intent[] {intent, addComputer};
        main.runOnUiThread(() -> {
          try {
            main.startActivities(targets);
          } catch (ActivityNotFoundException | SecurityException error) {
            main.answer("{\"stream_error\":\"Artemis could not open. Update it and try again.\"}");
          }
        });
      } catch (Link.Failure | JSONException error) {
        main.answer("{\"stream_error\":" + Link.quote(message(error)) + "}");
      }
    }, "forge-game-stream").start();
  }
}
