package party.xiaoyu.leqi;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.*;
import party.xiaoyu.leqi.media.ViewfinderRoute;

/** Proves the glasses can reach this phone before asking the requested transfer to start. */
final class ViewfinderLink {
  enum Operation { CAMERA, ALBUM }

  interface Host {
    boolean send(String command);

    void status(String message);

    void startTransfer(Operation operation);

    void hotspotVerified(boolean verified);

    void connecting(boolean active);
  }

  private final LocalViewfinderNetwork network;
  private final Host host;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final ExecutorService io = Executors.newSingleThreadExecutor();
  private volatile int generation;
  private boolean pending;
  private Operation operation;
  private String lease;
  private String joining;
  private String progress;

  void state(String message) {
    if (joining == null) return;
    String prefix = ViewfinderRoute.STATE + joining + ":";
    if (!message.startsWith(prefix)) return;
    progress = message.substring(prefix.length());
    if ("received".equals(progress)) host.status("眼镜正在搜索手机热点…");
    if ("associated".equals(progress)) host.status("眼镜已连上热点，正在确认数据连接…");
  }

  private String failureMessage() {
    String reason;
    if ("wifi_off".equals(progress)) reason = "眼镜未能打开 Wi-Fi。";
    else if ("rejected".equals(progress)) reason = "眼镜系统未接受热点设置。";
    else if ("associated".equals(progress)) reason = "眼镜已连上热点，手机未收到连接确认。";
    else if ("received".equals(progress)) reason = "眼镜已收到热点信息，未能完成连接。";
    else reason = "手机未收到眼镜的热点连接确认，请检查 Rokid AI 的蓝牙连接。";
    return reason + "可到「设备」页复制热点密码，手动连接后重试。";
  }

  ViewfinderLink(LocalViewfinderNetwork network, Host host) {
    this.network = network;
    this.host = host;
  }

  private void setPending(boolean active) {
    pending = active;
    host.connecting(active);
  }

  boolean pendingFor(Operation request) {
    return pending && operation == request;
  }

  void start(Operation request) {
    if (pending) {
      if (operation != request) host.status("正在连接，请稍后再试");
      return;
    }
    operation = request;
    setPending(true);
    int run = ++generation;
    host.status("正在检查眼镜和手机的网络…");
    probe(run, null, false);
  }

  private void probe(int run, LocalViewfinderNetwork.Credentials hotspot, boolean monitor) {
    String id = UUID.randomUUID().toString().replace("-", "");
    if (hotspot != null) {
      joining = id;
      progress = null;
      lease = id;
    }
    io.execute(
        () -> {
          boolean reachable = false;
          try {
            String address = waitForAddress(run, hotspot != null);
            try (ServerSocket server = new ServerSocket(0, 2, InetAddress.getByName(address))) {
              server.setSoTimeout(650);
              android.util.Log.i(
                  "RokidViewfinder",
                  hotspot == null ? "checking existing route" : "checking hotspot route");
              String endpoint = id + ":" + address + ":" + server.getLocalPort();
              String command =
                  hotspot == null
                      ? ViewfinderRoute.CHECK + endpoint
                      : ViewfinderRoute.JOIN
                          + endpoint
                          + ":"
                          + (hotspot.sae ? "sae" : "psk")
                          + ":"
                          + ViewfinderRoute.encode(hotspot.ssid)
                          + ":"
                          + ViewfinderRoute.encode(hotspot.password);
              long end = SystemClock.elapsedRealtime() + (hotspot == null ? 3200 : 50000), next = 0;
              while (run == generation && SystemClock.elapsedRealtime() < end) {
                if (SystemClock.elapsedRealtime() >= next) {
                  host.send(command);
                  next = SystemClock.elapsedRealtime() + 1400;
                }
                try (Socket peer = server.accept()) {
                  peer.setSoTimeout(650);
                  byte[] reply = new byte[32];
                  new DataInputStream(peer.getInputStream()).readFully(reply);
                  if (id.equals(new String(reply, StandardCharsets.US_ASCII))) {
                    reachable = true;
                    break;
                  }
                } catch (SocketTimeoutException | EOFException ignored) {
                }
              }
            }
          } catch (IOException | RuntimeException failure) {
            android.util.Log.i(
                "RokidViewfinder",
                (hotspot == null ? "existing" : "hotspot")
                    + " route: "
                    + failure.getClass().getSimpleName());
          }
          final boolean success = reachable;
          main.post(
              () -> {
                if (run != generation) return;
                if (network.credentials() != null) host.hotspotVerified(success);
                if (monitor) return;
                if (success) {
                  setPending(false);
                  joining = null;
                  host.startTransfer(operation);
                } else if (hotspot == null) {
                  host.status("正在准备手机直连热点…");
                  network.startForPreview(
                      (credentials, error) -> {
                        if (run != generation) return;
                        if (credentials == null) {
                          setPending(false);
                          host.status(error);
                          return;
                        }
                        host.status("正在通过蓝牙让眼镜加入手机热点…");
                        probe(run, credentials, false);
                      });
                } else {
                  // Keep the phone hotspot available for manual connection.
                  String message = failureMessage();
                  cancel();
                  host.status(message);
                }
              });
        });
  }

  private String waitForAddress(int run, boolean hotspot) throws IOException {
    long deadline = SystemClock.elapsedRealtime() + (hotspot ? 6500 : 0);
    while (run == generation) {
      try {
        return network.address();
      } catch (IllegalStateException e) {
        if (SystemClock.elapsedRealtime() >= deadline) throw e;
        SystemClock.sleep(150);
      }
    }
    throw new IOException("已取消连接");
  }

  void refreshHotspot() {
    if (!pending && network.credentials() != null) probe(generation, null, true);
  }

  void cancel() {
    generation++;
    setPending(false);
    network.cancelPreviewRequest();
    if (joining != null) releaseNetwork();
  }

  void releaseNetwork() {
    if (joining != null) {
      generation++;
      setPending(false);
    }
    if (lease != null) host.send(ViewfinderRoute.RELEASE + lease);
    lease = null;
    joining = null;
  }

  void close() {
    cancel();
    releaseNetwork();
    io.shutdownNow();
  }
}
