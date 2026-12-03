package party.xiaoyu.glasses.wakeprobe;

import android.content.Context;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;
import android.util.Range;
import android.util.Size;

import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** One encrypted stream to the phone that requested preview through CXR. */
final class GlassesCameraPreview {
    static final String START = "CAMERA_LIVE_START:";
    static final String SHUTTER = "CAMERA_LIVE_SHUTTER:";
    static final String STOP = "CAMERA_LIVE_STOP:";
    private static final String TAG = "LeqiCameraPreview";
    private static final long FRAME_INTERVAL_MS = 125;
    private static final int MAX_JPEG_BYTES = 1_048_548;

    static final class Request {
        final String id, host;
        final int port;
        final byte[] key;

        private Request(String id, String host, int port, byte[] key) {
            this.id = id;
            this.host = host;
            this.port = port;
            this.key = key;
        }

        static Request parse(String command) {
            String[] parts = command.split(":", -1);
            if (parts.length != 6 || !parts[1].matches("[a-f0-9]{32}")
                    || !NativePhotoParallelTransfer.privateAddress(parts[2])
                    || !parts[3].matches("[0-9]{1,5}") || !parts[4].matches("[a-zA-Z0-9_-]{43}")
                    || !parts[5].matches("[0-9]{13}")) return null;
            int port = Integer.parseInt(parts[3]);
            long age = System.currentTimeMillis() - Long.parseLong(parts[5]);
            if (port < 1 || port > 65535 || age < -3000 || age > 30000) return null;
            byte[] key = Base64.decode(parts[4], Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
            return key.length == 32 ? new Request(parts[1], parts[2], port, key) : null;
        }
    }

    interface Ended { void accept(GlassesCameraPreview preview, String reason); }

    interface PhotoResult { void send(String session, int shot, String result); }

    final String id;
    private final Context context;
    private final PhotoResult photoResult;
    private final CameraManager manager;
    private final Request request;
    private final Ended ended;
    private final HandlerThread thread = new HandlerThread("leqi-camera-preview");
    private final Socket socket = new Socket();
    private final AtomicBoolean stopped = new AtomicBoolean();
    private final SecureRandom random = new SecureRandom();
    private final Runnable frameDeadline = () -> captureFailed("camera");
    private Handler worker;
    private DataOutputStream output;
    private SecretKeySpec key;
    private byte[] authenticatedData;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private ImageReader reader;
    private CaptureRequest capture;
    private Range<Integer> previewFps;
    private long lastPreviewAt, firstSensorFrameAt;
    private boolean exposureSettled;
    private boolean firstFrame = true;
    // Only the camera worker touches session, reader and shutter state.
    private Size previewSize, photoSize;
    private int orientation, lastShot;
    private String lastShotResult;
    private boolean takingPhoto;

    GlassesCameraPreview(Context context, Request request, PhotoResult photoResult, Ended ended) {
        this.context = context.getApplicationContext();
        this.photoResult = photoResult;
        manager = context.getSystemService(CameraManager.class);
        id = request.id;
        this.request = request;
        this.ended = ended;
    }

    void start() {
        thread.start();
        worker = new Handler(thread.getLooper());
        worker.post(() -> {
            if (stopped.get()) return;
            try {
                socket.setTcpNoDelay(true);
                socket.connect(new InetSocketAddress(request.host, request.port), 4000);
                output = new DataOutputStream(socket.getOutputStream());
            } catch (IOException error) {
                stop("network");
                return;
            }
            if (stopped.get()) return;
            key = new SecretKeySpec(request.key, "AES");
            Arrays.fill(request.key, (byte) 0);
            authenticatedData = ("camera:" + id).getBytes(StandardCharsets.US_ASCII);
            openCamera();
        });
    }

