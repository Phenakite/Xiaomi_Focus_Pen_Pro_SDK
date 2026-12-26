package com.example.penkeylogger;

import android.os.SystemClock;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * デバッグアプリが受信した各種データを時系列で保持するスレッドセーフなストア。
 * 右側半分の {@link PenGraphView} がこの内容を曲線として描画する。
 *
 * IMU は 50Hz で届くためログのように間引かず、受け取ったサンプルをすべて保持する。
 */
public final class PenTelemetry {
    private static final PenTelemetry INSTANCE = new PenTelemetry();

    public static PenTelemetry get() { return INSTANCE; }

    /** グラフに表示する時間窓 */
    public static final long WINDOW_MS = 10_000L;
    /** 1 シリーズあたりのリングバッファ容量（50Hz × 10s = 500 に余裕を持たせる） */
    private static final int CAPACITY = 4096;
    private static final int MAX_EVENTS = 512;

    public static final class Series {
        public final String key;
        public final String label;
        public final int color;
        public final boolean step;

        final long[] times = new long[CAPACITY];
        final double[] values = new double[CAPACITY];
        int head = 0;
        int size = 0;

        public double lastValue;
        public boolean hasValue;

        Series(String key, String label, int color, boolean step) {
            this.key = key;
            this.label = label;
            this.color = color;
            this.step = step;
        }

        void add(long t, double v) {
            times[head] = t;
            values[head] = v;
            head = (head + 1) % CAPACITY;
            if (size < CAPACITY) size++;
            lastValue = v;
            hasValue = true;
        }

        int oldestIndex() {
            return (head - size + CAPACITY) % CAPACITY;
        }
    }

    public static final class Event {
        public final long time;
        public final String label;
        public final int color;

        Event(long time, String label, int color) {
            this.time = time;
            this.label = label;
            this.color = color;
        }
    }

    public static final class Panel {
        public final String key;
        public final String title;
        final List<Series> series = new ArrayList<>();
        final List<Event> events = new ArrayList<>();

        Panel(String key, String title) {
            this.key = key;
            this.title = title;
        }
    }

    /** データ変更の通知先。描画スレッドへ invalidate を投げるだけに使う */
    public interface Listener {
        void onDataChanged();
    }

    final Object lock = new Object();
    final LinkedHashMap<String, Panel> panels = new LinkedHashMap<>();
    final Map<String, Series> seriesByKey = new HashMap<>();
    final Map<String, Panel> panelsByKey = new HashMap<>();
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

    private PenTelemetry() {
        registerDefaults();
    }

    private Panel panel(String key, String title) {
        Panel p = new Panel(key, title);
        panels.put(key, p);
        panelsByKey.put(key, p);
        return p;
    }

    private Series series(String panelKey, String key, String label, int color, boolean step) {
        Panel p = panelsByKey.get(panelKey);
        if (p == null) throw new IllegalStateException("unknown panel: " + panelKey);
        Series s = new Series(key, label, color, step);
        p.series.add(s);
        seriesByKey.put(key, s);
        return s;
    }

    private void registerDefaults() {
        // ---- IMU（全軸） ----
        int[] imuColors = {
            0xFFEF5350, 0xFFFFA726, 0xFFFFEE58, 0xFF66BB6A,
            0xFF26C6DA, 0xFF42A5F5, 0xFFAB47BC, 0xFFEC407A
        };
        panel("imu", "IMU (0x0032)");
        for (int i = 0; i < 8; i++) {
            series("imu", "imu" + i, String.valueOf(i), imuColors[i], false);
        }

        // ---- スタイラス（圧力・傾き・方位） ----
        panel("stylus", "Pressure / Tilt / Orient");
        series("stylus", "pressure", "P", 0xFFEF5350, false);
        series("stylus", "tilt", "TILT", 0xFFFFA726, false);
        series("stylus", "orientation", "ORI", 0xFF26C6DA, false);

        // ---- スタイラス位置 ----
        panel("pos", "Stylus X / Y");
        series("pos", "x", "X", 0xFF42A5F5, false);
        series("pos", "y", "Y", 0xFFEC407A, false);

        // ---- ステータス・生 fe12 フレーム ----
        panel("status", "Battery / Raw fe12");
        series("status", "battery", "BAT", 0xFF66BB6A, true);
        series("status", "raw_b0", "B0", 0xFFAB47BC, true);
        series("status", "raw_len", "LEN", 0xFFFFA726, true);

        // ---- PencilEngine callback ----
        panel("engine", "PencilEngine onChange");
        series("engine", "e0", "v0", 0xFFFFA726, true);
        series("engine", "e1", "v1", 0xFF66BB6A, true);
        series("engine", "e2", "v2", 0xFF42A5F5, true);
        series("engine", "e3", "v3", 0xFFEC407A, true);

        // ---- 入力イベント（キー・スキャン・ジェスチャ・押し込み） ----
        panel("input", "Input events");
        series("input", "key", "KEY", 0xFFFFA726, true);
        series("input", "scan", "SCAN", 0xFF66BB6A, true);
        series("input", "gesture", "GEST", 0xFF26C6DA, true);
        series("input", "squeeze", "SQ", 0xFFEF5350, true);

        // ---- 離散イベント（マーカー表示） ----
        panel("events", "Events");
    }

