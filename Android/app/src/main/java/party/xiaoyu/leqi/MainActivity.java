package party.xiaoyu.leqi;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.provider.MediaStore;
import android.text.InputType;
import android.view.Gravity;
import android.widget.*;
import com.rokid.cxr.Caps;
import com.rokid.cxr.link.CXRLink;
import com.rokid.cxr.link.callbacks.*;
import com.rokid.cxr.link.utils.CxrDefs;
import com.rokid.sprite.aiapp.externalapp.auth.AuthorizationHelper;
import com.rokid.sprite.aiapp.externalapp.auth.AuthResult;
import org.json.JSONObject;
import java.net.HttpURLConnection;
import java.net.URL;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Android integration prototype. Does not log tokens or private home readings. */
public final class MainActivity extends Activity {
 private static final String GLASSES="party.xiaoyu.glasses.wakeprobe";
 private static final String HOME=BuildConfig.HOME_STATUS_URL;
 private TextView status,home; private EditText homeToken; private CXRLink link;
 private CameraTransfer camera; private GlassesOrganizer organizer; private GlassesRecorder recorder; private TextView organizerText; private ImageView preview; private boolean connected,bluetooth,pendingRecord,companionChecked,companionChecking,companionInstalling; private volatile boolean fetching; private int connectAttempt;
 private final IGlassAppCbk appCallback=new IGlassAppCbk(){
  public void onInstallAppResult(boolean ok){ui(()->{companionInstalling=false;status.setText(ok?"眼镜配套已安装":"眼镜配套安装未完成，请检查眼镜提示并重试");});} public void onUnInstallAppResult(boolean ok){}
  public void onOpenAppResult(boolean ok){if(!ok)ui(()->status.setText("眼镜端未能打开，请确认已安装眼镜配套"));}
  public void onStopAppResult(boolean ok){} public void onGlassAppResume(boolean ok){} public void onQueryAppResult(boolean ok){ui(()->{if(!companionChecking)return;companionChecking=false;companionChecked=true;if(!ok)installCompanion();});}
 };
 private void ui(Runnable r){runOnUiThread(r);}
 @Override public void onCreate(Bundle state){super.onCreate(state);getWindow().setStatusBarColor(Color.rgb(10,38,27));
  LinearLayout box=new LinearLayout(this);box.setPadding(28,36,28,36);box.setFitsSystemWindows(true);box.setOrientation(LinearLayout.VERTICAL);box.setBackgroundColor(Color.rgb(247,250,247));
  TextView title=new TextView(this);title.setText("乐奇助手");title.setTextColor(Color.rgb(14,57,38));title.setTextSize(28);box.addView(title);
  TextView sub=new TextView(this);sub.setText("眼镜连接、拍照与 Home Assistant 同步");sub.setTextSize(16);box.addView(sub);
  status=new TextView(this);status.setText("未连接眼镜");status.setTextSize(16);status.setPadding(0,24,0,16);box.addView(status);
  addButton(box,"连接并授权眼镜",()->authorize());
  preview=new ImageView(this);preview.setAdjustViewBounds(true);preview.setMinimumHeight(250);preview.setBackgroundColor(Color.BLACK);box.addView(preview,new LinearLayout.LayoutParams(-1,400));
  addButton(box,"开启眼镜取景器",()->{if(ready()){openGlasses();camera.start();}});addButton(box,"拍照并同步原片",()->{if(ready())camera.shutter();});addButton(box,"停止取景",()->camera.stop());
  addButton(box,"同步眼镜相册新照片",()->{if(ready()){openGlasses();status.setText("正在打开眼镜相册…");new android.os.Handler(getMainLooper()).postDelayed(()->{if(ready())camera.syncAlbum(camera.albumCursor);},1200);}});
  TextView audioTitle=new TextView(this);audioTitle.setText("眼镜录音");audioTitle.setTextSize(21);audioTitle.setPadding(0,30,0,10);box.addView(audioTitle);
  addButton(box,"开始眼镜录音",()->{if(ready()){pendingRecord=true;authorize(true);}});addButton(box,"停止并保存录音",()->recorder.stop());addButton(box,"播放最近录音",()->recorder.play());addButton(box,"分享最近录音",()->recorder.share());
  TextView organizerTitle=new TextView(this);organizerTitle.setText("眼镜便签与日程");organizerTitle.setTextSize(21);organizerTitle.setPadding(0,30,0,10);box.addView(organizerTitle);
  organizerText=new TextView(this);organizerText.setText("刷新后显示已同步至眼镜的便签和日程。");organizerText.setTextSize(15);box.addView(organizerText);addButton(box,"刷新便签和日程",()->{if(ready()){openGlasses();new android.os.Handler(getMainLooper()).postDelayed(()->{if(ready())organizer.start();},1200);}});
  TextView section=new TextView(this);section.setText("Home Assistant 数据同步");section.setTextSize(21);section.setPadding(0,30,0,10);box.addView(section);
  home=new TextView(this);home.setText("输入家居服务令牌后刷新；令牌将加密保存在手机上。");home.setTextSize(15);box.addView(home);
  homeToken=new EditText(this);homeToken.setHint("家居服务令牌");homeToken.setSingleLine();homeToken.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);try{homeToken.setText(SecureHomeToken.load(this));}catch(Exception ignored){home.setText("已保存的家居令牌无法读取，请重新输入");}box.addView(homeToken);
  addButton(box,"同步 Home Assistant 数据",()->{if(ready()){openGlasses();refreshHome();}});
  addButton(box,"查看眼镜当前数据",()->{if(ready()){openGlasses();new android.os.Handler(getMainLooper()).postDelayed(()->sendCommand("PREVIEW_START"),1200);home.setText("正在读取眼镜当前画面…");}});
  TextView note=new TextView(this);note.setText("首次使用请在 Rokid AI 中允许授权，并确认眼镜已连接。取景和原片同步需要手机、眼镜连接同一 Wi-Fi。相册首次从最近 24 小时的照片开始。");note.setTextSize(14);note.setPadding(0,22,0,10);box.addView(note);
  ScrollView scroll=new ScrollView(this);scroll.setFitsSystemWindows(true);scroll.addView(box);setContentView(scroll);
  camera=new CameraTransfer(new CameraTransfer.Host(){public boolean send(String command){return sendCommand(command);} public void status(String text){ui(()->status.setText(text));}public void frame(Bitmap bitmap){ui(()->preview.setImageBitmap(bitmap));} public boolean save(byte[] jpeg){return savePhoto(jpeg);}public void cursor(long value){getPreferences(MODE_PRIVATE).edit().putLong("album_cursor",value).apply();}});camera.albumCursor=getPreferences(MODE_PRIVATE).getLong("album_cursor",0);
  recorder=new GlassesRecorder(this,text->ui(()->status.setText(text)));organizer=new GlassesOrganizer(new GlassesOrganizer.Host(){public boolean send(String text){return sendCommand(text);}public void show(String text){ui(()->organizerText.setText(text));}});
 }
 private void addButton(LinearLayout box,String label,Runnable action){Button b=new Button(this);b.setText(label);b.setAllCaps(false);b.setOnClickListener(v->action.run());box.addView(b);}
 private void authorize(){authorize(false);}
 private void authorize(boolean microphone){if(!AuthorizationHelper.INSTANCE.isRequiredRokidAppInstalled(this)){pendingRecord=false;status.setText("请先安装 Rokid AI");return;}
  com.rokid.sprite.aiapp.externalapp.auth.GlassPermission[] requested=microphone?new com.rokid.sprite.aiapp.externalapp.auth.GlassPermission[]{com.rokid.sprite.aiapp.externalapp.auth.GlassPermission.CAMERA,com.rokid.sprite.aiapp.externalapp.auth.GlassPermission.MICROPHONE,com.rokid.sprite.aiapp.externalapp.auth.GlassPermission.MEDIA,com.rokid.sprite.aiapp.externalapp.auth.GlassPermission.DEVICE_MANAGE}:new com.rokid.sprite.aiapp.externalapp.auth.GlassPermission[]{com.rokid.sprite.aiapp.externalapp.auth.GlassPermission.CAMERA,com.rokid.sprite.aiapp.externalapp.auth.GlassPermission.MEDIA,com.rokid.sprite.aiapp.externalapp.auth.GlassPermission.DEVICE_MANAGE};
  android.util.Pair<Integer,Intent> immediate=AuthorizationHelper.INSTANCE.requestAuthorization(this,requested,712);if(immediate!=null)onActivityResult(712,immediate.first,immediate.second);}
 @Override protected void onActivityResult(int requestCode,int resultCode,Intent data){super.onActivityResult(requestCode,resultCode,data);if(requestCode!=712)return;
  AuthResult result=AuthorizationHelper.INSTANCE.parseAuthorizationResult(resultCode,data);
  if(!(result instanceof AuthResult.AuthSuccess)){pendingRecord=false;status.setText("授权未完成");return;}
  String token=((AuthResult.AuthSuccess)result).getToken();connect(token);
 }
 private void connect(String token){
  if(link!=null)link.disconnect();connected=false;bluetooth=false;companionChecked=false;companionChecking=false;link=new CXRLink(this);
  link.configCXRSession(new CxrDefs.CXRSession(CxrDefs.CXRSessionType.CUSTOMAPP,GLASSES));
  link.setCXRLinkCbk(new ICXRLinkCbk(){public void onCXRLConnected(boolean b){connected=b;updateStatus();}public void onGlassBtConnected(boolean b){bluetooth=b;updateStatus();}public void onGlassAiAssistStart(){}public void onGlassAiAssistStop(){} public void onGlassDeviceInfo(com.rokid.cxr.link.utils.GlassInfo info){} public void onGlassWearingStatus(boolean b){} public void onGlassAiInterrupt(boolean b){} public void onGlassLauncherResume(){}});
  link.setCXRImageCbk(new IImageStreamCbk(){public void onImageReceived(byte[] data){if(data==null||data.length==0){ui(()->status.setText("眼镜没有返回照片"));return;}new Thread(()->savePhoto(data)).start();}public void onImageError(int code,String message){ui(()->status.setText("拍照失败（"+code+"）"));}});
  link.setCXRCustomCmdCbk((key,bytes)->{if(!"rk_custom_key".equals(key)||bytes==null)return;try{Caps caps=Caps.fromBytes(bytes);for(int i=0;i<caps.size();i++){Caps.Value v=caps.at(i);if(v.type()==Caps.Value.TYPE_STRING){String msg=v.getString();if("HOME_SCREEN_ON".equals(msg))ui(()->{if(homeToken.length()>0)refreshHome();});else if(msg.startsWith("GLASSES_PREVIEW:"))showGlassesHome(msg);else if(msg.contains("LEQI_SYSTEM_DATA:")||msg.contains("LEQI_SYSTEM_ERROR:"))ui(()->organizer.event(msg));else camera.event(msg);}}}catch(Exception ignored){}});
  final int attempt=++connectAttempt; status.setText("正在连接眼镜…");if(!link.connect(token))status.setText("连接请求未能发出");
  new android.os.Handler(getMainLooper()).postDelayed(()->{if(attempt==connectAttempt&&!(connected&&bluetooth))status.setText("连接超时，请确认 Rokid AI 已连接眼镜后重试");},15000);
 }
 private void updateStatus(){ui(()->{status.setText(connected&&bluetooth?"眼镜已连接":"等待眼镜连接…");if(connected&&bluetooth&&!companionChecked&&!companionChecking&&!companionInstalling){companionChecking=true;link.appIsInstalled(appCallback);}if(connected&&bluetooth&&pendingRecord){pendingRecord=false;recorder.start(link);}});}
 private boolean ready(){if(link!=null&&connected&&bluetooth)return true;status.setText("请先连接并授权眼镜");return false;}
 private void installCompanion(){if(companionInstalling||!connected||!bluetooth)return;companionInstalling=true;status.setText("正在向眼镜安装配套，请留意眼镜上的提示…");new Thread(()->{try{java.io.File dir=getExternalFilesDir(null);if(dir==null)dir=getFilesDir();java.io.File file=new java.io.File(dir,"leqi-glasses-companion.apk");try(java.io.InputStream in=getAssets().open("leqi-glasses-companion.apk");java.io.OutputStream out=new java.io.FileOutputStream(file)){byte[] buffer=new byte[65536];int n;while((n=in.read(buffer))!=-1)out.write(buffer,0,n);}final String path=file.getAbsolutePath();ui(()->{try{link.appUploadAndInstall(path,appCallback);}catch(Exception e){companionInstalling=false;status.setText("眼镜配套传输失败，请检查连接后重试");}});}catch(Exception e){ui(()->{companionInstalling=false;status.setText("无法准备眼镜配套安装包");});}},"leqi-companion-install").start();}
 private void openGlasses(){if(ready())link.appStart(GLASSES+".MainActivity",appCallback);}
 private void takePhoto(){if(!ready())return;if(link.takePhoto(1024,768,80))status.setText("正在请求眼镜拍照…");else status.setText("拍照请求未发出，请先打开眼镜配套");}
 private boolean savePhoto(byte[] data){android.net.Uri uri=null;try{
  ContentValues values=new ContentValues();values.put(MediaStore.Images.Media.DISPLAY_NAME,"乐奇眼镜-"+System.currentTimeMillis()+".jpg");values.put(MediaStore.Images.Media.MIME_TYPE,"image/jpeg");
  if(android.os.Build.VERSION.SDK_INT>=29){values.put(MediaStore.Images.Media.RELATIVE_PATH,"Pictures/乐奇助手");values.put(MediaStore.Images.Media.IS_PENDING,1);}
  uri=getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,values);if(uri==null)throw new Exception();
  try(OutputStream out=getContentResolver().openOutputStream(uri)){if(out==null)throw new Exception();out.write(data);}
  if(android.os.Build.VERSION.SDK_INT>=29){ContentValues done=new ContentValues();done.put(MediaStore.Images.Media.IS_PENDING,0);if(getContentResolver().update(uri,done,null,null)!=1)throw new Exception();}return true;
 }catch(Exception e){if(uri!=null)try{getContentResolver().delete(uri,null,null);}catch(Exception ignored){}ui(()->status.setText("照片保存失败"));return false;}}
 private void showGlassesHome(String message){try{byte[] data=android.util.Base64.decode(message.substring("GLASSES_PREVIEW:".length()),android.util.Base64.DEFAULT);org.json.JSONArray fields=new JSONObject(new String(data,StandardCharsets.UTF_8)).getJSONArray("fields");StringBuilder text=new StringBuilder();for(int i=0;i<fields.length();i++){String v=fields.getJSONObject(i).optString("text","");if(v.startsWith("家居\n")||v.contains("眼镜直连："))text.append(v).append("\n");}if(text.length()>0){sendCommand("PREVIEW_STOP");ui(()->home.setText(text.toString().trim()));}}catch(Exception ignored){}}
 private boolean sendCommand(String command){if(link==null||!connected||!bluetooth)return false;try{Caps c=new Caps();c.write("rk_custom_key");c.write(command);return link.sendCustomCmd("rk_custom_client",c)!=null;}catch(Exception e){return false;}}
 private static String value(JSONObject devices,String name){JSONObject obj=devices.optJSONObject(name);String x=obj==null||obj.isNull("state")?"":obj.optString("state","");return x.isEmpty()||x.equals("null")||x.equals("unknown")||x.equals("unavailable")?"--":x;}
 private void refreshHome(){if(!ready()||fetching)return;if(HOME.isEmpty()){home.setText("请先在本地构建配置中设置家居服务地址");return;}String token=homeToken.getText().toString().trim();if(token.isEmpty()){home.setText("请先输入家居服务令牌");return;}fetching=true;home.setText("正在读取家居数据…");
  new Thread(()->{try{
   HttpURLConnection c=(HttpURLConnection)new URL(HOME).openConnection();c.setConnectTimeout(8000);c.setReadTimeout(8000);c.setRequestProperty("Authorization","Bearer "+token);c.setUseCaches(false);
   int code=c.getResponseCode();if(code!=200)throw new Exception("家居服务返回 "+code);SecureHomeToken.save(this,token);
   byte[] data;try(java.io.InputStream in=c.getInputStream()){data=in.readNBytes(256*1024);}finally{c.disconnect();}
   JSONObject devices=new JSONObject(new String(data,StandardCharsets.UTF_8)).getJSONObject("devices");
   String temp=value(devices,"temperature"),humidity=value(devices,"humidity"),voc=value(devices,"tvoc");if(temp.equals("--")&&humidity.equals("--")&&voc.equals("--"))throw new Exception("家居服务已连接，但温湿度与空气质量均无数据，请检查上游设备");
   JSONObject v=devices.optJSONObject("tvoc");if(v!=null&&!voc.equals("--")){String unit=v.optString("unit","");if(unit.equals("μg/m³")||unit.equals("µg/m³")||unit.equals("ug/m³"))voc=String.format(Locale.ROOT,"%.2f mg/m³",Double.parseDouble(voc)/1000.0);else voc=voc+(unit.isEmpty()?"":" "+unit);}
   JSONObject dashboard=new JSONObject();dashboard.put("temperature",temp);dashboard.put("humidity",humidity);dashboard.put("tvoc",voc);dashboard.put("updated_at",new SimpleDateFormat("MM-dd HH:mm",Locale.CHINA).format(new Date()));
   JSONObject heater=devices.optJSONObject("heater");if(heater!=null){dashboard.put("heater_state",heater.opt("state"));dashboard.put("heater_current",heater.opt("current_temperature"));dashboard.put("heater_target",heater.opt("temperature"));dashboard.put("heater_mode",heater.opt("preset_mode"));}
   for(String k:new String[]{"living_temperature","living_humidity","washer_status","washer_run_status","washer_remaining","washer_door","washer_finished","footbath_power","footbath_temperature","cooker_status","cooker_stage","cooker_pressure_stage","cooker_remaining","cooker_total","washer_waiting"})dashboard.put(k,value(devices,k));
   Caps caps=new Caps();caps.write("rk_custom_key");caps.write("HOME_JSON:"+dashboard);Integer result=link.sendCustomCmd("rk_custom_client",caps);if(result==null)throw new Exception("家居数据发送失败，请检查眼镜连接");
   final String summary="床头 "+temp+"°C · 湿度 "+humidity+"%\n卧室 eTVOC "+voc+"\n已提交至眼镜，等待实机确认";
   ui(()->home.setText(summary));
  }catch(Exception e){ui(()->home.setText(e.getMessage()!=null?e.getMessage():"读取家居数据失败"));}finally{fetching=false;}}).start();
 }
 @Override protected void onDestroy(){if(recorder!=null)recorder.close();if(organizer!=null)organizer.close();if(camera!=null)camera.stop();connectAttempt++;if(link!=null)link.disconnect();super.onDestroy();}
}
