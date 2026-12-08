package party.xiaoyu.leqi;

import android.content.*;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import java.io.*;
import java.security.MessageDigest;

final class MediaFiles {
  static String digest(byte[] data) {
    try {
      return hex(MessageDigest.getInstance("SHA-256").digest(data));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  static String digest(InputStream in) throws Exception {
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    byte[] chunk = new byte[65536];
    int n;
    while ((n = in.read(chunk)) != -1) digest.update(chunk, 0, n);
    return hex(digest.digest());
  }

  private static String hex(byte[] bytes) {
    StringBuilder text = new StringBuilder();
    for (byte b : bytes)
      text.append(Character.forDigit((b & 255) >> 4, 16)).append(Character.forDigit(b & 15, 16));
    return text.toString();
  }

  static Uri save(Context c, InputStream source, String name, String mime) throws IOException {
    boolean video = mime.startsWith("video");
    ContentValues v = new ContentValues();
    v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
    v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
    if (Build.VERSION.SDK_INT >= 29) {
      v.put(MediaStore.MediaColumns.RELATIVE_PATH, (video ? "Movies" : "Pictures") + "/乐奇助手");
      v.put(MediaStore.MediaColumns.IS_PENDING, 1);
    }
    ContentResolver resolver = c.getContentResolver();
    Uri uri =
        resolver.insert(
            video
                ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                : MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            v);
    if (uri == null) throw new IOException("相册没有创建文件");
    try {
      try (OutputStream out = resolver.openOutputStream(uri)) {
        if (out == null) throw new IOException("无法写入相册");
        byte[] buf = new byte[65536];
        int n;
        while ((n = source.read(buf)) != -1) out.write(buf, 0, n);
      }
      if (Build.VERSION.SDK_INT >= 29) {
        v.clear();
        v.put(MediaStore.MediaColumns.IS_PENDING, 0);
        if (resolver.update(uri, v, null, null) != 1) throw new IOException("相册没有确认保存");
      }
      return uri;
    } catch (Exception e) {
      resolver.delete(uri, null, null);
      throw new IOException("保存相册失败", e);
    }
  }

  static void open(Context c, Uri uri, String mime, boolean share) {
    Intent i =
        share
            ? new Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
            : new Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime);
    i.setClipData(ClipData.newRawUri("乐奇助手", uri));
    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
    try {
      c.startActivity(share ? Intent.createChooser(i, "分享") : i);
    } catch (ActivityNotFoundException e) {
      android.widget.Toast.makeText(c, "没有可打开此文件的应用", 0).show();
    }
  }
}
