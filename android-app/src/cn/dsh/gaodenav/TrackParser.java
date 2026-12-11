package cn.dsh.gaodenav;

import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

import javax.xml.parsers.SAXParser;
import javax.xml.parsers.SAXParserFactory;

/**
 * GPX / KML 轨迹解析（SAX，Android 与 JVM 通用）。
 *
 * GPX：优先 trkpt（多段 trkseg 依次拼接），没有则用 rtept。
 * KML：coordinates（"lon,lat[,alt]" 以空白分隔）与 gx:coord（"lon lat alt"）。
 *
 * 安全：拒绝 DOCTYPE（防 XXE / 实体膨胀），限制文件大小与点数。
 */
public final class TrackParser {

    private TrackParser() {
    }

    public static final int MAX_BYTES = 30 * 1024 * 1024;
    public static final int MAX_POINTS = 600000;
    /** 相邻点小于该距离（米）视为重复点丢弃 */
    private static final double MIN_STEP_M = 1.0;

    public static final class ParseException extends Exception {
        public ParseException(String m) {
            super(m);
        }
    }

    public static Track parse(InputStream in, String fallbackName) throws ParseException, IOException {
        byte[] data = readAll(in);
        Collector c = new Collector();
        try {
            SAXParserFactory f = SAXParserFactory.newInstance();
            f.setNamespaceAware(false);
            try {
                f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            } catch (Throwable ignore) {
                // Android 自带解析器不支持该特性；它默认也不解析外部实体
            }
            SAXParser p = f.newSAXParser();
            InputSource src = new InputSource(new ByteArrayInputStream(data));
            final DefaultHandler h = c;
            p.parse(src, h);
        } catch (StopParse e) {
            throw new ParseException("轨迹点数超过上限（" + MAX_POINTS + "）");
        } catch (SAXException e) {
            throw new ParseException("不是有效的 GPX/KML 文件：" + e.getMessage());
        } catch (Exception e) {
            throw new ParseException("解析失败：" + e);
        }
        double[][] pts = c.best();
        if (pts[0].length < 2) {
            throw new ParseException("文件里没有找到轨迹点（至少需要 2 个）");
        }
        String name = c.name.length() > 0 ? c.name : (fallbackName == null ? "" : fallbackName);
        return new Track(name, pts[0], pts[1]);
    }

    public static Track parse(String text, String fallbackName) throws ParseException, IOException {
        return parse(new ByteArrayInputStream(text.getBytes("UTF-8")), fallbackName);
    }

    private static byte[] readAll(InputStream in) throws IOException, ParseException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(64 * 1024);
        byte[] buf = new byte[16 * 1024];
        int n;
        long total = 0;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > MAX_BYTES) {
                throw new ParseException("文件过大（超过 30MB）");
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static final class StopParse extends SAXException {
    }

    /** 可增长的经纬度缓冲 */
    private static final class Pts {
        double[] lat = new double[1024];
        double[] lon = new double[1024];
        int n;

        void add(double la, double lo) throws StopParse {
            if (la < -90 || la > 90 || lo < -180 || lo > 180
                    || Double.isNaN(la) || Double.isNaN(lo)) {
                return;
            }
            if (n > 0 && Track.distance(lat[n - 1], lon[n - 1], la, lo) < MIN_STEP_M) {
                return;
            }
            if (n >= MAX_POINTS) {
                throw new StopParse();
            }
            if (n == lat.length) {
                lat = Arrays.copyOf(lat, n * 2);
                lon = Arrays.copyOf(lon, n * 2);
            }
            lat[n] = la;
            lon[n] = lo;
            n++;
        }
    }

    private static final class Collector extends DefaultHandler {
        final Pts trk = new Pts();
        final Pts rte = new Pts();
        final Pts kml = new Pts();
        String name = "";
        private final StringBuilder text = new StringBuilder();
        private boolean nameDone;
        private boolean nameCapture;
        private int depth;
        private int nameDepth = -1;

        double[][] best() {
            Pts p = trk.n >= 2 ? trk : (rte.n >= 2 ? rte : kml);
            return new double[][] {Arrays.copyOf(p.lat, p.n), Arrays.copyOf(p.lon, p.n)};
        }

        @Override
        public void startElement(String uri, String local, String q, Attributes a) throws SAXException {
            depth++;
            text.setLength(0);
            String tag = q;
            if ("trkpt".equals(tag) || "rtept".equals(tag)) {
                String la = a.getValue("lat");
                String lo = a.getValue("lon");
                if (la != null && lo != null) {
                    try {
                        Pts t = "trkpt".equals(tag) ? trk : rte;
                        t.add(Double.parseDouble(la.trim()), Double.parseDouble(lo.trim()));
                    } catch (NumberFormatException ignore) {
                        // 跳过坏点
                    }
                }
            } else if ("name".equals(tag) && !nameDone) {
                nameCapture = true;
                nameDepth = depth;
            }
        }

        @Override
        public void characters(char[] ch, int start, int length) {
            if (text.length() < 4 * 1024 * 1024) {
                text.append(ch, start, length);
            }
        }

        @Override
        public void endElement(String uri, String local, String q) throws SAXException {
            String tag = q;
            if ("name".equals(tag) && nameCapture && depth == nameDepth) {
                String s = text.toString().trim();
                if (s.length() > 0) {
                    name = s.length() > 80 ? s.substring(0, 80) : s;
                    nameDone = true;
                }
                nameCapture = false;
            } else if ("coordinates".equals(tag)) {
                parseKmlCoordinates(text.toString());
            } else if ("gx:coord".equals(tag)) {
                String[] t = text.toString().trim().split("\\s+");
                if (t.length >= 2) {
                    try {
                        kml.add(Double.parseDouble(t[1]), Double.parseDouble(t[0]));
                    } catch (NumberFormatException ignore) {
                        // 跳过坏点
                    }
                }
            }
            depth--;
            text.setLength(0);
        }

        private void parseKmlCoordinates(String s) throws StopParse {
            String[] items = s.trim().split("\\s+");
            for (String it : items) {
                if (it.length() == 0) {
                    continue;
                }
                String[] t = it.split(",");
                if (t.length < 2) {
                    continue;
                }
                try {
                    kml.add(Double.parseDouble(t[1]), Double.parseDouble(t[0]));
                } catch (NumberFormatException ignore) {
                    // 跳过坏点
                }
            }
        }
    }
}
