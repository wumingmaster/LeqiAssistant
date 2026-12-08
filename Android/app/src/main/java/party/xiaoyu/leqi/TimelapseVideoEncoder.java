package party.xiaoyu.leqi;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import java.io.File;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Incrementally turns each received glasses JPEG into an H.264 timelapse frame. */
final class TimelapseVideoEncoder implements AutoCloseable {
  private static final String MIME = "video/avc";
  private final File file;
  private final boolean watermark;
  private MediaCodec codec;
  private MediaMuxer muxer;
  private int track = -1, width, height;
  private boolean muxerStarted, finished;
  private long frames;

  TimelapseVideoEncoder(File file, boolean watermark) {
    this.file = file;
    this.watermark = watermark;
  }

  long frameCount() {
    return frames;
  }

  void append(byte[] jpeg) throws Exception {
    BitmapFactory.Options bounds = new BitmapFactory.Options();
    bounds.inJustDecodeBounds = true;
    BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, bounds);
    if (bounds.outWidth < 2 || bounds.outHeight < 2) throw new IllegalArgumentException("照片无法解码");
    if (codec == null) {
      int sample = 1;
      while (Math.max(bounds.outWidth / sample, bounds.outHeight / sample) > 1280) sample *= 2;
      BitmapFactory.Options o = new BitmapFactory.Options();
      o.inSampleSize = sample;
      Bitmap first = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, o);
      if (first == null) throw new IllegalArgumentException("照片无法解码");
      width = first.getWidth() & ~1;
      height = first.getHeight() & ~1;
      if (width < 2 || height < 2) {
        first.recycle();
        throw new IllegalArgumentException("照片尺寸无效");
      }
      start();
      encode(first);
      first.recycle();
      return;
    }
    Bitmap bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
    if (bitmap == null) throw new IllegalArgumentException("照片无法解码");
    Bitmap scaled = Bitmap.createScaledBitmap(bitmap, width, height, true);
    if (scaled != bitmap) bitmap.recycle();
    encode(scaled);
    scaled.recycle();
  }

  private void start() throws Exception {
    MediaFormat format = MediaFormat.createVideoFormat(MIME, width, height);
    format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfoCompat.flexibleYuv420());
    format.setInteger(MediaFormat.KEY_BIT_RATE, Math.max(1500000, width * height * 3));
    format.setInteger(MediaFormat.KEY_FRAME_RATE, 24);
    format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
    codec = MediaCodec.createEncoderByType(MIME);
    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
    codec.start();
    muxer = new MediaMuxer(file.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
  }

  private void encode(Bitmap source) throws Exception {
    Bitmap frame = source;
    if (source.getWidth() != width || source.getHeight() != height) {
      frame = Bitmap.createScaledBitmap(source, width, height, true);
    }
    if (watermark) {
      Bitmap stamped = frame.copy(Bitmap.Config.ARGB_8888, true);
      if (stamped != frame) frame.recycle();
      frame = stamped;
      Canvas c = new Canvas(frame);
      float size = Math.max(18, Math.min(width, height) * .045f);
      Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
      p.setColor(Color.WHITE);
      p.setTextSize(size);
      p.setShadowLayer(size * .12f, 0, -size * .06f, 0x99000000);
      c.drawText("Rokid Glasses 2", size * .06f, height - size * .06f - size * .8f, p);
      p.setTextSize(size * .59f);
      c.drawText(
          new SimpleDateFormat("yyyy.MM.dd HH:mm", Locale.US).format(new Date()),
          size * .06f,
          height - size * .06f,
          p);
    }
    int input = codec.dequeueInputBuffer(10000);
    if (input < 0) {
      frame.recycle();
      throw new IllegalStateException("视频编码器等待超时");
    }
    android.media.Image image = codec.getInputImage(input);
    if (image == null) {
      frame.recycle();
      throw new IllegalStateException("视频编码器不支持 YUV 输入");
    }
    try {
      writeYuv(frame, image);
    } finally {
      image.close();
      frame.recycle();
    }
    codec.queueInputBuffer(input, 0, width * height * 3 / 2, frames * 1000000L / 24, 0);
    frames++;
    drain(false);
  }

  private void writeYuv(Bitmap b, android.media.Image image) {
    android.media.Image.Plane[] p = image.getPlanes();
    ByteBuffer y = p[0].getBuffer(), u = p[1].getBuffer(), v = p[2].getBuffer();
    int[] row = {p[0].getRowStride(), p[1].getRowStride(), p[2].getRowStride()},
        pixel = {p[0].getPixelStride(), p[1].getPixelStride(), p[2].getPixelStride()};
    int[] colors = new int[width * height];
    b.getPixels(colors, 0, width, 0, 0, width, height);
    for (int yy = 0; yy < height; yy++)
      for (int x = 0; x < width; x++) {
        int rgb = colors[yy * width + x],
            r = (rgb >> 16) & 255,
            g = (rgb >> 8) & 255,
            bl = rgb & 255;
        int yi = yy * row[0] + x * pixel[0];
        y.put(
            yi, (byte) Math.max(0, Math.min(255, ((66 * r + 129 * g + 25 * bl + 128) >> 8) + 16)));
        if ((yy & 1) == 0 && (x & 1) == 0) {
          int ui = (yy / 2) * row[1] + (x / 2) * pixel[1],
              vi = (yy / 2) * row[2] + (x / 2) * pixel[2];
          u.put(
              ui,
              (byte) Math.max(0, Math.min(255, ((-38 * r - 74 * g + 112 * bl + 128) >> 8) + 128)));
          v.put(
              vi,
              (byte) Math.max(0, Math.min(255, ((112 * r - 94 * g - 18 * bl + 128) >> 8) + 128)));
        }
      }
  }

  private void drain(boolean eos) throws Exception {
    MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    for (; ; ) {
      int out = codec.dequeueOutputBuffer(info, eos ? 10000 : 0);
      if (out == MediaCodec.INFO_TRY_AGAIN_LATER) {
        if (!eos) return;
        continue;
      }
      if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
        if (muxerStarted) throw new IllegalStateException("编码格式重复变化");
        track = muxer.addTrack(codec.getOutputFormat());
        muxer.start();
        muxerStarted = true;
        continue;
      }
      if (out < 0) continue;
      ByteBuffer data = codec.getOutputBuffer(out);
      if (data != null
          && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
          && info.size > 0) {
        if (!muxerStarted) throw new IllegalStateException("视频编码器未初始化");
        data.position(info.offset);
        data.limit(info.offset + info.size);
        muxer.writeSampleData(track, data, info);
      }
      codec.releaseOutputBuffer(out, false);
      if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return;
    }
  }

  void finish() throws Exception {
    if (finished) return;
    if (codec == null || frames == 0) throw new IllegalStateException("没有拍到可用画面");
    int input = codec.dequeueInputBuffer(10000);
    if (input < 0) throw new IllegalStateException("视频编码器等待超时");
    codec.queueInputBuffer(
        input, 0, 0, frames * 1000000L / 24, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
    drain(true);
    finished = true;
  }

  @Override
  public void close() {
    try {
      if (codec != null) {
        codec.stop();
        codec.release();
      }
    } catch (Exception ignored) {
    }
    try {
      if (muxer != null) {
        if (muxerStarted) muxer.stop();
        muxer.release();
      }
    } catch (Exception ignored) {
    }
  }

  private static final class MediaCodecInfoCompat {
    static int flexibleYuv420() {
      return MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible;
    }
  }
}
