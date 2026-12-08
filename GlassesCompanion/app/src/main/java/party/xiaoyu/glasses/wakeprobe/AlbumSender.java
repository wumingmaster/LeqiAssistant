package party.xiaoyu.glasses.wakeprobe;

import android.Manifest;
import android.app.Activity;
import android.content.*;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.util.Base64;
import java.io.*;
import java.net.*;
import java.util.*;
import org.json.JSONObject;
import party.xiaoyu.leqi.media.AlbumWire;

final class AlbumSender {
  private final Activity activity;
  private final NativePhotoParallelTransfer.Reply reply;
  private Socket active;
  private String current = "";

  AlbumSender(Activity activity, NativePhotoParallelTransfer.Reply reply) {
    this.activity = activity;
    this.reply = reply;
  }

  synchronized void start(String request) {
    String[] fields = request.split(":", -1);
    if (fields.length != 7
        || !fields[6].matches("[01]")
        || !fields[1].matches("[a-f0-9]{32}")
        || !NativePhotoParallelTransfer.privateAddress(fields[2])
        || !fields[3].matches("[0-9]{1,5}")
        || !fields[4].matches("[A-Za-z0-9_-]{43}")
        || !fields[5].matches("[0-9]{13}")) return;
    String session = fields[1];
    int port = Integer.parseInt(fields[3]);
    long age = System.currentTimeMillis() - Long.parseLong(fields[5]);
    if (port < 1 || port > 65535 || age < -5000 || age > 60000 || session.equals(current)) return;
    if (activity.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
        != PackageManager.PERMISSION_GRANTED) {
      activity.requestPermissions(new String[] {Manifest.permission.READ_EXTERNAL_STORAGE}, 145);
      reply.send("MEDIA_ALBUM_ERROR:" + session + ":permission");
      return;
    }
    boolean original = fields[6].equals("1") && Build.VERSION.SDK_INT >= 29;
    if (original
        && activity.checkSelfPermission(Manifest.permission.ACCESS_MEDIA_LOCATION)
            != PackageManager.PERMISSION_GRANTED) {
      activity.requestPermissions(new String[] {Manifest.permission.ACCESS_MEDIA_LOCATION}, 147);
      reply.send("MEDIA_ALBUM_ERROR:" + session + ":location");
      return;
    }
    close();
    current = session;
    Socket socket = new Socket();
    active = socket;
    new Thread(
            () -> {
              try (Socket owned = socket) {
                owned.connect(new InetSocketAddress(fields[2], port), 8000);
                owned.setSoTimeout(120000);
                AlbumWire wire =
                    new AlbumWire(
                        owned,
                        Base64.decode(
                            fields[4], Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING),
                        session,
                        true);
                wire.message(new JSONObject().put("type", "hello"));
                int skipped = sendLibrary(wire, false, original) + sendLibrary(wire, true, false);
                wire.message(new JSONObject().put("type", "done").put("unavailable", skipped));
              } catch (Exception e) {
                synchronized (this) {
                  if (socket == active) reply.send("MEDIA_ALBUM_ERROR:" + session + ":interrupted");
                }
              } finally {
                synchronized (this) {
                  if (socket == active) active = null;
                }
              }
            },
            "leqi-album-sender")
        .start();
  }

  private int sendLibrary(AlbumWire wire, boolean video, boolean original) throws Exception {
    Uri table =
        video
            ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
    String[] columns = {"_id", "_display_name", "_size", "mime_type", "datetaken"};
    boolean generations = Build.VERSION.SDK_INT >= 30;
    if (generations)
      columns =
          new String[] {
            "_id",
            "_display_name",
            "_size",
            "mime_type",
            "datetaken",
            "generation_modified",
            "volume_name"
          };
    Map<String, String> databases = new HashMap<>();
    android.content.SharedPreferences cache = activity.getSharedPreferences("album-index", 0);
    String filter = "_size>0";
    if (Build.VERSION.SDK_INT >= 29) filter += " AND is_pending=0";
    if (Build.VERSION.SDK_INT >= 30) filter += " AND is_trashed=0";
    int unavailable = 0;
    try (Cursor c = activity.getContentResolver().query(table, columns, filter, null, "_id ASC")) {
      if (c == null) throw new IOException();
      while (c.moveToNext()) {
        Uri uri = ContentUris.withAppendedId(table, c.getLong(0));
        long size = c.getLong(2);
        String row = table.getLastPathSegment() + ":" + video + ":" + c.getLong(0);
        String stamp = "";
        if (generations) {
          String volume = c.getString(6);
          if (!databases.containsKey(volume))
            databases.put(volume, MediaStore.getVersion(activity, volume));
          row = volume + ":" + row;
          stamp = databases.get(volume) + ":" + c.getLong(5) + ":" + size + ":";
        }

        String standard;
        String digest;
        try {
          standard = fileDigest(uri, cache, row, stamp);
          if (original) {
            uri = MediaStore.setRequireOriginal(uri);
            digest = fileDigest(uri, cache, row + ":original", stamp);
          } else digest = standard;
        } catch (FileNotFoundException | SecurityException e) {
          unavailable++;
          continue;
        }
        wire.message(
            new JSONObject()
                .put("type", "file")
                .put("name", c.getString(1))
                .put("size", size)
                .put("mime", c.getString(3))
                .put("taken", c.getLong(4))
                .put("standard", standard)
                .put("hash", digest));
        long offset = wire.message().getLong("offset");
        if (offset == -1) continue;
        if (offset < 0 || offset > size) throw new IOException();
        try (android.os.ParcelFileDescriptor fd =
            activity.getContentResolver().openFileDescriptor(uri, "r")) {
          if (fd == null) throw new FileNotFoundException();
          try (FileInputStream in = new FileInputStream(fd.getFileDescriptor())) {
            in.getChannel().position(offset);
            byte[] buf = new byte[AlbumWire.CHUNK];
            long left = size - offset;
            while (left > 0) {
              int n = in.read(buf, 0, (int) Math.min(left, buf.length));
              if (n < 1) throw new EOFException();
              wire.send(buf, n);
              left -= n;
            }
          }
        }
        if (!wire.message().getBoolean("saved")) {
          cache.edit().remove(row).remove(row + ":original").apply();
          throw new IOException();
        }
      }
    }
    return unavailable;
  }

  private String fileDigest(Uri uri, SharedPreferences cache, String row, String stamp)
      throws Exception {
    String entry = cache.getString(row, "");
    if (!stamp.isEmpty() && entry.startsWith(stamp) && entry.length() == stamp.length() + 64)
      return entry.substring(stamp.length());
    try (InputStream in = activity.getContentResolver().openInputStream(uri)) {
      if (in == null) throw new FileNotFoundException();
      String hash = AlbumWire.digest(in);
      if (!stamp.isEmpty()) cache.edit().putString(row, stamp + hash).apply();
      return hash;
    }
  }

  synchronized void close() {
    if (active != null)
      try {
        active.close();
      } catch (IOException ignored) {
      }
    active = null;
    current = "";
  }
}
