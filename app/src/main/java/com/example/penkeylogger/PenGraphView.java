package com.example.penkeylogger;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.View;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 受信データの時系列変化を複数パネルの曲線として描画するビュー。
 * データは {@link PenTelemetry} に集約され、すべての受信サンプルを反映する。
 *
 * 描画中はテレメトリのロックを保持しない。ロック内では表示に必要な範囲だけを
 * 再利用バッファへコピーし、線・文字の描画はロック外で行う。
 * RectF も毎フレーム確保せずフィールドを使い回す（onDraw スレッドだけが触る）。
 */
public class PenGraphView extends View {

    private static final int BG_COLOR = 0xFF0D1117;
    private static final int PANEL_COLOR = 0xFF161B22;
    private static final int BORDER_COLOR = 0xFF2D333B;
    private static final int GRID_COLOR = 0xFF2A313C;
    private static final int ZERO_COLOR = 0xFF4B5563;
    private static final int TITLE_COLOR = 0xFFE6EDF3;
    private static final int AXIS_COLOR = 0xFF8B949E;
    private static final int EMPTY_COLOR = 0xFF6E7681;

    private final Paint panelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint zeroPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint titlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint legendPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint axisPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint emptyPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint eventPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final Path path = new Path();
    /** 毎フレームの RectF 確保を避けるための使い回しバッファ（onDraw スレッドだけが触る） */
    private final RectF tmpPanelRect = new RectF();
    private final RectF tmpGraphRect = new RectF();
    private final float density;
    private final float scaledDensity;

    /** ロック内で作るスナップショット（描画はこの内容だけを見る） */
    private final ArrayList<PanelSnap> panelSnaps = new ArrayList<>();

    private static final class SeriesSnap {
        String label = "";
        int color;
        boolean step;
        long[] times = new long[64];
        double[] values = new double[64];
        int size;
        boolean hasValue;
        double lastValue;

        /** 時間窓内のサンプルと、線をつなぐための直前 1 サンプルをコピーする */
        void copyFrom(PenTelemetry.Series s, long start) {
            label = s.label;
            color = s.color;
            step = s.step;
            hasValue = s.hasValue;
            lastValue = s.lastValue;

            int cap = s.times.length;
            int oldest = s.oldestIndex();
            int first = 0;
            while (first < s.size) {
                int id = (oldest + first) % cap;
                if (s.times[id] >= start) break;
                first++;
            }
            int from = Math.max(0, first - 1);
            int count = s.size - from;
            if (times.length < count) {
                int capNew = Math.max(count, times.length * 2);
                times = new long[capNew];
                values = new double[capNew];
            }
            for (int k = 0; k < count; k++) {
                int id = (oldest + from + k) % cap;
                times[k] = s.times[id];
                values[k] = s.values[id];
            }
            size = count;
        }
    }

    private static final class PanelSnap {
        String key = "";
        String title = "";
        final ArrayList<SeriesSnap> series = new ArrayList<>();
        final ArrayList<PenTelemetry.Event> events = new ArrayList<>();
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile boolean refreshPending = false;

    private final Runnable refreshRunnable = new Runnable() {
        @Override public void run() {
            refreshPending = false;
            invalidate();
        }
    };

    private final PenTelemetry.Listener telemetryListener = new PenTelemetry.Listener() {
        @Override public void onDataChanged() {
            if (refreshPending) return;
            refreshPending = true;
            mainHandler.postDelayed(refreshRunnable, 32); // 最大約30fpsに間引く
        }
    };

    public PenGraphView(Context context) {
        this(context, null);
    }

