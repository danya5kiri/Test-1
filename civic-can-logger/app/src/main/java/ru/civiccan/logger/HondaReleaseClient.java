package ru.civiccan.logger;

import org.json.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;

/** Public, credential-free release reader. Installation is always handled by the Android UI. */
final class HondaReleaseClient {
    private static final String API="https://api.github.com/repos/danya5kiri/Test-1/releases/latest";
    private static final String PREFIX="https://github.com/danya5kiri/Test-1/releases/download/";
    private static final String APK="Honda-Performance.apk";
    private static final long LIMIT=64L*1024*1024;
    private static HttpURLConnection connect(String address,boolean metadata)throws Exception{
        URL url=new URL(address);
        for(int i=0;i<5;i++){
            String host=url.getHost();
            if(!"https".equals(url.getProtocol())||url.getUserInfo()!=null||(url.getPort()!=-1&&url.getPort()!=443)||
              !(metadata?"api.github.com".equals(host):("github.com".equals(host)||"release-assets.githubusercontent.com".equals(host)||"objects.githubusercontent.com".equals(host))))throw new IOException("Недоверенный адрес");
            HttpURLConnection c=(HttpURLConnection)url.openConnection();
            c.setInstanceFollowRedirects(false);c.setConnectTimeout(12000);c.setReadTimeout(20000);
            c.setRequestProperty("User-Agent","Honda-Performance");
            c.setRequestProperty("Accept",metadata?"application/vnd.github+json":"application/octet-stream");
            int code=c.getResponseCode();
            if(code>=300&&code<400){String next=c.getHeaderField("Location");c.disconnect();if(next==null)throw new IOException("Переадресация");url=new URL(url,next);continue;}
            if(code!=200){c.disconnect();throw new IOException(code==404?"Стабильный релиз пока отсутствует":"GitHub HTTP "+code);}
            return c;
        }
        throw new IOException("Переадресации");
    }
    private static JSONObject release(String endpoint)throws Exception{
        HttpURLConnection metadata=connect(endpoint,true);
        try(InputStream in=metadata.getInputStream();ByteArrayOutputStream out=new ByteArrayOutputStream()){
            byte[] buf=new byte[8192];int n;while((n=in.read(buf))!=-1){if(out.size()+n>1024*1024)throw new IOException("Ответ слишком большой");out.write(buf,0,n);}return new JSONObject(out.toString("UTF-8"));
        }finally{metadata.disconnect();}
    }
    private static String tag(JSONObject release)throws IOException{
        String tag=release.optString("tag_name");
        if(release.optBoolean("draft")||release.optBoolean("prerelease")||!tag.matches("honda-v[0-9]+\\.[0-9]+\\.[0-9]+"))throw new IOException("Нет стабильного релиза Honda Performance");
        return tag;
    }
    private static JSONObject asset(JSONObject release,String name,long limit)throws IOException{
        String tag=tag(release);
        JSONArray assets=release.optJSONArray("assets");JSONObject found=null;
        if(assets!=null)for(int i=0;i<assets.length();i++){JSONObject a=assets.optJSONObject(i);if(a!=null&&name.equals(a.optString("name"))&&"uploaded".equals(a.optString("state"))){if(found!=null)throw new IOException("Несколько файлов");found=a;}}
        if(found==null)throw new IOException("Файл ещё не опубликован");
        String url=found.optString("browser_download_url"),sha=found.optString("digest");
        long size=found.optLong("size",-1);
        if(!url.equals(PREFIX+tag+"/"+name)||!sha.matches("sha256:[0-9a-fA-F]{64}")||size<1024||size>limit)throw new IOException("Метаданные релиза некорректны");
        return found;
    }
    static String latestVersion()throws Exception{
        JSONObject r=release(API);asset(r,APK,LIMIT);return tag(r).substring(7);
    }
    static boolean newer(String candidate,String current){
        if(candidate==null||current==null||!candidate.matches("[0-9]{1,6}\\.[0-9]{1,6}\\.[0-9]{1,6}")||!current.matches("[0-9]{1,6}\\.[0-9]{1,6}\\.[0-9]{1,6}"))return false;
        String[] a=candidate.split("\\."),b=current.split("\\.");
        for(int i=0;i<3;i++){int x=Integer.parseInt(a[i]),y=Integer.parseInt(b[i]);if(x!=y)return x>y;}
        return false;
    }
    static String fetch(File destination)throws Exception{
        JSONObject r=release(API);String tag=tag(r);download(asset(r,APK,LIMIT),destination);return tag;
    }
    static void fetchVoicePack(File destination)throws Exception{
        JSONObject r=release("https://api.github.com/repos/danya5kiri/Test-1/releases/tags/honda-v2.2.0");
        if(!"honda-v2.2.0".equals(tag(r)))throw new IOException("Неверная версия голосовой модели");
        download(asset(r,"Honda-Voice-ru.zip",64L*1024*1024),destination);
    }
    private static void download(JSONObject found,File destination)throws Exception{
        String url=found.optString("browser_download_url"),sha=found.optString("digest");
        long size=found.optLong("size",-1);
        File tmp=new File(destination.getParentFile(),destination.getName()+".part");
        MessageDigest md=MessageDigest.getInstance("SHA-256");long count=0;
        try{
            HttpURLConnection c=connect(url,false);
            try(InputStream in=c.getInputStream();FileOutputStream out=new FileOutputStream(tmp)){
                byte[] buf=new byte[32768];int n;while((n=in.read(buf))!=-1){count+=n;if(count>size)throw new IOException("Размер превышен");md.update(buf,0,n);out.write(buf,0,n);}out.getFD().sync();
            }finally{c.disconnect();}
            StringBuilder hex=new StringBuilder();for(byte v:md.digest())hex.append(String.format(Locale.US,"%02x",v&255));
            if(count!=size||!sha.equalsIgnoreCase("sha256:"+hex))throw new IOException("SHA-256 не совпадает");
            if(destination.exists()&&!destination.delete())throw new IOException("Старый файл");
            if(!tmp.renameTo(destination))throw new IOException("Сохранение APK");
        }finally{tmp.delete();}
    }
}
