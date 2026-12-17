package ru.civiccan.logger;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import org.json.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.*;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;

/** Opt-in uploader. No vehicle interfaces, no embedded credentials, no remote commands. */
final class HondaCloudSync {
    private static final String REPO="danya5kiri/Honda-Performance-Logs";
    private static final String ROOT="https://api.github.com/repos/"+REPO;
    private static final String ALIAS="honda_cloud_sync_v1";
    private static final int PART=512*1024, MAX_ARCHIVE=64*1024*1024;
    private static final long MAX_QUEUE=256L*1024*1024;
    private final SharedPreferences prefs;
    private final File queue;
    private final ScheduledExecutorService worker=Executors.newSingleThreadScheduledExecutor();
    private volatile String status="OFF";
    private volatile int generation;
    private volatile String lastError="";
    HondaCloudSync(Context c){
        Context app=c.getApplicationContext();
        prefs=app.getSharedPreferences("honda_cloud_v1",Context.MODE_PRIVATE);
        queue=new File(app.getFilesDir(),"cloud-queue");
        worker.scheduleWithFixedDelay(this::flush,2,60,TimeUnit.SECONDS);
    }
    boolean enabled(){return prefs.getBoolean("enabled",false);}
    String status(){return status+" | pending: "+pending().length+(lastError.isEmpty()?"":"\n"+lastError);}
    private File[] pending(){
        File[] f=queue.listFiles((d,n)->n.matches("[0-9a-f]{64}\\.zip"));
        if(f==null)return new File[0];Arrays.sort(f,Comparator.comparingLong(File::lastModified));return f;
    }
    private javax.crypto.SecretKey key()throws Exception{
        KeyStore ks=KeyStore.getInstance("AndroidKeyStore");ks.load(null);
        java.security.Key k=ks.getKey(ALIAS,null);
        if(k instanceof javax.crypto.SecretKey)return (javax.crypto.SecretKey)k;
        KeyGenerator kg=KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore");
        kg.init(new KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_ENCRYPT|KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setRandomizedEncryptionRequired(true).build());
        return kg.generateKey();
    }
    // Called on the worker, not UI. The token must be entered on the device.
    void configure(String token,java.util.function.Consumer<String> done){
        if(worker.isShutdown()){done.accept("Cloud worker stopped");return;}
        worker.execute(()->{
            String stage="TOKEN";
            try{
                if(token==null||!token.matches("github_pat_[A-Za-z0-9_]{20,500}"))throw new IOException("TOKEN_FORMAT");
                stage="PUBLIC HTTPS";publicProbe();
                stage="HTTPS / REPOSITORY";verifyPrivate(token);
                stage="CONTENTS READ";request("GET","/contents/sync-protocol.md?ref=main",token,null,false);
                stage="ANDROID KEYSTORE";
                Cipher c=Cipher.getInstance("AES/GCM/NoPadding");c.init(Cipher.ENCRYPT_MODE,key());
                byte[] encrypted=c.doFinal(token.getBytes(StandardCharsets.UTF_8));
                if(!prefs.edit().putString("iv",Base64.encodeToString(c.getIV(),Base64.NO_WRAP)).putString("credential",Base64.encodeToString(encrypted,Base64.NO_WRAP)).putBoolean("enabled",true).commit())throw new IOException("Не удалось сохранить настройки");
                generation++;lastError="";status="READY";done.accept(null);flush();
            }catch(Exception e){lastError=diagnostic(stage,e);status="AUTH ERROR";done.accept(lastError);}
        });
    }
    void disable(){generation++;prefs.edit().remove("iv").remove("credential").putBoolean("enabled",false).commit();lastError="";status="OFF";}
    // Only controlled diagnostic text: never display server bodies, URLs, credentials or exception messages.
    private void publicProbe()throws Exception{
        HttpURLConnection c=(HttpURLConnection)new URL("https://api.github.com/").openConnection();
        c.setInstanceFollowRedirects(false);c.setConnectTimeout(12000);c.setReadTimeout(15000);
        c.setRequestProperty("User-Agent","Honda-Performance");c.setRequestProperty("Connection","close");
        try{
            int code=c.getResponseCode();if(code!=200)throw new IOException("GitHub HTTP "+code);
            try(InputStream in=c.getInputStream()){read(in,128*1024);}
        }finally{c.disconnect();}
    }
    void testNetwork(java.util.function.Consumer<String> done){
        if(worker.isShutdown()){done.accept("Worker stopped");return;}
        worker.execute(()->{
            try{publicProbe();done.accept("PUBLIC HTTPS: OK (HTTP 200). Доступ к интернету из Honda Performance подтверждён.");}
            catch(Exception e){lastError=diagnostic("PUBLIC HTTPS",e);done.accept(lastError);}
        });
    }
    private String diagnostic(String stage,Exception e){
        String m=e.getMessage()==null?"":e.getMessage();
        if("TOKEN_FORMAT".equals(m))return stage+": неполный или некорректный fine-grained PAT. Введите новый ключ целиком, без пробелов.";
        if(m.matches("GitHub HTTP [0-9]{3}")){
            String code=m.substring(m.length()-3);
            String hint="Проверьте интернет и настройки GitHub.";
            if("401".equals(code))hint="Ключ отклонён: отозван, истёк либо введён неверно.";
            if("403".equals(code))hint="Доступ запрещён или лимит API. Проверьте Contents: Read and write, статус токена.";
            if("404".equals(code))hint="Репозиторий или файл недоступен этому токену. Проверьте выбор Honda-Performance-Logs.";
            if("409".equals(code)||"422".equals(code))hint="Конфликт записи или правила ветки main.";
            if("429".equals(code))hint="Лимит GitHub. Повторите позднее.";
            return stage+": HTTP "+code+" — "+hint;
        }
        if(e instanceof java.net.UnknownHostException)return stage+": DNS — TEYES не разрешает api.github.com.";
        if(e instanceof java.net.SocketTimeoutException)return stage+": TIMEOUT — GitHub не ответил вовремя.";
        if(e instanceof javax.net.ssl.SSLException)return stage+": TLS — проверьте дату, время и сертификаты Android. "+e.getClass().getSimpleName();
        if(e instanceof java.net.SocketException||e instanceof java.net.NoRouteToHostException||e instanceof java.net.ConnectException){
            StringBuilder details=new StringBuilder();Throwable x=e;for(int i=0;x!=null&&i<6;i++,x=x.getCause()){details.append(" ").append(x.getMessage());}
            String q=details.toString().toUpperCase(Locale.ROOT);
            String code="SOCKET";String hint="Сетевой сбой Android. Попробуйте другую сеть и перезапуск приложения.";
            if(q.contains("EACCES")||q.contains("EPERM")||q.contains("PERMISSION DENIED")||q.contains("OPERATION NOT PERMITTED")){code="EACCES / EPERM";hint="Android запрещает приложению открыть сокет. Проверьте сетевые ограничения TEYES и перезапустите магнитолу.";}
            else if(q.contains("ECONNRESET")||q.contains("CONNECTION RESET")){code="ECONNRESET";hint="Соединение сброшено. Проверьте другую Wi-Fi сеть или точку доступа телефона.";}
            else if(q.contains("ECONNREFUSED")||q.contains("CONNECTION REFUSED")){code="ECONNREFUSED";hint="Удалённое соединение отклонено. Проверьте сеть и системный прокси.";}
            else if(q.contains("ENETUNREACH")||q.contains("NETWORK IS UNREACHABLE")||q.contains("EHOSTUNREACH")){code="ENETUNREACH";hint="Для приложения нет сетевого маршрута.";}
            else if(q.contains("EPIPE")||q.contains("BROKEN PIPE")){code="EPIPE";hint="Соединение было закрыто сетью.";}
            else if(q.contains("ETIMEDOUT")||q.contains("TIMED OUT")){code="ETIMEDOUT";hint="Истекло время соединения.";}
            return stage+": "+code+" — "+hint;
        }
        if("Repository privacy or branch mismatch".equals(m))return stage+": неверные имя, приватность или ветка репозитория.";
        if("ANDROID KEYSTORE".equals(stage)||"KEYSTORE READ".equals(stage))return stage+": "+e.getClass().getSimpleName()+" — защищённое хранилище недоступно. Ключ открытым текстом не сохраняется.";
        return stage+": "+e.getClass().getSimpleName();
    }
    private String credential()throws Exception{
        Cipher c=Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE,key(),new GCMParameterSpec(128,Base64.decode(prefs.getString("iv",""),Base64.NO_WRAP)));
        return new String(c.doFinal(Base64.decode(prefs.getString("credential",""),Base64.NO_WRAP)),StandardCharsets.UTF_8);
    }
    void retry(){if(!worker.isShutdown())worker.execute(this::flush);}
    void close(){worker.shutdownNow();}
    // Copy an immutable completed ZIP before the ordinary bundle-retention policy can delete it.
    synchronized boolean enqueue(File zip){
        if(!enabled())return false;
        File tmp=null;
        try{
            if(!zip.isFile()||zip.length()<1||zip.length()>MAX_ARCHIVE)throw new IOException("Archive size");
            if(!queue.isDirectory()&&!queue.mkdirs())throw new IOException("Queue directory");
            long total=0;for(File f:pending())total+=f.length();
            if(total+zip.length()>MAX_QUEUE)throw new IOException("Queue full");
            tmp=File.createTempFile("pending-",".tmp",queue);
            MessageDigest md=MessageDigest.getInstance("SHA-256");
            try(InputStream in=new FileInputStream(zip);FileOutputStream out=new FileOutputStream(tmp)){
                byte[] b=new byte[32768];int n;while((n=in.read(b))!=-1){md.update(b,0,n);out.write(b,0,n);}out.getFD().sync();
            }
            String hash=hex(md.digest());File dst=new File(queue,hash+".zip");
            File info=new File(queue,hash+".name");
            try(FileOutputStream out=new FileOutputStream(info)){out.write(zip.getName().getBytes(StandardCharsets.UTF_8));out.getFD().sync();}
            if(!dst.exists()&&!tmp.renameTo(dst))throw new IOException("Queue rename");
            status="QUEUED";retry();return true;
        }catch(Exception e){status="LOCAL QUEUE ERROR — ZIP retained";return false;}finally{if(tmp!=null)tmp.delete();}
    }
    private static String hex(byte[] b){StringBuilder s=new StringBuilder();for(byte v:b)s.append(String.format(Locale.US,"%02x",v&255));return s.toString();}
    private static byte[] read(InputStream in,int max)throws IOException{
        ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] b=new byte[8192];int n;
        while((n=in.read(b))!=-1){if(out.size()+n>max)throw new IOException("Response limit");out.write(b,0,n);}return out.toByteArray();
    }
    private JSONObject request(String verb,String path,String token,JSONObject body,boolean missing)throws Exception{
        // Fixed HTTPS origin; never follow redirects carrying authorization.
        HttpURLConnection c=(HttpURLConnection)new URL(ROOT+path).openConnection();
        c.setInstanceFollowRedirects(false);c.setConnectTimeout(12000);c.setReadTimeout(20000);c.setRequestMethod(verb);
        c.setRequestProperty("Accept","application/vnd.github+json");c.setRequestProperty("User-Agent","Honda-Performance");c.setRequestProperty("Connection","close");
        c.setRequestProperty("Authorization","Bearer "+token);c.setRequestProperty("X-GitHub-Api-Version","2022-11-28");
        try{
            if(body!=null){byte[] b=body.toString().getBytes(StandardCharsets.UTF_8);c.setDoOutput(true);c.setRequestProperty("Content-Type","application/json");c.setFixedLengthStreamingMode(b.length);try(OutputStream out=c.getOutputStream()){out.write(b);}}
            int code=c.getResponseCode();if(missing&&code==404)return null;
            if(code<200||code>=300)throw new IOException("GitHub HTTP "+code);
            try(InputStream in=c.getInputStream()){return new JSONObject(new String(read(in,3*1024*1024),StandardCharsets.UTF_8));}
        }finally{c.disconnect();}
    }
    private void verifyPrivate(String token)throws Exception{
        JSONObject r=request("GET","",token,null,false);
        if(!REPO.equalsIgnoreCase(r.optString("full_name"))||!r.optBoolean("private",false)||!"private".equals(r.optString("visibility"))||!"main".equals(r.optString("default_branch")))throw new IOException("Repository privacy or branch mismatch");
    }
    private void check(int g)throws IOException{if(!enabled()||generation!=g||Thread.currentThread().isInterrupted())throw new IOException("Sync stopped");}
    private String blobHash(byte[] b)throws Exception{
        MessageDigest d=MessageDigest.getInstance("SHA-1");d.update(("blob "+b.length).getBytes(StandardCharsets.UTF_8));d.update((byte)0);return hex(d.digest(b));
    }
    private void put(String path,byte[] data,String token,int g,boolean replace)throws Exception{
        check(g);String url="/contents/"+path;JSONObject old=request("GET",url+"?ref=main",token,null,true);
        if(old!=null&&blobHash(data).equalsIgnoreCase(old.optString("sha")))return;
        if(old!=null&&!replace)throw new IOException("Existing file differs");
        JSONObject body=new JSONObject().put("message","Honda telemetry sync").put("branch","main").put("content",Base64.encodeToString(data,Base64.NO_WRAP));
        if(old!=null)body.put("sha",old.getString("sha"));
        check(g);request("PUT",url,token,body,false);
    }
    private static boolean reportName(String name){
        return name.matches("[A-Za-z0-9._-]{1,120}")&&(name.startsWith("BOOST-report-")||Arrays.asList("Track-measurements.json","DEEP-telemetry.json","CAN-Research.json","OEM-channels.json","BOOST-LAB.json","Temperature-report.txt","Telemetry-report.txt","Fuel-history.txt","Technical-history.json").contains(name));
    }
    private void upload(File zip,String token,int g)throws Exception{
        check(g);String hash=zip.getName().substring(0,64),base="sessions/"+hash+"/";
        File info=new File(queue,hash+".name");String name=zip.getName();
        if(info.isFile())try(InputStream in=new FileInputStream(info)){name=new String(read(in,512),StandardCharsets.UTF_8);}
        JSONArray parts=new JSONArray(),reports=new JSONArray();long bytes=0;
        MessageDigest digest=MessageDigest.getInstance("SHA-256");
        try(InputStream in=new BufferedInputStream(new FileInputStream(zip))){
            byte[] buf=new byte[PART];int i=0;
            while(true){int n=0;while(n<buf.length){int k=in.read(buf,n,buf.length-n);if(k<0)break;n+=k;}if(n==0)break;
                byte[] data=Arrays.copyOf(buf,n);digest.update(data);bytes+=n;String p=base+String.format(Locale.US,"archive.part-%04d.zipchunk",i++);
                put(p,data,token,g,false);parts.put(new JSONObject().put("path",p).put("bytes",n));
            }
        }
        if(!hash.equals(hex(digest.digest())))throw new IOException("Local archive hash changed");
        try(ZipInputStream in=new ZipInputStream(new FileInputStream(zip))){
            ZipEntry e;while((e=in.getNextEntry())!=null){check(g);String n=e.getName();if(!e.isDirectory()&&reportName(n)){
                ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] b=new byte[8192];int k;boolean large=false;
                while((k=in.read(b))!=-1){if(!large&&out.size()+k<=PART)out.write(b,0,k);else large=true;}
                if(!large){String p=base+"reports/"+n;put(p,out.toByteArray(),token,g,false);reports.put(p);}
            }in.closeEntry();}
        }
        JSONObject manifest=new JSONObject().put("schema",1).put("session_id",hash).put("archive_name",name).put("archive_bytes",bytes).put("sha256",hash).put("parts",parts).put("reports",reports);
        String mp=base+"manifest.json";put(mp,manifest.toString(2).getBytes(StandardCharsets.UTF_8),token,g,false);
        JSONObject latest=new JSONObject().put("schema",1).put("session_id",hash).put("manifest",mp).put("archive_name",name);
        put("latest.json",latest.toString(2).getBytes(StandardCharsets.UTF_8),token,g,true);
        if(!zip.delete())throw new IOException("Queue cleanup");info.delete();
    }
    private void flush(){
        if(!enabled()){if(lastError.isEmpty())status="OFF";return;}
        File[] files=pending();if(files.length==0){if(!status.startsWith("LOCAL"))status="READY / SYNCED";return;}
        int g=generation;String stage="KEYSTORE READ";
        try{
            String token=credential();stage="HTTPS / REPOSITORY";verifyPrivate(token);check(g);status="UPLOADING";
            for(File zip:files){stage="HTTPS / REPOSITORY";verifyPrivate(token);stage="UPLOAD";upload(zip,token,g);lastError="";status="SYNCED";}
        }catch(Exception e){lastError=enabled()?diagnostic(stage,e):"";status=enabled()?"QUEUED":"OFF";}
    }
}
