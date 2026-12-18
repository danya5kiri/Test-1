package ru.civiccan.logger;

import android.app.Activity;
import android.graphics.*;
import android.view.View;
import android.content.*;
import android.os.*;
import android.view.WindowManager;
import android.widget.*;
import java.io.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.json.*;

public final class MainActivity extends Activity {
    private static final String TK="com.syu.ipc.IRemoteToolkit", MOD="com.syu.ipc.IRemoteModule", CB="com.syu.ipc.IModuleCallback";
    private static final long LIMIT=128L*1024*1024, DURATION=8L*60*60*1000;
    private static final int EXPORT=41;
    private final Handler ui=new Handler(Looper.getMainLooper());
    private final ExecutorService ipc=Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService disk=Executors.newSingleThreadScheduledExecutor();
    private final ExecutorService snapshotDisk=Executors.newSingleThreadExecutor();
    private volatile boolean snapshotBusy=false, shareBusy=false;
    private final ArrayBlockingQueue<String> pending=new ArrayBlockingQueue<>(2048);
    private final ConcurrentSkipListMap<Integer,String> live=new ConcurrentSkipListMap<>();
    private final AtomicLong events=new AtomicLong(), drops=new AtomicLong();
    private final AtomicInteger generation=new AtomicInteger();
    private volatile boolean recording, storageFailed;
    private boolean busy, bound;
    private volatile String status="Готов к записи";
    private volatile long started;
    private final Object parseLock=new Object();
    private final ArrayList<Integer> stream=new ArrayList<>();
    private volatile long lastRpmTime=0;
    private volatile int rpmEstimate=-1;
    private volatile long lastSpeedTime=0;
    private volatile int speedEstimate=-1, maxSpeed=-1;
    private Dashboard dashboard;
    private boolean night=false;
    private volatile double distanceKm=0, observedSeconds=0, lastSpeedExact=-1;
    private volatile int shownMaxRpm=-1;
    private float smoothRpm=-1;
    private long drawTime=0, nextBatterySample=0;
    private int androidMv=-1;
    private Button menu, theme, fuel, instruments, trip, diagnostics, update;
    private static final int PICK_UPDATE=84;
    private boolean updatePending=false, updateChecking=false;
    private HondaCloudSync cloud;
    private boolean releaseDownloading=false;
    private boolean releaseChecking=false;
    private String availableRelease="";
    private long checkedReleaseAt=0L;
    private android.net.ConnectivityManager.NetworkCallback releaseNetwork;
    private final Runnable releasePoll=new Runnable(){public void run(){if(foreground&&!isFinishing()&&!isDestroyed()){checkRelease(false);ui.postDelayed(this,30L*60*1000);}}};
    private final Runnable networkReleaseCheck=()->checkRelease(true);
    private HondaOfflineVoice offlineVoice;
    private File releaseFile;
    private static final int VOICE_PERMISSION=86;
    private android.app.AlertDialog voiceDialog;
    private TextView voiceStatus;
    private EditText voiceText;
    private Button voiceMic;
    private int page=0,cockpit=0;
    private Button trackNav;
    private boolean moduleG=false,moduleLive=true;
    private int techSheet=0;
    // Derived G values; no simulated readings. GPS course is only reliable in motion.
    private volatile double gLong=Double.NaN,gLat=Double.NaN;
    private volatile long gLongAt=0,gLatAt=0;
    private long gGpsAt=0;private double gGpsBearing=Double.NaN;
    private final Object dragLock=new Object();
    private int dragMode=0; // 1=0-100, 2=100-200, 3=403 m
    private String dragState="Не запущен";
    private double dragPrev=-1,dragDist=0,dragResult=-1,dragMaxGap=0;
    private long dragPrevAt=0,dragStart=0;
    private boolean dragReady=false;
    private final String[] dragNames={"0–100","100–200","1/4 mi","0–60 mph","60–130 mph","1/8 mi","1/2 mi","403 м"};
    private final double[] dragStarts={1,100,1,1,96.56064,1,1,1};
    private final double[] dragGoals={100,200,402.336,96.56064,209.21472,201.168,804.672,403};
    private final boolean[] dragDistance={false,false,true,false,false,true,true,true};
    private volatile JSONArray trackHistory=new JSONArray();
    private volatile JSONObject trackBests=new JSONObject();
    private int reportIndex=-1;
    private double dragPeak=0;
    private JSONArray dragTrace=new JSONArray();
    private final double[] splitSpeeds={60,96.56064,100,160,200,209.21472};
    private final double[] splitDistances={201.168,402.336,804.672};
    private final boolean[] splitSeen=new boolean[9];
    private String recordKey(String mode,String track,String gate,int direction){return mode.equals("LAP")?"LAP:"+track+":"+gate+":"+direction:mode;}
    private String timeLabel(double seconds){return seconds>0?fmt(seconds,2)+" s":"—";}
    private double bestFor(String mode){return trackBests.optDouble(mode,-1);}
    private JSONObject trackGateSetting(){try{return new JSONObject(getPreferences(MODE_PRIVATE).getString("gate:"+circuitTrack,"{}"));}catch(Exception e){return new JSONObject();}}
    private JSONArray lapTrace(long from,long to){
        JSONArray out=new JSONArray();long a=from-started,b=to-started;
        int n=circuitPoints.length(),first=0;while(first<n&&circuitPoints.optJSONObject(first).optLong("elapsed_ms")<a)first++;
        int end=first;while(end<n&&circuitPoints.optJSONObject(end).optLong("elapsed_ms")<=b)end++;
        int step=Math.max(1,(end-first+95)/96);
        try{for(int i=first;i<end;i+=step){JSONObject p=circuitPoints.optJSONObject(i);if(p.optDouble("accuracy_m",999)<0||p.optDouble("accuracy_m",999)>10)continue;JSONArray xy=new JSONArray();xy.put(p.optDouble("lat"));xy.put(p.optDouble("lon"));out.put(xy);}}catch(Exception ignored){}
        return out;
    }
    private String lapRecordLabel(){String prefix="LAP:"+circuitTrack+":"+trackGateSetting().toString()+":";double best=-1;JSONObject b=trackBests;for(Iterator<String> it=b.keys();it.hasNext();){String k=it.next();double v=b.optDouble(k,-1);if(k.startsWith(prefix)&&v>0&&(best<0||v<best))best=v;}return timeLabel(best);}
    private void saveTrackResult(String mode,double sec,JSONObject details){
        if(!Double.isFinite(sec)||sec<=0)return;
        synchronized(lastTrackLock){try{
                JSONObject entry=new JSONObject(details.toString());entry.put("mode",mode);entry.put("seconds_estimate",sec);entry.put("unix_ms",System.currentTimeMillis());
                String key=recordKey(mode,entry.optString("track",""),entry.optString("gate",""),entry.optInt("direction",0));JSONObject bests=new JSONObject(trackBests.toString());double previous=bests.optDouble(key,-1);
                boolean record=previous<0||sec<previous;entry.put("category_best",record?sec:previous);entry.put("new_record",record);
                if(record)bests.put(key,sec);
                JSONArray history=new JSONArray();JSONArray old=trackHistory;
                for(int i=Math.max(0,old.length()-299);i<old.length();i++)history.put(old.optJSONObject(i));history.put(entry);
                trackBests=bests;trackHistory=history;lastTrack=new LastTrack(mode,sec);
                getPreferences(MODE_PRIVATE).edit().putString("last_track_mode",mode).putString("last_track_seconds",Double.toString(sec)).putString("track_history_v2",history.toString()).putString("track_bests_v2",bests.toString()).apply();
            }catch(Exception ignored){}
        }
    }
    private void markSplits(double from,double to,double d0,double d1,long t0,long t1){
        try{for(int i=0;i<9;i++){
                double a=i<6?from:d0,b=i<6?to:d1,target=i<6?splitSpeeds[i]:splitDistances[i-6];
                if(!splitSeen[i]&&b>a&&a<target&&b>=target){
                    double f=(target-a)/(b-a),sec=(t0+f*(t1-t0)-dragStart)/1000.0;
                    if(sec>=0){JSONObject q=new JSONObject();q.put("label",i<6?(i==1?"60 mph":i==5?"130 mph":fmt(target,0)+" km/h"):(i==6?"1/8 mi":i==7?"1/4 mi":"1/2 mi"));q.put("seconds",sec);q.put("kmh",from+(to-from)*f);dragTrace.put(q);splitSeen[i]=true;}
                }
            }}catch(Exception ignored){}
    }
    private static final class LastTrack {
        final String mode; final double seconds;
        LastTrack(String m,double s){mode=m;seconds=s;}
    }
    private volatile LastTrack lastTrack=null;
    private final Object lastTrackLock=new Object();
    private void saveLastTrack(String mode,double seconds){saveTrackResult(mode,seconds,new JSONObject());}
    private void restoreLastTrack(){
        try{
            String m=getPreferences(MODE_PRIVATE).getString("last_track_mode","");
            double v=Double.parseDouble(getPreferences(MODE_PRIVATE).getString("last_track_seconds","-1"));
            if((m.equals("LAP")||Arrays.asList(dragNames).contains(m))&&Double.isFinite(v)&&v>0)lastTrack=new LastTrack(m,v);
            trackHistory=new JSONArray(getPreferences(MODE_PRIVATE).getString("track_history_v2","[]"));
            trackBests=new JSONObject(getPreferences(MODE_PRIVATE).getString("track_bests_v2","{}"));
        }catch(Exception ignored){}
    }
    private final JSONArray dragResults=new JSONArray();
    private boolean reverseRoute=false;
    private JSONArray referenceRoute=new JSONArray();
    private int routeIndex=-1;
    private long routeRunStart=0;
    private double routeResult=-1,referenceLength=0;
    private void resetNew(){
        gLong=gLat=Double.NaN;gLongAt=gLatAt=gGpsAt=0;gGpsBearing=Double.NaN;
        synchronized(dragLock){dragMode=0;dragState="Не запущен";dragResult=-1;dragStart=dragPrevAt=0;while(dragResults.length()>0)dragResults.remove(dragResults.length()-1);}
        routeIndex=-1;routeRunStart=0;routeResult=-1;
    }
    private void observeCanMotion(double kmh,long now){
        long dt=now-lastSpeedTime;
        if(lastSpeedExact>=0&&dt>=80&&dt<=2000){
            double v=(kmh-lastSpeedExact)/3.6/(dt/1000.0)/9.80665;
            if(Math.abs(v)<=3){gLong=Double.isFinite(gLong)&&now-gLongAt<2000?.55*gLong+.45*v:v;gLongAt=now;}else gLongAt=0;
        }else gLongAt=0;
        synchronized(dragLock){
            if(dragMode==0)return;
            int mode=dragMode-1;double limit=dragStarts[mode],goal=dragGoals[mode];boolean distance=dragDistance[mode];
            if(dragPrevAt>0&&(now<=dragPrevAt||now-dragPrevAt>1500)){dragState="Прерван: разрыв CAN";dragMode=0;return;}
            if(kmh<=limit)dragReady=true;
            if(dragPrevAt>0&&dragReady&&dragStart==0&&dragPrev<=limit&&kmh>limit){
                double f=(limit-dragPrev)/(kmh-dragPrev);dragStart=dragPrevAt+Math.round(f*(now-dragPrevAt));
                dragDist=(limit+kmh)/7.2*(now-dragStart)/1000.0;dragMaxGap=now-dragPrevAt;dragPeak=kmh;dragState="Замер идёт";
                markSplits(limit,kmh,0,dragDist,dragStart,now);
            }else if(dragStart>0&&dragPrevAt>0){
                double step=(dragPrev+kmh)/7.2*(now-dragPrevAt)/1000.0;dragMaxGap=Math.max(dragMaxGap,now-dragPrevAt);
                double f=-1;if(distance&&step>0&&dragDist+step>=goal)f=(goal-dragDist)/step;
                else if(!distance&&dragPrev<goal&&kmh>=goal&&kmh>dragPrev)f=(goal-dragPrev)/(kmh-dragPrev);
                double endFrac=f>=0&&f<=1?f:1,finishKmh=dragPrev+(kmh-dragPrev)*endFrac;long finishAt=dragPrevAt+Math.round(endFrac*(now-dragPrevAt));
                dragPeak=Math.max(dragPeak,finishKmh);markSplits(dragPrev,finishKmh,dragDist,dragDist+step*endFrac,dragPrevAt,finishAt);
                if(f>=0&&f<=1){
                    dragResult=(dragPrevAt+f*(now-dragPrevAt)-dragStart)/1000.0;dragState="Результат: "+fmt(dragResult,2)+" с • оценка CAN";
                    try{JSONObject q=row("track_measurement");q.put("mode",dragNames[mode]);q.put("seconds_estimate",dragResult);q.put("max_sample_gap_ms",dragMaxGap);q.put("start_kmh",limit);q.put("finish_kmh",finishKmh);q.put("max_kmh",dragPeak);q.put("distance_m",distance?goal:dragDist+step*f);q.put("splits",dragTrace);q.put("source","CAN speed; interpolation; no rollout; standing starts from 1 km/h");dragResults.put(q);enqueue(q);saveTrackResult(dragNames[mode],dragResult,q);}catch(Exception ignored){}dragMode=0;
                }else{dragDist+=step;if(kmh<1||now-dragStart>120000){dragMode=0;dragState="Прерван: остановка / тайм-аут";}}
            }
            dragPrev=kmh;dragPrevAt=now;
        }
    }
    private void armDrag(int mode){
        if(!recording||lastSpeedTime==0||SystemClock.elapsedRealtime()-lastSpeedTime>2000||speedEstimate!=0){Toast.makeText(this,"Настройка только на стоянке при CAN 0 км/ч",Toast.LENGTH_LONG).show();return;}
        dialog().setTitle("TRACK • "+dragNames[mode-1]).setMessage("Только закрытая площадка. Экспериментальный замер по скорости CAN; не сертифицированный хронометраж. Старт автоматически по порогу скорости; с места от 1 км/ч. Не эквивалент Dragy/GNSS 10 Гц. Не управляйте экраном в движении.").setNegativeButton("Отмена",null).setPositiveButton("Закрытая площадка / START",(d,w)->{
            if(!recording||speedEstimate!=0||SystemClock.elapsedRealtime()-lastSpeedTime>2000)return;
            synchronized(dragLock){dragMode=mode;dragState=dragStarts[mode-1]>1?"Ожидание "+fmt(dragStarts[mode-1],1)+" км/ч":"Ожидание начала движения";dragPrev=-1;dragPrevAt=dragStart=0;dragDist=0;dragResult=-1;dragReady=false;dragPeak=0;dragTrace=new JSONArray();Arrays.fill(splitSeen,false);}
        }).show();
    }
    private void cancelDrag(){synchronized(dragLock){if(dragMode!=0){dragState="Замер остановлен";dragMode=0;}}}
    private void observeGpsMotion(android.location.Location loc){
        long now=loc.getElapsedRealtimeNanos()/1000000L;
        if(!loc.hasAccuracy()||loc.getAccuracy()>15||!loc.hasSpeed()||loc.getSpeed()<3||!loc.hasBearing()||(Build.VERSION.SDK_INT>=26&&loc.hasBearingAccuracy()&&loc.getBearingAccuracyDegrees()>20)){gGpsAt=0;gLatAt=0;return;}
        double b=loc.getBearing();long dt=now-gGpsAt;
        if(gGpsAt>0&&dt>=300&&dt<=2500){double delta=(b-gGpsBearing+540)%360-180,v=loc.getSpeed()*Math.toRadians(delta)/(dt/1000.0)/9.80665;
            if(Math.abs(v)<=2.5){gLat=Double.isFinite(gLat)&&now-gLatAt<3000?.55*gLat+.45*v:v;gLatAt=now;}else gLatAt=0;
        }else if(dt>2500)gLatAt=0;
        if(dt>=300||gGpsAt==0){gGpsAt=now;gGpsBearing=b;}
    }
    private boolean gLongFresh(){return recording&&gLongAt>0&&SystemClock.elapsedRealtime()-gLongAt<1800;}
    private boolean gLatFresh(){return recording&&gLatAt>0&&SystemClock.elapsedRealtime()-gLatAt<3000;}
    private void loadRoute(){
        referenceRoute=new JSONArray();referenceLength=0;routeIndex=-1;routeRunStart=0;routeResult=-1;
        try{JSONObject q=new JSONObject(getPreferences(MODE_PRIVATE).getString("route18:"+circuitTrack,"{}"));JSONArray a=q.optJSONArray("points");if(a!=null)referenceRoute=a;referenceLength=q.optDouble("length_m",0);}catch(Exception ignored){}
    }
    private void saveRoute(){
        if(circuitActive||!recordedTrack.equals(circuitTrack)){Toast.makeText(this,"Сначала завершите GPS-проезд выбранной трассы",Toast.LENGTH_LONG).show();return;}
        try{JSONArray points=new JSONArray();JSONObject prev=null;double meters=0;int step=Math.max(1,(circuitPoints.length()+2999)/3000);
            for(int i=0;i<circuitPoints.length();i+=step){JSONObject q=circuitPoints.optJSONObject(i);if(q==null||q.optDouble("accuracy_m",999)>25||q.optDouble("accuracy_m",-1)<0)continue;
                if(prev!=null){float[] dist=new float[1];android.location.Location.distanceBetween(prev.getDouble("lat"),prev.getDouble("lon"),q.getDouble("lat"),q.getDouble("lon"),dist);if(dist[0]<2)continue;if(dist[0]>100){Toast.makeText(this,"Разрыв GPS: запишите маршрут заново",Toast.LENGTH_LONG).show();return;}meters+=dist[0];}
                JSONObject p=new JSONObject();p.put("lat",q.getDouble("lat"));p.put("lon",q.getDouble("lon"));points.put(p);prev=q;
            }
            if(points.length()<5||meters<50){Toast.makeText(this,"Недостаточно качественных GPS-точек",Toast.LENGTH_LONG).show();return;}
            JSONObject out=new JSONObject();out.put("points",points);out.put("length_m",meters);
            if(!getPreferences(MODE_PRIVATE).edit().putString("route18:"+circuitTrack,out.toString()).commit())throw new Exception();
            loadRoute();Toast.makeText(this,"Маршрут сохранён • "+fmt(meters/1000,2)+" км",Toast.LENGTH_LONG).show();
        }catch(Exception e){Toast.makeText(this,"Не удалось сохранить маршрут",Toast.LENGTH_LONG).show();}
    }
    private JSONObject routePoint(int i){return referenceRoute.optJSONObject(reverseRoute?referenceRoute.length()-1-i:i);}
    private double routeDist(android.location.Location l,int i){
        JSONObject p=routePoint(i);if(p==null)return 1e9;float[] d=new float[1];
        android.location.Location.distanceBetween(l.getLatitude(),l.getLongitude(),p.optDouble("lat"),p.optDouble("lon"),d);return d[0];
    }
    private void matchRoute(android.location.Location l,long t){
        if(referenceRoute.length()<5||lastGpsAccuracy<0||lastGpsAccuracy>15||routeResult>=0)return;
        if(routeIndex<0){if(routeDist(l,0)<=18){routeIndex=0;routeRunStart=t;}return;}
        int n=referenceRoute.length(),best=routeIndex;double d=routeDist(l,routeIndex);
        for(int i=routeIndex+1;i<Math.min(n,routeIndex+12);i++){double k=routeDist(l,i);if(k<d&&k<20){d=k;best=i;}}
        if(d>45){routeIndex=-1;routeRunStart=0;return;}
        routeIndex=best;if(best==n-1&&t-routeRunStart>3000)routeResult=(t-routeRunStart)/1000.0;
    }
    private void showTrackRecords(){
        StringBuilder b=new StringBuilder();for(String mode:dragNames)b.append(mode).append("   ").append(timeLabel(bestFor(mode))).append("\n");
        b.append("\nLAP • ").append(circuitTrack).append("   ").append(lapRecordLabel());
        dialog().setTitle("PERSONAL RECORDS • estimates").setMessage(b.toString()).setPositiveButton("OK",null).show();
    }
    private void showTrackHistory(){
        if(recording&&speedEstimate!=0){Toast.makeText(this,"История на стоянке",Toast.LENGTH_SHORT).show();return;}
        JSONArray h=trackHistory;int n=h.length();if(n==0){dialog().setTitle("TRACK HISTORY").setMessage("Нет завершённых измерений").setPositiveButton("OK",null).show();return;}
        String[] items=new String[n];for(int i=0;i<n;i++){JSONObject q=h.optJSONObject(n-1-i);items[i]=q.optString("mode")+"   "+timeLabel(q.optDouble("seconds_estimate",-1))+(q.optBoolean("new_record")?" • PB":"");}
        dialog().setTitle("TRACK HISTORY • estimates").setItems(items,(d,i)->{reportIndex=n-1-i;selectPage(11);}).setNeutralButton("Рекорды",(d,w)->showTrackRecords()).setNegativeButton("Закрыть",null).show();
    }
    private void trackActions(){
        if(recording&&(lastSpeedTime==0||speedEstimate!=0||SystemClock.elapsedRealtime()-lastSpeedTime>2000)){Toast.makeText(this,"Настройка на стоянке",Toast.LENGTH_SHORT).show();return;}
        String[] items={circuitActive?"STOP GPS":"START GPS", "Сохранить тестовый маршрут","Направление: "+(reverseRoute?"обратное":"прямое"),"Выбор трассы / старт-финиш","Создать свою трассу","Остановить замер скорости"};
        dialog().setTitle("TRACK • "+circuitTrack).setItems(items,(d,i)->{if(i==0){if(circuitActive)stopCircuit();else startCircuit();}if(i==1)saveRoute();if(i==2&&!circuitActive){reverseRoute=!reverseRoute;loadRoute();}if(i==3)showCircuit();if(i==4&&!circuitActive)addTrack();if(i==5)cancelDrag();}).show();
    }

    // Confirmed signal families; direction mapping and fuel scaling remain provisional.
    private volatile int turnRaw=-1,steerRaw=0,fuelRaw=-1;
    private volatile long turnAt=0,steerAt=0,fuelAt=0;
    private int fuelMin=256,fuelMax=-1,fuelSamples=0;
    private int badChecksum=0,badLength=0,discardedBytes=0;
    private final JSONArray rejectedFrames=new JSONArray();
    private IBinder obdModule;
    private Binder obdCallback;
    private final ArrayList<Integer> obdSubs=new ArrayList<>();
    private final int[] obdCodes={1000,1001};
    private final long[] obdCount=new long[2];
    private final String[] obdLast={"—","—"};
    private volatile String obdState="Не проверено";
    private void resetDeep(){
        synchronized(parseLock){turnRaw=-1;steerRaw=0;fuelRaw=-1;turnAt=steerAt=fuelAt=0;fuelMin=256;fuelMax=-1;fuelSamples=0;badChecksum=badLength=discardedBytes=0;
            while(rejectedFrames.length()>0)rejectedFrames.remove(rejectedFrames.length()-1);
            Arrays.fill(obdCount,0);Arrays.fill(obdLast,"—");obdState="Не проверено";
        }
    }
    private void rejectFrame(String why,int count){
        if(rejectedFrames.length()>=160)return;
        try{JSONObject j=row("rejected_frame");j.put("reason",why);JSONArray a=new JSONArray();for(int i=0;i<Math.min(count,Math.min(stream.size(),132));i++)a.put(stream.get(i));j.put("bytes",a);rejectedFrames.put(j);}catch(Exception ignored){}
    }
    private void observeDeep(int type,int len,int sub,long now){
        if(type==125&&len==2&&sub==1){turnRaw=stream.get(4);turnAt=now;}
        if(type==125&&len==3&&sub==8){steerRaw=(short)(stream.get(4)+256*stream.get(5));steerAt=now;}
        if(type==51&&len==6&&sub==3){int v=stream.get(4);fuelRaw=v;fuelAt=now;fuelSamples++;fuelMin=Math.min(fuelMin,v);fuelMax=Math.max(fuelMax,v);}
    }
    private String fuelRawText(){return fuelAt>0?String.valueOf(fuelRaw):"—";}
    private String steerText(){return recording&&steerAt>0&&SystemClock.elapsedRealtime()-steerAt<2000?String.valueOf(steerRaw):"—";}
    // Module 12 metadata only, as documented by FYT transport audit. No OBD poll.
    // Lookup and subscribe/unsubscribe only; no module cmd/get or serial access.
    private void subscribeObdMetadata(IBinder toolkit,int g){
        if(!recording||generation.get()!=g)return;
        try{
            Parcel p=Parcel.obtain(),r=Parcel.obtain();
            try{p.writeInterfaceToken(TK);p.writeInt(12);if(!toolkit.transact(1,p,r,0))throw new RemoteException("OBD unavailable");r.readException();obdModule=r.readStrongBinder();}finally{p.recycle();r.recycle();}
            if(obdModule==null||!MOD.equals(obdModule.getInterfaceDescriptor()))throw new RemoteException("OBD module mismatch");
            obdCallback=new Binder(){
                {attachInterface(null,CB);}
                @Override protected boolean onTransact(int t,Parcel data,Parcel reply,int flags)throws RemoteException{
                    if(t==INTERFACE_TRANSACTION){if(reply!=null)reply.writeString(CB);return true;}
                    if(t!=1)return super.onTransact(t,data,reply,flags);
                    try{data.enforceInterface(CB);int code=data.readInt();int[] ints=data.createIntArray();float[] fl=data.createFloatArray();String[] strings=data.createStringArray();
                        synchronized(parseLock){if(recording&&generation.get()==g&&(code==1000||code==1001)){
                            int i=code-1000;JSONArray a=new JSONArray(),f=new JSONArray(),lens=new JSONArray();
                            if(ints!=null)for(int v:ints)a.put(v);if(fl!=null)for(float v:fl)f.put(Float.isFinite(v)?(double)v:JSONObject.NULL);
                            if(strings!=null)for(String st:strings)lens.put(st==null?JSONObject.NULL:st.length());
                            JSONObject j=row("update");j.put("module",12);j.put("code",code);j.put("ints",ints==null?JSONObject.NULL:a);j.put("floats",fl==null?JSONObject.NULL:f);j.put("string_lengths",strings==null?JSONObject.NULL:lens);
                            obdCount[i]++;obdLast[i]=a.toString()+" / "+f.toString();enqueue(j);
                        }}
                    }catch(Exception e){if(recording&&generation.get()==g)note("obd_callback_error",e.getClass().getSimpleName());}
                    if(reply!=null)reply.writeNoException();return true;
                }
            };
            for(int code:obdCodes){if(!recording||generation.get()!=g)break;Parcel q=Parcel.obtain();try{q.writeInterfaceToken(MOD);q.writeStrongBinder(obdCallback);q.writeInt(code);q.writeInt(1);if(obdModule.transact(3,q,null,IBinder.FLAG_ONEWAY))obdSubs.add(code);}finally{q.recycle();}}
            obdState="Подписки: "+obdSubs.size()+" / 2";note("obd_probe",obdState);
        }catch(Exception e){obdState="Недоступно: "+e.getClass().getSimpleName();if(recording&&generation.get()==g)note("obd_probe",obdState);}
    }
    private void unsubscribeObdMetadata(){
        if(obdModule!=null&&obdCallback!=null)for(int code:obdSubs){Parcel p=Parcel.obtain();try{p.writeInterfaceToken(MOD);p.writeStrongBinder(obdCallback);p.writeInt(code);obdModule.transact(4,p,null,IBinder.FLAG_ONEWAY);}catch(Exception ignored){}finally{p.recycle();}}
        obdSubs.clear();obdModule=null;obdCallback=null;
    }
    private JSONObject deepReport()throws JSONException{
        JSONObject j=row("deep_telemetry");synchronized(parseLock){
            j.put("turn_mask_7d_01",turnAt>0?turnRaw:JSONObject.NULL);j.put("steering_signed_le16_7d_08",steerAt>0?steerRaw:JSONObject.NULL);
            j.put("fuel_33_03_byte1_last",fuelSamples>0?fuelRaw:JSONObject.NULL);j.put("fuel_33_03_samples",fuelSamples);j.put("fuel_min",fuelSamples>0?fuelMin:JSONObject.NULL);j.put("fuel_max",fuelSamples>0?fuelMax:JSONObject.NULL);
            j.put("bad_checksum",badChecksum);j.put("bad_length",badLength);j.put("discarded_bytes",discardedBytes);j.put("rejected_examples",rejectedFrames);
            JSONArray a=new JSONArray();for(int i=0;i<2;i++){JSONObject q=new JSONObject();q.put("module",12);q.put("code",obdCodes[i]);q.put("samples",obdCount[i]);q.put("last_arrays",obdLast[i]);a.put(q);}j.put("obd_metadata",a);j.put("obd_status",obdState);
        }
        j.put("note","Steering raw units; indicator directions provisional; fuel raw not percent/liters; OBD metadata not pressure or proof of hardware. Rejected frames not decoded as measurements. No vehicle requests.");return j;
    }

    // Named update constants found in the user's OEM canbus APK, NOT a proven
    // mapping for the installed Raise profile. Existing module 7 register only.
    private static final int[] OEM_CODES={179,180,181,207,230,231,326,149,151,144,145,327};
    private static final String[] OEM_LABELS={"OIL LIFE UNIT","OIL LIFE P/N","OIL LIFE RAW","VOLTAGE RAW","OUTSIDE TEMP","GEAR RAW","RANGE RAW","SPEED XP","RPM XP","SPEED WC","RPM WC","HANDBRAKE"};
    private final long[] oemTime=new long[OEM_CODES.length],oemCount=new long[OEM_CODES.length],oemChanges=new long[OEM_CODES.length];
    private final int[] oemLast=new int[OEM_CODES.length],oemMin=new int[OEM_CODES.length],oemMax=new int[OEM_CODES.length];
    private void resetOem(){synchronized(parseLock){Arrays.fill(oemTime,0);Arrays.fill(oemCount,0);Arrays.fill(oemChanges,0);}}
    private void observeOem(int code,int[] values,long now){
        if(values==null||values.length!=1)return;
        for(int i=0;i<OEM_CODES.length;i++)if(code==OEM_CODES[i]){
            int v=values[0];if(oemCount[i]==0){oemMin[i]=v;oemMax[i]=v;}else{if(oemLast[i]!=v)oemChanges[i]++;oemMin[i]=Math.min(oemMin[i],v);oemMax[i]=Math.max(oemMax[i],v);}
            oemCount[i]++;oemTime[i]=now;oemLast[i]=v;break;
        }
    }
    private JSONObject oemReport()throws JSONException{
        JSONObject j=row("oem_channels");JSONArray a=new JSONArray();
        synchronized(parseLock){for(int i=0;i<OEM_CODES.length;i++){
            JSONObject q=new JSONObject();q.put("event",OEM_CODES[i]);q.put("oem_name",OEM_LABELS[i]);q.put("source_profile",(i==3||i==9||i==10)?"Callback_0321_WC2_Honda_AllCom":"Callback_0298_XP1_2015SIYU_CRV");
            q.put("samples",oemCount[i]);q.put("changes",oemChanges[i]);q.put("last",oemCount[i]>0?oemLast[i]:JSONObject.NULL);q.put("min",oemCount[i]>0?oemMin[i]:JSONObject.NULL);q.put("max",oemCount[i]>0?oemMax[i]:JSONObject.NULL);a.put(q);
        }}
        j.put("channels",a);j.put("verified_for_Raise",false);j.put("note","Stock APK constants only; profile applicability, unit and meaning must be verified. Zero or one initial callback does not prove a signal. No get/cmd.");return j;
    }

