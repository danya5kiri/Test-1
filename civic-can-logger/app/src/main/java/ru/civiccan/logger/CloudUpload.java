package ru.civiccan.logger;
import android.content.SharedPreferences;
import android.security.keystore.*;
import java.io.*;
import java.net.*;
import java.security.*;
import java.util.*;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;
import org.json.*;

// Opt-in HTTPS upload; no vehicle IPC.
final class CloudUpload {
    private static final String ALIAS="HondaPerformanceCloudV1";
    static final int MAX_BYTES=8*1024*1024;
    private final SharedPreferences prefs;
    CloudUpload(SharedPreferences p){prefs=p;}
    boolean enabled(){return prefs.getBoolean("cloud_enabled",false);}
    String endpoint(){return prefs.getString("cloud_url","");}
    boolean configured(){return !endpoint().isEmpty()&&prefs.contains("cloud_cipher");}
    static boolean validEndpoint(String url){return url!=null&&url.matches("https://script\\.google\\.com/macros/s/[A-Za-z0-9_-]+/exec");}
    private java.security.Key key(boolean create)throws Exception{
        KeyStore ks=KeyStore.getInstance("AndroidKeyStore");ks.load(null);
        java.security.Key k=ks.getKey(ALIAS,null);
        if(k!=null)return k;
        if(!create)throw new GeneralSecurityException("Key unavailable");
        KeyGenerator kg=KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore");
        kg.init(new KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_ENCRYPT|KeyProperties.PURPOSE_DECRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return kg.generateKey();
    }
    void configure(String endpoint,String token)throws Exception{
        if(!validEndpoint(endpoint)||token==null||!token.matches("[A-Za-z0-9_-]{32,128}"))throw new IOException("Incorrect endpoint or token");
        Cipher c=Cipher.getInstance("AES/GCM/NoPadding");c.init(Cipher.ENCRYPT_MODE,key(true));
        byte[] cipher=c.doFinal(token.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        if(!prefs.edit().putString("cloud_url",endpoint).putString("cloud_cipher",android.util.Base64.encodeToString(cipher,android.util.Base64.NO_WRAP)).putString("cloud_iv",android.util.Base64.encodeToString(c.getIV(),android.util.Base64.NO_WRAP)).putBoolean("cloud_enabled",false).commit())throw new IOException("Storage unavailable");
    }
    void enable(boolean on){prefs.edit().putBoolean("cloud_enabled",on).apply();}
    Set<String> pending(){return new HashSet<>(prefs.getStringSet("cloud_pending",Collections.emptySet()));}
    synchronized void queue(String name)throws IOException{
        if(!name.matches("Honda-Performance-[A-Za-z0-9-]+\\.zip"))throw new IOException("Invalid filename");
        Set<String> set=pending();set.add(name);
        if(!prefs.edit().putStringSet("cloud_pending",set).commit())throw new IOException("Queue not saved");
    }
    synchronized void done(String name){Set<String> set=pending();set.remove(name);prefs.edit().putStringSet("cloud_pending",set).commit();}
    private String token()throws Exception{
        Cipher c=Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE,key(false),new GCMParameterSpec(128,android.util.Base64.decode(prefs.getString("cloud_iv",""),android.util.Base64.NO_WRAP)));
        return new String(c.doFinal(android.util.Base64.decode(prefs.getString("cloud_cipher",""),android.util.Base64.NO_WRAP)),java.nio.charset.StandardCharsets.UTF_8);
    }
    static String hex(byte[] b){StringBuilder s=new StringBuilder();for(byte x:b)s.append(String.format(Locale.US,"%02x",x&255));return s.toString();}
    private static byte[] read(InputStream in,int max)throws IOException{
        if(in==null)throw new IOException("Empty response");
        try(InputStream input=in;ByteArrayOutputStream out=new ByteArrayOutputStream()){
            byte[] b=new byte[8192];int n;while((n=input.read(b))!=-1){if(out.size()+n>max)throw new IOException("Limit");out.write(b,0,n);}return out.toByteArray();
        }
    }
    private static javax.net.ssl.HttpsURLConnection connection(URL url)throws IOException{
        javax.net.ssl.HttpsURLConnection c=(javax.net.ssl.HttpsURLConnection)url.openConnection();
        c.setConnectTimeout(8000);c.setReadTimeout(12000);c.setInstanceFollowRedirects(false);return c;
    }
    private static String response(javax.net.ssl.HttpsURLConnection c)throws Exception{
        int code=c.getResponseCode();
        if(code==302||code==303){
            String location=c.getHeaderField("Location");if(location==null)throw new IOException("Redirect missing");
            URL u=new URL(location);if(!"https".equals(u.getProtocol())||!"script.googleusercontent.com".equals(u.getHost())||u.getUserInfo()!=null||(u.getPort()!=-1&&u.getPort()!=443))throw new IOException("Unexpected redirect");
            javax.net.ssl.HttpsURLConnection next=connection(u);
            try{if(next.getResponseCode()!=200)throw new IOException("Receiver unavailable");return new String(read(next.getInputStream(),16384),java.nio.charset.StandardCharsets.UTF_8);}finally{next.disconnect();}
        }
        if(code!=200)throw new IOException("Receiver unavailable");
        return new String(read(c.getInputStream(),16384),java.nio.charset.StandardCharsets.UTF_8);
    }
    private JSONObject call(JSONObject body)throws Exception{
        String url=endpoint();if(!validEndpoint(url))throw new IOException("Endpoint not configured");
        body.put("token",token());
        byte[] data=body.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        javax.net.ssl.HttpsURLConnection c=connection(new URL(url));
        try{
            c.setRequestMethod("POST");c.setDoOutput(true);c.setRequestProperty("Content-Type","application/json; charset=utf-8");c.setFixedLengthStreamingMode(data.length);
            try(OutputStream out=c.getOutputStream()){out.write(data);}
            JSONObject r=new JSONObject(response(c));if(!r.optBoolean("ok"))throw new IOException("Receiver rejected request");return r;
        }finally{c.disconnect();}
    }
    boolean test()throws Exception{return call(new JSONObject().put("action","ping")).optString("action").equals("pong");}
    String upload(File zip)throws Exception{
        if(!zip.isFile()||zip.length()>MAX_BYTES)throw new IOException("Archive exceeds limit or missing");
        byte[] raw=read(new FileInputStream(zip),MAX_BYTES);
        String sha=hex(MessageDigest.getInstance("SHA-256").digest(raw));
        JSONObject q=new JSONObject().put("action","upload").put("name",zip.getName()).put("sha256",sha).put("data",android.util.Base64.encodeToString(raw,android.util.Base64.NO_WRAP));
        JSONObject r=call(q);if(!sha.equals(r.optString("sha256"))||r.optString("file_id").isEmpty())throw new IOException("Receipt mismatch");
        done(zip.getName());return r.optString("file_id");
    }
}
