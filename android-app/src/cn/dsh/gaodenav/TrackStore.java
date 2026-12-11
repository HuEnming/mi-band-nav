package cn.dsh.gaodenav;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 「最近导入」的轨迹：把导入的 GPX/KML 原文件复制一份存到应用私有目录，下次点一下就能再次导航。
 * 索引存 SharedPreferences（一行一条：id \t 名称 \t 总长度米 \t 时间戳），最多保留 {@link #MAX} 条。
 * 同名且长度相同的视为同一条，提到最前面。文件只在应用私有目录里，不会写到公共存储。
 */
public final class TrackStore {

    public static final int MAX = 20;
    private static final String PREF = "track_store";
    private static final String KEY = "items";
    private static final String DIR = "tracks";

    public static final class Item {
        public final String id;
        public final String name;
        public final double meters;
        public final long ts;

        Item(String id, String name, double meters, long ts) {
            this.id = id;
            this.name = name;
            this.meters = meters;
            this.ts = ts;
        }
    }

    private TrackStore() {
    }

    public static synchronized void add(Context ctx, String name, byte[] data, double meters) {
        if (data == null || data.length == 0) {
            return;
        }
        String clean = name == null ? "轨迹" : name.replace('\t', ' ').replace('\n', ' ').trim();
        if (clean.length() == 0) {
            clean = "轨迹";
        }
        List<Item> items = list(ctx);
        for (int i = items.size() - 1; i >= 0; i--) {
            Item it = items.get(i);
            if (it.name.equals(clean) && Math.abs(it.meters - meters) < 1) {
                deleteFile(ctx, it.id);
                items.remove(i);
            }
        }
        String id = Long.toString(System.currentTimeMillis(), 36)
                + Integer.toString((int) (Math.random() * 1296), 36);
        File dir = new File(ctx.getFilesDir(), DIR);
        if (!dir.exists() && !dir.mkdirs()) {
            return;
        }
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(new File(dir, id));
            out.write(data);
        } catch (Throwable t) {
            Repo.log("[轨迹] 保存最近导入失败: " + t);
            return;
        } finally {
            try {
                if (out != null) {
                    out.close();
                }
            } catch (Throwable ignore) {
                // ignore
            }
        }
        items.add(0, new Item(id, clean, meters, System.currentTimeMillis()));
        while (items.size() > MAX) {
            Item last = items.remove(items.size() - 1);
            deleteFile(ctx, last.id);
        }
        save(ctx, items);
    }

    public static synchronized List<Item> list(Context ctx) {
        List<Item> out = new ArrayList<Item>();
        String raw = prefs(ctx).getString(KEY, "");
        for (String line : raw.split("\n")) {
            String[] f = line.split("\t");
            if (f.length < 4) {
                continue;
            }
            try {
                Item it = new Item(f[0], f[1], Double.parseDouble(f[2]), Long.parseLong(f[3]));
                if (file(ctx, it.id).exists()) {
                    out.add(it);
                }
            } catch (NumberFormatException ignore) {
                // 跳过坏行
            }
        }
        return out;
    }

    public static synchronized void remove(Context ctx, String id) {
        List<Item> items = list(ctx);
        for (int i = items.size() - 1; i >= 0; i--) {
            if (items.get(i).id.equals(id)) {
                items.remove(i);
            }
        }
        deleteFile(ctx, id);
        save(ctx, items);
    }

    public static File file(Context ctx, String id) {
        return new File(new File(ctx.getFilesDir(), DIR), id);
    }

    public static String describe(Item it) {
        String km = it.meters >= 1000
                ? String.format(Locale.US, "%.1f 公里", it.meters / 1000.0)
                : String.format(Locale.US, "%d 米", (int) it.meters);
        String when = new java.text.SimpleDateFormat("MM-dd HH:mm", Locale.US)
                .format(new java.util.Date(it.ts));
        return km + " · " + when;
    }

    private static void deleteFile(Context ctx, String id) {
        try {
            file(ctx, id).delete();
        } catch (Throwable ignore) {
            // ignore
        }
    }

    private static void save(Context ctx, List<Item> items) {
        StringBuilder sb = new StringBuilder();
        for (Item it : items) {
            sb.append(it.id).append('\t').append(it.name).append('\t')
                    .append(it.meters).append('\t').append(it.ts).append('\n');
        }
        prefs(ctx).edit().putString(KEY, sb.toString()).apply();
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }
}
