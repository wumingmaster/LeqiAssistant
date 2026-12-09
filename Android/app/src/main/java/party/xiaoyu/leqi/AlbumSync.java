package party.xiaoyu.leqi;

import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.util.Base64;
import java.io.*;
import java.net.*;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.*;
import org.json.JSONObject;
import party.xiaoyu.leqi.media.AlbumWire;
import party.xiaoyu.leqi.media.MediaSize;

final class AlbumSync {
  interface Host {
    String address() throws Exception;

    boolean send(String command);

    void status(String value);

    void active(boolean active);
  }

  private final Context context;
  private final Host host;
  private final ExecutorService worker = Executors.newSingleThreadExecutor();
  private volatile int generation;
  private ServerSocket listener;
  private Socket connection;
  private volatile String session = "", remoteError = "";
  private boolean running;

  AlbumSync(Context context, Host host) {
    this.context = context;
    this.host = host;
  }

  synchronized void start(boolean original) {
    if (running) {
      host.status("正在同步眼镜相册");
      return;
    }
    running = true;
    host.active(true);
    int run = ++generation;
    host.status("正在扫描眼镜里的照片和视频…");
    worker.execute(() -> sync(run, original));
  }

  synchronized void pause() {
    if (!running) return;
    generation++;
    running = false;
    host.active(false);
    closeSockets();
    host.status("已暂停，相册同步进度已保留");
  }

  synchronized void close() {
    pause();
    worker.shutdownNow();
  }

  synchronized void event(String message) {
    if (!session.isEmpty() && message.startsWith("MEDIA_ALBUM_ERROR:" + session + ":")) {
      remoteError = message.substring(message.lastIndexOf(':') + 1);
      if (!remoteError.equals("interrupted") || connection == null) closeSockets();
    }
  }

  private void closeSockets() {
    try {
      if (listener != null) listener.close();
    } catch (IOException ignored) {
    }
    try {
      if (connection != null) connection.close();
    } catch (IOException ignored) {
    }
  }

  private synchronized void status(int run, String value) {
    if (run == generation) host.status(value);
  }

