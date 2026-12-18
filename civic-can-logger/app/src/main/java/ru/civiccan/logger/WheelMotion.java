package ru.civiccan.logger;

/** Visual wheel speed only. It never writes to the vehicle or feeds performance calculations. */
final class WheelMotion {
    private long previousMs=-1;
    private double angle;
    private boolean moved;
    private float blur;
    // At 25–30 fps, cap visual revolutions to avoid aliased/backwards-looking spokes.
    static double revolutionsPerSecond(float kmh) {
        if(!Float.isFinite(kmh)||kmh<=0f)return 0;
        return 2.15 * (1.0-Math.exp(-Math.min(kmh,300f)/20.0));
    }
    static float blurForSpeed(float kmh) {
        if(!Float.isFinite(kmh)||kmh<=12f)return 0;
        float x=Math.min(1f,(kmh-12f)/68f);
        return x*x*(3f-2f*x);
    }
    void update(long now,float kmh,boolean fresh) {
        long dt=previousMs<0?0:now-previousMs;previousMs=now;
        if(!fresh||!Float.isFinite(kmh)||kmh<=0f){angle=0;moved=false;blur=0;return;}
        if(dt>0&&dt<=200){
            angle=(angle+360.0*revolutionsPerSecond(kmh)*dt/1000.0)%360.0;
            moved=true;
        }
        blur=blurForSpeed(kmh);
    }
    float angle(){return (float)angle;}
    float blur(){return blur;}
    boolean hasMoved(){return moved;}
    void pause(){previousMs=-1;angle=0;moved=false;blur=0;}
}
