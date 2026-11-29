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
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;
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

    final String id;
    private final CameraManager manager;
    private final Request request;
    private final Ended ended;
    private final HandlerThread thread = new HandlerThread("leqi-camera-preview");
    private final Socket socket = new Socket();
    private final AtomicBoolean stopped = new AtomicBoolean();
    private final SecureRandom random = new SecureRandom();
    private final Runnable frameDeadline = () -> stop("camera");
    private Handler worker;
    private DataOutputStream output;
    private SecretKeySpec key;
    private byte[] authenticatedData;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private ImageReader reader;
    private CaptureRequest capture;
    private long requestedAt;
    private boolean firstFrame = true;

    GlassesCameraPreview(Context context, Request request, Ended ended) {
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
            Size size = selectSize(config == null ? null : config.getOutputSizes(ImageFormat.JPEG));
            if (size == null) { stop("unsupported"); return; }
            Integer orientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);
            reader = ImageReader.newInstance(size.getWidth(), size.getHeight(), ImageFormat.JPEG, 2);
            reader.setOnImageAvailableListener(this::sendFrame, worker);
            armFrameDeadline();
            manager.openCamera(selected, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice opened) {
                    if (stopped.get() || !worker.post(() -> {
                        if (stopped.get()) { opened.close(); return; }
                        camera = opened;
                        configure(orientation == null ? 0 : orientation);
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

    private static Size selectSize(Size[] sizes) {
        if (sizes == null) return null;
        Size preferred = null, smallest = null;
        for (Size size : sizes) {
            int area = size.getWidth() * size.getHeight();
            if (smallest == null || area < smallest.getWidth() * smallest.getHeight()) smallest = size;
            if (area <= 640 * 480 && (preferred == null || area > preferred.getWidth() * preferred.getHeight())) {
                preferred = size;
            }
        }
        return preferred == null ? smallest : preferred;
    }

    private void configure(int orientation) {
        try {
            CaptureRequest.Builder request = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            request.addTarget(reader.getSurface());
            request.set(CaptureRequest.JPEG_QUALITY, (byte) 60);
            request.set(CaptureRequest.JPEG_ORIENTATION, orientation);
            capture = request.build();
            camera.createCaptureSession(Collections.singletonList(reader.getSurface()),
                    new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession configured) {
                    if (stopped.get()) { configured.close(); return; }
                    session = configured;
                    requestFrame();
                }

                @Override public void onConfigureFailed(CameraCaptureSession configured) {
                    configured.close();
                    stop("unsupported");
                }
            }, worker);
        } catch (CameraAccessException | RuntimeException error) {
            stop("camera");
        }
    }

    private final CameraCaptureSession.CaptureCallback captureCallback = new CameraCaptureSession.CaptureCallback() {
        @Override public void onCaptureFailed(CameraCaptureSession failed, CaptureRequest request, CaptureFailure failure) {
            stop("camera");
        }
    };

    private void requestFrame() {
        if (stopped.get()) return;
        try {
            requestedAt = SystemClock.elapsedRealtime();
            session.capture(capture, captureCallback, worker);
        } catch (CameraAccessException | RuntimeException error) {
            stop("camera");
        }
    }

    private void sendFrame(ImageReader source) {
        if (stopped.get()) return;
        try (Image image = source.acquireLatestImage()) {
            if (image == null) return;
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
            armFrameDeadline();
            worker.postDelayed(this::requestFrame,
                    Math.max(0, FRAME_INTERVAL_MS - (SystemClock.elapsedRealtime() - requestedAt)));
        } catch (IOException error) {
            stop("network");
        } catch (Exception error) {
            Log.w(TAG, "Frame encoding failed: " + error.getClass().getSimpleName());
            stop("camera");
        }
    }

    private void armFrameDeadline() {
        worker.removeCallbacks(frameDeadline);
        worker.postDelayed(frameDeadline, 6000);
    }

    void stop(String reason) {
        if (!stopped.compareAndSet(false, true)) return;
        try { socket.close(); } catch (IOException ignored) { }
        worker.post(() -> {
            worker.removeCallbacksAndMessages(null);
            if (session != null) session.close();
            if (camera != null) camera.close();
            if (reader != null) reader.close();
            Arrays.fill(request.key, (byte) 0);
            key = null;
            thread.quitSafely();
        });
        ended.accept(this, reason);
    }
}
