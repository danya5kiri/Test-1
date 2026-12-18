package ru.civiccan.logger;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import org.vosk.Model;
import org.vosk.Recognizer;
import org.json.JSONObject;
import java.io.*;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.*;

/** Russian on-device recognition. No audio files, no cloud speech service. */
final class HondaOfflineVoice {
    interface Listener {
        void status(String message);
        void result(String text);
        void error(String message);
    }
    private final File root, modelDir;
    private final Handler ui=new Handler(Looper.getMainLooper());
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final AtomicInteger generation=new AtomicInteger();
    private volatile AudioRecord activeRecord;
    private volatile boolean closed=false,installing=false,listening=false;
    HondaOfflineVoice(Context c){root=new File(c.getFilesDir(),"voice-models");modelDir=new File(root,"vosk-model-small-ru-0.22");}
    boolean ready(){return new File(modelDir,"am/final.mdl").isFile()&&new File(modelDir,"conf/model.conf").isFile();}
    boolean installing(){return installing;}
    boolean listening(){return listening;}
    private String error(Throwable e){return e instanceof LinkageError?"Голосовой движок несовместим с этой архитектурой Android.":e instanceof IOException&&e.getMessage()!=null?e.getMessage():"Не удалось открыть микрофон или модель ("+e.getClass().getSimpleName()+").";}
    private void callback(int id,Runnable r){ui.post(()->{if(!closed&&generation.get()==id)r.run();});}
    void install(Listener l){
        if(closed||installing||listening)return;
        if(ready()){l.result("");return;}
        installing=true;int id=generation.get();
        worker.execute(()->{
            File stage=new File(root,"staging-"+UUID.randomUUID()),zip=new File(stage,"model.zip");
            try{
                if(!stage.mkdirs())throw new IOException("Нет папки голосовых моделей");
                callback(id,()->l.status("Загружаю русский голосовой пакет • около 45 МБ"));
                HondaReleaseClient.fetchVoicePack(zip);
                callback(id,()->l.status("Распаковываю локальную модель…"));
                File unpack=new File(stage,"unpacked");if(!unpack.mkdir())throw new IOException("Нет папки модели");
                String prefix=unpack.getCanonicalPath()+File.separator;
                long total=0;int files=0;
                try(ZipInputStream in=new ZipInputStream(new BufferedInputStream(new FileInputStream(zip)))){
                    ZipEntry e;byte[] b=new byte[32768];
                    while((e=in.getNextEntry())!=null){
                        if(Thread.currentThread().isInterrupted())throw new IOException("Установка прервана");
                        if(++files>4000)throw new IOException("Слишком много файлов модели");
                        File out=new File(unpack,e.getName());
                        if(!out.getCanonicalPath().startsWith(prefix))throw new IOException("Недопустимый путь модели");
                        if(e.isDirectory()){if(!out.isDirectory()&&!out.mkdirs())throw new IOException("Папка модели");continue;}
                        File parent=out.getParentFile();if(!parent.isDirectory()&&!parent.mkdirs())throw new IOException("Папка модели");
                        try(OutputStream os=new FileOutputStream(out)){int n;while((n=in.read(b))!=-1){total+=n;if(total>220L*1024*1024)throw new IOException("Модель превышает лимит");os.write(b,0,n);}}
                    }
                }
                File extracted=new File(unpack,modelDir.getName());
                if(!new File(extracted,"am/final.mdl").isFile()||!new File(extracted,"conf/model.conf").isFile())throw new IOException("Неполный голосовой пакет");
                if(!ready()&&!extracted.renameTo(modelDir))throw new IOException("Не удалось сохранить модель");
                callback(id,()->l.result(""));
            }catch(Throwable e){final String m=error(e);callback(id,()->l.error(m));}
            finally{installing=false;removeStage(stage);}
        });
    }
    private void removeStage(File file){if(file.isDirectory()){File[] members=file.listFiles();if(members!=null)for(File f:members)removeStage(f);}file.delete();}
    private AudioRecord openMic(int rate,int bytes)throws IOException{
        int[] sources={MediaRecorder.AudioSource.VOICE_RECOGNITION,MediaRecorder.AudioSource.MIC};
        for(int source:sources){AudioRecord r=null;try{r=new AudioRecord(source,rate,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT,bytes);if(r.getState()==AudioRecord.STATE_INITIALIZED)return r;}catch(Exception ignored){}if(r!=null)try{r.release();}catch(Exception ignored){}}
        throw new IOException("Микрофон не открылся. Проверьте разрешение и другое приложение записи.");
    }
    void listen(Listener l){
        if(closed||installing||listening)return;
        if(!ready()){l.error("Установите русский голосовой пакет.");return;}
        listening=true;int id=generation.incrementAndGet();
        worker.execute(()->{
            AudioRecord mic=null;Model model=null;Recognizer rec=null;
            try{
                callback(id,()->l.status("Загружаю локальное распознавание…"));
                model=new Model(modelDir.getAbsolutePath());rec=new Recognizer(model,16000f);
                if(generation.get()!=id||closed)return;
                int min=AudioRecord.getMinBufferSize(16000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT);
                if(min<=0)throw new IOException("Микрофон не поддерживает 16 кГц");
                mic=openMic(16000,Math.max(min*2,8192));activeRecord=mic;
                if(generation.get()!=id||closed)return;
                mic.startRecording();if(mic.getRecordingState()!=AudioRecord.RECORDSTATE_RECORDING)throw new IOException("Микрофон не начал запись");
                callback(id,()->l.status("Слушаю • офлайн"));
                short[] buffer=new short[1600];long end=SystemClock.elapsedRealtime()+12000;String text="";
                while(!closed&&generation.get()==id&&SystemClock.elapsedRealtime()<end){
                    int n=mic.read(buffer,0,buffer.length);if(n<0)throw new IOException("Ошибка чтения микрофона");
                    if(n>0&&rec.acceptWaveForm(buffer,n)){text=new JSONObject(rec.getResult()).optString("text","").trim();if(!text.isEmpty())break;}
                }
                if(generation.get()!=id||closed)return;
                if(text.isEmpty())text=new JSONObject(rec.getFinalResult()).optString("text","").trim();
                final String result=text;
                if(result.isEmpty())callback(id,()->l.error("Команда не распознана. Попробуйте ещё раз."));
                else callback(id,()->l.result(result));
            }catch(Throwable e){final String m=error(e);callback(id,()->l.error(m));}
            finally{activeRecord=null;if(mic!=null){try{mic.stop();}catch(Exception ignored){}try{mic.release();}catch(Exception ignored){}}if(rec!=null)try{rec.close();}catch(Exception ignored){}if(model!=null)try{model.close();}catch(Exception ignored){}listening=false;}
        });
    }
    void cancel(){generation.incrementAndGet();AudioRecord r=activeRecord;if(r!=null)try{r.stop();}catch(Exception ignored){}}
    void close(){closed=true;cancel();worker.shutdownNow();}
}
