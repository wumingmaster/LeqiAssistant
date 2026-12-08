package party.xiaoyu.leqi.media;

import java.io.*;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import javax.crypto.*;
import javax.crypto.spec.*;
import org.json.JSONObject;

/**
 * One AES-GCM key per paired-link request. Direction and record number never repeat within a
 * session.
 */
public final class AlbumWire {
  public static final String COMMAND = "MEDIA_ALBUM_SYNC:";
  public static final int CHUNK = 128 * 1024;
  private final DataInputStream input;
  private final DataOutputStream output;
  private final SecretKeySpec key;
  private final byte[] context;
  private final int direction;
  private long written, read;

  public AlbumWire(Socket socket, byte[] secret, String session, boolean glasses)
      throws IOException {
    input = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
    output = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
    key = new SecretKeySpec(secret, "AES");
    context = session.getBytes(StandardCharsets.US_ASCII);
    direction = glasses ? 1 : 2;
  }

  private Cipher cipher(int mode, int dir, long record) throws GeneralSecurityException {
    Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
    c.init(
        mode,
        key,
        new GCMParameterSpec(128, ByteBuffer.allocate(12).putInt(dir).putLong(record).array()));
    c.updateAAD(context);
    return c;
  }

  public void send(byte[] data, int count) throws Exception {
    if (count <= 0 || count > CHUNK) throw new IOException("记录长度异常");
    byte[] enc = cipher(Cipher.ENCRYPT_MODE, direction, written++).doFinal(data, 0, count);
    output.writeInt(enc.length);
    output.write(enc);
    output.flush();
  }

  public byte[] receive() throws Exception {
    int n = input.readInt();
    if (n <= 16 || n > CHUNK + 16) throw new IOException("传输记录异常");
    byte[] data = new byte[n];
    input.readFully(data);
    return cipher(Cipher.DECRYPT_MODE, 3 - direction, read++).doFinal(data);
  }

  public void message(JSONObject value) throws Exception {
    byte[] b = value.toString().getBytes(StandardCharsets.UTF_8);
    send(b, b.length);
  }

  public JSONObject message() throws Exception {
    return new JSONObject(new String(receive(), StandardCharsets.UTF_8));
  }

  public static String digest(InputStream in) throws Exception {
    MessageDigest md = MessageDigest.getInstance("SHA-256");
    byte[] buf = new byte[CHUNK];
    int n;
    while ((n = in.read(buf)) != -1) md.update(buf, 0, n);
    StringBuilder hex = new StringBuilder(64);
    for (byte b : md.digest())
      hex.append(Character.forDigit((b >>> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
    return hex.toString();
  }
}
