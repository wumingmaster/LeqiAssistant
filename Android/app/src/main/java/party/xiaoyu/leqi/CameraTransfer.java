package party.xiaoyu.leqi;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.util.Base64;
import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.*;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Encrypted, session-bound receiver for the existing glasses companion protocol. */
final class CameraTransfer {
  interface Host {
    String address() throws Exception;

    boolean send(String command);

    void status(String text);

    void frame(Bitmap bitmap);

    boolean save(byte[] jpeg);

    void cursor(String device, long value);

    boolean saveScreenshot(byte[] png);
  }

  interface ShotCallback {
    void result(long photoId);
  }

  interface PhotoCallback {
    void onPhoto(byte[] jpeg);

    void onError(String message);
  }

  private final Host host;
  private volatile boolean running;
  private ServerSocket previewServer;
  private Socket previewSocket;
  private volatile boolean frameSeen;
  private volatile String id;
  private int shot;
  private volatile boolean receiving;
  private int batchRemaining;
  private volatile String transferId;
  private volatile ServerSocket transferServer;
  private volatile boolean albumEmpty;

  CameraTransfer(Host host) {
    this.host = host;
  }

  private static String randomId() {
    return UUID.randomUUID().toString().replace("-", "");
  }

  private static byte[] decrypt(byte[] key, byte[] nonce, byte[] body, String aad)
      throws Exception {
    Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
    c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
    c.updateAAD(aad.getBytes(StandardCharsets.US_ASCII));
    return c.doFinal(body);
  }

  private static Bitmap orientedPreview(byte[] jpeg) throws IOException {
    Bitmap image = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
    if (image == null) return null;
    int orientation =
        new ExifInterface(new ByteArrayInputStream(jpeg))
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
    Matrix matrix = new Matrix();
    switch (orientation) {
      case ExifInterface.ORIENTATION_FLIP_HORIZONTAL:
        matrix.setScale(-1, 1);
        break;
      case ExifInterface.ORIENTATION_ROTATE_180:
        matrix.setRotate(180);
        break;
      case ExifInterface.ORIENTATION_FLIP_VERTICAL:
        matrix.setScale(1, -1);
        break;
      case ExifInterface.ORIENTATION_TRANSPOSE:
        matrix.setRotate(90);
        matrix.postScale(-1, 1);
        break;
      case ExifInterface.ORIENTATION_ROTATE_90:
        matrix.setRotate(90);
        break;
      case ExifInterface.ORIENTATION_TRANSVERSE:
        matrix.setRotate(-90);
        matrix.postScale(-1, 1);
        break;
      case ExifInterface.ORIENTATION_ROTATE_270:
        matrix.setRotate(-90);
        break;
      default:
        return image;
    }
    Bitmap rotated =
        Bitmap.createBitmap(image, 0, 0, image.getWidth(), image.getHeight(), matrix, true);
    if (rotated != image) image.recycle();
    return rotated;
  }

  synchronized void start() {
    if (running) return;
    waitingShot = -1;
    running = true;
    frameSeen = false;
    final String session = randomId();
    id = session;
    new Thread(() -> receivePreview(session), "leqi-preview").start();
  }

  private boolean active(String session) {
    return running && session.equals(id);
  }

