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

  String address() throws Exception {
    Map<String, String> all = addresses();
    if (reservation != null) {
      for (String ip : all.values()) if (!before.contains(ip)) return ip;
      for (Map.Entry<String, String> entry : all.entrySet())
        if (!entry.getKey().equals("wlan0")) return entry.getValue();
      if (all.size() == 1) return all.values().iterator().next();
      throw new IllegalStateException("手机直连网络正在启动，请稍后重试");
    }
    for (Map.Entry<String, String> entry : all.entrySet())
      if (entry.getKey().startsWith("ap")
          || entry.getKey().startsWith("swlan")
          || entry.getKey().startsWith("softap")) return entry.getValue();
    if (!all.isEmpty()) return all.values().iterator().next();
    throw new IllegalStateException("附近没有 Wi-Fi？可点「创建手机直连网络」");
  }

  void start() {
    if (reservation != null) {
      host.info(networkInfo);
      return;
    }
    if (opening) return;
    String permission =
        Build.VERSION.SDK_INT >= 33
            ? Manifest.permission.NEARBY_WIFI_DEVICES
            : Manifest.permission.ACCESS_FINE_LOCATION;
    if (activity.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
      activity.requestPermissions(new String[] {permission}, 89);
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
              if (Build.VERSION.SDK_INT >= 30) {
                SoftApConfiguration c = r.getSoftApConfiguration();
                ssid = c.getSsid();
                password = c.getPassphrase();
              } else {
                WifiConfiguration c = r.getWifiConfiguration();
                ssid = c.SSID;
                password = c.preSharedKey;
              }
              networkInfo = "请在眼镜网络设置或 Rokid AI 中把眼镜连到这个网络，再开启取景。\n网络：" + ssid + "\n密码：" + password;
              host.info(networkInfo);
            }

            @Override
            public void onFailed(int reason) {
              if (attempt != request) return;
              opening = false;
              if (!closed) host.info("无法创建直连网络（" + reason + "）。也可开启手机个人热点，让眼镜加入后再取景。");
            }

            @Override
            public void onStopped() {
              if (attempt != request) return;
              reservation = null;
              opening = false;
              networkInfo = null;
              if (!closed) host.info("手机直连网络已关闭");
            }
          },
          main);
    } catch (Exception e) {
      opening = false;
      host.info("无法创建直连网络，请检查附近设备权限或使用手机个人热点");
    }
  }

  void stop() {
    wanted = false;
    if (!opening) request++;
    if (reservation != null) {
      reservation.close();
      reservation = null;
    }
    networkInfo = null;
    host.info("手机直连网络已关闭");
  }

  void close() {
    closed = true;
    if (reservation != null) reservation.close();
    reservation = null;
    networkInfo = null;
  }
}
