package party.xiaoyu.glasses.wakeprobe;

import android.content.Context;
import android.net.wifi.*;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import party.xiaoyu.leqi.media.ViewfinderRoute;

/** Accepts temporary network settings only through the paired CXR command channel. */
final class ViewfinderWifi {
  interface Listener {
    void state(String message);
  }

  private final WifiManager wifi;
  private final PowerManager.WakeLock pairingWake;
  private final Listener listener;
  private String wakeOwner = "";
  private final ExecutorService worker = Executors.newSingleThreadExecutor();
  private volatile String current = "";
  private String lease = "", savedSsid = "", lastReleased = "";
  private int savedId = -1;

  ViewfinderWifi(Context context, Listener listener) {
    this.listener = listener;
    PowerManager power = context.getSystemService(PowerManager.class);
    pairingWake = power.newWakeLock(
        // Give the camera window time to apply KEEP_SCREEN_ON when association took
        // longer than the glasses' normal ten-second display timeout.
        PowerManager.SCREEN_DIM_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP
            | PowerManager.ON_AFTER_RELEASE,
        "RokidAssistant:ViewfinderJoin");
    pairingWake.setReferenceCounted(false);
    wifi = context.getApplicationContext().getSystemService(WifiManager.class);
  }

  synchronized void receive(String command) {
    String[] f = command.replaceAll("[^a-zA-Z0-9_:.-].*", "").split(":", -1);
    if (f.length < 2 || !f[1].matches("[a-f0-9]{32}")) return;
    String id = f[1];
    if (command.startsWith(ViewfinderRoute.RELEASE)) {
      lastReleased = id;
      if (id.equals(current)) current = "";
      if (id.equals(lease)) removeOwnNetwork();
      releaseWake(id);
      return;
    }
    boolean join = command.startsWith(ViewfinderRoute.JOIN);
    if (f.length != (join ? 7 : 4)
        || !NativePhotoParallelTransfer.privateAddress(f[2])
        || !f[3].matches("[0-9]{1,5}")
        || id.equals(current)
        || id.equals(lastReleased)) return;
    int port = Integer.parseInt(f[3]);
    if (port == 0 || port > 65535) return;
    String ssid = "", password = "";
    if (join) {
      if (!f[4].equals("sae") && !f[4].equals("psk")) return;
      try {
        ssid = ViewfinderRoute.decode(f[5]);
        password = ViewfinderRoute.decode(f[6]);
      } catch (IllegalArgumentException e) {
        return;
      }
      if (ssid.isEmpty()
          || ssid.getBytes(StandardCharsets.UTF_8).length > 32
          || password.length() < 8
          || password.length() > 63) return;
    }
    current = id;
    android.util.Log.i("RokidViewfinder", join ? "hotspot request" : "route check");
    if (join) {
      wakeOwner = id;
      pairingWake.acquire(60000);
      listener.state(ViewfinderRoute.STATE + id + ":received");
    }
    String name = ssid, key = password;
    worker.execute(
        () -> {
          try {
            if (!id.equals(current)) return;
            if (verify(id, f[2], port)) return;
            if (!join) return;
            long deadline = SystemClock.elapsedRealtime() + 46000;
            if (!wifi.isWifiEnabled()) {
              if (!wifi.setWifiEnabled(true)) {
                listener.state(ViewfinderRoute.STATE + id + ":wifi_off");
                return;
              }
              while (id.equals(current)
                  && !wifi.isWifiEnabled()
                  && SystemClock.elapsedRealtime() < deadline) Thread.sleep(200);
            }
            synchronized (this) {
              if (!id.equals(current)) return;
              if (!join(id, name, key, f[4].equals("sae"))) {
                listener.state(ViewfinderRoute.STATE + id + ":rejected");
                return;
              }
            }
            long nextRetry = SystemClock.elapsedRealtime() + 10000;
            boolean reportedAssociation = false;
            while (id.equals(current) && SystemClock.elapsedRealtime() < deadline) {
              if (verify(id, f[2], port)) return;
              synchronized (this) {
                if (!id.equals(current)) return;
                WifiInfo info = wifi.getConnectionInfo();
                SupplicantState state = info == null ? null : info.getSupplicantState();
                if (state == SupplicantState.COMPLETED && info.getNetworkId() == savedId) {
                  if (!reportedAssociation) listener.state(ViewfinderRoute.STATE + id + ":associated");
                  reportedAssociation = true;
                }
                if (SystemClock.elapsedRealtime() >= nextRetry) {
                  // A newly advertised AP may be absent from the initial scan cache.
                  // Do not interrupt authentication or DHCP on a connection in progress.
                  if (state == null || state == SupplicantState.DISCONNECTED
                      || state == SupplicantState.INACTIVE || state == SupplicantState.SCANNING
                      || (state == SupplicantState.COMPLETED && info.getNetworkId() >= 0
                          && info.getNetworkId() != savedId)) {
                    wifi.enableNetwork(savedId, true);
                  }
                  nextRetry = SystemClock.elapsedRealtime() + 10000;
                }
              }
              Thread.sleep(450);
            }
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          } catch (RuntimeException failure) {
            android.util.Log.w("RokidViewfinder", "Wi-Fi setup: " + failure.getClass().getSimpleName());
          } finally {
            synchronized (this) {
              if (current.equals(id)) current = "";
            }
          }
        });
  }

  private static String quote(String s) {
    return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
  }

  private boolean join(String id, String ssid, String password, boolean sae) {
    if (savedId != -1 && !savedSsid.equals(ssid)) removeOwnNetwork();
    if (savedId == -1) {
      WifiConfiguration config = new WifiConfiguration();
      config.SSID = quote(ssid);
      config.preSharedKey = quote(password);
      if (sae && Build.VERSION.SDK_INT < 29) return false;
      config.allowedKeyManagement.set(
          sae ? WifiConfiguration.KeyMgmt.SAE : WifiConfiguration.KeyMgmt.WPA_PSK);
      savedId = wifi.addNetwork(config);
      android.util.Log.i(
          "RokidViewfinder", savedId >= 0 ? "hotspot configured" : "configuration rejected");
      if (savedId < 0) return false;
      savedSsid = ssid;
    }
    lease = id;
    if (!wifi.enableNetwork(savedId, true)) {
      android.util.Log.i("RokidViewfinder", "association rejected");
      removeOwnNetwork();
      return false;
    }
    // enableNetwork(id, true) already starts association on this firmware.
    return true;
  }

  private boolean verify(String id, String address, int port) {
    try (Socket s = new Socket()) {
      s.connect(new InetSocketAddress(address, port), 650);
      if (!id.equals(current)) return false;
      s.getOutputStream().write(id.getBytes(StandardCharsets.US_ASCII));
      android.util.Log.i("RokidViewfinder", "route confirmed");
      return true;
    } catch (java.io.IOException e) {
      return false;
    }
  }

  private void removeOwnNetwork() {
    if (savedId >= 0)
      try {
        wifi.removeNetwork(savedId);
      } catch (RuntimeException ignored) {
      }
    savedId = -1;
    savedSsid = "";
    lease = "";
  }

  private void releaseWake(String id) {
    if (!wakeOwner.equals(id)) return;
    if (pairingWake.isHeld()) pairingWake.release();
    wakeOwner = "";
  }

  synchronized void cameraStarted() {
    releaseWake(wakeOwner);
  }

  synchronized void disconnected() {
    releaseWake(wakeOwner);
    if (!current.isEmpty()) lastReleased = current;
    current = "";
    removeOwnNetwork();
  }

  synchronized void close() {
    disconnected();
    worker.shutdownNow();
  }
}
