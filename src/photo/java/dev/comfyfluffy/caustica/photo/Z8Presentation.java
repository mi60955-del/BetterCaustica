package dev.comfyfluffy.caustica.photo;

public final class Z8Presentation {
    public static final float SCALE = .74f;
    public static final float DEPTH = -.63f;
    /** Monitor mode scales the camera body and its rear glass together so the overlay never drifts off the glass. */
    public static final float MONITOR_SCALE = 1.5f;
    // Rear glass bounds measured in the exported 16-unit item coordinates.
    private static final Panel Z8 = new Panel(2.04,10.03,8.35,3.01,10.965);
    private static final Panel X2D_II = new Panel(1.59,9.74,9.56,3.44,13.028);

    private Z8Presentation() {}

    public static float x(float lift) { return .10f*(1-lift); }
    public static float y(float lift) { return -.035f-.46f*(1-lift); }

    /** View-space X of the model origin in monitor mode; the scaled glass centre lands at gx(lift). */
    public static float monitorX(float lift, SensorFormat sensor) {
        return (float)(gx(lift)-MONITOR_SCALE*centreX(panel(sensor)));
    }

    /** View-space Y of the model origin in monitor mode; the scaled glass centre lands at gy(lift). */
    public static float monitorY(float lift, SensorFormat sensor) {
        return (float)(gy(lift)-MONITOR_SCALE*centreY(panel(sensor)));
    }

    /** View-space Z of the model origin in monitor mode; keeps glass depth fixed so scale is exact. */
    public static float monitorZ(SensorFormat sensor) {
        Panel panel = panel(sensor);
        return (float)(glassZ(panel)-MONITOR_SCALE*itemOffset(panel.depth));
    }

    public static float glassDepth(SensorFormat sensor) { return glassZ(panel(sensor)); }

    private static Panel panel(SensorFormat sensor) { return sensor == SensorFormat.X2D_II ? X2D_II : Z8; }
    private static float gx(float lift) { return .10f*(1-lift); }
    private static float gy(float lift) { return -.035f-.46f*(1-lift); }
    private static float glassZ(Panel panel) { return (float)(DEPTH+itemOffset(panel.depth)); }
    private static double centreX(Panel panel) { return (itemOffset(panel.left)+itemOffset(panel.right))*.5; }
    private static double centreY(Panel panel) { return (itemOffset(panel.top)+itemOffset(panel.bottom))*.5; }

    static Glass project(int width, int height, float fov, SensorFormat sensor) {
        Panel panel = panel(sensor);
        double glassZ = glassZ(panel);
        double pixelsPerUnit = (height*.5)/(-glassZ*Math.tan(Math.toRadians(fov/2)));
        // At lift==1 the monitor body places the scaled glass centre at (gx(1), gy(1), glassZ).
        double cx = width*.5+gx(1)*pixelsPerUnit;
        double cy = height*.5-gy(1)*pixelsPerUnit;
        double gw = MONITOR_SCALE*(itemOffset(panel.right)-itemOffset(panel.left))*pixelsPerUnit;
        double gh = MONITOR_SCALE*(itemOffset(panel.top)-itemOffset(panel.bottom))*pixelsPerUnit;
        return new Glass(cx-gw*.5,cy-gh*.5,gw,gh);
    }

    private static double itemOffset(double coordinate) { return (coordinate/16-.5)*SCALE; }
    private record Panel(double left, double right, double top, double bottom, double depth) {}
    record Glass(double x, double y, double width, double height) {}
}
