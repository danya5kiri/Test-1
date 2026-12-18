package ru.civiccan.logger;
public final class WheelMotionTest {
    public static void main(String[] args) {
        WheelMotion m=new WheelMotion();
        m.update(0,0,true);m.update(40,0,true);
        require(!m.hasMoved()&&m.angle()==0,"standstill");
        m.update(80,10,true);float a=m.angle();
        require(a>0&&m.hasMoved(),"positive motion");
        m.update(120,50,true);float b=m.angle();
        require(b-a>a,"accelerates");
        m.update(160,0,true);require(m.angle()==b&&m.blur()==0,"freezes at zero");
        m.update(200,100,false);require(m.angle()==b,"stale speed freeze");
        m.pause();m.update(10000,100,true);require(m.angle()==b,"no catch-up when page hidden");
        require(WheelMotion.blurForSpeed(100)>WheelMotion.blurForSpeed(30),"speed blur");
        require(WheelMotion.revolutionsPerSecond(Float.NaN)==0,"invalid speed");
        double r=0;
        for(int k=0;k<=300;k++){double n=WheelMotion.revolutionsPerSecond(k);require(n>=r&&n<=2.15,"monotonic bounded speed");r=n;}
        System.out.println("WheelMotionTest OK");
    }
    private static void require(boolean v,String m){if(!v)throw new AssertionError(m);}
}
