package ru.civiccan.logger;
public final class WheelGeometryTest {
    public static void main(String[] args) {
        checkProjection(WheelGeometry.FRONT);
        checkProjection(WheelGeometry.REAR);
        require(WheelGeometry.opacity(.94)==1,"rubber-side mask full interior");
        require(WheelGeometry.opacity(1)==0,"transparent outside tyre");
        require(WheelGeometry.opacity(1.1)==0,"no paint outside tyre");
        // Artwork landmarks at the outer attachment of the existing spokes on each rim.
        covered(WheelGeometry.FRONT,new double[][]{{649,204},{685,277},{648,342},{610,277},{622,224},{676,323}});
        covered(WheelGeometry.REAR,new double[][]{{951,190},{975,249},{948,304},{920,248},{930,210},{966,290}});
        System.out.println("WheelGeometryTest OK");
    }
    private static void covered(WheelGeometry g,double[][] pts){
        for(double[] t:pts)require(WheelGeometry.opacity(g.radiusAt(t[0],t[1]))==1,"rim tip mask not opaque at "+t[0]+","+t[1]);
    }
    private static void checkProjection(WheelGeometry g){
        require(g.projectX(0,0)==g.x&&g.projectY(0,0)==g.y,"hub fixed");
        for(int i=0;i<360;i+=15){
            double a=Math.toRadians(i),u=.85*Math.cos(a),v=.85*Math.sin(a);
            double radius=g.radiusAt(g.projectX(u,v),g.projectY(u,v));
            require(Math.abs(radius-.85)<1e-8,"projection inverse");
        }
    }
    private static void require(boolean v,String m){if(!v)throw new AssertionError(m);}
}
