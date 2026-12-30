package com.redmi.decibelmeter;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.view.View;

/**
 * Instrument gauge: rounded colour-coded SPL band with needle, and a rounded
 * 20-second history chart with glow trace, gradient fill, peak dots and alarm line.
 */
public class MeterView extends View {
    private static final int HISTORY_SIZE = 400; // 20 s at 20 Hz
    private static final double SCALE_MIN = 30.0;
    private static final double SCALE_MAX = 120.0;
    private static final double CHART_MIN = 30.0;
    private static final double CHART_MAX = 110.0;

    private final float[] history = new float[HISTORY_SIZE];
    private final float[] peakHistory = new float[HISTORY_SIZE];
    private int head;
    private int filled;
    private double currentDb = Double.NaN;
    private double peakDb = Double.NaN;
    private double alarmDb = 85.0;
    private boolean alarmOn;
    private boolean alarmActive;
    private final float dp;

    private final Paint bandBg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint segGreen = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint segYellow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint segOrange = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint segRed = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint divider = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tickLabel = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint needleLine = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint needleCap = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint chartBg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint chartStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint grid = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridLabel = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint alarmLine = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint trace = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint peakDot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint headOuter = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint headInner = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint alertBorder = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint alertWash = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path clipPath = new Path();
    private final Path strokePath = new Path();
    private final Path fillPath = new Path();
    private final RectF rect = new RectF();
    private int shaderHeight;

    public MeterView(Context c, AttributeSet attrs) {
        super(c, attrs);
        dp = c.getResources().getDisplayMetrics().density;
        bandBg.setColor(Color.parseColor("#16232F"));
        segGreen.setColor(Color.parseColor("#2BD9A0"));
        segYellow.setColor(Color.parseColor("#F5C84B"));
        segOrange.setColor(Color.parseColor("#F7924A"));
        segRed.setColor(Color.parseColor("#F4564C"));
        divider.setColor(Color.parseColor("#101A25"));
        divider.setStrokeWidth(2 * dp);
        tickLabel.setColor(Color.parseColor("#5F7389"));
        tickLabel.setTextSize(8.5f * dp);
        tickLabel.setTextAlign(Paint.Align.CENTER);
        needleLine.setColor(Color.WHITE);
        needleLine.setStrokeWidth(2f * dp);
        needleLine.setStrokeCap(Paint.Cap.ROUND);
        needleCap.setColor(Color.WHITE);
        chartBg.setColor(Color.parseColor("#0A121B"));
        chartStroke.setColor(Color.parseColor("#1A2A3A"));
        chartStroke.setStyle(Paint.Style.STROKE);
        chartStroke.setStrokeWidth(1f * dp);
        grid.setColor(Color.parseColor("#1B2B3C"));
        grid.setStrokeWidth(1f * dp);
        grid.setPathEffect(new DashPathEffect(new float[]{4 * dp, 5 * dp}, 0));
        gridLabel.setColor(Color.parseColor("#5F7389"));
        gridLabel.setTextSize(8.5f * dp);
        alarmLine.setColor(Color.parseColor("#CCF4564C"));
        alarmLine.setStrokeWidth(1.3f * dp);
        alarmLine.setStyle(Paint.Style.STROKE);
        alarmLine.setPathEffect(new DashPathEffect(new float[]{5 * dp, 5 * dp}, 0));
        glow.setColor(Color.parseColor("#331FE3B0"));
        glow.setStyle(Paint.Style.STROKE);
        glow.setStrokeWidth(6f * dp);
        glow.setStrokeJoin(Paint.Join.ROUND);
        glow.setStrokeCap(Paint.Cap.ROUND);
        trace.setColor(Color.parseColor("#1FE3B0"));
        trace.setStyle(Paint.Style.STROKE);
        trace.setStrokeWidth(2.2f * dp);
        trace.setStrokeJoin(Paint.Join.ROUND);
        trace.setStrokeCap(Paint.Cap.ROUND);
        peakDot.setColor(Color.parseColor("#F5C84B"));
        peakDot.setStyle(Paint.Style.FILL);
        headOuter.setColor(Color.WHITE);
        headInner.setColor(Color.parseColor("#1FE3B0"));
        alertBorder.setColor(Color.parseColor("#99F4564C"));
        alertBorder.setStrokeWidth(2f * dp);
        alertBorder.setStyle(Paint.Style.STROKE);
        alertWash.setColor(Color.parseColor("#1AF4564C"));
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        fill.setShader(null);
        shaderHeight = 0;
    }

