package cn.dsh.gaodenav;

import java.util.ArrayList;
import java.util.List;

/**
 * 沿轨迹导航引擎（纯 Java，不依赖 Android，可在 JVM 上离线自测）。
 *
 * 做三件事：
 *  1. 预处理：识别轨迹上的转向点（{@link Event}），末尾追加「到达」。
 *  2. 匹配：把每个 GPS 点投影到折线上，得到已走里程 s，只在 s 附近的窗口里搜索，
 *     避免往返/自交轨迹跳段；连续多次离线才判偏航，并在偏航后全局重新捕获。
 *  3. 输出：下一转向点、距离、剩余里程、剩余时间估计。
 */
public final class TrackEngine {

    /** 转向点 */
    public static final class Event {
        public final double s;       // 沿轨迹里程（米）
        public final String turn;    // NavFrame.TURNS 之一
        public final String action;  // 中文动作
        public final int type;       // 见 TYPE_*
        public final double lat;
        public final double lon;

        Event(double s, String turn, String action, int type, double lat, double lon) {
            this.s = s;
            this.turn = turn;
            this.action = action;
            this.type = type;
            this.lat = lat;
            this.lon = lon;
        }
    }

    public static final int TYPE_TURN = 0;
    public static final int TYPE_ARRIVE = 1;

    /** 一次定位更新的结果 */
    public static final class State {
        public boolean offRoute;
        public boolean arrived;
        public double s;              // 已走里程
        public double remainMeters;   // 剩余里程
        public double offDistance;    // 离轨迹距离（米）
        public double distToNext;     // 到下一事件的距离（米）
        public int nextIndex;         // 下一事件在 events 中的下标
        public Event next;
        public int remainSeconds;     // 估算剩余秒数，-1 未知
        public double matchLat;       // 匹配到轨迹上的点
        public double matchLon;
    }

    // -------- 可调参数
    /** 重采样间隔（米） */
    static final double STEP = 5.0;
    /** 计算方位变化的前后窗口（米） */
    static final double WIN = 30.0;
    /** 单个转向的最小总偏转角（度） */
    static final double TURN_MIN_DEG = 35.0;
    /** 判定一个点处于「转弯中」的局部偏转角下限（度） */
    static final double TURN_LOCAL_DEG = 12.0;
    /** 转弯区域内允许的最大间隔（米），超过则分成两个转向 */
    static final double TURN_GAP_M = 20.0;
    /** 相邻两个转向的最小间距（米） */
    static final double MIN_TURN_SPACING_M = 40.0;
    static final double OFF_ROUTE_MIN_M = 35.0;
    /** 偏航后需回到该比例 × 偏航阈值以内才算回归（迟滞） */
    static final double BACK_RATIO = 0.65;
    static final int OFF_ROUTE_COUNT = 3;
    /** 转向点过后多少米视为已通过 */
    static final double PASSED_M = 15.0;
    static final double ARRIVE_M = 20.0;
    static final double DEFAULT_SPEED = 1.2;

    private final Track track;
    private final List<Event> events = new ArrayList<Event>();
    /** 与 events 中转向点一一对应的偏转角，用于相邻转向去重 */
    private final List<Double> angles = new ArrayList<Double>();

    private boolean located;
    private double lastS;
    private int offCount;
    private boolean off;
    private double speedEma = DEFAULT_SPEED;

    public TrackEngine(Track track) {
        this.track = track;
        detectTurns();
    }

    public Track track() {
        return track;
    }

    public List<Event> events() {
        return events;
    }

    // ================================================================ 转向识别

