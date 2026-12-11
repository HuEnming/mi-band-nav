package cn.dsh.gaodenav;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;

/**
 * 轨迹导航首页（底部「轨迹」标签进入）：导入 GPX / KML，或从「最近导入」里一点即走。
 * 真正的导航页面是 {@link TrackNavActivity}。
 */
public class TrackHomeActivity extends Activity {

    private static final int BLUE = 0xFF1677FF;
    private static final int TEXT_DARK = 0xFF1F2329;
    private static final int TEXT_GRAY = 0xFF6B7280;
    private static final int BG = 0xFFF5F6F8;

    private LinearLayout listBox;
    private TextView runningBanner;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.setFillViewport(true);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(16), dp(24), dp(16), dp(24));

        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(text("轨迹导航", TEXT_DARK, 22, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView close = text("✕", TEXT_GRAY, 20, false);
        close.setPadding(dp(12), dp(4), dp(4), dp(4));
        close.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                finish();
            }
        });
        head.addView(close);
        page.addView(head);

        page.addView(text("导入 GPX / KML 轨迹，沿着轨迹导航并同步到手环。不依赖高德导航，也不需要 Key。",
                TEXT_GRAY, 12, false), margins(0, dp(6), 0, dp(16)));

        runningBanner = text("", Color.WHITE, 14, true);
        runningBanner.setGravity(Gravity.CENTER);
        runningBanner.setBackground(rounded(0xFF2FBF71, 12));
        runningBanner.setVisibility(View.GONE);
        runningBanner.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                startActivity(new Intent(TrackHomeActivity.this, TrackNavActivity.class));
            }
        });
        page.addView(runningBanner, fixed(48, 0, 0, 0, 12));

        Button importBtn = flat("导入轨迹文件", true);
        importBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                startActivity(new Intent(TrackHomeActivity.this, TrackNavActivity.class)
                        .putExtra("pick", true));
            }
        });
        page.addView(importBtn, fixed(48, 0, 0, 0, 20));

        page.addView(text("最近导入", TEXT_GRAY, 13, false), margins(dp(4), 0, 0, dp(8)));
        listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        page.addView(listBox);

        scroll.addView(page);
        setContentView(scroll);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (TrackNavService.running && TrackNavService.track != null) {
            String n = TrackNavService.track.name.length() > 0 ? TrackNavService.track.name : "轨迹";
            runningBanner.setText("导航进行中：" + n + "  ›");
            runningBanner.setVisibility(View.VISIBLE);
        } else {
            runningBanner.setVisibility(View.GONE);
        }
        renderList();
    }

    private void renderList() {
        listBox.removeAllViews();
        final List<TrackStore.Item> items = TrackStore.list(this);
        if (items.isEmpty()) {
            TextView empty = text("还没有导入过轨迹。点上方按钮选择 GPX / KML 文件，"
                    + "也可以在文件管理器或其它 App 里用本 App 打开轨迹文件。", TEXT_GRAY, 12, false);
            empty.setPadding(dp(4), dp(4), dp(4), 0);
            listBox.addView(empty);
            return;
        }
        for (int i = 0; i < items.size(); i++) {
            final TrackStore.Item it = items.get(i);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setBackground(rounded(Color.WHITE, 12));
            row.setPadding(dp(14), dp(12), dp(14), dp(12));
            TextView name = text(it.name, TEXT_DARK, 15, true);
            name.setSingleLine(true);
            name.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(name);
            row.addView(text(TrackStore.describe(it), TEXT_GRAY, 12, false), margins(0, dp(3), 0, 0));
            row.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    open(it);
                }
            });
            row.setOnLongClickListener(new View.OnLongClickListener() {
                public boolean onLongClick(View v) {
                    confirmDelete(it);
                    return true;
                }
            });
            listBox.addView(row, margins(0, 0, 0, dp(8)));
        }
        listBox.addView(text("长按可删除", 0xFFB0B6BF, 11, false), margins(dp(4), dp(2), 0, 0));
    }

    private void open(TrackStore.Item it) {
        Intent i = new Intent(this, TrackNavActivity.class);
        i.setData(Uri.fromFile(TrackStore.file(this, it.id)));
        i.putExtra("track_name", it.name);
        startActivity(i);
    }

    private void confirmDelete(final TrackStore.Item it) {
        new AlertDialog.Builder(this)
                .setTitle("删除「" + it.name + "」？")
                .setMessage("只删除本 App 里保存的副本，不影响原文件。")
                .setPositiveButton("删除", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        TrackStore.remove(TrackHomeActivity.this, it.id);
                        renderList();
                    }
                })
                .setNegativeButton("取消", null).show();
    }

    // ---------------------------------------------------------------- 小工具

    private Button flat(String label, boolean primary) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        b.setTextColor(primary ? Color.WHITE : BLUE);
        b.setBackground(rounded(primary ? BLUE : 0xFFEAF2FF, 12));
        b.setStateListAnimator(null);
        b.setElevation(0);
        b.setPadding(0, 0, 0, 0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setIncludeFontPadding(false);
        b.setGravity(Gravity.CENTER);
        return b;
    }

    private TextView text(String s, int color, int sp, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(color);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        if (bold) {
            t.setTypeface(Typeface.DEFAULT_BOLD);
        }
        return t;
    }

    private GradientDrawable rounded(int color, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    private LinearLayout.LayoutParams margins(int l, int t, int r, int b) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(l, t, r, b);
        return lp;
    }

    private LinearLayout.LayoutParams fixed(int heightDp, int l, int t, int r, int bDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(heightDp));
        lp.setMargins(l, t, r, dp(bDp));
        return lp;
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }
}
