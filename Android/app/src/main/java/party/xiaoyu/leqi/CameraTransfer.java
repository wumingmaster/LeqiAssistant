package party.xiaoyu.leqi;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.util.Base64;
import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.*;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Encrypted, session-bound receiver for the existing glasses companion protocol. */
final class CameraTransfer {
 interface Host { boolean send(String command); void status(String text); void frame(Bitmap bitmap); boolean save(byte[] jpeg); void cursor(long value); }
 private final Host host; private volatile boolean running; private ServerSocket previewServer; private Socket previewSocket;
 private boolean frameSeen; private String id; private byte[] key; private int shot; private volatile boolean receiving; private int batchRemaining; private volatile String transferId; private volatile ServerSocket transferServer; private volatile boolean albumEmpty;
 CameraTransfer(Host host){this.host=host;}
 private static String randomId(){return UUID.randomUUID().toString().replace("-","");}
 private static String wifiAddress() throws Exception { for(Enumeration<NetworkInterface> n=NetworkInterface.getNetworkInterfaces();n.hasMoreElements();) { NetworkInterface i=n.nextElement(); if(!i.isUp() || i.isLoopback() || !i.getName().startsWith("wlan"))continue; for(Enumeration<InetAddress>a=i.getInetAddresses();a.hasMoreElements();) { InetAddress ip=a.nextElement(); if(ip instanceof Inet4Address && ip.isSiteLocalAddress())return ip.getHostAddress(); }} throw new IOException("请将手机和眼镜连接同一 Wi-Fi"); }
 private static byte[] decrypt(byte[] key,byte[] nonce,byte[] body,String aad)throws Exception{Cipher c=Cipher.getInstance("AES/GCM/NoPadding");c.init(Cipher.DECRYPT_MODE,new SecretKeySpec(key,"AES"),new GCMParameterSpec(128,nonce));c.updateAAD(aad.getBytes(StandardCharsets.US_ASCII));return c.doFinal(body);}
 private static Bitmap orientedPreview(byte[] jpeg) throws IOException {
  Bitmap image=BitmapFactory.decodeByteArray(jpeg,0,jpeg.length);if(image==null)return null;
  int orientation=new ExifInterface(new ByteArrayInputStream(jpeg)).getAttributeInt(ExifInterface.TAG_ORIENTATION,ExifInterface.ORIENTATION_NORMAL);
  Matrix matrix=new Matrix();switch(orientation){
   case ExifInterface.ORIENTATION_FLIP_HORIZONTAL:matrix.setScale(-1,1);break;
   case ExifInterface.ORIENTATION_ROTATE_180:matrix.setRotate(180);break;
   case ExifInterface.ORIENTATION_FLIP_VERTICAL:matrix.setScale(1,-1);break;
   case ExifInterface.ORIENTATION_TRANSPOSE:matrix.setRotate(90);matrix.postScale(-1,1);break;
   case ExifInterface.ORIENTATION_ROTATE_90:matrix.setRotate(90);break;
   case ExifInterface.ORIENTATION_TRANSVERSE:matrix.setRotate(-90);matrix.postScale(-1,1);break;
   case ExifInterface.ORIENTATION_ROTATE_270:matrix.setRotate(-90);break;
   default:return image;
  }
  Bitmap rotated=Bitmap.createBitmap(image,0,0,image.getWidth(),image.getHeight(),matrix,true);if(rotated!=image)image.recycle();return rotated;
 }
 void start(){if(running)return;running=true;frameSeen=false;id=randomId();key=new byte[32];new SecureRandom().nextBytes(key);final String sid=id;final byte[] skey=key.clone();
  new Thread(()->{try {String ip=wifiAddress(); try(ServerSocket server=new ServerSocket(0)){previewServer=server;server.setSoTimeout(30000);String k=Base64.encodeToString(skey,Base64.URL_SAFE|Base64.NO_WRAP|Base64.NO_PADDING);String cmd="CAMERA_LIVE_START:"+sid+":"+ip+":"+server.getLocalPort()+":"+k+":"+System.currentTimeMillis();host.status("正在启动眼镜相机，请在眼镜上允许相机权限");
   for(int attempt=0;attempt<8&&running;attempt++){host.send(cmd);server.setSoTimeout(1800);try{previewSocket=server.accept();break;}catch(SocketTimeoutException ignored){}}
   if(previewSocket==null)throw new IOException("未收到眼镜画面，请确认眼镜配套已打开且连接同一 Wi-Fi");previewSocket.setSoTimeout(8000);DataInputStream in=new DataInputStream(previewSocket.getInputStream());while(running){int len=in.readInt();if(len<29||len>1048576)throw new IOException("取景数据异常");byte[] b=new byte[len];in.readFully(b);byte[] jpeg=decrypt(skey,Arrays.copyOfRange(b,0,12),Arrays.copyOfRange(b,12,len),"camera:"+sid);Bitmap bitmap=orientedPreview(jpeg);if(bitmap!=null){if(!frameSeen){frameSeen=true;host.status("正在取景");}host.frame(bitmap);}}
  }}catch(Exception e){if(running)host.status(e instanceof IOException?e.getMessage():"取景连接失败");}finally{running=false;try{if(previewSocket!=null)previewSocket.close();}catch(Exception ignored){}previewSocket=null;previewServer=null;Arrays.fill(skey,(byte)0);}},"leqi-preview").start(); }
 void stop(){boolean was=running;running=false;if(was&&id!=null)host.send("CAMERA_LIVE_STOP:"+id);try{if(previewSocket!=null)previewSocket.close();if(previewServer!=null)previewServer.close();}catch(Exception ignored){} }
 void shutter(){if(!running){host.status("请先开启取景");return;}if(receiving){host.status("上一张照片仍在同步");return;}host.send("CAMERA_LIVE_SHUTTER:"+id+":"+(++shot));host.status("正在拍照…");}
 void event(String message){if(transferId!=null&&message.equals("PARALLEL_PHOTO_EMPTY:"+transferId)){albumEmpty=true;try{if(transferServer!=null)transferServer.close();}catch(Exception ignored){}return;}String sid=id;if(sid!=null&&message.startsWith("CAMERA_LIVE_PHOTO:"+sid+":")){String[] p=message.split(":");if(p.length>=5&&p[3].equals("saved")){try{long photoId=Long.parseLong(p[4]);host.status("照片已保存到眼镜，正在同步原片…");receive(photoId-1,photoId,true);}catch(Exception e){host.status("照片已保存到眼镜，相册同步失败");}}else host.status("眼镜拍照未完成，请稍后重试");}else if(sid!=null&&message.startsWith("CAMERA_LIVE_ISSUE:"+sid+":"))host.status("眼镜相机不可用："+message.substring(message.lastIndexOf(':')+1)); }
 void syncAlbum(long after){if(receiving){host.status("正在同步照片，请稍候");return;}batchRemaining=100;host.status("正在同步眼镜相册…");receive(after,Long.MAX_VALUE,false);}
 private void receive(long after,long through,boolean latest){if(receiving){host.status("正在同步照片，请稍候");return;}receiving=true;new Thread(()->{byte[] k=new byte[32];new SecureRandom().nextBytes(k);String tid=randomId(),token=randomId();transferId=tid;albumEmpty=false;boolean[] next={false};try {String ip=wifiAddress();try(ServerSocket server=new ServerSocket(0)){transferServer=server;server.setSoTimeout(30000);String encoded=Base64.encodeToString(k,Base64.URL_SAFE|Base64.NO_WRAP|Base64.NO_PADDING);String mode=latest?"PHOTO_TIMELAPSE_NEXT":"PHOTO_ALBUM_NEXT";int parts=latest?1:4;String cmd=mode+":"+tid+":"+ip+":"+server.getLocalPort()+":"+token+":"+encoded+":"+System.currentTimeMillis()+":"+after+(latest?":"+through:"");if(!host.send(cmd))throw new IOException("照片同步请求未发出");byte[][] chunks=new byte[parts][];int total=-1;for(int j=0;j<parts;j++){try(Socket s=server.accept()){s.setSoTimeout(15000);InputStream in=s.getInputStream();ByteArrayOutputStream hdr=new ByteArrayOutputStream();int b;while((b=in.read())!=-1&&b!=10&&hdr.size()<128)hdr.write(b);String[] f=hdr.toString("US-ASCII").split(":");if(f.length!=3||!token.equals(f[0]))throw new IOException("照片验证失败");int index=Integer.parseInt(f[1]),n=Integer.parseInt(f[2]);if(index<0||index>=parts||chunks[index]!=null||n<12||n>16*1024*1024+8||(total!=-1&&n!=total))throw new IOException("照片分片异常");total=n;ByteArrayOutputStream buf=new ByteArrayOutputStream();byte[] block=new byte[65536];int count;while((count=in.read(block))!=-1){buf.write(block,0,count);if(buf.size()>(total+parts-1)/parts+28)throw new IOException("照片数据过大");}byte[] encrypted=buf.toByteArray();if(encrypted.length<28)throw new IOException("照片数据不完整");chunks[index]=decrypt(k,Arrays.copyOfRange(encrypted,0,12),Arrays.copyOfRange(encrypted,12,encrypted.length),tid+":"+index+":"+total);int expected=Math.max(0,Math.min(total,(index+1)*((total+parts-1)/parts))-index*((total+parts-1)/parts));if(chunks[index].length!=expected)throw new IOException("照片分片长度不符");}}
 ByteArrayOutputStream out=new ByteArrayOutputStream();for(byte[] chunk:chunks)out.write(chunk);byte[] image=out.toByteArray();long photo=ByteBuffer.wrap(image,0,8).getLong();if(photo<=after||photo>through)throw new IOException("照片序号无效");byte[] jpeg=Arrays.copyOfRange(image,8,image.length);BitmapFactory.Options opt=new BitmapFactory.Options();opt.inJustDecodeBounds=true;BitmapFactory.decodeByteArray(jpeg,0,jpeg.length,opt);if(opt.outWidth<=0||opt.outHeight<=0)throw new IOException("照片格式无效");if(!host.save(jpeg))throw new IOException("保存手机相册失败");host.status("原片已保存至手机相册（"+opt.outWidth+" × "+opt.outHeight+"）");if(!latest){albumCursor=photo;host.cursor(photo);next[0]=--batchRemaining>0;}
 }}catch(Exception e){host.status(albumEmpty?"没有更多可同步的照片":e instanceof SocketTimeoutException?"未收到照片，请检查眼镜相册权限和同一 Wi-Fi":e instanceof IOException?e.getMessage():"照片同步失败，原片保留在眼镜");}finally{transferId=null;transferServer=null;receiving=false;Arrays.fill(k,(byte)0);if(next[0])receive(albumCursor,Long.MAX_VALUE,false);}},"leqi-photo-transfer").start();}
 volatile long albumCursor;
}
