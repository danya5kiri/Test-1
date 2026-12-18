package ru.civiccan.logger;

/** Full visible wheel plane (rim + tyre sidewall), calibrated for the existing home artwork. */
final class WheelGeometry {
    static final WheelGeometry FRONT=new WheelGeometry(644.5,276.8,46.5,83,3,-.12);
    static final WheelGeometry REAR=new WheelGeometry(946,248.1,34,71,3.5,-.10);
    final double x,y,rx,ry,perspective,co,si;
    WheelGeometry(double x,double y,double rx,double ry,double tilt,double perspective) {
        this.x=x;this.y=y;this.rx=rx;this.ry=ry;this.perspective=perspective;
        double rad=Math.toRadians(tilt);co=Math.cos(rad);si=Math.sin(rad);
    }
    // Project the wheel plane about the hub, accounting for the visible nearer/farther halves.
    double projectX(double u,double v){return x+(rx*co*u-ry*si*v)/(1+perspective*u);}
    double projectY(double u,double v){return y+(rx*si*u+ry*co*v)/(1+perspective*u);}
    float[] matrixValues(){
        return new float[]{(float)(rx*co+x*perspective),(float)(-ry*si),(float)x,
                           (float)(rx*si+y*perspective),(float)(ry*co),(float)y,
                           (float)perspective,0f,1f};
    }
    double radiusAt(double px,double py){
        double dx=px-x,dy=py-y;
        double a=(co*dx+si*dy)/rx,b=(-si*dx+co*dy)/ry;
        double divisor=1-perspective*a;
        return Math.hypot(a/divisor,b/divisor);
    }
    // Full opacity covers ALL spokes + rim; narrow feather lands only in the outer rubber.
    static float opacity(double radius){return (float)Math.max(0,Math.min(1,(1-radius)/.042));}
}