    // Raw comparison only. Same validated incoming frames, no additional IPC.
    private static final String[] LAB_NAMES={"A  33/01 BE16","B  24 B1","C  7D/01 B1","D  D0 B0","E  29 S12","F  7D/08 S16"};
    private static final String[] LAB_HINTS={"Вероятно расход","Связан с поворотником","Поворотники • проверено","Неизвестный статус","Реагирует на R","Руль • проверено"};
    private static final int LAB_N=80;
    private final int[][] labHistory=new int[6][LAB_N];
    private final long[] labAt=new long[6];
    private final int[] labLast=new int[6],labMin=new int[6],labMax=new int[6],labHead=new int[6],labSize=new int[6];
    private void resetLab(){synchronized(parseLock){Arrays.fill(labAt,0);Arrays.fill(labHead,0);Arrays.fill(labSize,0);}}
    private void labSample(int i,int v,long now){
        if(labSize[i]==0){labMin[i]=v;labMax[i]=v;}else{labMin[i]=Math.min(labMin[i],v);labMax[i]=Math.max(labMax[i],v);}
        labLast[i]=v;labAt[i]=now;labHistory[i][labHead[i]]=v;labHead[i]=(labHead[i]+1)%LAB_N;labSize[i]=Math.min(LAB_N,labSize[i]+1);
    }
    private void observeLab(int type,int len,int sub,long now){
        if(type==51&&len==15&&sub==1)labSample(0,256*stream.get(5)+stream.get(6),now);
        else if(type==36&&len==2)labSample(1,stream.get(4),now);
        else if(type==125&&len==2&&sub==1)labSample(2,stream.get(4),now);
        else if(type==208&&len==2)labSample(3,stream.get(3),now);
        else if(type==41&&len==2){int a=(stream.get(3)+256*stream.get(4))&4095;labSample(4,a>=2048?a-4096:a,now);}
        else if(type==125&&len==3&&sub==8)labSample(5,(short)(stream.get(4)+256*stream.get(5)),now);
    }
    private JSONObject labReport()throws JSONException{
        JSONObject j=row("boost_lab");JSONArray a=new JSONArray();synchronized(parseLock){for(int i=0;i<6;i++){JSONObject q=new JSONObject();q.put("name",LAB_NAMES[i]);q.put("hint",LAB_HINTS[i]);q.put("last",labSize[i]>0?labLast[i]:JSONObject.NULL);q.put("min",labSize[i]>0?labMin[i]:JSONObject.NULL);q.put("max",labSize[i]>0?labMax[i]:JSONObject.NULL);a.put(q);}}
        j.put("channels",a);j.put("verified_boost",false);j.put("note","A is likely instantaneous economy; B-D status controls; E-F likely steering. Values are raw, never bar. Full timeline is in main log and BOOST-test files.");return j;
    }

