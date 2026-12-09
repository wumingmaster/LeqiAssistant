package party.xiaoyu.leqi;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.wifi.*;
import android.os.*;
import java.net.*;
import java.util.*;

final class LocalViewfinderNetwork {
  interface Host {
    void info(String msg);
  }

  static final class Credentials {
    final String ssid, password;
    final boolean sae;

    Credentials(String ssid, String password, boolean sae) {
      this.ssid = ssid;
      this.password = password;
      this.sae = sae;
    }
  }

  interface Ready {
    void result(Credentials credentials, String error);
  }

  private Ready waiting;
  private boolean permissionPending;
  private Credentials credentials;
  private final Activity activity;
  private final Host host;
  private final Handler main = new Handler(Looper.getMainLooper());
  private volatile WifiManager.LocalOnlyHotspotReservation reservation;
  private volatile Set<String> before = Collections.emptySet();
  private boolean opening, closed, wanted;
  private int request;
  private String networkInfo;

  LocalViewfinderNetwork(Activity a, Host h) {
    activity = a;
    host = h;
  }

  private static Map<String, String> addresses() throws SocketException {
    Map<String, String> found = new LinkedHashMap<>();
    for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
      if (!n.isUp() || n.isLoopback() || n.isPointToPoint()) continue;
      String name = n.getName().toLowerCase(Locale.US);
      if (!(name.matches("(wlan|swlan|ap|softap|sap|wifi|bridge|br)[a-z0-9_.-]*"))) continue;
      for (InetAddress ip : Collections.list(n.getInetAddresses()))
        if (ip instanceof Inet4Address && ip.isSiteLocalAddress())
          found.put(n.getName(), ip.getHostAddress());
    }
    return found;
  }

  String address() throws SocketException {
    Map<String, String> all = addresses();
    if (reservation != null) {
      for (Map.Entry<String, String> entry : all.entrySet()) {
        String name = entry.getKey();
        if (name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("softap"))
          return entry.getValue();
      }
      for (String ip : all.values()) if (!before.contains(ip)) return ip;
      throw new IllegalStateException("手机直连网络正在启动，请稍后重试");
    }
    for (Map.Entry<String, String> entry : all.entrySet())
      if (entry.getKey().startsWith("ap")
          || entry.getKey().startsWith("swlan")
          || entry.getKey().startsWith("softap")) return entry.getValue();
    if (!all.isEmpty()) return all.values().iterator().next();
    throw new IllegalStateException("附近没有 Wi-Fi？可点「创建手机直连网络」");
  }

  boolean waitingForPermission() {
    return permissionPending && waiting != null;
  }

  Credentials credentials() {
    return credentials;
  }

  void startForPreview(Ready callback) {
    waiting = callback;
    start();
  }

  void cancelPreviewRequest() {
    if (waiting != null) {
      waiting = null;
      stop();
    }
  }

  private void complete(String error) {
    Ready callback = waiting;
    waiting = null;
    if (callback != null) callback.result(credentials, error);
  }

  void permissionResult(boolean granted) {
    permissionPending = false;
    if (!wanted || closed) return;
    if (granted) start();
    else failed("创建直连网络需要附近设备权限。也可以在「设备」页手动设置网络。");
  }

  private void failed(String message) {
    opening = false;
    host.info(message);
    complete(message);
  }

  private static String unquote(String s) {
    return s != null && s.length() > 1 && s.startsWith("\"") && s.endsWith("\"")
        ? s.substring(1, s.length() - 1)
        : s;
  }

  void start() {
    if (closed) return;
    wanted = true;
    if (reservation != null) {
      host.info(networkInfo);
      complete(credentials == null ? "未能读取热点密码，请在「设备」页查看网络" : null);
      return;
    }
    if (opening) return;
    String permission =
        Build.VERSION.SDK_INT >= 33
            ? Manifest.permission.NEARBY_WIFI_DEVICES
            : Manifest.permission.ACCESS_FINE_LOCATION;
    if (activity.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
      if (!permissionPending) {
        permissionPending = true;
        activity.requestPermissions(new String[] {permission}, 89);
      }
      return;
    }
    try {
      before = new HashSet<>(addresses().values());
      opening = true;
      wanted = true;
      int attempt = ++request;
      WifiManager manager =
          (WifiManager) activity.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
      manager.startLocalOnlyHotspot(
          new WifiManager.LocalOnlyHotspotCallback() {
            @Override
            public void onStarted(WifiManager.LocalOnlyHotspotReservation r) {
              if (attempt == request) opening = false;
              if (closed || !wanted || attempt != request) {
                r.close();
                return;
              }
              reservation = r;
              String ssid, password;
              boolean sae = false;
              if (Build.VERSION.SDK_INT >= 30) {
                SoftApConfiguration c = r.getSoftApConfiguration();
                ssid = c.getSsid();
                password = c.getPassphrase();
                sae = c.getSecurityType() == SoftApConfiguration.SECURITY_TYPE_WPA3_SAE;
              } else {
                WifiConfiguration c = r.getWifiConfiguration();
                ssid = unquote(c.SSID);
                password = unquote(c.preSharedKey);
              }
              credentials =
                  ssid == null || password == null ? null : new Credentials(ssid, password, sae);
              networkInfo = "手机直连网络已开启。眼镜也可手动加入。\n网络：" + ssid + "\n密码：" + password;
              host.info(networkInfo);
              complete(credentials == null ? "未能读取热点密码，请在「设备」页查看网络" : null);
            }

            @Override
            public void onFailed(int reason) {
              if (attempt != request) return;
              opening = false;
              if (!closed) failed("无法创建直连网络（" + reason + "）。也可开启手机个人热点，让眼镜加入后再取景。");
            }

            @Override
            public void onStopped() {
              if (attempt != request) return;
              reservation = null;
              opening = false;
              networkInfo = null;
              credentials = null;
              if (!closed) failed("手机直连网络已关闭");
            }
          },
          main);
    } catch (Exception e) {
      opening = false;
      failed("无法创建直连网络，请检查附近设备权限或使用手机个人热点");
    }
  }

  void stop() {
    wanted = false;
    request++;
    opening = false;
    if (reservation != null) {
      reservation.close();
      reservation = null;
    }
    networkInfo = null;
    credentials = null;
    failed("手机直连网络已关闭");
  }

  void close() {
    closed = true;
    wanted = false;
    waiting = null;
    credentials = null;
    if (reservation != null) reservation.close();
    reservation = null;
    networkInfo = null;
  }
}
