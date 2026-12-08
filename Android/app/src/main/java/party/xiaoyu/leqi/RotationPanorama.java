package party.xiaoyu.leqi;

import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import org.opencv.android.Utils;
import org.opencv.core.Mat;
import org.opencv.imgproc.Imgproc;

final class RotationPanorama {
  static {
    System.loadLibrary("leqi_panorama");
  }

  private static native int compose(long[] frames, long output);

  static VideoPanorama.Result make(
      MediaMetadataRetriever reader,
      long duration,
      int width,
      int height,
      boolean rotate,
      VideoPanorama.Progress progress)
      throws IOException, InterruptedException {
    int sampleCount = (int) Math.max(4, Math.min(20, Math.round(duration / 1250.)));
    int timelineCount =
        (int) Math.max(sampleCount, Math.min(240, Math.round(duration / 1000.) + 1));
    double scale = Math.min(1., 1280. / Math.max(width, height));
    int w = Math.max(2, (int) Math.round(width * scale)),
        h = Math.max(2, (int) Math.round(height * scale));
    String count = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT);
    int total = count == null ? 0 : Integer.parseInt(count);
    boolean useIndex = total >= sampleCount && Math.max(width, height) <= 1280;
    ArrayList<Mat> frames = new ArrayList<>(sampleCount);
    Mat rgba = new Mat(), output = new Mat();
    long first = 0, last = 0;
    try {
      for (int i = 0; i < sampleCount; i++) {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        // Choose a subset of the full timeline, including both ends of the sweep.
        long slot = Math.round(i * (timelineCount - 1.) / (sampleCount - 1));
        double fraction = slot / (double) (timelineCount - 1);
        int index = (int) Math.round(fraction * Math.max(0, total - 2));
        long time =
            useIndex
                ? Math.round(duration * index / (double) total)
                : Math.round(fraction * (duration - 1));
        Bitmap b = useIndex ? reader.getFrameAtIndex(index) : null;
        if (b != null && rotate) b = VideoPanorama.rotateFrame(b);
        if (b == null) b = VideoPanorama.frame(reader, time, w, h, rotate);
        if (b == null) throw new IllegalArgumentException("无法解码扫拍帧");
        try {
          Utils.bitmapToMat(b, rgba);
        } finally {
          b.recycle();
        }
        Mat color = new Mat();
        frames.add(color);
        Imgproc.cvtColor(rgba, color, Imgproc.COLOR_RGBA2BGR);
        if (i == 0) first = time;
        last = time;
        progress.update("正在读取扫拍画面 " + (i + 1) + " / " + sampleCount);
      }
      long[] ptrs = new long[frames.size()];
      for (int i = 0; i < ptrs.length; i++) ptrs[i] = frames.get(i).getNativeObjAddr();
      progress.update("正在估计整段相机旋转并对齐接缝…");
      int used = compose(ptrs, output.getNativeObjAddr());
      Imgproc.cvtColor(output, rgba, Imgproc.COLOR_BGR2RGBA);
      Bitmap b = Bitmap.createBitmap(output.cols(), output.rows(), Bitmap.Config.ARGB_8888);
      try {
        Utils.matToBitmap(rgba, b);
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        if (!b.compress(Bitmap.CompressFormat.JPEG, 95, data)) throw new IOException("全景编码失败");
        return new VideoPanorama.Result(
            data.toByteArray(), used, b.getWidth(), b.getHeight(), first, last, duration);
      } finally {
        b.recycle();
      }
    } finally {
      for (Mat f : frames) f.release();
      output.release();
      rgba.release();
    }
  }
}
