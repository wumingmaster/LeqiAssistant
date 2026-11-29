package party.xiaoyu.glasses.wakeprobe;

import android.Manifest;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.provider.MediaStore;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.UUID;

final class TimelapsePhotoCleanup {
    static final String COMMAND = "PHOTO_TIMELAPSE_DELETE:";
    private static final String CAMERA = "DCIM/Camera/";
    private static final Uri IMAGES = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
    private static final String FILE_FILTER = "_id=? AND relative_path=? AND is_pending=0";
    private final Activity activity;
    private final NativePhotoParallelTransfer.Reply reply;
    private final String device;
    private String activeRequest;

    TimelapsePhotoCleanup(Activity activity, NativePhotoParallelTransfer.Reply reply) {
        this.activity = activity;
        this.reply = reply;
        SharedPreferences preferences = activity.getSharedPreferences("timelapse", 0);
        String id = preferences.getString("device", null);
        if (id == null) {
            id = UUID.randomUUID().toString().replace("-", "");
            if (!preferences.edit().putString("device", id).commit()) id = null;
        }
        device = id;
    }

    String snapshotSuffix() {
        return device == null ? "" : "|" + device;
    }

    void start(String command) {
        String[] fields = command.substring(COMMAND.length()).split(":", -1);
        if (fields.length != 4 || !fields[0].matches("[a-f0-9]{32}")
                || !fields[2].matches("[1-9][0-9]{0,17}") || !fields[3].matches("[a-f0-9]{64}")) return;
        String request = fields[0];
        if (activeRequest != null) return;
        if (device == null || !device.equals(fields[1])) {
            respond(request, "device");
            return;
        }
        if (activity.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            activity.requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 146);
            respond(request, "permission");
            return;
        }
        activeRequest = request;
        new Thread(() -> {
            String result = deletePhoto(Long.parseLong(fields[2]), fields[3]);
            activity.runOnUiThread(() -> {
                activeRequest = null;
                respond(request, result);
            });
        }, "timelapse-photo-cleanup").start();
    }

    private void respond(String request, String result) {
        reply.send("TIMELAPSE_DELETE_RESULT:" + request + ":" + result);
    }

    private String deletePhoto(long photoId, String expectedDigest) {
        ContentResolver resolver = activity.getContentResolver();
        Uri photo = ContentUris.withAppendedId(IMAGES, photoId);
        String id = Long.toString(photoId);
        try {
            long size;
            long modified;
            try (Cursor cursor = resolver.query(photo,
                    new String[]{MediaStore.Images.Media.SIZE, MediaStore.Images.Media.DATE_MODIFIED},
                    FILE_FILTER, new String[]{id, CAMERA}, null)) {
                if (cursor == null) return "error";
                if (!cursor.moveToFirst()) {
                    // A different row with this ID must be treated as a mismatch.
                    try (Cursor any = resolver.query(photo, new String[]{"_id"}, null, null, null)) {
                        return any == null ? "error" : any.moveToFirst() ? "changed" : "missing";
                    }
                }
                size = cursor.getLong(0);
                modified = cursor.getLong(1);
            }
            if (size <= 0 || size > 16 * 1024 * 1024 || !expectedDigest.equals(digest(resolver, photo, size))) {
                return "changed";
            }
            String unchanged = FILE_FILTER + " AND _size=? AND date_modified=?";
            int deleted = resolver.delete(photo, unchanged,
                    new String[]{id, CAMERA, Long.toString(size), Long.toString(modified)});
            return deleted == 1 ? "deleted" : "changed";
        } catch (SecurityException error) {
            return "permission";
        } catch (Exception error) {
            return "error";
        }
    }

    private static String digest(ContentResolver resolver, Uri photo, long size) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream stream = resolver.openInputStream(photo)) {
            if (stream == null) return "";
            byte[] buffer = new byte[8192];
            long total = 0;
            for (int count; (count = stream.read(buffer)) != -1; ) {
                total += count;
                if (total > size) return "";
                digest.update(buffer, 0, count);
            }
            if (total != size) return "";
        }
        StringBuilder hex = new StringBuilder(64);
        for (byte value : digest.digest()) {
            hex.append(Character.forDigit((value & 255) >>> 4, 16));
            hex.append(Character.forDigit(value & 15, 16));
        }
        return hex.toString();
    }
}
