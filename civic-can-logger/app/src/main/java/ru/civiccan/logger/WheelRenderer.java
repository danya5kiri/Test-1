package ru.civiccan.logger;

import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import java.io.IOException;
import java.io.InputStream;

/** Pre-rendered photographic wheel-plane animation. No rotating photo patches.
 * The original artwork, tyre outlines and fixed body reflections are never transformed.
 */
final class WheelRenderer {
    private static final int PHASES=48, COLS=8, TOTAL=97;
    private final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG);
    private final Rect src=new Rect();
    private final RectF dst=new RectF();
    private final WheelMotion motion=new WheelMotion();
    private final Bitmap artwork;
    private final Rim front,rear;
    private static final class Rim {
        final Bitmap sheet;final int x,y,w,h;
        Rim(AssetManager assets,String name,int x,int y,int w,int h) throws IOException {
            this.x=x;this.y=y;this.w=w;this.h=h;
            BitmapFactory.Options opts=new BitmapFactory.Options();opts.inScaled=false;opts.inPreferredConfig=Bitmap.Config.ARGB_8888;
            try(InputStream in=assets.open("wheel223_"+name+".webp")){sheet=BitmapFactory.decodeStream(in,null,opts);}
            if(sheet==null||sheet.getWidth()!=COLS*w||sheet.getHeight()!=((TOTAL+COLS-1)/COLS)*h)
                throw new IOException("Invalid wheel animation sheet");
        }
    }
    WheelRenderer(Bitmap artwork,AssetManager assets){
        this.artwork=artwork;
        Rim f=null,r=null;
        if(artwork!=null&&artwork.getWidth()==1199&&artwork.getHeight()==447){
            try{
                f=new Rim(assets,"front",589,190,115,177);
                r=new Rim(assets,"rear",905,171,86,154);
            }catch(IOException|RuntimeException|OutOfMemoryError ignored){
                if(f!=null)f.sheet.recycle();f=null;r=null;
            }
        }
        front=f;rear=r;
    }
    boolean supportsArtwork(){return artwork!=null&&front!=null&&rear!=null;}
    void pause(){motion.pause();}
    void draw(Canvas c,float x,float y,float w,float h,long now,float kmh,boolean fresh){
        if(!supportsArtwork())return;
        motion.update(now,kmh,fresh);
        // All frozen/zero/stale-speed states must show the exact unmodified car.
        if(!motion.hasMoved())return;
        float k=Math.min(w/artwork.getWidth(),h/artwork.getHeight());
        c.save();c.translate(x+(w-artwork.getWidth()*k)/2,y+(h-artwork.getHeight()*k)/2);c.scale(k,k);
        // Use the nearest phase. Speed transitions use a photographic shutter blend.
        int phase=(Math.round(motion.angle()*PHASES/360f)%PHASES+PHASES)%PHASES;
        float blur=motion.blur();
        int lower=blur<.5f?phase:PHASES+phase,upper=blur<.5f?PHASES+phase:2*PHASES;
        float mix=blur<.5f?blur*2f:(blur-.5f)*2f;
        drawFrame(c,front,lower,255);drawFrame(c,rear,lower,255);
        if(mix>0){int a=Math.round(255*mix);drawFrame(c,front,upper,a);drawFrame(c,rear,upper,a);}
        c.restore();
    }
    private void drawFrame(Canvas c,Rim r,int frame,int alpha){
        int sx=(frame%COLS)*r.w,sy=(frame/COLS)*r.h;
        src.set(sx,sy,sx+r.w,sy+r.h);dst.set(r.x,r.y,r.x+r.w,r.y+r.h);
        p.setAlpha(alpha);c.drawBitmap(r.sheet,src,dst,p);
    }
}