    public PenGraphView(Context context, AttributeSet attrs) {
        super(context, attrs);
        density = getResources().getDisplayMetrics().density;
        scaledDensity = getResources().getDisplayMetrics().scaledDensity;

        panelPaint.setStyle(Paint.Style.FILL);
        panelPaint.setColor(PANEL_COLOR);

        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(dp(0.7f));
        borderPaint.setColor(BORDER_COLOR);

        gridPaint.setStyle(Paint.Style.STROKE);
        gridPaint.setStrokeWidth(dp(0.6f));
        gridPaint.setColor(GRID_COLOR);

        zeroPaint.setStyle(Paint.Style.STROKE);
        zeroPaint.setStrokeWidth(dp(0.9f));
        zeroPaint.setColor(ZERO_COLOR);

        titlePaint.setColor(TITLE_COLOR);
        titlePaint.setTextSize(sp(9.5f));
        titlePaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));

        legendPaint.setTextSize(sp(7f));
        legendPaint.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL));

        axisPaint.setColor(AXIS_COLOR);
        axisPaint.setTextSize(sp(6.5f));

        emptyPaint.setColor(EMPTY_COLOR);
        emptyPaint.setTextSize(sp(8f));
        emptyPaint.setTextAlign(Paint.Align.CENTER);

        linePaint.setStyle(Paint.Style.STROKE);
        linePaint.setStrokeWidth(dp(1.2f));
        linePaint.setStrokeCap(Paint.Cap.ROUND);
        linePaint.setStrokeJoin(Paint.Join.ROUND);

        dotPaint.setStyle(Paint.Style.FILL);
        dotPaint.setColor(Color.WHITE);

        eventPaint.setStyle(Paint.Style.STROKE);
        eventPaint.setStrokeWidth(dp(1.1f));
    }

    private float dp(float v) { return v * density; }
    private float sp(float v) { return v * scaledDensity; }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        PenTelemetry.get().addListener(telemetryListener);
        invalidate();
    }

    @Override
    protected void onDetachedFromWindow() {
        PenTelemetry.get().removeListener(telemetryListener);
        mainHandler.removeCallbacks(refreshRunnable);
        refreshPending = false;
        super.onDetachedFromWindow();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int count = PenTelemetry.get().panelCount();
        int desiredHeight = Math.max((int) dp(240), (int) Math.ceil(count * dp(112f)));
        int width = resolveSize((int) dp(180), widthMeasureSpec);
        int height = resolveSize(desiredHeight, heightMeasureSpec);
        setMeasuredDimension(width, height);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.drawColor(BG_COLOR);

        PenTelemetry store = PenTelemetry.get();
        long now = SystemClock.uptimeMillis();
        long start = now - PenTelemetry.WINDOW_MS;

        // データのコピーだけロック内で行う（描画中は書き込みを止めない）
        synchronized (store.lock) {
            int count = store.panels.size();
            if (count == 0) return;
            while (panelSnaps.size() < count) panelSnaps.add(new PanelSnap());
            if (panelSnaps.size() > count) {
                panelSnaps.subList(count, panelSnaps.size()).clear();
            }
            int pi = 0;
            for (PenTelemetry.Panel p : store.panels.values()) {
                PanelSnap ps = panelSnaps.get(pi++);
                ps.key = p.key;
                ps.title = p.title;
                while (ps.series.size() < p.series.size()) ps.series.add(new SeriesSnap());
                if (ps.series.size() > p.series.size()) {
                    ps.series.subList(p.series.size(), ps.series.size()).clear();
                }
                for (int si = 0; si < p.series.size(); si++) {
                    ps.series.get(si).copyFrom(p.series.get(si), start);
                }
                ps.events.clear();
                if ("events".equals(p.key)) {
                    for (PenTelemetry.Event e : p.events) {
                        if (e.time >= start) ps.events.add(e);
                    }
                }
            }
        }

        int count = panelSnaps.size();
        float pad = dp(3);
        float panelH = (getHeight() - pad * (count + 1)) / (float) count;
        if (panelH <= 0) return;

        float right = getWidth() - pad;
        float y = pad;
        for (PanelSnap p : panelSnaps) {
            tmpPanelRect.set(pad, y, right, y + panelH);
            drawPanel(canvas, p, tmpPanelRect, start);
            y += panelH + pad;
        }
    }

    private void drawPanel(Canvas canvas, PanelSnap p, RectF rect, long start) {
        float radius = dp(5);
        canvas.drawRoundRect(rect, radius, radius, panelPaint);
        canvas.drawRoundRect(rect, radius, radius, borderPaint);

        float padX = dp(5);
        float padY = dp(3);

        // パネルタイトル
        float titleBaseline = rect.top + padY - titlePaint.ascent();
        canvas.drawText(p.title, rect.left + padX, titleBaseline, titlePaint);
        float contentTop = titleBaseline + titlePaint.descent() + dp(2);

        if ("events".equals(p.key)) {
            drawEventsPanel(canvas, p, rect, contentTop, padX, padY, start);
            return;
        }

        // 凡例（各系列の最新値）。幅が足りなければ折り返す
        float rowH = legendPaint.getTextSize() + dp(1.5f);
        float x = rect.left + padX;
        float rowTop = contentTop;
        for (SeriesSnap s : p.series) {
            String txt = s.label + ":" + (s.hasValue ? fmt(s.lastValue) : "--");
            float w = legendPaint.measureText(txt) + dp(7);
            if (x + w > rect.right - padX && x > rect.left + padX) {
                x = rect.left + padX;
                rowTop += rowH;
            }
            legendPaint.setColor(s.hasValue ? s.color : EMPTY_COLOR);
            float baseline = rowTop - legendPaint.ascent();
            if (baseline < rect.bottom - padY) {
                canvas.drawText(txt, x, baseline, legendPaint);
            }
            x += w;
        }
        float graphTop = rowTop + rowH + dp(1);

        RectF graph = tmpGraphRect;
        graph.set(rect.left + padX, graphTop, rect.right - padX, rect.bottom - padY);
        if (graph.height() < dp(6) || graph.width() < dp(10)) return;

        // 可視範囲の値域を求める
        double vmin = Double.POSITIVE_INFINITY;
        double vmax = Double.NEGATIVE_INFINITY;
        boolean any = false;
        for (SeriesSnap s : p.series) {
            for (int k = 0; k < s.size; k++) {
                if (s.times[k] < start) continue;
                double v = s.values[k];
                if (v < vmin) vmin = v;
                if (v > vmax) vmax = v;
                any = true;
            }
        }
        if (!any) {
            canvas.drawText("no data", graph.centerX(), graph.centerY()
                    - (emptyPaint.ascent() + emptyPaint.descent()) / 2f, emptyPaint);
            return;
        }
        if (vmin == vmax) {
            double delta = Math.max(Math.abs(vmin) * 0.1, 0.5);
            vmin -= delta;
            vmax += delta;
        } else {
            double margin = (vmax - vmin) * 0.08;
            vmin -= margin;
            vmax += margin;
        }
        final double lo = vmin;
        final double hi = vmax;

        // グリッド
        for (int i = 1; i <= 3; i++) {
            float gy = graph.top + graph.height() * i / 4f;
            canvas.drawLine(graph.left, gy, graph.right, gy, gridPaint);
        }
        for (int i = 0; i <= 4; i++) {
            float gx = graph.left + graph.width() * i / 4f;
            canvas.drawLine(gx, graph.top, gx, graph.bottom, gridPaint);
        }
        if (lo < 0 && hi > 0) {
            float zy = mapY(0, lo, hi, graph);
            canvas.drawLine(graph.left, zy, graph.right, zy, zeroPaint);
        }

        // 曲線
        canvas.save();
        canvas.clipRect(graph);
        for (SeriesSnap s : p.series) {
            if (s.size == 0) continue;
            path.reset();
            boolean havePoint = false;
            boolean havePrev = false;
            float prevX = 0, prevY = 0;
            float lastX = 0, lastY = 0;
            int visible = 0;

            for (int k = 0; k < s.size; k++) {
                long t = s.times[k];
                double v = s.values[k];
                // 時間窓より前の最後のサンプルは線を左端までつなぐためだけに使う
                if (t < start) {
                    prevX = mapX(t, start, graph);
                    prevY = mapY(v, lo, hi, graph);
                    havePrev = true;
                    continue;
                }
                float px = mapX(t, start, graph);
                float py = mapY(v, lo, hi, graph);
                if (!havePoint) {
                    if (s.step) {
                        if (havePrev) {
                            path.moveTo(prevX, prevY);
                            path.lineTo(px, prevY);
                            path.lineTo(px, py);
                        } else {
                            path.moveTo(px, py);
                        }
                    } else {
                        if (havePrev) {
                            path.moveTo(prevX, prevY);
                            path.lineTo(px, py);
                        } else {
                            path.moveTo(px, py);
                        }
                    }
                    havePoint = true;
                } else {
                    if (s.step) {
                        path.lineTo(px, lastY);
                        path.lineTo(px, py);
                    } else {
                        path.lineTo(px, py);
                    }
                }
                lastX = px;
                lastY = py;
                visible++;
            }
            if (havePoint) {
                linePaint.setColor(s.color);
                canvas.drawPath(path, linePaint);
                if (visible == 1) {
                    dotPaint.setColor(s.color);
                    canvas.drawCircle(lastX, lastY, dp(1.5f), dotPaint);
                }
            }
        }
        canvas.restore();

        // 値域ラベル
        axisPaint.setTextAlign(Paint.Align.RIGHT);
        canvas.drawText(fmt(hi), graph.right - dp(1),
                graph.top + axisPaint.getTextSize(), axisPaint);
        canvas.drawText(fmt(lo), graph.right - dp(1),
                graph.bottom - dp(1), axisPaint);
    }

    private void drawEventsPanel(Canvas canvas, PanelSnap p, RectF rect,
                                 float contentTop, float padX, float padY, long start) {
        RectF graph = tmpGraphRect;
        graph.set(rect.left + padX, contentTop + dp(1),
                rect.right - padX, rect.bottom - padY);
        if (graph.height() < dp(6) || graph.width() < dp(10)) return;
        if (p.events.isEmpty()) {
            canvas.drawText("no events", graph.centerX(), graph.centerY()
                    - (emptyPaint.ascent() + emptyPaint.descent()) / 2f, emptyPaint);
            return;
        }

        canvas.drawLine(graph.left, graph.centerY(), graph.right, graph.centerY(), gridPaint);

        canvas.save();
        canvas.clipRect(graph);
        legendPaint.setTextAlign(Paint.Align.LEFT);
        int total = p.events.size();
        for (int i = 0; i < total; i++) {
            PenTelemetry.Event e = p.events.get(i);
            float x = mapX(e.time, start, graph);
            eventPaint.setColor(e.color);
            canvas.drawLine(x, graph.top, x, graph.bottom, eventPaint);

            // ラベルは直近 10 件だけ 3 段にずらして描く
            if (i >= total - 10) {
                String txt = e.label;
                float tw = legendPaint.measureText(txt);
                float tx = x + dp(2);
                if (tx + tw > graph.right) {
                    tx = Math.max(graph.left, x - tw - dp(2));
                }
                float rowY = graph.top + dp(1)
                        + (i % 3) * (legendPaint.getTextSize() + dp(1.5f));
                legendPaint.setColor(e.color);
                canvas.drawText(txt, tx, rowY - legendPaint.ascent(), legendPaint);
            }
        }
        canvas.restore();
    }

    private static float mapX(long t, long start, RectF g) {
        return g.left + (float) ((t - start) / (double) PenTelemetry.WINDOW_MS) * g.width();
    }

    private static float mapY(double v, double lo, double hi, RectF g) {
        return g.bottom - (float) ((v - lo) / (hi - lo)) * g.height();
    }

    private static String fmt(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return "?";
        if (Math.abs(v - Math.rint(v)) < 1e-6 && Math.abs(v) < 1e9) {
            return String.format(Locale.US, "%.0f", v);
        }
        double a = Math.abs(v);
        if (a >= 100) return String.format(Locale.US, "%.1f", v);
        if (a >= 1) return String.format(Locale.US, "%.2f", v);
        return String.format(Locale.US, "%.3f", v);
    }
}