    public void addListener(Listener l) {
        if (l != null) listeners.addIfAbsent(l);
    }

    public int panelCount() {
        synchronized (lock) {
            return panels.size();
        }
    }

    public void removeListener(Listener l) {
        if (l != null) listeners.remove(l);
    }

    private void notifyListeners() {
        for (Listener l : listeners) {
            try { l.onDataChanged(); } catch (Throwable ignored) {}
        }
    }

    private static long now() {
        return SystemClock.uptimeMillis();
    }

    private void addLocked(String key, long t, double v) {
        Series s = seriesByKey.get(key);
        if (s != null) s.add(t, v);
    }

    // ==================== データ投入 ====================

    /** IMU フレームの全軸をそのまま反映する（間引きなし） */
    public void pushImuFrame(short[] axes) {
        if (axes == null || axes.length == 0) return;
        long t = now();
        int n = Math.min(axes.length, 8);
        synchronized (lock) {
            for (int i = 0; i < n; i++) {
                addLocked("imu" + i, t, axes[i]);
            }
        }
        notifyListeners();
    }

    public void pushBattery(int percent) {
        long t = now();
        synchronized (lock) {
            addLocked("battery", t, percent);
        }
        notifyListeners();
    }

    /** タッチ／ホバーのスタイラス軸をすべて反映する */
    public void pushStylus(float pressure, float tilt, float orientation, float x, float y) {
        long t = now();
        synchronized (lock) {
            addLocked("pressure", t, pressure);
            addLocked("tilt", t, tilt);
            addLocked("orientation", t, orientation);
            addLocked("x", t, x);
            addLocked("y", t, y);
        }
        notifyListeners();
    }

    public void pushKey(int keyCode, int scanCode) {
        long t = now();
        synchronized (lock) {
            addLocked("key", t, keyCode);
            if (scanCode >= 0) addLocked("scan", t, scanCode);
        }
        notifyListeners();
    }

    public void pushGesture(int code) {
        long t = now();
        synchronized (lock) {
            addLocked("gesture", t, code);
        }
        notifyListeners();
    }

    public void pushSqueeze(boolean down) {
        long t = now();
        synchronized (lock) {
            addLocked("squeeze", t, down ? 1 : 0);
        }
        notifyListeners();
    }

    /** PencilEngine の onChange 引数など、受け取った int 列をそのまま反映する */
    public void pushEngineRaw(int[] values) {
        if (values == null || values.length == 0) return;
        long t = now();
        int n = Math.min(values.length, 4);
        synchronized (lock) {
            for (int i = 0; i < n; i++) {
                addLocked("e" + i, t, values[i]);
            }
        }
        notifyListeners();
    }

    /**
     * fe12 の生フレームを反映する。
     * 先頭バイト・長さに加え、IMU フレーム (0x32) なら全軸を展開する。
     */
    public void pushRawFrame(byte[] raw) {
        if (raw == null || raw.length == 0) return;
        long t = now();
        int b0 = raw[0] & 0xFF;
        synchronized (lock) {
            addLocked("raw_b0", t, b0);
            addLocked("raw_len", t, raw.length);
            if (b0 == 0x32 && raw.length >= 6) {
                int n = Math.min(8, (raw.length - 2) / 2);
                for (int i = 0; i < n; i++) {
                    int o = 2 + i * 2;
                    short v = (short) ((raw[o] & 0xFF) | (raw[o + 1] << 8));
                    addLocked("imu" + i, t, v);
                }
            }
        }
        notifyListeners();
    }

    /** 離散イベントをマーカーとして記録する */
    public void event(String label, int color) {
        long t = now();
        synchronized (lock) {
            Panel p = panelsByKey.get("events");
            if (p == null) return;
            p.events.add(new Event(t, label, color));
            while (p.events.size() > MAX_EVENTS) p.events.remove(0);
        }
        notifyListeners();
    }

    /** グラフの内容を消去する */
    public void clear() {
        synchronized (lock) {
            for (Series s : seriesByKey.values()) {
                s.head = 0;
                s.size = 0;
                s.hasValue = false;
                s.lastValue = 0;
            }
            for (Panel p : panels.values()) p.events.clear();
        }
        notifyListeners();
    }
}
