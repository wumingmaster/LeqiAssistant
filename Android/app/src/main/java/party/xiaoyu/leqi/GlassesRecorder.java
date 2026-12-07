package party.xiaoyu.leqi;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import com.rokid.cxr.link.CXRLink;
import com.rokid.cxr.link.callbacks.IAudioStreamCbk;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Captures the SDK's 16 kHz mono PCM to a bounded WAV in the phone's media library. */
final class GlassesRecorder implements IAudioStreamCbk {
 interface Host { void show(String text); }
 private final Activity activity;private final Host host;private final Handler handler=new Handler(Looper.getMainLooper());private CXRLink link;private OutputStream stream;private File cache;private long bytes;private boolean recording;private Uri last;private MediaPlayer player;
 private final Runnable limit=()->stop();
 GlassesRecorder(Activity a,Host h){activity=a;host=h;String uri=a.getPreferences(Activity.MODE_PRIVATE).getString("last_audio_uri",null);if(uri!=null)last=Uri.parse(uri);}
 synchronized void start(CXRLink l){if(recording){host.show("正在录音");return;}try{cache=File.createTempFile("leqi-record-",".pcm",activity.getCacheDir());stream=new BufferedOutputStream(new FileOutputStream(cache));bytes=0;link=l;l.setCXRAudioCbk(this);recording=true;if(!l.startAudioStream(1))throw new IOException("眼镜未接受录音请求，请确认麦克风授权");handler.postDelayed(limit,300000);host.show("正在录音，最长 5 分钟");}catch(Exception e){recording=false;closeTemp();host.show(e.getMessage()==null?"录音启动失败":e.getMessage());}}
 @Override public synchronized void onAudioReceived(byte[] data,int offset,int length){if(!recording||data==null||offset<0||length<=0||offset>data.length-length)return;try{stream.write(data,offset,length);bytes+=length;}catch(IOException e){activity.runOnUiThread(()->{stop();host.show("录音写入失败");});}}
 @Override public void onAudioError(int code,String message){activity.runOnUiThread(()->{stop();host.show("眼镜录音出错（"+code+"）");});}
 @Override public void onAudioStreamStateChanged(boolean started){if(!started)activity.runOnUiThread(()->{synchronized(this){if(recording)stop();}});}
 synchronized void stop(){if(!recording)return;recording=false;handler.removeCallbacks(limit);if(link!=null)link.stopAudioStream();try{stream.close();stream=null;if(bytes==0){closeTemp();host.show("没有收到声音，请检查眼镜麦克风授权");return;}ContentValues v=new ContentValues();v.put(MediaStore.Audio.Media.DISPLAY_NAME,"乐奇眼镜录音-"+System.currentTimeMillis()+".wav");v.put(MediaStore.Audio.Media.MIME_TYPE,"audio/wav");if(android.os.Build.VERSION.SDK_INT>=29){v.put(MediaStore.Audio.Media.RELATIVE_PATH,"Music/乐奇助手");v.put(MediaStore.Audio.Media.IS_PENDING,1);}Uri uri=activity.getContentResolver().insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,v);if(uri==null)throw new IOException();try(OutputStream out=activity.getContentResolver().openOutputStream(uri);InputStream in=new FileInputStream(cache)){if(out==null)throw new IOException();out.write(header(bytes));byte[] b=new byte[65536];int n;while((n=in.read(b))!=-1)out.write(b,0,n);}catch(Exception e){activity.getContentResolver().delete(uri,null,null);throw e;}if(android.os.Build.VERSION.SDK_INT>=29){ContentValues done=new ContentValues();done.put(MediaStore.Audio.Media.IS_PENDING,0);activity.getContentResolver().update(uri,done,null,null);}last=uri;activity.getPreferences(Activity.MODE_PRIVATE).edit().putString("last_audio_uri",uri.toString()).apply();host.show("录音已保存到手机音乐文件夹");}catch(Exception e){host.show("录音保存失败");}finally{closeTemp();}}
 private static byte[] header(long size){ByteBuffer b=ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);b.put(new byte[]{'R','I','F','F'}).putInt((int)(36+size)).put(new byte[]{'W','A','V','E','f','m','t',' '}).putInt(16).putShort((short)1).putShort((short)1).putInt(16000).putInt(32000).putShort((short)2).putShort((short)16).put(new byte[]{'d','a','t','a'}).putInt((int)size);return b.array();}
 void play(){if(last==null){host.show("还没有录音");return;}try{if(player!=null)player.release();player=MediaPlayer.create(activity,last);if(player==null)throw new IOException();player.setOnCompletionListener(p->{p.release();player=null;});player.start();host.show("正在播放最近录音");}catch(Exception e){host.show("无法播放录音，请检查文件是否存在");}}
 void share(){if(last==null){host.show("还没有录音");return;}Intent i=new Intent(Intent.ACTION_SEND);i.setType("audio/wav");i.putExtra(Intent.EXTRA_STREAM,last);i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);activity.startActivity(Intent.createChooser(i,"分享眼镜录音"));}
 private void closeTemp(){try{if(stream!=null)stream.close();}catch(IOException ignored){}stream=null;if(cache!=null)cache.delete();cache=null;}
 void close(){stop();if(player!=null){player.release();player=null;}handler.removeCallbacksAndMessages(null);}
}
