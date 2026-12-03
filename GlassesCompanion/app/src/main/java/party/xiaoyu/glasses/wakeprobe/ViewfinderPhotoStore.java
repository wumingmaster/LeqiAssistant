package party.xiaoyu.glasses.wakeprobe;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore.Images.Media;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.WritableByteChannel;
import java.util.UUID;

final class ViewfinderPhotoStore {
    private static volatile long lastSavedID;

    private ViewfinderPhotoStore() { }

    static boolean isLastSaved(long id) { return id > 0 && id == lastSavedID; }

    static long save(Context context, ByteBuffer jpeg) throws IOException {
        if (jpeg.remaining() < 4 || jpeg.get(jpeg.position()) != (byte) 0xff
                || jpeg.get(jpeg.position() + 1) != (byte) 0xd8) throw new IOException("Missing JPEG");
        String name = "LEQI_" + UUID.randomUUID() + ".jpg";
        ContentResolver resolver = context.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(Media.DISPLAY_NAME, name);
        values.put(Media.MIME_TYPE, "image/jpeg");
        values.put(Media.DATE_TAKEN, System.currentTimeMillis());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.put(Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/Camera/");
            values.put(Media.IS_PENDING, 1);
        } else {
            File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "Camera");
            if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Camera directory unavailable");
            values.put(Media.DATA, new File(dir, name).getAbsolutePath());
        }
        Uri uri = resolver.insert(Media.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("Album unavailable");
        boolean saved = false;
        try {
            OutputStream stream = resolver.openOutputStream(uri);
            if (stream == null) throw new IOException("Photo unavailable");
            try (WritableByteChannel file = Channels.newChannel(stream)) {
                while (jpeg.hasRemaining()) file.write(jpeg);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear();
                values.put(Media.IS_PENDING, 0);
                if (resolver.update(uri, values, null, null) != 1) throw new IOException("Photo not published");
            }
            long id = ContentUris.parseId(uri);
            lastSavedID = id;
            saved = true;
            return id;
        } finally {
            if (!saved) resolver.delete(uri, null, null);
        }
    }
}
