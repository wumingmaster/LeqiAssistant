package party.xiaoyu.leqi;

import android.content.Context;
import android.graphics.*;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import java.io.*;
import java.util.*;

final class PanoramaExport {
  static byte[] watermark(byte[] jpeg) {
    Bitmap source = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
    Bitmap image = source.copy(Bitmap.Config.ARGB_8888, true);
    source.recycle();
    float size = Math.max(16, Math.min(image.getWidth(), image.getHeight()) * .038f);
    Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    p.setTypeface(Typeface.DEFAULT_BOLD);
    p.setColor(Color.WHITE);
    p.setTextSize(size);
    p.setShadowLayer(size * .16f, 0, 1, Color.BLACK);
    new Canvas(image).drawText("Rokid Glasses 2", size * .5f, image.getHeight() - size * .5f, p);
    return jpeg(image);
  }

  private static byte[] jpeg(Bitmap image) {
    try {
      ByteArrayOutputStream b = new ByteArrayOutputStream();
      image.compress(Bitmap.CompressFormat.JPEG, 96, b);
      return b.toByteArray();
    } finally {
      image.recycle();
    }
  }

  static VideoPanorama.Result bestFrame(Context c, Uri uri, boolean rotate) throws Exception {
    try (MediaMetadataRetriever reader = new MediaMetadataRetriever()) {
      reader.setDataSource(c, uri);
      long duration =
          Long.parseLong(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION))
              * 1000;
      int
          w =
              Integer.parseInt(
                  reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)),
          h =
              Integer.parseInt(
                  reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
      int angle =
          Integer.parseInt(
              Objects.toString(
                  reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION), "0"));
      if (angle == 90 || angle == 270) {
        int tmp = w;
        w = h;
        h = tmp;
      }
      int tw = Math.max(4, Math.round(192f * w / Math.max(w, h))),
          th = Math.max(4, Math.round(192f * h / Math.max(w, h)));
      long bestTime = -1;
      double best = -1;
      for (int i = 0; i < 12; i++) {
        if (Thread.interrupted()) throw new InterruptedException();
        long t = (long) ((i + .5) * duration / 12);
        Bitmap sm = reader.getScaledFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST, tw, th);
        if (sm == null) continue;
        double sum = 0, sq = 0;
        int n = 0;
        for (int y = 1; y < sm.getHeight() - 1; y += 2)
          for (int x = 1; x < sm.getWidth() - 1; x += 2) {
            int v =
                4 * Color.green(sm.getPixel(x, y))
                    - Color.green(sm.getPixel(x - 1, y))
                    - Color.green(sm.getPixel(x + 1, y))
                    - Color.green(sm.getPixel(x, y - 1))
                    - Color.green(sm.getPixel(x, y + 1));
            sum += v;
            sq += v * v;
            n++;
          }
        sm.recycle();
        double score = sq / Math.max(1, n) - Math.pow(sum / Math.max(1, n), 2);
        if (score > best) {
          best = score;
          bestTime = t;
        }
      }
      if (bestTime < 0) throw new IOException("没有可用画面");
      Bitmap source = reader.getFrameAtTime(bestTime, MediaMetadataRetriever.OPTION_CLOSEST);
      if (source == null) throw new IOException("无法读取原图");
      if (rotate && source.getHeight() > source.getWidth())
        source = VideoPanorama.rotateFrame(source);
      int height = Math.min(source.getHeight(), Math.max(1, source.getWidth() * 9 / 16));
      Bitmap cropped =
          Bitmap.createBitmap(
              source, 0, (source.getHeight() - height) / 2, source.getWidth(), height);
      if (cropped != source) source.recycle();
      int width = cropped.getWidth();
      return new VideoPanorama.Result(
          jpeg(cropped), 1, width, height, bestTime / 1000, bestTime / 1000, duration / 1000);
    }
  }
}
