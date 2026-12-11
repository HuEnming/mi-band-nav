package cn.dsh.gaodenav;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.amap.api.maps.AMap;
import com.amap.api.maps.CameraUpdateFactory;
import com.amap.api.maps.MapView;
import com.amap.api.maps.model.BitmapDescriptorFactory;
import com.amap.api.maps.model.CameraPosition;
import com.amap.api.maps.model.LatLng;
import com.amap.api.maps.model.LatLngBounds;
import com.amap.api.maps.model.Marker;
import com.amap.api.maps.model.MarkerOptions;
import com.amap.api.maps.model.Polyline;
import com.amap.api.maps.model.PolylineOptions;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 轨迹导航页：导入 GPX/KML（两步路等 App 导出/分享），沿轨迹导航并同步到手环。
 *
 * 界面与高德导航页保持一致的交互：满屏高德地图（3D 跟随、车头朝上）、顶部转向面板、
 * 底部剩余里程/时间栏与「结束」、「手环已投屏」角标。定位、匹配、发帧在 {@link TrackNavService}
 * （前台服务）里跑，本页只负责显示和控制，息屏后导航照常进行。
 * 未配置高德 Key 时地图无法加载，退回为无底图的轨迹预览。
 */
public class TrackNavActivity extends Activity implements TrackNavService.Listener {

    private static final int REQ_PICK = 3101;
    private static final int REQ_LOC = 3102;

    private static final int GREEN = 0xFF2FBF71;
    private static final int RED = 0xFFE5484D;
    private static final int BLUE = 0xFF1677FF;
    private static final int TEXT_DARK = 0xFF1F2329;
    private static final int TEXT_GRAY = 0xFF6B7280;
    private static final int BG = 0xFFF5F6F8;

    private static final float FOLLOW_ZOOM = 17f;
    private static final float FOLLOW_TILT = 35f;
    /** 用户拖动地图后多久自动回到跟随 */
    private static final long REFOLLOW_MS = 8000L;
    private static final int MAX_DRAW_POINTS = 2500;
    private static final int MAX_TURN_MARKERS = 150;

    private final Handler handler = new Handler(Looper.getMainLooper());

    /** 已导入的轨迹（同一时间只有一条）；reversed 表示反向行走 */
    private Track rawTrack;
    private boolean reversed;
    private Button reverseBtn;
    // 导航中实际走过的轨迹（紫色），与导入的轨迹同时显示
    private Polyline lineTrace;
    private final List<LatLng> tracePts = new ArrayList<LatLng>();
    private int traceUsed;
    private long lastTraceMs;
    private Track track;
    private boolean gcj;
    private boolean warnedCoord;
    private boolean wasRunning;

    // ---- 地图
    private boolean mapMode;
    private MapView mapView;
    private AMap aMap;
    private TrackView fallbackView;
    private Polyline lineDone;
    private Polyline lineTodo;
    private Marker meMarker;
    private LatLng[] decPts;
    private int[] decIdx;
    private boolean follow = true;
    private boolean firstFollow = true;
    private long lastSplitMs;
    private double lastHeading;
    private final Runnable refollow = new Runnable() {
        public void run() {
            follow = true;
            recenterBtn.setVisibility(View.GONE);
        }
    };

    // ---- 界面
    private FrameLayout root;
    private LinearLayout topPanel;
    private TurnIconView turnIcon;
    private TextView distBig;
    private TextView distUnit;
    private TextView actionView;
    private TextView badge;
    private TextView backBtn;
    private CompassView compassView;
    private TextView recenterBtn;
    private LinearLayout preBox;
    private LinearLayout runBox;
    private TextView titleView;
    private TextView infoView;
    private TextView remainView;
    private TextView etaView;
    private TextView statusView;
    private Button startBtn;
    private Button coordBtn;

    // ================================================================ 生命周期

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        AmapPrivacy.init(this);
        mapMode = AmapKey.hasKey(this);
        if (mapMode) {
            AmapKey.apply(this);
        }
        setContentView(buildUi(b));

        Bridge bridge = Bridge.get();
        bridge.init(this);
        if (!bridge.isReady()) {
            bridge.connect(true);
        }
        handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    @Override
    protected void onStart() {
        super.onStart();
        TrackNavService.listener = this;
        wasRunning = TrackNavService.running;
        if (TrackNavService.running && TrackNavService.track != null) {
            restoreFromService();
        }
        onNavChanged();
    }

    @Override
    protected void onStop() {
        if (TrackNavService.listener == this) {
            TrackNavService.listener = null;
        }
        super.onStop();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (mapView != null) {
            try {
                mapView.onResume();
            } catch (Throwable ignore) {
                // ignore
            }
        }
    }

