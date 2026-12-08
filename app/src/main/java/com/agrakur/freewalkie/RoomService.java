package com.agrakur.freewalkie;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.AudioManager;
import android.os.*;
import org.json.*;
import org.webrtc.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

/** Owns the room and native WebRTC engine independently of Activity lifetime. */
public final class RoomService extends Service {
    public static final String ENTER="enter", LEAVE="leave", MUTE="mute";
    private static final String CHANNEL="voice_room";
    private static final int NOTIFICATION=103;
    final Handler main=new Handler(Looper.getMainLooper());
    final ExecutorService requests=Executors.newSingleThreadExecutor();
    final ExecutorService streams=Executors.newSingleThreadExecutor();
    final LocalBinder binder=new LocalBinder();
    final Map<String,Peer> peers=new LinkedHashMap<>();
    final Set<Runnable> observers=new LinkedHashSet<>();
    private volatile Session session;
    private volatile HttpURLConnection stream;
    private int generation, micVersion;
    private long lastReconnect;
    private boolean destroying, foregroundMic, audioConfigured;
    boolean joining, connected, localOn, starting, muted, locked, relay;
    String code="", message="", status="Ready", lastName="";
    JSONArray participants=new JSONArray();
    private PeerConnectionFactory factory;
    private AudioSource source;
    private AudioTrack mic;
    private AudioManager audio;
    private int previousMode;
    private boolean previousSpeaker;
    private PowerManager.WakeLock wake;
    private static boolean rtcInitialized;
    public final class LocalBinder extends Binder { RoomService service(){return RoomService.this;} }
    private static final class Session {
        final String id, token, code; final JSONObject ice; final boolean relay;
        Session(JSONObject j)throws JSONException {id=j.getString("id");token=j.getString("token");code=j.getString("code");ice=j.getJSONObject("ice");relay=j.optBoolean("relay");}
    }
    static JSONObject obj(Object... kv){JSONObject o=new JSONObject();try{for(int i=0;i<kv.length;i+=2)o.put((String)kv[i],kv[i+1]);}catch(JSONException e){throw new IllegalArgumentException(e);}return o;}
    static boolean speaker(JSONObject p){return p!=null&&Arrays.asList("owner","host","speaker").contains(p.optString("role"));}
    static boolean host(JSONObject p){return p!=null&&Arrays.asList("owner","host").contains(p.optString("role"));}
    static String role(JSONObject p){switch(p==null?"":p.optString("role")){case "owner":return "Owner";case "host":return "Co-host";case "speaker":return "Speaker";case "listener":return "Listener";default:return "Connecting";}}
    JSONObject person(String id){for(int i=0;i<participants.length();i++){JSONObject p=participants.optJSONObject(i);if(p!=null&&id.equals(p.optString("id")))return p;}return null;}
    JSONObject self(){Session s=session;return s==null?null:person(s.id);}
    boolean inRoom(){return session!=null;}
    int links(){int n=0;for(Peer p:peers.values())if(p.up)n++;return n;}
    int totalLinks(){return peers.size();}
    void observe(Runnable r){observers.add(r);r.run();}
    void unobserve(Runnable r){observers.remove(r);}
    void changed(){for(Runnable r:new ArrayList<>(observers))r.run();if(inRoom()||joining)notification(false);}
    @Override public IBinder onBind(Intent i){return binder;}
    @Override public void onCreate(){super.onCreate();audio=(AudioManager)getSystemService(AUDIO_SERVICE);NotificationManager nm=getSystemService(NotificationManager.class);NotificationChannel c=new NotificationChannel(CHANNEL,"Active voice room",NotificationManager.IMPORTANCE_LOW);c.setDescription("Keeps your room connected while the app is in the background.");nm.createNotificationChannel(c);}
    @Override public int onStartCommand(Intent i,int flags,int startId){if(i==null)return START_NOT_STICKY;String a=i.getAction();if(ENTER.equals(a)&&!joining&&!inRoom()){
        joining=true;lastReconnect=0;message="";status="Connecting";lastName=i.getStringExtra("name");
        try{notification(true);setupAudio();enter(i.getStringExtra("mode"),lastName,i.getStringExtra("code"));}catch(Exception e){finishRoom("Could not start audio service: "+safe(e));}
    }else if(LEAVE.equals(a)){leave();}else if(MUTE.equals(a)){endMic();}return START_NOT_STICKY;}
    private Notification buildNotification(){Intent open=new Intent(this,MainActivity.class);PendingIntent content=PendingIntent.getActivity(this,0,open,PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE);PendingIntent leave=PendingIntent.getService(this,1,new Intent(this,RoomService.class).setAction(LEAVE),PendingIntent.FLAG_IMMUTABLE);PendingIntent mute=PendingIntent.getService(this,2,new Intent(this,RoomService.class).setAction(MUTE),PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b=new Notification.Builder(this,CHANNEL).setSmallIcon(R.drawable.ic_wave).setContentTitle("Free Walkie · "+(code.isEmpty()?"Connecting":code)).setContentText(localOn?"Microphone live — tap Mute to stop":status+" · microphone off").setContentIntent(content).setOngoing(true).setOnlyAlertOnce(true).setCategory(Notification.CATEGORY_SERVICE).setVisibility(Notification.VISIBILITY_PRIVATE).addAction(R.drawable.ic_wave,"Leave",leave);if(localOn||starting)b.addAction(R.drawable.ic_wave,"Mute",mute);return b.build();}
    private void notification(boolean start){if(destroying)return;if(start){if(Build.VERSION.SDK_INT>=29){foregroundMic=checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED;int types=ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK;if(foregroundMic&&Build.VERSION.SDK_INT>=30)types|=ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;startForeground(NOTIFICATION,buildNotification(),types);}else{foregroundMic=true;startForeground(NOTIFICATION,buildNotification());}}else getSystemService(NotificationManager.class).notify(NOTIFICATION,buildNotification());}
    // Only invoke from a visible Activity after the user grants microphone permission.
    void enableMicForeground(){if(!inRoom()||foregroundMic)return;try{notification(true);}catch(Exception e){message="Open the app to enable microphone access.";changed();}}
    private void setupAudio(){previousMode=audio.getMode();previousSpeaker=audio.isSpeakerphoneOn();audioConfigured=true;audio.setMode(AudioManager.MODE_IN_COMMUNICATION);audio.setSpeakerphoneOn(true);PowerManager pm=getSystemService(PowerManager.class);wake=pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"FreeWalkie:room");wake.setReferenceCounted(false);wake.acquire(12*60*60*1000L);
        if(!rtcInitialized){PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(getApplicationContext()).createInitializationOptions());rtcInitialized=true;}
        factory=PeerConnectionFactory.builder().createPeerConnectionFactory();if(factory==null)throw new IllegalStateException("WebRTC unavailable");}
    private static String safe(Exception e){String s=e.getMessage();return s==null?"Connection failed":s;}
    private static final class HttpError extends IOException {final int status;HttpError(int c,String m){super(m);status=c;}}
    private static HttpURLConnection connection(String path,String token)throws IOException {URL url=new URL(BuildConfig.SERVER+"/api/"+path);if(!"https".equals(url.getProtocol()))throw new IOException("HTTPS required");HttpURLConnection c=(HttpURLConnection)url.openConnection();c.setInstanceFollowRedirects(false);c.setConnectTimeout(12000);c.setReadTimeout(12000);c.setRequestProperty("Origin",BuildConfig.SERVER);c.setRequestProperty("Cache-Control","no-store");if(token!=null)c.setRequestProperty("Authorization","Bearer "+token);return c;}
    private static String read(InputStream in)throws IOException {if(in==null)return "";try(InputStream s=in;ByteArrayOutputStream out=new ByteArrayOutputStream()){byte[] b=new byte[4096];int n;while((n=s.read(b))!=-1){if(out.size()+n>262144)throw new IOException("Response too large");out.write(b,0,n);}return out.toString("UTF-8");}}
    private static JSONObject post(String path,JSONObject body,String token)throws Exception {HttpURLConnection c=connection(path,token);try{c.setRequestMethod("POST");c.setDoOutput(true);c.setRequestProperty("Content-Type","application/json");byte[] b=body.toString().getBytes(StandardCharsets.UTF_8);c.setFixedLengthStreamingMode(b.length);try(OutputStream out=c.getOutputStream()){out.write(b);}int status=c.getResponseCode();String text=read(status>=200&&status<300?c.getInputStream():c.getErrorStream());if(status<200||status>=300){String msg="Server request failed ("+status+")";try{msg=new JSONObject(text).optString("error",msg);}catch(JSONException ignored){}throw new HttpError(status,msg);}return new JSONObject(text);}finally{c.disconnect();}}
    private void enter(String mode,String name,String room){int g=++generation;requests.execute(()->{try{Session s=new Session(post("enter",obj("mode",mode,"name",name,"code",room),null));main.post(()->{if(g!=generation||destroying){new Thread(()->{try{post("action",obj("action","leave"),s.token);}catch(Exception ignored){}}).start();return;}session=s;code=s.code;relay=s.relay;joining=false;changed();streams.execute(()->eventLoop(s));});}catch(Exception e){main.post(()->{if(g==generation&&!destroying)finishRoom(safe(e));});}});}
    private void eventLoop(Session s){int retries=0;while(session==s&&!Thread.currentThread().isInterrupted()){HttpURLConnection c=null;try{c=connection("events",s.token);c.setReadTimeout(35000);c.setRequestProperty("Accept","text/event-stream");stream=c;int status=c.getResponseCode();if(status==401){main.post(()->{if(session==s)finishRoom("Room session expired. Join again with the code.");});return;}if(status!=200)throw new IOException("Event connection failed");try(BufferedReader r=new BufferedReader(new InputStreamReader(c.getInputStream(),StandardCharsets.UTF_8))){String line;StringBuilder data=new StringBuilder();while(session==s&&(line=r.readLine())!=null){if(line.length()>262144)throw new IOException("Event too large");if(line.startsWith("data:")){data.append(line.substring(5).trim());if(data.length()>262144)throw new IOException("Event too large");}else if(line.isEmpty()&&data.length()>0){JSONObject e=new JSONObject(data.toString());data.setLength(0);if("state".equals(e.optString("type")))retries=0;main.post(()->{if(session==s)receive(e);});}}}}catch(Exception ignored){}finally{if(c!=null)c.disconnect();if(stream==c)stream=null;}if(session!=s)return;main.post(()->{if(session==s){connected=false;stopMic();closePeers();participants=new JSONArray();status="Reconnecting";message="Connection interrupted. Microphone is off.";changed();}});try{Thread.sleep(Math.min(5000,600L*(1L<<Math.min(retries++,3))));}catch(InterruptedException e){return;}}}
    void reconnect(){if(session==null)return;endMic();message="Reconnecting audio…";HttpURLConnection c=stream;if(c!=null)new Thread(c::disconnect).start();changed();}
    private void scheduleReconnect(){long now=SystemClock.elapsedRealtime();if(now-lastReconnect<15000&&lastReconnect!=0)return;lastReconnect=now;Session s=session;main.postDelayed(()->{if(session==s)reconnect();},1500);}
    private void receive(JSONObject e){switch(e.optString("type")){case "state":participants=e.optJSONArray("participants");if(participants==null)participants=new JSONArray();locked=e.optBoolean("locked");JSONObject me=self();if(me==null){finishRoom("Room session ended.");return;}if(!connected){connected=true;status="Connected";message="";}if(!speaker(me)||(localOn&&!starting&&!me.optBoolean("active")))stopMic();syncPeers(me);changed();break;case "signal":signalIn(e);break;case "muted":stopMic();message="A host muted your microphone.";changed();break;case "ended":finishRoom(e.optString("reason","Room ended."));break;default:break;}}
    interface Result{void done(Exception error);}
    private void api(String path,JSONObject b,Result result){Session s=session;if(s==null){if(result!=null)result.done(new IOException("Not connected"));return;}requests.execute(()->{Exception error=null;try{if(session==s)post(path,b,s.token);}catch(Exception e){error=e;}Exception finalError=error;main.post(()->{if(session==s&&result!=null)result.done(finalError);});});}
    private JSONObject actionBody(String action,Object... extra){JSONObject b=obj(extra);try{b.put("action",action);}catch(JSONException e){throw new IllegalArgumentException(e);}return b;}
    void action(String action,Object... extra){api("action",actionBody(action,extra),e->{if(e!=null){message=safe(e);changed();}});}
    void leave(){Session s=session;if(s!=null){requests.execute(()->{try{post("action",obj("action","leave"),s.token);}catch(Exception ignored){}});}finishRoom("You left the room.");}
    void toggleMic(){if(localOn||starting)endMic();else startMic();}
    void startMic(){if(starting||localOn||!connected||!speaker(self()))return;if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED||!foregroundMic){message="Microphone permission is required to speak.";changed();return;}int v=++micVersion;starting=true;try{source=factory.createAudioSource(new MediaConstraints());mic=factory.createAudioTrack("freewalkie-audio",source);mic.setEnabled(false);for(Peer p:peers.values())attach(p);api("action",obj("action","active","value",true),e->{if(v!=micVersion)return;if(e!=null||!connected||!speaker(self())||mic==null){stopMic();action("active","value",false);message=e==null?"Microphone unavailable":safe(e);}else{starting=false;localOn=true;mic.setEnabled(true);message="";}changed();});}catch(Exception e){stopMic();message=safe(e);}changed();}
    void endMic(){boolean was=starting||localOn;stopMic();if(was&&session!=null)action("active","value",false);changed();}
    private void stopMic(){++micVersion;starting=false;localOn=false;if(mic!=null){mic.setEnabled(false);for(Peer p:peers.values())if(p.sender!=null)p.sender.setTrack(null,false);mic.dispose();mic=null;}if(source!=null){source.dispose();source=null;}}
    private void attach(Peer p){if(p.sender!=null)p.sender.setTrack(speaker(self())?mic:null,false);}
    void setPlayback(boolean value){muted=value;for(Peer p:peers.values())updateRemote(p);changed();}
    private void updateRemote(Peer p){JSONObject other=person(p.id);if(p.remote!=null)p.remote.setEnabled(!muted&&speaker(other)&&other.optBoolean("active"));}
    private void syncPeers(JSONObject me){Set<String> wanted=new HashSet<>();int mine=me.optInt("epoch");for(int i=0;i<participants.length();i++){JSONObject o=participants.optJSONObject(i);if(o==null||o.optString("id").equals(me.optString("id"))||!o.optBoolean("ready")||!me.optBoolean("ready")||(!speaker(o)&&!speaker(me)))continue;String id=o.optString("id");wanted.add(id);Peer p=peers.get(id);if(p!=null&&(p.epoch!=o.optInt("epoch")||p.mine!=mine)){closePeer(id);p=null;}if(p==null){try{p=makePeer(id,o.optInt("epoch"),mine,me.optString("id").compareTo(id)<0);}catch(Exception ex){message="Audio link unavailable.";scheduleReconnect();}}if(p!=null)updateRemote(p);}for(String id:new ArrayList<>(peers.keySet()))if(!wanted.contains(id))closePeer(id);}
    private PeerConnection.RTCConfiguration config()throws JSONException{Session s=session;List<PeerConnection.IceServer> servers=new ArrayList<>();JSONArray a=s.ice.getJSONArray("iceServers");for(int i=0;i<a.length();i++){JSONObject j=a.getJSONObject(i);Object urls=j.get("urls");List<String> list=new ArrayList<>();if(urls instanceof JSONArray){JSONArray arr=(JSONArray)urls;for(int k=0;k<arr.length();k++)list.add(arr.getString(k));}else list.add(String.valueOf(urls));PeerConnection.IceServer.Builder b=PeerConnection.IceServer.builder(list);if(j.has("username"))b.setUsername(j.getString("username"));if(j.has("credential"))b.setPassword(j.getString("credential"));servers.add(b.createIceServer());}PeerConnection.RTCConfiguration c=new PeerConnection.RTCConfiguration(servers);c.sdpSemantics=PeerConnection.SdpSemantics.UNIFIED_PLAN;c.iceTransportsType=s.relay?PeerConnection.IceTransportsType.RELAY:PeerConnection.IceTransportsType.ALL;return c;}
    private final class Peer implements PeerConnection.Observer {
        final String id;final int epoch,mine;PeerConnection pc;RtpSender sender;AudioTrack remote;boolean up,remoteSet;final ArrayList<IceCandidate> queue=new ArrayList<>();
        Peer(String id,int epoch,int mine){this.id=id;this.epoch=epoch;this.mine=mine;}
        boolean valid(){return peers.get(id)==this&&session!=null;}
        void run(Runnable r){main.post(()->{if(valid())r.run();});}
        @Override public void onSignalingChange(PeerConnection.SignalingState s){}
        @Override public void onIceConnectionChange(PeerConnection.IceConnectionState s){run(()->{up=s==PeerConnection.IceConnectionState.CONNECTED||s==PeerConnection.IceConnectionState.COMPLETED;if(s==PeerConnection.IceConnectionState.FAILED)scheduleReconnect();changed();});}
        @Override public void onIceConnectionReceivingChange(boolean b){}
        @Override public void onIceGatheringChange(PeerConnection.IceGatheringState s){}
        @Override public void onIceCandidate(IceCandidate c){run(()->signalOut(this,"candidate",obj("candidate",c.sdp,"sdpMid",c.sdpMid,"sdpMLineIndex",c.sdpMLineIndex)));}
        @Override public void onIceCandidatesRemoved(IceCandidate[] c){}
        @Override public void onAddStream(MediaStream s){}
        @Override public void onRemoveStream(MediaStream s){}
        @Override public void onDataChannel(DataChannel c){c.close();}
        @Override public void onRenegotiationNeeded(){}
        @Override public void onAddTrack(RtpReceiver r,MediaStream[] streams){MediaStreamTrack t=r.track();if(t instanceof AudioTrack){t.setEnabled(false);run(()->{remote=(AudioTrack)t;updateRemote(this);changed();});}}
        @Override public void onTrack(RtpTransceiver t){MediaStreamTrack tr=t.getReceiver().track();if(tr instanceof AudioTrack){tr.setEnabled(false);run(()->{remote=(AudioTrack)tr;updateRemote(this);changed();});}}
    }
    private Peer makePeer(String id,int epoch,int mine,boolean offer)throws JSONException{Peer p=new Peer(id,epoch,mine);p.pc=factory.createPeerConnection(config(),p);if(p.pc==null)throw new IllegalStateException("Peer connection unavailable");peers.put(id,p);if(offer){RtpTransceiver t=p.pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,new RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV));p.sender=t.getSender();attach(p);createDescription(p,true);}return p;}
    private void closePeer(String id){Peer p=peers.remove(id);if(p==null)return;if(p.remote!=null)p.remote.setEnabled(false);p.pc.close();p.pc.dispose();}
    private void closePeers(){for(String id:new ArrayList<>(peers.keySet()))closePeer(id);}
    private abstract static class Sdp implements SdpObserver {public void onCreateSuccess(SessionDescription d){}public void onSetSuccess(){}public void onCreateFailure(String e){}public void onSetFailure(String e){}}
    private void createDescription(Peer p,boolean offer){Sdp cb=new Sdp(){public void onCreateSuccess(SessionDescription d){p.run(()->p.pc.setLocalDescription(new Sdp(){public void onSetSuccess(){p.run(()->signalOut(p,"description",obj("type",d.type.canonicalForm(),"sdp",d.description)));}public void onSetFailure(String e){p.run(()->scheduleReconnect());}},d));}public void onCreateFailure(String e){p.run(()->scheduleReconnect());}};if(offer)p.pc.createOffer(cb,new MediaConstraints());else p.pc.createAnswer(cb,new MediaConstraints());}
    private void signalOut(Peer p,String key,JSONObject data){if(!p.valid())return;api("signal",obj("target",p.id,"epoch",p.mine,"targetEpoch",p.epoch,key,data),e->{if(e!=null&&p.valid()&&(!(e instanceof HttpError)||(((HttpError)e).status!=409&&((HttpError)e).status!=403)))scheduleReconnect();});}
    private void signalIn(JSONObject e){Peer p=peers.get(e.optString("from"));if(p==null||p.epoch!=e.optInt("epoch")||p.mine!=e.optInt("targetEpoch"))return;try{JSONObject d=e.optJSONObject("description"),c=e.optJSONObject("candidate");if(d!=null){SessionDescription.Type type=SessionDescription.Type.fromCanonicalForm(d.getString("type"));if(type!=SessionDescription.Type.OFFER&&type!=SessionDescription.Type.ANSWER)return;String sdp=d.getString("sdp");if(java.util.regex.Pattern.compile("(?m)^m=(?!audio\\s)").matcher(sdp).find())return;p.pc.setRemoteDescription(new Sdp(){public void onSetSuccess(){p.run(()->{p.remoteSet=true;for(IceCandidate candidate:p.queue)p.pc.addIceCandidate(candidate);p.queue.clear();if(type==SessionDescription.Type.OFFER){for(RtpTransceiver t:p.pc.getTransceivers()){if(t.getMediaType()==MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO){t.setDirection(RtpTransceiver.RtpTransceiverDirection.SEND_RECV);p.sender=t.getSender();break;}}if(p.sender==null){scheduleReconnect();return;}attach(p);createDescription(p,false);}});}public void onSetFailure(String err){p.run(()->scheduleReconnect());}},new SessionDescription(type,sdp));}else if(c!=null){IceCandidate candidate=new IceCandidate(c.isNull("sdpMid")?null:c.optString("sdpMid"),c.optInt("sdpMLineIndex",0),c.getString("candidate"));if(p.remoteSet)p.pc.addIceCandidate(candidate);else if(p.queue.size()<100)p.queue.add(candidate);}}catch(Exception ex){scheduleReconnect();}}
    private void finishRoom(String reason){++generation;session=null;joining=false;connected=false;stopMic();closePeers();HttpURLConnection c=stream;if(c!=null)new Thread(c::disconnect).start();participants=new JSONArray();code="";locked=false;muted=false;status="Ready";message=reason;releaseAudio();stopForeground(STOP_FOREGROUND_REMOVE);changed();stopSelf();}
    private void releaseAudio(){if(factory!=null){factory.dispose();factory=null;}if(wake!=null){if(wake.isHeld())wake.release();wake=null;}try{if(audio!=null&&audioConfigured){audio.setSpeakerphoneOn(previousSpeaker);audio.setMode(previousMode);audioConfigured=false;}}catch(Exception ignored){}foregroundMic=false;}
    @Override public void onDestroy(){destroying=true;++generation;Session s=session;session=null;if(s!=null)requests.execute(()->{try{post("action",obj("action","leave"),s.token);}catch(Exception ignored){}});HttpURLConnection c=stream;if(c!=null)new Thread(c::disconnect).start();stopMic();closePeers();releaseAudio();requests.shutdown();streams.shutdownNow();observers.clear();super.onDestroy();}
}
