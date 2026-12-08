package party.xiaoyu.leqi;

import android.app.*;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import java.io.File;

/** Replays a supplied sweep through the production stitcher and gallery writer. */
public class PanoramaReplay extends Instrumentation {
  @Override
  public void onCreate(Bundle arguments) {
    super.onCreate(arguments);
    start();
  }

  @Override
  public void onStart() {
    Context ctx = getTargetContext();
    Bundle result = new Bundle();
    try {
      File input = new File(ctx.getCacheDir(), "pano-replay.mp4");
      long started = android.os.SystemClock.elapsedRealtime();
      VideoPanorama.Result p = VideoPanorama.make(ctx, Uri.fromFile(input), true, message -> {});
      long stitched = android.os.SystemClock.elapsedRealtime();
      if (!MainActivity.savePanorama(ctx, p.jpeg)) throw new Exception("相册保存失败");
      long saved = android.os.SystemClock.elapsedRealtime();
      result.putLong("read_to_gallery_ms", saved - started);
      result.putLong("gallery_write_ms", saved - stitched);
      result.putString(
          "result", p.frames + " frames, " + p.width + "x" + p.height + ", coverage " + p.coverage);
      finish(Activity.RESULT_OK, result);
    } catch (Exception e) {
      result.putString("error", e.toString());
      finish(Activity.RESULT_CANCELED, result);
    }
  }
}
