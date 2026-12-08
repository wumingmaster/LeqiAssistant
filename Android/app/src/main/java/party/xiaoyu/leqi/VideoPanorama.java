package party.xiaoyu.leqi;

import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import java.io.ByteArrayOutputStream;
import java.util.*;
import org.opencv.android.OpenCVLoader;
import org.opencv.android.Utils;
import org.opencv.calib3d.Calib3d;
import org.opencv.core.*;
import org.opencv.features2d.*;
import org.opencv.imgproc.Imgproc;

/** Video registration using ORB, RANSAC and feathered projective blending. */
final class VideoPanorama {
  interface Progress {
    void update(String text);
  }

  static final class Result {
    final byte[] jpeg;
    final int frames, width, height;
    final double coverage;
    final long firstMs, lastMs, durationMs;

    Result(byte[] j, int n, int w, int h, long first, long last, long duration) {
      jpeg = j;
      frames = n;
      width = w;
      height = h;
      firstMs = first;
      lastMs = last;
      durationMs = duration;
      coverage = (last - first) / (double) duration;
    }

    String timeSummary() {
      return String.format(
          Locale.CHINA,
          " · %.1f–%.1f 秒（共 %.1f 秒）",
          firstMs / 1000.,
          lastMs / 1000.,
          durationMs / 1000.);
    }
  }

  static final class Frame implements AutoCloseable {
    Mat image, gray, descriptors;
    MatOfKeyPoint keys;

    Frame(Bitmap bmp, ORB orb) {
      image = new Mat();
      Utils.bitmapToMat(bmp, image);
      gray = new Mat();
      Imgproc.cvtColor(image, gray, Imgproc.COLOR_RGBA2GRAY);
      keys = new MatOfKeyPoint();
      descriptors = new Mat();
      Mat mask = new Mat();
      orb.detectAndCompute(gray, mask, keys, descriptors);
      mask.release();
    }

    public void close() {
      image.release();
      gray.release();
      descriptors.release();
      keys.release();
    }
  }

  static final class Anchor {
    long time;
    double x, y;
    Mat transform;

    Anchor(long t, Mat h) {
      time = t;
      transform = h;
    }
  }

