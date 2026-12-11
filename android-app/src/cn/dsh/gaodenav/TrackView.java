package cn.dsh.gaodenav;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;

import java.util.List;

/**
 * 轨迹预览：不依赖地图瓦片，只画折线、转向点、起终点和当前位置。
 * 北向朝上，等比缩放到视图内。
 */
public class TrackView extends View {

    private Track track;
    private List<TrackEngine.Event> events;
    private double curLat = Double.NaN;
    private double curLon = Double.NaN;
    private int nextIndex = -1;
    private boolean off;

    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();

    // 缓存的投影范围
    private double minX;
    private double minY;
    private double scale = 1;
    private double offX;
    private double offY;
    private int cachedW = -1;
    private int cachedH = -1;
    private double[] xs;
    private double[] ys;

    public TrackView(Context c) {
        super(c);
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeJoin(Paint.Join.ROUND);
        line.setStrokeCap(Paint.Cap.ROUND);
        txt.setTextSize(28);
        txt.setColor(0xFF6B7280);
    }

    public void setTrack(Track t, List<TrackEngine.Event> ev) {
        track = t;
        events = ev;
        xs = null;
        cachedW = -1;
        curLat = Double.NaN;
        nextIndex = -1;
        invalidate();
    }

    public void setPosition(double lat, double lon, int next, boolean offRoute) {
        curLat = lat;
        curLon = lon;
        nextIndex = next;
        off = offRoute;
        invalidate();
    }

    private void layout(int w, int h) {
        int n = track.size();
        xs = new double[n];
        ys = new double[n];
        double lat0 = track.lat[0];
        double cos = Math.cos(Math.toRadians(lat0));
        double x0 = Double.MAX_VALUE;
        double x1 = -Double.MAX_VALUE;
        double y0 = Double.MAX_VALUE;
        double y1 = -Double.MAX_VALUE;
        for (int i = 0; i < n; i++) {
            xs[i] = (track.lon[i] - track.lon[0]) * cos;
            ys[i] = track.lat[i] - lat0;
            x0 = Math.min(x0, xs[i]);
            x1 = Math.max(x1, xs[i]);
            y0 = Math.min(y0, ys[i]);
            y1 = Math.max(y1, ys[i]);
        }
        double pad = 36;
        double dx = Math.max(1e-9, x1 - x0);
        double dy = Math.max(1e-9, y1 - y0);
        scale = Math.min((w - 2 * pad) / dx, (h - 2 * pad) / dy);
        minX = x0;
        minY = y0;
        offX = (w - dx * scale) / 2;
        offY = (h - dy * scale) / 2;
        cachedW = w;
        cachedH = h;
    }

    private float px(double x) {
        return (float) (offX + (x - minX) * scale);
    }

    private float py(double y, int h) {
        return (float) (h - (offY + (y - minY) * scale));
    }

    @Override
    protected void onDraw(Canvas c) {
        super.onDraw(c);
        int w = getWidth();
        int h = getHeight();
        if (track == null || track.size() < 2) {
            txt.setTextAlign(Paint.Align.CENTER);
            c.drawText("尚未导入轨迹", w / 2f, h / 2f, txt);
            return;
        }
        if (xs == null || cachedW != w || cachedH != h) {
            layout(w, h);
        }
        // 折线（点太多时按步长抽稀，只影响绘制）
        int n = track.size();
        int stride = Math.max(1, n / 3000);
        path.reset();
        for (int i = 0; i < n; i += stride) {
            float x = px(xs[i]);
            float y = py(ys[i], h);
            if (i == 0) {
                path.moveTo(x, y);
            } else {
                path.lineTo(x, y);
            }
        }
        path.lineTo(px(xs[n - 1]), py(ys[n - 1], h));
        line.setColor(0xFF9CA3AF);
        line.setStrokeWidth(8);
        c.drawPath(path, line);

        // 转向点
        double lat0 = track.lat[0];
        double cos = Math.cos(Math.toRadians(lat0));
        if (events != null) {
            for (int i = 0; i < events.size(); i++) {
                TrackEngine.Event e = events.get(i);
                float x = px((e.lon - track.lon[0]) * cos);
                float y = py(e.lat - lat0, h);
                if (e.type == TrackEngine.TYPE_ARRIVE) {
                    dot.setColor(0xFFE5484D);
                    c.drawCircle(x, y, 14, dot);
                } else {
                    dot.setColor(i == nextIndex ? 0xFF1677FF : 0xFFF59E0B);
                    c.drawCircle(x, y, i == nextIndex ? 13 : 8, dot);
                }
            }
        }
        // 起点
        dot.setColor(0xFF22C55E);
        c.drawCircle(px(xs[0]), py(ys[0], h), 14, dot);

        // 当前位置
        if (!Double.isNaN(curLat)) {
            float x = px((curLon - track.lon[0]) * cos);
            float y = py(curLat - lat0, h);
            dot.setColor(off ? 0xFFE5484D : 0xFF1677FF);
            c.drawCircle(x, y, 17, dot);
            dot.setColor(0xFFFFFFFF);
            c.drawCircle(x, y, 8, dot);
        }
    }
}
