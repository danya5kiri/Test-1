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
    private Button menu, theme;
    private LinearLayout root;
    private final TreeMap<String,Signal> signals=new TreeMap<>();
    private static final String[] PACKAGES={"com.syu.canbus","com.syu.ms","com.syu.carinfo"};
    private final AtomicLong frames=new AtomicLong();
    private long written;
    private File currentFile, exportFile;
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
        start=btn("Начать запись",this::begin);stop=btn("Стоп",()->end("manual"));marker=btn("Отметка",this::mark);save=btn("Сохранить TXT",this::export);
        menu=btn("Журналы / статистика",this::showMenu);
        theme=btn(night?"НОЧЬ":"ДЕНЬ",()->{night=!night;getPreferences(MODE_PRIVATE).edit().putBoolean("night",night).apply();applyPalette();});
        for(Button v:new Button[]{menu,theme}){
            v.setTextColor(0xffe6f4ff);v.setTextSize(13);v.setMinHeight(0);v.setMinimumHeight(0);
            android.graphics.drawable.GradientDrawable bg=new android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,new int[]{0xff223347,0xff101a29});bg.setCornerRadius(dp(7));bg.setStroke(dp(1),0xff38516c);v.setBackground(bg);
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(0,dp(38),v==menu?3:1);lp.setMargins(dp(3),0,dp(3),0);nav.addView(v,lp);
        }
        root.addView(nav);setContentView(root);applyPalette();
        disk.scheduleWithFixedDelay(this::drain,0,500,TimeUnit.MILLISECONDS);refresh();
        if(b==null)begin();
    }
    private void applyPalette(){
        root.setBackgroundColor(night?0xff000000:0xffffffff);
        theme.setText(night?"НОЧЬ • сменить":"ДЕНЬ • сменить");
        for(Button v:new Button[]{menu,theme}){
            v.setTextColor(night?0xffd9e8f7:0xff162534);
            android.graphics.drawable.GradientDrawable bg=new android.graphics.drawable.GradientDrawable();
            bg.setColor(night?0xff101010:0xffedf3f8);
            bg.setCornerRadius(dp(7));bg.setStroke(dp(1),night?0xff39444f:0xffa4b7ca);v.setBackground(bg);
        }
        dashboard.invalidate();
    }
    private android.app.AlertDialog.Builder dialog(){return new android.app.AlertDialog.Builder(this,night?android.app.AlertDialog.THEME_DEVICE_DEFAULT_DARK:android.app.AlertDialog.THEME_DEVICE_DEFAULT_LIGHT);}
    private void immersive(){getWindow().getDecorView().setSystemUiVisibility(5894);}
    @Override public void onWindowFocusChanged(boolean focus){super.onWindowFocusChanged(focus);if(focus)immersive();}
    private void showMenu(){
        String[] items={"Начать запись","Стоп записи","Сохранить TXT","Статистика поездки","Отметка в журнале","CAN Intelligence","Эталон с приборки","Экспорт APK TEYES","Выйти"};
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
              if(i==8)finish();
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
    private void observeFrame(int len){
        long now=SystemClock.elapsedRealtime();
        int r=lastRpmTime>0&&now-lastRpmTime<1000?rpmEstimate:-1;
        int sp=lastSpeedTime>0&&now-lastSpeedTime<1000?speedEstimate:-1;
        int type=stream.get(1),sub=stream.get(3);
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
        String[] labels={"Пробег общий (км)","Запас хода (км)","Топливо (%)","Топливо (л)","Средний расход (л/100 км)","Мгновенный расход (л/100 км)","Напряжение (В)","Температура ОЖ (°C)","Наддув (bar)","Наддув (kPa)","Положение селектора (P/R/N/D/S)"};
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
    // Render only: this view has no vehicle IPC or touch controls.
    private final class Dashboard extends View {
        private final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Typeface normal=Typeface.create("sans-serif",Typeface.NORMAL);
        private final Typeface bold=Typeface.create("sans-serif-condensed",Typeface.BOLD);
        private int white=0xfff0f7ff, muted=0xffb3c9df, blue=0xff49c8ff, dim=0xff23354a;
        Dashboard(){super(MainActivity.this);setContentDescription("Honda Performance: experimental speed and RPM display");}
        private void textAt(Canvas c,String s,float x,float y,float size,int color,boolean heavy,Paint.Align align){
            p.setShader(null);p.setStyle(Paint.Style.FILL);p.setColor(color);p.setTypeface(heavy?bold:normal);p.setTextSize(size);p.setTextAlign(align);c.drawText(s,x,y,p);
        }
        private void center(Canvas c,String s,float x,float y,float size,int color,boolean heavy){textAt(c,s,x,y,size,color,heavy,Paint.Align.CENTER);}
        private void panel(Canvas c,float x,float y,float w,float h){
            RectF r=new RectF(x,y,x+w,y+h);p.setStyle(Paint.Style.FILL);p.setColor(night?(w>900?0xff000000:0xff090909):(w>900?0xffffffff:0xfff5f8fb));c.drawRoundRect(r,12,12,p);p.setShader(null);
            p.setColor(night?0xff303840:0xffb7c8d8);p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(1.2f);c.drawRoundRect(r,12,12,p);p.setStyle(Paint.Style.FILL);
        }
        private void line(Canvas c,float x,float y,float xx,float yy,int color,float w){
            p.setShader(null);p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(w);p.setColor(color);c.drawLine(x,y,xx,yy,p);p.setStyle(Paint.Style.FILL);
        }
        private void arc(Canvas c,float x,float y,float r,float start,float sweep,int color,float w){
            p.setShader(null);p.setStyle(Paint.Style.STROKE);p.setStrokeCap(Paint.Cap.ROUND);p.setStrokeWidth(w);p.setColor(color);c.drawArc(x-r,y-r,x+r,y+r,start,sweep,false,p);p.setStyle(Paint.Style.FILL);
        }
        private void dot(Canvas c,float x,float y,float r,int color){p.setShader(null);p.setStyle(Paint.Style.FILL);p.setColor(color);c.drawCircle(x,y,r,p);}
        private void tile(Canvas c,float x,float y,float w,String label,String value,String unit){
            panel(c,x,y,w,74);center(c,label,x+w/2,y+18,12,muted,false);center(c,value,x+w/2,y+46,27,white,true);center(c,unit,x+w/2,y+63,11,muted,false);
            line(c,x+12,y+73,x+w-12,y+73,0xff2475a9,2);
        }
        @Override protected void onDraw(Canvas c){
            super.onDraw(c);
            white=night?0xffe6eef7:0xff102034;muted=night?0xff9aabba:0xff40556a;blue=night?0xff56bfff:0xff005cae;dim=night?0xff29343e:0xffc4d6e5;
            c.drawColor(night?0xff000000:0xffffffff);
            float scale=Math.min(getWidth()/1000f,getHeight()/448f);
            if(scale<=0)return;c.save();c.translate((getWidth()-1000*scale)/2,(getHeight()-448*scale)/2);c.scale(scale,scale);
            long now=SystemClock.elapsedRealtime();boolean rpmOk=recording&&rpmEstimate>=0&&now-lastRpmTime<2000;boolean speedOk=recording&&speedEstimate>=0&&now-lastSpeedTime<2000;
            int rev=rpmEstimate,vel=speedEstimate;
            if(rpmOk){float step=Math.min(1f,Math.max(0.08f,(now-drawTime)/150f));smoothRpm=smoothRpm<0?rev:smoothRpm+(rev-smoothRpm)*step;}else smoothRpm=-1;drawTime=now;
            panel(c,4,4,992,440);
            line(c,20,50,980,50,night?0xff245d84:0xffb5ccde,2);
            textAt(c,"//",25,30,25,0xffff4358,true,Paint.Align.LEFT);
            textAt(c,"HONDA CIVIC FK7",58,32,28,white,true,Paint.Align.LEFT);
            textAt(c,"PERFORMANCE  /  v0.9",58,44,10,muted,false,Paint.Align.LEFT);
            textAt(c,"RAISE  /  READ ONLY",975,29,14,muted,true,Paint.Align.RIGHT);
            for(int i=0;i<8;i++){int color=night?0xff263648:0xffd1dde7;if(rpmOk&&rev>=(i+1)*1000)color=i<5?blue:(i==5?0xffffc35a:0xffff4d62);dot(c,414+i*24,24,6,color);}
            // Main combined speed / RPM dial. Scale is illustrative, not a shift recommendation.
            float cx=500,cy=244,rad=166;
            arc(c,cx,cy,rad,155,230,night?0xff26384e:0xffd2dfe9,21);
            arc(c,cx,cy,rad+12,155,230,night?0xff344a60:0xff8ba3bb,1.4f);
            arc(c,cx,cy,rad,155+230*7/8f,230/8f,night?0xff9a3548:0xffc52f48,21);
            if(rpmOk){float f=Math.max(0,Math.min(1,smoothRpm/8000f));if(f>0){arc(c,cx,cy,rad,155,230*f,night?0xff173749:0xffc9e6fa,29);arc(c,cx,cy,rad,155,230*f,blue,21);}}
            for(int i=0;i<=40;i++){
                double ang=Math.toRadians(155+230*i/40f);float r1=i%5==0?146:153;
                line(c,cx+(float)Math.cos(ang)*r1,cy+(float)Math.sin(ang)*r1,cx+(float)Math.cos(ang)*164,cy+(float)Math.sin(ang)*164,i%5==0?white:muted,i%5==0?2:1);
                if(i%5==0)center(c,String.valueOf(i/5),cx+(float)Math.cos(ang)*132,cy+(float)Math.sin(ang)*132+5,18,white,true);
            }
            center(c,"x1000 RPM",cx,159,14,muted,true);
            center(c,speedOk?String.valueOf(vel):"—",cx,253,118,white,true);
            center(c,"KM/H",cx,278,19,muted,true);
            center(c,rpmOk?rev+" RPM":"— RPM",cx,310,29,blue,true);
            center(c,"MAX "+(maxSpeed>=0?maxSpeed+" km/h":"—"),cx,334,14,muted,true);
            // Unknown values deliberately remain unavailable.
            panel(c,22,65,247,174);
            arc(c,145,153,59,145,250,dim,9);
            center(c,"BOOST",145,104,15,muted,true);center(c,"—",145,166,43,white,true);
            center(c,"BAR",145,186,12,muted,false);center(c,"НЕТ ДАННЫХ",145,224,11,muted,false);
            panel(c,22,250,247,94);center(c,"GEAR / ПЕРЕДАЧА",145,273,13,muted,true);center(c,"—",145,318,38,white,true);
            panel(c,731,65,247,83);center(c,"CAN LOGGING",854,86,13,muted,true);
            dot(c,762,110,5,recording?(night?0xff48cfa1:0xff087649):muted);center(c,recording?"REC":"STANDBY",854,117,25,recording?(night?0xff48cfa1:0xff087649):white,true);center(c,recording?((now-started)/1000)+" сек.":"Ожидание",854,136,11,muted,false);
            panel(c,731,158,247,83);center(c,"VALID FRAMES",854,179,13,muted,true);center(c,String.valueOf(frames.get()),854,212,29,white,true);center(c,"DROP: "+drops.get(),854,230,11,muted,false);
            panel(c,731,251,247,93);center(c,"FUEL / ТОПЛИВО",854,274,13,muted,true);center(c,"— %",854,310,30,white,true);center(c,"НЕТ ДАННЫХ",854,330,11,muted,false);
            tile(c,22,358,150,"BOOST","—","BAR");tile(c,183,358,150,"ENGINE",rpmOk?String.valueOf(rev):"—","RPM");
            tile(c,344,358,150,"COOLANT","—","°C");tile(c,505,358,150,"OIL PRESS.","—","BAR");tile(c,666,358,150,"BATTERY","—","V");tile(c,827,358,151,"CVT TEMP","—","°C");
            c.restore();if(recording&&isShown())postInvalidateDelayed(40);
        }
    }
    private JSONObject row(String type){JSONObject j=new JSONObject();try{j.put("type",type);j.put("unix_ms",System.currentTimeMillis());j.put("elapsed_ms",SystemClock.elapsedRealtime()-started);}catch(JSONException ignored){}return j;}
    private void enqueue(JSONObject j){if(!pending.offer(j.toString()))drops.incrementAndGet();}
    private void note(String type,String value){JSONObject j=row(type);try{j.put("detail",value);}catch(JSONException ignored){}enqueue(j);}
    private String version(String p){try{return getPackageManager().getPackageInfo(p,0).versionName;}catch(Exception e){return "unavailable";}}
    private void begin(){
        if(busy||recording)return;busy=true;status="Подготовка";int g=generation.incrementAndGet();
        events.set(0);drops.set(0);frames.set(0);live.clear();synchronized(parseLock){stream.clear();signals.clear();rpmEstimate=-1;lastRpmTime=0;speedEstimate=-1;maxSpeed=-1;lastSpeedTime=0;distanceKm=0;observedSeconds=0;lastSpeedExact=-1;shownMaxRpm=-1;}smoothRpm=-1;nextBatterySample=0;androidMv=-1;storageFailed=false;started=SystemClock.elapsedRealtime();
        disk.execute(()->{
            try{
                pending.clear();File dir=new File(getFilesDir(),"logs");if(!dir.exists()&&!dir.mkdirs())throw new IOException("mkdir");
                File[] old=dir.listFiles((d,n)->n.endsWith(".txt"));if(old!=null){Arrays.sort(old,Comparator.comparingLong(File::lastModified));for(int i=0;i<old.length-4;i++)old[i].delete();}
                currentFile=new File(dir,"Civic-CAN-"+new SimpleDateFormat("yyyyMMdd-HHmmss-SSS",Locale.US).format(new Date())+".txt");
                writer=new BufferedOutputStream(new FileOutputStream(currentFile));written=0;
                JSONObject h=row("session");h.put("app","Civic CAN Logger 0.9");h.put("model",Build.MODEL);h.put("android",Build.VERSION.RELEASE);h.put("service",version("com.syu.ms"));h.put("can_app",version("com.syu.canbus"));h.put("mode","subscription only; module 7");write(h.toString());writer.flush();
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
            if(!disk.isShutdown())disk.execute(()->{drain();close();ui.post(()->{busy=false;status="Запись остановлена: "+reason;});});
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
        try{write(signalReport().toString());}catch(Exception ignored){}
        try{JSONObject j=row("summary");j.put("events",events.get());j.put("frames_checked",frames.get());synchronized(parseLock){j.put("distance_km_estimate",distanceKm);j.put("speed_observed_seconds",observedSeconds);j.put("max_speed_estimate",maxSpeed);j.put("max_rpm_estimate",shownMaxRpm);}j.put("dropped",drops.get());j.put("storage_error",storageFailed);write(j.toString());}catch(Exception ignored){}
        try{writer.close();}catch(Exception ignored){}writer=null;
    }
    private void mark(){
        if(!recording)return;String[] m={"Зажигание, мотор выключен","Мотор запущен, холостой ход","Дверь открыта","Дверь закрыта","Климат изменён вручную","Обычное наблюдение"};
        dialog().setTitle("Метка только в журнале").setItems(m,(d,i)->note("marker",m[i])).show();
    }
    private final Runnable tick=this::refresh;
    private void refresh(){
        state.setText(status+"  |  Событий: "+events.get()+"  |  Кодов: "+live.size()+"  |  Потерь: "+drops.get());
        start.setEnabled(!busy);stop.setEnabled(recording);marker.setEnabled(recording);save.setEnabled(!busy);
        sampleAndroidBattery();dashboard.invalidate();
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
    @Override protected void onStop(){if(recording||(busy&&status.equals("Подготовка")))end("app_background");super.onStop();}
    @Override protected void onDestroy(){ui.removeCallbacks(tick);if(recording||(busy&&status.equals("Подготовка")))end("destroy");ipc.shutdown();disk.execute(()->{drain();close();});disk.shutdown();super.onDestroy();}
}