  static Result make(Context context, Uri uri, boolean correctRotation, Progress progress)
      throws Exception {
    if (!OpenCVLoader.initLocal()) throw new Exception("无法加载全景算法");
    MediaMetadataRetriever retriever = new MediaMetadataRetriever();
    ArrayList<Anchor> anchors = new ArrayList<>();
    Frame reference = null;
    ORB orb = ORB.create(1800);
    DescriptorMatcher matcher = DescriptorMatcher.create(DescriptorMatcher.BRUTEFORCE_HAMMING);
    try {
      retriever.setDataSource(context, uri);
      long duration =
          Long.parseLong(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
      if (duration < 500) throw new Exception("视频太短，无法生成全景");
      int
          vw =
              Integer.parseInt(
                  retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)),
          vh =
              Integer.parseInt(
                  retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
      String rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
      if ("90".equals(rot) || "270".equals(rot)) {
        int q = vw;
        vw = vh;
        vh = q;
      }
      boolean rotate = correctRotation && (rot == null || rot.equals("0"));
      if (rotate) {
        int q = vw;
        vw = vh;
        vh = q;
      }
      android.util.Log.i("LeqiSweep", "rotate=" + rotate + " metadata=" + rot);
      int smallW = 640, smallH = Math.max(2, (int) Math.round(640.0 * vh / vw));
      if (smallH > 960) {
        smallW = Math.max(2, (int) Math.round(960.0 * vw / vh));
        smallH = 960;
      }
      try {
        Result result = RotationPanorama.make(retriever, duration, vw, vh, rotate, progress);
        android.util.Log.i(
            "LeqiSweep",
            "rotation panorama: "
                + result.frames
                + " frames, "
                + result.width
                + "x"
                + result.height);
        return result;
      } catch (IllegalArgumentException e) {
        android.util.Log.i("LeqiSweep", "rotation fit unavailable: " + e.getMessage());
        progress.update("正在使用备用配准方式…");
      }
      int samples = (int) Math.max(2, Math.min(240, Math.ceil(duration * 0.006)));
      long firstTime = 0, lastTime = 0;
      int skipped = 0;
      for (int i = 0; i < samples; i++) {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        long ms = (long) ((i + 0.35) * duration / samples);
        Bitmap b = frame(retriever, ms, smallW, smallH, rotate);
        if (b == null) continue;
        Frame next = new Frame(b, orb);
        b.recycle();
        if (reference == null) {
          if (next.descriptors.rows() < 30) {
            next.close();
            continue;
          }
          reference = next;
          anchors.add(new Anchor(ms, Mat.eye(3, 3, CvType.CV_64F)));
          firstTime = lastTime = ms;
          continue;
        }
        Mat rel = align(next, reference, matcher);
        if (rel == null) {
          next.close();
          skipped++;
          continue;
        }
        Point center = project(rel, new Point(next.gray.cols() / 2.0, next.gray.rows() / 2.0));
        double dx = center.x - next.gray.cols() / 2.0, dy = center.y - next.gray.rows() / 2.0;
        if (i % 15 == 0) android.util.Log.i("LeqiSweep", "delta=" + dx + "," + dy);
        if (Math.abs(dx) < next.gray.cols() * 0.09
            || Math.abs(dx) > next.gray.cols() * 0.68
            || Math.abs(dy) > next.gray.rows() * 0.3) {
          rel.release();
          next.close();
          continue;
        }
        Mat nextH = new Mat(), empty = new Mat();
        Core.gemm(anchors.get(anchors.size() - 1).transform, rel, 1, empty, 0, nextH);
        empty.release();
        rel.release();
        Anchor last = anchors.get(anchors.size() - 1);
        Anchor selected = new Anchor(ms, nextH);
        selected.x = last.x + dx;
        selected.y = last.y + dy;
        anchors.add(selected);
        reference.close();
        reference = next;
        lastTime = ms;
        if (anchors.size() >= 24) break;
        if (i % 8 == 0) progress.update("正在分析视频：" + (i * 60 / samples) + "%");
      }
      if (anchors.size() < 2) throw new Exception("未找到足够重叠的清晰画面，请使用缓慢横扫的视频");
      progress.update("正在对齐和合成 " + anchors.size() + " 帧…");
      int baseW = reference.gray.cols(), baseH = reference.gray.rows();
      double minX = Double.POSITIVE_INFINITY,
          maxX = Double.NEGATIVE_INFINITY,
          top = Double.NEGATIVE_INFINITY,
          bottom = Double.POSITIVE_INFINITY;
      for (Anchor a : anchors) {
        Point[] corners = {
          project(a.transform, new Point(0, 0)),
          project(a.transform, new Point(baseW, 0)),
          project(a.transform, new Point(baseW, baseH)),
          project(a.transform, new Point(0, baseH))
        };
        double l = Double.POSITIVE_INFINITY,
            r = Double.NEGATIVE_INFINITY,
            t = Double.POSITIVE_INFINITY,
            d = Double.NEGATIVE_INFINITY;
        for (Point p : corners) {
          l = Math.min(l, p.x);
          r = Math.max(r, p.x);
          t = Math.min(t, p.y);
          d = Math.max(d, p.y);
        }
        minX = Math.min(minX, l);
        maxX = Math.max(maxX, r);
        top = Math.max(top, t);
        bottom = Math.min(bottom, d);
      }
      boolean useStrips =
          !Double.isFinite(minX)
              || !Double.isFinite(bottom - top)
              || bottom - top < baseH * .65
              || maxX - minX > baseW * 4;
      if (useStrips) {
        minX = 0;
        maxX = baseW;
        top = 0;
        bottom = baseH;
        for (Anchor a : anchors) {
          a.transform.release();
          a.transform = Mat.eye(3, 3, CvType.CV_64F);
          a.transform.put(0, 2, a.x);
          a.transform.put(1, 2, a.y);
          minX = Math.min(minX, a.x);
          maxX = Math.max(maxX, a.x + baseW);
          top = Math.max(top, a.y);
          bottom = Math.min(bottom, a.y + baseH);
        }
      }
      if (!Double.isFinite(minX)
          || maxX - minX < baseW * 1.05
          || bottom - top < baseH * .25
          || maxX - minX > baseW * 10) throw new Exception("视频运动不适合拼接，请保持水平并缓慢横扫");
      double scale = Math.min(2.0, Math.sqrt(6000000.0 / ((maxX - minX) * (bottom - top))));
      int outW = (int) Math.ceil((maxX - minX) * scale),
          outH = (int) Math.ceil((bottom - top) * scale);
      if (outW < 2 || outH < 2) throw new Exception("全景范围无效");
      if (useStrips) {
        // The camera has panned too far for a single flat perspective projection.
        // Keep detail from one exposure per pixel, switching along a low-error seam.
        ArrayList<Anchor> ordered = new ArrayList<>(anchors);
        ordered.sort(Comparator.comparingDouble(a -> a.x));
        StripPanorama pano = new StripPanorama(outW, outH);
        double previous = Double.NEGATIVE_INFINITY;
        int used = 0;
        for (int i = 0; i < ordered.size(); i++) {
          Anchor a = ordered.get(i);
          if (i != ordered.size() - 1 && a.x - previous < baseW * .32) continue;
          int w = (int) Math.round(baseW * scale), h = (int) Math.round(baseH * scale);
          Bitmap source = frame(retriever, a.time, w, h, rotate);
          if (source == null) throw new Exception("视频读取中断");
          try {
            pano.append(
                source,
                (int) Math.round((a.x - minX) * scale),
                (int) Math.round((a.y - top) * scale));
          } finally {
            source.recycle();
          }
          previous = a.x;
          used++;
          progress.update("正在拼接第 " + used + " 帧");
        }
        return new Result(pano.jpeg(), used, outW, outH, firstTime, lastTime, duration);
      }
      Mat accum = Mat.zeros(outH, outW, CvType.CV_32FC3),
          weights = Mat.zeros(outH, outW, CvType.CV_32FC1);
      int rw = (int) Math.round(baseW * scale), rh = (int) Math.round(baseH * scale);
      Mat baseWeight = feather(rw, rh);
      try {
        for (int i = 0; i < anchors.size(); i++) {
          Anchor a = anchors.get(i);
          Bitmap b = frame(retriever, a.time, rw, rh, rotate);
          if (b == null) throw new Exception("视频读取中断");
          Mat rgba = new Mat(), rgb = new Mat();
          Utils.bitmapToMat(b, rgba);
          b.recycle();
          Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB);
          rgba.release();
          rgb.convertTo(rgb, CvType.CV_32FC3);
          if (rgb.cols() != rw || rgb.rows() != rh) Imgproc.resize(rgb, rgb, new Size(rw, rh));
          Mat adjust = Mat.eye(3, 3, CvType.CV_64F);
          adjust.put(0, 0, scale);
          adjust.put(1, 1, scale);
          adjust.put(0, 2, -minX * scale);
          adjust.put(1, 2, -top * scale);
          Mat inverse = Mat.eye(3, 3, CvType.CV_64F);
          inverse.put(0, 0, 1 / scale);
          inverse.put(1, 1, 1 / scale);
          Mat temp = new Mat(), transform = new Mat(), empty = new Mat();
          Core.gemm(adjust, a.transform, 1, empty, 0, temp);
          Core.gemm(temp, inverse, 1, empty, 0, transform);
          adjust.release();
          inverse.release();
          temp.release();
          empty.release();
          Mat warped = new Mat(), weight = new Mat(), weight3 = new Mat(), weighted = new Mat();
          Imgproc.warpPerspective(
              rgb,
              warped,
              transform,
              new Size(outW, outH),
              Imgproc.INTER_LINEAR,
              Core.BORDER_CONSTANT,
              Scalar.all(0));
          Imgproc.warpPerspective(
              baseWeight,
              weight,
              transform,
              new Size(outW, outH),
              Imgproc.INTER_LINEAR,
              Core.BORDER_CONSTANT,
              Scalar.all(0));
          Imgproc.cvtColor(weight, weight3, Imgproc.COLOR_GRAY2RGB);
          Core.multiply(warped, weight3, weighted);
          Core.add(accum, weighted, accum);
          Core.add(weights, weight, weights);
          rgb.release();
          transform.release();
          warped.release();
          weight.release();
          weight3.release();
          weighted.release();
          progress.update("正在合成 " + (i + 1) + " / " + anchors.size());
        }
        Core.max(weights, new Scalar(0.0001), weights);
        Mat weight3 = new Mat(), result = new Mat(), rgba = new Mat();
        Imgproc.cvtColor(weights, weight3, Imgproc.COLOR_GRAY2RGB);
        Core.divide(accum, weight3, result);
        result.convertTo(result, CvType.CV_8UC3);
        Imgproc.cvtColor(result, rgba, Imgproc.COLOR_RGB2RGBA);
        Bitmap output = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
        Utils.matToBitmap(rgba, output);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (!output.compress(Bitmap.CompressFormat.JPEG, 94, out)) throw new Exception("无法保存全景");
        output.recycle();
        weight3.release();
        result.release();
        rgba.release();
        return new Result(
            out.toByteArray(), anchors.size(), outW, outH, firstTime, lastTime, duration);
      } finally {
        baseWeight.release();
        accum.release();
        weights.release();
      }
    } finally {
      if (reference != null) reference.close();
      for (Anchor a : anchors) a.transform.release();
      retriever.release();
      orb.clear();
      matcher.clear();
    }
  }

