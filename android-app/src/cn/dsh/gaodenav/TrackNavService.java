package cn.dsh.gaodenav;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.Vibrator;

/**
 * 轨迹导航前台服务：定位、沿轨迹匹配（{@link TrackEngine}）、向手环发帧都在这里跑，
 * 导航页只负责显示。息屏 / 退到后台后导航照常进行（前台通知 + WakeLock + location 类型前台服务）。
 *
 * 导航页通过静态字段读取最新状态，并注册 {@link Listener} 在主线程收到变化通知。
 */
public class TrackNavService extends Service implements LocationListener {

    public static final String ACTION_START = "cn.dsh.gaodenav.TRACK_START";
    public static final String ACTION_STOP = "cn.dsh.gaodenav.TRACK_STOP";

    private static final int NOTI_ID = 3201;
    private static final String CHANNEL = "track_nav";

    private static final float MAX_ACCURACY = 60f;
    private static final float MAX_ACCURACY_NETWORK = 100f;
    private static final long GPS_FRESH_MS = 8000L;
    private static final double ALERT_TURN_M = 100;
    private static final double ALERT_ARRIVE_M = 30;
    private static final long RESEND_MS = 3000;
    private static final long NOTI_MIN_INTERVAL_MS = 5000;
    /** WakeLock 最长持有时间，防止异常情况下忘记释放 */
    private static final long WAKELOCK_MAX_MS = 12L * 60 * 60 * 1000;

    public interface Listener {
        /** 主线程回调：状态变化（定位更新 / 开始 / 停止） */
        void onNavChanged();
    }

    // ---- 对导航页公开的状态（只在主线程写）
    public static volatile Track track;
    public static volatile TrackEngine engine;
    public static volatile boolean running;
    public static volatile TrackEngine.State lastState;
    public static volatile float lastAcc = -1f;
    public static volatile String lastSource = "";
    public static volatile String statusMsg = "";
    /** 首个定位点离轨迹很远（多半是坐标系不一致）；导航页读取后清零 */
    public static volatile int coordHintMeters = -1;
    public static Listener listener;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private LocationManager lm;
    private PowerManager.WakeLock wakeLock;
    private long lastNotiMs;

    // 发帧节流 / 提醒状态
    private int lastEventIdx = -1;
    private boolean alerted;
    private boolean wasOff;
    private long lastSendMs;
    private int lastSentDist = -1;
    private boolean firstFixChecked;
    private int frameCount;
    private long lastGpsElapsed = -1;
    private boolean arrivalScheduled;

    // ================================================================ 对外入口

    public static void start(Context c, Track t) {
        track = t;
        trace.clear();
        Intent i = new Intent(c, TrackNavService.class).setAction(ACTION_START);
        if (Build.VERSION.SDK_INT >= 26) {
            c.startForegroundService(i);
        } else {
            c.startService(i);
        }
    }

    public static void stop(Context c) {
        c.startService(new Intent(c, TrackNavService.class).setAction(ACTION_STOP));
    }

    private static void fire() {
        Listener l = listener;
        if (l != null) {
            l.onNavChanged();
        }
    }