    public void push(double db, double peakDb, double alarmThreshold, boolean alarmOn, boolean alarmActive) {
        currentDb = db;
        this.peakDb = peakDb;
        this.alarmDb = alarmThreshold;
        this.alarmOn = alarmOn;
        this.alarmActive = alarmActive;
        history[head] = (float) db;
        peakHistory[head] = (float) peakDb;
        head = (head + 1) % HISTORY_SIZE;
        if (filled < HISTORY_SIZE) filled++;
    }

    public void reset() {
        head = 0;
        filled = 0;
        currentDb = Double.NaN;
        peakDb = Double.NaN;
        alarmActive = false;
        invalidate();
    }

    public void setAlarmVisual(boolean active) {
        if (alarmActive != active) {
            alarmActive = active;
            invalidate();
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        if (w < 60 || h < 60) return;
        float pad = 2 * dp;
        float left = pad;
        float right = w - pad;
        float span = right - left;

        // ---- SPL colour band ----
        float barY = 4 * dp;
        float barH = 24 * dp;
        float radius = barH / 2f;
        rect.set(left, barY, right, barY + barH);
        canvas.drawRoundRect(rect, radius, radius, bandBg);

        clipPath.reset();
        clipPath.addRoundRect(rect, radius, radius, Path.Direction.CW);
        canvas.save();
        canvas.clipPath(clipPath);
        drawSegment(canvas, left, span, barY, barH, 30, 55, segGreen);
        drawSegment(canvas, left, span, barY, barH, 55, 70, segYellow);
        drawSegment(canvas, left, span, barY, barH, 70, 85, segOrange);
        drawSegment(canvas, left, span, barY, barH, 85, 120, segRed);
        for (double d : new double[]{55, 70, 85}) {
            float dx = xForDb(d, left, span);
            canvas.drawLine(dx, barY, dx, barY + barH, divider);
        }
        canvas.restore();

        // scale ticks
        float tickLabelY = barY + barH + 14 * dp;
        for (int db = 30; db <= 120; db += 15) {
            float x = xForDb(db, left, span);
            tickLabel.setTextAlign(db == 30 ? Paint.Align.LEFT
                    : (db == 120 ? Paint.Align.RIGHT : Paint.Align.CENTER));
            canvas.drawText(String.valueOf(db), x, tickLabelY, tickLabel);
        }

        // needle
        if (!Double.isNaN(currentDb)) {
            float x = xForDb(clamp(currentDb, SCALE_MIN, SCALE_MAX), left, span);
            canvas.drawLine(x, barY - 4 * dp, x, barY + barH + 4 * dp, needleLine);
            canvas.drawCircle(x, barY - 4 * dp, 3.2f * dp, needleCap);
            canvas.drawCircle(x, barY - 4 * dp, 1.6f * dp, segGreen);
        }

        // ---- History chart ----
        float chartTop = barY + barH + 26 * dp;
        float chartBottom = h - 4 * dp;
        float chartH = chartBottom - chartTop;
        if (chartH < 40 * dp) return;

        rect.set(left, chartTop, right, chartBottom);
        float chartRadius = 14 * dp;
        canvas.drawRoundRect(rect, chartRadius, chartRadius, chartBg);
        canvas.drawRoundRect(rect, chartRadius, chartRadius, chartStroke);

        for (int db = 40; db <= 100; db += 20) {
            float y = yForDb(db, chartTop, chartH);
            canvas.drawLine(left + 30 * dp, y, right - 8 * dp, y, grid);
        }
        gridLabel.setTextAlign(Paint.Align.LEFT);
        for (int db = 40; db <= 100; db += 20) {
            float y = yForDb(db, chartTop, chartH);
            canvas.drawText(String.valueOf(db), left + 7 * dp, y + 3 * dp, gridLabel);
        }

        clipPath.reset();
        clipPath.addRoundRect(rect, chartRadius, chartRadius, Path.Direction.CW);
        canvas.save();
        canvas.clipPath(clipPath);

        if (alarmOn) {
            float ay = yForDb(clamp(alarmDb, CHART_MIN, CHART_MAX), chartTop, chartH);
            canvas.drawLine(left + 4 * dp, ay, right - 4 * dp, ay, alarmLine);
        }

        if (filled > 1) {
            float plotLeft = left + 28 * dp;
            float plotRight = right - 8 * dp;
            float plotSpan = plotRight - plotLeft;
            float denom = Math.max(1, filled - 1);

            strokePath.reset();
            float lastX = plotLeft, lastY = chartBottom;
            for (int i = 0; i < filled; i++) {
                int idx = (head - filled + i + HISTORY_SIZE) % HISTORY_SIZE;
                float x = plotLeft + plotSpan * (i / denom);
                float y = yForDb(clamp(history[idx], CHART_MIN, CHART_MAX), chartTop, chartH);
                if (i == 0) {
                    strokePath.moveTo(x, y);
                } else {
                    int prevIdx = (head - filled + i - 1 + HISTORY_SIZE) % HISTORY_SIZE;
                    float px = plotLeft + plotSpan * ((i - 1) / denom);
                    float py = yForDb(clamp(history[prevIdx], CHART_MIN, CHART_MAX), chartTop, chartH);
                    strokePath.quadTo(px, py, (px + x) / 2f, (py + y) / 2f);
                }
                lastX = x;
                lastY = y;
            }
            strokePath.lineTo(lastX, lastY);

            fillPath.set(strokePath);
            fillPath.lineTo(lastX, chartBottom);
            fillPath.lineTo(plotLeft, chartBottom);
            fillPath.close();

            if (fill.getShader() == null || shaderHeight != (int) chartH) {
                fill.setShader(new LinearGradient(0, chartTop, 0, chartBottom,
                        Color.parseColor("#4D1FE3B0"),
                        Color.parseColor("#001FE3B0"),
                        Shader.TileMode.CLAMP));
                shaderHeight = (int) chartH;
            }
            canvas.drawPath(fillPath, fill);
            canvas.drawPath(strokePath, glow);
            canvas.drawPath(strokePath, trace);

            for (int i = 0; i < filled; i += 12) {
                int idx = (head - filled + i + HISTORY_SIZE) % HISTORY_SIZE;
                if (peakHistory[idx] >= CHART_MIN) {
                    float x = plotLeft + plotSpan * (i / denom);
                    float y = yForDb(clamp(peakHistory[idx], CHART_MIN, CHART_MAX), chartTop, chartH);
                    canvas.drawCircle(x, y, 1.9f * dp, peakDot);
                }
            }
            // live head marker
            canvas.drawCircle(lastX, lastY, 4.2f * dp, headOuter);
            canvas.drawCircle(lastX, lastY, 2.4f * dp, headInner);
        } else {
            gridLabel.setTextAlign(Paint.Align.CENTER);
            gridLabel.setColor(Color.parseColor("#3E5468"));
            canvas.drawText("等待测量数据…", (left + right) / 2f,
                    chartTop + chartH / 2f + 3 * dp, gridLabel);
            gridLabel.setColor(Color.parseColor("#5F7389"));
        }
        canvas.restore();

        if (alarmActive) {
            rect.set(left, chartTop, right, chartBottom);
            canvas.drawRoundRect(rect, chartRadius, chartRadius, alertWash);
            canvas.drawRoundRect(rect, chartRadius, chartRadius, alertBorder);
        }
    }

    private void drawSegment(Canvas canvas, float left, float span, float y, float h,
                             double fromDb, double toDb, Paint paint) {
        float x1 = xForDb(fromDb, left, span);
        float x2 = xForDb(toDb, left, span);
        canvas.drawRect(x1, y, x2, y + h, paint);
    }

    private static float xForDb(double db, float left, float span) {
        return (float) (left + (db - SCALE_MIN) / (SCALE_MAX - SCALE_MIN) * span);
    }

    private static float yForDb(double db, float top, float h) {
        return (float) (top + (1.0 - (db - CHART_MIN) / (CHART_MAX - CHART_MIN)) * h);
    }

    private static double clamp(double v, double lo, double hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