  private void receivePreview(String session) {
    byte[] key = new byte[32];
    new SecureRandom().nextBytes(key);
    try (ServerSocket server = new ServerSocket(0)) {
      String address = host.address();
      synchronized (this) {
        if (!active(session)) return;
        previewServer = server;
      }
      server.setSoTimeout(1800);
      String encoded =
          Base64.encodeToString(key, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
      String command =
          "CAMERA_LIVE_START:"
              + session
              + ":"
              + address
              + ":"
              + server.getLocalPort()
              + ":"
              + encoded
              + ":"
              + System.currentTimeMillis();
      host.status("正在启动眼镜相机，请在眼镜上允许相机权限");
      for (int attempt = 0; attempt < 8 && active(session); attempt++) {
        host.send(command);
        Socket accepted;
        try {
          accepted = server.accept();
        } catch (SocketTimeoutException retry) {
          continue;
        }
        try (Socket socket = accepted) {
          synchronized (this) {
            if (!active(session)) return;
            previewSocket = socket;
          }
          socket.setSoTimeout(8000);
          DataInputStream in = new DataInputStream(socket.getInputStream());
          while (active(session)) {
            int length = in.readInt();
            if (length < 29 || length > 1048576) throw new IOException("取景数据异常");
            byte[] frame = new byte[length];
            in.readFully(frame);
            byte[] jpeg =
                decrypt(
                    key,
                    Arrays.copyOfRange(frame, 0, 12),
                    Arrays.copyOfRange(frame, 12, length),
                    "camera:" + session);
            Bitmap bitmap = orientedPreview(jpeg);
            if (bitmap == null) continue;
            synchronized (this) {
              if (!active(session)) {
                bitmap.recycle();
                return;
              }
              if (!frameSeen) {
                frameSeen = true;
                host.status("正在取景");
              }
              host.frame(bitmap);
            }
          }
        }
        return;
      }
      if (active(session)) throw new IOException("未收到眼镜画面，请让眼镜加入手机直连网络或同一 Wi-Fi");
    } catch (Exception e) {
      if (active(session)) host.status(e.getMessage() == null ? "取景连接失败" : e.getMessage());
    } finally {
      synchronized (this) {
        if (session.equals(id)) {
          running = false;
          previewSocket = null;
          previewServer = null;
        }
      }
      Arrays.fill(key, (byte) 0);
    }
  }

  synchronized void stop() {
    if (!running) return;
    running = false;
    String session = id;
    id = null;
    try {
      if (previewSocket != null) previewSocket.close();
    } catch (IOException ignored) {
    }
    try {
      if (previewServer != null) previewServer.close();
    } catch (IOException ignored) {
    }
    previewSocket = null;
    previewServer = null;
    host.send("CAMERA_LIVE_STOP:" + session);
  }

  boolean isPreviewReady() {
    return running && frameSeen;
  }

  void shutter() {
    if (!running) {
      host.status("请先开启取景");
      return;
    }
    if (busy()) {
      host.status("上一张照片仍在同步");
      return;
    }
    host.send("CAMERA_LIVE_SHUTTER:" + id + ":" + (++shot));
    host.status("正在拍照…");
  }

  private volatile ShotCallback shutterCallback;
  private volatile int waitingShot;
  private final android.os.Handler timer =
      new android.os.Handler(android.os.Looper.getMainLooper());

  boolean busy() {
    return receiving || shutterCallback != null;
  }

  void shutterForTimelapse(ShotCallback callback) {
    if (!isPreviewReady() || busy()) {
      callback.result(0);
      return;
    }
    int requested = ++shot;
    waitingShot = requested;
    shutterCallback = callback;
    if (!host.send("CAMERA_LIVE_SHUTTER:" + id + ":" + requested)) {
      shutterCallback = null;
      callback.result(0);
      return;
    }
    timer.postDelayed(
        () -> {
          if (shutterCallback == callback && waitingShot == requested) {
            shutterCallback = null;
            callback.result(0);
          }
        },
        7000);
  }

  void readOriginal(long photoId, PhotoCallback callback) {
    receive(photoId - 1, photoId, Mode.RECENT, callback);
  }

  void event(String message) {
    String request = transferId;
    if (request != null && message.startsWith("PARALLEL_PHOTO_ERROR:" + request + ":")) {
      String reason = message.substring(message.lastIndexOf(':') + 1);
      failure =
          reason.equals("screenshot_permission")
              ? "请先在眼镜开启乐奇助手截图权限"
              : reason.equals("secure_window")
                  ? "当前画面受系统保护"
                  : reason.equals("permission") ? "请在眼镜上授权照片访问" : "眼镜未能传输图片：" + reason;
      try {
        if (transferServer != null) transferServer.close();
      } catch (IOException ignored) {
      }
      return;
    }
    if (transferId != null && message.equals("PARALLEL_PHOTO_EMPTY:" + transferId)) {
      albumEmpty = true;
      try {
        if (transferServer != null) transferServer.close();
      } catch (Exception ignored) {
      }
      return;
    }
    String sid = id;
    if (sid != null && message.startsWith("CAMERA_LIVE_PHOTO:" + sid + ":")) {
      String[] p = message.split(":");
      if (p.length < 4) return;
      try {
        int response = Integer.parseInt(p[2]);
        long photo = p.length >= 5 && p[3].equals("saved") ? Long.parseLong(p[4]) : 0;
        timer.post(
            () -> {
              if (!sid.equals(id) || response != shot) return;
              if (waitingShot == response) {
                ShotCallback callback = shutterCallback;
                shutterCallback = null;
                if (callback != null) callback.result(photo);
              } else if (photo > 0) {
                host.status("正在同步眼镜原片…");
                receive(photo - 1, photo, Mode.RECENT);
              } else host.status("眼镜快门失败");
            });
      } catch (NumberFormatException ignored) {
      }
    } else if (sid != null && message.startsWith("CAMERA_LIVE_ISSUE:" + sid + ":"))
      host.status("眼镜相机不可用：" + message.substring(message.lastIndexOf(':') + 1));
  }

  enum Mode {
    ALBUM,
    RECENT,
    SCREENSHOT
  }

  private volatile String device = "";
  private volatile String failure;

  synchronized void selectDevice(String name, long cursor) {
    if (!name.equals(device)) {
      device = name;
      albumCursor = cursor;
    }
  }

  boolean isRunning() {
    return running;
  }

  void screenshot() {
    receive(0, 0, Mode.SCREENSHOT);
  }

  void syncAlbum(long after) {
    batchRemaining = 100;
    receive(after, Long.MAX_VALUE, Mode.ALBUM);
  }

  private void receive(long after, long through, Mode mode) {
    receive(after, through, mode, null);
  }

  private synchronized void receive(long after, long through, Mode mode, PhotoCallback callback) {
    if (receiving) {
      if (callback != null) callback.onError("照片传输忙");
      else host.status("上一张照片仍在传输");
      return;
    }
    boolean latest = mode == Mode.RECENT, album = mode == Mode.ALBUM;
    String sourceDevice = device;
    failure = null;
    receiving = true;
    new Thread(
            () -> {
              byte[] k = new byte[32];
              new SecureRandom().nextBytes(k);
              String tid = randomId(), token = randomId();
              transferId = tid;
              albumEmpty = false;
              boolean next = false;
              byte[] received = null;
              String error = null;
              try {
                String ip = host.address();
                try (ServerSocket server = new ServerSocket(0)) {
                  transferServer = server;
                  server.setSoTimeout(30000);
                  String encoded =
                      Base64.encodeToString(
                          k, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
                  String command =
                      latest
                          ? "PHOTO_TIMELAPSE_NEXT"
                          : album ? "PHOTO_ALBUM_NEXT" : "PHOTO_SCREENSHOT";
                  int parts = latest || mode == Mode.SCREENSHOT ? 1 : 4;
                  String cmd =
                      command
                          + ":"
                          + tid
                          + ":"
                          + ip
                          + ":"
                          + server.getLocalPort()
                          + ":"
                          + token
                          + ":"
                          + encoded
                          + ":"
                          + System.currentTimeMillis()
                          + (album || latest ? ":" + after : "")
                          + (latest ? ":" + through : "");
                  if (!host.send(cmd)) throw new IOException("照片同步请求未发出");
                  byte[][] chunks = new byte[parts][];
                  int total = -1;
                  for (int j = 0; j < parts; j++) {
                    try (Socket s = server.accept()) {
                      s.setSoTimeout(15000);
                      InputStream in = s.getInputStream();
                      ByteArrayOutputStream hdr = new ByteArrayOutputStream();
                      int b;
                      while ((b = in.read()) != -1 && b != 10 && hdr.size() < 128) hdr.write(b);
                      String[] f = hdr.toString("US-ASCII").split(":");
                      if (f.length != 3 || !token.equals(f[0])) throw new IOException("照片验证失败");
                      int index = Integer.parseInt(f[1]), n = Integer.parseInt(f[2]);
                      if (index < 0
                          || index >= parts
                          || chunks[index] != null
                          || n < 12
                          || n > 16 * 1024 * 1024 + 8
                          || (total != -1 && n != total)) throw new IOException("照片分片异常");
                      total = n;
                      ByteArrayOutputStream buf = new ByteArrayOutputStream();
                      byte[] block = new byte[65536];
                      int count;
                      while ((count = in.read(block)) != -1) {
                        buf.write(block, 0, count);
                        if (buf.size() > (total + parts - 1) / parts + 28)
                          throw new IOException("照片数据过大");
                      }
                      byte[] encrypted = buf.toByteArray();
                      if (encrypted.length < 28) throw new IOException("照片数据不完整");
                      chunks[index] =
                          decrypt(
                              k,
                              Arrays.copyOfRange(encrypted, 0, 12),
                              Arrays.copyOfRange(encrypted, 12, encrypted.length),
                              tid + ":" + index + ":" + total);
                      int expected =
                          Math.max(
                              0,
                              Math.min(total, (index + 1) * ((total + parts - 1) / parts))
                                  - index * ((total + parts - 1) / parts));
                      if (chunks[index].length != expected) throw new IOException("照片分片长度不符");
                    }
                  }
                  ByteArrayOutputStream out = new ByteArrayOutputStream();
                  for (byte[] chunk : chunks) out.write(chunk);
                  byte[] image = out.toByteArray();
                  long photo = 0;
                  byte[] jpeg = image;
                  if (album || latest) {
                    if (image.length <= 8) throw new IOException("原片为空");
                    photo = ByteBuffer.wrap(image, 0, 8).getLong();
                    if (photo <= after || photo > through) throw new IOException("照片序号无效");
                    jpeg = Arrays.copyOfRange(image, 8, image.length);
                  }
                  BitmapFactory.Options opt = new BitmapFactory.Options();
                  opt.inJustDecodeBounds = true;
                  BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, opt);
                  if (opt.outWidth <= 0 || opt.outHeight <= 0) throw new IOException("照片格式无效");
                  if (callback != null) {
                    received = jpeg;
                  } else {
                    if (!(mode == Mode.SCREENSHOT ? host.saveScreenshot(jpeg) : host.save(jpeg)))
                      throw new IOException("保存手机相册失败");
                    host.status("原片已保存至手机相册（" + opt.outWidth + " × " + opt.outHeight + "）");
                  }
                  if (album && sourceDevice.equals(device)) {
                    albumCursor = photo;
                    host.cursor(sourceDevice, photo);
                    next = --batchRemaining > 0;
                  }
                }
              } catch (Exception e) {
                error =
                    failure != null
                        ? failure
                        : albumEmpty
                            ? "没有更多可同步的照片"
                            : e instanceof SocketTimeoutException
                                ? "未收到照片，请检查眼镜相册权限及直连网络"
                                : e instanceof IOException && e.getMessage() != null
                                    ? e.getMessage()
                                    : "照片同步失败，原片保留在眼镜";
              } finally {
                synchronized (CameraTransfer.this) {
                  transferId = null;
                  transferServer = null;
                  receiving = false;
                }
                Arrays.fill(k, (byte) 0);
              }
              if (error != null) {
                if (callback != null) callback.onError(error);
                else host.status(error);
              } else if (callback != null) {
                callback.onPhoto(received);
              } else if (next && sourceDevice.equals(device))
                receive(albumCursor, Long.MAX_VALUE, Mode.ALBUM);
            },
            "leqi-photo-transfer")
        .start();
  }

  volatile long albumCursor;
}