  static Bitmap frame(MediaMetadataRetriever reader, long ms, int w, int h, boolean rotate) {
    Bitmap b =
        reader.getScaledFrameAtTime(
            ms * 1000, MediaMetadataRetriever.OPTION_CLOSEST, rotate ? h : w, rotate ? w : h);
    if (b == null || !rotate) return b;
    return rotateFrame(b);
  }

  static Bitmap rotateFrame(Bitmap b) {
    android.graphics.Matrix transform = new android.graphics.Matrix();
    transform.setRotate(-90);
    Bitmap upright = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), transform, true);
    b.recycle();
    return upright;
  }

  private static Mat feather(int w, int h) {
    float[] p = new float[w * h];
    for (int y = 0; y < h; y++)
      for (int x = 0; x < w; x++) {
        float fx = Math.min(1f, Math.min(x + 1, w - x) / (float) Math.max(1, w / 5)),
            fy = Math.min(1f, Math.min(y + 1, h - y) / (float) Math.max(1, h / 8));
        p[y * w + x] = Math.max(.001f, fx * fy);
      }
    Mat m = new Mat(h, w, CvType.CV_32FC1);
    m.put(0, 0, p);
    return m;
  }

  private static Point project(Mat h, Point p) {
    double[] m = new double[9];
    h.get(0, 0, m);
    double d = m[6] * p.x + m[7] * p.y + m[8];
    return new Point((m[0] * p.x + m[1] * p.y + m[2]) / d, (m[3] * p.x + m[4] * p.y + m[5]) / d);
  }

  private static Mat align(Frame next, Frame prev, DescriptorMatcher matcher) {
    if (next.descriptors.empty() || prev.descriptors.empty()) return null;
    List<MatOfDMatch> pairs = new ArrayList<>();
    try {
      matcher.knnMatch(next.descriptors, prev.descriptors, pairs, 2);
      KeyPoint[] a = next.keys.toArray(), b = prev.keys.toArray();
      List<Point> source = new ArrayList<>(), target = new ArrayList<>();
      for (MatOfDMatch pair : pairs) {
        DMatch[] x = pair.toArray();
        if (x.length == 2 && x[0].distance < .72 * x[1].distance) {
          source.add(a[x[0].queryIdx].pt);
          target.add(b[x[0].trainIdx].pt);
        }
      }
      if (source.size() < 18) return null;
      MatOfPoint2f src = new MatOfPoint2f(), dst = new MatOfPoint2f();
      src.fromList(source);
      dst.fromList(target);
      Mat mask = new Mat();
      Mat h = Calib3d.findHomography(src, dst, Calib3d.RANSAC, 3.0, mask, 2000, .995);
      int inliers = Core.countNonZero(mask);
      src.release();
      dst.release();
      mask.release();
      if (h.empty() || inliers < 15 || inliers < source.size() * .4) {
        h.release();
        return null;
      }
      return h;
    } catch (Exception e) {
      return null;
    } finally {
      for (MatOfDMatch x : pairs) x.release();
    }
  }
}