    private void detectTurns() {
        double total = track.totalMeters();
        int n = (int) Math.floor(total / STEP) + 1;
        if (n < 3) {
            events.add(arriveEvent());
            return;
        }
        // 1) 等间距重采样
        double[] la = new double[n];
        double[] lo = new double[n];
        int seg = 0;
        for (int k = 0; k < n; k++) {
            double s = Math.min(k * STEP, total);
            while (seg < track.size() - 2 && track.cum[seg + 1] < s) {
                seg++;
            }
            double len = track.cum[seg + 1] - track.cum[seg];
            double t = len <= 0 ? 0 : (s - track.cum[seg]) / len;
            t = Math.max(0, Math.min(1, t));
            la[k] = track.lat[seg] + (track.lat[seg + 1] - track.lat[seg]) * t;
            lo[k] = track.lon[seg] + (track.lon[seg + 1] - track.lon[seg]) * t;
        }
        int w = (int) Math.round(WIN / STEP);
        // 2) 局部偏转角：delta[k] = 出向方位 - 入向方位
        double[] delta = new double[n];
        for (int k = w; k < n - w; k++) {
            double bin = Track.bearing(la[k - w], lo[k - w], la[k], lo[k]);
            double bout = Track.bearing(la[k], lo[k], la[k + w], lo[k + w]);
            delta[k] = norm(bout - bin);
        }
        // 3) 把连续的「在转弯」的点聚成一个转向区
        int gap = (int) Math.round(TURN_GAP_M / STEP);
        int k = w;
        while (k < n - w) {
            if (Math.abs(delta[k]) < TURN_LOCAL_DEG) {
                k++;
                continue;
            }
            int start = k;
            int end = k;
            int lastHit = k;
            double sign = Math.signum(delta[k]);
            int j = k + 1;
            while (j < n - w && j - lastHit <= gap) {
                if (Math.abs(delta[j]) >= TURN_LOCAL_DEG && Math.signum(delta[j]) == sign) {
                    lastHit = j;
                    end = j;
                }
                j++;
            }
            k = end + 1;
            // 区域总偏转 = 区域后方位 - 区域前方位
            int a = Math.max(0, start - w);
            int b = Math.min(n - 1, end + w);
            double bin = Track.bearing(la[a], lo[a], la[start], lo[start]);
            double bout = Track.bearing(la[end], lo[end], la[b], lo[b]);
            double sum = norm(bout - bin);
            if (Math.abs(sum) < TURN_MIN_DEG) {
                continue;
            }
            // 取区域内偏转最大的点作为转向位置
            int peak = start;
            for (int p = start; p <= end; p++) {
                if (Math.abs(delta[p]) > Math.abs(delta[peak])) {
                    peak = p;
                }
            }
            addTurn(peak * STEP, sum, la[peak], lo[peak]);
        }
        // 与终点过近的转向没有意义，由「到达」代替
        while (!events.isEmpty() && total - events.get(events.size() - 1).s < ARRIVE_M) {
            events.remove(events.size() - 1);
            angles.remove(angles.size() - 1);
        }
        events.add(arriveEvent());
    }

    private Event arriveEvent() {
        int last = track.size() - 1;
        return new Event(track.totalMeters(), "arrive", "到达终点", TYPE_ARRIVE,
                track.lat[last], track.lon[last]);
    }

    private void addTurn(double s, double deg, double lat, double lon) {
        double a = Math.abs(deg);
        boolean left = deg < 0;
        String turn;
        String action;
        if (a >= 160) {
            turn = left ? "uturn-left" : "uturn-right";
            action = "掉头";
        } else if (a >= 115) {
            turn = left ? "sharp-left" : "sharp-right";
            action = left ? "急左转" : "急右转";
        } else if (a >= 60) {
            turn = left ? "left" : "right";
            action = left ? "左转" : "右转";
        } else {
            turn = left ? "slight-left" : "slight-right";
            action = left ? "左前方" : "右前方";
        }
        // 相邻转向过近（S 弯 / 锯齿）：只保留偏转更大的一个
        if (!angles.isEmpty()) {
            Event prev = events.get(events.size() - 1);
            if (prev.type == TYPE_TURN && s - prev.s < MIN_TURN_SPACING_M) {
                if (a > Math.abs(angles.get(angles.size() - 1))) {
                    events.remove(events.size() - 1);
                    angles.remove(angles.size() - 1);
                } else {
                    return;
                }
            }
        }
        angles.add(deg);
        events.add(new Event(s, turn, action, TYPE_TURN, lat, lon));
    }

    /** 归一化到 (-180, 180]；负为左转，正为右转 */
    static double norm(double d) {
        double r = d % 360.0;
        if (r > 180) {
            r -= 360;
        }
        if (r <= -180) {
            r += 360;
        }
        return r;
    }

    // ================================================================ 匹配