    // ================================================================ 生命周期

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            if (statusMsg.length() == 0 || running) {
                statusMsg = "已停止";
            }
            stopSelf();
            return START_NOT_STICKY;
        }
        // 必须尽快进入前台（startForegroundService 后 5 秒内）
        enterForeground(buildNotification("正在定位…"));
        if (track == null || running) {
            if (track == null) {
                stopSelf();
            }
            return START_NOT_STICKY;
        }
        begin();
        return START_NOT_STICKY;
    }

    private void begin() {
        lm = (LocationManager) getSystemService(LOCATION_SERVICE);
        boolean gpsOn = lm != null && lm.isProviderEnabled(LocationManager.GPS_PROVIDER);
        boolean netOn = lm != null && lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
        if (!gpsOn && !netOn) {
            statusMsg = "手机定位未开启，请在系统设置里打开位置信息";
            fire();
            stopSelf();
            return;
        }
        engine = new TrackEngine(track);
        lastState = null;
        lastAcc = -1f;
        lastSource = "";
        statusMsg = "正在定位…";
        coordHintMeters = -1;
        lastEventIdx = -1;
        alerted = false;
        wasOff = false;
        lastSendMs = 0;
        lastSentDist = -1;
        firstFixChecked = false;
        frameCount = 0;
        lastGpsElapsed = -1;
        arrivalScheduled = false;
        try {
            if (gpsOn) {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper());
            }
            if (netOn) {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 2000L, 0f, this, Looper.getMainLooper());
            }
        } catch (SecurityException e) {
            statusMsg = "没有定位权限";
            fire();
            stopSelf();
            return;
        }
        acquireWakeLock();
        Bridge.get().init(this);
        running = true;
        Repo.log("[轨迹服务] 开始 " + track.name + " 共" + (int) track.totalMeters() + "m");
        sendWaitingFrame();
        fire();
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (lm != null) {
            try {
                lm.removeUpdates(this);
            } catch (Throwable ignore) {
                // ignore
            }
        }
        boolean was = running;
        running = false;
        if (wakeLock != null && wakeLock.isHeld()) {
            try {
                wakeLock.release();
            } catch (Throwable ignore) {
                // ignore
            }
        }
        if (was) {
            Bridge.get().sendFrame(NavFrame.stopJson());
            Repo.log("[轨迹服务] 停止，已发 stop");
        }
        try {
            stopForeground(true);
        } catch (Throwable ignore) {
            // ignore
        }
        fire();
        super.onDestroy();
    }

    private void acquireWakeLock() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "gaodenav:track");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire(WAKELOCK_MAX_MS);
            }
        } catch (Throwable t) {
            Repo.log("[轨迹服务] WakeLock 失败: " + t);
        }
    }

    // ================================================================ 前台通知

    private void enterForeground(Notification n) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTI_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
        } else {
            startForeground(NOTI_ID, n);
        }
    }

    private Notification buildNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm != null && nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "轨迹导航",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("沿轨迹导航进行中");
            nm.createNotificationChannel(ch);
        }
        int pf = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, TrackNavActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_NEW_TASK), pf);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, TrackNavService.class).setAction(ACTION_STOP), pf);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        b.setSmallIcon(getApplicationInfo().icon)
                .setContentTitle("轨迹导航" + (track != null && track.name.length() > 0 ? " · " + track.name : ""))
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(null, "停止导航", stop).build());
        return b.build();
    }

    private void updateNotification(String text) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastNotiMs < NOTI_MIN_INTERVAL_MS) {
            return;
        }
        lastNotiMs = now;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(NOTI_ID, buildNotification(text));
        }
    }

    // ================================================================ 定位回调

    @Override
    public void onLocationChanged(Location loc) {
        if (!running || engine == null || loc == null) {
            return;
        }
        boolean isGps = LocationManager.GPS_PROVIDER.equals(loc.getProvider());
        long nowE = SystemClock.elapsedRealtime();
        if (isGps) {
            lastGpsElapsed = nowE;
        } else if (lastGpsElapsed >= 0 && nowE - lastGpsElapsed < GPS_FRESH_MS) {
            return; // GPS 刚更新过，忽略较粗的网络定位
        }
        float acc = loc.hasAccuracy() ? loc.getAccuracy() : -1f;
        float maxAcc = isGps ? MAX_ACCURACY : MAX_ACCURACY_NETWORK;
        if (acc > maxAcc) {
            statusMsg = (isGps ? "GPS" : "网络定位") + " 信号弱（精度 " + (int) acc + "m），等待更好的定位…";
            fire();
            return;
        }
        statusMsg = "";
        lastSource = isGps ? "GPS" : "网络";
        lastAcc = acc;
        float speed = loc.hasSpeed() ? loc.getSpeed() : -1f;
        TrackEngine.State st = engine.update(loc.getLatitude(), loc.getLongitude(), speed, acc);
        lastState = st;
        lastLat = loc.getLatitude();
        lastLon = loc.getLongitude();
        recordTrace(lastLat, lastLon);
        if (!firstFixChecked) {
            firstFixChecked = true;
            if (st.offDistance > 150) {
                coordHintMeters = (int) st.offDistance;
            }
        }
        sendFrame(st);
        updateNotification(notiText(st));
        fire();
        if (st.arrived && !arrivalScheduled) {
            arrivalScheduled = true;
            handler.postDelayed(new Runnable() {
                public void run() {
                    statusMsg = "已到达终点，导航结束";
                    stopSelf();
                }
            }, 5000);
        }
    }

    /** 本次导航实际走过的点 {lat, lon}（WGS-84），相邻至少 3 米才记一个，供页面画「走过的轨迹」 */
    public static final java.util.List<double[]> trace =
            java.util.Collections.synchronizedList(new java.util.ArrayList<double[]>());
    private static final int TRACE_MAX = 30000;

    private static void recordTrace(double lat, double lon) {
        synchronized (trace) {
            int n = trace.size();
            if (n >= TRACE_MAX) {
                return;
            }
            if (n > 0) {
                double[] last = trace.get(n - 1);
                if (Track.distance(last[0], last[1], lat, lon) < 3) {
                    return;
                }
            }
            trace.add(new double[] {lat, lon});
        }
    }

    public static volatile double lastLat = Double.NaN;
    public static volatile double lastLon = Double.NaN;

    private static String notiText(TrackEngine.State st) {
        if (st.arrived) {
            return "已到达终点";
        }
        if (st.offRoute) {
            return "已偏离轨迹 " + (int) st.offDistance + " 米";
        }
        return st.next.action + " " + (int) Math.round(st.distToNext) + " 米 · 剩余 "
                + String.format(java.util.Locale.CHINA, "%.1f", st.remainMeters / 1000.0) + " 公里";
    }

    @Override
    public void onProviderEnabled(String p) {
    }

    @Override
    public void onProviderDisabled(String p) {
        if (running) {
            statusMsg = "定位源 " + p + " 已关闭，请检查位置信息开关";
            fire();
        }
    }

    @Override
    public void onStatusChanged(String p, int s, Bundle e) {
    }

    // ================================================================ 发帧

    /** 第一个定位点出来之前，让手环马上切到导航界面 */
    private void sendWaitingFrame() {
        NavFrame f = new NavFrame();
        f.turn = "straight";
        f.action = "等待定位";
        f.distMeters = -1;
        f.remainMeters = (int) Math.round(track.totalMeters());
        f.remainSeconds = -1;
        f.vibrate = false;
        String json = f.toJson(Repo.nextSeq());
        Repo.log("[轨迹服务] 起始帧 " + json);
        Bridge.get().sendFrame(json);
    }

    private void sendFrame(TrackEngine.State st) {
        long now = System.currentTimeMillis();
        NavFrame f = new NavFrame();
        boolean vibrate = false;

        if (st.offRoute) {
            f.turn = "straight";
            f.action = "已偏离轨迹";
            f.distMeters = -1;
            vibrate = !wasOff;
        } else {
            f.turn = st.next.turn;
            f.action = st.next.action;
            f.distMeters = (int) Math.round(st.distToNext);
            if (st.nextIndex != lastEventIdx) {
                lastEventIdx = st.nextIndex;
                alerted = false;
            }
            double limit = st.next.type == TrackEngine.TYPE_ARRIVE ? ALERT_ARRIVE_M : ALERT_TURN_M;
            if (!alerted && st.distToNext <= limit) {
                alerted = true;
                vibrate = true;
            }
        }
        wasOff = st.offRoute;
        f.remainMeters = (int) Math.round(st.remainMeters);
        f.remainSeconds = st.remainSeconds;
        f.vibrate = vibrate;

        int d = f.distMeters;
        boolean changed = vibrate || lastSentDist < 0 || d < 0 || Math.abs(d - lastSentDist) >= 5;
        if (!changed && now - lastSendMs < RESEND_MS) {
            return;
        }
        lastSendMs = now;
        lastSentDist = d;
        frameCount++;
        String json = f.toJson(Repo.nextSeq());
        Repo.log("[轨迹服务] 帧#" + frameCount + " " + json);
        Bridge.get().sendFrame(json);
        if (vibrate) {
            try {
                Vibrator v = (Vibrator) getSystemService(VIBRATOR_SERVICE);
                if (v != null) {
                    v.vibrate(200);
                }
            } catch (Throwable ignore) {
                // ignore
            }
        }
    }
}
