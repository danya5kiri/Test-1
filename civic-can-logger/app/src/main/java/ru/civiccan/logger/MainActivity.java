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
    private static final long LIMIT=8L*1024*1024, DURATION=20L*60*1000;
    private static final int EXPORT=41;
    private final Handler ui=new Handler(Looper.getMainLooper());
    private final ExecutorService ipc=Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService disk=Executors.newSingleThreadScheduledExecutor();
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
    private Button menu, theme, fuel;
    private final Object fuelLock=new Object();
    private double fuelCheckpoint=0;
    private long nextFuelCheckpoint=0;
    private LinearLayout root;
    private final ConcurrentHashMap<Integer,Integer> tripValues=new ConcurrentHashMap<>();
    private final TreeMap<String,Signal> signals=new TreeMap<>();
    private final TreeMap<String,TempField> tempFields=new TreeMap<>();
    private static final int TEMP_BINS=41;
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
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON|WindowManager.LayoutParams.FLAG_FULLSCREEN);
        immersive();
        night=getPreferences(MODE_PRIVATE).getBoolean("night",false);
        root=new LinearLayout(this);root.setOrientation(1);
        root.setPadding(dp(6),dp(3),dp(6),dp(3));
        dashboard=new Dashboard();root.addView(dashboard,new LinearLayout.LayoutParams(-1,0,1));
        state=txt("Готов к записи",12,0xffa8bacd);
        LinearLayout nav=new LinearLayout(this);
        start=btn("Начать запись",this::begin);stop=btn("СТОП / СОХРАНИТЬ",()->{if(recording)end("manual");else if(!busy)chooseBundle();});marker=btn("Отметка",this::mark);save=btn("Сохранить TXT",this::export);
        menu=btn("Журналы / статистика",this::showMenu);
        fuel=btn("Заправка",this::showFuel);
        theme=btn(night?"НОЧЬ":"ДЕНЬ",()->{night=!night;getPreferences(MODE_PRIVATE).edit().putBoolean("night",night).apply();applyPalette();});
        for(Button v:new Button[]{stop,menu,fuel,theme}){
            v.setTextColor(0xffe6f4ff);v.setTextSize(13);v.setMinHeight(0);v.setMinimumHeight(0);
            android.graphics.drawable.GradientDrawable bg=new android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,new int[]{0xff223347,0xff101a29});bg.setCornerRadius(dp(7));bg.setStroke(dp(1),0xff38516c);v.setBackground(bg);
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(0,dp(38),v==stop?3:(v==menu?2:(v==fuel?2:1)));lp.setMargins(dp(3),0,dp(3),0);nav.addView(v,lp);
        }
        root.addView(nav);setContentView(root);applyPalette();
        disk.scheduleWithFixedDelay(this::drain,0,500,TimeUnit.MILLISECONDS);refresh();
        if(b==null)begin();
    }
    private void applyPalette(){
        root.setBackgroundColor(night?0xff000000:0xffffffff);
        theme.setText(night?"НОЧЬ • сменить":"ДЕНЬ • сменить");
        for(Button v:new Button[]{stop,menu,fuel,theme}){
            v.setTextColor(v==stop?0xffffffff:(night?0xffd9e8f7:0xff162534));
            android.graphics.drawable.GradientDrawable bg=new android.graphics.drawable.GradientDrawable();
            bg.setColor(v==stop?0xffa51e30:(night?0xff101010:0xffedf3f8));
            bg.setCornerRadius(dp(7));bg.setStroke(dp(1),night?0xff39444f:0xffa4b7ca);v.setBackground(bg);
        }
        dashboard.invalidate();
    }
    private android.app.AlertDialog.Builder dialog(){return new android.app.AlertDialog.Builder(this,night?android.app.AlertDialog.THEME_DEVICE_DEFAULT_DARK:android.app.AlertDialog.THEME_DEVICE_DEFAULT_LIGHT);}
    private void immersive(){getWindow().getDecorView().setSystemUiVisibility(5894);}
    @Override public void onWindowFocusChanged(boolean focus){super.onWindowFocusChanged(focus);if(focus)immersive();}
    private void showMenu(){
        String[] items={"Начать запись","Стоп записи","Сохранить TXT","Статистика поездки","Отметка в журнале","CAN Intelligence","Эталон с приборки","Экспорт APK TEYES","BOOST Finder","Отправить ZIP на почту","Выйти"};
        dialog().setTitle("Журналы • только на стоянке")
          .setMessage(status+"\nСобытий: "+events.get()+" | Пакетов: "+frames.get()+" | Потерь: "+drops.get())
          .setPositiveButton("Закрыть",null)
          .setNeutralButton("Действия",(d,w)->dialog().setTitle("Действия").setItems(items,(q,i)->{
              if(i==0){if(!busy)begin();else Toast.makeText(this,"Запись уже идёт или завершается",Toast.LENGTH_SHORT).show();}
              if(i==1&&recording)end("manual");
              if(i==2){if(!busy)export();else Toast.makeText(this,"Сначала остановите запись",Toast.LENGTH_SHORT).show();}
              if(i==3)showStats();
              if(i==4&&recording)mark();
              if(i==5)showSignals();
              if(i==6)reference();
              if(i==7)exportSystem();
              if(i==8){try{JSONObject report=boostReport();dialog().setTitle("BOOST Finder • не подтверждено").setMessage("Полей: "+report.getInt("scanned_fields")+" | Кандидатов: "+report.getInt("ranked_fields")+" | Участков роста RPM: "+report.getLong("moving_rpm_rise_samples")+"\nОтчёт сохраняется автоматически при остановке.").setPositiveButton("OK",null).show();}catch(Exception ignored){}}
              if(i==9)chooseBundle();
              if(i==10)finish();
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
        if(type==125&&(sub==3||sub==8||sub==10)||type==41)return;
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
        j.put("candidates",list);j.put("verified_boost",false);j.put("method","field slope vs RPM slope, 0-1500 ms delays, moving samples, acceleration comparison; known speed/RPM/steering excluded from ranking only, raw log retained");return j;
    }
    private void observeFrame(int len){
        long now=SystemClock.elapsedRealtime();
        int r=lastRpmTime>0&&now-lastRpmTime<1000?rpmEstimate:-1;
        int sp=lastSpeedTime>0&&now-lastSpeedTime<1000?speedEstimate:-1;
        int type=stream.get(1),sub=stream.get(3);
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
        if((type==125&&(sub==3||sub==8||sub==10))||type==41)return;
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
    // Render only. All data comes from the existing event subscription.
    private final class Dashboard extends View {
        private final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Typeface normal=Typeface.create("sans-serif",Typeface.NORMAL);
        private final Typeface heavy=Typeface.create("sans-serif-condensed",Typeface.BOLD_ITALIC);
        private int ink,muted,blue,red,edge,base,panel;
        Dashboard(){super(MainActivity.this);setContentDescription("Honda Performance experimental instruments");}
        private void fill(int color){p.setShader(null);p.setStyle(Paint.Style.FILL);p.setColor(color);}
        private void label(Canvas c,String s,float x,float y,float size,int color,boolean bold,Paint.Align align){
            fill(color);p.setTypeface(bold?heavy:normal);p.setTextSize(size);p.setTextAlign(align);c.drawText(s,x,y,p);
        }
        private void mid(Canvas c,String s,float x,float y,float size,int color,boolean bold){label(c,s,x,y,size,color,bold,Paint.Align.CENTER);}
        private void line(Canvas c,float x,float y,float xx,float yy,int color,float w){fill(color);p.setStrokeWidth(w);p.setStrokeCap(Paint.Cap.ROUND);c.drawLine(x,y,xx,yy,p);}
        private void arc(Canvas c,float x,float y,float r,float start,float sweep,int color,float w){
            if(sweep<=0)return;fill(color);p.setStyle(Paint.Style.STROKE);p.setStrokeCap(Paint.Cap.BUTT);p.setStrokeWidth(w);c.drawArc(x-r,y-r,x+r,y+r,start,sweep,false,p);p.setStyle(Paint.Style.FILL);
        }
        private void polygon(Canvas c,int color,float... xy){fill(color);Path path=new Path();path.moveTo(xy[0],xy[1]);for(int i=2;i<xy.length;i+=2)path.lineTo(xy[i],xy[i+1]);path.close();c.drawPath(path,p);}
        private void card(Canvas c,float x,float y,float w,float h){
            RectF q=new RectF(x,y,x+w,y+h);fill(panel);p.setShader(new LinearGradient(x,y,x+w,y+h,night?0xff15202d:0xffffffff,night?0xff06090e:0xffe6edf5,Shader.TileMode.CLAMP));c.drawRoundRect(q,10,10,p);p.setShader(null);p.setColor(edge);p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(1);c.drawRoundRect(q,10,10,p);p.setStyle(Paint.Style.FILL);
        }
        private void tile(Canvas c,float x,float w,String name,String value,String unit){
            card(c,x,374,w,92);label(c,name,x+12,395,14,muted,true,Paint.Align.LEFT);
            mid(c,value,x+w/2,432,value.length()>6?24:34,ink,true);mid(c,unit,x+w/2,448,12,muted,false);
            line(c,x+12,458,x+w-12,458,edge,2);if(!value.equals("—"))line(c,x+12,458,x+w-12,458,blue,2);
        }
        @Override protected void onDraw(Canvas c){
            super.onDraw(c);base=night?0xff000000:0xffffffff;ink=night?0xfff4f8ff:0xff101722;muted=night?0xffb5c9dc:0xff445467;
            blue=night?0xff28c5ff:0xff0065df;red=night?0xffff3851:0xffdb1232;edge=night?0xff34495f:0xffb7c8db;panel=night?0xff0a121b:0xfff1f5fb;
            c.drawColor(base);float k=Math.min(getWidth()/1000f,getHeight()/480f);if(k<=0)return;c.save();c.translate((getWidth()-1000*k)/2,(getHeight()-480*k)/2);c.scale(k,k);
            long now=SystemClock.elapsedRealtime();boolean rpmOk=recording&&rpmEstimate>=0&&now-lastRpmTime<2000;boolean speedOk=recording&&speedEstimate>=0&&now-lastSpeedTime<2000;
            int rev=rpmEstimate,vel=speedEstimate;if(rpmOk){float step=Math.min(1f,Math.max(0.08f,(now-drawTime)/150f));smoothRpm=smoothRpm<0?rev:smoothRpm+(rev-smoothRpm)*step;}else smoothRpm=-1;drawTime=now;
            polygon(c,night?0xff08121f:0xffe7effb,0,0,1000,0,1000,33,390,33,350,55,0,55);
            polygon(c,red,19,12,26,12,13,39,6,39);polygon(c,red,31,12,38,12,25,39,18,39);
            label(c,"HONDA CIVIC FK7",48,30,27,ink,true,Paint.Align.LEFT);label(c,"PERFORMANCE  1.3  /  READ ONLY",48,46,11,muted,false,Paint.Align.LEFT);
            line(c,0,55,350,55,blue,1.8f);line(c,350,55,390,33,blue,1.8f);line(c,390,33,1000,33,blue,1.8f);
            label(c,recording?"● REC":"● STANDBY",977,24,16,recording?(night?0xff4cdea4:0xff087649):muted,true,Paint.Align.RIGHT);
            // Large central dial, shaded surface and segmented tachometer arc.
            float cx=500,cy=251,rad=168;
            fill(panel);p.setShader(new RadialGradient(cx,cy,rad+10,night?new int[]{0xff111b29,0xff020306}:new int[]{0xffffffff,0xffe5edf7},null,Shader.TileMode.CLAMP));c.drawCircle(cx,cy,rad+3,p);p.setShader(null);
            arc(c,cx,cy,rad+10,145,250,edge,1.5f);arc(c,cx,cy,rad,145,250,night?0xff203044:0xffd0dce9,22);
            arc(c,cx,cy,rad,145+250*7/8f,250/8f,red,22);
            if(rpmOk&&smoothRpm>0){float sweep=250*Math.min(1,smoothRpm/8000f);arc(c,cx,cy,rad,145,sweep,night?0xff154b78:0xffa4d5ff,29);arc(c,cx,cy,rad,145,sweep,blue,22);arc(c,cx,cy,rad+8,145,sweep,night?0xffb4edff:0xff004ab0,2);}
            for(int i=0;i<=64;i++){double ang=Math.toRadians(145+250*i/64f);float r1=i%8==0?rad-15:rad-8;line(c,cx+(float)Math.cos(ang)*r1,cy+(float)Math.sin(ang)*r1,cx+(float)Math.cos(ang)*(rad+6),cy+(float)Math.sin(ang)*(rad+6),i>=56?red:(i%8==0?ink:muted),i%8==0?2.4f:0.9f);
            if(i%8==0)mid(c,String.valueOf(i/8),cx+(float)Math.cos(ang)*(rad-32),cy+(float)Math.sin(ang)*(rad-32)+7,22,i>=56?red:ink,true);}
            mid(c,"×1000 RPM",cx,157,15,muted,true);mid(c,speedOk?String.valueOf(vel):"—",cx,252,116,ink,true);
            mid(c,"km/h",cx,277,19,muted,true);mid(c,rpmOk?rev+" RPM":"— RPM",cx,307,28,blue,true);
            polygon(c,panel,419,324,588,324,573,348,404,348);line(c,419,324,588,324,blue,1);line(c,404,348,573,348,blue,1);
            mid(c,"MAX  "+(maxSpeed>=0?maxSpeed:"—"),cx,342,17,ink,true);
            // Boost and gear: not yet decoded; never display fictional readings or a filled scale.
            mid(c,"BOOST",133,83,20,muted,true);arc(c,133,164,74,145,250,edge,15);arc(c,133,164,84,145,250,edge,1);
            for(int i=0;i<=6;i++){double ang=Math.toRadians(145+250*i/6.0);line(c,133+(float)Math.cos(ang)*65,164+(float)Math.sin(ang)*65,133+(float)Math.cos(ang)*80,164+(float)Math.sin(ang)*80,muted,1);}
            mid(c,"—",133,176,49,ink,true);mid(c,"bar",133,198,16,muted,true);mid(c,recording?"ПОИСК СИГНАЛА":"НЕ ПОДТВЕРЖДЁН",133,230,12,muted,false);line(c,25,246,247,246,edge,1);
            mid(c,"GEAR",133,270,16,muted,true);mid(c,"—",133,333,57,ink,true);line(c,62,343,81,286,blue,2);line(c,186,343,205,286,blue,2);
            // Use decoded trip values instead of filling the dashboard with diagnostic counters.
            card(c,747,65,237,88);label(c,"СРЕДНИЙ РАСХОД",761,86,14,muted,true,Paint.Align.LEFT);mid(c,consumption(101,106),865,126,37,ink,true);mid(c,"л/100 км",865,143,12,muted,false);
            card(c,747,163,237,88);label(c,"TRIP A",761,184,15,muted,true,Paint.Align.LEFT);mid(c,tripDistance(),865,224,37,ink,true);mid(c,"км",865,241,12,muted,false);
            card(c,747,261,237,88);label(c,"ЗАПАС ХОДА*",761,282,14,muted,true,Paint.Align.LEFT);mid(c,remaining(),865,322,37,ink,true);mid(c,"км • сверить",865,339,12,muted,false);
            line(c,10,361,990,361,edge,1);
            tile(c,10,155,"BOOST","—","bar");tile(c,175,155,"RPM",rpmOk?String.valueOf(rev):"—","об/мин");tile(c,340,155,"COOLANT","—","°C");tile(c,505,155,"OIL PRESS.","—","bar");tile(c,670,155,"BATTERY","—","V");tile(c,835,155,"CVT TEMP","—","°C");
            c.restore();if(recording&&isShown())postInvalidateDelayed(40);
        }
    }
    private JSONObject row(String type){JSONObject j=new JSONObject();try{j.put("type",type);j.put("unix_ms",System.currentTimeMillis());j.put("elapsed_ms",SystemClock.elapsedRealtime()-started);}catch(JSONException ignored){}return j;}
    private void enqueue(JSONObject j){if(!pending.offer(j.toString()))drops.incrementAndGet();}
    private void note(String type,String value){JSONObject j=row(type);try{j.put("detail",value);}catch(JSONException ignored){}enqueue(j);}
    private String version(String p){try{return getPackageManager().getPackageInfo(p,0).versionName;}catch(Exception e){return "unavailable";}}
    private void begin(){
        if(busy||recording)return;busy=true;status="Подготовка";int g=generation.incrementAndGet();
        synchronized(fuelLock){fuelCheckpoint=0;nextFuelCheckpoint=0;}
        events.set(0);drops.set(0);frames.set(0);live.clear();tripValues.clear();synchronized(parseLock){stream.clear();signals.clear();tempFields.clear();tempEngineStart=0;boostFields.clear();motion.clear();motionAt=0;boostRiseCount=0;rpmEstimate=-1;lastRpmTime=0;speedEstimate=-1;maxSpeed=-1;lastSpeedTime=0;distanceKm=0;observedSeconds=0;lastSpeedExact=-1;shownMaxRpm=-1;}smoothRpm=-1;nextBatterySample=0;androidMv=-1;storageFailed=false;started=SystemClock.elapsedRealtime();
        disk.execute(()->{
            try{
                pending.clear();latestBundle=null;latestBundlePath=null;File dir=new File(getFilesDir(),"logs");if(!dir.exists()&&!dir.mkdirs())throw new IOException("mkdir");
                File[] old=dir.listFiles((d,n)->n.endsWith(".txt"));if(old!=null){Arrays.sort(old,Comparator.comparingLong(File::lastModified));for(int i=0;i<old.length-4;i++)old[i].delete();}
                currentFile=new File(dir,"Civic-CAN-"+new SimpleDateFormat("yyyyMMdd-HHmmss-SSS",Locale.US).format(new Date())+".txt");
                writer=new BufferedOutputStream(new FileOutputStream(currentFile));written=0;
                JSONObject h=row("session");h.put("app","Civic CAN Logger 1.3 Temperature");h.put("model",Build.MODEL);h.put("android",Build.VERSION.RELEASE);h.put("service",version("com.syu.ms"));h.put("can_app",version("com.syu.canbus"));h.put("mode","subscription only; module 7");write(h.toString());writer.flush();
                ui.post(()->{if(generation.get()!=g||isFinishing())return;recording=true;bind(g);});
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
                            if(code>=98&&code<=109&&ints!=null&&ints.length==1)tripValues.put(code,ints[0]);
                            if(code==1019&&ints!=null&&recording&&generation.get()==g)decode(ints,g);
                        }
                    }catch(Exception e){if(recording&&generation.get()==g)note("callback_error",e.getClass().getSimpleName());}
                    if(reply!=null)reply.writeNoException();return true;
                }
            };
            status="Подписка на события…";
            ArrayList<Integer> codes=new ArrayList<>();
            for(int c:new int[]{14,16,1000,1005,1019})codes.add(c);
            for(int c=0;c<128;c++)if(c!=14&&c!=16)codes.add(c);
            for(int c=500;c<=559;c++)codes.add(c);
            for(int c:codes){if(!recording||generation.get()!=g)break;register(c);Thread.sleep(60);}
            if(recording&&generation.get()==g){status="Слушаем CANBUS; подписок: "+subscriptions.size();note("service",status);}
        }catch(Exception e){note("ipc_error",e.getClass().getSimpleName()+": "+e.getMessage());ui.post(()->{if(recording&&generation.get()==g)end("ipc_error");});}
    }
    // Offline decoding of received bytes only, no service calls.
    private void decode(int[] chunk,int g){
        synchronized(parseLock){
            if(!recording||generation.get()!=g)return;
            for(int v:chunk){
                if(v<0||v>255){stream.clear();continue;}
                stream.add(v);
                while(stream.size()>0){
                    if(stream.get(0)!=46){stream.remove(0);continue;}
                    if(stream.size()<3)break;
                    int len=stream.get(2);
                    if(len<1||len>128){stream.remove(0);continue;}
                    int total=len+4;
                    if(stream.size()<total)break;
                    int sum=0;for(int i=1;i<total;i++)sum+=stream.get(i);
                    if((sum&255)!=255){stream.remove(0);continue;}
                    frames.incrementAndGet();
                    if(stream.get(1)==125&&len==3&&stream.get(3)==10){
                        int val=(stream.get(4)+256*stream.get(5))/4;
                        if(val<=10000){rpmEstimate=val;shownMaxRpm=Math.max(shownMaxRpm,val);lastRpmTime=SystemClock.elapsedRealtime();}
                    }
                    if(stream.get(1)==125&&len==5&&stream.get(3)==3){
                        long value=(long)stream.get(4)+256L*stream.get(5)+65536L*stream.get(6)+16777216L*stream.get(7);
                        if(value<=30000){long now=SystemClock.elapsedRealtime();double exact=value/100.0;long dt=now-lastSpeedTime;if(lastSpeedExact>=0&&dt>0&&dt<=2000){distanceKm+=(lastSpeedExact+exact)*0.5*dt/3600000.0;observedSeconds+=dt/1000.0;}lastSpeedExact=exact;speedEstimate=(int)Math.round(exact);maxSpeed=Math.max(maxSpeed,speedEstimate);lastSpeedTime=now;}
                    }
                    observeFrame(len);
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
        if(module!=null&&callback!=null)for(int code:subscriptions){
            Parcel p=Parcel.obtain();try{p.writeInterfaceToken(MOD);p.writeStrongBinder(callback);p.writeInt(code);module.transact(4,p,null,IBinder.FLAG_ONEWAY);}
            catch(Exception ignored){}finally{p.recycle();}
        }subscriptions.clear();module=null;callback=null;
    }
    private void end(String reason){
        if(!busy&&!recording)return;
        if(!recording&&status.startsWith("Остановка"))return;
        recording=false;generation.incrementAndGet();status="Остановка…";note("end",reason);
        ServiceConnection old=connection;boolean wasBound=bound;connection=null;bound=false;
        ipc.execute(()->{unsubscribe();ui.post(()->{
            if(wasBound&&old!=null)try{unbindService(old);}catch(Exception ignored){}
            if(!disk.isShutdown())disk.execute(()->{drain();close();ui.post(()->{busy=false;status="Запись остановлена: "+reason;if(reason.equals("manual")&&foreground&&!isFinishing()&&!isDestroyed()&&latestBundle!=null)offerBundle(latestBundle);});});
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
    private void createBundle(File log)throws Exception{
        File dir=new File(getFilesDir(),"bundles");if(!dir.isDirectory()&&!dir.mkdirs())throw new IOException("mkdir");
        String name=log.getName().replace("Civic-CAN-","Honda-Performance-").replace(".txt",".zip");
        File zip=new File(dir,name),tmp=new File(dir,name+".tmp");
        try(java.util.zip.ZipOutputStream out=new java.util.zip.ZipOutputStream(new BufferedOutputStream(new FileOutputStream(tmp)))){
            out.putNextEntry(new java.util.zip.ZipEntry(log.getName()));
            copyLog(log,out);out.closeEntry();
            out.putNextEntry(new java.util.zip.ZipEntry(log.getName().replace("Civic-CAN-","BOOST-report-")));
            out.write(boostReport().toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));out.closeEntry();
            out.putNextEntry(new java.util.zip.ZipEntry("Temperature-report.txt"));out.write(temperatureReport().toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));out.closeEntry();
            out.putNextEntry(new java.util.zip.ZipEntry("Fuel-history.txt"));out.write(fuelReport().toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));out.closeEntry();
        }catch(Exception e){tmp.delete();throw e;}
        if(!tmp.renameTo(zip)){tmp.delete();throw new IOException("rename");}
        latestBundle=zip;
        try{if(Build.VERSION.SDK_INT>=29){publishBundleUri(zip);latestBundlePath="Download/CivicCAN/"+zip.getName();}else latestBundlePath=savePublic(zip);}catch(Exception e){try{latestBundlePath=copyToDir(zip,getExternalFilesDir("CivicCAN"));}catch(Exception ignored){}}
        File[] old=dir.listFiles((d,n)->n.endsWith(".zip"));
        if(old!=null){Arrays.sort(old,Comparator.comparingLong(File::lastModified));for(int i=0;i<old.length-10;i++)if(!old[i].equals(zip))old[i].delete();}
    }
    private void offerBundle(File zip){
        dialog().setTitle("Пакет логов готов").setMessage(zip.getName()+"\nCAN + BOOST + TEMPERATURE + FUEL, одно вложение.\n"+(latestBundlePath==null?"Сохранён внутри приложения.":latestBundlePath)+"\nДля отправки выберите почтовое приложение.").setNegativeButton("Сохранить на устройстве",(d,w)->keepBundle(zip)).setPositiveButton("Отправить на почту",(d,w)->emailAddress(zip)).show();
    }
    private void keepBundle(File zip){
        if(latestBundlePath!=null&&zip.equals(latestBundle)){Toast.makeText(this,"Сохранено: "+latestBundlePath,Toast.LENGTH_LONG).show();return;}
        if(busy)return;busy=true;disk.execute(()->{
            String path=null;try{path=savePublic(zip);}catch(Exception e){try{path=copyToDir(zip,getExternalFilesDir("CivicCAN"));}catch(Exception ignored){}}
            final String result=path;ui.post(()->{busy=false;if(!isFinishing()&&!isDestroyed())dialog().setTitle(result==null?"ZIP внутри приложения":"Сохранено на устройстве").setMessage(result==null?"Внешнее сохранение недоступно. Архив доступен в меню.":result).setPositiveButton("OK",null).show();});
        });
    }
    private void chooseBundle(){
        if(busy||recording){Toast.makeText(this,"Сначала остановите запись",Toast.LENGTH_SHORT).show();return;}
        File[] list=new File(getFilesDir(),"bundles").listFiles((d,n)->n.endsWith(".zip"));
        if(list==null||list.length==0){Toast.makeText(this,"Нет сохранённых ZIP",Toast.LENGTH_SHORT).show();return;}
        Arrays.sort(list,(x,y)->Long.compare(y.lastModified(),x.lastModified()));
        String[] names=new String[list.length];for(int i=0;i<list.length;i++)names[i]=list[i].getName();
        dialog().setTitle("Выбрать пакет логов").setItems(names,(d,i)->offerBundle(list[i])).show();
    }
    private void emailAddress(File zip){
        if(busy||recording||!zip.isFile())return;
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
        if(busy||recording)return;
        if(Build.VERSION.SDK_INT<29){dialog().setTitle("Отправка вручную").setMessage("Откройте почтовое приложение и приложите ZIP из Download/CivicCAN.").setPositiveButton("OK",null).show();return;}
        busy=true;status="Подготовка вложения…";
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
                busy=false;if(isFinishing()||isDestroyed()||!foreground)return;
                if(attachment==null){dialog().setTitle("Не удалось открыть вложение").setMessage("ZIP сохранён внутри приложения; проверьте доступ к Download/CivicCAN.").setPositiveButton("OK",null).show();return;}
                Intent send=new Intent(Intent.ACTION_SEND).setType("application/zip");
                if(!mail.isEmpty())send.putExtra(Intent.EXTRA_EMAIL,new String[]{mail});
                send.putExtra(Intent.EXTRA_SUBJECT,"Honda Performance — CAN / BOOST / TEMP / FUEL");
                send.putExtra(Intent.EXTRA_TEXT,"Пакет журналов поездки: CAN, BOOST, температуры, история заправок.");
                send.putExtra(Intent.EXTRA_STREAM,attachment);
                send.setClipData(android.content.ClipData.newRawUri("Honda logs",attachment));
                send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                try{startActivity(Intent.createChooser(send,"Выберите почтовое приложение"));status="Пакет подготовлен к отправке";}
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
    private void addFuel(){
        checkpointFuel(true);
        LinearLayout form=new LinearLayout(this);form.setOrientation(1);form.setPadding(dp(20),dp(8),dp(20),dp(8));
        EditText liters=new EditText(this),odo=new EditText(this);
        for(EditText t:new EditText[]{liters,odo}){t.setSingleLine(true);t.setInputType(android.text.InputType.TYPE_CLASS_NUMBER|android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL);}
        liters.setHint("Залито, литров");odo.setHint("Фактический одометр, км");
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
    private void mark(){
        if(!recording)return;String[] m={"Зажигание, мотор выключен","Мотор запущен, холостой ход","Дверь открыта","Дверь закрыта","Климат изменён вручную","Обычное наблюдение"};
        dialog().setTitle("Метка только в журнале").setItems(m,(d,i)->note("marker",m[i])).show();
    }
    private final Runnable tick=this::refresh;
    private void refresh(){
        state.setText(status+"  |  Событий: "+events.get()+"  |  Кодов: "+live.size()+"  |  Потерь: "+drops.get());
        start.setEnabled(!busy);stop.setEnabled(recording||!busy);stop.setText(recording?"СТОП / СОХРАНИТЬ":(busy?"СОХРАНЕНИЕ…":"СОХРАНЁННЫЕ ЛОГИ"));marker.setEnabled(recording);save.setEnabled(!busy);
        sampleAndroidBattery();if(recording&&SystemClock.elapsedRealtime()>=nextFuelCheckpoint){nextFuelCheckpoint=SystemClock.elapsedRealtime()+15000;checkpointFuel(false);}dashboard.invalidate();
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
        if(request==EXPORT && exportFile!=null)saveDirect(exportFile);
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
    @Override protected void onResume(){super.onResume();foreground=true;}
    @Override protected void onStop(){foreground=false;if(recording||(busy&&status.equals("Подготовка")))end("app_background");super.onStop();}
    @Override protected void onDestroy(){ui.removeCallbacks(tick);if(recording||(busy&&status.equals("Подготовка")))end("destroy");ipc.shutdown();disk.execute(()->{drain();close();});disk.shutdown();super.onDestroy();}
}