    /**
     * @param speed    GPS 速度 m/s，未知传 -1
     * @param accuracy GPS 水平精度（米），未知传 -1
     */
    public State update(double lat, double lon, double speed, double accuracy) {
        double offLimit = OFF_ROUTE_MIN_M;
        if (accuracy > 0) {
            offLimit = Math.max(OFF_ROUTE_MIN_M, accuracy * 2.0);
        }
        // 迟滞：已偏航时要回到更近的范围才算回归
        double limit = off ? Math.max(20.0, offLimit * BACK_RATIO) : offLimit;
        double[] m;
        if (!located) {
            m = nearest(lat, lon, 0, track.totalMeters(), true);
            located = true;
            lastS = m[0];
            off = m[1] > offLimit;
            offCount = off ? OFF_ROUTE_COUNT : 0;
        } else {
            double lo = Math.max(0, lastS - 60);
            double hi = Math.min(track.totalMeters(), lastS + 400);
            m = nearest(lat, lon, lo, hi, false);
            if (m[1] <= limit) {
                offCount = 0;
                off = false;
                lastS = m[0];
            } else {
                offCount++;
                if (offCount >= OFF_ROUTE_COUNT || off) {
                    off = true;
                    // 偏航后全局重新捕获：回到轨迹附近（含迟滞）就恢复
                    double[] g = nearest(lat, lon, 0, track.totalMeters(), true);
                    if (g[1] <= limit) {
                        m = g;
                        lastS = g[0];
                        off = false;
                        offCount = 0;
                    } else if (g[1] < m[1]) {
                        m = g;
                    }
                }
            }
        }
        if (speed >= 0.4 && speed < 25) {
            speedEma = speedEma * 0.9 + speed * 0.1;
        }
        return buildState(m, lastS);
    }

    private State buildState(double[] m, double s) {
        State st = new State();
        double total = track.totalMeters();
        st.s = s;
        st.offDistance = m[1];
        st.offRoute = off;
        st.matchLat = m[2];
        st.matchLon = m[3];
        st.remainMeters = Math.max(0, total - s);
        double sp = Math.max(0.5, speedEma);
        st.remainSeconds = (int) Math.round(st.remainMeters / sp);
        int idx = events.size() - 1;
        for (int i = 0; i < events.size(); i++) {
            if (events.get(i).s > s - PASSED_M) {
                idx = i;
                break;
            }
        }
        st.nextIndex = idx;
        st.next = events.get(idx);
        st.distToNext = Math.max(0, st.next.s - s);
        st.arrived = !off && st.remainMeters <= ARRIVE_M && s > total - ARRIVE_M - 1;
        return st;
    }

    /**
     * 在里程区间 [sLo, sHi] 对应的线段上找离 (lat,lon) 最近的投影。
     *
     * @param preferLow 并列（距离差 < 10 米）时优先里程小的，用于环线起点
     * @return {s, 距离, 投影纬度, 投影经度}
     */
    private double[] nearest(double lat, double lon, double sLo, double sHi, boolean preferLow) {
        int n = track.size();
        int i0 = segmentAt(sLo);
        int i1 = Math.min(n - 2, segmentAt(sHi));
        double cosLat = Math.cos(Math.toRadians(lat));
        // 第一遍：最近的一段
        double dmin = Double.MAX_VALUE;
        int best = i0;
        for (int i = i0; i <= i1; i++) {
            double d = project(i, lat, lon, cosLat)[0];
            if (d < dmin) {
                dmin = d;
                best = i;
            }
        }
        // 第二遍：环线起终点重合等情况，里程相差 >50m 的另一处也同样近（<10m 内）时取里程小的
        int pick = best;
        if (preferLow) {
            for (int i = i0; i < best; i++) {
                if (track.cum[i] < track.cum[best] - 50.0
                        && project(i, lat, lon, cosLat)[0] <= dmin + 10.0) {
                    pick = i;
                    break;
                }
            }
        }
        double[] r = project(pick, lat, lon, cosLat);
        double t = r[1];
        return new double[] {
                track.cum[pick] + (track.cum[pick + 1] - track.cum[pick]) * t,
                r[0],
                track.lat[pick] + (track.lat[pick + 1] - track.lat[pick]) * t,
                track.lon[pick] + (track.lon[pick + 1] - track.lon[pick]) * t};
    }

    /** 点到第 i 段的距离（米）与投影参数 t：{d, t} */
    private double[] project(int i, double lat, double lon, double cosLat) {
        double ax = (track.lon[i] - lon) * 111195.0 * cosLat;
        double ay = (track.lat[i] - lat) * 111195.0;
        double bx = (track.lon[i + 1] - lon) * 111195.0 * cosLat;
        double by = (track.lat[i + 1] - lat) * 111195.0;
        double dx = bx - ax;
        double dy = by - ay;
        double len2 = dx * dx + dy * dy;
        double t = len2 <= 0 ? 0 : -(ax * dx + ay * dy) / len2;
        t = Math.max(0, Math.min(1, t));
        double px = ax + dx * t;
        double py = ay + dy * t;
        return new double[] {Math.sqrt(px * px + py * py), t};
    }

    /** 包含里程 s 的线段下标（二分） */
    private int segmentAt(double s) {
        int lo = 0;
        int hi = track.size() - 2;
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (track.cum[mid] <= s) {
                lo = mid;
            } else {
                hi = mid - 1;
            }
        }
        return lo;
    }
}
