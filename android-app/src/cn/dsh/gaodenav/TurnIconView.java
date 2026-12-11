package cn.dsh.gaodenav;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;

/**
 * 转向箭头图标（白色线条，画在彩色面板上），按 NavFrame 的 turn 取值绘制：
 * straight / left / right / slight-left / slight-right / uturn-left / uturn-right / arrive。
 * 「急转」与「掉头」共用 uturn-* 取值，靠动作文字区分：含「掉头」画 U 形，否则画大于 90° 的急转箭头。
 */
public class TurnIconView extends View {

    private String turn = "straight";
    private boolean uShape;
    private int color = 0xFFFFFFFF;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();

    public TurnIconView(Context c) {
        super(c);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);
    }

    public void setTurn(String turn, String action) {
        this.turn = turn == null ? "straight" : turn;
        this.uShape = action != null && action.contains("掉头");
        invalidate();
    }

    public void setColor(int c) {
        color = c;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        super.onDraw(c);
        float w = getWidth();
        float h = getHeight();
        float s = Math.min(w, h);
        p.setColor(color);
        p.setStrokeWidth(s * 0.13f);

        if ("arrive".equals(turn)) {
            drawArrive(c, w, h, s);
            return;
        }
        if (turn.startsWith("uturn") && uShape) {
            drawU(c, w, h, s, turn.endsWith("left"));
            return;
        }
        double deg;
        if ("left".equals(turn)) {
            deg = -90;
        } else if ("right".equals(turn)) {
            deg = 90;
        } else if ("slight-left".equals(turn)) {
            deg = -42;
        } else if ("slight-right".equals(turn)) {
            deg = 42;
        } else if ("uturn-left".equals(turn) || "sharp-left".equals(turn)) {
            deg = -135;
        } else if ("uturn-right".equals(turn) || "sharp-right".equals(turn)) {
            deg = 135;
        } else {
            deg = 0;
        }
        drawBend(c, w, h, s, deg);
    }

    /** 先直行到拐点，再按 deg（相对正前方，顺时针为正）转向并画箭头 */
    private void drawBend(Canvas c, float w, float h, float s, double deg) {
        float cx = w / 2f;
        float cy = h / 2f;
        float x0 = cx;
        float y0 = cy + s * 0.42f;
        path.reset();
        path.moveTo(x0, y0);
        float ex;
        float ey;
        double rad = Math.toRadians(deg);
        if (deg == 0) {
            ex = cx;
            ey = cy - s * 0.40f;
            path.lineTo(ex, ey);
        } else {
            float px = cx;
            float py = cy + s * 0.08f;
            float len = s * 0.38f;
            ex = (float) (px + Math.sin(rad) * len);
            ey = (float) (py - Math.cos(rad) * len);
            path.lineTo(px, py);
            path.lineTo(ex, ey);
        }
        c.drawPath(path, p);
        arrowHead(c, ex, ey, rad, s);
    }

    private void arrowHead(Canvas c, float ex, float ey, double rad, float s) {
        float hl = s * 0.22f;
        double a1 = rad + Math.toRadians(150);
        double a2 = rad - Math.toRadians(150);
        path.reset();
        path.moveTo((float) (ex + Math.sin(a1) * hl), (float) (ey - Math.cos(a1) * hl));
        path.lineTo(ex, ey);
        path.lineTo((float) (ex + Math.sin(a2) * hl), (float) (ey - Math.cos(a2) * hl));
        c.drawPath(path, p);
    }

    private void drawU(Canvas c, float w, float h, float s, boolean left) {
        c.save();
        if (!left) {
            c.scale(-1f, 1f, w / 2f, h / 2f);
        }
        float cx = w / 2f;
        float r = s * 0.2f;
        float xr = cx + r;
        float xl = cx - r;
        float top = h * 0.5f - s * 0.18f;
        path.reset();
        path.moveTo(xr, h * 0.5f + s * 0.42f);
        path.lineTo(xr, top);
        path.arcTo(new RectF(xl, top - r, xr, top + r), 0f, -180f);
        path.lineTo(xl, h * 0.5f + s * 0.12f);
        c.drawPath(path, p);
        // 箭头朝下
        float ex = xl;
        float ey = h * 0.5f + s * 0.2f;
        arrowHead(c, ex, ey, Math.toRadians(180), s);
        c.restore();
    }

    private void drawArrive(Canvas c, float w, float h, float s) {
        float cx = w / 2f;
        float cy = h / 2f;
        p.setStyle(Paint.Style.STROKE);
        c.drawCircle(cx, cy - s * 0.05f, s * 0.26f, p);
        p.setStyle(Paint.Style.FILL);
        c.drawCircle(cx, cy - s * 0.05f, s * 0.08f, p);
        p.setStyle(Paint.Style.STROKE);
        c.drawLine(cx, cy + s * 0.22f, cx, cy + s * 0.42f, p);
    }
}
