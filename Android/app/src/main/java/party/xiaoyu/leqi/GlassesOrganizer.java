package party.xiaoyu.leqi;

import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

/** Reads the companion's bounded, chunked snapshot; data is kept in memory. */
final class GlassesOrganizer {
 interface Host { boolean send(String text); void show(String text); }
 private final Host host; private final Handler handler=new Handler(Looper.getMainLooper());
 private String id; private ByteArrayOutputStream data; private int expected=-1,attempts; private long deadline;
 private final Runnable timeout=()->{if(id==null)return;if(++attempts<3&&System.currentTimeMillis()<deadline)request();else finish("未收到眼镜便签和日程，请确认眼镜配套已打开后重试。");};
 GlassesOrganizer(Host host){this.host=host;}
 void start(){id=UUID.randomUUID().toString().replace("-","");data=new ByteArrayOutputStream();expected=-1;attempts=0;deadline=System.currentTimeMillis()+45000;host.show("正在读取眼镜便签和日程…");request();}
 private void request(){if(id==null)return;if(!host.send("LEQI_SYSTEM_READ:"+id+":"+data.size()+":240")){finish("请求未发出，请检查眼镜连接。");return;}handler.removeCallbacks(timeout);handler.postDelayed(timeout,3000);}
 void event(String s){if(id==null)return;if(s.contains("LEQI_SYSTEM_ERROR:"+id)){finish("眼镜未返回便签和日程，请重试。");return;}String marker="LEQI_SYSTEM_DATA:"+id+":";int at=s.indexOf(marker);if(at<0)return;try{String[] parts=s.substring(at+marker.length()).split(":",3);int off=Integer.parseInt(parts[0]),total=Integer.parseInt(parts[1]);if(off!=data.size()||total<2||total>192*1024||(expected!=-1&&total!=expected))return;byte[] chunk=Base64.decode(parts[2],Base64.DEFAULT);if(chunk.length!=Math.min(240,total-off))return;handler.removeCallbacks(timeout);expected=total;data.write(chunk);attempts=0;if(data.size()<total){request();return;}JSONObject json=new JSONObject(new String(data.toByteArray(),StandardCharsets.UTF_8));StringBuilder out=new StringBuilder();JSONArray memos=json.optJSONArray("memos"),events=json.optJSONArray("events");out.append("眼镜便签\n");if(memos==null)out.append("尚未收到同步数据\n");else if(memos.length()==0)out.append("暂无便签\n");else for(int i=0;i<memos.length();i++){JSONObject m=memos.optJSONObject(i);if(m!=null){String title=m.optString("title","").trim(),body=m.optString("content","").trim();out.append(title.isEmpty()?"便签":title);if(!body.isEmpty())out.append("\n").append(body);out.append("\n\n");}}out.append("\n眼镜日程\n");if(events==null)out.append("尚未收到同步数据");else if(events.length()==0)out.append("暂无日程");else for(int i=0;i<events.length();i++){JSONObject e=events.optJSONObject(i);if(e!=null){long when=e.optLong("scheduleTime",0);if(when>0)out.append(new SimpleDateFormat("yyyy-MM-dd HH:mm",Locale.CHINA).format(new Date(when))).append("  ");out.append(e.optString("title","未命名日程")).append("\n");}}finish(out.toString().trim());}catch(Exception ignored){finish("眼镜数据格式不兼容，请重试。");}}
 void finish(String text){handler.removeCallbacks(timeout);id=null;data=null;host.show(text);}
 void close(){handler.removeCallbacksAndMessages(null);id=null;data=null;}
}
