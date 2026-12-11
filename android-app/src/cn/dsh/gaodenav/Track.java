package cn.dsh.gaodenav;

/**
 * 一条已导入的轨迹（折线）。纯 Java，不依赖 Android。
 * 点之间的累计里程 {@link #cum} 用 haversine 计算，单位米。
 */
public final class Track {

    public final String name;
    public final double[] lat;
    public final double[] lon;
    /** cum[i] = 第 0 个点到第 i 个点的累计里程（米） */
    public final double[] cum;

    public Track(String name, double[] lat, double[] lon) {
        this.name = name == null ? "" : name;
        this.lat = lat;
        this.lon = lon;
        this.cum = new double[lat.length];
        for (int i = 1; i < lat.length; i++) {
            cum[i] = cum[i - 1] + distance(lat[i - 1], lon[i - 1], lat[i], lon[i]);
        }
    }

    public int size() {
        return lat.length;
    }

    public double totalMeters() {
        return cum.length == 0 ? 0 : cum[cum.length - 1];
    }

    /** 返回把整条轨迹按 GCJ-02 -> WGS-84 反偏移后的新轨迹 */
    public Track gcjToWgs() {
        double[] la = new double[lat.length];
        double[] lo = new double[lon.length];
        for (int i = 0; i < lat.length; i++) {
            double[] w = CoordTransform.gcj02ToWgs84(lat[i], lon[i]);
            la[i] = w[0];
            lo[i] = w[1];
        }
        return new Track(name, la, lo);
    }

    /** 返回首尾对调（反向行走）的新轨迹 */
    public Track reversed() {
        int n = lat.length;
        double[] la = new double[n];
        double[] lo = new double[n];
        for (int i = 0; i < n; i++) {
            la[i] = lat[n - 1 - i];
            lo[i] = lon[n - 1 - i];
        }
        return new Track(name, la, lo);
    }

    /** 里程 s（米）处的点 {lat, lon}；s 越界时取端点 */
    public double[] pointAt(double s) {
        int n = lat.length;
        if (n == 0) {
            return new double[] {0, 0};
        }
        if (s <= 0 || n == 1) {
            return new double[] {lat[0], lon[0]};
        }
        if (s >= cum[n - 1]) {
            return new double[] {lat[n - 1], lon[n - 1]};
        }
        int lo = 0;
        int hi = n - 2;
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (cum[mid] <= s) {
                lo = mid;
            } else {
                hi = mid - 1;
            }
        }
        double len = cum[lo + 1] - cum[lo];
        double t = len <= 0 ? 0 : (s - cum[lo]) / len;
        return new double[] {lat[lo] + (lat[lo + 1] - lat[lo]) * t, lon[lo] + (lon[lo + 1] - lon[lo]) * t};
    }

    /** 里程 s 处沿轨迹前进的方位角（取前方约 25 米），0~360 */
    public double headingAt(double s) {
        double[] a = pointAt(Math.max(0, s - 5));
        double[] b = pointAt(Math.min(totalMeters(), s + 25));
        return bearing(a[0], a[1], b[0], b[1]);
    }

    private static final double R = 6371000.0;

    public static double distance(double lat1, double lon1, double lat2, double lon2) {
        double p1 = Math.toRadians(lat1);
        double p2 = Math.toRadians(lat2);
        double dp = p2 - p1;
        double dl = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dp / 2) * Math.sin(dp / 2)
                + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
        return 2 * R * Math.asin(Math.min(1.0, Math.sqrt(a)));
    }

    /** 从 1 指向 2 的方位角，0~360 度，正北为 0 */
    public static double bearing(double lat1, double lon1, double lat2, double lon2) {
        double p1 = Math.toRadians(lat1);
        double p2 = Math.toRadians(lat2);
        double dl = Math.toRadians(lon2 - lon1);
        double y = Math.sin(dl) * Math.cos(p2);
        double x = Math.cos(p1) * Math.sin(p2) - Math.sin(p1) * Math.cos(p2) * Math.cos(dl);
        double b = Math.toDegrees(Math.atan2(y, x));
        return (b + 360.0) % 360.0;
    }
}
