package ru.civiccan.logger;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;

/**
 * Two perspective-correct rotating rim textures cut from the exact existing home artwork.
 * The body, tyres, outside rim lip and lighting remain in the original bitmap.
 * Masks and directional blur are built once; nothing is allocated per animation frame.
 */
final class WheelRenderer {
    private static final int SIZE=144;
    private static final RectF UNIT=new RectF(-1f,-1f,1f,1f);
    private final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG);
    private final WheelMotion motion=new WheelMotion();
    private final Bitmap artwork;
    private final Rim front,rear;
    private final RectF bounds=new RectF();
    private static final class Rim {
        final float x,y,rx,ry,tilt;
        final Bitmap sharp,medium,fast,caliper;
        Rim(Bitmap photo,float x,float y,float rx,float ry,float tilt){
            this.x=x;this.y=y;this.rx=rx;this.ry=ry;this.tilt=tilt;
            int[] original=new int[SIZE*SIZE],cleaned=new int[SIZE*SIZE],fixed=new int[SIZE*SIZE];
            double rad=Math.toRadians(tilt),co=Math.cos(rad),si=Math.sin(rad);
            for(int j=0;j<SIZE;j++)for(int i=0;i<SIZE;i++){
                double u=(i+.5)*2.0/SIZE-1,v=(j+.5)*2.0/SIZE-1;
                float px=(float)(x+co*u*rx-si*v*ry),py=(float)(y+si*u*rx+co*v*ry);
                original[j*SIZE+i]=sample(photo,px,py);
            }
            for(int j=0;j<SIZE;j++)for(int i=0;i<SIZE;i++){
                double u=(i+.5)*2.0/SIZE-1,v=(j+.5)*2.0/SIZE-1,rr=Math.hypot(u,v);
                int ix=j*SIZE+i,c=original[ix];
                int r=c>>16&255,g=c>>8&255,b=c&255;
                // The bright red caliper occupies the left sector. Keep colour fixed to the car;
                // remove its red dominance from the spinning disc while keeping luminance detail.
                double red=r-Math.max(g,b);
                float brake=(u<-.22&&u>-.96&&Math.abs(v)<.88)?clamp((float)((red-12)/42)):0;
                if(brake>0){
                    int opposite=original[(SIZE-1-j)*SIZE+SIZE-1-i];
                    int neutral=0xff000000|((opposite>>16&255)&255)<<16|((opposite>>8&255)&255)<<8|(opposite&255);
                    cleaned[ix]=blend(c,neutral,brake);
                    fixed[ix]=(Math.round(235*brake*edge(rr))<<24)|(c&0xffffff);
                }else{cleaned[ix]=c;fixed[ix]=0;}
            }
            sharp=makeTexture(cleaned,0);
            medium=makeTexture(cleaned,0.42);
            fast=makeTexture(cleaned,2.1);
            caliper=Bitmap.createBitmap(fixed,SIZE,SIZE,Bitmap.Config.ARGB_8888);
        }
    }
    WheelRenderer(Bitmap artwork){
        this.artwork=artwork;
        // Exact artwork version as bundled in 2.2.0; otherwise gracefully remain static.
        if(artwork==null||artwork.getWidth()!=1199||artwork.getHeight()!=447){front=null;rear=null;return;}
        front=new Rim(artwork,644.5f,276.8f,37.5f,64.5f,3.0f);
        rear=new Rim(artwork,946.0f,248.1f,26.8f,52.5f,3.5f);
    }
    private static float clamp(float x){return Math.max(0,Math.min(1,x));}
    private static float edge(double r){return clamp((float)((1-r)/.105));}
    private static int blend(int a,int b,float f){
        int r=Math.round((a>>16&255)*(1-f)+(b>>16&255)*f),
            g=Math.round((a>>8&255)*(1-f)+(b>>8&255)*f),
            bl=Math.round((a&255)*(1-f)+(b&255)*f);
        return 0xff000000|(r<<16)|(g<<8)|bl;
    }
    private static int sample(Bitmap b,float x,float y){
        int x0=Math.max(0,Math.min(b.getWidth()-1,(int)Math.floor(x)));
        int y0=Math.max(0,Math.min(b.getHeight()-1,(int)Math.floor(y)));
        int x1=Math.min(b.getWidth()-1,x0+1),y1=Math.min(b.getHeight()-1,y0+1);
        return blend(blend(b.getPixel(x0,y0),b.getPixel(x1,y0),clamp(x-x0)),
                blend(b.getPixel(x0,y1),b.getPixel(x1,y1),clamp(x-x0)),clamp(y-y0));
    }
    private static int sampleTexture(int[] values,double u,double v){
        double x=(u+1)*SIZE/2-.5,y=(v+1)*SIZE/2-.5;
        int i=Math.max(0,Math.min(SIZE-1,(int)Math.floor(x))),j=Math.max(0,Math.min(SIZE-1,(int)Math.floor(y)));
        int ni=Math.min(SIZE-1,i+1),nj=Math.min(SIZE-1,j+1);
        return blend(blend(values[j*SIZE+i],values[j*SIZE+ni],clamp((float)(x-i))),
                blend(values[nj*SIZE+i],values[nj*SIZE+ni],clamp((float)(x-i))),clamp((float)(y-j)));
    }
    /** Precomputed radial shutter blur in flattened wheel-plane coordinates. */
    private static Bitmap makeTexture(int[] values,double arc){
        int[] pixels=new int[SIZE*SIZE];
        final int samples=arc==0?1:arc<1?7:19;
        double[] co=new double[samples],si=new double[samples];
        for(int k=0;k<samples;k++){
            double a=samples==1?0:arc*((double)k/(samples-1)-.5);
            co[k]=Math.cos(a);si[k]=Math.sin(a);
        }
        for(int j=0;j<SIZE;j++)for(int i=0;i<SIZE;i++){
            double u=(i+.5)*2.0/SIZE-1,v=(j+.5)*2.0/SIZE-1,rr=Math.hypot(u,v);
            if(rr>=1)continue;
            int red=0,green=0,blue=0;
            for(int k=0;k<samples;k++){
                int c=sampleTexture(values,u*co[k]-v*si[k],u*si[k]+v*co[k]);
                red+=c>>16&255;green+=c>>8&255;blue+=c&255;
            }
            pixels[j*SIZE+i]=(Math.round(255*edge(rr))<<24)|((red/samples)<<16)|((green/samples)<<8)|(blue/samples);
        }
        return Bitmap.createBitmap(pixels,SIZE,SIZE,Bitmap.Config.ARGB_8888);
    }
    boolean supportsArtwork(){return artwork!=null&&front!=null&&rear!=null;}
    void pause(){motion.pause();}
    void draw(Canvas c,float x,float y,float w,float h,long now,float kmh,boolean fresh){
        if(!supportsArtwork())return;
        motion.update(now,kmh,fresh);
        if(!motion.hasMoved())return; // exact original still image until first motion.
        float k=Math.min(w/artwork.getWidth(),h/artwork.getHeight());
        bounds.set(x+(w-artwork.getWidth()*k)/2,y+(h-artwork.getHeight()*k)/2,
                   x+(w+artwork.getWidth()*k)/2,y+(h+artwork.getHeight()*k)/2);
        c.save();c.translate(bounds.left,bounds.top);c.scale(k,k);
        // Same speed for both rims, different spoke phase from the photograph itself.
        renderRim(c,front,-motion.angle(),motion.blur());
        renderRim(c,rear,-motion.angle(),motion.blur());
        c.restore();
    }
    private void renderRim(Canvas c,Rim r,float angle,float blur){
        c.save();c.translate(r.x,r.y);c.rotate(r.tilt);c.scale(r.rx,r.ry);
        c.save();c.rotate(angle);
        Bitmap lower=blur<.5f?r.sharp:r.medium,upper=blur<.5f?r.medium:r.fast;
        float mix=blur<.5f?blur*2f:(blur-.5f)*2f;
        p.setAlpha(255);c.drawBitmap(lower,null,UNIT,p);
        if(mix>0){p.setAlpha(Math.round(255*mix));c.drawBitmap(upper,null,UNIT,p);}
        c.restore();
        // Caliper remains in original screen-space orientation, not attached to the spokes.
        p.setAlpha(230);c.drawBitmap(r.caliper,null,UNIT,p);p.setAlpha(255);
        c.restore();
    }
}
