import cn.dsh.gaodenav.CoordTransform;
import cn.dsh.gaodenav.Track;
import cn.dsh.gaodenav.TrackEngine;
import cn.dsh.gaodenav.TrackParser;

import java.util.List;

/** 轨迹解析 / 转向识别 / 匹配 / 偏航 / 坐标转换 离线自测（纯 JVM）。 */
public class TrackEngineTest {

    static int fails = 0;

    static void check(boolean ok, String msg) {
        System.out.println((ok ? "  [OK]   " : "  [FAIL] ") + msg);
        if (!ok) {
            fails++;
        }
    }

    static final double LAT0 = 39.9000;
    static final double LON0 = 116.4000;
    static final double M_LAT = 1.0 / 111195.0;
    static final double M_LON = 1.0 / (111195.0 * Math.cos(Math.toRadians(LAT0)));

    static String gpx(boolean withNoise) {
        StringBuilder sb = new StringBuilder("<?xml version=\"1.0\"?><gpx><metadata><name>测试线</name></metadata><trk><trkseg>");
        java.util.Random r = new java.util.Random(1);
        double n = 0;
        double e = 0;
        // 北行 500m -> 东行 500m -> 北行 300m，每 10m 一个点
        for (int i = 0; i <= 50; i++, n += 10) pt(sb, n, e, withNoise, r);
        n -= 10;
        for (int i = 1; i <= 50; i++) { e += 10; pt(sb, n, e, withNoise, r); }
        for (int i = 1; i <= 30; i++) { n += 10; pt(sb, n, e, withNoise, r); }
        sb.append("</trkseg></trk></gpx>");
        return sb.toString();
    }

    static void pt(StringBuilder sb, double n, double e, boolean noise, java.util.Random r) {
        double nn = n + (noise ? r.nextGaussian() * 2 : 0);
        double ee = e + (noise ? r.nextGaussian() * 2 : 0);
        sb.append("<trkpt lat=\"").append(LAT0 + nn * M_LAT).append("\" lon=\"")
          .append(LON0 + ee * M_LON).append("\"/>");
    }

    static double[] at(double n, double e) {
        return new double[] {LAT0 + n * M_LAT, LON0 + e * M_LON};
    }

