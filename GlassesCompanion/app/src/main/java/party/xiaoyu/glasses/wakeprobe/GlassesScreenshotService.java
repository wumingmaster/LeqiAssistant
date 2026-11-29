package party.xiaoyu.glasses.wakeprobe;

import android.accessibilityservice.AccessibilityService;
import android.graphics.Bitmap;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.LinkedHashMap;

public final class GlassesScreenshotService extends AccessibilityService {
    static final String COMMAND = "PHOTO_SCREENSHOT:";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static GlassesScreenshotService connected;
    private static String activeId;
    private static final LinkedHashMap<String, String> completed = new LinkedHashMap<>();

    @Override protected void onServiceConnected() {
        connected = this;
        try {
            MainActivity.ensureProcessBridge(this);
            Log.i("LeqiScreenshot", "Screenshot authorization service ready");
        } catch (RuntimeException | LinkageError error) {
            Log.w("LeqiScreenshot", "Could not open phone channel", error);
        }
    }

    @Override public void onDestroy() {
        if (connected == this) connected = null;
        super.onDestroy();
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) { }
    @Override public void onInterrupt() { }

    static void receive(String message) {
        MAIN.post(() -> start(message));
    }

    private static void start(String message) {
        String[] fields = message.split(":", -1);
        if (fields.length != 7 || !fields[1].matches("[a-f0-9]{32}")) return;
        String id = fields[1];
        String prior = completed.get(id);
        if (prior != null) { MainActivity.sendProcessReply(prior); return; }
        if (id.equals(activeId)) { MainActivity.sendProcessReply("PARALLEL_PHOTO_ACCEPTED:" + id); return; }
        if (activeId != null) { fail(id, "busy"); return; }
        if (Build.VERSION.SDK_INT < 30) { fail(id, "unsupported"); return; }
        if (connected == null) { fail(id, "screenshot_permission"); return; }

        String host = fields[2], token = fields[4];
        if (!NativePhotoParallelTransfer.privateAddress(host) || !fields[3].matches("[0-9]{1,5}")
                || !token.matches("[a-f0-9]{32}") || !fields[5].matches("[A-Za-z0-9_-]{43}")
                || !fields[6].matches("[0-9]{10,13}")) { fail(id, "fields"); return; }
        int port = Integer.parseInt(fields[3]);
        long age = System.currentTimeMillis() - Long.parseLong(fields[6]);
        if (port < 1 || port > 65535 || age > 15000 || age < -3000) { fail(id, "fields"); return; }
        byte[] key = Base64.decode(fields[5], Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        if (key.length != 32) { fail(id, "fields"); return; }

        activeId = id;
        MAIN.postDelayed(() -> {
            if (id.equals(activeId)) fail(id, "capture");
        }, 9000);
        MainActivity.sendProcessReply("PARALLEL_PHOTO_ACCEPTED:" + id);
        long start = android.os.SystemClock.elapsedRealtime();
        try {
            connected.takeScreenshot(Display.DEFAULT_DISPLAY, command -> new Thread(command, "leqi-screenshot").start(),
                    new TakeScreenshotCallback() {
                @Override public void onSuccess(ScreenshotResult result) {
                    try (HardwareBuffer buffer = result.getHardwareBuffer()) {
                        Bitmap hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.getColorSpace());
                        if (hardwareBitmap == null) throw new IllegalStateException("empty bitmap");
                        try {
                            Bitmap bitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false);
                            if (bitmap == null) throw new IllegalStateException("copy failed");
                            try {
                                ByteArrayOutputStream png = new ByteArrayOutputStream();
                                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, png)) {
                                    throw new IllegalStateException("PNG encode failed");
                                }
                                byte[] image = png.toByteArray();
                                NativePhotoParallelTransfer.sendEncryptedPart(host, port, token, key, id, image, 0, 0, image.length);
                                Log.i("LeqiScreenshot", "Screenshot sent size=" + bitmap.getWidth() + "x"
                                        + bitmap.getHeight() + " elapsedMs=" + (android.os.SystemClock.elapsedRealtime() - start));
                                finish(id, "PARALLEL_PHOTO_SENT:" + id);
                            } finally { bitmap.recycle(); }
                        } finally { hardwareBitmap.recycle(); }
                    } catch (Exception error) {
                        Log.w("LeqiScreenshot", "Screenshot encode or transfer failed: " + error.getClass().getSimpleName());
                        fail(id, "transfer");
                    } finally { Arrays.fill(key, (byte) 0); }
                }

                @Override public void onFailure(int errorCode) {
                    Arrays.fill(key, (byte) 0);
                    Log.i("LeqiScreenshot", "System screenshot error=" + errorCode);
                    fail(id, errorCode == ERROR_TAKE_SCREENSHOT_SECURE_WINDOW ? "secure_window" : "capture");
                }
            });
        } catch (RuntimeException error) {
            Arrays.fill(key, (byte) 0);
            fail(id, "capture");
        }
    }

    private static void fail(String id, String reason) {
        finish(id, "PARALLEL_PHOTO_ERROR:" + id + ":" + reason);
    }

    private static void finish(String id, String response) {
        MAIN.post(() -> {
            if (completed.containsKey(id)) return;
            if (id.equals(activeId)) activeId = null;
            completed.put(id, response);
            if (completed.size() > 32) completed.remove(completed.keySet().iterator().next());
            MainActivity.sendProcessReply(response);
        });
    }
}
