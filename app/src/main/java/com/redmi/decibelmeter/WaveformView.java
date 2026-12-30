package com.redmi.decibelmeter;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

import java.io.File;
import java.io.FileInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** WAV amplitude envelope with playback position and tap-to-seek. */
public class WaveformView extends View {
    interface SeekListener {
        void onSeek(float fraction);
    }

    private static final int COLUMNS = 120;
    private final float[] peaks = new float[COLUMNS];
    private final Paint played = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pending = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint cursor = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float dp;
    private float progress;
    private SeekListener listener;
    private boolean hasData;

    public WaveformView(Context c, AttributeSet attrs) {
        super(c, attrs);
        dp = c.getResources().getDisplayMetrics().density;
        played.setColor(Color.parseColor("#19E3A8"));
        pending.setColor(Color.parseColor("#385066"));
        cursor.setColor(Color.WHITE);
        cursor.setStrokeWidth(1.5f * dp);
    }

    void setSeekListener(SeekListener l) {
        listener = l;
    }

    void setProgress(float fraction) {
        progress = Math.max(0f, Math.min(1f, fraction));
        invalidate();
    }

    /** Reads 16-bit mono PCM WAV peaks; call off the main thread. */
    void load(File wav) {
        float max = 0.001f;
        try (FileInputStream fis = new FileInputStream(wav)) {
            byte[] header = new byte[44];
            if (fis.read(header) < 44) return;
            ByteBuffer hb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
            int dataSize = hb.getInt(40) & 0xFFFFFFFF;
            int samples = Math.min(dataSize / 2, 8_000_000); // cap decode at ~166 s
            int perColumn = Math.max(1, samples / COLUMNS);
            byte[] buf = new byte[perColumn * 2];
            for (int c = 0; c < COLUMNS; c++) {
                int read = fis.read(buf, 0, buf.length);
                if (read < 2) break;
                float peak = 0f;
                for (int i = 0; i + 1 < read; i += 2) {
                    int s = (buf[i] & 0xFF) | ((buf[i + 1] & 0xFF) << 8);
                    if (s >= 32768) s -= 65536;
                    float a = Math.abs(s) / 32768f;
                    if (a > peak) peak = a;
                }
                peaks[c] = peak;
                if (peak > max) max = peak;
            }
            hasData = true;
        } catch (Exception ignored) { }
        for (int i = 0; i < COLUMNS; i++) {
            peaks[i] = Math.max(0.04f, peaks[i] / max);
        }
        postInvalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth(), h = getHeight();
        if (w < 10 || h < 10) return;
        float mid = h / 2f;
        float colW = w / COLUMNS;
        int playedCols = (int) (progress * COLUMNS);
        for (int i = 0; i < COLUMNS; i++) {
            float half = Math.max(1.5f * dp, peaks[i] * (mid - 6 * dp));
            float x = i * colW + colW * 0.15f;
            float bw = Math.max(1f, colW * 0.7f);
            canvas.drawRect(x, mid - half, x + bw, mid + half,
                    i <= playedCols ? played : pending);
        }
        float cx = progress * w;
        canvas.drawLine(cx, 0, cx, h, cursor);
        if (!hasData) {
            canvas.drawLine(0, mid, w, mid, pending);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        float x = event.getX();
        if (x < 0 || x > getWidth() || getWidth() <= 0) return super.onTouchEvent(event);
        float fraction = x / getWidth();
        if (event.getAction() == MotionEvent.ACTION_DOWN
                || event.getAction() == MotionEvent.ACTION_MOVE) {
            setProgress(fraction);
            if (listener != null) listener.onSeek(fraction);
            return true;
        }
        return super.onTouchEvent(event);
    }
}