    public static void main(String[] a) throws Exception {
        System.out.println("== 解析 ==");
        Track t = TrackParser.parse(gpx(false), "x");
        check(t.name.equals("测试线"), "名称取自 GPX name：" + t.name);
        check(Math.abs(t.totalMeters() - 1300) < 15, "总里程≈1300m：" + (int) t.totalMeters());

        System.out.println("== KML ==");
        String kml = "<kml><Document><name>K</name><Placemark><LineString><coordinates>"
                + "116.4,39.9,0 116.4,39.901,0 116.401,39.901,0</coordinates></LineString></Placemark></Document></kml>";
        Track k = TrackParser.parse(kml, "x");
        check(k.size() == 3, "KML 点数=3：" + k.size());

        System.out.println("== 安全 ==");
        try {
            TrackParser.parse("<?xml version=\"1.0\"?><!DOCTYPE x [<!ENTITY a SYSTEM \"file:///etc/passwd\">]><gpx>&a;</gpx>", "x");
            check(false, "含 DOCTYPE 的文件应被拒绝");
        } catch (TrackParser.ParseException e) {
            check(true, "含 DOCTYPE 被拒绝（无 2 点以上轨迹/解析错误）：" + e.getMessage());
        }
        try {
            TrackParser.parse("<gpx><trk><trkseg><trkpt lat=\"1\" lon=\"1\"/></trkseg></trk></gpx>", "x");
            check(false, "单点应报错");
        } catch (TrackParser.ParseException e) {
            check(true, "单点轨迹报错");
        }

        System.out.println("== 转向识别（无噪声）==");
        TrackEngine eng = new TrackEngine(t);
        List<TrackEngine.Event> ev = eng.events();
        check(ev.size() == 3, "事件数=3（右转、左转、到达）：" + ev.size());
        if (ev.size() == 3) {
            check(ev.get(0).turn.equals("right") && Math.abs(ev.get(0).s - 500) < 25,
                    "第1个：右转@500m：" + ev.get(0).turn + "@" + (int) ev.get(0).s);
            check(ev.get(1).turn.equals("left") && Math.abs(ev.get(1).s - 1000) < 25,
                    "第2个：左转@1000m：" + ev.get(1).turn + "@" + (int) ev.get(1).s);
            check(ev.get(2).turn.equals("arrive"), "第3个：到达");
        }

        System.out.println("== 转向识别（2m 高斯噪声）==");
        Track tn = TrackParser.parse(gpx(true), "x");
        TrackEngine en = new TrackEngine(tn);
        check(en.events().size() == 3, "噪声下事件数仍为 3：" + en.events().size());

        System.out.println("== 匹配 ==");
        double[] p = at(200, 3);
        TrackEngine.State s = eng.update(p[0], p[1], 1.4, 5);
        check(!s.offRoute && Math.abs(s.s - 200) < 12, "200m 处：s=" + (int) s.s);
        check(s.next.turn.equals("right") && Math.abs(s.distToNext - 300) < 25,
                "下一个右转，距离≈300：" + (int) s.distToNext);
        check(Math.abs(s.remainMeters - 1100) < 25, "剩余≈1100：" + (int) s.remainMeters);
        for (double d = 250; d <= 500; d += 50) { p = at(d, 0); eng.update(p[0], p[1], 1.4, 5); }
        for (double d = 50; d <= 300; d += 50) { p = at(500, d); s = eng.update(p[0], p[1], 1.4, 5); }
        check(s.next.turn.equals("left"), "东行段中，下一个是左转：" + s.next.turn + " " + (int) s.distToNext);
        for (double d = 350; d <= 500; d += 50) { p = at(500, d); eng.update(p[0], p[1], 1.4, 5); }
        for (double d = 550; d <= 700; d += 50) { p = at(d, 500); s = eng.update(p[0], p[1], 1.4, 5); }
        check(s.next.turn.equals("arrive") && Math.abs(s.distToNext - 100) < 20, "北行末段，到达前：" + (int) s.distToNext);
        p = at(800, 500);
        s = eng.update(p[0], p[1], 1.4, 5);
        s = eng.update(p[0], p[1], 1.4, 5);
        check(s.arrived, "终点附近判定到达");

        System.out.println("== 偏航 ==");
        TrackEngine e2 = new TrackEngine(t);
        p = at(100, 0); e2.update(p[0], p[1], 1.4, 5);
        p = at(150, 120);
        TrackEngine.State o = e2.update(p[0], p[1], 1.4, 5);
        check(!o.offRoute, "第1次离线不立刻报偏航");
        o = e2.update(p[0], p[1], 1.4, 5);
        o = e2.update(p[0], p[1], 1.4, 5);
        check(o.offRoute && o.offDistance > 100, "连续 3 次离线判偏航：" + (int) o.offDistance + "m");
        p = at(250, 2);
        o = e2.update(p[0], p[1], 1.4, 5);
        check(!o.offRoute && Math.abs(o.s - 250) < 12, "回到轨迹恢复：s=" + (int) o.s);

        System.out.println("== 偏航迟滞 ==");
        TrackEngine hy = new TrackEngine(t);
        p = at(100, 0); hy.update(p[0], p[1], 1.4, 5);
        p = at(110, 45);
        for (int i = 0; i < 3; i++) o = hy.update(p[0], p[1], 1.4, 5);
        check(o.offRoute, "离轨 45m 连续 3 次判偏航");
        p = at(120, 30);
        o = hy.update(p[0], p[1], 1.4, 5);
        check(o.offRoute, "回到 30m（介于回归阈值与偏航阈值之间）仍保持偏航，不抖动：" + (int) o.offDistance);
        p = at(130, 10);
        o = hy.update(p[0], p[1], 1.4, 5);
        check(!o.offRoute, "回到 10m 内恢复");

        System.out.println("== 转向分档 / 相邻去重 ==");
        // 北行 -> 急右转（约 135°，折向东南）
        StringBuilder sh = new StringBuilder("<gpx><trk><trkseg>");
        double[][] sharp = {{0,0},{100,0},{200,0},{100,100},{0,200}};
        for (double[] q : sharp) { double[] g2 = at(q[0], q[1]); sh.append("<trkpt lat=\"" + g2[0] + "\" lon=\"" + g2[1] + "\"/>"); }
        sh.append("</trkseg></trk></gpx>");
        List<TrackEngine.Event> se = new TrackEngine(TrackParser.parse(sh.toString(), "sharp")).events();
        check(se.size() == 2 && se.get(0).action.equals("急右转"), "135° 判急右转：" + (se.size() > 0 ? se.get(0).action : "无"));
        check(se.get(0).turn.equals("sharp-right"), "急右转使用 sharp-right 图标：" + se.get(0).turn);
        // 两个间隔 25m 的右转（锯齿）只保留一个
        StringBuilder zz = new StringBuilder("<gpx><trk><trkseg>");
        double[][] zig2 = {{0,0},{200,0},{200,25},{400,25}};
        for (double[] q : zig2) { double[] g2 = at(q[0], q[1]); zz.append("<trkpt lat=\"" + g2[0] + "\" lon=\"" + g2[1] + "\"/>"); }
        zz.append("</trkseg></trk></gpx>");
        List<TrackEngine.Event> ze = new TrackEngine(TrackParser.parse(zz.toString(), "zig")).events();
        int zt = 0; for (TrackEngine.Event x : ze) if (x.type == TrackEngine.TYPE_TURN) zt++;
        check(zt <= 1, "间隔 25m 的右转再左转（Z 形）去重后至多 1 个转向：" + zt);

        System.out.println("== pointAt / headingAt ==");
        double[] pa = t.pointAt(250);
        check(Track.distance(pa[0], pa[1], at(250, 0)[0], at(250, 0)[1]) < 2, "250m 处的点在北行段上");
        check(Math.abs(t.headingAt(250)) < 3 || Math.abs(t.headingAt(250) - 360) < 3, "北行段航向≈0°：" + (int) t.headingAt(250));
        check(Math.abs(t.headingAt(700) - 90) < 3, "东行段航向≈90°：" + (int) t.headingAt(700));
        double[] pe = t.pointAt(99999);
        check(Track.distance(pe[0], pe[1], t.lat[t.size() - 1], t.lon[t.size() - 1]) < 0.01, "越界取终点");

        System.out.println("== 反向轨迹 ==");
        Track rv = t.reversed();
        check(rv.size() == t.size(), "反向后点数不变");
        check(Math.abs(rv.totalMeters() - t.totalMeters()) < 0.5, "反向后总里程不变");
        check(rv.lat[0] == t.lat[t.size() - 1] && rv.lon[0] == t.lon[t.size() - 1], "反向后起点=原终点");
        check(rv.lat[rv.size() - 1] == t.lat[0], "反向后终点=原起点");
        List<TrackEngine.Event> fwd = new TrackEngine(t).events();
        List<TrackEngine.Event> bwd = new TrackEngine(rv).events();
        int ft = 0, bt = 0;
        for (TrackEngine.Event x : fwd) if (x.type == TrackEngine.TYPE_TURN) ft++;
        for (TrackEngine.Event x : bwd) if (x.type == TrackEngine.TYPE_TURN) bt++;
        check(ft == bt, "反向后转向点数量不变：" + ft + " vs " + bt);
        TrackEngine.Event f1 = null, b1 = null;
        for (TrackEngine.Event x : fwd) if (x.type == TrackEngine.TYPE_TURN) { f1 = x; break; }
        for (TrackEngine.Event x : bwd) if (x.type == TrackEngine.TYPE_TURN) { b1 = x; } // 取最后一个
        if (f1 != null && b1 != null) {
            boolean fl = f1.turn.contains("left"), bl = b1.turn.contains("left");
            check(fl != bl, "原首个转向与反向后最后一个转向左右互换：" + f1.turn + " -> " + b1.turn);
        }

        System.out.println("== 环线起点并列 ==");
        StringBuilder sb = new StringBuilder("<gpx><trk><trkseg>");
        double[][] sq = {{0,0},{0,200},{200,200},{200,0},{0,0}};
        for (double[] q : sq) { double[] g = at(q[0], q[1]); sb.append("<trkpt lat=\"" + g[0] + "\" lon=\"" + g[1] + "\"/>"); }
        sb.append("</trkseg></trk></gpx>");
        TrackEngine lp = new TrackEngine(TrackParser.parse(sb.toString(), "loop"));
        p = at(0, 2);
        s = lp.update(p[0], p[1], 1, 5);
        check(s.s < 20, "环线起点首次定位取里程小的一端：s=" + (int) s.s);

        System.out.println("== 坐标转换 ==");
        double[] g = CoordTransform.wgs84ToGcj02(39.9, 116.4);
        double off = Track.distance(39.9, 116.4, g[0], g[1]);
        check(off > 100 && off < 800, "北京 WGS→GCJ 偏移合理：" + (int) off + "m");
        double[] w = CoordTransform.gcj02ToWgs84(g[0], g[1]);
        check(Track.distance(39.9, 116.4, w[0], w[1]) < 1.0, "GCJ→WGS 往返误差<1m");
        double[] f = CoordTransform.wgs84ToGcj02(48.85, 2.35);
        check(f[0] == 48.85 && f[1] == 2.35, "境外不偏移");

        System.out.println(fails == 0 ? "\n全部通过" : "\n失败 " + fails + " 项");
        System.exit(fails == 0 ? 0 : 1);
    }
}
