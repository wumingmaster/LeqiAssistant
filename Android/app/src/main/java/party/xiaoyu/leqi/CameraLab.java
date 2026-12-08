package party.xiaoyu.leqi;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.media.*;
import android.net.Uri;
import android.os.Bundle;
import android.widget.*;
import androidx.media3.common.*;
import androidx.media3.common.audio.SonicAudioProcessor;
import androidx.media3.effect.SpeedChangeEffect;
import androidx.media3.transformer.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import org.opencv.android.OpenCVLoader;
import org.opencv.android.Utils;
import org.opencv.core.Mat;
import org.opencv.imgproc.Imgproc;

public final class CameraLab extends Activity {
  static final String[] MODES = {"夜景降噪", "星轨合成", "水平 360° 全景", "从视频生成慢镜头"};
  private int mode;
  private TextView message;
  private ImageView preview;
  private VideoView video;
  private Button choose, save, share, cancel;
  private ProgressBar progress;
  private PanoramaBand band;
  private Future<?> processing;
  private int sequence;
  private final ArrayList<Uri> sources = new ArrayList<>();
  private final ExecutorService worker = Executors.newSingleThreadExecutor();
  private Transformer transformer;
  private File output;
  private Uri saved;
  private boolean closed;

  static native void compose(long[] input, int mode, long output);

  @Override
  public void onCreate(Bundle state) {
    super.onCreate(state);
    mode = getIntent().getIntExtra("mode", 0);
    LinearLayout box = new LinearLayout(this);
    box.setOrientation(1);
    box.setPadding(24, 36, 24, 20);
    ScrollView scroll = new ScrollView(this);
    scroll.addView(box);
    setContentView(scroll);
    TextView title = new TextView(this);
    title.setTextSize(24);
    title.setText(MODES[mode]);
    box.addView(title);
    message = new TextView(this);
    message.setText(
        mode == 3
            ? "选择 60 或 120 fps 的原视频"
            : mode == 2 ? "从同一位置拍一圈，最后一张对准第一张。" : "选择同机位拍摄的 2–16 张照片");
    box.addView(message);
    choose = button(box, mode == 3 ? "选择视频" : "选择照片", this::pick);
    progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
    progress.setVisibility(android.view.View.GONE);
    box.addView(progress);
    cancel = button(box, "取消处理", this::cancelProcessing);
    cancel.setVisibility(android.view.View.GONE);
    if (mode == 2) {
      band = new PanoramaBand(this);
      band.setVisibility(android.view.View.GONE);
      box.addView(
          band,
          new LinearLayout.LayoutParams(
              -1, (int) (240 * getResources().getDisplayMetrics().density)));
    }
    preview = new ImageView(this);
    preview.setAdjustViewBounds(true);
    box.addView(preview);
    video = new VideoView(this);
    video.setVisibility(android.view.View.GONE);
    box.addView(video, new LinearLayout.LayoutParams(-1, 520));
    save = button(box, "保存到相册", () -> save(false));
    share = button(box, "分享成片", () -> save(true));
    actions(false);
  }

  private Button button(LinearLayout box, String text, Runnable action) {
    Button b = new Button(this);
    b.setText(text);
    box.addView(b);
    b.setOnClickListener(v -> action.run());
    return b;
  }

  private void actions(boolean on) {
    save.setEnabled(on);
    share.setEnabled(on);
  }