  private void sync(int run, boolean original) {
    int[] saved = {0, 0};
    try {
      for (int attempt = 0; run == generation; attempt++) {
        try {
          transfer(run, saved, original);
          return;
        } catch (Exception e) {
          if (run != generation) return;
          if ("location".equals(remoteError)) {
            status(run, "请在眼镜授权照片拍摄位置后重试，或关闭保留位置再同步");
            return;
          }
          if ("permission".equals(remoteError)) {
            status(run, "请在眼镜允许访问照片和视频，再重新同步");
            return;
          }
          if (e instanceof StorageException || attempt >= 3) {
            status(
                run,
                "同步暂停，进度已保留。" + (e instanceof StorageException ? e.getMessage() : "请检查眼镜连接后再点同步"));
            return;
          }
          status(run, "连接中断，已保留进度，正在重连…");
          Thread.sleep(1500L * (attempt + 1));
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } finally {
      synchronized (this) {
        if (run == generation) {
          running = false;
          host.active(false);
        }
      }
    }
  }

  private void transfer(int run, int[] saved, boolean original) throws Exception {
    String address = host.address(), sid = UUID.randomUUID().toString().replace("-", "");
    byte[] key = new byte[32];
    new SecureRandom().nextBytes(key);
    try (ServerSocket server = new ServerSocket(0, 2, InetAddress.getByName(address))) {
      synchronized (this) {
        if (run != generation) return;
        session = sid;
        remoteError = "";
        listener = server;
      }
      server.setSoTimeout(12000);
      String cmd =
          AlbumWire.COMMAND
              + sid
              + ":"
              + address
              + ":"
              + server.getLocalPort()
              + ":"
              + Base64.encodeToString(key, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP)
              + ":"
              + System.currentTimeMillis()
              + ":"
              + (original ? 1 : 0);
      if (!host.send(cmd)) throw new IOException();
      try (Socket peer = server.accept()) {
        synchronized (this) {
          if (run != generation) return;
          connection = peer;
        }
        peer.setSoTimeout(180000);
        AlbumWire wire = new AlbumWire(peer, key, sid, false);
        if (!wire.message().getString("type").equals("hello")) throw new IOException();
        int skipped = 0;
        while (run == generation) {
          JSONObject item = wire.message();
          String type = item.getString("type");
          if (type.equals("done")) {
            int unavailable = item.getInt("unavailable");
            status(
                run,
                "同步完成 · 新增照片 "
                    + saved[0]
                    + " 张、视频 "
                    + saved[1]
                    + " 个 · 已同步 "
                    + skipped
                    + " 项"
                    + (unavailable > 0 ? " · " + unavailable + " 项暂不可读" : ""));
            return;
          }
          if (!type.equals("file")) throw new IOException("相册回应异常");
          String hash = item.getString("hash"), mime = item.getString("mime");
          long size = item.getLong("size");
          boolean video = mime.startsWith("video/");
          if (!hash.matches("[0-9a-f]{64}") || size <= 0 || (!video && !mime.startsWith("image/")))
            throw new IOException();
          SharedPreferences receipts = context.getSharedPreferences("photo-receipts", 0);
          String standard = item.optString("standard", hash);
          if (!standard.matches("[0-9a-f]{64}")) throw new IOException("相册摘要异常");
          if (receipts.contains(hash) || receipts.contains(standard)) {
            wire.message(new JSONObject().put("offset", -1));
            skipped++;
            continue;
          }
          File dir = new File(context.getNoBackupFilesDir(), "album-parts");
          if (!dir.isDirectory() && !dir.mkdirs()) throw new StorageException("无法创建暂存目录");
          File part = new File(dir, hash + ".part");
          long offset = part.length();
          try (RandomAccessFile file = new RandomAccessFile(part, "rw")) {
            if (offset > size) {
              file.setLength(0);
              offset = 0;
            }
            if (dir.getUsableSpace() < size - offset) throw new StorageException("手机空间不足");
            wire.message(new JSONObject().put("offset", offset));
            file.seek(offset);
            if (offset > 0) android.util.Log.i("LeqiAlbum", "继续下载，起始字节=" + offset);
            peer.setSoTimeout(12000);
            long next = 0;
            while (offset < size) {
              if (run != generation) return;
              byte[] block = wire.receive();
              if (block.length > size - offset) throw new IOException("媒体大小变化");
              try {
                file.write(block);
              } catch (IOException e) {
                throw new StorageException("暂存文件写入失败");
              }
              offset += block.length;
              if (offset >= next || offset == size) {
                status(
                    run,
                    "同步"
                        + (video ? "视频" : "照片")
                        + " · "
                        + (offset * 100 / size)
                        + "% · "
                        + MediaSize.display(offset)
                        + " / "
                        + MediaSize.display(size));
                next = offset + 1024 * 1024;
              }
            }
            file.getFD().sync();
            peer.setSoTimeout(180000);
          }
          try (InputStream in = new FileInputStream(part)) {
            if (!AlbumWire.digest(in).equals(hash)) {
              part.delete();
              wire.message(new JSONObject().put("saved", false));
              throw new IOException("原件校验失败");
            }
          }
          if (run != generation) return;
          try {
            publish(part, item, hash, mime, video);
            if (!receipts.edit().putBoolean(hash, true).putBoolean(standard, true).commit())
              throw new IOException();
          } catch (Exception e) {
            throw new StorageException("手机相册写入未确认，请检查存储空间和权限");
          }
          part.delete();
          saved[video ? 1 : 0]++;
          wire.message(new JSONObject().put("saved", true));
        }
      }
    } finally {
      synchronized (this) {
        session = "";
        listener = null;
        connection = null;
      }
      Arrays.fill(key, (byte) 0);
    }
  }

  private void publish(File part, JSONObject item, String hash, String mime, boolean video)
      throws Exception {
    String original = item.optString("name", "").replaceAll("[/\\\\\\p{Cntrl}]", "_");
    if (original.length() > 90) original = original.substring(original.length() - 90);
    String name = "乐奇-" + hash.substring(0, 24) + "-" + original;
    Uri table =
        video
            ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
    ContentResolver resolver = context.getContentResolver();
    boolean scoped = Build.VERSION.SDK_INT >= 29;
    String folder = (video ? "Movies" : "Pictures") + "/乐奇助手/";
    Uri lookup = scoped ? MediaStore.setIncludePending(table) : table;
    Uri recover = null;
    try (Cursor c =
        resolver.query(
            lookup,
            scoped ? new String[] {"_id", "is_pending"} : new String[] {"_id"},
            "_display_name=?"
                + (scoped ? " AND relative_path=?" : "")
                + (Build.VERSION.SDK_INT >= 30 ? " AND owner_package_name=?" : ""),
            Build.VERSION.SDK_INT >= 30
                ? new String[] {name, folder, context.getPackageName()}
                : scoped ? new String[] {name, folder} : new String[] {name},
            null)) {
      while (c != null && c.moveToNext()) {
        Uri previous = ContentUris.withAppendedId(table, c.getLong(0));
        if (scoped && c.getInt(1) != 0) {
          recover = previous;
          continue;
        }
        // Recover a file published before the process could commit its receipt.
        try (InputStream in = resolver.openInputStream(previous)) {
          if (in != null && AlbumWire.digest(in).equals(hash)) {
            return;
          }
        }
      }
    }
    ContentValues v = new ContentValues();
    v.put("_display_name", name);
    v.put("mime_type", mime);
    if (item.optLong("taken") > 0) v.put("datetaken", item.getLong("taken"));
    if (scoped) {
      v.put("relative_path", folder);
      v.put("is_pending", 1);
    }
    Uri dest = recover != null ? recover : resolver.insert(table, v);
    if (dest == null) throw new IOException();
    try {
      try (InputStream in = new FileInputStream(part);
          OutputStream out = resolver.openOutputStream(dest, "wt")) {
        if (out == null) throw new IOException();
        byte[] buf = new byte[AlbumWire.CHUNK];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
      }
      if (scoped) {
        ContentValues ready = new ContentValues();
        ready.put("is_pending", 0);
        if (resolver.update(dest, ready, null, null) != 1) throw new IOException();
      }
    } catch (Exception e) {
      resolver.delete(dest, null, null);
      throw e;
    }
  }

  private static final class StorageException extends IOException {
    StorageException(String message) {
      super(message);
    }
  }
}