    private LinearLayout navBar;
    private final Object boostTestLock=new Object();
    private final ArrayList<BoostWindow> boostTests=new ArrayList<>();
    private BoostWindow activeBoost;
    private static final long BOOST_DURATION=5000, BOOST_PRE=2000;
    private static final class BoostWindow {
        int id;long start,end,dropStart,dropEnd;String reason="running",reference="";
        BoostWindow(int i,long t,long d){id=i;start=t;end=t+BOOST_DURATION;dropStart=d;dropEnd=d;}
    }
    private void startBoostTest(){
        if(!recording||storageFailed){Toast.makeText(this,"Сначала начните обычную запись CAN",Toast.LENGTH_SHORT).show();return;}
        synchronized(boostTestLock){
            if(activeBoost!=null)return;
            if(boostTests.size()>=12){Toast.makeText(this,"12 тестов за сессию. Сохраните ZIP.",Toast.LENGTH_SHORT).show();return;}
            long t=SystemClock.elapsedRealtime()-started;
            BoostWindow w=new BoostWindow(boostTests.size()+1,t,drops.get());boostTests.add(w);activeBoost=w;
            boostMarker("boost_test_start",w,t);
            ui.postDelayed(()->{synchronized(boostTestLock){if(activeBoost==w)finishBoostTest("complete");}dashboard.invalidate();},BOOST_DURATION);
        }
        dashboard.invalidate();
    }
    private void boostMarker(String kind,BoostWindow w,long t){
        try{JSONObject j=row(kind);j.put("elapsed_ms",t);j.put("test_id",w.id);j.put("start_elapsed_ms",w.start);j.put("end_elapsed_ms",w.end);j.put("reason",w.reason);j.put("queue_drops",drops.get());enqueue(j);}catch(Exception ignored){}
    }
    private void finishBoostTest(String reason){
        synchronized(boostTestLock){BoostWindow w=activeBoost;if(w==null)return;long now=SystemClock.elapsedRealtime()-started;
            w.end=Math.min(w.end,Math.max(w.start,now));w.reason=now>=w.start+BOOST_DURATION?"complete":reason;w.dropEnd=drops.get();activeBoost=null;boostMarker("boost_test_end",w,w.end);
        }
    }
    private String boostState(){
        synchronized(boostTestLock){return activeBoost==null?(boostTests.isEmpty()?"ГОТОВ К ТЕСТУ":"СОХРАНЕНО В СЕССИИ"):("ЗАПИСЬ  "+fmt(Math.max(0,activeBoost.end-(SystemClock.elapsedRealtime()-started))/1000.0,1)+" с");}
    }
    private void boostReference(){
        synchronized(boostTestLock){if(activeBoost!=null||boostTests.isEmpty())return;}
        if(recording&&(lastSpeedTime==0||SystemClock.elapsedRealtime()-lastSpeedTime>2000||speedEstimate!=0)){Toast.makeText(this,"Ввод эталона только на стоянке",Toast.LENGTH_SHORT).show();return;}
        EditText t=new EditText(this);t.setHint("Например: максимум 1–2 деления");
        dialog().setTitle("Штатная шкала BOOST • последний тест").setView(t).setNegativeButton("Отмена",null).setPositiveButton("Сохранить",(d,w)->{synchronized(boostTestLock){if(!boostTests.isEmpty()&&activeBoost==null){BoostWindow x=boostTests.get(boostTests.size()-1);x.reference=t.getText().toString().trim();try{JSONObject j=row("boost_test_reference");j.put("test_id",x.id);j.put("reference",x.reference);if(recording)enqueue(j);}catch(Exception ignored){}}}}).show();
    }
    private void writeBoostWindows(File log,java.util.zip.ZipOutputStream out)throws Exception{
        ArrayList<BoostWindow> windows;
        synchronized(boostTestLock){windows=new ArrayList<>(boostTests);}
        for(BoostWindow w:windows){
            out.putNextEntry(new java.util.zip.ZipEntry(String.format(Locale.US,"BOOST-test-%02d.jsonl",w.id)));
            JSONObject h=new JSONObject();h.put("type","boost_test_window");h.put("source_log",log.getName());h.put("test_id",w.id);h.put("start_elapsed_ms",w.start);h.put("end_elapsed_ms",w.end);h.put("pre_trigger_ms",BOOST_PRE);h.put("duration_ms",w.end-w.start);h.put("reason",w.reason);h.put("reference",w.reference);h.put("queue_drops_delta",Math.max(0,w.dropEnd-w.dropStart));h.put("note","Manual trigger; samples are raw observations, not verified boost.");
            out.write((h.toString()+"\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));long n=0;
            try(BufferedReader br=new BufferedReader(new InputStreamReader(new FileInputStream(log),java.nio.charset.StandardCharsets.UTF_8))){
                String line;while((line=br.readLine())!=null){try{JSONObject j=new JSONObject(line);long t=j.optLong("elapsed_ms",-1);if(t>=Math.max(0,w.start-BOOST_PRE)&&t<=w.end){out.write((line+"\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));n++;}}catch(JSONException ignored){}}
            }
            JSONObject f=new JSONObject();f.put("type","boost_test_summary");f.put("rows",n);f.put("main_log_storage_error",storageFailed);out.write((f.toString()+"\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));out.closeEntry();
        }
    }

    private Button technical;
    private static final int GPS_SPEED_PERMISSION=73;
    private android.location.LocationListener speedListener;
    private android.location.LocationManager speedManager;
    private float gpsKmh=Float.NaN,gpsAccuracy=Float.NaN;
    private long gpsSpeedAt=0;
    private final String[] techNames={"Масло ДВС","Двигатель","CVT • HCF-2","Антифриз","Тормозная жидкость","Передние колодки","Задние колодки","Передние диски","Задние диски","Шины","АКБ","Свечи / фильтры"};
    private final String[] techNotes={"Oil Life • сверять со штатной приборкой; не позднее 1 года после замены (JDM руководство)","Диагностика по состоянию, без фиксированного ресурса","Maintenance Minder 3; интервал по сервисной книжке","Maintenance Minder 5; интервал по сервисной книжке","Ориентир 3 года по руководству US Civic 2018; сверить рынок","Осмотр / толщина накладок, не расчёт износа","Осмотр / толщина накладок, не расчёт износа","Измерить толщину, сверить MIN TH","Измерить толщину, сверить MIN TH","Протектор, давление, возраст и повреждения","Проверка заряда и состояния; вольтаж не равен ресурсу","Maintenance Minder 4 / 2; сверить сервисную книжку"};
    // Optional bundled, user-specific recovery asset supplied only in the signed local release.
    private void restoreInitialLedger(){
        android.content.SharedPreferences pref=getPreferences(MODE_PRIVATE);
        if(pref.getBoolean("tech_init_v1",false))return;
        android.content.SharedPreferences.Editor ed=pref.edit();
        if(!pref.contains("fuel_history_v1")){
            try(InputStream in=getAssets().open("fuel_recovery.json");ByteArrayOutputStream out=new ByteArrayOutputStream()){
                byte[] b=new byte[4096];int n;while((n=in.read(b))!=-1){if(out.size()+n>100000)throw new IOException("limit");out.write(b,0,n);}
                JSONObject j=new JSONObject(out.toString("UTF-8"));JSONArray entries=j.getJSONArray("entries");
                if(entries.length()>0&&entries.length()<=100){for(int i=0;i<entries.length();i++){JSONObject q=entries.getJSONObject(i);q.getDouble("liters");q.getDouble("odometer_km");q.getDouble("tracked_km");q.getBoolean("full");}
                    double km=j.getDouble("tracked_distance_km_estimate");if(!Double.isFinite(km)||km<0)throw new IOException("distance");
                    ed.putString("fuel_history_v1",entries.toString()).putLong("fuel_tracked_bits",Double.doubleToLongBits(km));double rate=j.optDouble("estimate_rate",-1);if(rate>0&&rate<=100)ed.putFloat("fuel_last_teyes_rate",(float)rate);
                    ed.putFloat("tech_odo_tracked",(float)km);
                }
            }catch(Exception ignored){}
        }
        ed.putBoolean("tech_init_v1",true).commit();
        if(!pref.contains("tech_odo_tracked"))pref.edit().putFloat("tech_odo_tracked",(float)trackedKm()).apply();
    }
    private void applyTechnicalBaseline(){
        android.content.SharedPreferences pref=getPreferences(MODE_PRIVATE);if(pref.getBoolean("tech_review_170",false))return;
        android.content.SharedPreferences.Editor ed=pref.edit();
        for(int i=1;i<techNames.length;i++){if(!pref.contains("tech_note_"+i)&&!pref.contains("tech_due_"+i))ed.putString("tech_note_"+i,"OK • осмотр");}
        ed.putBoolean("tech_review_170",true).apply();
    }
    private double currentOdoEstimate(){
        synchronized(fuelLock){
            double tracked=trackedKm()+Math.max(0,distanceKm-fuelCheckpoint);
            double best=getPreferences(MODE_PRIVATE).getFloat("tech_odo",54731),at=getPreferences(MODE_PRIVATE).getFloat("tech_odo_tracked",-1);
            try{JSONArray a=fuelRows();if(a.length()>0){JSONObject last=a.getJSONObject(a.length()-1);double base=last.getDouble("tracked_km");if(base>=at){best=last.getDouble("odometer_km");at=base;}}}catch(Exception ignored){}
            if(at<0)at=tracked;
            return best+Math.max(0,tracked-at);
        }
    }
    private JSONArray techHistory(){try{return new JSONArray(getPreferences(MODE_PRIVATE).getString("tech_history","[]"));}catch(Exception e){return new JSONArray();}}
    private double oilRemaining(){return getPreferences(MODE_PRIVATE).getFloat("tech_due_0",58031)-(currentOdoEstimate());}
    private JSONObject technicalReport()throws JSONException{JSONObject j=new JSONObject();j.put("odometer_estimate_km",currentOdoEstimate());j.put("oil_life_remaining_estimate_km",Math.max(0,oilRemaining()));j.put("oil_source","manual service target; estimate from logged distance");j.put("baseline_source","User confirmed technical inspection; OK is manual status, not sensor measurement or wear percentage");JSONArray rows=new JSONArray();for(int i=0;i<techNames.length;i++){JSONObject q=new JSONObject();q.put("name",techNames[i]);q.put("due_odo_km",getPreferences(MODE_PRIVATE).getFloat("tech_due_"+i,i==0?58031:-1));q.put("note",getPreferences(MODE_PRIVATE).getString("tech_note_"+i,""));rows.put(q);}j.put("entries",rows);j.put("history",techHistory());return j;}
    private String oilLabel(){return fmt(Math.max(0,oilRemaining()),0)+" км";}
    private String techValue(int i){
        android.content.SharedPreferences pref=getPreferences(MODE_PRIVATE);
        float due=pref.getFloat("tech_due_"+i,i==0?58031:-1);
        String condition=pref.getString("tech_note_"+i,"");
        if(due>=0){double remain=due-currentOdoEstimate();return remain>=0?fmt(remain,0)+" км":("Просрочено "+fmt(-remain,0)+" км");}
        return condition.isEmpty()?"Не проверено":condition;
    }
    private void techEdit(int i){
        if(recording&&speedEstimate>2&&SystemClock.elapsedRealtime()-lastSpeedTime<2000){Toast.makeText(this,"Настройка на стоянке",Toast.LENGTH_SHORT).show();return;}
        LinearLayout form=new LinearLayout(this);form.setOrientation(1);form.setPadding(dp(18),dp(8),dp(18),dp(8));
        form.addView(txt(techNotes[i],14,night?0xffd0d0d0:0xff333333));
        EditText due=new EditText(this);due.setSingleLine(true);due.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);due.setHint("Следующее ТО, одометр км");
        float existing=getPreferences(MODE_PRIVATE).getFloat("tech_due_"+i,i==0?58031:-1);if(existing>=0)due.setText(fmt(existing,0));form.addView(due);
        EditText note=new EditText(this);note.setHint("Дата / состояние / толщина / выполненные работы");note.setText(getPreferences(MODE_PRIVATE).getString("tech_note_"+i,""));form.addView(note);
        dialog().setTitle(techNames[i]).setView(form).setNegativeButton("Отмена",null).setNeutralButton("История",(d,w)->showTechHistory(i)).setPositiveButton("Сохранить",(d,w)->{
            try{String v=due.getText().toString().trim();float k=v.isEmpty()?-1:Float.parseFloat(v);if(!Float.isFinite(k)||k>2000000||k< -1)throw new Exception();
                String memo=note.getText().toString().trim();JSONArray history=techHistory();if(history.length()>=3000)throw new IOException("История заполнена");JSONObject q=new JSONObject();q.put("component",i);q.put("date",new SimpleDateFormat("yyyy-MM-dd HH:mm",Locale.US).format(new Date()));q.put("odometer_estimate_km",currentOdoEstimate());q.put("next_service_odo_km",k);q.put("note",memo);history.put(q);if(!getPreferences(MODE_PRIVATE).edit().putFloat("tech_due_"+i,k).putString("tech_note_"+i,memo).putString("tech_history",history.toString()).commit())throw new IOException("storage");dashboard.invalidate();
            }catch(Exception e){Toast.makeText(this,"Проверьте пробег",Toast.LENGTH_SHORT).show();}
        }).show();
    }
    private void showTechHistory(int i){
        JSONArray a=techHistory();StringBuilder b=new StringBuilder();int count=0;
        for(int n=a.length()-1;n>=0&&count<30;n--){JSONObject q=a.optJSONObject(n);if(q==null||q.optInt("component",-1)!=i)continue;count++;b.append(q.optString("date")).append(" • ").append(fmt(q.optDouble("odometer_estimate_km",0),0)).append(" км (оценка)\n").append(q.optString("note")).append("\n\n");}
        ScrollView sc=new ScrollView(this);sc.addView(txt(count==0?"Нет записей":b.toString(),15,night?0xffeeeeee:0xff222222));dialog().setTitle(techNames[i]+" • история").setView(sc).setPositiveButton("OK",null).show();
    }
    private void editTechOdo(){
        EditText t=new EditText(this);t.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);t.setText(fmt(currentOdoEstimate(),0));
        dialog().setTitle("Фактический одометр • км").setView(t).setNegativeButton("Отмена",null).setPositiveButton("Сохранить",(d,w)->{
            try{float v=Float.parseFloat(t.getText().toString());if(!Float.isFinite(v)||v<0||v>2000000)throw new Exception();checkpointFuel(true);getPreferences(MODE_PRIVATE).edit().putFloat("tech_odo",v).putFloat("tech_odo_tracked",(float)trackedKm()).apply();dashboard.invalidate();}catch(Exception e){Toast.makeText(this,"Проверьте одометр",Toast.LENGTH_SHORT).show();}
        }).show();
    }
    private boolean gpsFresh(){return Float.isFinite(gpsKmh)&&SystemClock.elapsedRealtime()-gpsSpeedAt<2500;}
    private void configureSpeedGps(){
        boolean enabled=getPreferences(MODE_PRIVATE).getBoolean("gps_speed_enabled",false);
        dialog().setTitle("GPS • скорость").setMessage(enabled?"GPS включён для записей поездок. В журнале только скорость и точность, без координат.":"Включить независимое измерение скорости GPS? Координаты сохраняются только в отдельно запущенном CIRCUIT.").setNegativeButton("Отмена",null).setPositiveButton(enabled?"Выключить":"Включить",(d,w)->{
            if(enabled){getPreferences(MODE_PRIVATE).edit().putBoolean("gps_speed_enabled",false).apply();stopSpeedGps();}
            else{getPreferences(MODE_PRIVATE).edit().putBoolean("gps_speed_enabled",true).apply();if(checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)!=android.content.pm.PackageManager.PERMISSION_GRANTED)requestPermissions(new String[]{android.Manifest.permission.ACCESS_FINE_LOCATION,android.Manifest.permission.ACCESS_COARSE_LOCATION},GPS_SPEED_PERMISSION);else startSpeedGps();}
        }).show();
    }
    private void startSpeedGps(){
        if(!recording||speedListener!=null||!getPreferences(MODE_PRIVATE).getBoolean("gps_speed_enabled",false)||checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)!=android.content.pm.PackageManager.PERMISSION_GRANTED)return;
        try{speedManager=(android.location.LocationManager)getSystemService(LOCATION_SERVICE);if(speedManager==null||!speedManager.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER))return;
            speedListener=new android.location.LocationListener(){public void onLocationChanged(android.location.Location l){
                if(!recording||!l.hasSpeed()||!l.hasAccuracy()||l.getAccuracy()>25)return;
                float k=l.getSpeed()*3.6f;if(!Float.isFinite(k)||k<0||k>300)return;
                gpsKmh=k;gpsAccuracy=l.getAccuracy();gpsSpeedAt=SystemClock.elapsedRealtime();observeGpsMotion(l);
                try{JSONObject j=row("gps_speed");j.put("kmh",k);j.put("position_accuracy_m",gpsAccuracy);if(Build.VERSION.SDK_INT>=26&&l.hasSpeedAccuracy())j.put("speed_accuracy_kmh",l.getSpeedAccuracyMetersPerSecond()*3.6f);enqueue(j);}catch(Exception ignored){}
            }public void onStatusChanged(String p,int s,Bundle b){}public void onProviderEnabled(String p){}public void onProviderDisabled(String p){gpsKmh=Float.NaN;}};
            speedManager.requestLocationUpdates(android.location.LocationManager.GPS_PROVIDER,0,0,speedListener,Looper.getMainLooper());
        }catch(Exception e){stopSpeedGps();}
    }
    private void stopSpeedGps(){if(speedManager!=null&&speedListener!=null)try{speedManager.removeUpdates(speedListener);}catch(Exception ignored){}speedListener=null;gpsKmh=Float.NaN;gpsSpeedAt=0;}

    private static final int GRAPH_N=120;
    private final float[] graphRpm=new float[GRAPH_N],graphSpeed=new float[GRAPH_N],graphCan=new float[GRAPH_N];
    private int graphHead=0,graphSize=0;
    private long graphTime=0,graphFrames=0;
    private JSONObject visualFuel=new JSONObject();
    private void sampleGraphs(){
        if(!recording)return;
        long now=SystemClock.elapsedRealtime(),n=frames.get();
        if(graphTime!=0&&now-graphTime<450)return;
        graphRpm[graphHead]=lastRpmTime>0&&now-lastRpmTime<2000?rpmEstimate:Float.NaN;
        graphSpeed[graphHead]=lastSpeedTime>0&&now-lastSpeedTime<2000?speedEstimate:Float.NaN;
        graphCan[graphHead]=graphTime==0?Float.NaN:Math.max(0,n-graphFrames)*1000f/(now-graphTime);
        graphTime=now;graphFrames=n;graphHead=(graphHead+1)%GRAPH_N;graphSize=Math.min(GRAPH_N,graphSize+1);
    }
    private void refreshVisualFuel(){try{visualFuel=fuelReport();}catch(Exception ignored){}}

    private FrameLayout stage;
    private IntroView intro;
    private final Object fuelLock=new Object();
    private double fuelCheckpoint=0;
    private long nextFuelCheckpoint=0;
    private LinearLayout root;
    private final ConcurrentHashMap<Integer,Integer> tripValues=new ConcurrentHashMap<>();
    private final TreeMap<String,Signal> signals=new TreeMap<>();
    private final TreeMap<String,NumericField> numericFields=new TreeMap<>();
    private static final class NumericField {
        long n,changes,firstMs,lastMs;double min=Double.POSITIVE_INFINITY,max=Double.NEGATIVE_INFINITY,first,last;
        final Corr rpm=new Corr(),speed=new Corr(),time=new Corr();
        void add(double v,long t,int r,int sp){if(!Double.isFinite(v))return;if(n==0){first=v;firstMs=t;}else if(v!=last)changes++;n++;last=v;lastMs=t;min=Math.min(min,v);max=Math.max(max,v);if(r>=0)rpm.add(v,r);if(sp>=0)speed.add(v,sp);time.add(v,t/1000.0);}
    }
    private static final int GPS_PERMISSION=72;
    private android.location.LocationManager gpsManager;
    private android.location.LocationListener gpsListener;
    private boolean circuitActive=false;
    private String circuitTrack="Змеинка • Владивосток", recordedTrack="";
    private final Object circuitLock=new Object();
    private JSONArray circuitPoints=new JSONArray(),circuitLaps=new JSONArray();
    private JSONObject circuitGate;
    private long circuitStart=0,lapStart=0;
    private int lapDirection=0;
    private double lapDistance=0,lapBest=-1,lastGpsAccuracy=-1;
    private android.location.Location previousGps;
    private android.app.AlertDialog circuitDialog;
    private TextView circuitState;
    private final TreeMap<String,TempField> tempFields=new TreeMap<>();
    private static final int TEMP_BINS=91;
    private static final class TempField {
        final double[] sum=new double[TEMP_BINS];
        final int[] count=new int[TEMP_BINS];
        long samples;double min=Double.POSITIVE_INFINITY,max=Double.NEGATIVE_INFINITY;
        void add(int b,double x){if(b<0||b>=TEMP_BINS)return;sum[b]+=x;count[b]++;samples++;min=Math.min(min,x);max=Math.max(max,x);}
        double score(){
            int bins=0,up=0,down=0;double first=0,last=0;
            for(int i=0;i<TEMP_BINS;i++){if(count[i]==0)continue;double v=sum[i]/count[i];if(bins==0)first=v;else{if(v>last)up++;if(v<last)down++;}last=v;bins++;}
            if(bins<4||samples<8||max<=min||last==first)return 0;
            double direction=last>first?1:-1;
            return Math.abs(last-first)/(max-min)*Math.max(0,direction*(up-down))/(bins-1)*Math.min(1,(bins-1)/8.0);
        }
    }
    private long tempEngineStart=0;
    private final TreeMap<String,BoostField> boostFields=new TreeMap<>();
    private final ArrayDeque<Motion> motion=new ArrayDeque<>();
    private long motionAt=0, boostRiseCount=0;
    private static final int[] BOOST_LAGS={0,500,1000,1500};
    private static final class Motion {
        final long t;final int rpm;final double speed;
        Motion(long t,int rpm,double speed){this.t=t;this.rpm=rpm;this.speed=speed;}
    }
    private static final class BoostField {
        long n,changes,t,last,min=Long.MAX_VALUE,max=Long.MIN_VALUE;
        long rises,falls,stationaryRises,movingPairs;
        final Corr[] lag={new Corr(),new Corr(),new Corr(),new Corr()};
        final Corr accel=new Corr();
        double rank(){double best=0;for(Corr c:lag){double v=c.r();if(!Double.isNaN(v))best=Math.max(best,Math.abs(v));}return best;}
    }
    private static final String[] PACKAGES={"com.syu.canbus","com.syu.ms","com.syu.carinfo"};
    private final AtomicLong frames=new AtomicLong();
    private long written;
    private File currentFile, exportFile;
    private volatile File latestBundle;
    private volatile String latestBundlePath;
    private boolean foreground;
    private BufferedOutputStream writer;
    private ServiceConnection connection;
    private IBinder module;
    private Binder callback;
    private final ArrayList<Integer> subscriptions=new ArrayList<>();
    private TextView state;
    private Button start, stop, save, marker;
    private int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
    private TextView txt(String s,int size,int color){TextView v=new TextView(this);v.setText(s);v.setTextSize(size);v.setTextColor(color);v.setPadding(dp(6),dp(3),dp(6),dp(3));return v;}
    private Button btn(String s,Runnable r){Button b=new Button(this);b.setText(s);b.setAllCaps(false);b.setOnClickListener(v->r.run());return b;}
    @Override public void onCreate(Bundle b){
        super.onCreate(b);
        cloud=new HondaCloudSync(this);offlineVoice=new HondaOfflineVoice(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON|WindowManager.LayoutParams.FLAG_FULLSCREEN);
        immersive();
        restoreInitialLedger();applyTechnicalBaseline();restoreLastTrack();night=getPreferences(MODE_PRIVATE).getBoolean("night",true);cockpit=Math.max(0,Math.min(1,getPreferences(MODE_PRIVATE).getInt("cockpit",0)));
        root=new LinearLayout(this);root.setOrientation(1);
        root.setPadding(dp(6),dp(3),dp(6),dp(3));
        dashboard=new Dashboard();root.addView(dashboard,new LinearLayout.LayoutParams(-1,0,1));
        state=txt("Готов к записи",12,0xffa8bacd);
        LinearLayout nav=new LinearLayout(this);navBar=nav;
        start=btn("Начать запись",this::begin);stop=btn("STOP",()->{if(recording)snapshotLogs();else if(!busy)chooseBundle();});marker=btn("Отметка",this::mark);save=btn("Сохранить TXT",this::export);
        menu=btn("MODULES",()->{if(page==3)showMenu();else selectPage(3);});
        update=btn("UPDATE",this::requestUpdate);
        technical=btn("TECHNICAL",()->selectPage(7));trackNav=btn("TRACK",()->selectPage(6));
        instruments=btn("TOOLS",()->selectPage(0));instruments.setOnLongClickListener(v->{voiceInput();return true;});trip=btn("ПОЕЗДКА",()->selectPage(1));diagnostics=btn("CAN",()->selectPage(2));
        fuel=btn("Заправка",this::showFuel);
        theme=btn("",()->{night=!night;getPreferences(MODE_PRIVATE).edit().putBoolean("night",night).apply();applyPalette();});
        nav.setGravity(android.view.Gravity.CENTER_VERTICAL);
        nav.setPadding(dp(4),dp(2),dp(4),dp(3));
        for(Button v:new Button[]{instruments,menu,trackNav,technical,stop,update,theme}){
            v.setTextSize(15);v.setTypeface(Typeface.create("sans-serif-condensed",Typeface.BOLD_ITALIC));
            v.setLetterSpacing(0.025f);v.setSingleLine(true);v.setMinHeight(0);v.setMinimumHeight(0);v.setMinWidth(0);v.setMinimumWidth(0);
            v.setPadding(0,0,0,0);v.setGravity(android.view.Gravity.CENTER);
            v.setStateListAnimator(null);
            LinearLayout.LayoutParams lp=v==theme?new LinearLayout.LayoutParams(dp(54),dp(48)):new LinearLayout.LayoutParams(0,dp(48),1f);
            nav.addView(v,lp);
        }
        root.addView(nav);stage=new FrameLayout(this);stage.addView(root,new FrameLayout.LayoutParams(-1,-1));setContentView(stage);applyPalette();
        if(b==null){intro=new IntroView();stage.addView(intro,new FrameLayout.LayoutParams(-1,-1));}
        disk.scheduleWithFixedDelay(this::drain,0,500,TimeUnit.MILLISECONDS);refresh();
        if(b==null){int held=getPreferences(MODE_PRIVATE).getInt("update_hold_version",-1);if(held!=ownVersion()){getPreferences(MODE_PRIVATE).edit().remove("update_hold_version").apply();begin();}else status="Запись остановлена для обновления";}
    }
    private void selectPage(int n){page=n;if(n==4)refreshVisualFuel();applyPalette();}
    private void applyPalette(){
        root.setBackgroundColor(night?0xff000000:0xffffffff);
        theme.setText("");
        theme.setContentDescription(night?"Включить дневную тему":"Включить ночную тему");
        for(Button v:new Button[]{instruments,menu,trackNav,technical,stop,update,theme}){
            boolean active=(v==instruments&&page==0)||(v==menu&&page!=0&&page!=7&&page!=6&&page!=11)||(v==trackNav&&(page==6||page==11))||(v==technical&&page==7);
            int color=(active||v==stop)?(night?0xffff344c:0xffc91632):(night?0xffe6e9ee:0xff19202a);
            v.setTextColor(active?0xffffffff:color);
            v.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(night?0x22ffffff:0x18000000),new NavTab(active),new android.graphics.drawable.ColorDrawable(0xffffffff)));
            if(v==theme){ThemeGlyph glyph=new ThemeGlyph(night,night?0xfff0f2f4:0xff20242b);v.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(night?0x22ffffff:0x18000000),glyph,new android.graphics.drawable.ColorDrawable(0xffffffff)));}
        }
        navBar.setBackground(new NavRail());showUpdateDot();dashboard.invalidate();
    }
    private final class NavTab extends android.graphics.drawable.Drawable {
        final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);final boolean active;
        NavTab(boolean a){active=a;}
        @Override public void draw(Canvas c){if(!active)return;Rect b=getBounds();
            Path q=new Path();q.moveTo(b.left,b.top);q.lineTo(b.right,b.top);q.lineTo(b.right-dp(8),b.bottom);q.lineTo(b.left,b.bottom);q.close();
            paint.setShader(new LinearGradient(b.left,b.top,b.right,b.bottom,new int[]{0xffa8092d,0xffef1748,0xffb60c30},null,Shader.TileMode.CLAMP));c.drawPath(q,paint);paint.setShader(null);}
        @Override public void setAlpha(int a){} @Override public void setColorFilter(ColorFilter f){} @Override public int getOpacity(){return android.graphics.PixelFormat.TRANSLUCENT;}
    }
    private final class NavRail extends android.graphics.drawable.Drawable {
        final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
        @Override public void draw(Canvas c){Rect b=getBounds();float left=b.left+dp(4),right=b.right-dp(4);p.setShader(null);p.setStyle(Paint.Style.FILL);
            p.setColor(night?0xff101015:0xfff4f4f6);c.drawRoundRect(left,b.top+1,right,b.bottom-dp(2),dp(4),dp(4),p);
            p.setColor(night?0xff343039:0xffd9d9df);p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(1);c.drawRoundRect(left,b.top+1,right,b.bottom-dp(2),dp(4),dp(4),p);p.setStyle(Paint.Style.FILL);
        }
        @Override public void setAlpha(int a){} @Override public void setColorFilter(ColorFilter f){} @Override public int getOpacity(){return android.graphics.PixelFormat.TRANSLUCENT;}
    }
    private final class ThemeGlyph extends android.graphics.drawable.Drawable {
        private final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
        private final boolean sun;private final int color;
        ThemeGlyph(boolean sun,int color){this.sun=sun;this.color=color;}
        @Override public void draw(Canvas c){
            Rect b=getBounds();float x=b.exactCenterX(),y=b.exactCenterY(),r=dp(9);p.setColor(color);p.setStrokeWidth(dp(2));p.setStrokeCap(Paint.Cap.ROUND);p.setStyle(Paint.Style.STROKE);
            if(sun){c.drawCircle(x,y,r*.58f,p);for(int i=0;i<8;i++){double a=i*Math.PI/4;c.drawLine(x+(float)Math.cos(a)*r*.9f,y+(float)Math.sin(a)*r*.9f,x+(float)Math.cos(a)*r*1.25f,y+(float)Math.sin(a)*r*1.25f,p);}}
            else{Path path=new Path();path.moveTo(x+r*.16f,y-r);path.cubicTo(x-r*.95f,y-r*.87f,x-r*1.35f,y+r*.48f,x-r*.42f,y+r*.87f);path.cubicTo(x+r*.2f,y+r*1.22f,x+r*.92f,y+r*.69f,x+r,y+r*.08f);path.cubicTo(x+r*.12f,y+r*.40f,x-r*.33f,y-r*.23f,x+r*.16f,y-r);c.drawPath(path,p);}
        }
        @Override public void setAlpha(int a){p.setAlpha(a);}
        @Override public void setColorFilter(ColorFilter f){p.setColorFilter(f);}
        @Override public int getOpacity(){return android.graphics.PixelFormat.TRANSLUCENT;}
    }
    private android.graphics.drawable.GradientDrawable hondaPanel(int fill,int outline,int radius){
        android.graphics.drawable.GradientDrawable bg=new android.graphics.drawable.GradientDrawable();bg.setColor(fill);bg.setCornerRadius(dp(radius));bg.setStroke(dp(1),outline);return bg;
    }
    private void styleDialogContents(View v){
        int body=night?0xffe6e9ee:0xff20252d,accent=night?0xffff344c:0xffc91632;
        if(v instanceof EditText){
            EditText e=(EditText)v;e.setTextColor(body);e.setHintTextColor(night?0xff9a9da8:0xff606873);
            e.setBackground(hondaPanel(night?0xff19191e:0xfff0f0f3,night?0xff76313e:0xffc9a5ad,5));e.setPadding(dp(12),dp(10),dp(12),dp(10));
        }else if(v instanceof Button){
            Button b=(Button)v;b.setTextColor(accent);b.setTypeface(Typeface.create("sans-serif-condensed",Typeface.BOLD));
            b.setAllCaps(false);b.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(night?0x33ff344c:0x25c91632),hondaPanel(night?0xff1a1519:0xfff7f2f3,night?0xff58323a:0xffdfb8bf,4),null));
        }else if(v instanceof TextView){
            TextView t=(TextView)v;t.setTextColor(body);
            if(t.getId()==getResources().getIdentifier("alertTitle","id","android")){
                t.setTextColor(accent);t.setTypeface(Typeface.create("sans-serif-condensed",Typeface.BOLD));t.setTextSize(20);
            }
        }
        if(v instanceof android.view.ViewGroup){android.view.ViewGroup g=(android.view.ViewGroup)v;for(int i=0;i<g.getChildCount();i++)styleDialogContents(g.getChildAt(i));}
    }
    private void styleDialog(android.app.AlertDialog d){
        android.view.Window w=d.getWindow();if(w==null)return;
        w.setBackgroundDrawable(hondaPanel(night?0xff101015:0xfffafafa,night?0xffa41138:0xffd21c3d,7));
        View decor=w.getDecorView();styleDialogContents(decor);
        ListView list=d.getListView();if(list!=null)list.setSelector(new android.graphics.drawable.ColorDrawable(night?0x33ff344c:0x20c91632));
    }
    private final class HondaDialogBuilder extends android.app.AlertDialog.Builder{
        HondaDialogBuilder(){super(MainActivity.this,MainActivity.this.night?android.app.AlertDialog.THEME_DEVICE_DEFAULT_DARK:android.app.AlertDialog.THEME_DEVICE_DEFAULT_LIGHT);}
        @Override public android.app.AlertDialog create(){
            android.app.AlertDialog d=super.create();d.setOnShowListener(x->styleDialog(d));return d;
        }
        @Override public android.app.AlertDialog show(){android.app.AlertDialog d=create();d.show();return d;}
    }
    private android.app.AlertDialog.Builder dialog(){return new HondaDialogBuilder();}
    private void immersive(){getWindow().getDecorView().setSystemUiVisibility(5894);}
    @Override public void onWindowFocusChanged(boolean focus){super.onWindowFocusChanged(focus);if(focus)immersive();}
    private void showMenu(){
        String[] items={"Начать запись","STOP — сохранить ZIP","Сохранить TXT","Статистика поездки","Отметка в журнале","CAN Intelligence","Эталон с приборки","Экспорт APK TEYES","BOOST Finder","Отправить ZIP на почту","Выйти","Research Lab • live UART","GitHub • Cloud Sync","VOICE • голосовые команды"};
        dialog().setTitle("Журналы • только на стоянке")
          .setMessage(status+"\nСобытий: "+events.get()+" | Пакетов: "+frames.get()+" | Потерь: "+drops.get())
          .setPositiveButton("Закрыть",null)
          .setNeutralButton("Действия",(d,w)->dialog().setTitle("Действия").setItems(items,(q,i)->{
              if(i==0){if(!busy)begin();else Toast.makeText(this,"Запись уже идёт или завершается",Toast.LENGTH_SHORT).show();}
              if(i==1&&recording)snapshotLogs();
              if(i==2){if(!busy)export();else Toast.makeText(this,"Сначала остановите запись",Toast.LENGTH_SHORT).show();}
              if(i==3)showStats();
              if(i==4&&recording)mark();
              if(i==5)showSignals();
              if(i==6)reference();
              if(i==7)exportSystem();
              if(i==8){try{JSONObject report=boostReport();dialog().setTitle("BOOST Finder • не подтверждено").setMessage("Полей: "+report.getInt("scanned_fields")+" | Кандидатов: "+report.getInt("ranked_fields")+" | Участков роста RPM: "+report.getLong("moving_rpm_rise_samples")+"\nОтчёт сохраняется автоматически при остановке.").setPositiveButton("OK",null).show();}catch(Exception ignored){}}
              if(i==9)chooseBundle();
              if(i==10){if(recording)end("explicit_exit");finish();}
               if(i==11)showResearch();
              if(i==12)showCloudSettings();
              if(i==13)voiceInput();
          }).show()).show();
    }
    private void showStats(){
        double km,sec;int max;
        synchronized(parseLock){km=distanceKm;sec=observedSeconds;max=maxSpeed;}
        String avg=sec>0?String.format(Locale.US,"%.1f",km*3600/sec):"—";
        String message="Расстояние (расчёт): "+(sec>0?String.format(Locale.US,"%.2f км",km):"—")+"\nСредняя скорость по доступным данным: "+avg+" км/ч\nМаксимальная скорость: "+(max>=0?max+" км/ч":"—")+"\nИнтервалы с данными скорости: "+String.format(Locale.US,"%.1f с",sec)+"\nМакс. обороты: "+(shownMaxRpm>=0?shownMaxRpm+" об/мин":"—")+"\nAndroid battery: "+(androidMv>0?androidMv+" mV":"нет данных")+" (не подтверждено как напряжение авто)\n\nСобытия: "+events.get()+" | Пакеты: "+frames.get();
        dialog().setTitle("Статистика текущей записи").setMessage(message).setPositiveButton("OK",null).show();
    }
    // Read Android's existing sticky battery status only. No vendor calls or ECU requests.
    private void sampleAndroidBattery(){
        long now=SystemClock.elapsedRealtime();if(!recording||now<nextBatterySample)return;nextBatterySample=now+5000;
        try{
            Intent i=registerReceiver(null,new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            androidMv=i==null?-1:i.getIntExtra(BatteryManager.EXTRA_VOLTAGE,-1);
            JSONObject j=row("android_battery");j.put("millivolts",androidMv);j.put("vehicle_voltage_verified",false);enqueue(j);
        }catch(Exception e){androidMv=-1;note("android_battery_error",e.getClass().getSimpleName());}
    }
    // Bounded online statistics; all inputs are previously received frames.
    private static final class Corr {
        long n; double mx,my,xx,yy,xy;
        void add(double x,double y){n++;double dx=x-mx,dy=y-my;mx+=dx/n;my+=dy/n;xx+=dx*(x-mx);yy+=dy*(y-my);xy+=dx*(y-my);}
        double r(){return n>=20&&xx>0&&yy>0?Math.max(-1,Math.min(1,xy/Math.sqrt(xx*yy))):Double.NaN;}
    }
    private static final class Signal {
        long n,changes;long min=Long.MAX_VALUE,max=Long.MIN_VALUE,last;
        final Corr rpm=new Corr(),speed=new Corr();
        void add(long v,int r,int sp){if(n>0&&last!=v)changes++;n++;min=Math.min(min,v);max=Math.max(max,v);last=v;if(r>=0)rpm.add(v,r);if(sp>=0)speed.add(v,sp);}
        double rank(){double a=rpm.r(),b=speed.r();return Math.max(Double.isNaN(a)?0:Math.abs(a),Double.isNaN(b)?0:Math.abs(b));}
    }
    private void candidate(String key,long val,int r,int sp){
        Signal x=signals.get(key);if(x==null){if(signals.size()>=2048)return;x=new Signal();signals.put(key,x);}x.add(val,r,sp);
    }
    private Motion atMotion(long time){
        Motion best=null;
        for(Motion m:motion){if(m.t>time)break;best=m;}
        return best!=null&&time-best.t<=450?best:null;
    }
    private double rpmSlope(long time){
        Motion a=atMotion(time-500),b=atMotion(time);
        return a==null||b==null||a.rpm<0||b.rpm<0||b.t<=a.t?Double.NaN:(b.rpm-a.rpm)*1000.0/(b.t-a.t);
    }
    private double speedSlope(long time){
        Motion a=atMotion(time-500),b=atMotion(time);
        return a==null||b==null||a.speed<0||b.speed<0||b.t<=a.t?Double.NaN:(b.speed-a.speed)*1000.0/(b.t-a.t);
    }
    private void observeMotion(long now,int rpm,int speed){
        if(now-motionAt<250)return;
        motionAt=now;motion.addLast(new Motion(now,rpm,speed<0?-1:lastSpeedExact));
        while(!motion.isEmpty()&&now-motion.peekFirst().t>3500)motion.removeFirst();
        double dr=rpmSlope(now);if(!Double.isNaN(dr)&&dr>350&&speed>=3)boostRiseCount++;
    }
    private void boostField(String key,long val,long now,int speed,double[] dr,double acc){
        BoostField f=boostFields.get(key);if(f==null){if(boostFields.size()>=1024)return;f=new BoostField();boostFields.put(key,f);}
        if(f.n>0){
            long dt=now-f.t;
            if(val!=f.last)f.changes++;
            if(dt>=60&&dt<=2500){
                double dv=(val-f.last)*1000.0/dt;
                if(speed>=3){
                    f.movingPairs++;
                    for(int i=0;i<dr.length;i++)if(!Double.isNaN(dr[i]))f.lag[i].add(dv,dr[i]);
                    if(!Double.isNaN(acc))f.accel.add(dv,acc);
                    if(!Double.isNaN(dr[0])&&dr[0]>350&&dv>0)f.rises++;
                    if(!Double.isNaN(dr[0])&&dr[0]<-350&&dv<0)f.falls++;
                }else if(speed>=0&&speed<2&&Math.abs(dv)>0&&!Double.isNaN(dr[0])&&dr[0]>350)f.stationaryRises++;
            }
        }
        f.n++;f.min=Math.min(f.min,val);f.max=Math.max(f.max,val);f.last=val;f.t=now;
    }
    private void observeBoost(int len,long now,int r,int sp,int type,int sub){
        observeMotion(now,r,sp);
        if(type==125&&(sub==1||sub==3||sub==4||sub==6||sub==8||sub==9||sub==10)||type==41||type==36&&len==2||type==51&&(sub==1||sub==2))return;
        double[] dr=new double[BOOST_LAGS.length];for(int i=0;i<dr.length;i++)dr[i]=rpmSlope(now-BOOST_LAGS[i]);
        double acc=speedSlope(now);
        String prefix=Integer.toHexString(type)+"/"+len+((type==125||type==51)?"/"+sub:"");
        for(int i=(type==125||type==51)?1:0;i<Math.min(len,32);i++){
            int a=stream.get(3+i);
            boostField(prefix+"/u8@"+i,a,now,sp,dr,acc);
            boostField(prefix+"/low4@"+i,a&15,now,sp,dr,acc);
            boostField(prefix+"/high4@"+i,a>>4,now,sp,dr,acc);
            for(int bit=0;bit<8;bit++)boostField(prefix+"/bit"+bit+"@"+i,(a>>bit)&1,now,sp,dr,acc);
            if(i+1<len){int b=stream.get(4+i),le=a+256*b,be=256*a+b;boostField(prefix+"/u16le@"+i,le,now,sp,dr,acc);boostField(prefix+"/s16le@"+i,(short)le,now,sp,dr,acc);boostField(prefix+"/u16be@"+i,be,now,sp,dr,acc);boostField(prefix+"/s16be@"+i,(short)be,now,sp,dr,acc);}
        }
    }
    private JSONObject boostReport()throws JSONException{
        JSONObject j=row("boost_finder");JSONArray list=new JSONArray();
        synchronized(parseLock){
            ArrayList<Map.Entry<String,BoostField>> candidates=new ArrayList<>(boostFields.entrySet());
            candidates.removeIf(e->e.getValue().changes<3||e.getValue().rank()==0);
            candidates.sort((a,b)->Double.compare(b.getValue().rank(),a.getValue().rank()));
            j.put("scanned_fields",boostFields.size());j.put("ranked_fields",candidates.size());j.put("moving_rpm_rise_samples",boostRiseCount);
            for(int i=0;i<Math.min(40,candidates.size());i++){
                Map.Entry<String,BoostField> e=candidates.get(i);BoostField f=e.getValue();JSONObject q=new JSONObject();
                q.put("key",e.getKey());q.put("samples",f.n);q.put("changes",f.changes);q.put("min",f.min);q.put("max",f.max);q.put("moving_pairs",f.movingPairs);
                q.put("rise_matches",f.rises);q.put("fall_matches",f.falls);q.put("stationary_rise_matches",f.stationaryRises);
                JSONArray lag=new JSONArray();for(int k=0;k<BOOST_LAGS.length;k++){JSONObject z=new JSONObject();double v=f.lag[k].r();z.put("lag_ms",BOOST_LAGS[k]);z.put("r",Double.isNaN(v)?JSONObject.NULL:v);z.put("pairs",f.lag[k].n);lag.put(z);}
                q.put("rpm_slope_lags",lag);double a=f.accel.r();q.put("speed_slope_r",Double.isNaN(a)?JSONObject.NULL:a);q.put("score_not_probability",f.rank());list.put(q);
            }
        }
        j.put("candidates",list);j.put("verified_boost",false);j.put("method","field slope vs RPM slope, 0-1500 ms delays, moving samples, acceleration comparison; known speed/RPM/steering, turn signals, turn-associated 24/2 and trip/economy 33/01-02 excluded from ranking only; raw log retained");return j;
    }
    private void observeNumeric(int code,int[] values,float[] floats,int g){
        if(code==1019)return;
        synchronized(parseLock){
            if(!recording||generation.get()!=g)return;
            long now=SystemClock.elapsedRealtime(),t=now-started;observeOem(code,values,now);
            int r=lastRpmTime>0&&now-lastRpmTime<1000?rpmEstimate:-1,sp=lastSpeedTime>0&&now-lastSpeedTime<1000?speedEstimate:-1;
            if(values!=null)for(int i=0;i<Math.min(values.length,32);i++)numeric("event/"+code+"/int"+i,values[i],t,r,sp);
            if(floats!=null)for(int i=0;i<Math.min(floats.length,32);i++)numeric("event/"+code+"/float"+i,floats[i],t,r,sp);
        }
    }
    private void numeric(String k,double v,long t,int r,int sp){
        if(!Double.isFinite(v))return;NumericField f=numericFields.get(k);if(f==null){if(numericFields.size()>=2048)return;f=new NumericField();numericFields.put(k,f);}f.add(v,t,r,sp);
    }
    private JSONObject telemetryReport()throws JSONException{
        JSONObject j=row("telemetry_inventory");JSONArray list=new JSONArray();
        synchronized(parseLock){for(Map.Entry<String,NumericField> e:numericFields.entrySet()){
            NumericField f=e.getValue();JSONObject q=new JSONObject();q.put("key",e.getKey());q.put("samples",f.n);q.put("changes",f.changes);q.put("min",f.min);q.put("max",f.max);q.put("first",f.first);q.put("last",f.last);q.put("first_ms",f.firstMs);q.put("last_ms",f.lastMs);
            double a=f.rpm.r(),b=f.speed.r(),c=f.time.r();q.put("rpm_r",Double.isNaN(a)?JSONObject.NULL:a);q.put("speed_r",Double.isNaN(b)?JSONObject.NULL:b);q.put("elapsed_r",Double.isNaN(c)?JSONObject.NULL:c);list.put(q);
        }}
        j.put("fields",list);j.put("targets",new JSONArray(Arrays.asList("boost","coolant","oil_temperature","CVT_temperature","intake_air","ambient","vehicle_voltage","gear","fuel_level","odometer","instant_consumption","range")));
        j.put("note","Existing callbacks only; no new subscriptions. Unknown values are candidates, not measurements.");return j;
    }
    private void observeFrame(int len){
        long now=SystemClock.elapsedRealtime();
        int r=lastRpmTime>0&&now-lastRpmTime<1000?rpmEstimate:-1;
        int sp=lastSpeedTime>0&&now-lastSpeedTime<1000?speedEstimate:-1;
        int type=stream.get(1),sub=stream.get(3);
        observeResearch(type,len,sub,now);
        observeDeep(type,len,sub,now);
        observeLab(type,len,sub,now);
        observeBoost(len,now,r,sp,type,sub);
        observeTemperature(len,now,r,type,sub);
        // Known 0x7D channels have a fixed subtype. Other frames can contain
        // varying first payload bytes, so group by type and length only.
        String prefix=Integer.toHexString(type)+"/"+len+(type==125?"/"+sub:"");
        for(int i=0;i<Math.min(len,32);i++){
            int a=stream.get(3+i);
            candidate(prefix+"/b"+i,a,r,sp);
            if(i+1<len){int b=stream.get(4+i);candidate(prefix+"/u16le"+i,a+256L*b,r,sp);candidate(prefix+"/u16be"+i,256L*a+b,r,sp);}
            if(i+3<len){long b=stream.get(4+i),c=stream.get(5+i),d=stream.get(6+i);candidate(prefix+"/u32le"+i,a+256L*b+65536L*c+16777216L*d,r,sp);candidate(prefix+"/u32be"+i,16777216L*a+65536L*b+256L*c+d,r,sp);}
        }
    }
    private void tempCandidate(String key,int bin,double value){
        TempField f=tempFields.get(key);if(f==null){if(tempFields.size()>=1536)return;f=new TempField();tempFields.put(key,f);}f.add(bin,value);
    }
    private void observeTemperature(int len,long now,int rpm,int type,int sub){
        if(rpm<400)return;
        if(tempEngineStart==0)tempEngineStart=now;
        int bin=(int)((now-tempEngineStart)/30000);
        if(bin<0||bin>=TEMP_BINS)return;
        // Already identified speed/RPM/steering families are not temperature candidates.
        if((type==125&&(sub==1||sub==3||sub==4||sub==6||sub==8||sub==9||sub==10))||type==41||type==51)return; // trip/economy family is not a temperature measurement
        String p=Integer.toHexString(type)+"/"+len+((type==125||type==51)?"/"+sub:"");
        for(int i=(type==125||type==51)?1:0;i<Math.min(len,32);i++){
            int a=stream.get(3+i);
            tempCandidate(p+"/u8@"+i,bin,a);tempCandidate(p+"/s8@"+i,bin,(byte)a);
            if(i+1<len){int b=stream.get(4+i),le=a+256*b,be=256*a+b;tempCandidate(p+"/u16le@"+i,bin,le);tempCandidate(p+"/s16le@"+i,bin,(short)le);tempCandidate(p+"/u16be@"+i,bin,be);tempCandidate(p+"/s16be@"+i,bin,(short)be);}
        }
    }
    private JSONObject temperatureReport()throws JSONException{
        JSONObject j=row("temperature_finder");JSONArray list=new JSONArray();
        synchronized(parseLock){
            ArrayList<Map.Entry<String,TempField>> candidates=new ArrayList<>(tempFields.entrySet());
            candidates.removeIf(e->e.getValue().score()<=0);
            candidates.sort((a,b)->Double.compare(b.getValue().score(),a.getValue().score()));
            j.put("scanned_fields",tempFields.size());j.put("ranked_fields",candidates.size());
            j.put("first_observed_running_engine_elapsed_ms",tempEngineStart==0?JSONObject.NULL:tempEngineStart-started);
            for(int i=0;i<Math.min(40,candidates.size());i++){
                Map.Entry<String,TempField> e=candidates.get(i);TempField f=e.getValue();JSONObject q=new JSONObject();JSONArray bins=new JSONArray();
                q.put("key",e.getKey());q.put("samples",f.samples);q.put("min_raw",f.min);q.put("max_raw",f.max);q.put("warmup_score_not_probability",f.score());
                for(int k=0;k<TEMP_BINS;k++)if(f.count[k]>0){JSONObject z=new JSONObject();z.put("seconds_from_first_running",k*30);z.put("mean_raw",f.sum[k]/f.count[k]);z.put("samples",f.count[k]);bins.put(z);}
                q.put("bins",bins);list.put(q);
            }
        }
        j.put("candidates",list);j.put("verified_temperature",false);j.put("method","30 second averages of received raw fields while engine running; monotonic drift and normalized change; at least four occupied bins; not a temperature measurement; first observed engine running may not be a cold start");
        j.put("targets",new JSONArray(Arrays.asList("coolant","engine_oil","CVT","intake_air","ambient")));
        return j;
    }
    private String corrText(double v){return Double.isNaN(v)?"—":String.format(Locale.US,"%.2f",v);}
    private JSONObject signalReport()throws JSONException{
        JSONObject j=row("signal_analysis");JSONArray a=new JSONArray();
        synchronized(parseLock){for(Map.Entry<String,Signal> e:signals.entrySet()){
            Signal x=e.getValue();JSONObject q=new JSONObject();q.put("key",e.getKey());q.put("samples",x.n);q.put("changes",x.changes);q.put("min",x.min);q.put("max",x.max);q.put("last",x.last);
            double rr=x.rpm.r(),ss=x.speed.r();q.put("rpm_r",Double.isNaN(rr)?JSONObject.NULL:rr);q.put("speed_r",Double.isNaN(ss)?JSONObject.NULL:ss);q.put("rpm_pairs",x.rpm.n);q.put("speed_pairs",x.speed.n);a.put(q);
        }}j.put("fields",a);j.put("meaning","unverified candidates; correlation is not identity");return j;
    }
    private void showSignals(){
        StringBuilder b=new StringBuilder("Пассивный анализ 1019 • байты, 16/32 бит LE/BE.\nКорреляция не доказывает назначение сигнала.\n\n");
        synchronized(parseLock){
            ArrayList<Map.Entry<String,Signal>> a=new ArrayList<>(signals.entrySet());a.removeIf(e->e.getValue().changes==0||e.getValue().n<5);
            a.sort((x,y)->Double.compare(y.getValue().rank(),x.getValue().rank()));
            b.append("Изменяемых полей: ").append(a.size()).append(" / ").append(signals.size()).append("\n\n");
            for(int i=0;i<Math.min(25,a.size());i++){Map.Entry<String,Signal> e=a.get(i);Signal x=e.getValue();b.append(e.getKey()).append("  ").append(x.min).append("…").append(x.max).append("  n=").append(x.n).append("\nRPM r=").append(corrText(x.rpm.r())).append(" | SPEED r=").append(corrText(x.speed.r())).append("\n\n");}
        }
        b.append("Полная таблица записывается в TXT при остановке. Новые поля не подключаются к дашборду автоматически.");
        ScrollView sc=new ScrollView(this);TextView t=txt(b.toString(),14,night?0xffe6eef7:0xff102034);sc.addView(t);
        dialog().setTitle("CAN Intelligence").setView(sc).setPositiveButton("OK",null).show();
    }
    private void reference(){
        if(!recording){Toast.makeText(this,"Сначала начните запись",Toast.LENGTH_SHORT).show();return;}
        String[] labels={"Пробег общий (км)","Запас хода (км)","Топливо (%)","Топливо (л)","Средний расход (л/100 км)","Мгновенный расход (л/100 км)","Напряжение (В)","Температура ОЖ (°C)","Температура масла (°C)","Температура CVT (°C)","Температура наружная (°C)","Температура впуска (°C)","Наддув (плашки Honda)","Наддув (bar)","Наддув (kPa)","Положение селектора (P/R/N/D/S)"};
        dialog().setTitle("Эталон TEYES / Honda • на стоянке").setItems(labels,(d,i)->{
            EditText input=new EditText(this);input.setSingleLine(true);input.setHint("Значение со штатного экрана");
            dialog().setTitle(labels[i]).setView(input).setNegativeButton("Отмена",null).setPositiveButton("Записать",(x,y)->{
                if(!recording)return;String v=input.getText().toString().trim();if(v.isEmpty()||v.length()>32)return;
                JSONObject j=row("reference");try{j.put("parameter",labels[i]);j.put("observed",v);j.put("manual",true);enqueue(j);}catch(JSONException ignored){}
            }).show();
        }).show();
    }
    private void exportSystem(){
        if(busy||recording){Toast.makeText(this,"Остановите запись перед экспортом",Toast.LENGTH_SHORT).show();return;}
        dialog().setTitle("Экспорт APK TEYES").setMessage("Только читаемые установочные APK трёх указанных пакетов. Без настроек, аккаунтов и данных приложений. Файл сохраняется локально в Download/CivicCAN. Ничего не устанавливается и не отправляется автоматически.").setNegativeButton("Отмена",null).setPositiveButton("Экспорт",(d,w)->{
            if(busy)return;busy=true;status="Копирование APK…";
            disk.execute(()->{
                File zip=null;String result=null;StringBuilder report=new StringBuilder();long total=0;int count=0;
                try{
                    zip=File.createTempFile("TEYES-system-",".zip",getCacheDir());
                    try(java.util.zip.ZipOutputStream out=new java.util.zip.ZipOutputStream(new BufferedOutputStream(new FileOutputStream(zip)))){
                        for(String pkg:PACKAGES){
                            try{
                                android.content.pm.ApplicationInfo ai=getPackageManager().getApplicationInfo(pkg,0);
                                ArrayList<String> paths=new ArrayList<>();paths.add(ai.sourceDir);if(ai.splitSourceDirs!=null)Collections.addAll(paths,ai.splitSourceDirs);
                                int i=0;
                                for(String path:paths){
                                    if(path==null)continue;File f=new File(path);long size=f.length();
                                    if(!f.isFile()||!f.canRead()||size<=0||size>256L*1024*1024-total){report.append(pkg).append(": недоступен или лимит\n");continue;}
                                    try(InputStream in=new FileInputStream(f)){
                                        out.putNextEntry(new java.util.zip.ZipEntry(pkg+"/"+(i++)+".apk"));
                                        byte[] buf=new byte[32768];int n;long copied=0;while((n=in.read(buf))!=-1){if(copied+n>size||total+n>256L*1024*1024)throw new IOException("size changed");out.write(buf,0,n);copied+=n;total+=n;}out.closeEntry();count++;
                                        report.append(pkg).append(": ").append(copied).append(" bytes\n");
                                    }
                                }
                            }catch(android.content.pm.PackageManager.NameNotFoundException e){report.append(pkg).append(": не найден\n");}
                        }
                        out.putNextEntry(new java.util.zip.ZipEntry("report.txt"));out.write(report.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));out.closeEntry();
                    }
                    if(count==0)throw new IOException("Нет читаемых APK");
                    try{result=savePublic(zip);}catch(Exception e){result=copyToDir(zip,getExternalFilesDir("CivicCAN"));}
                }catch(Exception e){report.append("Ошибка: ").append(e.getMessage());}finally{if(zip!=null)zip.delete();}
                final String path=result,details=report.toString();
                ui.post(()->{busy=false;status=path==null?"Экспорт APK не выполнен":"ZIP: "+path;if(!isFinishing()&&!isDestroyed())dialog().setTitle(path==null?"Не удалось экспортировать":"APK скопированы").setMessage((path==null?"":path+"\n\n")+details).setPositiveButton("OK",null).show();});
            });
        }).show();
    }
    private String consumption(int code,int unit){
        Integer x=tripValues.get(code),u=tripValues.get(unit);
        if(!recording||x==null||u==null||x<=0||x>=65535)return "—";
        double v=x/10.0;
        if(u==1)v=100.0/v;else if(u!=2)return "—";
        return v<=100?String.format(Locale.US,"%.1f",v):"—";
    }
    private String tripDistance(){
        Integer x=tripValues.get(102),u=tripValues.get(107);
        if(!recording||x==null||u==null||x<0||x==65535||x>=16777215||u!=0)return "—";
        return String.format(Locale.US,"%.1f",x/10.0);
    }
    private String remaining(){
        Integer x=tripValues.get(103),u=tripValues.get(108);
        return recording&&x!=null&&u!=null&&u==0&&x>=0&&x<65535?String.valueOf(x):"—";
    }
    // Local splash asset and image-derived red particles. No vehicle or network access.
    private final class IntroView extends View {
        final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG);
        final long startAt=SystemClock.elapsedRealtime();
        final Bitmap artwork;
        final float[] px=new float[720],py=new float[720],vx=new float[720],vy=new float[720],sz=new float[720];
        final int[] shade=new int[720];
        int count=0;
        IntroView(){
            super(MainActivity.this);setClickable(true);setContentDescription("Honda Performance");
            Bitmap image=null;
            try(java.io.InputStream in=getAssets().open("track_intro.webp")){image=BitmapFactory.decodeStream(in);}catch(Exception ignored){}
            artwork=image;
            Random rnd=new Random(1512);
            if(artwork!=null){
                int w=artwork.getWidth(),h=artwork.getHeight();
                for(int attempt=0;attempt<18000&&count<px.length;attempt++){
                    int x=rnd.nextInt(w),y=rnd.nextInt(h),rgb=artwork.getPixel(x,y);
                    int red=Color.red(rgb),green=Color.green(rgb),blue=Color.blue(rgb);
                    if(Math.max(red,Math.max(green,blue))<85)continue;
                    float nx=x/(float)w,ny=y/(float)h;
                    if(ny<.22f||ny>.76f||nx<.08f||nx>.95f)continue;
                    int i=count++;px[i]=nx;py[i]=ny;
                    vx[i]=.20f+rnd.nextFloat()*.85f;vy[i]=(ny-.5f)*.65f+(rnd.nextFloat()-.5f)*.35f;
                    sz[i]=1+rnd.nextFloat()*4;shade[i]=Color.rgb(235+rnd.nextInt(21),rnd.nextInt(45),20+rnd.nextInt(40));
                }
            }
        }
        @Override protected void onDraw(Canvas c){
            c.drawColor(Color.BLACK);
            float t=(SystemClock.elapsedRealtime()-startAt)/1000f;
            float enter=Math.min(1,t/.20f),d=Math.max(0,Math.min(1,(t-.90f)/1.0f));
            float motion=d*d;
            if(artwork!=null){
                float scale=Math.min(getWidth()/(float)artwork.getWidth(),getHeight()/(float)artwork.getHeight());
                float w=artwork.getWidth()*scale,h=artwork.getHeight()*scale,x=(getWidth()-w)/2,y=(getHeight()-h)/2;
                p.setColor(Color.WHITE);p.setAlpha((int)(255*enter*(1-d)));
                c.drawBitmap(artwork,null,new RectF(x,y,x+w,y+h),p);
                if(d>0&&d<1){
                    for(int i=0;i<count;i++){
                        float xx=x+w*(px[i]+vx[i]*motion),yy=y+h*(py[i]+vy[i]*motion);
                        float k=Math.max(.6f,w/1280f),length=k*(sz[i]+20*motion);
                        p.setColor(shade[i]);p.setAlpha((int)(245*Math.sin(Math.PI*d)));
                        c.drawRect(xx,yy,xx+length,yy+k*(1+sz[i]*.32f),p);
                    }
                }
            }else{
                p.setTypeface(Typeface.create("sans-serif-condensed",Typeface.BOLD_ITALIC));p.setTextAlign(Paint.Align.CENTER);p.setTextSize(getWidth()*.075f);
                p.setColor(0xfff6f7fa);p.setAlpha((int)(255*enter*(1-d)));c.drawText("HONDA",getWidth()/2f,getHeight()*.45f,p);
                p.setColor(0xfffa2944);p.setAlpha((int)(255*enter*(1-d)));c.drawText("PERFORMANCE",getWidth()/2f,getHeight()*.60f,p);
            }
            if(t<1.95f)postInvalidateOnAnimation();else post(()->{if(getParent()==stage){stage.removeView(this);intro=null;}});
        }
    }
    // Render only. All data comes from existing subscriptions or local fuel ledger.
    private final class Dashboard extends View {
        private final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Typeface normal=Typeface.create("sans-serif",Typeface.NORMAL);
        private final Typeface heavy=Typeface.create("sans-serif-medium",Typeface.ITALIC);
        private final Typeface raceDigits=Typeface.create("sans-serif-black",Typeface.ITALIC);
        private int ink,muted,red,edge,base,panel,accent;
        private float swipeX,swipeY;
        private float viewScale=1,offsetX,offsetY;
        private final Bitmap civicProfile=loadArt("civic_fk7_profile.webp"), rearProfile=loadArt("civic_fk7_rear.webp"), civicDay=loadArt("civic_fk7_profile_day.webp"), rearDay=loadArt("civic_fk7_rear_day.webp"), homeNight=loadArt("civic_fk7_home_night.webp"),homeDay=loadArt("civic_fk7_home_day.webp"), sharedHome=loadArt("civic_fk7_home_glow.webp"),sharedRear=loadArt("civic_fk7_rear_glow.webp"),sharedTech=loadArt("civic_fk7_tech_glow.webp");
        private final WheelRenderer wheelRenderer=createWheelRenderer(sharedHome);
        private WheelRenderer createWheelRenderer(Bitmap image){try{return new WheelRenderer(image);}catch(RuntimeException ignored){return null;}}
        private Bitmap loadArt(String name){try(InputStream in=getAssets().open(name)){return BitmapFactory.decodeStream(in);}catch(Exception e){return null;}}
        private Bitmap loadProfile(){try(InputStream in=getAssets().open("civic_fk7_profile.webp")){return BitmapFactory.decodeStream(in);}catch(Exception e){return null;}}
        Dashboard(){super(MainActivity.this);setContentDescription("Honda Performance track telemetry");}
        private void fill(int color){p.setShader(null);p.setStyle(Paint.Style.FILL);p.setColor(color);}
        private void text(Canvas c,String s,float x,float y,float size,int color,boolean bold,Paint.Align align){fill(color);p.setTypeface(bold?heavy:normal);p.setTextSize(size);p.setTextAlign(align);c.drawText(s,x,y,p);}
        private void l(Canvas c,String s,float x,float y,float size,int color,boolean b){text(c,s,x,y,size,color,b,Paint.Align.LEFT);}
        private void mid(Canvas c,String s,float x,float y,float size,int color,boolean b){text(c,s,x,y,size,color,b,Paint.Align.CENTER);}
        private void racingNumber(Canvas c,String s,float x,float y,float size,int color){fill(color);p.setTypeface(raceDigits);p.setTextAlign(Paint.Align.CENTER);p.setTextSize(size);p.setTextSkewX(-.07f);c.drawText(s,x,y,p);p.setTextSkewX(0);}
        private void freeAction(Canvas c,String name,float x,float y,float w,boolean active){mid(c,name,x+w/2,y+20,15,active?hot():ink,true);if(active)glowLine(c,x+w*.20f,y+28,x+w*.80f);}
        private void fadedRule(Canvas c,float x,float y,float end){fill(hot());p.setShader(new LinearGradient(x,y,end,y,new int[]{0x00ff344c,night?0xffff344c:0xffc91632,0x00ff344c},null,Shader.TileMode.CLAMP));p.setStrokeWidth(1.7f);c.drawLine(x,y,end,y,p);p.setShader(null);}
        private void homeTurns(Canvas c){boolean fresh=recording&&turnAt>0&&SystemClock.elapsedRealtime()-turnAt<2000;int left=fresh&&(turnRaw&16)!=0?accent:edge,right=fresh&&(turnRaw&8)!=0?accent:edge;poly(c,left,270,18,282,10,282,14,297,14,297,22,282,22,282,26);poly(c,right,730,18,718,10,718,14,703,14,703,22,718,22,718,26);}
        private void line(Canvas c,float x,float y,float xx,float yy,int color,float w){fill(color);p.setStrokeWidth(w);c.drawLine(x,y,xx,yy,p);}
        private void poly(Canvas c,int color,float... xy){fill(color);Path path=new Path();path.moveTo(xy[0],xy[1]);for(int i=2;i<xy.length;i+=2)path.lineTo(xy[i],xy[i+1]);path.close();c.drawPath(path,p);}
        private void card(Canvas c,float x,float y,float w,float h){
            poly(c,panel,x,y,x+w-12,y,x+w,y+12,x+w,y+h,x+12,y+h,x,y+h-12);
            line(c,x,y,x+w-12,y,edge,1);line(c,x,y,x,y+h-12,edge,1);line(c,x+12,y+h,x+w,y+h,edge,1);line(c,x+w,y+12,x+w,y+h,edge,1);
        }
        private void metric(Canvas c,float x,float y,float w,float h,String title,String value,String unit,String foot){
            card(c,x,y,w,h);l(c,title,x+14,y+23,15,muted,true);l(c,value,x+14,y+(h<90?64:68),value.length()>8?29:42,ink,true);if(!unit.isEmpty())l(c,unit,x+15,y+88,13,muted,false);
            if(!foot.isEmpty())l(c,foot,x+15,y+h-9,11,muted,false);
            poly(c,value.equals("—")?edge:red,x+w-26,y+7,x+w-7,y+7,x+w-7,y+11,x+w-26,y+11);
        }
        private void arc(Canvas c,float x,float y,float r,float start,float sweep,int color,float width){
            if(sweep<=0)return;fill(color);p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(width);p.setStrokeCap(Paint.Cap.BUTT);c.drawArc(x-r,y-r,x+r,y+r,start,sweep,false,p);p.setStyle(Paint.Style.FILL);
        }
        private void small(Canvas c,float x,float y,String title,String value,String unit){
            l(c,title,x,y,13,muted,true);l(c,value,x,y+34,34,ink,true);l(c,unit,x,y+49,11,muted,false);
        }
        private void lock(Canvas c,float x,float y){
            fill(muted);p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(1.7f);c.drawArc(x-6,y-9,x+6,y+5,180,180,false,p);p.setStyle(Paint.Style.FILL);c.drawRoundRect(x-9,y-1,x+9,y+13,2,2,p);
            fill(panel);c.drawCircle(x,y+5,1.8f,p);
        }
        private int hot(){return night?0xffff344c:0xffc91632;}
        private void rule(Canvas c,float x,float y,float end){line(c,x,y,end,y,edge,1);}
        private void heading(Canvas c,String title,String sub,float x,float y){
            line(c,x,y-18,x-7,y+3,hot(),2.5f);l(c,title,x+12,y,23,ink,true);l(c,sub,x+12,y+17,12,muted,false);
        }
        private void action(Canvas c,String title,float x,float y){l(c,title+"  ›",x,y,17,hot(),true);}
        private void graph(Canvas c,float[] data,float x,float y,float w,float h,float ceiling,boolean bars){
            for(int i=0;i<3;i++)line(c,x,y+h*i/2,x+w,y+h*i/2,edge,0.65f);
            float max=ceiling;int count=0;for(int i=0;i<graphSize;i++){float v=data[(graphHead-graphSize+i+GRAPH_N)%GRAPH_N];if(Float.isFinite(v)){max=Math.max(max,v);count++;}}
            if(count<2){mid(c,"ОЖИДАНИЕ ДАННЫХ",x+w/2,y+h/2+4,11,muted,true);return;}
            max=Math.max(1,max);float step=w/(GRAPH_N-1);Path path=new Path();boolean have=false;float lastX=0,lastY=0;
            for(int i=0;i<graphSize;i++){float v=data[(graphHead-graphSize+i+GRAPH_N)%GRAPH_N],xx=x+(GRAPH_N-graphSize+i)*step;
                if(!Float.isFinite(v)){have=false;continue;}float yy=y+h-h*Math.max(0,Math.min(1,v/max));
                if(bars){line(c,xx,y+h,xx,yy,hot(),Math.max(1,step*.65f));}else if(have){line(c,lastX,lastY,xx,yy,hot(),1.7f);}
                lastX=xx;lastY=yy;have=true;
            }
        }
        private void miniTach(Canvas c,float x,float y,boolean ok,int rev){
            arc(c,x,y,66,180,180,edge,7);arc(c,x,y,66,337,23,0xffdb2439,7);
            if(ok)arc(c,x,y,66,180,180*Math.min(1,rev/8000f),hot(),7);
            mid(c,ok?String.valueOf(rev):"—",x,y-11,28,ink,true);mid(c,"RPM",x,y+7,11,muted,true);
        }
        private void locked(Canvas c,String name,float x,float y){lock(c,x,y-8);l(c,name,x+17,y,20,muted,true);l(c,"COMING SOON",x+17,y+20,11,muted,false);}
        private String lapLabel(){return lapBest>0?fmt(lapBest,2)+" с":"—";}
        // Illustrative tracing of the historic Zmeinka aerial photo (2021).
        // Normalized artwork only: never used for GPS coordinates, timing or start/finish.
        private void zmeinkaPreview(Canvas c,float x,float y,float w,float h){
            float label=h>=100?22:14;float scale=Math.min((w-14)/260f,(h-label-8)/92f);
            if(scale<=0)return;
            c.save();c.translate(x+(w-260*scale)/2,y+(h-label-92*scale)/2);c.scale(scale,scale);
            Path q=new Path();q.moveTo(13,40);
            q.cubicTo(3,28,21,17,50,12);q.cubicTo(81,6,104,4,131,12);
            q.cubicTo(153,18,162,28,182,30);q.cubicTo(202,32,214,21,229,24);
            q.cubicTo(246,27,256,38,252,46);q.cubicTo(247,55,225,58,208,54);
            q.cubicTo(188,49,171,44,154,41);q.cubicTo(139,38,134,30,119,27);
            q.cubicTo(100,23,88,26,78,32);q.cubicTo(69,39,55,36,49,30);
            q.cubicTo(36,26,27,32,31,40);q.cubicTo(36,51,65,56,95,58);
            q.cubicTo(122,60,143,54,160,63);q.cubicTo(179,73,176,83,155,87);
            q.cubicTo(128,91,101,83,77,78);q.cubicTo(47,73,24,61,13,40);q.close();
            // Low-perspective extruded circuit sculpture. No rectangular grid or map tile.
            c.translate(0,-1);
            // Soft shadow under the track, followed by a layered raised edge.
            c.save();c.translate(2,7);fill(night?0x44000000:0x20000000);p.setStyle(Paint.Style.STROKE);p.setStrokeCap(Paint.Cap.ROUND);p.setStrokeJoin(Paint.Join.ROUND);p.setStrokeWidth(16);c.drawPath(q,p);p.setStyle(Paint.Style.FILL);c.restore();
            for(int depth=5;depth>=1;depth--){c.save();c.translate(0,depth*.8f);fill(night?0xff580c1f:0xff9d253b);p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(10);p.setStrokeCap(Paint.Cap.ROUND);p.setStrokeJoin(Paint.Join.ROUND);c.drawPath(q,p);p.setStyle(Paint.Style.FILL);c.restore();}
            fill(night?0x45ff2447:0x22ed2457);p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(14);c.drawPath(q,p);
            p.setColor(night?0xffe6a3b2:0xff91263c);p.setStrokeWidth(10.2f);c.drawPath(q,p);
            p.setColor(night?0xffc81542:0xffcf1740);p.setStrokeWidth(8.5f);c.drawPath(q,p);
            p.setShader(new LinearGradient(0,0,260,90,new int[]{0xffff7855,0xffff3458,0xffd7093d},null,Shader.TileMode.CLAMP));p.setStrokeWidth(6.7f);c.drawPath(q,p);p.setShader(null);
            p.setColor(0x99ffffff);p.setStrokeWidth(.7f);c.drawPath(q,p);
            p.setStyle(Paint.Style.FILL);
            PathMeasure pm=new PathMeasure(q,true);float length=pm.getLength();
            float[] pos=new float[2],tan=new float[2];for(int i=1;i<=5;i++){if(pm.getPosTan(length*i/6,pos,tan)){float px=pos[0],py=pos[1],tx=tan[0],ty=tan[1];line(c,px-2.2f*tx-1.6f*ty,py-2.2f*ty+1.6f*tx,px,py,Color.WHITE,.9f);line(c,px,py,px-2.2f*tx+1.6f*ty,py-2.2f*ty-1.6f*tx,Color.WHITE,.9f);}}
            c.restore();
            mid(c,h>=100?"ЗМЕИНКА • СХЕМА / PREVIEW":"ЗМЕИНКА • PREVIEW",x+w/2,y+h-2,h>=100?12:9,muted,true);
        }
        private void route(Canvas c,float x,float y,float w,float h){
            double[] lat=new double[300],lon=new double[300];int n=0;
            synchronized(circuitLock){
                boolean ref=!circuitActive&&referenceRoute.length()>1;
                if(!ref&&(circuitStart==0||!circuitTrack.equals(recordedTrack))){if("Змеинка • Владивосток".equals(circuitTrack))zmeinkaPreview(c,x,y,w,h);else mid(c,"GPS • МАРШРУТ НЕ ЗАПИСАН",x+w/2,y+h/2,11,muted,true);return;}
                int size=ref?referenceRoute.length():circuitPoints.length(),step=Math.max(1,(size+298)/299);
                for(int i=0;i<size&&n<300;i+=step){JSONObject q=ref?routePoint(i):circuitPoints.optJSONObject(i);if(q==null||(!ref&&(q.optDouble("accuracy_m",999)<0||q.optDouble("accuracy_m",999)>25)))continue;double a=q.optDouble("lat",Double.NaN),b=q.optDouble("lon",Double.NaN);if(Double.isFinite(a)&&Double.isFinite(b)){lat[n]=a;lon[n]=b;n++;}}
            }
            if(n<2){rule(c,x,y+h,x+w);mid(c,circuitActive?"GPS • ОЖИДАНИЕ ТОЧЕК":"GPS • НЕДОСТАТОЧНО ТОЧЕК",x+w/2,y+h/2,11,muted,true);return;}
            double a=lat[0],b=lat[0],d=lon[0],e=lon[0];for(int i=1;i<n;i++){a=Math.min(a,lat[i]);b=Math.max(b,lat[i]);d=Math.min(d,lon[i]);e=Math.max(e,lon[i]);}
            double k=Math.cos(Math.toRadians((a+b)/2)),dx=Math.max(1e-8,(e-d)*k),dy=Math.max(1e-8,b-a),scale=Math.min(w/dx,h/dy);
            float ox=x+(float)(w-dx*scale)/2,oy=y+(float)(h-dy*scale)/2,px=0,py=0;
            for(int i=0;i<n;i++){float xx=ox+(float)((lon[i]-d)*k*scale),yy=oy+(float)((b-lat[i])*scale);if(i>0)line(c,px,py,xx,yy,hot(),2);px=xx;py=yy;}
            fill(hot());c.drawCircle(px,py,3,p);
        }
        private void flatMetric(Canvas c,String name,String value,String unit,float x,float y){
            l(c,name,x,y,12,muted,true);l(c,value,x,y+33,31,ink,true);l(c,unit,x,y+48,11,muted,false);
        }
        private void boostLabCell(Canvas c,int i,float x,float y){
            int last,min,max,n,head;long at;int[] values=new int[LAB_N];
            synchronized(parseLock){last=labLast[i];min=labMin[i];max=labMax[i];n=labSize[i];head=labHead[i];at=labAt[i];System.arraycopy(labHistory[i],0,values,0,LAB_N);}
            boolean fresh=recording&&n>0&&SystemClock.elapsedRealtime()-at<3000;
            l(c,LAB_NAMES[i],x,y,16,ink,true);l(c,LAB_HINTS[i],x,y+16,11,muted,false);
            l(c,fresh?String.valueOf(last):"—",x,y+50,30,hot(),true);
            text(c,n==0?"нет данных":fresh?"raw":"старые",x+285,y+48,11,muted,false,Paint.Align.RIGHT);
            if(n>1){float gx=x+110,gy=y+25,gw=172,gh=27;int lo=Integer.MAX_VALUE,hi=Integer.MIN_VALUE;
                for(int j=0;j<n;j++){int v=values[(head-n+j+LAB_N)%LAB_N];lo=Math.min(lo,v);hi=Math.max(hi,v);}
                float prevX=0,prevY=0;for(int j=0;j<n;j++){int v=values[(head-n+j+LAB_N)%LAB_N];float xx=gx+j*gw/(LAB_N-1),yy=gy+gh-gh*(v-lo)/(float)Math.max(1,hi-lo);if(j>0)line(c,prevX,prevY,xx,yy,fresh?hot():muted,1.3f);prevX=xx;prevY=yy;}}
            l(c,n>0?"MIN "+min+"   MAX "+max:"—",x,y+66,11,muted,false);rule(c,x,y+73,x+285);
        }
        private void boostScreen(Canvas c,boolean rpmOk,int rev){
            heading(c,"BOOST LAB","6 сырых каналов • не давление • автоматический READ ONLY",35,79);
            text(c,"RPM "+(rpmOk?rev:"—")+"   |   KM/H "+(recording&&lastSpeedTime>0&&SystemClock.elapsedRealtime()-lastSpeedTime<2000?speedEstimate:"—"),972,80,17,ink,true,Paint.Align.RIGHT);
            action(c,"DEEP",575,110);action(c,"OEM CHANNELS",742,110);
            for(int i=0;i<6;i++)boostLabCell(c,i,35+(i%3)*317,126+(i/3)*91);
            int n;float frac=0;boolean running;
            synchronized(boostTestLock){n=boostTests.size();running=activeBoost!=null;if(running)frac=Math.max(0,Math.min(1,(SystemClock.elapsedRealtime()-started-activeBoost.start)/5000f));}
            l(c,boostState(),35,309,20,running?red:ink,true);text(c,"ТЕСТОВ: "+n,972,309,15,muted,true,Paint.Align.RIGHT);
            line(c,35,326,965,326,edge,4);if(running)line(c,35,326,35+930*frac,326,red,4);
            rule(c,24,342,976);action(c,"LOG BOOST • 5 SEC",35,379);action(c,"ЭТАЛОН ШКАЛЫ",655,379);
            l(c,"Сравнение с OEM — пассажиром или по видео после остановки. Закрытая площадка.",35,407,13,muted,false);
            l(c,"STOP: общий ZIP + отдельные тесты + BOOST-LAB.json. Наддув не подтверждён.",35,426,12,muted,false);
        }

        private void oemScreen(Canvas c){
            heading(c,"OEM CHANNELS","Штатные коды Honda XP / WC • проверяем совместимость с Raise",35,79);
            int[] val=new int[OEM_CODES.length];long[] count=new long[OEM_CODES.length],changes=new long[OEM_CODES.length];
            synchronized(parseLock){System.arraycopy(oemLast,0,val,0,val.length);System.arraycopy(oemCount,0,count,0,count.length);System.arraycopy(oemChanges,0,changes,0,changes.length);}
            for(int i=0;i<OEM_CODES.length;i++){
                float x=35+(i%4)*239,y=125+(i/4)*83;
                l(c,OEM_LABELS[i]+" / "+OEM_CODES[i],x,y,13,muted,true);
                l(c,count[i]>0?String.valueOf(val[i]):"—",x,y+34,28,ink,true);
                l(c,count[i]==0?"нет callback":count[i]+" событий / "+changes[i]+" изм.",x,y+52,11,count[i]>1&&changes[i]>0?hot():muted,false);
                rule(c,x,y+60,x+217);
            }
            l(c,"Это не подтверждённые измерения. 0 при подписке может быть значением по умолчанию.",35,382,13,muted,false);
            action(c,"BOOST LAB / НАЗАД",35,420);
            text(c,"STOP → OEM-channels.json",973,420,13,muted,true,Paint.Align.RIGHT);
        }
        private void deepScreen(Canvas c){
            heading(c,"DEEP TELEMETRY","Входящие данные • модуль 7 и метаданные модуля 12",35,79);
            flatMetric(c,"РУЛЬ 7D/08",steerText(),"signed raw • без калибровки",35,121);
            flatMetric(c,"ПОВОРОТ 7D/01",turnAt>0?String.valueOf(turnRaw):"—","маска • последнее",360,121);
            flatMetric(c,"ТОПЛИВО 33/03",fuelRawText(),"raw • не % и не литры",685,121);
            rule(c,24,188,976);
            String a,b;long na,nb;int errors,lengths,discard;
            synchronized(parseLock){a=obdLast[0];b=obdLast[1];na=obdCount[0];nb=obdCount[1];errors=badChecksum;lengths=badLength;discard=discardedBytes;}
            l(c,"OBD 12 • "+obdState,35,212,17,ink,true);
            l(c,"1000   "+a,35,240,15,muted,true);l(c,"Событий: "+na,35,260,12,muted,false);
            l(c,"1001   "+b,510,240,15,muted,true);l(c,"Событий: "+nb,510,260,12,muted,false);
            rule(c,24,279,976);
            flatMetric(c,"CHECKSUM",String.valueOf(errors),"ошибки пакетов",35,302);
            flatMetric(c,"LENGTH",String.valueOf(lengths),"ошибки длины",360,302);
            flatMetric(c,"RESYNC",String.valueOf(discard),"отброшено байтов",685,302);
            l(c,"OBD: только подписка на метаданные. BOOST, температура, напряжение пока не найдены.",35,382,13,muted,false);
            action(c,"BOOST LAB / НАЗАД",35,420);
            text(c,"STOP → DEEP-telemetry.json",973,420,13,muted,true,Paint.Align.RIGHT);
        }
        private void turnIndicators(Canvas c,float y){
            boolean fresh=recording&&turnAt>0&&SystemClock.elapsedRealtime()-turnAt<2000;
            int left=fresh&&(turnRaw&16)!=0?accent:edge,right=fresh&&(turnRaw&8)!=0?accent:edge;
            poly(c,left,392,y,407,y-8,407,y-3,424,y-3,424,y+3,407,y+3,407,y+8);
            poly(c,right,608,y,593,y-8,593,y-3,576,y-3,576,y+3,593,y+3,593,y+8);
            mid(c,"TURN* / "+(fresh?String.valueOf(turnRaw):"—"),500,y+4,10,muted,false);
        }
        private void dashMetric(Canvas c,String name,String value,String unit,float x,float y,float end){
            l(c,name,x,y,15,muted,true);l(c,value,x,y+32,29,ink,true);
            text(c,unit,end-4,y+29,11,muted,false,Paint.Align.RIGHT);
            line(c,x,y+43,end,y+43,edge,0.8f);line(c,x,y+43,x+25,y+43,red,2);
        }
        private void classicCockpit(Canvas c,boolean rpmOk,boolean speedOk,int rev,int vel){
            float cx=500,cy=210,rad=147;float angle=145,sweep=250;
            // Symmetric arc around the true center, open at the bottom.
            angle=145;sweep=250;
            arc(c,cx,cy,rad,angle,sweep,edge,4);arc(c,cx,cy,rad,angle+sweep*7/8f,sweep/8f,red,5);
            if(rpmOk){float q=Math.min(sweep,Math.max(0,sweep*smoothRpm/8000f));arc(c,cx,cy,rad,angle,q,ink,10);if(q>sweep*7/8f)arc(c,cx,cy,rad,angle+sweep*7/8f,q-sweep*7/8f,red,10);}
            for(int i=0;i<=40;i++){double a=Math.toRadians(angle+sweep*i/40f);float u=(float)Math.cos(a),v=(float)Math.sin(a);line(c,cx+u*(rad-7),cy+v*(rad-7),cx+u*(rad-(i%5==0?19:12)),cy+v*(rad-(i%5==0?19:12)),i%5==0?muted:edge,i%5==0?1.7f:0.8f);}
            for(int i=0;i<=8;i++){double a=Math.toRadians(angle+sweep*i/8f);mid(c,String.valueOf(i),cx+(float)Math.cos(a)*(rad+17),cy+(float)Math.sin(a)*(rad+17)+5,15,ink,true);}
            mid(c,"RPM ×1000",500,143,13,muted,true);
            mid(c,speedOk?String.valueOf(vel):gpsFresh()?fmt(gpsKmh,0):"—",500,248,112,ink,true);
            mid(c,speedOk?"km/h • CAN":gpsFresh()?"km/h • GPS":"km/h",500,274,16,muted,true);mid(c,rpmOk?rev+" RPM":"— RPM",500,315,29,red,true);
            dashMetric(c,"COOLANT","—","°C",26,48,153);dashMetric(c,"CVT","—","°C",175,48,303);
            dashMetric(c,"OIL TEMP","—","°C",26,135,153);dashMetric(c,"BATTERY","—","V",175,135,303);
            dashMetric(c,"BOOST","—","bar",26,222,153);dashMetric(c,"OIL LIFE",fmt(Math.max(0,oilRemaining()),0),"км",175,222,303);
            l(c,"Ручной остаток",175,284,10,muted,false);
            dashMetric(c,"TRIP A",tripDistance(),"км",720,38,974);
            dashMetric(c,"СРЕДНИЙ РАСХОД",consumption(101,106),"л/100 км",720,112,974);
            dashMetric(c,"ЗАПАС ХОДА*",remaining(),"км",720,186,974);
            dashMetric(c,"GPS",gpsFresh()?fmt(gpsKmh,0):"—","км/ч",720,260,974);
            rule(c,24,352,976);
            l(c,"ПОЕЗДКА",26,374,13,muted,true);l(c,observedSeconds>0?fmt(distanceKm,2)+" км":"—",26,409,30,red,true);
            mid(c,"MAX SPEED",500,374,13,muted,true);mid(c,maxSpeed>=0?maxSpeed+" км/ч":"—",500,409,30,ink,true);
            text(c,"CAN FRAMES",973,374,13,muted,true,Paint.Align.RIGHT);text(c,String.valueOf(frames.get()),973,409,30,red,true,Paint.Align.RIGHT);
        }
        private float trackY(float x){return 93-65*Math.min(1,Math.max(0,(x-24)/305f));}
        private void digitalSpeed(Canvas c,String v,float center,float top,float height){
            if(!v.matches("[0-9]+")){mid(c,v,center,top+height*.85f,height*.9f,ink,true);return;}
            float w=height*.64f,gap=height*.12f,x=center-(v.length()*w+(v.length()-1)*gap)/2;
            int[] masks={63,6,91,79,102,109,125,7,127,111};
            for(int i=0;i<v.length();i++){int mask=masks[v.charAt(i)-'0'];c.save();c.translate(x+i*(w+gap),top);c.scale(w/100,height/160);
                int[][] seg={{13,0,85,0,99,13,85,25,15,25,0,12},{88,16,100,29,100,65,87,78,74,65,74,29},{88,82,100,95,100,131,87,145,74,131,74,95},{13,135,85,135,99,148,86,160,14,160,0,148},{0,95,13,82,26,95,26,131,13,145,0,131},{0,29,13,16,26,29,26,65,13,78,0,65},{14,68,85,68,98,80,85,92,14,92,1,80}};
                for(int q=0;q<7;q++)if((mask&(1<<q))!=0){float[] xy=new float[seg[q].length];for(int j=0;j<xy.length;j++)xy[j]=seg[q][j];poly(c,ink,xy);}
                c.restore();
            }
        }
        private void trackCockpit(Canvas c,boolean rpmOk,boolean speedOk,int rev,int vel){
            float progress=rpmOk?Math.min(1,Math.max(0,smoothRpm/8000f)):0;
            for(int i=0;i<32;i++){
                float xx=25+i*29.55f,nx=xx+27.1f,yy=trackY(xx),ny=trackY(nx);
                int color=i>=28?red:(night?0xff24272c:0xffd9dce1);
                if((i+1)/32f<=progress)color=i>=28?(night?0xffff8195:0xfff34b68):ink;
                poly(c,color,xx,yy, nx,ny, nx,ny+42,xx,yy+42);
                line(c,xx,yy,nx,ny,i>=28?red:muted,.9f);
            }
            line(c,24,trackY(24)-5,329,trackY(329)-5,red,1.8f);line(c,329,trackY(329)-5,972,trackY(972)-5,red,1.8f);
            for(int i=0;i<=8;i++){float xx=25+i*118;mid(c,String.valueOf(i),xx,trackY(xx)+57,15,i>=7?red:muted,true);}
            text(c,rpmOk?rev+" RPM":"— RPM",973,121,29,ink,true,Paint.Align.RIGHT);
            line(c,25,134,975,134,edge,.8f);
            dashMetric(c,"OIL TEMP","—","°C",26,170,235);dashMetric(c,"COOLANT","—","°C",26,229,235);
            dashMetric(c,"OIL LIFE",fmt(Math.max(0,oilRemaining()),0),"км",26,288,235);
            line(c,256,164,235,337,red,1.5f);
            if(night){for(int i=0;i<7;i++){float yy=294+i*7;line(c,300-i*5,yy,700+i*5,yy,0x263e0c15,.8f);}for(int i=0;i<9;i++)line(c,500,284,290+i*52,340,0x263e0c15,.8f);}
            digitalSpeed(c,speedOk?String.valueOf(vel):gpsFresh()?fmt(gpsKmh,0):"—",500,163,138);
            mid(c,speedOk?"KM/H • CAN":gpsFresh()?"KM/H • GPS":"KM/H",500,329,18,muted,true);
            mid(c,"GEAR",780,180,14,muted,true);mid(c,"—",780,267,74,ink,true);mid(c,"P  R  N  D  S",780,298,15,muted,true);
            line(c,849,168,834,313,edge,1);mid(c,"GPS",916,185,13,muted,true);mid(c,gpsFresh()?fmt(gpsKmh,0):"—",916,243,38,ink,true);mid(c,"KM/H",916,264,12,muted,true);
            rule(c,24,350,976);flatMetric(c,"TRIP A",tripDistance(),"км",35,372);
            flatMetric(c,"СРЕДНИЙ РАСХОД",consumption(101,106),"л/100 км",370,372);
            flatMetric(c,"ЗАПАС ХОДА*",remaining(),"км",735,372);
            line(c,322,363,302,426,red,1.6f);line(c,687,363,667,426,red,1.6f);
        }
        private void techIcon(Canvas c,int i,float x,float y){
            fill(ink);p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(1.7f);
            if(i==0){Path q=new Path();q.moveTo(x,y+5);q.lineTo(x+7,y+9);q.lineTo(x+22,y+9);q.lineTo(x+32,y+2);q.lineTo(x+25,y+18);q.lineTo(x+7,y+18);q.close();c.drawPath(q,p);c.drawLine(x+9,y+3,x+21,y+3,p);}
            else if(i==1){c.drawRect(x+4,y+4,x+28,y+20,p);c.drawLine(x,y+9,x+4,y+9,p);c.drawLine(x+12,y,x+22,y,p);}
            else if(i==2){c.drawRoundRect(x+9,y,x+25,y+23,4,4,p);c.drawLine(x+17,y+5,x+17,y+18,p);}
            else if(i==3||i==4){c.drawRoundRect(x+12,y,x+20,y+18,4,4,p);c.drawCircle(x+16,y+19,5,p);c.drawLine(x+24,y+4,x+31,y+4,p);}
            else if(i>=5&&i<=8){c.drawCircle(x+16,y+12,11,p);c.drawCircle(x+16,y+12,4,p);if(i<=6)c.drawArc(x+3,y-1,x+29,y+25,20,100,false,p);}
            else if(i==9){c.drawOval(x+6,y-2,x+26,y+26,p);for(int j=0;j<3;j++)c.drawLine(x+10+j*5,y+5,x+10+j*5,y+19,p);}
            else if(i==10){c.drawRect(x+2,y+5,x+30,y+22,p);c.drawLine(x+7,y+2,x+12,y+2,p);c.drawLine(x+21,y+2,x+26,y+2,p);c.drawLine(x+8,y+13,x+15,y+13,p);c.drawLine(x+22,y+10,x+22,y+17,p);c.drawLine(x+18,y+13,x+26,y+13,p);}
            else{c.drawRoundRect(x+5,y+2,x+15,y+22,2,2,p);c.drawRect(x+20,y+7,x+30,y+22,p);}
            p.setStyle(Paint.Style.FILL);
        }
        private void glowLine(Canvas c,float x,float y,float end){line(c,x,y,end,y,night?0x30ff153e:0x20c91632,5);fadedRule(c,x,y,end);}
        private void gMeter(Canvas c,float x,float y,float r){
            boolean gx=gLatFresh(),gy=gLongFresh();fill(edge);p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(1);
            for(int i=1;i<=3;i++)c.drawCircle(x,y,r*i/3,p);p.setStyle(Paint.Style.FILL);
            line(c,x-r,y,x+r,y,muted,1);line(c,x,y-r,x,y+r,muted,1);
            mid(c,"G-METER",x,y-r-15,14,ink,true);
            if(gx&&gy){float a=(float)Math.max(-1,Math.min(1,gLat/1.5)),b=(float)Math.max(-1,Math.min(1,gLong/1.5));float m=(float)Math.sqrt(a*a+b*b);if(m>1){a/=m;b/=m;}
                fill(0x55ff2447);c.drawCircle(x+a*r,y-b*r,9,p);fill(hot());c.drawCircle(x+a*r,y-b*r,4,p);
            }else if(gy){float b=(float)Math.max(-1,Math.min(1,gLong/1.5));fill(hot());c.drawCircle(x,y-b*r,4,p);}
            mid(c,"LONG "+(gy?fmt(gLong,2):"—")+" g",x,y+r+17,12,ink,true);
            mid(c,"LAT "+(gx?fmt(gLat,2):"—")+" g • GPS",x,y+r+32,11,muted,false);
        }
        private void finishFlag(Canvas c,float x,float y){
            // Vector checkered finish flag; contrast follows the current theme.
            c.save();c.translate(x,y);
            int light=0xfffafafa,dark=0xff18191c;
            line(c,1,1,1,20,ink,1.8f);
            Path flag=new Path();flag.moveTo(2,1);flag.lineTo(22,3);flag.lineTo(22,15);flag.lineTo(2,13);flag.close();
            fill(light);c.drawPath(flag,p);
            for(int row=0;row<3;row++)for(int col=0;col<4;col++){
                if(((row+col)&1)==0){
                    float a=2+5*col,b=a+5,ya=1+4*row+.5f*col,yb=ya+.5f;
                    poly(c,dark,a,ya,b,yb,b,yb+4,a,ya+4);
                }
            }
            fill(ink);p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(.9f);c.drawPath(flag,p);p.setStyle(Paint.Style.FILL);
            c.restore();
        }
        private void trophy(Canvas c,float x,float y,float k,int color){
            c.save();c.translate(x,y);c.scale(k,k);fill(color);p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(2);p.setStrokeCap(Paint.Cap.ROUND);p.setStrokeJoin(Paint.Join.ROUND);
            Path cup=new Path();cup.moveTo(6,2);cup.lineTo(22,2);cup.lineTo(20,12);cup.quadTo(14,20,8,12);cup.close();c.drawPath(cup,p);
            Path handles=new Path();handles.moveTo(6,4);handles.lineTo(1,4);handles.quadTo(1,13,9,13);handles.moveTo(22,4);handles.lineTo(27,4);handles.quadTo(27,13,19,13);c.drawPath(handles,p);p.setStyle(Paint.Style.FILL);line(c,14,17,14,24,color,3);line(c,7,25,21,25,color,3);c.restore();
        }
        private void sportTile(Canvas c,float x,float y,float w,float h,boolean selected){
            Path q=new Path();q.moveTo(x+10,y);q.lineTo(x+w,y);q.lineTo(x+w-10,y+h);q.lineTo(x,y+h);q.close();
            fill(panel);p.setShader(new LinearGradient(x,y,x+w,y+h,night?new int[]{selected?0xff650b20:0xff271218,0xff100c10,selected?0xff730d24:0xff30131c}:new int[]{selected?0xffffe2e7:0xfff8f9fa,0xffffffff,0xffffedf0},null,Shader.TileMode.CLAMP));c.drawPath(q,p);p.setShader(null);
            p.setColor(hot());p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(selected?2:1.1f);c.drawPath(q,p);p.setStyle(Paint.Style.FILL);
        }
        private void fadeArtEdge(Canvas c,float x,float y,float w,float h,boolean left){
            fill(base);p.setShader(new LinearGradient(x,y,x+w,y,new int[]{left?base:base&0x00ffffff,left?base&0x00ffffff:base},null,Shader.TileMode.CLAMP));c.drawRect(x,y,x+w,y+h,p);p.setShader(null);
        }
        private void fadeArtBottom(Canvas c,float x,float y,float w,float h){
            fill(base);p.setShader(new LinearGradient(x,y,x,y+h,new int[]{base&0x00ffffff,base},null,Shader.TileMode.CLAMP));c.drawRect(x,y,x+w,y+h,p);p.setShader(null);
        }
        // Visual warning only, based on fresh read-only RPM. No ECU threshold is inferred.
        private void rpmEdgeGlow(Canvas c,boolean rpmOk,int rev){
            if(!rpmOk||rev<2500)return;
            float strength=Math.max(0,Math.min(1f,(rev-2500)/4000f));
            float pulse=.91f+.09f*(float)Math.sin(SystemClock.elapsedRealtime()*Math.PI/1500.0);
            float gain=(.22f+.78f*strength)*pulse*(night?1f:.82f);
            int color=(Math.round(220*gain)<<24)|0x00ff204a;
            int halo=(Math.round(78*gain)<<24)|0x00ff204a;
            for(int side=0;side<2;side++){
                c.save();if(side==1){c.translate(1000,0);c.scale(-1,1);}
                fill(color);p.setShader(new LinearGradient(0,0,95,0,new int[]{halo,0x00ff204a},null,Shader.TileMode.CLAMP));c.drawRect(0,0,95,445,p);p.setShader(null);
                for(int n=0;n<6;n++){
                    float y=13+n*25,x=48-n*7.0f;
                    float stage=Math.max(0,Math.min(1f,(rev-(2500+n*420))/650f));
                    float a=gain*(.24f+.76f*stage);
                    Path fin=new Path();fin.moveTo(x,y);fin.lineTo(x+42,y-10);fin.lineTo(x+23,y+8);fin.lineTo(x-9,y+19);fin.close();
                    fill(color);p.setShader(new LinearGradient(x-9,y+19,x+42,y-10,new int[]{(Math.round(235*a)<<24)|0x00ff204a,(Math.round(100*a)<<24)|0x00ff204a,0x00ff204a},null,Shader.TileMode.CLAMP));c.drawPath(fin,p);p.setShader(null);
                }
                line(c,7,177,64,7,halo,7);line(c,7,177,64,7,color,1.8f);
                line(c,7,438,29,359,halo,7);line(c,7,438,29,359,color,1.8f);
                c.restore();
            }
        }
        private void typeR(Canvas c,boolean rpmOk,boolean speedOk,int rev,int vel){
            // Artwork beneath instruments and the LAP tile, identical geometry in both palettes.
            c.save();c.clipRect(0,198,1000,445);
            if(sharedHome!=null){
                art(c,sharedHome,126,190,748,252);
                if(wheelRenderer!=null){
                    boolean fresh=recording&&(speedOk||gpsFresh());
                    float visualSpeed=speedOk?vel:gpsFresh()?gpsKmh:0f;
                    wheelRenderer.draw(c,126,190,748,252,SystemClock.elapsedRealtime(),visualSpeed,fresh);
                }
            }else art(c,night?homeNight:homeDay,126,190,748,252);
            c.restore();rpmEdgeGlow(c,rpmOk,rev);
            float lastX=0,lastY=0;
            for(int i=0;i<=80;i++){float f=i/80f,xx=80+840*f,yy=111-66*(float)Math.sin(Math.PI*f);
                if(i>0){line(c,lastX,lastY,xx,yy,i<=65?edge:0xff8a1830,10);
                    if(rpmOk&&i*100<=smoothRpm){int col=i<35?(night?0xfff6f7f9:0xff26303a):i<55?0xffffc326:i<65?0xffff8426:hot();line(c,lastX,lastY,xx,yy,col,8);}
                    line(c,lastX,lastY-7,xx,yy-7,muted,1);
                }
                if(i%2==0){line(c,xx,yy+7,xx,yy+(i%10==0?18:11),muted,1);if(i%10==0)mid(c,String.valueOf(i/10),xx,yy+34,16,ink,true);}
                lastX=xx;lastY=yy;
            }
            for(int i=0;i<12;i++){float x=306+i*34,y=24-13*(float)Math.sin(i*Math.PI/11);boolean active=rpmOk&&rev>=1000+i*500;
                int col=i<4?(night?0xfff7f8fb:0xff37404b):i<7?0xffffc52b:i<9?0xffff8727:hot();
                if(active){fill(night?0x55ffffff:0x15545454);c.drawRoundRect(x-2,y-2,x+29,y+13,5,5,p);}
                poly(c,active?col:edge,x+4,y,x+27,y,x+23,y+10,x,y+10);
            }
            String speedValue=speedOk?String.valueOf(vel):gpsFresh()?fmt(gpsKmh,0):"—";
            fill(base);p.setTypeface(raceDigits);p.setTextAlign(Paint.Align.CENTER);p.setTextSize(112);p.setTextSkewX(-.07f);p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(4.5f);p.setStrokeJoin(Paint.Join.ROUND);c.drawText(speedValue,500,184,p);p.setStyle(Paint.Style.FILL);p.setTextSkewX(0);
            racingNumber(c,speedValue,500,184,112,ink);
            String speedUnit=speedOk?"km/h • CAN":gpsFresh()?"km/h • GPS":"km/h";
            fill(base);p.setTypeface(heavy);p.setTextSize(15);p.setTextAlign(Paint.Align.CENTER);p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(2.5f);p.setStrokeJoin(Paint.Join.ROUND);c.drawText(speedUnit,500,204,p);p.setStyle(Paint.Style.FILL);
            mid(c,speedUnit,500,204,15,ink,true);
            racingNumber(c,rpmOk?String.valueOf(rev):"—",158,183,57,ink);mid(c,"RPM",158,204,15,muted,true);glowLine(c,30,217,270);
            l(c,"RANGE",30,252,13,muted,true);l(c,remaining()+" km",30,281,28,ink,true);fadedRule(c,30,293,270);
            l(c,"TRIP A",30,316,13,muted,true);l(c,tripDistance()+" km",30,342,26,ink,true);fadedRule(c,30,354,270);
            l(c,"AVG",30,378,13,muted,true);l(c,consumption(101,106)+" l/100",30,402,23,ink,true);
            mid(c,"STEER RAW",866,153,13,muted,true);racingNumber(c,steerText(),866,191,35,ink);glowLine(c,755,208,970);
            gMeter(c,866,325,72);
            Path lap=new Path();lap.moveTo(306,386);lap.lineTo(720,386);lap.lineTo(704,438);lap.lineTo(290,438);lap.close();
            fill(panel);p.setShader(new LinearGradient(290,386,720,438,night?new int[]{0xff230812,0xee120b12,0xff3d0919}:new int[]{0xffffedf1,0xfaffffff,0xffffdfe7},null,Shader.TileMode.CLAMP));c.drawPath(lap,p);p.setShader(null);
            p.setStyle(Paint.Style.STROKE);p.setColor(night?0x66ff2050:0x33e91b46);p.setStrokeWidth(7);c.drawPath(lap,p);p.setColor(hot());p.setStrokeWidth(1.7f);c.drawPath(lap,p);p.setStyle(Paint.Style.FILL);
            trophy(c,325,398,1.05f,hot());l(c,"LAP",365,421,23,ink,true);line(c,433,397,433,430,edge,1);
            LastTrack recent=lastTrack;String mode=recent==null?"LAST RESULT":recent.mode.equals("LAP")?"LAST LAP":recent.mode;
            l(c,mode,453,402,12,muted,true);l(c,recent==null?"—":timeLabel(recent.seconds),453,429,27,ink,true);
            text(c,"›",691,421,25,hot(),true,Paint.Align.RIGHT);
        }
        private void art(Canvas c,Bitmap b,float x,float y,float w,float h){if(b==null)return;float k=Math.min(w/b.getWidth(),h/b.getHeight());float ww=b.getWidth()*k,hh=b.getHeight()*k;fill(Color.WHITE);p.setFilterBitmap(true);c.drawBitmap(b,null,new RectF(x+(w-ww)/2,y+(h-hh)/2,x+(w+ww)/2,y+(h+hh)/2),p);p.setFilterBitmap(false);}
        private void chip(Canvas c,String name,float x,float y,float w,boolean active){fill(active?(night?0xff46101c:0xffffdce4):panel);c.drawRoundRect(x,y,x+w,y+32,7,7,p);fill(hot());p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(1);c.drawRoundRect(x,y,x+w,y+32,7,7,p);p.setStyle(Paint.Style.FILL);mid(c,name,x+w/2,y+21,13,ink,true);}
        private void speedIcon(Canvas c,float x,float y,int color){
            fill(color);p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(2.2f);c.drawArc(x,y,x+30,y+30,180,180,false,p);p.setStyle(Paint.Style.FILL);line(c,x+15,y+15,x+24,y+6,color,2);c.drawCircle(x+15,y+15,2.4f,p);
        }
        private void trackTile(Canvas c,int i,float x,float y,float w,float h){
            boolean active=dragMode==i+1||(i==8&&circuitActive);sportTile(c,x,y,w,h,active);
            if(i==8||i==9){if(i==8)finishFlag(c,x+13,y+11);else trophy(c,x+12,y+10,.85f,ink);}
            else if(i==2||i==5||i==6||i==7)finishFlag(c,x+13,y+11);else speedIcon(c,x+12,y+12,ink);
            String name=i<8?dragNames[i]:i==8?"CIRCUIT":"REPORT";
            String unit=i==0||i==1?"km/h":i==3||i==4?"mph":i==2?"402.336 m":i==5?"201.168 m":i==6?"804.672 m":i==7?"LEGACY":i==8?"GPS / LAP":"HISTORY";
            mid(c,name,x+w*.63f,y+24,18,ink,true);mid(c,unit,x+w*.63f,y+42,11,muted,true);
        }
        private void newTrack(Canvas c,boolean rpmOk,boolean speedOk,int rev,int vel){
            l(c,circuitTrack,20,78,18,ink,true);
            text(c,(speedOk?vel+" km/h":"— km/h")+"   /   "+(rpmOk?rev+" RPM":"— RPM"),980,78,20,ink,true,Paint.Align.RIGHT);
            sportTile(c,18,91,310,197,false);
            fill(hot());c.drawRoundRect(32,101,63,131,4,4,p);trophy(c,35,104,.82f,Color.WHITE);l(c,"LAP / RECORD",73,123,20,ink,true);
            l(c,"BEST LAP • ТРАССА",33,144,12,muted,true);l(c,lapRecordLabel(),33,175,29,ink,true);
            fadedRule(c,33,186,310);
            for(int i=0;i<4;i++){int mode=new int[]{0,3,1,2}[i];float yy=203+i*21;l(c,dragNames[mode],33,yy,13,muted,true);text(c,timeLabel(bestFor(dragNames[mode])),306,yy,15,ink,true,Paint.Align.RIGHT);}
            route(c,321,49,669,244);
            for(int i=0;i<10;i++)trackTile(c,i,18+(i%5)*194,298+(i/5)*64,188,57);
            String state; synchronized(dragLock){state=dragState;}
            l(c,state,22,437,13,muted,true);text(c,"CAN / GPS • ESTIMATE",978,437,11,hot(),true,Paint.Align.RIGHT);
        }
        private void drawReportTrace(Canvas c,JSONArray points,float x,float y,float w,float h){
            fill(panel);c.drawRoundRect(x,y,x+w,y+h,6,6,p);
            if(points==null||points.length()<2){mid(c,"GPS TRACE • нет сохранённых точек",x+w/2,y+h/2,13,muted,true);return;}
            double minA=90,maxA=-90,minB=180,maxB=-180;int n=points.length();
            for(int i=0;i<n;i++){JSONArray q=points.optJSONArray(i);if(q==null)continue;double a=q.optDouble(0),b=q.optDouble(1);minA=Math.min(a,minA);maxA=Math.max(a,maxA);minB=Math.min(b,minB);maxB=Math.max(b,maxB);}
            double cos=Math.cos(Math.toRadians((minA+maxA)/2)),dx=Math.max(1e-8,(maxB-minB)*cos),dy=Math.max(1e-8,maxA-minA),k=Math.min((w-26)/dx,(h-20)/dy);
            float ox=x+(w-(float)(dx*k))/2,oy=y+(h-(float)(dy*k))/2;Path q=new Path();float firstX=0,firstY=0,lastX=0,lastY=0;
            for(int i=0;i<n;i++){JSONArray a=points.optJSONArray(i);if(a==null)continue;lastX=ox+(float)((a.optDouble(1)-minB)*cos*k);lastY=oy+(float)((maxA-a.optDouble(0))*k);if(i==0){firstX=lastX;firstY=lastY;q.moveTo(lastX,lastY);}else q.lineTo(lastX,lastY);}
            fill(night?0x55ff2447:0x33c91632);p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(10);p.setStrokeJoin(Paint.Join.ROUND);p.setStrokeCap(Paint.Cap.ROUND);c.drawPath(q,p);p.setColor(hot());p.setStrokeWidth(4);c.drawPath(q,p);p.setStyle(Paint.Style.FILL);fill(ink);c.drawCircle(firstX,firstY,4,p);fill(hot());c.drawCircle(lastX,lastY,4,p);
        }
        private void reportScreen(Canvas c){
            JSONArray h=trackHistory;int n=h.length(),i=reportIndex<0?n-1:Math.max(0,Math.min(n-1,reportIndex));JSONObject q=h.optJSONObject(i);
            sportTile(c,300,75,675,78,true);fill(hot());c.drawRoundRect(315,88,361,135,5,5,p);trophy(c,323,96,1.05f,Color.WHITE);
            l(c,q==null?"TRACK REPORT":q.optString("mode")+" / REPORT",374,99,15,muted,true);
            l(c,q==null?"—":timeLabel(q.optDouble("seconds_estimate",-1)),374,136,35,ink,true);
            text(c,q!=null&&q.optBoolean("new_record")?"PERSONAL BEST":"LAST RESULT",953,128,15,hot(),true,Paint.Align.RIGHT);
            l(c,"SESSION TIMELINE",24,83,15,ink,true);
            JSONArray splits=q==null?null:q.optJSONArray("splits");int count=splits==null?0:Math.min(7,splits.length());
            float last=112;for(int j=0;j<count+2;j++){float yy=112+j*29;line(c,35,last,35,yy,edge,2);fill(j==count+1?hot():ink);c.drawCircle(35,yy,5,p);String name=j==0?"START":j==count+1?"FINISH":splits.optJSONObject(j-1).optString("label");String value=j==0?"0.00 s":j==count+1?(q==null?"—":timeLabel(q.optDouble("seconds_estimate",-1))):timeLabel(splits.optJSONObject(j-1).optDouble("seconds",-1));l(c,name,51,yy+5,13,ink,true);text(c,value,284,yy+5,13,muted,true,Paint.Align.RIGHT);last=yy;}
            flatMetric(c,"CATEGORY RECORD",q==null?"—":timeLabel(q.optDouble("category_best",-1)),"CAN / GPS • estimate",315,174);
            flatMetric(c,"MAX SPEED",q!=null&&q.has("max_kmh")?fmt(q.optDouble("max_kmh"),1):"—","km/h",550,174);
            flatMetric(c,"CAN SAMPLE GAP",q!=null&&q.has("max_sample_gap_ms")?fmt(q.optDouble("max_sample_gap_ms"),0):"—","ms",780,174);
            if(q!=null&&"LAP".equals(q.optString("mode"))){l(c,q.optString("track"),316,244,14,ink,true);text(c,"GPS • "+fmt(q.optDouble("distance_m_estimate",0),0)+" m",956,244,13,muted,true,Paint.Align.RIGHT);drawReportTrace(c,q.optJSONArray("trace"),320,250,636,112);}
            else if(q!=null){double dist=q.optDouble("distance_m",0);line(c,330,264,947,264,edge,10);line(c,330,264,947,264,hot(),4);finishFlag(c,920,238);l(c,"START",330,290,13,muted,true);text(c,dist>0?fmt(dist,1)+" m":"FINISH",947,290,13,muted,true,Paint.Align.RIGHT);}
            l(c,n==0?"Нет сохранённых замеров":"Запись "+(i+1)+" / "+n+" • "+(q==null?"":q.optString("source","оценка")),25,375,13,muted,true);
            String[] buttons={"‹ PREV","NEXT ›","HISTORY","BACK"};for(int j=0;j<4;j++){sportTile(c,20+j*244,391,234,43,false);mid(c,buttons[j],137+j*244,418,16,ink,true);}
        }
        private void technicalScreen(Canvas c){
            c.save();c.clipRect(445,132,1000,400);art(c,sharedTech!=null?sharedTech:civicProfile,455,132,740,299);c.restore();fadeArtEdge(c,445,132,90,268,true);fadeArtBottom(c,445,376,555,24);
            l(c,"OIL LIFE",552,80,14,muted,true);racingNumber(c,oilLabel(),758,111,35,ink);
            mid(c,"Остаток по журналу • не датчик",758,129,12,muted,false);
            for(int j=0;j<6;j++){int i=techSheet*6+j;float y=76+j*50;techIcon(c,i,30,y+2);l(c,techNames[i],83,y+13,18,ink,true);String v=techValue(i);if(v.length()>18)v=v.substring(0,17)+"…";
                text(c,v,505,y+13,17,i==0?hot():ink,true,Paint.Align.RIGHT);fadedRule(c,25,y+31,512);}
            l(c,"Осмотр владельца • без чтения DTC",548,370,12,muted,false);l(c,"РУЛЬ RAW: "+steerText(),548,389,14,ink,true);
            freeAction(c,techSheet==0?"ДАЛЕЕ 1/2  ›":"‹  НАЗАД 2/2",25,404,190,true);freeAction(c,"ОДОМЕТР",235,404,220,false);freeAction(c,"GPS НАСТРОЙКА",565,404,410,false);
        }
        private void moduleScreen(Canvas c,boolean rpmOk,int rev){
            if(!moduleG){c.save();c.clipRect(150,91,850,445);art(c,sharedRear!=null?sharedRear:rearProfile,152,128,696,333);c.restore();fadeArtEdge(c,152,145,121,300,true);fadeArtEdge(c,727,145,121,300,false);fadeArtBottom(c,152,428,696,17);}
            freeAction(c,"3D",310,62,185,!moduleG);freeAction(c,"G-METER",505,62,185,moduleG);
            if(moduleG)gMeter(c,500,235,116);
            String[] a={"RPM","TRIP A","AVG","RANGE","STEER RAW","FUEL RAW"};
            String[] b={rpmOk?String.valueOf(rev):"—",tripDistance(),consumption(101,106),remaining(),steerText(),fuelRawText()};
            String[] u={"r/min","km","l/100 km","km","raw","raw"};
            for(int i=0;i<6;i++){float xx=i<3?30:735,yy=115+(i%3)*78;l(c,a[i],xx,yy,15,muted,true);racingNumber(c,b[i],xx+104,yy+40,36,ink);text(c,u[i],xx+230,yy+40,12,muted,false,Paint.Align.RIGHT);fadedRule(c,xx,yy+57,xx+230);}
            freeAction(c,"TRIP / STATS  ›",30,355,210,true);freeAction(c,"FUEL / TRIP  ›",760,355,210,false);
            fadedRule(c,20,397,980);
            String[] names={"TRIP","FUEL","ENGINEERING","GPS / G-METER","DATA LOG"};
            for(int i=0;i<5;i++){freeAction(c,names[i],20+i*194,404,182,false);if(i>0)line(c,14+i*194,408,8+i*194,433,hot(),1.2f);}
        }
        @Override public boolean onTouchEvent(android.view.MotionEvent e){
            if(e.getAction()==android.view.MotionEvent.ACTION_DOWN)return true;
            if(e.getAction()!=android.view.MotionEvent.ACTION_UP)return true;
            float x=(e.getX()-offsetX)/viewScale,y=(e.getY()-offsetY)/viewScale;
            if(x<0||x>1000||y<0||y>445)return true;
            if(page==0){if(x>=290&&x<=720&&y>=386&&y<=438)selectPage(6);performClick();return true;}
            if(page==3){
                if(y>=60&&y<=97&&x>=310&&x<=690)moduleG=x>=500;
                else if(y>=350&&y<394){if(x<260)selectPage(1);else if(x>735)selectPage(4);}
                else if(y>=399){int i=Math.min(4,Math.max(0,(int)((x-20)/194)));if(i==0)selectPage(1);if(i==1)selectPage(4);if(i==2)showMenu();if(i==3)configureSpeedGps();if(i==4)selectPage(5);}
            }else if(page==4&&y>=375){if(x<500)showFuel();else exportFuel();}
            else if(page==5&&y>=355){if(x<500)chooseBundle();else showMenu();}
            else if(page==6){if(y>=298&&y<419&&x>=18){int i=Math.min(4,(int)((x-18)/194))+(y>=362?5:0);if(i<8)armDrag(i+1);else if(i==8)trackActions();else{reportIndex=-1;selectPage(11);}}else if(y>=91&&y<288&&x<328){reportIndex=-1;selectPage(11);}}else if(page==11){if(y>=391){int i=Math.min(3,(int)(x/244));if(i==3)selectPage(6);else if(i==2)showTrackHistory();else{int n=trackHistory.length(),p=reportIndex<0?n-1:reportIndex;reportIndex=Math.max(0,Math.min(n-1,p+(i==0?-1:1)));}}}
            else if(page==8){if(y>=92&&y<120&&x>=700)selectPage(9);else if(y>=92&&y<120&&x>=550)selectPage(10);else if(y>=350&&y<397){if(x<600)startBoostTest();else boostReference();}}
            else if((page==9||page==10)&&y>=395)selectPage(8);
            else if(page==7){if(y>=397){if(x<225)techSheet=1-techSheet;else if(x<500)editTechOdo();else configureSpeedGps();}else if(x<535&&y>=60&&y<378){int i=Math.max(0,Math.min(5,(int)((y-64)/50)))+techSheet*6;techEdit(i);}}
            else if(page==1&&y>=375)selectPage(4);
            else if(page==2&&y>=375)showMenu();
            performClick();return true;
        }
        @Override public boolean performClick(){super.performClick();return true;}
        @Override protected void onDraw(Canvas c){
            super.onDraw(c);base=night?0xff000000:0xffffffff;ink=night?0xfff6f7f9:0xff15191f;muted=night?0xffa6aeb8:0xff515963;red=night?0xffff344c:0xffc91632;edge=night?0xff30353c:0xffd6dbe2;panel=night?0xff101216:0xfff2f4f6;accent=night?0xff55d6a5:0xff087649;
            c.drawColor(base);float k=Math.min(getWidth()/1000f,getHeight()/445f);if(k<=0)return;viewScale=k;offsetX=(getWidth()-1000*k)/2;offsetY=(getHeight()-445*k)/2;c.save();c.translate(offsetX,offsetY);c.scale(k,k);
            long now=SystemClock.elapsedRealtime();boolean rpmOk=recording&&rpmEstimate>=0&&now-lastRpmTime<2000,speedOk=recording&&speedEstimate>=0&&now-lastSpeedTime<2000;
            int rev=rpmEstimate,vel=speedEstimate;if(rpmOk){float step=Math.min(1f,Math.max(.08f,(now-drawTime)/150f));smoothRpm=smoothRpm<0?rev:smoothRpm+(rev-smoothRpm)*step;}else smoothRpm=-1;drawTime=now;
            if(page!=0){
            if(wheelRenderer!=null)wheelRenderer.pause();
            poly(c,red,12,10,23,10,8,39,0,39);poly(c,red,29,10,40,10,25,39,15,39);
            l(c,"HONDA | Performance 2.0",47,25,20,ink,true);l(c,"CIVIC FK7   /   "+(page==1?"TRIP":page==2?"DIAGNOSTICS":page==4?"FUEL":page==5?"LOGS":(page==6||page==11)?"TRACK":page==7?"TECHNICAL":page==8?"BOOST":page==9?"OEM CHANNELS":page==10?"DEEP TELEMETRY":"MODULES"),49,46,12,muted,true);
            text(c,recording?"● REC":"● STANDBY",977,28,17,recording?accent:muted,true,Paint.Align.RIGHT);
            text(c,"2.2.1   /   READ ONLY",977,45,11,muted,false,Paint.Align.RIGHT);line(c,12,53,988,53,edge,1);line(c,12,53,285,53,red,2);
            }
            if(page==0){
                typeR(c,rpmOk,speedOk,rev,vel);
            }else if(page==1){
                heading(c,"Trip","Скорость по CAN • последние 60 с",35,82);graph(c,graphSpeed,35,119,580,164,60,false);
                l(c,"km/h",35,112,11,muted,false);l(c,"−60 с",35,302,11,muted,false);text(c,"сейчас",615,302,11,muted,false,Paint.Align.RIGHT);
                flatMetric(c,"ДИСТАНЦИЯ",observedSeconds>0?fmt(distanceKm,2):"—","км • по записи",675,84);
                flatMetric(c,"СРЕДНЯЯ СКОРОСТЬ",observedSeconds>0?fmt(distanceKm*3600/observedSeconds,1):"—","км/ч",675,155);
                flatMetric(c,"MAX RPM",shownMaxRpm>=0?String.valueOf(shownMaxRpm):"—","об/мин",675,226);
                rule(c,24,319,976);
                flatMetric(c,"TRIP A",tripDistance(),"км",35,343);flatMetric(c,"СРЕДНИЙ РАСХОД",consumption(101,106),"л/100 км",300,343);flatMetric(c,"ЗАПАС ХОДА*",remaining(),"км • сверить",565,343);
                action(c,"FUEL",840,414);
            }else if(page==2){
                heading(c,"CAN","Пакеты / с • последние 60 с",35,82);graph(c,graphCan,35,115,600,108,20,false);
                flatMetric(c,"ПАКЕТЫ CAN",String.valueOf(frames.get()),"шт.",675,83);
                flatMetric(c,"ПОТЕРИ ОЧЕРЕДИ",String.valueOf(drops.get()),"шт.",675,156);
                rule(c,24,240,976);
                flatMetric(c,"BOOST","—","bar",35,266);flatMetric(c,"COOLANT","—","°C",230,266);flatMetric(c,"OIL TEMP","—","°C",425,266);flatMetric(c,"CVT","—","°C",620,266);flatMetric(c,"BATTERY","—","V",815,266);
                l(c,recording?"BOOST + TEMPERATURE FINDER • поиск активен":"Запись остановлена",35,355,17,hot(),true);
                l(c,"Неизвестные каналы не отображаются как измерения.",35,378,13,muted,false);action(c,"ДЕЙСТВИЯ / ЭТАЛОН",35,418);
            }else if(page==4){
                heading(c,"Fuel","История заправок • фактические литры",35,82);
                JSONArray rows=visualFuel.optJSONArray("entries");int n=rows==null?0:rows.length(),count=Math.min(24,n);float largest=1;
                for(int i=n-count;i<n;i++)largest=Math.max(largest,(float)rows.optJSONObject(i).optDouble("liters",0));
                rule(c,35,249,605);if(count==0)mid(c,"НЕТ ЗАПРАВОК",320,178,15,muted,true);
                else for(int i=0;i<count;i++){JSONObject row=rows.optJSONObject(n-count+i);float val=(float)row.optDouble("liters",0),xx=35+(i+.5f)*570/Math.max(6,count);line(c,xx,249,xx,249-110*val/largest,hot(),Math.min(20,320f/count));}
                flatMetric(c,"ЗАЛИТО ВСЕГО",fmt(visualFuel.optDouble("total_added_liters",0),2),"л",675,83);flatMetric(c,"ЗАПРАВОК",String.valueOf(n),"записей",675,156);
                rule(c,24,273,976);
                flatMetric(c,"СРЕДНИЙ РАСХОД",consumption(101,106),"л/100 км • TEYES",35,299);
                flatMetric(c,"ЗАПАС ХОДА*",remaining(),"км • сверить",350,299);
                double used=visualFuel.optDouble("estimated_fuel_used_since_last_fill_liters",Double.NaN);flatMetric(c,"ИЗРАСХОДОВАНО",Double.isFinite(used)?fmt(used,2):"—","л • оценка",675,299);
                l(c,"33/03 RAW: "+fuelRawText()+"  (не %)",35,369,13,hot(),true);
                action(c,"ИСТОРИЯ / + ЗАПРАВКА",35,414);action(c,"ЭКСПОРТ",675,414);
            }else if(page==5){
                heading(c,"Logs","Частота CAN-пакетов • текущая сессия",35,82);graph(c,graphCan,35,115,930,147,20,true);
                rule(c,24,280,976);
                flatMetric(c,"СОБЫТИЯ",String.valueOf(events.get()),"шт.",35,307);flatMetric(c,"ПАКЕТЫ",String.valueOf(frames.get()),"шт.",340,307);flatMetric(c,"ПОТЕРИ",String.valueOf(drops.get()),"шт.",650,307);
                action(c,"АРХИВЫ / ПОЧТА",35,414);action(c,"ДЕЙСТВИЯ",675,414);
            }else if(page==6){
                newTrack(c,rpmOk,speedOk,rev,vel);
            }else if(page==11){reportScreen(c);}else if(page==7){technicalScreen(c);}else if(page==8){boostScreen(c,rpmOk,rev);}else if(page==9){oemScreen(c);}else if(page==10){deepScreen(c);}else{moduleScreen(c,rpmOk,rev);}
            c.restore();if(recording&&isShown()){
                boolean wheelsMoving=page==0&&wheelRenderer!=null&&wheelRenderer.supportsArtwork()&&(speedOk?vel>0:gpsFresh()&&gpsKmh>0.5f);
                postInvalidateDelayed(page==0?(wheelsMoving?33:40):250);
            }
        }
    }
    private JSONObject row(String type){JSONObject j=new JSONObject();try{j.put("type",type);j.put("unix_ms",System.currentTimeMillis());j.put("elapsed_ms",SystemClock.elapsedRealtime()-started);}catch(JSONException ignored){}return j;}
    private void enqueue(JSONObject j){if(!pending.offer(j.toString()))drops.incrementAndGet();}
    private void note(String type,String value){JSONObject j=row(type);try{j.put("detail",value);}catch(JSONException ignored){}enqueue(j);}
    private String version(String p){try{return getPackageManager().getPackageInfo(p,0).versionName;}catch(Exception e){return "unavailable";}}
    private int ownVersion(){
        try{return getPackageManager().getPackageInfo(getPackageName(),0).versionCode;}catch(Exception e){return -1;}
    }
    private final class ReleaseDot extends android.graphics.drawable.Drawable{
        private final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
        @Override public void draw(Canvas c){Rect b=getBounds();float x=b.right-dp(10),y=b.top+dp(10);p.setColor(night?0xff101015:0xfff4f4f6);c.drawCircle(x,y,dp(6),p);p.setColor(0xffff163f);c.drawCircle(x,y,dp(4),p);}
        @Override public void setAlpha(int a){}@Override public void setColorFilter(ColorFilter f){}@Override public int getOpacity(){return PixelFormat.TRANSLUCENT;}
    }
    private void showUpdateDot(){
        if(update==null)return;boolean has=HondaReleaseClient.newer(availableRelease,version(getPackageName()));
        update.setForeground(has?new ReleaseDot():null);
        update.setContentDescription(has?"UPDATE. Доступно обновление "+availableRelease:"UPDATE");
    }
    private void checkRelease(boolean networkEvent){
        if(!foreground||isFinishing()||isDestroyed()||releaseDownloading)return;
        if(releaseChecking){if(networkEvent){ui.removeCallbacks(networkReleaseCheck);ui.postDelayed(networkReleaseCheck,5000);}return;}
        long now=SystemClock.elapsedRealtime();
        if(checkedReleaseAt!=0&&now-checkedReleaseAt<(networkEvent?2500:60000))return;
        checkedReleaseAt=now;releaseChecking=true;
        new Thread(()->{
            String latest=null;try{latest=HondaReleaseClient.latestVersion();}catch(Exception ignored){}
            final String v=latest;
            ui.post(()->{releaseChecking=false;if(isFinishing()||isDestroyed())return;if(v!=null){availableRelease=v;showUpdateDot();}});
        },"honda-release-check").start();
    }
    private void watchReleaseNetwork(){
        ui.removeCallbacks(releasePoll);ui.post(releasePoll);
        if(releaseNetwork!=null)return;
        try{
            android.net.ConnectivityManager cm=(android.net.ConnectivityManager)getSystemService(CONNECTIVITY_SERVICE);if(cm==null)return;
            android.net.ConnectivityManager.NetworkCallback cb=new android.net.ConnectivityManager.NetworkCallback(){
                @Override public void onAvailable(android.net.Network n){ui.removeCallbacks(networkReleaseCheck);ui.postDelayed(networkReleaseCheck,3000);}
            };
            if(Build.VERSION.SDK_INT>=24)cm.registerDefaultNetworkCallback(cb);
            else cm.registerNetworkCallback(new android.net.NetworkRequest.Builder().addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET).build(),cb);
            releaseNetwork=cb;
        }catch(Exception ignored){}
    }
    private void unwatchReleaseNetwork(){
        ui.removeCallbacks(releasePoll);ui.removeCallbacks(networkReleaseCheck);
        if(releaseNetwork!=null){try{android.net.ConnectivityManager cm=(android.net.ConnectivityManager)getSystemService(CONNECTIVITY_SERVICE);if(cm!=null)cm.unregisterNetworkCallback(releaseNetwork);}catch(Exception ignored){}releaseNetwork=null;}
    }
    private void requestUpdate(){
        if(updatePending||updateChecking||releaseDownloading)return;
        if(!parkedForSettings()){Toast.makeText(this,"Обновление только на стоянке",Toast.LENGTH_LONG).show();return;}
        dialog().setTitle("UPDATE • "+version(getPackageName())).setItems(new String[]{HondaReleaseClient.newer(availableRelease,version(getPackageName()))?"Скачать "+availableRelease+" с GitHub":"Проверить и скачать с GitHub","Выбрать APK из загрузок"},(d,i)->{
            if(i==0)downloadRelease();else{releaseFile=null;requestInstall();}
        }).setNegativeButton("Отмена",null).show();
    }
    private boolean parkedForSettings(){return !recording||(lastSpeedTime>0&&SystemClock.elapsedRealtime()-lastSpeedTime<=2000&&speedEstimate==0);}
    // Some Android 9/10 and vendor PackageManagers do not populate SigningInfo
    // for an APK archive. Request both APIs and use the legacy certificate only
    // when the modern API did not return one. Never fall back after a mismatch.
    private android.content.pm.Signature singleUpdateSigner(android.content.pm.PackageInfo info)throws IOException{
        if(info==null)return null;
        android.content.pm.Signature[] certs=null;
        if(Build.VERSION.SDK_INT>=28&&info.signingInfo!=null){
            certs=info.signingInfo.getApkContentsSigners();
            if(certs!=null&&certs.length>1)throw new IOException("Несколько сертификатов подписи. Установка запрещена");
            if(certs!=null&&certs.length==1&&certs[0]!=null)return certs[0];
        }
        certs=info.signatures;
        if(certs!=null&&certs.length>1)throw new IOException("Несколько сертификатов подписи. Установка запрещена");
        return certs!=null&&certs.length==1?certs[0]:null;
    }
    private String checkedUpdateVersion(File apk)throws Exception{
        android.content.pm.PackageManager pm=getPackageManager();
        int legacy=android.content.pm.PackageManager.GET_SIGNATURES;
        int flags=Build.VERSION.SDK_INT>=28?legacy|android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES:legacy;
        android.content.pm.PackageInfo candidate=pm.getPackageArchiveInfo(apk.getAbsolutePath(),flags),installed=pm.getPackageInfo(getPackageName(),flags);
        if(candidate==null&&flags!=legacy)candidate=pm.getPackageArchiveInfo(apk.getAbsolutePath(),legacy);
        if(candidate==null||!getPackageName().equals(candidate.packageName))throw new IOException("Это не APK установленного приложения");
        long cv=Build.VERSION.SDK_INT>=28?candidate.getLongVersionCode():candidate.versionCode,iv=Build.VERSION.SDK_INT>=28?installed.getLongVersionCode():installed.versionCode;
        if(cv<=iv)throw new IOException("Уже установлена эта или более новая версия");
        android.content.pm.Signature ca=singleUpdateSigner(candidate),ia=singleUpdateSigner(installed);
        if(flags!=legacy){
            if(ca==null){
                android.content.pm.PackageInfo archive=pm.getPackageArchiveInfo(apk.getAbsolutePath(),legacy);
                if(archive!=null&&getPackageName().equals(archive.packageName))ca=singleUpdateSigner(archive);
            }
            if(ia==null)ia=singleUpdateSigner(pm.getPackageInfo(getPackageName(),legacy));
        }
        if(ca==null||ia==null)throw new IOException("Android не смог прочитать сертификат APK. Проверка не пройдена");
        if(!ca.equals(ia))throw new IOException("Сертификаты подписи различаются. Установка запрещена");
        return candidate.versionName+" ("+cv+")";
    }
    private void downloadRelease(){
        if(releaseDownloading||updatePending||updateChecking||!parkedForSettings())return;
        if(releaseFile!=null&&releaseFile.isFile()){requestInstall();return;}
        releaseDownloading=true;releaseFile=null;
        Toast.makeText(this,"GitHub: проверка и загрузка; CAN продолжает работу",Toast.LENGTH_LONG).show();
        new Thread(()->{
            File dir=new File(getFilesDir(),"update"),f=new File(dir,"github-download.apk");String version=null,error=null;
            try{
                if(!dir.isDirectory()&&!dir.mkdirs())throw new IOException("Нет папки обновления");
                String latest=HondaReleaseClient.latestVersion();
                if(!HondaReleaseClient.newer(latest,MainActivity.this.version(getPackageName()))){ui.post(()->{availableRelease=latest;showUpdateDot();});throw new IOException("Установлена актуальная версия");}
                HondaReleaseClient.fetch(f);version=checkedUpdateVersion(f);
            }catch(Exception e){error=e.getMessage();f.delete();}
            final String v=version,problem=error;
            ui.post(()->{releaseDownloading=false;if(isFinishing()||isDestroyed())return;
                if(v==null){if(foreground)dialog().setTitle("GitHub UPDATE").setMessage(problem==null?"Загрузка не удалась":problem).setPositiveButton("OK",null).show();return;}
                releaseFile=f;
                if(foreground&&parkedForSettings())requestInstall();
                else Toast.makeText(this,"APK загружен. Установка на стоянке через UPDATE.",Toast.LENGTH_LONG).show();
            });
        },"honda-release-download").start();
    }
    private void requestInstall(){
        if(updatePending||updateChecking||releaseDownloading||snapshotBusy||shareBusy)return;
        if(recording&&(lastSpeedTime==0||SystemClock.elapsedRealtime()-lastSpeedTime>2000||speedEstimate!=0)){
            Toast.makeText(this,"Остановитесь и дождитесь скорости 0 перед обновлением",Toast.LENGTH_LONG).show();return;
        }
        if(busy&&!recording){Toast.makeText(this,"Дождитесь сохранения журнала",Toast.LENGTH_SHORT).show();return;}
        dialog().setTitle("UPDATE").setMessage((releaseFile!=null?"APK GitHub скачан, SHA-256 и подпись проверены. ":"Выберите новый APK из загрузок. ")+"На стоянке: остановить CAN и GPS, сохранить журнал. История и настройки сохраняются. Установка только после подтверждения Android.").setNegativeButton("Отмена",null).setPositiveButton("Продолжить",(d,w)->{
            if(updatePending||updateChecking)return;
            if(recording&&(lastSpeedTime==0||SystemClock.elapsedRealtime()-lastSpeedTime>2000||speedEstimate!=0)){Toast.makeText(this,"Скорость не равна 0 или неизвестна",Toast.LENGTH_LONG).show();return;}
            if(busy&&!recording)return;
            if(!getPreferences(MODE_PRIVATE).edit().putInt("update_hold_version",ownVersion()).commit()){Toast.makeText(this,"Не удалось сохранить состояние обновления",Toast.LENGTH_LONG).show();return;}
            if(recording){updatePending=true;end("update");}
            else openUpdatePicker();
        }).show();
    }
    private void openUpdatePicker(){
        if(recording||busy||updateChecking||isFinishing()||isDestroyed())return;
        if(Build.VERSION.SDK_INT>=26&&!getPackageManager().canRequestPackageInstalls()){
            dialog().setTitle("Разрешение Android").setMessage("Разрешите установку приложений из этого источника, затем вернитесь и снова нажмите UPDATE. CAN останется остановлен.").setNegativeButton("Отмена",null).setPositiveButton("Настройки",(d,w)->{
                try{startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,android.net.Uri.parse("package:"+getPackageName())));}catch(Exception e){Toast.makeText(this,"Откройте скачанный APK в файловом менеджере",Toast.LENGTH_LONG).show();}
            }).show();return;
        }
        if(releaseFile!=null&&releaseFile.isFile()){File f=releaseFile;releaseFile=null;validateUpdate(null,f);return;}
        Intent pick=new Intent(Intent.ACTION_OPEN_DOCUMENT);pick.addCategory(Intent.CATEGORY_OPENABLE);pick.setType("application/vnd.android.package-archive");
        pick.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if(Build.VERSION.SDK_INT>=26)pick.putExtra("android.provider.extra.INITIAL_URI",android.net.Uri.parse("content://com.android.providers.downloads.documents/root/downloads"));
        try{startActivityForResult(pick,PICK_UPDATE);}catch(Exception e){
            Intent fallback=new Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            try{startActivityForResult(fallback,PICK_UPDATE);}catch(Exception ex){dialog().setTitle("Файловый менеджер").setMessage("Системный выбор файла недоступен. CAN остановлен. Откройте скачанный APK Honda Performance в обычном файловом менеджере. Android проверит подпись.").setPositiveButton("OK",null).show();}
        }
    }
    @Override protected void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);
        if(request!=PICK_UPDATE||result!=RESULT_OK||data==null||data.getData()==null||recording||busy||updateChecking)return;
        final android.net.Uri uri=data.getData();
        if(!"content".equals(uri.getScheme())){Toast.makeText(this,"Выберите файл через системный диалог",Toast.LENGTH_LONG).show();return;}
        validateUpdate(uri,null);
    }
    private void validateUpdate(android.net.Uri uri,File networkFile){
        if(recording||busy||updateChecking)return;
        updateChecking=true;busy=true;status="Проверка обновления…";
        disk.execute(()->{
            File dir=new File(getFilesDir(),"update"),tmp=new File(dir,"incoming.tmp"),apk=new File(dir,"Honda-Performance-update.apk");String version=null,error=null;
            try{
                if(!dir.isDirectory()&&!dir.mkdirs())throw new IOException("Нет папки обновления");
                if(apk.exists()&&!apk.delete())throw new IOException("Не удалось удалить старый файл");
                long bytes=0;
                try(InputStream in=networkFile!=null?new FileInputStream(networkFile):getContentResolver().openInputStream(uri);FileOutputStream out=new FileOutputStream(tmp)){
                    if(in==null)throw new IOException("Файл недоступен");byte[] b=new byte[32768];int n;while((n=in.read(b))!=-1){bytes+=n;if(bytes>64L*1024*1024)throw new IOException("Файл больше 64 МБ");out.write(b,0,n);}out.getFD().sync();
                }
                if(bytes<1024||!tmp.renameTo(apk))throw new IOException("Некорректный APK");
                version=checkedUpdateVersion(apk);
            }catch(Exception e){error=e.getMessage();apk.delete();}finally{tmp.delete();if(networkFile!=null)networkFile.delete();}
            final String v=version,problem=error;
            ui.post(()->{busy=false;updateChecking=false;status="Запись остановлена для обновления";if(isFinishing()||isDestroyed())return;
                if(v==null){dialog().setTitle("Файл отклонён").setMessage(problem==null?"Проверка APK не пройдена":problem).setPositiveButton("Возобновить запись",(d,w)->begin()).show();return;}
                dialog().setTitle("Обновление проверено").setMessage("Версия "+v+"\nПакет и подпись совпадают. CAN и GPS остановлены. Android запросит подтверждение установки.").setNegativeButton("Отмена",(d,w)->{apk.delete();begin();}).setPositiveButton("Установить",(d,w)->{
                    if(recording||busy||updateChecking)return;
                    android.net.Uri u=android.net.Uri.parse("content://"+getPackageName()+".update/update.apk");
                    Intent install=new Intent(Intent.ACTION_VIEW).setDataAndType(u,"application/vnd.android.package-archive").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    install.setClipData(android.content.ClipData.newRawUri("Honda update",u));
                    try{startActivity(install);}catch(Exception e){Toast.makeText(this,"Установщик недоступен. Откройте исходный APK в файловом менеджере.",Toast.LENGTH_LONG).show();}
                }).show();
            });
        });
    }
    public static final class UpdateProvider extends ContentProvider {
        @Override public boolean onCreate(){return true;}
        private File file(android.net.Uri u){if(u==null||!"/update.apk".equals(u.getPath())||!((getContext().getPackageName()+".update").equals(u.getAuthority())))throw new SecurityException("Invalid URI");return new File(new File(getContext().getFilesDir(),"update"),"Honda-Performance-update.apk");}
        @Override public String getType(android.net.Uri u){file(u);return "application/vnd.android.package-archive";}
        @Override public ParcelFileDescriptor openFile(android.net.Uri u,String mode)throws FileNotFoundException{if(!"r".equals(mode))throw new SecurityException("read only");return ParcelFileDescriptor.open(file(u),ParcelFileDescriptor.MODE_READ_ONLY);}
        @Override public android.database.Cursor query(android.net.Uri u,String[] projection,String selection,String[] args,String sort){
            File f=file(u);String[] cols=projection==null?new String[]{android.provider.OpenableColumns.DISPLAY_NAME,android.provider.OpenableColumns.SIZE}:projection;
            android.database.MatrixCursor c=new android.database.MatrixCursor(cols);Object[] row=new Object[cols.length];for(int i=0;i<cols.length;i++){if(android.provider.OpenableColumns.DISPLAY_NAME.equals(cols[i]))row[i]=f.getName();else if(android.provider.OpenableColumns.SIZE.equals(cols[i]))row[i]=f.length();}c.addRow(row);return c;
        }
        @Override public android.net.Uri insert(android.net.Uri u,ContentValues v){throw new UnsupportedOperationException();}
        @Override public int update(android.net.Uri u,ContentValues v,String s,String[] a){throw new UnsupportedOperationException();}
        @Override public int delete(android.net.Uri u,String s,String[] a){throw new UnsupportedOperationException();}
    }
    private void begin(){
        if(busy||recording||updatePending||updateChecking)return;resetLab();resetOem();resetDeep();resetNew();synchronized(parseLock){researchFrames.clear();researchOverflow=0;resetAutoResearch();}carInfoUntil=0;loadRoute();synchronized(boostTestLock){boostTests.clear();activeBoost=null;}graphHead=graphSize=0;graphTime=graphFrames=0;getPreferences(MODE_PRIVATE).edit().remove("update_hold_version").apply();busy=true;status="Подготовка";int g=generation.incrementAndGet();
        synchronized(fuelLock){fuelCheckpoint=0;nextFuelCheckpoint=0;}
        synchronized(circuitLock){circuitPoints=new JSONArray();circuitLaps=new JSONArray();circuitStart=0;lapBest=-1;}
        events.set(0);drops.set(0);frames.set(0);live.clear();tripValues.clear();synchronized(parseLock){stream.clear();signals.clear();numericFields.clear();tempFields.clear();tempEngineStart=0;boostFields.clear();motion.clear();motionAt=0;boostRiseCount=0;rpmEstimate=-1;lastRpmTime=0;speedEstimate=-1;maxSpeed=-1;lastSpeedTime=0;distanceKm=0;observedSeconds=0;lastSpeedExact=-1;shownMaxRpm=-1;}smoothRpm=-1;nextBatterySample=0;androidMv=-1;storageFailed=false;started=SystemClock.elapsedRealtime();
        disk.execute(()->{
            try{
                pending.clear();latestBundle=null;latestBundlePath=null;File dir=new File(getFilesDir(),"logs");if(!dir.exists()&&!dir.mkdirs())throw new IOException("mkdir");
                File[] old=dir.listFiles((d,n)->n.endsWith(".txt"));if(old!=null){Arrays.sort(old,Comparator.comparingLong(File::lastModified));for(int i=0;i<old.length-4;i++)old[i].delete();}
                currentFile=new File(dir,"Civic-CAN-"+new SimpleDateFormat("yyyyMMdd-HHmmss-SSS",Locale.US).format(new Date())+".txt");
                writer=new BufferedOutputStream(new FileOutputStream(currentFile));written=0;
                JSONObject h=row("session");h.put("app","Honda Performance 2.2.1 Read Only");h.put("model",Build.MODEL);h.put("android",Build.VERSION.RELEASE);h.put("service",version("com.syu.ms"));h.put("can_app",version("com.syu.canbus"));h.put("mode","auto recording; subscription only; module 7 + module 12 metadata");h.put("auto_markers",true);h.put("max_duration_ms",DURATION);h.put("max_log_bytes",LIMIT);write(h.toString());writer.flush();
                ui.post(()->{if(generation.get()!=g||isFinishing())return;recording=true;startRecordingGuard();bind(g);if(foreground)startSpeedGps();});
            }catch(Exception e){close();ui.post(()->{busy=false;status="Ошибка файла: "+e.getClass().getSimpleName();});}
        });
    }
    private void bind(int g){
        status="Подключение к работающему сервису…";
        connection=new ServiceConnection(){
            @Override public void onServiceConnected(ComponentName n,IBinder b){if(recording&&generation.get()==g)ipc.execute(()->subscribe(b,g));}
            @Override public void onServiceDisconnected(ComponentName n){if(recording&&generation.get()==g)end("disconnected");}
        };
        try{bound=bindService(new Intent("com.syu.ms.toolkit").setPackage("com.syu.ms"),connection,0);if(!bound){note("service","not running or inaccessible");end("bind_failed");}}
        catch(Exception e){note("service",e.getClass().getSimpleName());end("bind_failed");}
        ui.postDelayed(()->{if(recording&&generation.get()==g&&status.startsWith("Подключение"))end("timeout");},10000);
    }
    private void subscribe(IBinder b,int g){
        try{
            if(!recording||generation.get()!=g)return;
            if(!TK.equals(b.getInterfaceDescriptor()))throw new RemoteException("toolkit mismatch");
            Parcel p=Parcel.obtain(),r=Parcel.obtain();
            try{p.writeInterfaceToken(TK);p.writeInt(7);if(!b.transact(1,p,r,0))throw new RemoteException("module unavailable");r.readException();module=r.readStrongBinder();}
            finally{p.recycle();r.recycle();}
            if(module==null||!MOD.equals(module.getInterfaceDescriptor()))throw new RemoteException("module mismatch");
            callback=new Binder(){
                {attachInterface(null,CB);}
                @Override protected boolean onTransact(int t,Parcel data,Parcel reply,int flags)throws RemoteException{
                    if(t==INTERFACE_TRANSACTION){if(reply!=null)reply.writeString(CB);return true;}
                    if(t!=1)return super.onTransact(t,data,reply,flags);
                    try{
                        data.enforceInterface(CB);int code=data.readInt();int[] ints=data.createIntArray();float[] fl=data.createFloatArray();String[] strings=data.createStringArray();
                        if(recording&&generation.get()==g){
                            JSONObject j=row("update");j.put("module",7);j.put("code",code);JSONArray a=new JSONArray(),f=new JSONArray(),lens=new JSONArray();
                            if(ints!=null)for(int v:ints)a.put(v);
                            if(fl!=null)for(float v:fl)f.put(Float.isNaN(v)||Float.isInfinite(v)?JSONObject.NULL:(double)v);
                            if(strings!=null)for(String s:strings)lens.put(s==null?JSONObject.NULL:s.length());
                            j.put("ints",ints==null?JSONObject.NULL:a);j.put("floats",fl==null?JSONObject.NULL:f);j.put("string_lengths",strings==null?JSONObject.NULL:lens);
                            events.incrementAndGet();live.put(code,a.toString()+" / "+f.toString());enqueue(j);
                            observeNumeric(code,ints,fl,g);
                            if(code>=98&&code<=109&&ints!=null&&ints.length==1)tripValues.put(code,ints[0]);
                            if(code==1019&&ints!=null&&recording&&generation.get()==g)decode(ints,g);
                        }
                    }catch(Exception e){if(recording&&generation.get()==g)note("callback_error",e.getClass().getSimpleName());}
                    if(reply!=null)reply.writeNoException();return true;
                }
            };
            status="Подписка на события…";
            ArrayList<Integer> codes=new ArrayList<>();
            for(int c:new int[]{1019,1049,230,231,326,327,149,224,14,16,1000,1005})codes.add(c);
            for(int c=0;c<128;c++)if(c!=14&&c!=16)codes.add(c);
            for(int c=500;c<=559;c++)codes.add(c);
            for(int c:OEM_CODES)if(!codes.contains(c))codes.add(c);
            for(int c:codes){if(!recording||generation.get()!=g)break;register(c);Thread.sleep(60);}
            if(recording&&generation.get()==g){status="Слушаем CANBUS; подписок: "+subscriptions.size();note("service",status);subscribeObdMetadata(b,g);}
        }catch(Exception e){note("ipc_error",e.getClass().getSimpleName()+": "+e.getMessage());ui.post(()->{if(recording&&generation.get()==g)end("ipc_error");});}
    }
    // Offline decoding of received bytes only, no service calls.
    private void decode(int[] chunk,int g){
        synchronized(parseLock){
            if(!recording||generation.get()!=g)return;
            for(int v:chunk){
                if(v<0||v>255){discardedBytes+=stream.size()+1;rejectFrame("invalid_byte",stream.size());stream.clear();continue;}
                stream.add(v);
                while(stream.size()>0){
                    if(stream.get(0)!=46){discardedBytes++;stream.remove(0);continue;}
                    if(stream.size()<3)break;
                    int len=stream.get(2);
                    if(len<1||len>128){badLength++;rejectFrame("length",3);stream.remove(0);continue;}
                    int total=len+4;
                    if(stream.size()<total)break;
                    int sum=0;for(int i=1;i<total;i++)sum+=stream.get(i);
                    if((sum&255)!=255){badChecksum++;rejectFrame("checksum",total);stream.remove(0);continue;}
                    frames.incrementAndGet();
                    if(stream.get(1)==125&&len==3&&stream.get(3)==10){
                        int val=(stream.get(4)+256*stream.get(5))/4;
                        if(val<=10000){rpmEstimate=val;shownMaxRpm=Math.max(shownMaxRpm,val);lastRpmTime=SystemClock.elapsedRealtime();}
                    }
                    if(stream.get(1)==125&&len==5&&stream.get(3)==3){
                        long value=(long)stream.get(4)+256L*stream.get(5)+65536L*stream.get(6)+16777216L*stream.get(7);
                        if(value<=30000){long now=SystemClock.elapsedRealtime();double exact=value/100.0;observeCanMotion(exact,now);long dt=now-lastSpeedTime;if(lastSpeedExact>=0&&dt>0&&dt<=2000){distanceKm+=(lastSpeedExact+exact)*0.5*dt/3600000.0;observedSeconds+=dt/1000.0;}lastSpeedExact=exact;speedEstimate=(int)Math.round(exact);maxSpeed=Math.max(maxSpeed,speedEstimate);lastSpeedTime=now;}
                    }
                    observeFrame(len);
                    observeAutoResearch(SystemClock.elapsedRealtime());
                    stream.subList(0,total).clear();
                }
            }
        }
    }
    // Only toolkit module lookup and module register/unregister. No module cmd/get,
    // diagnostic requests, serial device access, system settings writes or root.
    private void register(int code)throws RemoteException{
        Parcel p=Parcel.obtain();
        try{p.writeInterfaceToken(MOD);p.writeStrongBinder(callback);p.writeInt(code);p.writeInt(1);
            if(module.transact(3,p,null,IBinder.FLAG_ONEWAY))subscriptions.add(code);}
        finally{p.recycle();}
    }
    private void unsubscribe(){
        unsubscribeObdMetadata();
        if(module!=null&&callback!=null)for(int code:subscriptions){
            Parcel p=Parcel.obtain();try{p.writeInterfaceToken(MOD);p.writeStrongBinder(callback);p.writeInt(code);module.transact(4,p,null,IBinder.FLAG_ONEWAY);}
            catch(Exception ignored){}finally{p.recycle();}
        }subscriptions.clear();module=null;callback=null;
    }
    private void end(String reason){
        if(!busy&&!recording)return;
        if(!recording&&status.startsWith("Остановка"))return;
        carInfoUntil=0;stopRecordingGuard();finishBoostTest("session_stopped");cancelDrag();stopCircuit();stopSpeedGps();recording=false;generation.incrementAndGet();status="Остановка…";note("end",reason);
        ServiceConnection old=connection;boolean wasBound=bound;connection=null;bound=false;
        ipc.execute(()->{unsubscribe();ui.post(()->{
            if(wasBound&&old!=null)try{unbindService(old);}catch(Exception ignored){}
            if(!disk.isShutdown())disk.execute(()->{drain();close();ui.post(()->{busy=false;status="Запись остановлена: "+reason;if(updatePending){updatePending=false;if(foreground&&!isFinishing()&&!isDestroyed()){if(currentFile!=null&&latestBundle==null){dialog().setTitle("Обновление приостановлено").setMessage("Не удалось создать ZIP. Сохраните журнал перед обновлением.").setPositiveButton("OK",null).show();}else openUpdatePicker();}return;}if((reason.equals("manual")||reason.equals("time_limit"))&&foreground&&!isFinishing()&&!isDestroyed()&&latestBundle!=null)offerBundle(latestBundle);});});
        });});
    }
    private void write(String s)throws IOException{
        byte[] b=(s+"\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if(written+b.length>LIMIT)throw new IOException("limit");writer.write(b);written+=b.length;
    }
    private void drain(){
        if(writer==null)return;
        try{for(int i=0;i<2048;i++){String s=pending.poll();if(s==null)break;write(s);}writer.flush();}
        catch(Exception e){storageFailed=true;close();ui.post(()->{if(recording)end("storage_limit_or_error");});}
    }
    private void close(){
        if(writer==null)return;
        checkpointFuel(true);
        try{write(boostReport().toString());}catch(Exception ignored){}
        try{write(temperatureReport().toString());}catch(Exception ignored){}
        try{write(signalReport().toString());}catch(Exception ignored){}
        try{JSONObject j=row("summary");j.put("events",events.get());j.put("frames_checked",frames.get());synchronized(parseLock){j.put("distance_km_estimate",distanceKm);j.put("speed_observed_seconds",observedSeconds);j.put("max_speed_estimate",maxSpeed);j.put("max_rpm_estimate",shownMaxRpm);}j.put("dropped",drops.get());j.put("storage_error",storageFailed);write(j.toString());}catch(Exception ignored){}
        try{writer.close();}catch(Exception ignored){}writer=null;
        if(currentFile!=null&&currentFile.isFile()){
            try{
                File report=new File(getCacheDir(),currentFile.getName().replace("Civic-CAN-","BOOST-report-"));
                try(FileOutputStream out=new FileOutputStream(report)){out.write(boostReport().toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));}
                try{savePublic(report);}catch(Exception e){copyToDir(report,getExternalFilesDir("CivicCAN"));}
                report.delete();
            }catch(Exception e){android.util.Log.w("HondaPerformance","Local report export failed",e);}
            try{savePublic(currentFile);}catch(Exception e){try{copyToDir(currentFile,getExternalFilesDir("CivicCAN"));}catch(Exception ignored){}}
            try{createBundle(currentFile);}catch(Exception e){android.util.Log.w("HondaPerformance","ZIP creation failed",e);}
        }
    }
    private synchronized void createBundle(File log)throws Exception{
        File dir=new File(getFilesDir(),"bundles");if(!dir.isDirectory()&&!dir.mkdirs())throw new IOException("mkdir");
        String name=log.getName().replace("Civic-CAN-","Honda-Performance-").replace(".txt",".zip");
        File zip=new File(dir,name),tmp=new File(dir,name+".tmp");
        try(java.util.zip.ZipOutputStream out=new java.util.zip.ZipOutputStream(new BufferedOutputStream(new FileOutputStream(tmp)))){
            out.putNextEntry(new java.util.zip.ZipEntry(log.getName()));
            copyLog(log,out);out.closeEntry();
            out.putNextEntry(new java.util.zip.ZipEntry(log.getName().replace("Civic-CAN-","BOOST-report-")));
            out.write(boostReport().toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));out.closeEntry();
            writeBoostWindows(log,out);
            out.putNextEntry(new java.util.zip.ZipEntry("Track-measurements.json"));synchronized(dragLock){out.write(dragResults.toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));}out.closeEntry();
            out.putNextEntry(new java.util.zip.ZipEntry("DEEP-telemetry.json"));out.write(deepReport().toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));out.closeEntry();
            out.putNextEntry(new java.util.zip.ZipEntry("CAN-Research.json"));out.write(researchReport().toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));out.closeEntry();
            out.putNextEntry(new java.util.zip.ZipEntry("OEM-channels.json"));out.write(oemReport().toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));out.closeEntry();
            out.putNextEntry(new java.util.zip.ZipEntry("BOOST-LAB.json"));out.write(labReport().toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));out.closeEntry();
            out.putNextEntry(new java.util.zip.ZipEntry("Temperature-report.txt"));out.write(temperatureReport().toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));out.closeEntry();
            out.putNextEntry(new java.util.zip.ZipEntry("Telemetry-report.txt"));out.write(telemetryReport().toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));out.closeEntry();
            synchronized(circuitLock){if(circuitStart>0){out.putNextEntry(new java.util.zip.ZipEntry("Circuit-GPS.json"));out.write(circuitReport().toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));out.closeEntry();}}
            out.putNextEntry(new java.util.zip.ZipEntry("Fuel-history.txt"));out.write(fuelReport().toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));out.closeEntry();
            out.putNextEntry(new java.util.zip.ZipEntry("Technical-history.json"));out.write(technicalReport().toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));out.closeEntry();
        }catch(Exception e){tmp.delete();throw e;}
        if(!tmp.renameTo(zip)){tmp.delete();throw new IOException("rename");}
        latestBundle=zip;
        try{if(Build.VERSION.SDK_INT>=29){publishBundleUri(zip);latestBundlePath="Download/CivicCAN/"+zip.getName();}else latestBundlePath=savePublic(zip);}catch(Exception e){try{latestBundlePath=copyToDir(zip,getExternalFilesDir("CivicCAN"));}catch(Exception ignored){}}
        File[] old=dir.listFiles((d,n)->n.endsWith(".zip"));
        if(old!=null){Arrays.sort(old,Comparator.comparingLong(File::lastModified));for(int i=0;i<old.length-10;i++)if(!old[i].equals(zip))old[i].delete();}
    }
    // STOP exports a cumulative, point-in-time prefix; the live subscription and writer stay active.
    private void snapshotLogs(){
        if(!recording||snapshotBusy||shareBusy||updatePending||updateChecking)return;
        snapshotBusy=true;note("marker","STOP_EXPORT_REQUEST");
        disk.execute(()->{
            try{
                drain();
                if(writer==null||currentFile==null||!recording)throw new IOException("recording unavailable");
                writer.flush();final File src=currentFile;final long size=src.length();final long cut=SystemClock.elapsedRealtime()-started;
                final long eventsAtCut=events.get(),dropsAtCut=drops.get(),framesAtCut=frames.get();
                final File snap=new File(getCacheDir(),src.getName().replace(".txt","-STOP-"+new SimpleDateFormat("HHmmss-SSS",Locale.US).format(new Date())+".txt"));
                snapshotDisk.execute(()->{
                    File bundle=null;String error=null;
                    try{
                        try(InputStream in=new FileInputStream(src);OutputStream out=new BufferedOutputStream(new FileOutputStream(snap))){
                            byte[] b=new byte[32768];long left=size;
                            while(left>0){int n=in.read(b,0,(int)Math.min(left,b.length));if(n<0)throw new EOFException("snapshot prefix");out.write(b,0,n);left-=n;}
                            JSONObject mark=row("export_snapshot");mark.put("elapsed_ms",cut);mark.put("raw_prefix_bytes",size);mark.put("events_observed_at_capture",eventsAtCut);mark.put("frames_observed_at_capture",framesAtCut);mark.put("queue_drops_at_capture",dropsAtCut);mark.put("note","Cumulative raw prefix at STOP. Derived reports may include later live observations. Recording remains active.");
                            out.write((mark.toString()+"\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        }
                        createBundle(snap);
                        bundle=new File(new File(getFilesDir(),"bundles"),snap.getName().replace("Civic-CAN-","Honda-Performance-").replace(".txt",".zip"));
                        if(!bundle.isFile())throw new IOException("ZIP missing");
                    }catch(Exception e){error=e.getClass().getSimpleName()+": "+e.getMessage();bundle=null;}
                    finally{snap.delete();}
                    final File result=bundle;final String problem=error;
                    final boolean queued=result!=null&&cloud!=null&&cloud.enqueue(result);
                    ui.post(()->{snapshotBusy=false;if(isFinishing()||isDestroyed())return;if(result!=null){if(queued)Toast.makeText(this,"ZIP в очереди GitHub. CAN продолжает работу.",Toast.LENGTH_LONG).show();else if(foreground)offerBundle(result);else Toast.makeText(this,"ZIP сохранён; CAN продолжает работу",Toast.LENGTH_LONG).show();}else if(foreground)dialog().setTitle("Ошибка ZIP").setMessage(problem+"\nИсходный журнал не удалён.").setPositiveButton("OK",null).show();});
                });
            }catch(Exception e){ui.post(()->{snapshotBusy=false;if(foreground&&!isFinishing()&&!isDestroyed())Toast.makeText(this,"ZIP: "+e.getClass().getSimpleName(),Toast.LENGTH_LONG).show();});}
        });
    }
    private void startRecordingGuard(){
        try{
            Intent i=new Intent(this,RecordingGuard.class);
            if(Build.VERSION.SDK_INT>=26)startForegroundService(i);else startService(i);
        }catch(Exception e){note("service","foreground_guard_unavailable: "+e.getClass().getSimpleName());}
    }
    private void stopRecordingGuard(){try{stopService(new Intent(this,RecordingGuard.class));}catch(Exception ignored){}}
    public static final class RecordingGuard extends android.app.Service{
        @Override public int onStartCommand(Intent intent,int flags,int startId){
            try{
                String ch="honda_can_recording";
                android.app.NotificationManager nm=(android.app.NotificationManager)getSystemService(NOTIFICATION_SERVICE);
                if(Build.VERSION.SDK_INT>=26)nm.createNotificationChannel(new android.app.NotificationChannel(ch,"Honda CAN recording",android.app.NotificationManager.IMPORTANCE_LOW));
                Intent launch=new Intent(this,MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP|Intent.FLAG_ACTIVITY_CLEAR_TOP);
                android.app.PendingIntent pi=android.app.PendingIntent.getActivity(this,0,launch,android.app.PendingIntent.FLAG_UPDATE_CURRENT|android.app.PendingIntent.FLAG_IMMUTABLE);
                android.app.Notification.Builder nb=Build.VERSION.SDK_INT>=26?new android.app.Notification.Builder(this,ch):new android.app.Notification.Builder(this);
                nb.setSmallIcon(android.R.drawable.stat_notify_sync).setContentTitle("Honda Research Lab").setContentText("CAN logging active • STOP saves ZIP").setOngoing(true).setContentIntent(pi);
                startForeground(184,nb.build());
            }catch(Exception e){android.util.Log.w("HondaPerformance","Recording guard unavailable",e);stopSelf();}
            return START_NOT_STICKY;
        }
        @Override public IBinder onBind(Intent i){return null;}
        @Override public void onTaskRemoved(Intent i){stopSelf();super.onTaskRemoved(i);}
    }
    private void voiceInput(){
        if(!parkedForSettings()){Toast.makeText(this,"Команды доступны только на стоянке",Toast.LENGTH_SHORT).show();return;}
        if(voiceDialog!=null&&voiceDialog.isShowing())return;
        LinearLayout panel=new LinearLayout(this);panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(20),dp(8),dp(20),dp(4));
        voiceStatus=txt(offlineVoice.ready()?"HONDA ASSISTANT • русский офлайн. Спросите про масло, пробег, поездку или откройте нужный раздел.":"HONDA ASSISTANT • текст доступен сразу. Для автономного голоса установите русский пакет один раз.",14,night?0xffeeeeee:0xff222222);
        panel.addView(voiceStatus);
        voiceText=new EditText(this);voiceText.setSingleLine(true);voiceText.setHint("Например: заправка 30 литров");
        panel.addView(voiceText,new LinearLayout.LayoutParams(-1,-2));
        voiceMic=btn(offlineVoice.ready()?"Говорить • OFFLINE":offlineVoice.installing()?"Пакет устанавливается…":"Установить офлайн-голос (~45 МБ)",this::requestVoiceRecognition);
        panel.addView(voiceMic,new LinearLayout.LayoutParams(-1,-2));
        String[] commands={"Спидометр","Трек","Технический раздел","Заправка"};
        for(int row=0;row<2;row++){
            LinearLayout strip=new LinearLayout(this);
            for(int col=0;col<2;col++){
                final String command=commands[row*2+col];
                Button quick=btn(command,()->{android.app.AlertDialog d=voiceDialog;if(d!=null)d.dismiss();handleVoice(command);});
                strip.addView(quick,new LinearLayout.LayoutParams(0,-2,1f));
            }
            panel.addView(strip);
        }
        ScrollView scroll=new ScrollView(this);scroll.addView(panel);
        final android.app.AlertDialog d=dialog().setTitle("HONDA ASSISTANT").setView(scroll)
            .setNegativeButton("Закрыть",null).setPositiveButton("Выполнить",null).create();
        voiceDialog=d;
        d.setOnDismissListener(ignored->{if(voiceDialog==d){stopVoiceRecognition();voiceDialog=null;voiceText=null;voiceStatus=null;voiceMic=null;}});
        d.show();
        d.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        d.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            if(!parkedForSettings()){d.dismiss();return;}
            String command=voiceText.getText().toString().trim();if(command.isEmpty()){voiceStatus.setText("Введите команду или выберите кнопку");return;}
            d.dismiss();handleVoice(command);
        });
    }
    private HondaOfflineVoice.Listener voiceFeedback(boolean installation){
        final android.app.AlertDialog owner=voiceDialog;
        return new HondaOfflineVoice.Listener(){
            private boolean valid(){return owner!=null&&voiceDialog==owner&&owner.isShowing()&&!isFinishing()&&!isDestroyed();}
            public void status(String m){if(valid())voiceStatus.setText(m);}
            public void result(String text){if(!valid())return;voiceMic.setEnabled(true);
                if(installation){voiceMic.setText("Говорить • OFFLINE");voiceStatus.setText("Русский голос установлен. Сеть и Google больше не нужны для распознавания.");}
                else{voiceText.setText(text);voiceStatus.setText("Проверьте команду и нажмите «Выполнить».");}}
            public void error(String m){if(valid()){voiceMic.setEnabled(true);voiceMic.setText(offlineVoice.ready()?"Говорить • OFFLINE":"Установить офлайн-голос (~45 МБ)");voiceStatus.setText(m);}}
        };
    }
    private void requestVoiceRecognition(){
        if(voiceDialog==null||!voiceDialog.isShowing()||!parkedForSettings()||offlineVoice==null)return;
        if(offlineVoice.installing()){voiceStatus.setText("Установка голосового пакета продолжается…");return;}
        if(!offlineVoice.ready()){
            dialog().setTitle("Автономный голос").setMessage("Однократно загрузить русскую модель (~45 МБ) из GitHub? После установки распознавание выполняется только на устройстве; аудио не сохраняется и не передаётся.").setNegativeButton("Отмена",null).setPositiveButton("Установить",(d,w)->{
                if(voiceDialog!=null&&voiceDialog.isShowing()&&parkedForSettings()){voiceMic.setEnabled(false);offlineVoice.install(voiceFeedback(true));}
            }).show();return;
        }
        if(checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)!=android.content.pm.PackageManager.PERMISSION_GRANTED){
            requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO},VOICE_PERMISSION);return;
        }
        beginVoiceRecognition();
    }
    private void stopVoiceRecognition(){
        if(offlineVoice!=null)offlineVoice.cancel();
        if(voiceMic!=null)voiceMic.setEnabled(true);
    }
    private void beginVoiceRecognition(){
        if(voiceDialog==null||!voiceDialog.isShowing()||!parkedForSettings()||offlineVoice==null||offlineVoice.installing()||offlineVoice.listening())return;
        voiceMic.setEnabled(false);voiceStatus.setText("Подготовка микрофона…");offlineVoice.listen(voiceFeedback(false));
    }
    private void assistantAnswer(String answer){dialog().setTitle("HONDA ASSISTANT").setMessage(answer).setPositiveButton("ОК",null).show();}
    private void handleVoice(String heard){
        if(!parkedForSettings())return;
        String t=heard.toLowerCase(new Locale("ru","RU")).replace('ё','е').trim();
        t=t.replaceFirst("^(honda performance|хонда перформанс|хонда|honda)[, ]+","").trim();
        if(t.matches(".*(сколько|остаток|ресурс|замен|когда).*масл.*")||t.matches(".*масл.*(сколько|остаток|ресурс|замен|когда).*")){
            assistantAnswer("До плановой замены масла: "+oilLabel()+". Это расчёт по введённому сервисному интервалу, не показатель датчика.");return;}
        if(t.matches(".*(какой|сколько|покажи|общий).*пробег.*")||t.equals("пробег")){
            assistantAnswer("Расчётный пробег: "+fmt(currentOdoEstimate(),0)+" км. Сверьте со штатным одометром.");return;}
        if(t.matches(".*(статус|проверка).*запис.*")||t.matches(".*(запись|логи).*(идет|работает).*")){
            assistantAnswer((recording?"Запись CAN активна.":"Запись CAN не активна.")+" Событий: "+events.get()+".\nGitHub: "+(cloud==null?"не подключён":cloud.status()));return;}
        if(t.matches(".*(поездк|статистик).*")){showStats();return;}
        if(t.matches(".*(наддув|буст|boost|давление турбины).*")){assistantAnswer("Давление наддува пока не подтверждено по CAN. Не показываю предположения как данные датчика.");return;}
        if(t.matches(".*(температур).*")){assistantAnswer("Температура охлаждающей жидкости пока не подтверждена по этому CAN-адаптеру.");return;}
        if(t.matches(".*(обновлен|апдейт).*")){requestUpdate();return;}
        if(t.matches("(включи |открой |покажи )?(режим )?(трек|track)")){selectPage(6);return;}
        if(t.matches("(включи |открой |покажи )?(спидометр|tools|приборы)")){selectPage(0);return;}
        if(t.matches("(включи |открой |покажи )?(технический раздел|техническое обслуживание|technical)")){selectPage(7);return;}
        if(t.matches("(покажи |открой )?(рекорды|результаты)")){showTrackRecords();return;}
        if(t.matches("(включи |переключи )?(ночной|дневной) режим")){night=t.contains("ночной");getPreferences(MODE_PRIVATE).edit().putBoolean("night",night).apply();applyPalette();return;}
        if(t.matches("(сохрани|отправь) (диагностику|логи|журнал)")){if(recording)snapshotLogs();else chooseBundle();return;}
        if(t.contains("заправ")){
            double amount=Double.NaN;
            java.util.regex.Matcher m=java.util.regex.Pattern.compile("(?<![\\d.,])(\\d{1,3}(?:[.,]\\d{1,2})?)\\s*(?:литр[а-я]*|л)(?:$|\\s|[.!?])").matcher(t);
            if(m.find())try{amount=Double.parseDouble(m.group(1).replace(',','.'));}catch(Exception ignored){}
            if(!Double.isFinite(amount)){
                String[] tens={"десять","двадцать","тридцать","сорок","пятьдесят","шестьдесят","семьдесят","восемьдесят","девяносто"};
                String[] units={"один","два","три","четыре","пять","шесть","семь","восемь","девять"};
                for(int j=0;j<tens.length;j++)if(t.matches(".*\\b"+tens[j]+"\\b.*")){amount=(j+1)*10;break;}
                for(int j=0;j<units.length;j++)if(t.matches(".*\\b"+units[j]+"\\b.*")){amount=(Double.isFinite(amount)?amount:0)+j+1;break;}
            }
            if(Double.isFinite(amount)&&amount>0&&amount<=150){addFuel(amount);return;}
            showFuel();return;
        }
        assistantAnswer("Пока я понимаю команды: спидометр, трек, результаты, дневной и ночной режим, заправка, пробег, остаток масла, статистика поездки, статус записи и обновления. Команда не распознана.");
    }
    private void showCloudSettings(){
        if(recording&&(lastSpeedTime==0||SystemClock.elapsedRealtime()-lastSpeedTime>2000||speedEstimate!=0)){Toast.makeText(this,"Настройка только на стоянке",Toast.LENGTH_LONG).show();return;}
        dialog().setTitle("GITHUB LOG SYNC").setMessage("Закрытый репозиторий Honda-Performance-Logs.\n"+cloud.status()+"\nПри включении STOP передаёт ZIP и отчёты, включая историю поездки и GPS, если присутствуют. Локальные копии сохраняются.").setNegativeButton("Закрыть",null).setNeutralButton(cloud.enabled()?"Отключить":"Настроить",(d,w)->{
            if(cloud.enabled()){cloud.disable();showCloudSettings();return;}
            EditText input=new EditText(this);input.setSingleLine(true);input.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD|android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);input.setHint("Fine-grained GitHub PAT");
            android.app.AlertDialog a=dialog().setTitle("Авторизация на устройстве").setMessage("Новый токен: только Honda-Performance-Logs, Contents Read and write. Никому не передавайте токен.").setView(input).setNegativeButton("Отмена",null).setPositiveButton("Включить",(q,j)->{
                String value=input.getText().toString().trim();input.setText("");cloud.configure(value,problem->ui.post(()->{if(!isFinishing()&&!isDestroyed()&&foreground)dialog().setTitle(problem==null?"GITHUB: подключено":"GITHUB: ошибка подключения").setMessage(problem==null?"Доступ к закрытому репозиторию подтверждён. Теперь нажмите STOP.":problem).setPositiveButton("OK",null).show();}));
            }).create();a.show();if(a.getWindow()!=null)a.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }).setPositiveButton("Проверить сеть",(d,w)->{Toast.makeText(this,"Проверка HTTPS без токена",Toast.LENGTH_SHORT).show();cloud.testNetwork(result->ui.post(()->{if(!isFinishing()&&!isDestroyed()&&foreground)dialog().setTitle("GITHUB NETWORK TEST").setMessage(result).setPositiveButton("OK",null).show();}));if(cloud.enabled())cloud.retry();}).show();
    }
    private void offerBundle(File zip){
        dialog().setTitle("Пакет логов готов").setMessage(zip.getName()+"\nCAN + BOOST + BOOST TESTS + TEMP + TELEMETRY + FUEL + TECH (+ GPS при запуске), одно вложение.\n"+(recording?"Запись и приборы продолжают работу. ZIP — снимок с начала текущей сессии.\n":"")+""+(latestBundlePath==null?"Сохранён внутри приложения.":latestBundlePath)+"\nДля отправки выберите почтовое приложение.").setNegativeButton("Сохранить на устройстве",(d,w)->keepBundle(zip)).setNeutralButton("GitHub",(d,w)->{if(cloud.enabled()){snapshotDisk.execute(()->{boolean ok=cloud.enqueue(zip);ui.post(()->{if(!isFinishing()&&!isDestroyed())Toast.makeText(this,ok?"ZIP в очереди GitHub":cloud.status(),Toast.LENGTH_LONG).show();});});}else showCloudSettings();}).setPositiveButton("Отправить на почту",(d,w)->emailAddress(zip)).show();
    }
    private void keepBundle(File zip){
        if(latestBundlePath!=null&&zip.equals(latestBundle)){Toast.makeText(this,"Сохранено: "+latestBundlePath,Toast.LENGTH_LONG).show();return;}
        if(busy)return;busy=true;disk.execute(()->{
            String path=null;try{path=savePublic(zip);}catch(Exception e){try{path=copyToDir(zip,getExternalFilesDir("CivicCAN"));}catch(Exception ignored){}}
            final String result=path;ui.post(()->{busy=false;if(!isFinishing()&&!isDestroyed())dialog().setTitle(result==null?"ZIP внутри приложения":"Сохранено на устройстве").setMessage(result==null?"Внешнее сохранение недоступно. Архив доступен в меню.":result).setPositiveButton("OK",null).show();});
        });
    }
    private void chooseBundle(){
        if(snapshotBusy||shareBusy||(!recording&&busy)){Toast.makeText(this,"Сохранение в процессе",Toast.LENGTH_SHORT).show();return;}
        File[] list=new File(getFilesDir(),"bundles").listFiles((d,n)->n.endsWith(".zip"));
        if(list==null||list.length==0){Toast.makeText(this,"Нет сохранённых ZIP",Toast.LENGTH_SHORT).show();return;}
        Arrays.sort(list,(x,y)->Long.compare(y.lastModified(),x.lastModified()));
        String[] names=new String[list.length];for(int i=0;i<list.length;i++)names[i]=list[i].getName();
        dialog().setTitle("Выбрать пакет логов").setItems(names,(d,i)->offerBundle(list[i])).show();
    }
    private void emailAddress(File zip){
        if(snapshotBusy||shareBusy||(!recording&&busy)||!zip.isFile())return;
        EditText address=new EditText(this);address.setSingleLine(true);address.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        address.setHint("Адрес получателя");address.setText(getPreferences(MODE_PRIVATE).getString("logs_email",""));
        dialog().setTitle("Отправка пакета логов").setView(address).setNegativeButton("Отмена",null).setPositiveButton("Открыть письмо",(d,w)->{
            String mail=address.getText().toString().trim();
            if(!mail.isEmpty()&&!android.util.Patterns.EMAIL_ADDRESS.matcher(mail).matches()){Toast.makeText(this,"Проверьте адрес",Toast.LENGTH_LONG).show();return;}
            getPreferences(MODE_PRIVATE).edit().putString("logs_email",mail).apply();
            shareBundle(zip,mail);
        }).show();
    }
    private void shareBundle(File zip,String mail){
        if(snapshotBusy||shareBusy||(!recording&&busy))return;
        if(Build.VERSION.SDK_INT<29){dialog().setTitle("Отправка вручную").setMessage("Откройте почтовое приложение и приложите ZIP из Download/CivicCAN.").setPositiveButton("OK",null).show();return;}
        shareBusy=true;
        disk.execute(()->{
            android.net.Uri uri=null;
            try{
                String saved=getPreferences(MODE_PRIVATE).getString("bundle_uri:"+zip.getName(),"");
                if(!saved.isEmpty()){
                    android.net.Uri u=android.net.Uri.parse(saved);
                    try(android.os.ParcelFileDescriptor fd=getContentResolver().openFileDescriptor(u,"r")){if(fd!=null)uri=u;}catch(Exception ignored){}
                }
                if(uri==null)uri=publishBundleUri(zip);
            }catch(Exception e){android.util.Log.w("HondaPerformance","Mail attachment unavailable",e);}
            final android.net.Uri attachment=uri;
            ui.post(()->{
                shareBusy=false;if(isFinishing()||isDestroyed()||!foreground)return;
                if(attachment==null){dialog().setTitle("Не удалось открыть вложение").setMessage("ZIP сохранён внутри приложения; проверьте доступ к Download/CivicCAN.").setPositiveButton("OK",null).show();return;}
                Intent send=new Intent(Intent.ACTION_SEND).setType("application/zip");
                if(!mail.isEmpty())send.putExtra(Intent.EXTRA_EMAIL,new String[]{mail});
                send.putExtra(Intent.EXTRA_SUBJECT,"Honda Performance — CAN / BOOST / TEMP / FUEL");
                send.putExtra(Intent.EXTRA_TEXT,"Пакет журналов поездки: CAN, BOOST, температуры, история заправок.");
                send.putExtra(Intent.EXTRA_STREAM,attachment);
                send.setClipData(android.content.ClipData.newRawUri("Honda logs",attachment));
                send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                try{startActivity(Intent.createChooser(send,"Выберите почтовое приложение"));if(!recording)status="Пакет подготовлен к отправке";}
                catch(Exception e){dialog().setTitle("Почтовое приложение недоступно").setMessage("ZIP остаётся в Download/CivicCAN. Отправьте его с телефона или компьютера.").setPositiveButton("OK",null).show();}
            });
        });
    }
    private android.net.Uri publishBundleUri(File src)throws Exception{
        android.content.ContentValues v=new android.content.ContentValues();
        v.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME,src.getName());v.put(android.provider.MediaStore.MediaColumns.MIME_TYPE,"application/zip");
        v.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,Environment.DIRECTORY_DOWNLOADS+"/CivicCAN");
        v.put(android.provider.MediaStore.MediaColumns.IS_PENDING,1);
        android.net.Uri uri=getContentResolver().insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,v);
        if(uri==null)throw new IOException("MediaStore unavailable");
        try{
            try(OutputStream out=getContentResolver().openOutputStream(uri,"w")){copyLog(src,out);}
            v.clear();v.put(android.provider.MediaStore.MediaColumns.IS_PENDING,0);
            if(getContentResolver().update(uri,v,null,null)<1)throw new IOException("Publish failed");
            getPreferences(MODE_PRIVATE).edit().putString("bundle_uri:"+src.getName(),uri.toString()).apply();
            return uri;
        }catch(Exception e){try{getContentResolver().delete(uri,null,null);}catch(Exception ignored){}throw e;}
    }
    private JSONArray trackList(){
        try{return new JSONArray(getPreferences(MODE_PRIVATE).getString("circuit_tracks","[\"Змеинка • Владивосток\"]"));}catch(Exception e){return new JSONArray().put("Змеинка • Владивосток");}
    }
    private void showCircuit(){
        if(recording&&speedEstimate>2&&SystemClock.elapsedRealtime()-lastSpeedTime<2000){Toast.makeText(this,"Настройка трассы на стоянке",Toast.LENGTH_SHORT).show();return;}
        LinearLayout form=new LinearLayout(this);form.setOrientation(1);form.setPadding(dp(18),dp(8),dp(18),dp(8));
        JSONArray tracks=trackList();ArrayList<String> names=new ArrayList<>();for(int i=0;i<tracks.length();i++)names.add(tracks.optString(i));
        Spinner select=new Spinner(this);ArrayAdapter<String> adapter=new ArrayAdapter<>(this,android.R.layout.simple_spinner_dropdown_item,names);select.setAdapter(adapter);select.setSelection(Math.max(0,names.indexOf(circuitTrack)));select.setEnabled(!circuitActive);form.addView(select);
        select.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener(){public void onItemSelected(android.widget.AdapterView<?> a,View v,int i,long id){if(!circuitActive&&!circuitTrack.equals(names.get(i))){circuitTrack=names.get(i);loadRoute();}updateCircuitState();dashboard.invalidate();}public void onNothingSelected(android.widget.AdapterView<?> a){}});
        Button add=btn("+ Другая трасса",()->{if(!circuitActive){circuitDialog.dismiss();addTrack();}});add.setEnabled(!circuitActive);form.addView(add);
        Button gate=btn("Настроить старт-финиш",()->{if(!circuitActive){circuitDialog.dismiss();editGate();}});gate.setEnabled(!circuitActive);form.addView(gate);
        circuitState=txt("",15,night?0xffeeeeee:0xff202020);form.addView(circuitState);
        Button go=btn(circuitActive?"STOP GPS":"START GPS",()->{if(circuitActive){stopCircuit();circuitDialog.dismiss();showCircuit();}else{startCircuit();circuitDialog.dismiss();}});form.addView(go);
        form.addView(txt("Только закрытая трасса. GPS выключен до START. Без настроенной линии сохраняется маршрут, круги не рассчитываются.",13,night?0xffaaaaaa:0xff555555));
        circuitDialog=dialog().setTitle("CIRCUIT • GPS / PILOT").setView(form).setPositiveButton("Закрыть",null).create();
        circuitDialog.setOnDismissListener(d->{circuitState=null;circuitDialog=null;});circuitDialog.show();updateCircuitState();
    }
    private void updateCircuitState(){
        if(circuitState==null)return;
        synchronized(circuitLock){circuitState.setText((circuitActive?"GPS: запись":"GPS: выключен")+"\nТочек: "+circuitPoints.length()+" | Кругов: "+circuitLaps.length()+"\nТочность: "+(lastGpsAccuracy>=0?fmt(lastGpsAccuracy,1)+" м":"—")+"\nЛучший: "+(lapBest>0?fmt(lapBest,2)+" с":"—")+"\nСтарт-финиш: "+(getPreferences(MODE_PRIVATE).contains("gate:"+circuitTrack)?"настроен вручную":"не настроен"));}
    }
    private void addTrack(){
        EditText name=new EditText(this);name.setSingleLine(true);name.setHint("Название трассы");
        dialog().setTitle("Новая трасса").setView(name).setNegativeButton("Отмена",null).setPositiveButton("Добавить",(d,w)->{
            String v=name.getText().toString().trim();if(v.isEmpty()||v.length()>80)return;JSONArray a=trackList();for(int i=0;i<a.length();i++)if(v.equals(a.optString(i))){circuitTrack=v;loadRoute();showCircuit();return;}if(a.length()>=100)return;a.put(v);getPreferences(MODE_PRIVATE).edit().putString("circuit_tracks",a.toString()).apply();circuitTrack=v;showCircuit();
        }).show();
    }
    private void editGate(){
        LinearLayout form=new LinearLayout(this);form.setOrientation(1);EditText[] input=new EditText[4];String[] hints={"A latitude","A longitude","B latitude","B longitude"};
        JSONObject oldGate=null;try{oldGate=new JSONObject(getPreferences(MODE_PRIVATE).getString("gate:"+circuitTrack,"{}"));}catch(Exception ignored){}
        for(int i=0;i<4;i++){input[i]=new EditText(this);input[i].setSingleLine(true);input[i].setInputType(android.text.InputType.TYPE_CLASS_NUMBER|android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL|android.text.InputType.TYPE_NUMBER_FLAG_SIGNED);input[i].setHint(hints[i]);if(oldGate!=null&&oldGate.has("p"+i))input[i].setText(oldGate.optString("p"+i));form.addView(input[i]);}
        dialog().setTitle("Старт-финиш • две точки WGS84").setView(form).setNegativeButton("Отмена",null).setPositiveButton("Сохранить",(d,w)->{
            try{double[] p=new double[4];JSONObject g=new JSONObject();for(int i=0;i<4;i++){p[i]=Double.parseDouble(input[i].getText().toString().replace(',','.'));if(!Double.isFinite(p[i])||Math.abs(p[i])>(i%2==0?90:180))throw new Exception();g.put("p"+i,p[i]);}float[] dist=new float[1];android.location.Location.distanceBetween(p[0],p[1],p[2],p[3],dist);if(dist[0]<5||dist[0]>100)throw new Exception();getPreferences(MODE_PRIVATE).edit().putString("gate:"+circuitTrack,g.toString()).apply();showCircuit();}catch(Exception e){Toast.makeText(this,"Некорректные точки (ширина линии 5–100 м)",Toast.LENGTH_LONG).show();}
        }).show();
    }
    private void startCircuit(){
        if(circuitActive)return;
        if(!recording){Toast.makeText(this,"Сначала начните запись CAN через МОДУЛИ / меню",Toast.LENGTH_LONG).show();return;}
        if(circuitStart>0&&circuitPoints.length()>0){Toast.makeText(this,"Новая GPS-сессия: предыдущий маршрут сохраните через TRACK. GPS-отметки прошлой сессии остаются в общем TXT.",Toast.LENGTH_LONG).show();}
        if(checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)!=android.content.pm.PackageManager.PERMISSION_GRANTED){
            requestPermissions(new String[]{android.Manifest.permission.ACCESS_FINE_LOCATION,android.Manifest.permission.ACCESS_COARSE_LOCATION},GPS_PERMISSION);return;
        }
        try{
            gpsManager=(android.location.LocationManager)getSystemService(LOCATION_SERVICE);
            if(gpsManager==null||!gpsManager.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER)){Toast.makeText(this,"Включите GPS в настройках TEYES",Toast.LENGTH_LONG).show();return;}
            synchronized(circuitLock){circuitPoints=new JSONArray();circuitLaps=new JSONArray();lapBest=-1;loadRoute();circuitGate=null;try{JSONObject g=new JSONObject(getPreferences(MODE_PRIVATE).getString("gate:"+circuitTrack,"{}"));if(g.has("p3"))circuitGate=g;}catch(Exception ignored){}recordedTrack=circuitTrack;circuitStart=SystemClock.elapsedRealtime();previousGps=null;lapStart=0;lapDirection=0;lapDistance=0;lastGpsAccuracy=-1;circuitActive=true;}
            gpsListener=new android.location.LocationListener(){public void onLocationChanged(android.location.Location loc){recordGps(loc);}public void onStatusChanged(String p,int s,Bundle b){}public void onProviderEnabled(String p){}public void onProviderDisabled(String p){stopCircuit();}};
            gpsManager.requestLocationUpdates(android.location.LocationManager.GPS_PROVIDER,0,0,gpsListener,Looper.getMainLooper());
            Toast.makeText(this,"GPS-запись запущена",Toast.LENGTH_SHORT).show();
        }catch(Exception e){stopCircuit();synchronized(circuitLock){if(circuitPoints.length()==0)circuitStart=0;}Toast.makeText(this,"GPS недоступен",Toast.LENGTH_LONG).show();}
    }
    private void stopCircuit(){
        circuitActive=false;
        if(gpsManager!=null&&gpsListener!=null)try{gpsManager.removeUpdates(gpsListener);}catch(Exception ignored){}
        gpsListener=null;previousGps=null;lapStart=0;
    }
    private void recordGps(android.location.Location loc){
        if(!circuitActive||!recording)return;
        synchronized(circuitLock){
            if(circuitPoints.length()>=15000){stopCircuit();return;}
            long t=loc.getElapsedRealtimeNanos()/1000000L;if(t<circuitStart)return;
            lastGpsAccuracy=loc.hasAccuracy()?loc.getAccuracy():-1;
            try{JSONObject p=new JSONObject();p.put("elapsed_ms",t-started);p.put("lat",loc.getLatitude());p.put("lon",loc.getLongitude());p.put("accuracy_m",lastGpsAccuracy);p.put("speed_mps",loc.hasSpeed()?loc.getSpeed():JSONObject.NULL);circuitPoints.put(p);JSONObject event=row("track_gps");event.put("point",p);event.put("track",recordedTrack);enqueue(event);observeGpsMotion(loc);matchRoute(loc,t);
                if(lastGpsAccuracy<0||lastGpsAccuracy>10){previousGps=null;lapStart=0;lapDistance=0;return;}
                if(previousGps!=null){
                    long prev=previousGps.getElapsedRealtimeNanos()/1000000L;double dist=previousGps.distanceTo(loc);
                    if(t>prev&&t-prev<=2500&&dist<=80){lapDistance+=dist;checkGate(previousGps,loc,prev,t);}else{lapStart=0;lapDistance=0;}
                }
                previousGps=new android.location.Location(loc);
            }catch(Exception ignored){}
        }
    }
    private void checkGate(android.location.Location a,android.location.Location b,long ta,long tb)throws JSONException{
        if(circuitGate==null)return;
        double lat=circuitGate.getDouble("p0"),lon=circuitGate.getDouble("p1"),sx=111320*Math.cos(Math.toRadians(lat)),sy=111320;
        double gx=(circuitGate.getDouble("p3")-lon)*sx,gy=(circuitGate.getDouble("p2")-lat)*sy;
        double ax=(a.getLongitude()-lon)*sx,ay=(a.getLatitude()-lat)*sy,bx=(b.getLongitude()-lon)*sx,by=(b.getLatitude()-lat)*sy;
        double c1=gx*ay-gy*ax,c2=gx*by-gy*bx;
        if(c1==0||c1*c2>=0)return;
        double f=c1/(c1-c2),ix=ax+f*(bx-ax),iy=ay+f*(by-ay),u=(ix*gx+iy*gy)/(gx*gx+gy*gy);
        if(u<0||u>1)return;
        int direction=c2>0?1:-1;long cross=ta+Math.round(f*(tb-ta));
        if(lapStart==0){lapStart=cross;lapDirection=direction;lapDistance=0;return;}
        if(direction!=lapDirection||cross-lapStart<20000||lapDistance<100)return;
        double sec=(cross-lapStart)/1000.0;JSONObject q=new JSONObject();q.put("seconds_estimate",sec);q.put("crossing_elapsed_ms",cross-started);q.put("distance_m_estimate",lapDistance);q.put("experimental",true);circuitLaps.put(q);JSONObject entry=new JSONObject(q.toString());entry.put("track",recordedTrack);entry.put("gate",circuitGate.toString());entry.put("direction",direction);entry.put("source","GPS gate; estimated");entry.put("trace",lapTrace(lapStart,cross));saveTrackResult("LAP",sec,entry);if(lapBest<0||sec<lapBest)lapBest=sec;lapStart=cross;lapDistance=0;
    }
    private JSONObject circuitReport()throws JSONException{
        JSONObject j=new JSONObject();j.put("track",recordedTrack);j.put("gate",circuitGate==null?JSONObject.NULL:circuitGate);j.put("points",circuitPoints);j.put("laps",circuitLaps);j.put("best_seconds_estimate",lapBest>0?lapBest:JSONObject.NULL);j.put("reverse_reference",reverseRoute);j.put("reference_route_seconds_estimate",routeResult>=0?routeResult:JSONObject.NULL);j.put("note","Opt-in GPS only; raw route contains location. Lap estimates require manually verified gate; no official timing.");return j;
    }
    // Fuel ledger is local user data, independent of vehicle IPC.
    private double trackedKm(){return Double.longBitsToDouble(getPreferences(MODE_PRIVATE).getLong("fuel_tracked_bits",Double.doubleToLongBits(0)));}
    private void checkpointFuel(boolean sync){
        synchronized(fuelLock){
            double km=distanceKm,delta=Math.max(0,km-fuelCheckpoint);
            android.content.SharedPreferences.Editor ed=getPreferences(MODE_PRIVATE).edit().putLong("fuel_tracked_bits",Double.doubleToLongBits(trackedKm()+delta));
            String avg=consumption(101,106);try{float rate=Float.parseFloat(avg);if(rate>0&&rate<=100)ed.putFloat("fuel_last_teyes_rate",rate);}catch(Exception ignored){}
            if(delta<=0&&!recording)return;
            if(sync){if(!ed.commit())return;}else ed.apply();
            fuelCheckpoint=km;
        }
    }
    private JSONArray fuelRows()throws JSONException{return new JSONArray(getPreferences(MODE_PRIVATE).getString("fuel_history_v1","[]"));}
    private String fmt(double v,int digits){return String.format(Locale.US,"%."+digits+"f",v);}
    private double fuelNumber(EditText t){return Double.parseDouble(t.getText().toString().trim().replace(',','.'));}
    private double lastMeasuredRate(JSONArray a)throws JSONException{
        int base=-1;double sum=0,rate=-1;
        for(int i=0;i<a.length();i++){
            JSONObject x=a.getJSONObject(i);
            if(base>=0)sum+=x.getDouble("liters");
            if(x.getBoolean("full")){
                if(base>=0){double km=x.getDouble("odometer_km")-a.getJSONObject(base).getDouble("odometer_km");if(km>0&&sum>0)rate=sum*100/km;}
                base=i;sum=0;
            }
        }
        return rate;
    }
    private JSONObject fuelReport()throws JSONException{
        synchronized(fuelLock){
            JSONArray a=fuelRows(),intervals=new JSONArray();JSONObject j=new JSONObject();double total=0,sum=0;
            int base=-1;
            for(int i=0;i<a.length();i++){
                JSONObject x=a.getJSONObject(i);double l=x.getDouble("liters");total+=l;
                if(base>=0)sum+=l;
                if(x.getBoolean("full")){
                    if(base>=0){double km=x.getDouble("odometer_km")-a.getJSONObject(base).getDouble("odometer_km");if(km>0){
                        JSONObject q=new JSONObject();q.put("from_odo_km",a.getJSONObject(base).getDouble("odometer_km"));q.put("to_odo_km",x.getDouble("odometer_km"));q.put("distance_km",km);q.put("fuel_liters",sum);q.put("liters_per_100km",sum*100/km);intervals.put(q);
                    }}
                    base=i;sum=0;
                }
            }
            j.put("type","fuel_ledger");j.put("entries",a);j.put("total_added_liters",total);j.put("full_to_full_intervals",intervals);j.put("tracked_distance_km_estimate",trackedKm());j.put("odometer_source","manual confirmed; suggested from logged distance only");j.put("note","partial fills are included between full tanks; estimated fuel use is not a measured tank level");
            if(a.length()>0){
                JSONObject x=a.getJSONObject(a.length()-1);double km=Math.max(0,trackedKm()-x.getDouble("tracked_km"));
                double rate=lastMeasuredRate(a);String source="last_full_to_full";
                if(rate<=0){rate=getPreferences(MODE_PRIVATE).getFloat("fuel_last_teyes_rate",-1);source="last_available_TEYES_average";}
                j.put("distance_since_last_fill_logged_km",km);
                if(rate>0){j.put("estimated_fuel_used_since_last_fill_liters",km*rate/100);j.put("estimate_rate",rate);j.put("estimate_source",source);}
                else j.put("estimated_fuel_used_since_last_fill_liters",JSONObject.NULL);
            }
            return j;
        }
    }
    private void showFuel(){
        if(recording&&speedEstimate>2&&SystemClock.elapsedRealtime()-lastSpeedTime<2000){Toast.makeText(this,"Заправка доступна на стоянке",Toast.LENGTH_SHORT).show();return;}
        checkpointFuel(true);
        try{
            JSONObject report=fuelReport();JSONArray a=report.getJSONArray("entries");JSONArray intervals=report.getJSONArray("full_to_full_intervals");
            StringBuilder b=new StringBuilder("Залито всего: "+fmt(report.getDouble("total_added_liters"),2)+" л\nЗаправок: "+a.length()+"\n");
            if(a.length()>0){
                JSONObject x=a.getJSONObject(a.length()-1);double km=report.optDouble("distance_since_last_fill_logged_km",0);
                b.append("После заправки по журналам: ").append(fmt(km,1)).append(" км\n");
                b.append("Пробег (оценка): ").append(fmt(x.getDouble("odometer_km")+km,1)).append(" км\n");
                if(!report.isNull("estimated_fuel_used_since_last_fill_liters"))b.append("Израсходовано (оценка): ").append(fmt(report.getDouble("estimated_fuel_used_since_last_fill_liters"),2)).append(" л\n");
                else b.append("Израсходовано: нет подтверждённой нормы\n");
            }
            if(intervals.length()>0){JSONObject q=intervals.getJSONObject(intervals.length()-1);b.append("Факт полный–полный: ").append(fmt(q.getDouble("liters_per_100km"),2)).append(" л/100 км; ").append(fmt(q.getDouble("fuel_liters"),2)).append(" л за ").append(fmt(q.getDouble("distance_km"),1)).append(" км\n");}
            else b.append("Факт расхода появится после двух полных баков\n");
            b.append("\nИстория (последние 15):\n");
            for(int i=a.length()-1;i>=Math.max(0,a.length()-15);i--){JSONObject x=a.getJSONObject(i);b.append(x.getString("date")).append(" | ").append(fmt(x.getDouble("liters"),2)).append(" л | ").append(fmt(x.getDouble("odometer_km"),1)).append(" км").append(x.getBoolean("full")?" | полный":" | частичная").append("\n");}
            b.append("\nПробег по CAN — только за время записи. При заправке сверяйте одометр. Оценка топлива основана на последней известной средней норме, не на датчике бака.\n");
            ScrollView sc=new ScrollView(this);sc.addView(txt(b.toString(),15,night?0xffe6eef7:0xff102034));
            dialog().setTitle("Заправка • учёт топлива").setView(sc).setNegativeButton("Закрыть",null).setNeutralButton("Экспорт истории",(d,w)->exportFuel()).setPositiveButton("+ Заправка",(d,w)->addFuel()).show();
        }catch(Exception e){Toast.makeText(this,"Не удалось прочитать историю заправок",Toast.LENGTH_LONG).show();}
    }
    private void addFuel(){addFuel(Double.NaN);}
    private void addFuel(double preset){
        checkpointFuel(true);
        LinearLayout form=new LinearLayout(this);form.setOrientation(1);form.setPadding(dp(20),dp(8),dp(20),dp(8));
        EditText liters=new EditText(this),odo=new EditText(this);
        for(EditText t:new EditText[]{liters,odo}){t.setSingleLine(true);t.setInputType(android.text.InputType.TYPE_CLASS_NUMBER|android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL);}
        liters.setHint("Залито, литров");odo.setHint("Фактический одометр, км");if(Double.isFinite(preset))liters.setText(fmt(preset,2));
        form.addView(liters);form.addView(odo);
        try{JSONArray a=fuelRows();if(a.length()>0){JSONObject last=a.getJSONObject(a.length()-1);odo.setText(fmt(last.getDouble("odometer_km")+Math.max(0,trackedKm()-last.getDouble("tracked_km")),1));}}catch(Exception ignored){}
        CheckBox full=new CheckBox(this);full.setText("Заправил до полного бака");form.addView(full);
        form.addView(txt("Сверьте пробег со штатной приборкой. Первый полный бак — начало измерения.",13,night?0xffc7d7e8:0xff445467));
        android.app.AlertDialog d=dialog().setTitle("Новая заправка").setView(form).setNegativeButton("Отмена",null).setPositiveButton("Сохранить",null).create();
        d.setOnShowListener(v->d.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener(w->{
            try{
                double l=fuelNumber(liters),km=fuelNumber(odo);
                if(!Double.isFinite(l)||!Double.isFinite(km)||l<=0||l>150||km<0||km>2000000){Toast.makeText(this,"Проверьте литры и пробег",Toast.LENGTH_LONG).show();return;}
                checkpointFuel(true);
                synchronized(fuelLock){
                    JSONArray a=fuelRows();
                    if(a.length()>0&&km<a.getJSONObject(a.length()-1).getDouble("odometer_km")){Toast.makeText(this,"Пробег меньше предыдущей записи",Toast.LENGTH_LONG).show();return;}
                    if(a.length()>=3000){Toast.makeText(this,"Лимит истории. Сохраните экспорт.",Toast.LENGTH_LONG).show();return;}
                    JSONObject x=new JSONObject();x.put("date",new SimpleDateFormat("yyyy-MM-dd HH:mm",Locale.US).format(new Date()));x.put("unix_ms",System.currentTimeMillis());x.put("liters",l);x.put("odometer_km",km);x.put("full",full.isChecked());x.put("tracked_km",trackedKm());a.put(x);
                    if(!getPreferences(MODE_PRIVATE).edit().putString("fuel_history_v1",a.toString()).commit())throw new IOException("storage");
                    if(recording){JSONObject j=row("refuel");j.put("entry",x);enqueue(j);}
                }
                d.dismiss();showFuel();
            }catch(Exception e){Toast.makeText(this,"Введите корректные литры и одометр",Toast.LENGTH_LONG).show();}
        }));d.show();
    }
    private void exportFuel(){
        checkpointFuel(true);
        disk.execute(()->{
            File f=null;String path=null;
            try{
                f=new File(getCacheDir(),"Fuel-history-"+new SimpleDateFormat("yyyyMMdd-HHmmss",Locale.US).format(new Date())+".txt");
                try(FileOutputStream out=new FileOutputStream(f)){out.write(fuelReport().toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));}
                try{path=savePublic(f);}catch(Exception e){path=copyToDir(f,getExternalFilesDir("CivicCAN"));}
            }catch(Exception e){android.util.Log.w("HondaPerformance","Fuel export failed",e);}finally{if(f!=null)f.delete();}
            final String result=path;ui.post(()->{if(!isFinishing()&&!isDestroyed()&&foreground)dialog().setTitle(result==null?"Ошибка экспорта":"История сохранена").setMessage(result==null?"История остаётся в приложении":result).setPositiveButton("OK",null).show();});
        });
    }
    // Research Lab: passive observation of validated frames, bounded manual CarInfo window.
    private volatile long carInfoUntil=0;
    // Automatic observations only. An RPM trend is not an engine-load/boost measurement,
    // and elapsed warm-up time is not a measured coolant temperature.
    private long autoSampleAt,autoFirstRunning,autoTrendMarkAt;
    private int autoEngine,autoMotion,autoLastRpm,autoTrend,autoWarmIndex;
    private final int[] AUTO_WARM_SECONDS={60,180,300,600,900,1200};
    private final JSONArray autoResearchMarkers=new JSONArray();
    private void resetAutoResearch(){
        autoSampleAt=autoFirstRunning=autoTrendMarkAt=0;
        autoEngine=autoMotion=-1;autoLastRpm=-1;autoTrend=autoWarmIndex=0;
        while(autoResearchMarkers.length()>0)autoResearchMarkers.remove(autoResearchMarkers.length()-1);
    }
    private void autoResearchMark(String name,long now){
        try{
            JSONObject q=row("marker");q.put("detail",name);q.put("automatic",true);
            q.put("rpm",lastRpmTime>0&&now-lastRpmTime<=2000?rpmEstimate:JSONObject.NULL);
            q.put("speed_kmh",lastSpeedTime>0&&now-lastSpeedTime<=2000?speedEstimate:JSONObject.NULL);
            q.put("interpretation","observed state or trend, not verified coolant, load, pedal or boost");
            enqueue(q);if(autoResearchMarkers.length()<1024)autoResearchMarkers.put(q);
        }catch(JSONException ignored){}
    }
    private void observeAutoResearch(long now){
        if(autoSampleAt>0&&now-autoSampleAt<500)return;
        long dt=autoSampleAt==0?0:now-autoSampleAt;autoSampleAt=now;
        boolean rOk=lastRpmTime>0&&now-lastRpmTime<=2000&&rpmEstimate>=0;
        boolean sOk=lastSpeedTime>0&&now-lastSpeedTime<=2000&&speedEstimate>=0;
        int r=rOk?rpmEstimate:-1,sp=sOk?speedEstimate:-1;
        if(rOk){
            int state=r>=400?1:r<=100?0:autoEngine;
            if(state>=0&&state!=autoEngine){
                autoEngine=state;
                autoResearchMark(state==1?"AUTO_ENGINE_RUNNING_OBSERVED":"AUTO_ENGINE_STOPPED_OBSERVED",now);
                if(state==1&&autoFirstRunning==0){autoFirstRunning=now;autoResearchMark("AUTO_WARMUP_OBSERVATION_START",now);}
            }
        }
        if(sOk){
            int state=sp>=4?1:sp<=1?0:autoMotion;
            if(state>=0&&state!=autoMotion){autoMotion=state;autoResearchMark(state==1?"AUTO_MOVING":"AUTO_STATIONARY",now);}
        }
        if(autoFirstRunning>0&&rOk&&autoEngine==1){
            long seconds=(now-autoFirstRunning)/1000;
            while(autoWarmIndex<AUTO_WARM_SECONDS.length&&seconds>=AUTO_WARM_SECONDS[autoWarmIndex]){
                autoResearchMark("AUTO_WARMUP_ELAPSED_"+AUTO_WARM_SECONDS[autoWarmIndex]+"S",now);autoWarmIndex++;
            }
        }
        if(rOk&&sOk&&sp>=4&&autoLastRpm>=0&&dt>=500&&dt<=2000){
            double slope=(r-autoLastRpm)*1000.0/dt;
            int trend=slope>=350?1:slope<=-350?-1:Math.abs(slope)<150?0:autoTrend;
            if(trend!=autoTrend&&(autoTrendMarkAt==0||now-autoTrendMarkAt>=2500)){
                autoTrend=trend;
                if(trend!=0){autoTrendMarkAt=now;autoResearchMark(trend>0?"AUTO_RPM_RISE_MOVING":"AUTO_RPM_FALL_MOVING",now);}
            }
        }else autoTrend=0;
        autoLastRpm=r;
    }
    private static final int RESEARCH_MAX=512;
    private long researchOverflow=0;
    private final TreeMap<String,ResearchFrame> researchFrames=new TreeMap<>();
    private static final class ResearchFrame {
        long count, first, last; int[] bytes; long[] changed;
        void add(ArrayList<Integer> stream,int len,long now){
            if(count==0){first=now;bytes=new int[len];changed=new long[len];}
            for(int i=0;i<len;i++){int b=stream.get(3+i);if(count>0&&bytes[i]!=b)changed[i]=now;bytes[i]=b;}
            last=now;count++;
        }
        double hz(){return count>1&&last>first?(count-1)*1000.0/(last-first):0;}
    }
    private static String researchLabel(int type,int sub){
        if(type!=125)return "UNVERIFIED";
        switch(sub){case 1:return "TURN";case 3:return "SPEED";case 4:return "RANGE";case 6:return "HANDBRAKE / GEAR";case 8:return "STEERING RAW";case 9:return "OUTSIDE TEMP";case 10:return "RPM";default:return "UNVERIFIED";}
    }
    private void observeResearch(int type,int len,int sub,long now){
        String key=String.format(Locale.US,"%02X%s / %d",type,(type==125||type==51)?String.format(Locale.US,"/%02X",sub):"",len);
        ResearchFrame f=researchFrames.get(key);
        if(f==null){if(researchFrames.size()>=RESEARCH_MAX){researchOverflow++;return;}f=new ResearchFrame();researchFrames.put(key,f);}
        f.add(stream,len,now);
    }
    private JSONObject researchReport()throws JSONException{
        JSONObject j=row("can_research");JSONArray a=new JSONArray();
        synchronized(parseLock){for(Map.Entry<String,ResearchFrame> e:researchFrames.entrySet()){
            ResearchFrame f=e.getValue();JSONObject q=new JSONObject();q.put("key",e.getKey());q.put("count",f.count);q.put("mean_hz",f.hz());q.put("first_elapsed_ms",f.first-started);q.put("last_elapsed_ms",f.last-started);
            JSONArray b=new JSONArray(),t=new JSONArray();for(int i=0;i<f.bytes.length;i++){b.put(f.bytes[i]);t.put(f.changed[i]==0?JSONObject.NULL:f.changed[i]-started);}q.put("last_payload",b);q.put("last_change_elapsed_ms",t);a.put(q);
        }j.put("inventory_overflow_frames",researchOverflow);}
        j.put("frames",a);synchronized(parseLock){j.put("auto_markers",autoResearchMarkers);j.put("first_running_observed_elapsed_ms",autoFirstRunning==0?JSONObject.NULL:autoFirstRunning-started);}j.put("coolant","SEARCHING");j.put("boost","SEARCHING");j.put("mode","passive validated RX; automatic markers from observed RPM/speed/time; no TX interception or commands; background recording while process survives");return j;
    }
    private String researchText(){
        StringBuilder b=new StringBuilder("COOLANT: SEARCHING    BOOST: SEARCHING\n* = byte changed in last 2 sec\nFrequency averaged over first to last frame\n\n");
        long now=SystemClock.elapsedRealtime();
        synchronized(parseLock){for(Map.Entry<String,ResearchFrame> e:researchFrames.entrySet()){
            ResearchFrame f=e.getValue();int type=Integer.parseInt(e.getKey().substring(0,2),16);int sub=(type==125&&f.bytes.length>0)?f.bytes[0]:-1;
            b.append(e.getKey()).append("  ").append(researchLabel(type,sub)).append("  n=").append(f.count).append("  ").append(String.format(Locale.US,"%.1f Hz",f.hz())).append("\n");
            for(int i=0;i<f.bytes.length;i++){b.append(String.format(Locale.US,"%02X",f.bytes[i])).append(f.changed[i]>0&&now-f.changed[i]<2000?"* ":"  ");}b.append("\n\n");
        }if(researchOverflow>0)b.append("Inventory overflow: ").append(researchOverflow).append(" (raw event log retained)\n");}
        return b.toString();
    }
    private void showResearch(){
        TextView t=txt("",13,night?0xffe6eef7:0xff102034);t.setTypeface(android.graphics.Typeface.MONOSPACE);
        ScrollView sc=new ScrollView(this);sc.addView(t);
        android.app.AlertDialog d=dialog().setTitle("Research Lab • только на стоянке").setView(sc).setNegativeButton("Закрыть",null).setNeutralButton("Метки",(x,y)->mark()).setPositiveButton("CarInfo 120 сек",(x,y)->armCarInfo()).create();
        Runnable task=new Runnable(){public void run(){if(!d.isShowing())return;t.setText(researchText());ui.postDelayed(this,1000);}};
        d.setOnDismissListener(x->ui.removeCallbacks(task));d.show();task.run();
    }
    private void armCarInfo(){
        if(!recording){Toast.makeText(this,"Сначала начните запись",Toast.LENGTH_SHORT).show();return;}
        long now=SystemClock.elapsedRealtime();
        if(lastSpeedTime==0||now-lastSpeedTime>2000||speedEstimate!=0){Toast.makeText(this,"CarInfo: остановитесь и дождитесь скорости 0",Toast.LENGTH_LONG).show();return;}
        final int g=generation.get();final long deadline=now+120000;carInfoUntil=deadline;note("marker","CARINFO_ARM");
        ui.postDelayed(()->{if(recording&&generation.get()==g&&carInfoUntil==deadline){carInfoUntil=0;note("marker","CARINFO_TIMEOUT");/* auto session continues until STOP or safety limit */}},120000);
        Toast.makeText(this,"Откройте штатный CarInfo вручную и вернитесь за 120 сек. Запись продолжится, если Android сохранит процесс.",Toast.LENGTH_LONG).show();
    }
    private void mark(){
        if(!recording)return;String[] m={"Зажигание, мотор выключен","Мотор запущен, холостой ход","Дверь открыта","Дверь закрыта","Климат изменён вручную","Обычное наблюдение","COLD_START","WARMUP","LOAD_START","LIFT_OFF","CARINFO_WINDOW"};
        dialog().setTitle("Метка только в журнале").setItems(m,(d,i)->{if(i==10)armCarInfo();else note("marker",m[i]);}).show();
    }
    private final Runnable tick=this::refresh;
    private void refresh(){
        if(voiceDialog!=null&&voiceDialog.isShowing()&&!parkedForSettings())voiceDialog.dismiss();
        state.setText(status+"  |  Событий: "+events.get()+"  |  Кодов: "+live.size()+"  |  Потерь: "+drops.get());
        start.setEnabled(!busy);stop.setEnabled(!snapshotBusy&&!shareBusy&&(recording||!busy));stop.setText(snapshotBusy?"SAVING…":recording?"STOP":(busy?"SAVING…":"LOGS"));marker.setEnabled(recording);save.setEnabled(!busy);
        sampleGraphs();if(page==4)refreshVisualFuel();updateCircuitState();sampleAndroidBattery();if(recording&&SystemClock.elapsedRealtime()>=nextFuelCheckpoint){nextFuelCheckpoint=SystemClock.elapsedRealtime()+15000;checkpointFuel(false);}dashboard.invalidate();
        start.setAlpha(start.isEnabled()?1f:0.45f);stop.setAlpha(stop.isEnabled()?1f:0.45f);marker.setAlpha(marker.isEnabled()?1f:0.45f);save.setAlpha(save.isEnabled()?1f:0.45f);
        if(recording&&SystemClock.elapsedRealtime()-started>DURATION)end("time_limit");ui.postDelayed(tick,500);
    }
    private void export(){
        if(busy)return;
        File[] fs=new File(getFilesDir(),"logs").listFiles((d,n)->n.endsWith(".txt"));
        if(fs==null||fs.length==0){Toast.makeText(this,"Нет записей",Toast.LENGTH_SHORT).show();return;}
        Arrays.sort(fs,(x,y)->Long.compare(y.lastModified(),x.lastModified()));
        String[] names=new String[fs.length];for(int i=0;i<fs.length;i++)names[i]=fs[i].getName();
        dialog().setTitle("Сохранить журнал в Download").setItems(names,(d,i)->{
            exportFile=fs[i];
            if(Build.VERSION.SDK_INT<=28 && checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)!=android.content.pm.PackageManager.PERMISSION_GRANTED){
                requestPermissions(new String[]{android.Manifest.permission.WRITE_EXTERNAL_STORAGE},EXPORT);
            }else saveDirect(exportFile);
        }).show();
    }
    @Override public void onRequestPermissionsResult(int request,String[] permissions,int[] results){
        super.onRequestPermissionsResult(request,permissions,results);
        if(request==VOICE_PERMISSION){if(results.length>0&&results[0]==android.content.pm.PackageManager.PERMISSION_GRANTED)beginVoiceRecognition();else if(voiceStatus!=null)voiceStatus.setText("Микрофон не разрешён. Введите команду или выберите кнопку.");return;}
        if(request==EXPORT && exportFile!=null)saveDirect(exportFile);
        if(request==GPS_SPEED_PERMISSION&&checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)==android.content.pm.PackageManager.PERMISSION_GRANTED&&foreground)startSpeedGps();
        if(request==GPS_PERMISSION&&checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)==android.content.pm.PackageManager.PERMISSION_GRANTED&&foreground)startCircuit();
    }
    private void copyLog(File src,OutputStream out)throws IOException{
        if(out==null)throw new IOException("No output stream");
        try(InputStream in=new FileInputStream(src)){byte[] buffer=new byte[8192];int n;while((n=in.read(buffer))!=-1)out.write(buffer,0,n);out.flush();}
    }
    private String savePublic(File src)throws Exception{
        if(Build.VERSION.SDK_INT>=29){
            android.content.ContentValues v=new android.content.ContentValues();
            v.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME,src.getName());
            v.put(android.provider.MediaStore.MediaColumns.MIME_TYPE,src.getName().endsWith(".zip")?"application/zip":"text/plain");
            v.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,Environment.DIRECTORY_DOWNLOADS+"/CivicCAN");
            v.put(android.provider.MediaStore.MediaColumns.IS_PENDING,1);
            android.net.Uri uri=getContentResolver().insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,v);
            if(uri==null)throw new IOException("MediaStore unavailable");
            try{
                try(OutputStream out=getContentResolver().openOutputStream(uri,"w")){copyLog(src,out);}
                v.clear();v.put(android.provider.MediaStore.MediaColumns.IS_PENDING,0);
                if(getContentResolver().update(uri,v,null,null)<1)throw new IOException("Publish failed");
                String name=src.getName();
                try(android.database.Cursor c=getContentResolver().query(uri,new String[]{android.provider.MediaStore.MediaColumns.DISPLAY_NAME},null,null,null)){if(c!=null&&c.moveToFirst())name=c.getString(0);}catch(Exception ignored){}
                return "Download/CivicCAN/"+name;
            }catch(Exception e){try{getContentResolver().delete(uri,null,null);}catch(Exception ignored){}throw e;}
        }
        File dir=new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),"CivicCAN");
        return copyToDir(src,dir);
    }
    private String copyToDir(File src,File dir)throws IOException{
        if(dir==null)throw new IOException("Storage unavailable");
        if(!dir.isDirectory()&&!dir.mkdirs())throw new IOException("Cannot create folder");
        File dst=new File(dir,src.getName());
        for(int i=1;dst.exists();i++)dst=new File(dir,i+"-"+src.getName());
        try(OutputStream out=new FileOutputStream(dst)){copyLog(src,out);}catch(IOException e){dst.delete();throw e;}
        return dst.getAbsolutePath();
    }
    private void saveDirect(File src){
        if(busy||src==null)return;busy=true;status="Сохранение TXT…";
        disk.execute(()->{
            String saved=null;String error="";
            try{saved=savePublic(src);}catch(Exception e){error=e.getClass().getSimpleName();}
            if(saved==null){
                try{File[] dirs=getExternalMediaDirs();if(dirs!=null&&dirs.length>0&&dirs[0]!=null)saved=copyToDir(src,new File(dirs[0],"CivicCAN"));}
                catch(Exception e){error+=" / "+e.getClass().getSimpleName();}
            }
            if(saved==null){
                try{saved=copyToDir(src,getExternalFilesDir("CivicCAN"));}
                catch(Exception e){error+=" / "+e.getClass().getSimpleName();}
            }
            final String result=saved,problem=error;
            ui.post(()->{busy=false;if(isFinishing()||isDestroyed())return;
                status=result==null?"Ошибка сохранения: "+problem:"TXT: "+result;
                dialog().setTitle(result==null?"Не удалось экспортировать":"TXT сохранён")
                    .setMessage(result==null?"Исходный журнал сохранён внутри приложения. "+problem:result+"\n\nОткрой обычный файловый менеджер и скопируй файл на флешку.")
                    .setPositiveButton("OK",null).show();
            });
        });
    }
    @Override protected void onResume(){super.onResume();foreground=true;watchReleaseNetwork();if(cloud!=null)cloud.retry();if(recording){if(carInfoUntil!=0)note("marker","CARINFO_RETURN");else note("marker","AUTO_APP_FOREGROUND");startSpeedGps();}carInfoUntil=0;}
    @Override protected void onStop(){if(voiceDialog!=null)voiceDialog.dismiss();stopVoiceRecognition();unwatchReleaseNetwork();foreground=false;stopSpeedGps();stopCircuit();if(recording){note("marker",SystemClock.elapsedRealtime()<carInfoUntil?"CARINFO_BACKGROUND":"AUTO_APP_BACKGROUND");}/* pending initialization continues after ordinary minimization */super.onStop();}
    @Override protected void onDestroy(){if(voiceDialog!=null)voiceDialog.dismiss();stopVoiceRecognition();unwatchReleaseNetwork();if(offlineVoice!=null)offlineVoice.close();if(cloud!=null)cloud.close();stopSpeedGps();stopCircuit();ui.removeCallbacks(tick);if(recording||(busy&&status.equals("Подготовка")))end("destroy");stopRecordingGuard();snapshotDisk.shutdown();ipc.shutdown();disk.execute(()->{drain();close();});disk.shutdown();super.onDestroy();}
}
