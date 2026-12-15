package ru.civiccan.logger;

import android.app.Activity;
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
    private final AtomicLong frames=new AtomicLong();
    private long written;
    private File currentFile, exportFile;
    private BufferedOutputStream writer;
    private ServiceConnection connection;
    private IBinder module;
    private Binder callback;
    private final ArrayList<Integer> subscriptions=new ArrayList<>();
    private TextView state, raw, rpm, speed;
    private Button start, stop, save, marker;
    private int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
    private TextView txt(String s,int size,int color){TextView v=new TextView(this);v.setText(s);v.setTextSize(size);v.setTextColor(color);v.setPadding(dp(6),dp(3),dp(6),dp(3));return v;}
    private Button btn(String s,Runnable r){Button b=new Button(this);b.setText(s);b.setAllCaps(false);b.setOnClickListener(v->r.run());return b;}
    @Override public void onCreate(Bundle b){
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        LinearLayout root=new LinearLayout(this);root.setOrientation(1);root.setBackgroundColor(0xff111217);root.setPadding(dp(12),dp(6),dp(12),dp(6));
        root.addView(txt("CIVIC CAN LOGGER 0.5  /  READ ONLY",22,0xffff495a));
        state=txt("",14,0xffbec2ce);root.addView(state);
        LinearLayout nav=new LinearLayout(this);
        start=btn("Начать запись",this::begin);stop=btn("Стоп",()->end("manual"));marker=btn("Отметка",this::mark);save=btn("Сохранить TXT",this::export);
        for(Button v:new Button[]{start,stop,marker,save})nav.addView(v,new LinearLayout.LayoutParams(0,-2,1));root.addView(nav);
        LinearLayout m=new LinearLayout(this);
        rpm=txt("RPM (тест): —",18,0xffffffff);speed=txt("Время записи: —",18,0xffffffff);
        m.addView(rpm,new LinearLayout.LayoutParams(0,-2,1));m.addView(speed,new LinearLayout.LayoutParams(0,-2,1));root.addView(m);
        root.addView(txt("Только запись. Наддув и температуры пока не расшифрованы. Не управляйте приложением в движении.",14,0xffbec2ce));
        ScrollView sc=new ScrollView(this);raw=txt("Нет данных",14,0xffeeeeee);sc.addView(raw);root.addView(sc,new LinearLayout.LayoutParams(-1,0,1));setContentView(root);
        disk.scheduleWithFixedDelay(this::drain,0,500,TimeUnit.MILLISECONDS);refresh();
    }
    private JSONObject row(String type){JSONObject j=new JSONObject();try{j.put("type",type);j.put("unix_ms",System.currentTimeMillis());j.put("elapsed_ms",SystemClock.elapsedRealtime()-started);}catch(JSONException ignored){}return j;}
    private void enqueue(JSONObject j){if(!pending.offer(j.toString()))drops.incrementAndGet();}
    private void note(String type,String value){JSONObject j=row(type);try{j.put("detail",value);}catch(JSONException ignored){}enqueue(j);}
    private String version(String p){try{return getPackageManager().getPackageInfo(p,0).versionName;}catch(Exception e){return "unavailable";}}
    private void begin(){
        if(busy||recording)return;busy=true;status="Подготовка";int g=generation.incrementAndGet();
        events.set(0);drops.set(0);frames.set(0);live.clear();synchronized(parseLock){stream.clear();rpmEstimate=-1;lastRpmTime=0;}storageFailed=false;started=SystemClock.elapsedRealtime();
        disk.execute(()->{
            try{
                pending.clear();File dir=new File(getFilesDir(),"logs");if(!dir.exists()&&!dir.mkdirs())throw new IOException("mkdir");
                File[] old=dir.listFiles((d,n)->n.endsWith(".txt"));if(old!=null){Arrays.sort(old,Comparator.comparingLong(File::lastModified));for(int i=0;i<old.length-4;i++)old[i].delete();}
                currentFile=new File(dir,"Civic-CAN-"+new SimpleDateFormat("yyyyMMdd-HHmmss-SSS",Locale.US).format(new Date())+".txt");
                writer=new BufferedOutputStream(new FileOutputStream(currentFile));written=0;
                JSONObject h=row("session");h.put("app","Civic CAN Logger 0.5");h.put("model",Build.MODEL);h.put("android",Build.VERSION.RELEASE);h.put("service",version("com.syu.ms"));h.put("can_app",version("com.syu.canbus"));h.put("mode","subscription only; module 7");write(h.toString());writer.flush();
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
                        if(val<=10000){rpmEstimate=val;lastRpmTime=SystemClock.elapsedRealtime();}
                    }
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
        try{JSONObject j=row("summary");j.put("events",events.get());j.put("frames_checked",frames.get());j.put("dropped",drops.get());j.put("storage_error",storageFailed);write(j.toString());}catch(Exception ignored){}
        try{writer.close();}catch(Exception ignored){}writer=null;
    }
    private void mark(){
        if(!recording)return;String[] m={"Зажигание, мотор выключен","Мотор запущен, холостой ход","Дверь открыта","Дверь закрыта","Климат изменён вручную","Обычное наблюдение"};
        new android.app.AlertDialog.Builder(this).setTitle("Метка только в журнале").setItems(m,(d,i)->note("marker",m[i])).show();
    }
    private final Runnable tick=this::refresh;
    private void refresh(){
        state.setText(status+"  |  Событий: "+events.get()+"  |  Кодов: "+live.size()+"  |  Потерь: "+drops.get());
        start.setEnabled(!busy);stop.setEnabled(recording);marker.setEnabled(recording);save.setEnabled(!busy);
        rpm.setText("RPM (тест): "+(recording&&rpmEstimate>=0&&SystemClock.elapsedRealtime()-lastRpmTime<2000?rpmEstimate+" об/мин":"—"));
        speed.setText("Время записи: "+(recording?(SystemClock.elapsedRealtime()-started)/1000+" с":"—")+" | Пакетов: "+frames.get());
        raw.setText(recording?"Идёт запись входящих событий. Не отвлекайтесь от дороги.":"После парковки нажмите «Сохранить TXT».");
        if(recording&&SystemClock.elapsedRealtime()-started>DURATION)end("time_limit");ui.postDelayed(tick,500);
    }
    private void export(){
        if(busy)return;
        File[] fs=new File(getFilesDir(),"logs").listFiles((d,n)->n.endsWith(".txt"));
        if(fs==null||fs.length==0){Toast.makeText(this,"Нет записей",Toast.LENGTH_SHORT).show();return;}
        Arrays.sort(fs,(x,y)->Long.compare(y.lastModified(),x.lastModified()));
        String[] names=new String[fs.length];for(int i=0;i<fs.length;i++)names[i]=fs[i].getName();
        new android.app.AlertDialog.Builder(this).setTitle("Сохранить журнал в Download").setItems(names,(d,i)->{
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
            v.put(android.provider.MediaStore.MediaColumns.MIME_TYPE,"text/plain");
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
                new android.app.AlertDialog.Builder(this).setTitle(result==null?"Не удалось экспортировать":"TXT сохранён")
                    .setMessage(result==null?"Исходный журнал сохранён внутри приложения. "+problem:result+"\n\nОткрой обычный файловый менеджер и скопируй файл на флешку.")
                    .setPositiveButton("OK",null).show();
            });
        });
    }
    @Override protected void onStop(){if(recording||(busy&&status.equals("Подготовка")))end("app_background");super.onStop();}
    @Override protected void onDestroy(){ui.removeCallbacks(tick);if(recording||(busy&&status.equals("Подготовка")))end("destroy");ipc.shutdown();disk.execute(()->{drain();close();});disk.shutdown();super.onDestroy();}
}
