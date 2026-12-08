package party.xiaoyu.glasses.wakeprobe;

import android.content.SharedPreferences;
import android.os.SystemClock;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/** Separate assistant note; never changes the Rokid memo store. */
final class AssistantNoteReceiver {
 static final String PREFIX="LEQI_NOTE_WRITE:";
 private final SharedPreferences prefs;
 private String activeId,lastId,lastReply;private ByteArrayOutputStream bytes;private int total;private long until;
 AssistantNoteReceiver(SharedPreferences prefs){this.prefs=prefs;}
 String text(){return prefs.getString("assistant_note","");}
 String accept(String message){String[] p=message.split(":",5);if(p.length!=5||!p[1].matches("[a-f0-9]{32}")||!p[2].matches("[0-9]{1,4}")||!p[3].matches("[0-9]{1,4}")||!p[4].matches("[A-Za-z0-9_-]*"))return null;
  String id=p[1];int offset=Integer.parseInt(p[2]),size=Integer.parseInt(p[3]);if(size>2048||offset>size)return null;if(id.equals(lastId)&&lastReply!=null)return lastReply;
  try{byte[] part=Base64.decode(p[4],Base64.URL_SAFE|Base64.NO_WRAP|Base64.NO_PADDING);if(part.length>120||offset+part.length>size||(part.length==0&&size!=0))return null;
   long now=SystemClock.elapsedRealtime();if(offset==0&&(!id.equals(activeId)||now>until)){activeId=id;total=size;bytes=new ByteArrayOutputStream();}if(!id.equals(activeId)||total!=size||bytes==null||now>until&&offset>0)return "LEQI_NOTE_ERROR:"+id;
   if(offset<bytes.size()&&offset+part.length<=bytes.size())return "LEQI_NOTE_ACK:"+id+":"+bytes.size();if(offset!=bytes.size())return "LEQI_NOTE_ERROR:"+id;
   bytes.write(part);until=now+30000;if(bytes.size()<total)return "LEQI_NOTE_ACK:"+id+":"+bytes.size();
   String note=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes.toByteArray())).toString();
   if(!prefs.edit().putString("assistant_note",note).commit())return "LEQI_NOTE_ERROR:"+id;lastId=id;lastReply="LEQI_NOTE_DONE:"+id;activeId=null;bytes=null;return lastReply;
  }catch(Exception e){return "LEQI_NOTE_ERROR:"+id;}}
}