    private void openCamera() {
        if (manager == null) { stop("unsupported"); return; }
        try {
            String selected = null;
            CameraCharacteristics characteristics = null;
            for (String candidate : manager.getCameraIdList()) {
                CameraCharacteristics info = manager.getCameraCharacteristics(candidate);
                if (selected == null) { selected = candidate; characteristics = info; }
                if (Integer.valueOf(CameraCharacteristics.LENS_FACING_BACK)
                        .equals(info.get(CameraCharacteristics.LENS_FACING))) {
                    selected = candidate;
                    characteristics = info;
                    break;
                }
            }
            if (selected == null) { stop("unsupported"); return; }
            StreamConfigurationMap config = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size[] sizes = config == null ? null : config.getOutputSizes(ImageFormat.JPEG);
            if (sizes == null || sizes.length == 0) { stop("unsupported"); return; }
            photoSize = Collections.max(Arrays.asList(sizes), (a, b) -> Long.compare(
                    (long) a.getWidth() * a.getHeight(), (long) b.getWidth() * b.getHeight()));
            previewSize = selectPreviewSize(sizes, photoSize);
            Range<Integer>[] fpsRanges = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
            if (fpsRanges != null) {
                for (Range<Integer> range : fpsRanges) {
                    if (range.getUpper() == 15 && (previewFps == null || range.getLower() < previewFps.getLower())) {
                        previewFps = range;
                    }
                }
            }
            Integer sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);
            orientation = sensorOrientation == null ? 0 : sensorOrientation;
            armFrameDeadline();
            manager.openCamera(selected, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice opened) {
                    if (stopped.get() || !worker.post(() -> {
                        if (stopped.get()) { opened.close(); return; }
                        camera = opened;
                        configure(previewSize);
                    })) opened.close();
                }

                @Override public void onDisconnected(CameraDevice opened) {
                    opened.close();
                    stop("camera");
                }

                @Override public void onError(CameraDevice opened, int code) {
                    opened.close();
                    stop(code == ERROR_CAMERA_IN_USE || code == ERROR_MAX_CAMERAS_IN_USE ? "busy" : "camera");
                }
            }, new Handler(Looper.getMainLooper()));
        } catch (SecurityException error) {
            stop("permission");
        } catch (CameraAccessException error) {
            stop(error.getReason() == CameraAccessException.CAMERA_IN_USE ||
                    error.getReason() == CameraAccessException.MAX_CAMERAS_IN_USE ? "busy" : "camera");
        } catch (RuntimeException error) {
            Log.w(TAG, "Camera setup failed: " + error.getClass().getSimpleName());
            stop("camera");
        }
    }

    private static Size selectPreviewSize(Size[] sizes, Size photo) {
        Size best = null, smallest = sizes[0];
        double photoRatio = (double) photo.getWidth() / photo.getHeight();
        double bestDifference = Double.POSITIVE_INFINITY;
        for (Size size : sizes) {
            int area = size.getWidth() * size.getHeight();
            if (area < smallest.getWidth() * smallest.getHeight()) smallest = size;
            if (area > 640 * 480) continue;
            double difference = Math.abs((double) size.getWidth() / size.getHeight() - photoRatio);
            if (best == null || difference < bestDifference || (difference == bestDifference
                    && area > best.getWidth() * best.getHeight())) {
                best = size;
                bestDifference = difference;
            }
        }
        return best == null ? smallest : best;
    }

    void takePhoto(int shot) {
        worker.post(() -> {
            if (stopped.get() || shot < lastShot) return;
            if (shot == lastShot) {
                if (lastShotResult != null) photoResult.send(id, shot, lastShotResult);
                return;
            }
            if (lastShot > 0 && lastShotResult == null) {
                photoResult.send(id, shot, "busy");
                return;
            }
            lastShot = shot;
            if (firstFrame || session == null) {
                lastShotResult = "busy";
                photoResult.send(id, shot, lastShotResult);
                return;
            }
            // Finish the in-flight preview exposure before replacing its output surface.
            lastShotResult = null;
        });
    }

    private void closeSession() {
        worker.removeCallbacks(frameDeadline);
        if (session != null) { session.close(); session = null; }
        if (reader != null) { reader.close(); reader = null; }
    }

    private void configure(Size size) {
        if (stopped.get()) return;
        try {
            closeSession();
            armFrameDeadline();
            ImageReader target = ImageReader.newInstance(size.getWidth(), size.getHeight(), ImageFormat.JPEG, 2);
            reader = target;
            target.setOnImageAvailableListener(this::sendFrame, worker);
            int template = takingPhoto ? CameraDevice.TEMPLATE_STILL_CAPTURE : CameraDevice.TEMPLATE_PREVIEW;
            CaptureRequest.Builder request = camera.createCaptureRequest(template);
            lastPreviewAt = 0;
            firstSensorFrameAt = 0;
            exposureSettled = false;
            if (!takingPhoto && previewFps != null) request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, previewFps);
            request.addTarget(reader.getSurface());
            request.set(CaptureRequest.JPEG_QUALITY, (byte) (takingPhoto ? 95 : 60));
            request.set(CaptureRequest.JPEG_ORIENTATION, orientation);
            capture = request.build();
            camera.createCaptureSession(Collections.singletonList(reader.getSurface()),
                    new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession configured) {
                    if (stopped.get() || reader != target) { configured.close(); return; }
                    session = configured;
                    requestFrame();
                }

                @Override public void onConfigureFailed(CameraCaptureSession configured) {
                    configured.close();
                    if (reader == target) captureFailed("unsupported");
                }
            }, worker);
        } catch (CameraAccessException | RuntimeException error) {
            captureFailed("camera");
        }
    }

    private void captureFailed(String reason) {
        if (stopped.get()) return;
        if (takingPhoto) finishPhoto(reason);
        else stop(reason);
    }

    private void finishPhoto(String result) {
        takingPhoto = false;
        lastShotResult = result;
        photoResult.send(id, lastShot, result);
        configure(previewSize);
    }

    private final CameraCaptureSession.CaptureCallback captureCallback = new CameraCaptureSession.CaptureCallback() {
        @Override public void onCaptureCompleted(CameraCaptureSession completed, CaptureRequest request, TotalCaptureResult result) {
            if (completed != session || takingPhoto || exposureSettled) return;
            Integer state = result.get(CaptureResult.CONTROL_AE_STATE);
            exposureSettled = state != null && (state == CaptureResult.CONTROL_AE_STATE_CONVERGED
                    || state == CaptureResult.CONTROL_AE_STATE_LOCKED);
        }

        @Override public void onCaptureFailed(CameraCaptureSession failed, CaptureRequest request, CaptureFailure failure) {
            if (failed == session) captureFailed("camera");
        }
    };

    private void requestFrame() {
        if (stopped.get()) return;
        try {
            if (takingPhoto) session.capture(capture, captureCallback, worker);
            else session.setRepeatingRequest(capture, captureCallback, worker);
        } catch (CameraAccessException | RuntimeException error) {
            captureFailed("camera");
        }
    }

    private void sendFrame(ImageReader source) {
        if (stopped.get() || source != reader) return;
        if (takingPhoto) {
            String result;
            try (Image image = source.acquireNextImage()) {
                if (image == null) return;
                long photoID = ViewfinderPhotoStore.save(context, image.getPlanes()[0].getBuffer());
                result = "saved:" + photoID;
            } catch (SecurityException error) {
                result = "permission";
            } catch (IOException | RuntimeException error) {
                result = "storage";
            }
            finishPhoto(result);
            return;
        }
        try (Image image = source.acquireLatestImage()) {
            if (image == null) return;
            long now = SystemClock.elapsedRealtime();
            if (firstSensorFrameAt == 0) firstSensorFrameAt = now;
            // Some cameras omit AE state. Still show their viewfinder after a bounded warm-up.
            if (!exposureSettled && now - firstSensorFrameAt < 1800) return;
            if (now - lastPreviewAt < FRAME_INTERVAL_MS) return;
            lastPreviewAt = now;
            ByteBuffer plane = image.getPlanes()[0].getBuffer();
            if (plane.remaining() > MAX_JPEG_BYTES) { stop("unsupported"); return; }
            byte[] jpeg = new byte[plane.remaining()];
            plane.get(jpeg);
            byte[] nonce = new byte[12];
            random.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, nonce));
            cipher.updateAAD(authenticatedData);
            byte[] encrypted = cipher.doFinal(jpeg);
            output.writeInt(nonce.length + encrypted.length);
            output.write(nonce);
            output.write(encrypted);
            output.flush();
            if (firstFrame) {
                firstFrame = false;
                Log.i(TAG, "First preview frame " + image.getWidth() + "x" + image.getHeight());
            }
        } catch (IOException error) {
            stop("network");
            return;
        } catch (Exception error) {
            Log.w(TAG, "Frame encoding failed: " + error.getClass().getSimpleName());
            stop("camera");
            return;
        }
        if (lastShot > 0 && lastShotResult == null) {
            takingPhoto = true;
            configure(photoSize);
        } else {
            armFrameDeadline();
        }
    }

    private void armFrameDeadline() {
        worker.removeCallbacks(frameDeadline);
        worker.postDelayed(frameDeadline, takingPhoto ? 10000 : 6000);
    }

    void stop(String reason) {
        if (!stopped.compareAndSet(false, true)) return;
        try { socket.close(); } catch (IOException ignored) { }
        worker.post(() -> {
            worker.removeCallbacksAndMessages(null);
            closeSession();
            if (camera != null) camera.close();
            Arrays.fill(request.key, (byte) 0);
            key = null;
            thread.quitSafely();
        });
        ended.accept(this, reason);
    }
}
