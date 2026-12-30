package com.redmi.decibelmeter;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.Locale;

/** Full-featured WAV playback sheet: waveform, seek, play/pause, stop, share, delete. */
final class PlayerDialog {
    private final Context context;
    private final File file;
    private final Runnable onChanged;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable ticker;

    private AlertDialog dialog;
    private MediaPlayer player;
    private WaveformView waveform;
    private SeekBar seekBar;
    private TextView timeText;
    private Button playButton;
    private boolean paused;
    private boolean destroyed;

    PlayerDialog(Context context, File file, Runnable onChanged) {
        this.context = context;
        this.file = file;
        this.onChanged = onChanged;
        this.ticker = new Runnable() {
            @Override
            public void run() {
                if (destroyed || player == null || !player.isPlaying()) return;
                int pos = player.getCurrentPosition();
                int dur = player.getDuration();
                updateProgress(pos, dur);
                handler.postDelayed(this, 120L);
            }
        };
    }

    void show() {
        float dp = context.getResources().getDisplayMetrics().density;
        int pad = (int) (18 * dp);
        LinearLayout box = new LinearLayout(context);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(context);
        title.setText(file.getName());
        title.setTextColor(Color.parseColor("#F2F6FA"));
        title.setTextSize(15f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(title);

        TextView path = new TextView(context);
        path.setText("录制时间：" + WavRecorder.timestampLabel(file) + "\n" + file.getParent());
        path.setTextColor(Color.parseColor("#8B9BAD"));
        path.setTextSize(10f);
        path.setLineSpacing(2 * dp, 1f);
        path.setPadding(0, (int) (2 * dp), 0, (int) (10 * dp));
        box.addView(path);

        waveform = new WaveformView(context, null);
        waveform.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (int) (96 * dp)));
        box.addView(waveform);

        seekBar = new SeekBar(context);
        seekBar.setMax(1000);
        box.addView(seekBar);

        timeText = new TextView(context);
        timeText.setText("00:00 / 00:00");
        timeText.setTextColor(Color.parseColor("#8B9BAD"));
        timeText.setTextSize(12f);
        timeText.setGravity(Gravity.CENTER);
        box.addView(timeText);

        LinearLayout controls = new LinearLayout(context);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setGravity(Gravity.CENTER_VERTICAL);
        controls.setPadding(0, (int) (12 * dp), 0, 0);

        playButton = button("▶ 播放");
        playButton.setBackgroundResource(R.drawable.chip_active);
        playButton.setTextColor(Color.parseColor("#1FE3B0"));
        Button stopBtn = button("■ 停止");
        Button shareBtn = button("分享");
        Button deleteBtn = button("删除");
        controls.addView(playButton, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.4f));
        controls.addView(stopBtn, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        controls.addView(shareBtn, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        controls.addView(deleteBtn, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        box.addView(controls);

        playButton.setOnClickListener(v -> togglePlay());
        stopBtn.setOnClickListener(v -> stop());
        shareBtn.setOnClickListener(v -> share());
        deleteBtn.setOnClickListener(v -> remove());
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                if (!fromUser) return;
                float fraction = p / 1000f;
                waveform.setProgress(fraction);
                if (player != null) {
                    player.seekTo((int) (player.getDuration() * fraction));
                }
            }
        });
        waveform.setSeekListener(fraction -> {
            seekBar.setProgress((int) (fraction * 1000));
            if (player != null) player.seekTo((int) (player.getDuration() * fraction));
        });

        dialog = new AlertDialog.Builder(context)
                .setTitle("录音回放")
                .setView(box)
                .setPositiveButton("关闭", null)
                .setOnDismissListener(d -> dispose())
                .create();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawableResource(R.drawable.bg_dialog);
        }
        dialog.show();

        double dur = WavRecorder.durationSeconds(file);
        timeText.setText("00:00 / " + fmt(dur));
        new Thread(() -> waveform.load(file), "waveform-load").start();
    }

    private Button button(String text) {
        Button b = new Button(context);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(12f);
        b.setMinWidth(0);
        b.setMinHeight(0);
        b.setTextColor(Color.parseColor("#F4F8FC"));
        b.setBackgroundResource(R.drawable.chip_idle);
        b.setStateListAnimator(null);
        float d = context.getResources().getDisplayMetrics().density;
        b.setPadding((int) (2 * d), 0, (int) (2 * d), 0);
        return b;
    }

    private void togglePlay() {
        if (player != null && player.isPlaying()) {
            player.pause();
            paused = true;
            playButton.setText("▶ 播放");
            handler.removeCallbacks(ticker);
            return;
        }
        try {
            if (player == null) {
                player = new MediaPlayer();
                player.setDataSource(file.getAbsolutePath());
                player.prepare();
                player.setOnCompletionListener(mp -> stop());
            }
            if (paused && player.getCurrentPosition() >= player.getDuration()) {
                player.seekTo(0);
            }
            player.start();
            paused = false;
            playButton.setText("❚❚ 暂停");
            handler.removeCallbacks(ticker);
            handler.post(ticker);
        } catch (Exception e) {
            Toast.makeText(context, "无法播放：" + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private void stop() {
        handler.removeCallbacks(ticker);
        if (player != null) {
            try { player.stop(); player.prepare(); } catch (Exception ignored) { }
        }
        paused = false;
        playButton.setText("▶ 播放");
        seekBar.setProgress(0);
        waveform.setProgress(0f);
        timeText.setText("00:00 / " + fmt(WavRecorder.durationSeconds(file)));
    }

    private void share() {
        try {
            Uri uri = Uri.parse("content://com.redmi.decibelmeter.recordings/"
                    + Uri.encode(file.getName()));
            Intent intent = new Intent(Intent.ACTION_SEND);
            intent.setType("audio/wav");
            intent.putExtra(Intent.EXTRA_STREAM, uri);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            context.startActivity(Intent.createChooser(intent, "分享录音"));
        } catch (RuntimeException e) {
            Toast.makeText(context, "无法分享：" + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private void remove() {
        dispose();
        if (file.delete()) {
            Toast.makeText(context, "已删除", Toast.LENGTH_SHORT).show();
            if (onChanged != null) onChanged.run();
        }
    }

    private void updateProgress(int pos, int dur) {
        if (dur <= 0) return;
        float fraction = Math.min(1f, pos / (float) dur);
        seekBar.setProgress((int) (fraction * 1000));
        waveform.setProgress(fraction);
        timeText.setText(fmt(pos / 1000.0) + " / " + fmt(dur / 1000.0));
    }

    private void dispose() {
        destroyed = true;
        handler.removeCallbacks(ticker);
        if (player != null) {
            try { player.release(); } catch (RuntimeException ignored) { }
            player = null;
        }
        if (dialog != null && dialog.isShowing()) {
            try { dialog.dismiss(); } catch (RuntimeException ignored) { }
        }
        dialog = null;
    }

    private static String fmt(double sec) {
        if (sec < 0) return "--:--";
        int s = (int) sec;
        return String.format(Locale.CHINA, "%02d:%02d", s / 60, s % 60);
    }
}