    @Override
    protected void onPause() {
        if (mapView != null) {
            try {
                mapView.onPause();
            } catch (Throwable ignore) {
                // ignore
            }
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (mapView != null) {
            try {
                mapView.onDestroy();
            } catch (Throwable ignore) {
                // ignore
            }
        }
        super.onDestroy();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (mapView != null) {
            try {
                mapView.onSaveInstanceState(out);
            } catch (Throwable ignore) {
                // ignore
            }
        }
    }

    @Override
    public void onBackPressed() {
        if (TrackNavService.running) {
            confirmExit();
        } else {
            super.onBackPressed();
        }
    }

    private void confirmExit() {
        new AlertDialog.Builder(this)
                .setTitle("结束导航？")
                .setPositiveButton("结束", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        TrackNavService.stop(TrackNavActivity.this);
                    }
                })
                .setNegativeButton("继续导航", null).show();
    }

    /** 导航服务在后台仍在运行时，重新打开页面要接回状态 */
    private void restoreFromService() {
        if (track == TrackNavService.track) {
            return;
        }
        track = TrackNavService.track;
        rawTrack = track;
        reversed = false;
        presentTrack();
    }

    private void handleIntent(Intent in) {
        if (in == null) {
            return;
        }
        Uri uri = in.getData();
        if (uri == null && Intent.ACTION_SEND.equals(in.getAction())) {
            Object o = in.getParcelableExtra(Intent.EXTRA_STREAM);
            if (o instanceof Uri) {
                uri = (Uri) o;
            }
        }
        if (uri != null) {
            load(uri, in.getStringExtra("track_name"));
        } else if (in.getBooleanExtra("pick", false) && rawTrack == null) {
            pickFile();
        }
    }

    private void pickFile() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            startActivityForResult(i, REQ_PICK);
        } catch (Throwable t) {
            toast("无法打开文件选择器：" + t);
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_PICK && res == RESULT_OK && data != null && data.getData() != null) {
            load(data.getData(), null);
        }
    }

    /** nameOverride 非空表示来自「最近导入」：沿用原名，也不重复写入最近导入 */
    private void load(final Uri uri, final String nameOverride) {
        if (TrackNavService.running) {
            toast("正在导航中，请先停止导航再导入新轨迹");
            return;
        }
        statusView.setText("正在解析轨迹…");
        new Thread(new Runnable() {
            public void run() {
                String name = nameOverride != null ? nameOverride : displayName(uri);
                byte[] raw = null;
                Track t = null;
                String err = null;
                InputStream in = null;
                try {
                    in = getContentResolver().openInputStream(uri);
                    if (in == null) {
                        throw new java.io.IOException("无法读取文件");
                    }
                    java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        bos.write(buf, 0, n);
                        if (bos.size() > 32 * 1024 * 1024) {
                            throw new TrackParser.ParseException("文件太大（超过 32MB）");
                        }
                    }
                    raw = bos.toByteArray();
                    t = TrackParser.parse(new java.io.ByteArrayInputStream(raw), stripExt(name));
                } catch (TrackParser.ParseException e) {
                    err = e.getMessage();
                } catch (Throwable e) {
                    err = "读取失败：" + e;
                } finally {
                    try {
                        if (in != null) {
                            in.close();
                        }
                    } catch (Throwable ignore) {
                        // ignore
                    }
                }
                if (t != null && nameOverride == null && raw != null) {
                    TrackStore.add(TrackNavActivity.this,
                            t.name.length() > 0 ? t.name : stripExt(name), raw, t.totalMeters());
                }
                final Track fin = t;
                final String fe = err;
                handler.post(new Runnable() {
                    public void run() {
                        if (fin == null) {
                            statusView.setText("导入失败");
                            new AlertDialog.Builder(TrackNavActivity.this)
                                    .setTitle("导入失败").setMessage(fe)
                                    .setPositiveButton("知道了", null).show();
                            return;
                        }
                        addTrack(fin);
                    }
                });
            }
        }, "track-import").start();
    }

    private String displayName(Uri uri) {
        Cursor c = null;
        try {
            c = getContentResolver().query(uri, new String[] {OpenableColumns.DISPLAY_NAME},
                    null, null, null);
            if (c != null && c.moveToFirst()) {
                String s = c.getString(0);
                if (s != null) {
                    return s;
                }
            }
        } catch (Throwable ignore) {
            // ignore
        } finally {
            if (c != null) {
                c.close();
            }
        }
        String p = uri.getLastPathSegment();
        return p == null ? "轨迹" : p;
    }

    private static String stripExt(String n) {
        int i = n.lastIndexOf('.');
        return i > 0 ? n.substring(0, i) : n;
    }

    /** 导入新轨迹：替换当前轨迹（同一时间只有一条） */
    private void addTrack(Track t) {
        rawTrack = t;
        reversed = false;
        applyTrack();
    }

    /** 按坐标系 / 反向选项生成用于显示与导航的轨迹 */
    private void applyTrack() {
        if (rawTrack == null) {
            return;
        }
        Track t = gcj ? rawTrack.gcjToWgs() : rawTrack;
        track = reversed ? t.reversed() : t;
        presentTrack();
    }

    private void presentTrack() {
        TrackEngine preview = new TrackEngine(track);
        int turns = preview.events().size() - 1;
        boolean rev = reversed;
        titleView.setText((track.name.length() > 0 ? track.name : "轨迹") + (rev ? "（反向）" : ""));
        infoView.setText(fmtKm(track.totalMeters()) + " · " + turns + " 个转向点" + (rev ? " · 反向" : ""));
        styleToggle(reverseBtn, rev);
        statusView.setText("坐标系：" + (gcj ? "GCJ-02（已转换）" : "WGS-84") + "  · 已就绪");
        startBtn.setEnabled(true);
        startBtn.setAlpha(1f);
        if (mapMode && aMap != null) {
            rebuildMapOverlays(preview);
        } else if (fallbackView != null) {
            fallbackView.setTrack(track, preview.events());
        }
    }

    // ================================================================ 地图

    private LatLng g(double lat, double lon) {
        double[] c = CoordTransform.wgs84ToGcj02(lat, lon);
        return new LatLng(c[0], c[1]);
    }

    private void rebuildMapOverlays(TrackEngine preview) {
        try {
            aMap.clear();
            meMarker = null;
            lastSplitMs = 0;
            lineTrace = null;
            traceUsed = 0;
            tracePts.clear();
            int n = track.size();
            int stride = Math.max(1, n / MAX_DRAW_POINTS);
            int cnt = (n - 1) / stride + 1;
            if ((n - 1) % stride != 0) {
                cnt++;
            }
            decPts = new LatLng[cnt];
            decIdx = new int[cnt];
            int k = 0;
            for (int i = 0; i < n; i += stride) {
                decIdx[k] = i;
                decPts[k++] = g(track.lat[i], track.lon[i]);
            }
            if (decIdx[k - 1] != n - 1) {
                decIdx[k] = n - 1;
                decPts[k++] = g(track.lat[n - 1], track.lon[n - 1]);
            }
            if (k < cnt) {
                decPts = java.util.Arrays.copyOf(decPts, k);
                decIdx = java.util.Arrays.copyOf(decIdx, k);
            }
            List<LatLng> all = new ArrayList<LatLng>();
            for (LatLng p : decPts) {
                all.add(p);
            }
            lineTodo = aMap.addPolyline(new PolylineOptions().addAll(all).width(dp(4)).color(0xFF2F8CFF).zIndex(2));
            List<LatLng> d0 = new ArrayList<LatLng>();
            d0.add(decPts[0]);
            d0.add(decPts[0]); // 零长度：开始前没有「已走过」的部分（点稀疏的轨迹不会被灰线盖住第一段）
            lineDone = aMap.addPolyline(new PolylineOptions().addAll(d0).width(dp(4)).color(0xFFB4BCC8).zIndex(3));
            aMap.addMarker(new MarkerOptions().position(decPts[0]).anchor(0.5f, 0.5f)
                    .icon(BitmapDescriptorFactory.fromBitmap(dotBitmap(GREEN, 7))).zIndex(5));
            aMap.addMarker(new MarkerOptions().position(decPts[decPts.length - 1]).anchor(0.5f, 0.5f)
                    .icon(BitmapDescriptorFactory.fromBitmap(dotBitmap(RED, 7))).zIndex(5));
            int added = 0;
            for (TrackEngine.Event e : preview.events()) {
                if (e.type != TrackEngine.TYPE_TURN) {
                    continue;
                }
                if (added++ >= MAX_TURN_MARKERS) {
                    break;
                }
                aMap.addMarker(new MarkerOptions().position(g(e.lat, e.lon)).anchor(0.5f, 0.5f)
                        .icon(BitmapDescriptorFactory.fromBitmap(dotBitmap(0xFFF59E0B, 4))).zIndex(4));
            }
            fitTrack();
        } catch (Throwable t) {
            Repo.log("[轨迹页] 绘制地图失败: " + t);
        }
    }

    private void fitTrack() {
        if (aMap == null || decPts == null || decPts.length == 0) {
            return;
        }
        final LatLngBounds.Builder bb = new LatLngBounds.Builder();
        for (LatLng p : decPts) {
            bb.include(p);
        }
        mapView.post(new Runnable() {
            public void run() {
                try {
                    aMap.moveCamera(CameraUpdateFactory.changeTilt(0));
                    aMap.moveCamera(CameraUpdateFactory.changeBearing(0));
                    aMap.moveCamera(CameraUpdateFactory.newLatLngBounds(bb.build(), dp(70)));
                } catch (Throwable t) {
                    Repo.log("[轨迹页] 适配镜头失败: " + t);
                }
            }
        });
    }

    private Bitmap dotBitmap(int color, int radiusDp) {
        int r = dp(radiusDp);
        Bitmap bmp = Bitmap.createBitmap(r * 2 + dp(4), r * 2 + dp(4), Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        float cx = bmp.getWidth() / 2f;
        p.setColor(Color.WHITE);
        c.drawCircle(cx, cx, r + dp(2), p);
        p.setColor(color);
        c.drawCircle(cx, cx, r, p);
        return bmp;
    }

    /** 当前位置：蓝色圆底 + 白色箭头（车头朝上，镜头已按行进方向旋转） */
    private Bitmap meBitmap() {
        int r = dp(15);
        Bitmap bmp = Bitmap.createBitmap(r * 2 + dp(6), r * 2 + dp(6), Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        float cx = bmp.getWidth() / 2f;
        p.setColor(0x331677FF);
        c.drawCircle(cx, cx, r + dp(3), p);
        p.setColor(Color.WHITE);
        c.drawCircle(cx, cx, r, p);
        p.setColor(BLUE);
        c.drawCircle(cx, cx, r - dp(3), p);
        Path a = new Path();
        a.moveTo(cx, cx - r * 0.55f);
        a.lineTo(cx + r * 0.42f, cx + r * 0.45f);
        a.lineTo(cx, cx + r * 0.18f);
        a.lineTo(cx - r * 0.42f, cx + r * 0.45f);
        a.close();
        p.setColor(Color.WHITE);
        c.drawPath(a, p);
        return bmp;
    }

    /** 已走过的轨迹变灰：按里程 s 把折线分成「已走 / 未走」两段，约 2 秒刷新一次 */
    private void updateSplit(double s, LatLng cur) {
        if (lineDone == null || lineTodo == null || decPts == null) {
            return;
        }
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastSplitMs < 2000) {
            return;
        }
        lastSplitMs = now;
        int lo = 0;
        int hi = decIdx.length - 1;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (track.cum[decIdx[mid]] > s) {
                hi = mid;
            } else {
                lo = mid + 1;
            }
        }
        int k = lo;
        List<LatLng> done = new ArrayList<LatLng>();
        for (int i = 0; i < k; i++) {
            done.add(decPts[i]);
        }
        done.add(cur);
        if (done.size() < 2) {
            done.add(0, decPts[0]);
        }
        List<LatLng> todo = new ArrayList<LatLng>();
        todo.add(cur);
        for (int i = k; i < decPts.length; i++) {
            todo.add(decPts[i]);
        }
        if (todo.size() < 2) {
            todo.add(decPts[decPts.length - 1]);
        }
        try {
            lineDone.setPoints(done);
            lineTodo.setPoints(todo);
        } catch (Throwable t) {
            Repo.log("[轨迹页] 更新折线失败: " + t);
        }
    }

    /** 把服务记录的实际行走轨迹画成紫色细线，约 2 秒刷新一次 */
    private void updateTrace() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastTraceMs < 2000) {
            return;
        }
        lastTraceMs = now;
        try {
            List<double[]> src = TrackNavService.trace;
            synchronized (src) {
                if (traceUsed > src.size()) { // 新一轮导航：服务端已清空
                    tracePts.clear();
                    traceUsed = 0;
                    if (lineTrace != null) {
                        lineTrace.remove();
                        lineTrace = null;
                    }
                }
                for (int i = traceUsed; i < src.size(); i++) {
                    double[] q = src.get(i);
                    tracePts.add(g(q[0], q[1]));
                }
                traceUsed = src.size();
            }
            if (tracePts.size() < 2) {
                return;
            }
            if (lineTrace == null) {
                lineTrace = aMap.addPolyline(new PolylineOptions().addAll(tracePts)
                        .width(dp(3)).color(0xFF8B5CF6).zIndex(3));
            } else {
                lineTrace.setPoints(tracePts);
            }
        } catch (Throwable t) {
            Repo.log("[轨迹页] 绘制行走轨迹失败: " + t);
        }
    }

    private void updateMap(TrackEngine.State st) {
        double lat = st.offRoute ? TrackNavService.lastLat : st.matchLat;
        double lon = st.offRoute ? TrackNavService.lastLon : st.matchLon;
        if (Double.isNaN(lat)) {
            return;
        }
        LatLng cur = g(lat, lon);
        if (!st.offRoute) {
            lastHeading = track.headingAt(st.s);
        }
        if (meMarker == null) {
            meMarker = aMap.addMarker(new MarkerOptions().position(cur).anchor(0.5f, 0.5f)
                    .icon(BitmapDescriptorFactory.fromBitmap(meBitmap())).zIndex(10));
        } else {
            meMarker.setPosition(cur);
        }
        updateSplit(st.s, cur);
        updateTrace();
        if (follow) {
            float zoom = firstFollow ? FOLLOW_ZOOM : aMap.getCameraPosition().zoom;
            firstFollow = false;
            aMap.animateCamera(CameraUpdateFactory.newCameraPosition(
                    new CameraPosition(cur, zoom, FOLLOW_TILT, (float) lastHeading)), 900, null);
        }
    }

    // ================================================================ 导航（由前台服务执行）

    private void startNavigation() {
        if (track == null) {
            toast("请先导入轨迹");
            return;
        }
        if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {android.Manifest.permission.ACCESS_FINE_LOCATION}, REQ_LOC);
            return;
        }
        LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
        boolean any = lm != null && (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
                || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER));
        if (!any) {
            new AlertDialog.Builder(this)
                    .setTitle("需要打开定位")
                    .setMessage("手机的「位置信息」开关是关闭的，沿轨迹导航需要定位。")
                    .setPositiveButton("去设置", new android.content.DialogInterface.OnClickListener() {
                        public void onClick(android.content.DialogInterface d, int w) {
                            startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS));
                        }
                    })
                    .setNegativeButton("取消", null).show();
            return;
        }
        warnedCoord = false;
        if (lineTrace != null) { // 开始新一轮：清掉上一次走过的紫线
            lineTrace.remove();
            lineTrace = null;
        }
        tracePts.clear();
        traceUsed = 0;
        TrackNavService.coordHintMeters = -1;
        TrackNavService.statusMsg = "正在定位…";
        TrackNavService.start(this, track);
        follow = true;
        firstFollow = true;
        statusView.setText("正在定位…（室内用网络定位，精度较低；室外会自动切到 GPS）");
        maybeHintBackground();
    }

    private void stopNavigation() {
        TrackNavService.stop(this);
    }

    /** 首次开始导航时提醒放行后台运行（ColorOS 等系统会冻结后台应用） */
    private void maybeHintBackground() {
        final android.content.SharedPreferences sp = getSharedPreferences("track_nav", MODE_PRIVATE);
        if (sp.getBoolean("bg_hint_shown", false)) {
            return;
        }
        sp.edit().putBoolean("bg_hint_shown", true).apply();
        new AlertDialog.Builder(this)
                .setTitle("息屏导航需要放行后台")
                .setMessage("导航已在前台服务中运行，息屏也会继续。\n"
                        + "但部分手机系统（如 ColorOS）仍可能冻结应用，建议：\n"
                        + "1. 应用详情 → 耗电管理 → 允许后台行为\n"
                        + "2. 允许自启动 / 关联启动\n"
                        + "3. 最近任务里锁定本 App 与「小米运动健康」")
                .setPositiveButton("去设置", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        try {
                            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    Uri.parse("package:" + getPackageName())));
                        } catch (Throwable ignore) {
                            // ignore
                        }
                    }
                })
                .setNegativeButton("知道了", null).show();
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] results) {
        super.onRequestPermissionsResult(req, perms, results);
        if (req == REQ_LOC) {
            if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
                startNavigation();
            } else {
                toast("未授予定位权限，无法沿轨迹导航");
            }
        }
    }

    // ================================================================ 服务状态 -> 界面

    @Override
    public void onNavChanged() {
        boolean running = TrackNavService.running;
        TrackEngine.State st = TrackNavService.lastState;

        // 刚结束且已到达：像高德一样给一个结束提示
        if (wasRunning && !running) {
            wasRunning = false;
            if (st != null && st.arrived) {
                new AlertDialog.Builder(this).setTitle("已到达终点")
                        .setMessage(track != null ? track.name : "")
                        .setPositiveButton("完成", null).show();
            }
            if (mapMode && aMap != null) {
                fitTrack();
                if (meMarker != null) {
                    meMarker.remove();
                    meMarker = null;
                }
            }
        }
        wasRunning = running;

        topPanel.setVisibility(running ? View.VISIBLE : View.GONE);
        badge.setVisibility(running ? View.VISIBLE : View.GONE);
        runBox.setVisibility(running ? View.VISIBLE : View.GONE);
        preBox.setVisibility(running ? View.GONE : View.VISIBLE);
        backBtn.setVisibility(running ? View.GONE : View.VISIBLE);
        if (compassView != null) {
            compassView.setVisibility(running ? View.GONE : View.VISIBLE); // 导航中顶部被转向面板占用
        }
        startBtn.setEnabled(running || track != null);
        startBtn.setAlpha(startBtn.isEnabled() ? 1f : 0.4f);
        coordBtn.setEnabled(!running);
        if (!running) {
            recenterBtn.setVisibility(View.GONE);
            if (TrackNavService.statusMsg.length() > 0) {
                statusView.setText(TrackNavService.statusMsg);
            }
            return;
        }
        badge.setText(Bridge.get().isReady() ? "● 手环已投屏" : "○ 手环未连接");
        if (st == null) {
            setPanel("straight", "", "—", "", "正在定位…", GREEN);
            remainView.setText("剩余 " + (track == null ? "" : fmtKm(track.totalMeters())));
            etaView.setText("");
            if (TrackNavService.statusMsg.length() > 0) {
                statusView.setText(TrackNavService.statusMsg);
            }
            return;
        }
        // 顶部转向面板
        if (st.arrived) {
            setPanel("arrive", "", "到达", "", "已到达终点", GREEN);
        } else if (st.offRoute) {
            setPanel("straight", "", "偏航", "", "已偏离轨迹 " + (int) st.offDistance + " 米，请回到路线上", RED);
        } else {
            String[] dv = distParts(st.distToNext);
            String act = st.next.type == TrackEngine.TYPE_ARRIVE ? "到达终点" : st.next.action;
            setPanel(st.next.turn, st.next.action, dv[0], dv[1], act, GREEN);
        }
        // 底部栏
        remainView.setText("剩余 " + fmtKm(st.remainMeters)
                + (st.remainSeconds >= 0 ? " · " + fmtMin(st.remainSeconds) : ""));
        etaView.setText(st.remainSeconds >= 0 ? "预计 " + eta(st.remainSeconds) + " 到达" : "");
        statusView.setText(TrackNavService.lastSource + "定位 精度 "
                + (TrackNavService.lastAcc < 0 ? "?" : String.valueOf((int) TrackNavService.lastAcc)) + "m"
                + "  · 离轨迹 " + (int) st.offDistance + "m"
                + "  · 手环 " + Bridge.get().okCount() + "/" + Bridge.get().sentCount() + " 帧");
        // 地图 / 预览
        if (mapMode && aMap != null) {
            updateMap(st);
        } else if (fallbackView != null) {
            fallbackView.setPosition(TrackNavService.lastLat, TrackNavService.lastLon, st.nextIndex, st.offRoute);
        }
        // 首个定位点离轨迹很远：多半是坐标系不一致
        int hint = TrackNavService.coordHintMeters;
        if (hint > 0 && !warnedCoord) {
            warnedCoord = true;
            TrackNavService.coordHintMeters = -1;
            new AlertDialog.Builder(this)
                    .setTitle("当前位置离轨迹较远")
                    .setMessage("你距离轨迹约 " + hint + " 米。\n"
                            + "如果你就在轨迹上，多半是坐标系不一致（国内地图常用 GCJ-02，GPS 是 WGS-84，"
                            + "相差几百米）。可以结束导航后点「坐标系」切换再试。")
                    .setPositiveButton("知道了", null).show();
        }
    }

    private void setPanel(String turn, String action, String big, String unit, String sub, int color) {
        turnIcon.setTurn(turn, action);
        distBig.setText(big);
        distUnit.setText(unit);
        actionView.setText(sub);
        ((GradientDrawable) topPanel.getBackground()).setColor(color);
    }

    private static String[] distParts(double m) {
        if (m >= 1000) {
            return new String[] {String.format(java.util.Locale.CHINA, "%.1f", m / 1000.0), "公里"};
        }
        return new String[] {String.valueOf((int) Math.round(m)), "米"};
    }

    private static String eta(int remainSeconds) {
        long t = System.currentTimeMillis() + remainSeconds * 1000L;
        return new java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA).format(new java.util.Date(t));
    }

    // ================================================================ UI

    private View buildUi(Bundle saved) {
        root = new FrameLayout(this);
        root.setBackgroundColor(BG);

        // 底层：高德地图；没有 Key / 初始化失败时退回无底图的轨迹预览
        if (mapMode) {
            try {
                mapView = new MapView(this);
                root.addView(mapView, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                mapView.onCreate(saved);
                aMap = mapView.getMap();
                aMap.getUiSettings().setZoomControlsEnabled(false);
                aMap.getUiSettings().setMyLocationButtonEnabled(false);
                aMap.getUiSettings().setCompassEnabled(false); // 换成下面自绘的指北针
                aMap.getUiSettings().setScaleControlsEnabled(true);
                aMap.moveCamera(CameraUpdateFactory.newLatLngZoom(new LatLng(39.9087, 116.3975), 11));
                aMap.setOnCameraChangeListener(new AMap.OnCameraChangeListener() {
                    public void onCameraChange(com.amap.api.maps.model.CameraPosition p) {
                        if (compassView != null && p != null) {
                            compassView.setBearing(p.bearing);
                        }
                    }

                    public void onCameraChangeFinish(com.amap.api.maps.model.CameraPosition p) {
                        if (compassView != null && p != null) {
                            compassView.setBearing(p.bearing);
                        }
                    }
                });
                aMap.setOnMapTouchListener(new AMap.OnMapTouchListener() {
                    public void onTouch(MotionEvent e) {
                        if (e.getAction() == MotionEvent.ACTION_DOWN && TrackNavService.running) {
                            follow = false;
                            recenterBtn.setVisibility(View.VISIBLE);
                            handler.removeCallbacks(refollow);
                            handler.postDelayed(refollow, REFOLLOW_MS);
                        }
                    }
                });
            } catch (Throwable t) {
                Repo.log("[轨迹页] MapView 初始化失败，退回预览: " + t);
                mapMode = false;
                aMap = null;
                if (mapView != null) {
                    root.removeView(mapView);
                    mapView = null;
                }
            }
        }
        if (!mapMode) {
            fallbackView = new TrackView(this);
            root.addView(fallbackView, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }

        // 顶部：转向面板 + 手环角标
        LinearLayout topCol = new LinearLayout(this);
        topCol.setOrientation(LinearLayout.VERTICAL);

        topPanel = new LinearLayout(this);
        topPanel.setOrientation(LinearLayout.HORIZONTAL);
        topPanel.setGravity(Gravity.CENTER_VERTICAL);
        topPanel.setPadding(dp(14), dp(12), dp(14), dp(12));
        topPanel.setBackground(rounded(GREEN, 16));
        topPanel.setElevation(dp(4));
        turnIcon = new TurnIconView(this);
        topPanel.addView(turnIcon, new LinearLayout.LayoutParams(dp(64), dp(64)));
        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout distRow = new LinearLayout(this);
        distRow.setOrientation(LinearLayout.HORIZONTAL);
        distRow.setGravity(Gravity.BOTTOM);
        distBig = text("—", Color.WHITE, 36, true);
        distUnit = text("", Color.WHITE, 16, false);
        distUnit.setPadding(dp(4), 0, 0, dp(6));
        distRow.addView(distBig);
        distRow.addView(distUnit);
        textCol.addView(distRow);
        actionView = text("", Color.WHITE, 15, false);
        actionView.setSingleLine(true);
        actionView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        textCol.addView(actionView);
        LinearLayout.LayoutParams tcLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tcLp.leftMargin = dp(12);
        topPanel.addView(textCol, tcLp);
        LinearLayout.LayoutParams tpLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tpLp.leftMargin = dp(12);
        tpLp.rightMargin = dp(12);
        tpLp.topMargin = dp(36);
        topCol.addView(topPanel, tpLp);

        badge = text("● 手环已投屏", Color.WHITE, 12, false);
        badge.setBackground(rounded(0xCC1677FF, 16));
        badge.setPadding(dp(10), dp(5), dp(10), dp(5));
        LinearLayout.LayoutParams bgLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bgLp.gravity = Gravity.RIGHT;
        bgLp.rightMargin = dp(12);
        bgLp.topMargin = dp(8);
        topCol.addView(badge, bgLp);
        topPanel.setVisibility(View.GONE);
        badge.setVisibility(View.GONE);
        root.addView(topCol, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        // 左上返回（仅导航前）
        backBtn = text("✕", TEXT_DARK, 16, true);
        backBtn.setGravity(Gravity.CENTER);
        backBtn.setBackground(rounded(Color.WHITE, 22));
        backBtn.setElevation(dp(3));
        backBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                finish();
            }
        });
        FrameLayout.LayoutParams bLp = new FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP | Gravity.RIGHT);
        bLp.rightMargin = dp(12);
        bLp.topMargin = dp(40);
        root.addView(backBtn, bLp);

        // 自绘指北针（替换高德自带的老式图标）：随地图旋转，点一下回正北
        if (mapMode) {
            compassView = new CompassView(this);
            compassView.setElevation(dp(3));
            compassView.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    try {
                        com.amap.api.maps.model.CameraPosition cp = aMap.getCameraPosition();
                        aMap.animateCamera(CameraUpdateFactory.newCameraPosition(
                                new com.amap.api.maps.model.CameraPosition(cp.target, cp.zoom, 0f, 0f)));
                    } catch (Throwable ignore) {
                        // ignore
                    }
                }
            });
            FrameLayout.LayoutParams cLp = new FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP | Gravity.LEFT);
            cLp.leftMargin = dp(12);
            cLp.topMargin = dp(40);
            root.addView(compassView, cLp);
        }

        // 底部卡片
        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        bottom.setPadding(dp(16), dp(14), dp(16), dp(14));
        GradientDrawable bd = new GradientDrawable();
        bd.setColor(Color.WHITE);
        float rr = dp(18);
        bd.setCornerRadii(new float[] {rr, rr, rr, rr, 0, 0, 0, 0});
        bottom.setBackground(bd);
        bottom.setElevation(dp(8));

        preBox = new LinearLayout(this);
        preBox.setOrientation(LinearLayout.VERTICAL);
        titleView = text("轨迹导航", TEXT_DARK, 18, true);
        titleView.setSingleLine(true);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        preBox.addView(titleView);
        infoView = text("请导入 GPX / KML 轨迹", TEXT_GRAY, 13, false);
        preBox.addView(infoView, margins(0, dp(4), 0, dp(10)));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button pick = button("导入轨迹", false);
        pick.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                pickFile();
            }
        });
        reverseBtn = button("反向", false);
        reverseBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (rawTrack == null) {
                    toast("请先导入轨迹");
                    return;
                }
                reversed = !reversed;
                applyTrack();
            }
        });
        coordBtn = button("WGS-84", false);
        coordBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                gcj = !gcj;
                coordBtn.setText(gcj ? "GCJ-02" : "WGS-84");
                applyTrack();
            }
        });
        startBtn = button("开始导航", true);
        startBtn.setEnabled(false);
        startBtn.setAlpha(0.4f);
        startBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                startNavigation();
            }
        });
        row.addView(pick, weight());
        row.addView(reverseBtn, weight());
        row.addView(coordBtn, weight());
        row.addView(startBtn, weight());
        preBox.addView(row);
        bottom.addView(preBox);

        runBox = new LinearLayout(this);
        runBox.setOrientation(LinearLayout.HORIZONTAL);
        runBox.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout rc = new LinearLayout(this);
        rc.setOrientation(LinearLayout.VERTICAL);
        remainView = text("", TEXT_DARK, 18, true);
        etaView = text("", TEXT_GRAY, 13, false);
        rc.addView(remainView);
        rc.addView(etaView);
        runBox.addView(rc, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button end = new Button(this);
        end.setText("结束");
        end.setAllCaps(false);
        end.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        end.setTextColor(RED);
        GradientDrawable ed = new GradientDrawable();
        ed.setColor(Color.WHITE);
        ed.setStroke(dp(1), RED);
        ed.setCornerRadius(dp(20));
        end.setBackground(ed);
        end.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                confirmExit();
            }
        });
        runBox.addView(end, new LinearLayout.LayoutParams(dp(84), dp(42)));
        runBox.setVisibility(View.GONE);
        bottom.addView(runBox);

        statusView = text("", TEXT_GRAY, 11, false);
        bottom.addView(statusView, margins(0, dp(8), 0, 0));
        root.addView(bottom, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));

        // 回到跟随
        recenterBtn = text("◎ 回到导航", BLUE, 13, true);
        recenterBtn.setBackground(rounded(Color.WHITE, 18));
        recenterBtn.setPadding(dp(14), dp(8), dp(14), dp(8));
        recenterBtn.setElevation(dp(3));
        recenterBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                handler.removeCallbacks(refollow);
                follow = true;
                recenterBtn.setVisibility(View.GONE);
                TrackEngine.State st = TrackNavService.lastState;
                if (st != null && mapMode && aMap != null) {
                    updateMap(st);
                }
            }
        });
        recenterBtn.setVisibility(View.GONE);
        FrameLayout.LayoutParams rcLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.LEFT);
        rcLp.leftMargin = dp(12);
        rcLp.bottomMargin = dp(120);
        root.addView(recenterBtn, rcLp);
        return root;
    }

    /** 开关按钮：开=浅蓝底实线边，关=白底蓝边 */
    private void styleToggle(Button b, boolean on) {
        if (b == null) {
            return;
        }
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(10));
        g.setColor(on ? 0xFFDCEBFF : Color.WHITE);
        g.setStroke(dp(on ? 2 : 1), BLUE);
        b.setBackground(g);
        b.setTypeface(on ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
    }

    private LinearLayout.LayoutParams weight() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(44), 1f);
        lp.leftMargin = dp(3);
        lp.rightMargin = dp(3);
        return lp;
    }

    private LinearLayout.LayoutParams margins(int l, int t, int r, int b) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(l, t, r, b);
        return lp;
    }

    private GradientDrawable rounded(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private Button button(String label, boolean primary) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        b.setSingleLine(true);
        b.setPadding(0, 0, 0, 0);
        b.setTextColor(primary ? Color.WHITE : BLUE);
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(10));
        if (primary) {
            g.setColor(BLUE);
        } else {
            g.setColor(Color.WHITE);
            g.setStroke(dp(1), BLUE);
        }
        b.setBackground(g);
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

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }

    private static String fmtDist(double m) {
        if (m >= 1000) {
            return String.format(java.util.Locale.CHINA, "%.1f 公里", m / 1000.0);
        }
        return (int) Math.round(m) + " 米";
    }

    private static String fmtKm(double m) {
        return String.format(java.util.Locale.CHINA, "%.2f 公里", m / 1000.0);
    }

    private static String fmtMin(int sec) {
        int min = Math.max(1, (sec + 30) / 60);
        if (min >= 60) {
            return (min / 60) + " 小时 " + (min % 60) + " 分钟";
        }
        return min + " 分钟";
    }

    /** 圆形白底 + 红/灰双色指针，风格与右上角关闭按钮一致；bearing 为地图朝向（度） */
    private static final class CompassView extends View {
        private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint north = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint south = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path needleN = new Path();
        private final Path needleS = new Path();
        private float bearing;

        CompassView(android.content.Context c) {
            super(c);
            bg.setColor(Color.WHITE);
            north.setColor(0xFFE5484D);
            south.setColor(0xFFC5CAD3);
            dot.setColor(Color.WHITE);
            setOutlineProvider(android.view.ViewOutlineProvider.BACKGROUND);
            GradientDrawable d = new GradientDrawable();
            d.setShape(GradientDrawable.OVAL);
            d.setColor(Color.WHITE);
            setBackground(d);
        }

        void setBearing(float b) {
            if (Math.abs(b - bearing) > 0.5f) {
                bearing = b;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth();
            float h = getHeight();
            float cx = w / 2f;
            float cy = h / 2f;
            float half = h * 0.30f;      // 指针半长
            float wing = w * 0.13f;      // 指针半宽
            c.save();
            c.rotate(-bearing, cx, cy);
            needleN.reset();
            needleN.moveTo(cx, cy - half);
            needleN.lineTo(cx + wing, cy);
            needleN.lineTo(cx - wing, cy);
            needleN.close();
            c.drawPath(needleN, north);
            needleS.reset();
            needleS.moveTo(cx, cy + half);
            needleS.lineTo(cx + wing, cy);
            needleS.lineTo(cx - wing, cy);
            needleS.close();
            c.drawPath(needleS, south);
            c.drawCircle(cx, cy, w * 0.04f, dot);
            c.restore();
        }
    }
}
