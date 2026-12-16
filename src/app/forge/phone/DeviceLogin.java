package app.forge.phone;

import java.nio.charset.StandardCharsets;

/** Prove the Forge Link key to the saved PC without sending its private half to the hub or WebView. */
final class DeviceLogin {
  private DeviceLogin() {}

  static String proof(ForgeLink.Identity id, String pin, String challenge, String purpose, String name) {
    String message = "forge-phone-owner-v1\n" + purpose + "\n" + pin + "\n" + challenge;
    byte[] signature = ForgeLink.ecdsaSignFixed(id.priv, message.getBytes(StandardCharsets.US_ASCII));
    return "{\"pubkey\":" + Link.quote(id.pubB64) + ",\"signature\":" + Link.quote(ForgeLink.b64u(signature))
        + ",\"name\":" + Link.quote(name) + "}";
  }

  /** An old hub or a revoked key falls back to normal owner sign-in. */
  static String resume(ForgeLink.Identity id, String host, String pin) throws Link.Failure {
    if (!Link.isFingerprint(pin) || Link.ownerAddress(host) == null) return "";
    Link.Reply boot = Link.request("GET", host, pin, "/hub/api/bootstrap", null, null, null);
    String pre = boot.cookie(Link.PREAUTH);
    if (boot.status != 200 || pre.isEmpty() || !"owner".equals(Link.field(boot.body, "mode"))
        || !"p256-v1".equals(Link.field(boot.body, "device_login"))) return "";
    String body = "{\"device\":" + proof(id, pin, pre, "resume", "") + "}";
    Link.Reply reply = Link.request("POST", host, pin, "/hub/api/login",
        Link.PREAUTH + "=" + pre, pre, body);
    return reply.status == 200 ? reply.cookie(Link.COOKIE) : "";
  }
}
