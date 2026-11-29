package party.xiaoyu.glasses.wakeprobe;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;

import org.json.JSONArray;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

final class GlassesBluetoothAudio {
    static final String INFO = "AUDIO_BT_INFO:";
    static final String SETTINGS = "AUDIO_BLUETOOTH_SETTINGS:";
    // The Rokid firmware exposes the Android A2DP sink profile. Querying it
    // through BluetoothProfile keeps the operation read-only and avoids hidden setters.
    private static final int A2DP_SINK = 11;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    static void read(Context context, String request) {
        String id = request.substring(INFO.length());
        if (!id.matches("[a-f0-9]{32}")) return;
        MAIN.post(() -> query(context, id));
    }

    private static void query(Context context, String id) {
        BluetoothManager manager = context == null ? null : context.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        AtomicBoolean completed = new AtomicBoolean();
        Runnable unavailable = () -> {
            if (completed.compareAndSet(false, true)) MainActivity.sendProcessReply("AUDIO_BT_SOURCES:" + id + ":unavailable");
        };
        if (adapter == null) { unavailable.run(); return; }
        try {
            boolean accepted = adapter.getProfileProxy(context, new BluetoothProfile.ServiceListener() {
                @Override public void onServiceConnected(int profile, BluetoothProfile proxy) {
                    try {
                        if (completed.get()) return;
                        JSONArray names = new JSONArray();
                        for (BluetoothDevice device : proxy.getConnectedDevices()) {
                            if (names.length() >= 8) break;
                            String name = device.getName();
                            if (name == null || name.trim().isEmpty()) name = "未命名蓝牙设备";
                            if (name.length() > 48) name = name.substring(0, 48);
                            names.put(name);
                        }
                        String encoded = Base64.encodeToString(names.toString().getBytes(StandardCharsets.UTF_8),
                                Base64.URL_SAFE | Base64.NO_WRAP);
                        if (completed.compareAndSet(false, true)) MainActivity.sendProcessReply("AUDIO_BT_SOURCES:" + id + ":" + encoded);
                    } catch (RuntimeException error) {
                        unavailable.run();
                    } finally {
                        adapter.closeProfileProxy(profile, proxy);
                    }
                }

                @Override public void onServiceDisconnected(int profile) { unavailable.run(); }
            }, A2DP_SINK);
            if (accepted) MAIN.postDelayed(unavailable, 2500);
            else unavailable.run();
        } catch (RuntimeException error) {
            unavailable.run();
        }
    }
}