  private void pick() {
    Intent i =
        new Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(mode == 3 ? "video/*" : "image/*");
    i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, mode != 3);
    startActivityForResult(i, 14);
  }

  @Override
  protected void onActivityResult(int r, int code, Intent data) {
    super.onActivityResult(r, code, data);
    if (r != 14 || code != RESULT_OK || data == null) return;
    sources.clear();
    ClipData clip = data.getClipData();
    if (clip != null) {
      for (int i = 0; i < clip.getItemCount(); i++) sources.add(clip.getItemAt(i).getUri());
    } else if (data.getData() != null) sources.add(data.getData());
    if (mode == 2 && sources.size() != 13) {
      message.setText("请选择 13 张照片，包括最后一张闭合照片");
      return;
    }
    if (mode != 3 && (sources.size() < 2 || sources.size() > 16)) {
      message.setText("请选择 2–16 张照片");
      return;
    }
    if (sources.isEmpty()) return;
    if (mode == 2) checkOrder();
    else process();
  }

  private void checkOrder() {
    String[] labels = new String[sources.size()];
    for (int i = 0; i < labels.length; i++) {
      String label = sources.get(i).getLastPathSegment();
      try (android.database.Cursor c =
          getContentResolver()
              .query(
                  sources.get(i),
                  new String[] {android.provider.OpenableColumns.DISPLAY_NAME},
                  null,
                  null,
                  null)) {
        if (c != null && c.moveToFirst()) label = c.getString(0);
      }
      labels[i] = (i + 1) + "  " + label;
    }
    new AlertDialog.Builder(this)
        .setTitle("检查顺序 · 点照片向前移一位")
        .setItems(
            labels,
            (d, i) -> {
              if (i > 0) Collections.swap(sources, i, i - 1);
              checkOrder();
            })
        .setPositiveButton("开始合成", (d, b) -> process())
        .setNegativeButton("取消", null)
        .show();
  }

  private void processingControls(boolean busy) {
    progress.setVisibility(busy ? android.view.View.VISIBLE : android.view.View.GONE);
    cancel.setVisibility(busy ? android.view.View.VISIBLE : android.view.View.GONE);
    choose.setEnabled(!busy);
  }

  private void cancelProcessing() {
    sequence++;
    if (processing != null) processing.cancel(true);
    if (transformer != null) {
      transformer.cancel();
      transformer = null;
    }
    if (output != null) output.delete();
    output = null;
    processingControls(false);
    actions(false);
    message.setText("已取消");
  }

  private void process() {
    int run = ++sequence;
    processingControls(true);
    progress.setProgress(0);
    progress.setIndeterminate(mode == 3);
    if (band != null) band.clear();

    actions(false);
    choose.setEnabled(false);
    saved = null;
    video.stopPlayback();
    if (output != null) output.delete();
    preview.setImageDrawable(null);
    video.setVisibility(android.view.View.GONE);
    message.setText("正在处理…");
    try {
      output = File.createTempFile("leqi-lab-", mode == 3 ? ".mp4" : ".jpg", getCacheDir());
      if (mode == 3) {
        startSlow(sources.get(0));
        return;
      }
    } catch (Exception e) {
      error(e);
      return;
    }
    ArrayList<Uri> input = new ArrayList<>(sources);
    File file = output;
    processing =
        worker.submit(
            () -> {
              ArrayList<Mat> frames = new ArrayList<>();
              Mat result = null;
              try {
                if (!OpenCVLoader.initLocal()) throw new IOException("无法加载图像处理组件");
                System.loadLibrary("leqi_panorama");
                result = new Mat();
                for (Uri uri : input) {
                  if (Thread.interrupted()) throw new InterruptedException();
                  Bitmap image =
                      ImageDecoder.decodeBitmap(
                          ImageDecoder.createSource(getContentResolver(), uri),
                          (decoder, info, src) -> {
                            decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                            int w = info.getSize().getWidth(), h = info.getSize().getHeight();
                            double scale = Math.min(1, 1280.0 / Math.max(w, h));
                            decoder.setTargetSize(
                                Math.max(1, (int) (w * scale)), Math.max(1, (int) (h * scale)));
                          });
                  Mat rgb = new Mat();
                  frames.add(rgb);
                  Utils.bitmapToMat(image, rgb);
                  image.recycle();
                  Imgproc.cvtColor(rgb, rgb, Imgproc.COLOR_RGBA2RGB);
                  int percent = frames.size() * 70 / input.size();
                  runOnUiThread(
                      () -> {
                        if (sequence == run && !closed) progress.setProgress(percent);
                      });
                }
                long[] ids = new long[frames.size()];
                for (int i = 0; i < ids.length; i++) ids[i] = frames.get(i).getNativeObjAddr();
                compose(ids, mode, result.getNativeObjAddr());
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                Bitmap pic =
                    Bitmap.createBitmap(result.cols(), result.rows(), Bitmap.Config.ARGB_8888);
                Utils.matToBitmap(result, pic);
                try (OutputStream out = new FileOutputStream(file)) {
                  if (!pic.compress(Bitmap.CompressFormat.JPEG, 94, out))
                    throw new IOException("图像编码失败");
                }
                runOnUiThread(
                    () -> {
                      if (!closed && sequence == run) {
                        if (band != null) band.show(pic);
                        else preview.setImageBitmap(pic);
                        complete();
                      } else pic.recycle();
                    });
              } catch (Exception e) {
                runOnUiThread(
                    () -> {
                      if (sequence == run) error(e);
                    });
              } finally {
                for (Mat frame : frames) frame.release();
                if (result != null) result.release();
              }
            });
  }

  private void startSlow(Uri uri) throws Exception {
    MediaExtractor extractor = new MediaExtractor();
    float fps = 0;
    try {
      extractor.setDataSource(this, uri, null);
      for (int i = 0; i < extractor.getTrackCount(); i++) {
        MediaFormat f = extractor.getTrackFormat(i);
        if (!f.getString(MediaFormat.KEY_MIME).startsWith("video/")) continue;
        if (f.containsKey(MediaFormat.KEY_FRAME_RATE))
          fps = f.getInteger(MediaFormat.KEY_FRAME_RATE);
        if (fps <= 0) {
          extractor.selectTrack(i);
          long first = extractor.getSampleTime(), last = first;
          int samples = 0;
          while (samples < 120 && extractor.advance()) {
            last = extractor.getSampleTime();
            samples++;
          }
          if (last > first) fps = 1000000f * samples / (last - first);
        }
        break;
      }
    } finally {
      extractor.release();
    }
    if (fps < 45) throw new IOException("原视频不足 45 fps，请选择高帧率录像");
    int run = sequence;
    float speed = 30f / fps;
    SonicAudioProcessor sound = new SonicAudioProcessor();
    sound.setSpeed(speed);
    Effects effects =
        new Effects(
            Collections.singletonList(sound),
            Collections.singletonList(new SpeedChangeEffect(speed)));
    EditedMediaItem item =
        new EditedMediaItem.Builder(MediaItem.fromUri(uri)).setEffects(effects).build();
    transformer =
        new Transformer.Builder(this)
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .addListener(
                new Transformer.Listener() {
                  @Override
                  public void onCompleted(Composition c, ExportResult r) {
                    if (closed || sequence != run) return;
                    video.setVisibility(android.view.View.VISIBLE);
                    MediaController controller = new MediaController(CameraLab.this);
                    video.setMediaController(controller);
                    video.setVideoPath(output.getPath());
                    video.seekTo(1);
                    complete();
                  }

                  @Override
                  public void onError(Composition c, ExportResult r, ExportException e) {
                    if (sequence == run) error(e);
                  }
                })
            .build();
    transformer.start(item, output.getAbsolutePath());
  }

  private void complete() {
    processingControls(false);
    actions(true);
    message.setText(band == null ? "成片已生成" : "首尾已闭合，可左右拖动查看全景");
  }

  private void error(Exception e) {
    if (!closed) {
      processingControls(false);
      message.setText(e.getMessage() == null ? "处理失败，请重新选择素材" : e.getMessage());
    }
  }

  private void save(boolean send) {
    if (saved != null) {
      if (send) MediaFiles.open(this, saved, mode == 3 ? "video/mp4" : "image/jpeg", true);
      return;
    }
    actions(false);
    choose.setEnabled(false);
    File file = output;
    worker.execute(
        () -> {
          try (InputStream in = new FileInputStream(file)) {
            String mime = mode == 3 ? "video/mp4" : "image/jpeg";
            Uri uri =
                MediaFiles.save(
                    this,
                    in,
                    "乐奇"
                        + MODES[mode]
                        + "-"
                        + System.currentTimeMillis()
                        + (mode == 3 ? ".mp4" : ".jpg"),
                    mime);
            runOnUiThread(
                () -> {
                  if (closed) return;
                  saved = uri;
                  choose.setEnabled(true);
                  actions(true);
                  message.setText("已保存到相册");
                  if (send) MediaFiles.open(this, uri, mime, true);
                });
          } catch (Exception e) {
            runOnUiThread(
                () -> {
                  error(e);
                  actions(true);
                });
          }
        });
  }

  private static final class PanoramaBand extends android.view.View {
    private Bitmap image;
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final android.graphics.RectF dest = new android.graphics.RectF();
    private float offset, lastX;

    PanoramaBand(Activity activity) {
      super(activity);
      setContentDescription("水平 360 度全景预览");
    }

    void clear() {
      image = null;
      setVisibility(GONE);
      offset = 0;
    }

    void show(Bitmap picture) {
      image = picture;
      offset = 0;
      setVisibility(VISIBLE);
      invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
      super.onDraw(canvas);
      if (image == null || getHeight() == 0) return;
      float width = (float) getHeight() * image.getWidth() / image.getHeight();
      float start = offset % width;
      if (start > 0) start -= width;
      for (float left = start; left < getWidth(); left += width) {
        dest.set(left, 0, left + width, getHeight());
        canvas.drawBitmap(image, null, dest, paint);
      }
    }

    @Override
    public boolean onTouchEvent(android.view.MotionEvent event) {
      float x = event.getX();
      switch (event.getActionMasked()) {
        case android.view.MotionEvent.ACTION_DOWN:
          lastX = x;
          getParent().requestDisallowInterceptTouchEvent(true);
          return true;
        case android.view.MotionEvent.ACTION_MOVE:
          offset += x - lastX;
          lastX = x;
          invalidate();
          return true;
        case android.view.MotionEvent.ACTION_UP:
          performClick();
        case android.view.MotionEvent.ACTION_CANCEL:
          getParent().requestDisallowInterceptTouchEvent(false);
          return true;
        default:
          return super.onTouchEvent(event);
      }
    }

    @Override
    public boolean performClick() {
      return super.performClick();
    }
  }

  @Override
  protected void onDestroy() {
    closed = true;
    if (transformer != null) transformer.cancel();
    worker.shutdownNow();
    video.stopPlayback();
    if (output != null) output.delete();
    super.onDestroy();
  }
}
