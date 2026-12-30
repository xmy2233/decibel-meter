package com.redmi.decibelmeter;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.provider.MediaStore;
import android.provider.Settings;
import android.view.DisplayCutout;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity {
    private static final int REQ_PERMISSIONS = 1001;
    private static final int REQ_PROJECTION = 1002;

    private Prefs prefs;
    private MeterService service;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable serviceBinder = this::bindMeterService;
    private boolean bound;
    private boolean exporting;
    private boolean measuring;
    private boolean waitingStart;
    private boolean scanningRecordings;
    private boolean alarmActive;
    private long lastAlarmMs;

    private TextView statusDot;
    private TextView statusText;
    private TextView recBadge;
    private String recStartLabel;
    private Button btnRecordings;
    private TextView sourceText;
    private TextView dbValue;
    private TextView dbUnit;
    private TextView levelChip;
    private TextView dbFsText;
    private TextView clippingText;
    private TextView statMax;
    private TextView statMin;
    private TextView statAvg;
    private TextView statPeak;
    private TextView statLeq;
    private TextView statTime;
    private Button btnStart;
    private Button btnWeight;
    private Button btnResponse;
    private Button btnAlarm;
    private MeterView meterView;

    private final AudioMeterEngine.Listener uiListener = new AudioMeterEngine.Listener() {
        @Override
        public void onSample(AudioMeterEngine.Snapshot s) {
            waitingStart = false;
            statusDot.setTextColor(colorForDb(s.db));
            statusText.setText(R.string.measuring);
            statusText.setTextColor(getColor(R.color.accent));

            dbValue.setText(String.format(Locale.CHINA, "%.1f", s.db));
            dbValue.setTextColor(colorForDb(s.db));
            updateLevelChip(s.db);
            dbUnit.setText("dB " + (s.aWeighting ? "A" : "Z"));
            if (prefs.isShowDbfs()) {
                dbFsText.setText(String.format(Locale.CHINA, "dBFS %.1f · 偏移 %.1f dB", s.dbFs, s.offsetDb));
            } else {
                dbFsText.setText(String.format(Locale.CHINA, "偏移 %.1f dB", s.offsetDb));
            }
            clippingText.setVisibility(s.clipping ? View.VISIBLE : View.GONE);
            recBadge.setText(recStartLabel == null ? "● REC" : "● REC " + recStartLabel);
            recBadge.setVisibility(s.recording ? View.VISIBLE : View.GONE);
            sourceText.setText((s.fastResponse ? "Fast" : "Slow") + " · " + s.sourceLabel);

            statMax.setText(fmt(s.maxDb));
            statMin.setText(fmt(s.minDb));
            statAvg.setText(fmt(s.avgDb));
            statPeak.setText(fmt(s.peakDb));
            statLeq.setText(fmt(s.leqDb));
            int secs = (int) s.elapsedSec;
            statTime.setText(String.format(Locale.CHINA, "%02d:%02d", secs / 60, secs % 60));

            updateAlarm(s.db);
            meterView.push(s.db, s.peakDb, prefs.getAlarmThreshold(),
                    prefs.isAlarmEnabled(), alarmActive);
            meterView.invalidate(); // 20 Hz capture-driven redraw, never 165 Hz idle redraw
        }

        @Override
        public void onError(String message) {
            if ("CANCELLED".equals(message)) return;
            waitingStart = false;
            measuring = false;
            alarmActive = false;
            meterView.setAlarmVisual(false);
            updateStartButton();
            setIdleStatus();
            String code = message;
            String detail = "";
            if (message != null) {
                int sep = message.indexOf("::");
                if (sep >= 0) {
                    code = message.substring(0, sep);
                    detail = "\n\n诊断信息：\n" + message.substring(sep + 2);
                }
            }
            switch (code == null ? "" : code) {
                case "NO_PERMISSION":
                    showPermissionDialog(false);
                    break;
                case "MIC_BUSY":
                    showMessageDialog(getString(R.string.mic_busy) + detail, true);
                    break;
                case "MIC_OP_DENIED":
                    showMessageDialog("澎湃OS 拦截了麦克风访问（AppOps 非允许）。" + detail, true);
                    break;
                case "MIC_SILENT":
                    showMessageDialog("麦克风持续输出全零信号，所有音频源均不可用。" + detail, true);
                    break;
                case "CAPTURE_STOPPED":
                    showMessageDialog("音频采集被系统中断，请重试。" + detail, true);
                    break;
                case "FOREGROUND_FAILED":
                case "INIT_FAILED":
                    showMessageDialog(getString(R.string.audio_init_failed) + detail, true);
                    break;
                default:
                    if (message != null && !message.isEmpty()) {
                        showMessageDialog(message, false);
                    }
                    break;
            }
        }

        @Override
        public void onRecordingError(String message) {
            // Measurement continues; only the WAV recording stopped (disk full, write error...).
            recBadge.setVisibility(View.GONE);
            Toast.makeText(MainActivity.this,
                    "录音中断：" + message + "（分贝测量继续）", Toast.LENGTH_LONG).show();
        }
    };

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((MeterService.LocalBinder) binder).getService();
            service.setUiListener(uiListener);
            bound = true;
            // Do NOT clobber the pending-start state set by doStart(): the
            // service may not have opened the microphone yet at bind time.
            if (!waitingStart) {
                measuring = service.isMeasuring();
                updateStartButton();
                if (measuring) {
                    statusText.setText(R.string.measuring);
                    statusDot.setTextColor(getColor(R.color.accent));
                }
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            bound = false;
            service = null;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = new Prefs(this);
        setContentView(R.layout.activity_main);
        applyCutoutAndInsets();

        statusDot = findViewById(R.id.statusDot);
        statusText = findViewById(R.id.statusText);
        recBadge = findViewById(R.id.recBadge);
        btnRecordings = findViewById(R.id.btnRecordings);
        sourceText = findViewById(R.id.sourceText);
        dbValue = findViewById(R.id.dbValue);
        dbUnit = findViewById(R.id.dbUnit);
        levelChip = findViewById(R.id.levelChip);
        dbFsText = findViewById(R.id.dbFsText);
        setLevelChip("待机", getColor(R.color.text_secondary));
        clippingText = findViewById(R.id.clippingText);
        statMax = findViewById(R.id.statMax);
        statMin = findViewById(R.id.statMin);
        statAvg = findViewById(R.id.statAvg);
        statPeak = findViewById(R.id.statPeak);
        statLeq = findViewById(R.id.statLeq);
        statTime = findViewById(R.id.statTime);
        btnStart = findViewById(R.id.btnStart);
        btnWeight = findViewById(R.id.btnWeight);
        btnResponse = findViewById(R.id.btnResponse);
        btnAlarm = findViewById(R.id.btnAlarm);
        meterView = findViewById(R.id.meterView);

        findViewById(R.id.btnSettings).setOnClickListener(v -> showSettingsDialog());
        btnRecordings.setOnClickListener(v -> showRecordingsDialog());
        refreshRecordingsButton();
        btnWeight.setOnClickListener(v -> {
            if (service != null) service.getEngine().setAWeighting(!prefs.isAWeighting());
            else prefs.setAWeighting(!prefs.isAWeighting());
            meterView.reset();
            refreshControlLabels();
        });
        btnResponse.setOnClickListener(v -> {
            if (service != null) service.getEngine().setFastResponse(!prefs.isFastResponse());
            else prefs.setFastResponse(!prefs.isFastResponse());
            refreshControlLabels();
        });
        btnAlarm.setOnClickListener(v -> {
            prefs.setAlarmEnabled(!prefs.isAlarmEnabled());
            if (!prefs.isAlarmEnabled()) {
                alarmActive = false;
                meterView.setAlarmVisual(false);
            }
            refreshControlLabels();
        });
        findViewById(R.id.btnReset).setOnClickListener(v -> {
            if (service != null) service.getEngine().resetStats();
            meterView.reset();
            statMax.setText("--.-");
            statMin.setText("--.-");
            statAvg.setText("--.-");
            statPeak.setText("--.-");
            statLeq.setText("--.-");
            statTime.setText("00:00");
        });
        btnStart.setOnClickListener(v -> {
            if (measuring || waitingStart) {
                doStop();
            } else {
                requestPermissionsAndStart();
            }
        });

        refreshControlLabels();
        applyScreenOn();
        // Do NOT create the service via bindService up front: on Android 15+
        // a bound-existing service can fail the foreground-only microphone
        // permission eligibility check when startForegroundService() arrives.
        // Only bind after the service is already foreground, or if it survived
        // an Activity recreation.
        if (MeterService.isActive()) {
            bindMeterService();
        }
    }

    private void bindMeterService() {
        if (bound || isFinishing()) return;
        try {
            bindService(new Intent(this, MeterService.class), connection, 0);
        } catch (RuntimeException ignored) { }
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyScreenOn();
        refreshRecordingsButton();
        if (measuring && !hasAudioPermission()) {
            doStop();
            showPermissionDialog(false);
        }
    }

    @Override
    protected void onDestroy() {
        if (bound) {
            if (service != null) service.setUiListener(null);
            unbindService(connection);
            bound = false;
        }
        super.onDestroy();
    }

    private void applyCutoutAndInsets() {
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(lp);
        }
        View scroll = findViewById(R.id.rootScroll);
        int baseStart = (int) (16 * getResources().getDisplayMetrics().density);
        int baseTop = (int) (12 * getResources().getDisplayMetrics().density);
        int baseEnd = baseStart;
        int baseBottom = (int) (20 * getResources().getDisplayMetrics().density);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            scroll.setOnApplyWindowInsetsListener((v, insets) -> {
                DisplayCutout cutout = insets.getDisplayCutout();
                int l = cutout != null ? cutout.getSafeInsetLeft() : 0;
                int r = cutout != null ? cutout.getSafeInsetRight() : 0;
                v.setPadding(baseStart + l, baseTop, baseEnd + r, baseBottom);
                return insets;
            });
        } else {
            scroll.setPadding(baseStart, baseTop, baseEnd, baseBottom);
        }
    }

    private void applyScreenOn() {
        if (prefs.isKeepScreenOn()) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    private boolean hasAudioPermission() {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestPermissionsAndStart() {
        if (!hasAudioPermission()) {
            if (shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
                showPermissionDialog(true);
            } else {
                List<String> req = new ArrayList<>();
                req.add(Manifest.permission.RECORD_AUDIO);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    req.add(Manifest.permission.POST_NOTIFICATIONS);
                }
                requestPermissions(req.toArray(new String[0]), REQ_PERMISSIONS);
            }
            return;
        }
        requestProjectionAndStart();
    }

    private void requestProjectionAndStart() {
        if (prefs.isEchoCancelEnabled() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            if (mpm != null) {
                try {
                    startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJECTION);
                    return;
                } catch (RuntimeException ignored) { }
            }
        }
        doStart();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PROJECTION) return;
        if (resultCode == RESULT_OK && data != null) {
            MeterService.setPendingProjectionRequest(resultCode, data);
            Toast.makeText(this, "已授权捕获手机播放声音", Toast.LENGTH_SHORT).show();
            doStart();
            return;
        }
        // Denied: offer a one-tap path to start without software AEC instead of
        // forcing the system dialog again on every start.
        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("未授权屏幕捕获")
                .setMessage("没有屏幕捕获授权，软件 AEC 无法分离手机自身播放的音乐/视频声，只保留通话链路 AEC。\n\n"
                        + "· 本次直接测量：不启用软件 AEC 照常测\n"
                        + "· 关闭 AEC 并测量：以后不再弹授权，优先用 UNPROCESSED 原始声压")
                .setPositiveButton("本次直接测量", (d, w) -> doStart())
                .setNeutralButton("关闭 AEC 并测量", (d, w) -> {
                    setEchoCancelPref(false);
                    doStart();
                })
                .setNegativeButton("取消", null)
                .create();
        styleDialog(dlg);
        dlg.show();
    }

    private void setEchoCancelPref(boolean enabled) {
        if (service != null) service.getEngine().setEchoCancelEnabled(enabled);
        else prefs.setEchoCancelEnabled(enabled);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_PERMISSIONS) return;
        boolean audioGranted = false;
        for (int i = 0; i < permissions.length; i++) {
            if (Manifest.permission.RECORD_AUDIO.equals(permissions[i])
                    && grantResults.length > i && grantResults[i] == PackageManager.PERMISSION_GRANTED) {
                audioGranted = true;
            }
        }
        if (audioGranted) {
            requestProjectionAndStart();
        } else {
            showPermissionDialog(false);
        }
    }

    private void doStart() {
        recStartLabel = new java.text.SimpleDateFormat("HH:mm:ss", Locale.CHINA)
                .format(new java.util.Date());
        waitingStart = true;
        measuring = true;
        statusText.setText("启动中…");
        statusText.setTextColor(getColor(R.color.text_secondary));
        statusDot.setTextColor(getColor(R.color.text_secondary));
        updateStartButton();
        Intent i = new Intent(this, MeterService.class);
        i.setAction(MeterService.ACTION_START);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(i);
        } else {
            startService(i);
        }
        // Bind only after startForeground() has had time to complete.
        mainHandler.removeCallbacks(serviceBinder);
        mainHandler.postDelayed(serviceBinder, 300L);
    }

    private void doStop() {
        mainHandler.removeCallbacks(serviceBinder);
        if (bound && service != null) {
            service.stopMeasurement();
            unbindService(connection);
            bound = false;
            service = null;
        }
        stopService(new Intent(this, MeterService.class));
        measuring = false;
        waitingStart = false;
        alarmActive = false;
        meterView.reset();
        meterView.setAlarmVisual(false);
        updateStartButton();
        setIdleStatus();
        dbValue.setText("--.-");
        dbValue.setTextColor(getColor(R.color.accent));
        dbFsText.setText("");
        statMax.setText("--.-");
        statMin.setText("--.-");
        statAvg.setText("--.-");
        statPeak.setText("--.-");
        statLeq.setText("--.-");
        statTime.setText("00:00");
        sourceText.setText((prefs.isAWeighting() ? "A" : "Z") + " · 待机");
        refreshRecordingsButton();
    }

    private void setIdleStatus() {
        statusDot.setTextColor(getColor(R.color.text_secondary));
        statusText.setText(R.string.ready);
        statusText.setTextColor(getColor(R.color.text_secondary));
        clippingText.setVisibility(View.GONE);
        recBadge.setVisibility(View.GONE);
        recStartLabel = null;
        setLevelChip("待机", getColor(R.color.text_secondary));
    }

    private void updateStartButton() {
        boolean active = measuring || waitingStart;
        btnStart.setText(active ? R.string.stop : R.string.start);
        btnStart.setTextColor(active ? Color.WHITE : Color.parseColor("#04130F"));
        btnStart.setBackgroundResource(active ? R.drawable.btn_danger : R.drawable.btn_primary);
    }

    private void refreshControlLabels() {
        btnWeight.setText(prefs.isAWeighting() ? "A 计权" : "Z 线性");
        styleChip(btnWeight, prefs.isAWeighting());
        btnResponse.setText(prefs.isFastResponse() ? "Fast" : "Slow");
        styleChip(btnResponse, prefs.isFastResponse());
        btnAlarm.setText(prefs.isAlarmEnabled()
                ? String.format(Locale.CHINA, "报警 %.0f", prefs.getAlarmThreshold())
                : "报警关");
        styleChip(btnAlarm, prefs.isAlarmEnabled());
        dbUnit.setText("dB " + (prefs.isAWeighting() ? "A" : "Z"));
        if (!measuring) {
            sourceText.setText((prefs.isAWeighting() ? "A" : "Z") + " · 待机");
        }
    }

    private void styleChip(Button b, boolean active) {
        b.setBackgroundResource(active ? R.drawable.chip_active : R.drawable.chip_idle);
        b.setTextColor(active ? getColor(R.color.accent) : getColor(R.color.text_primary));
    }

    private void setLevelChip(String label, int color) {
        if (levelChip == null) return;
        levelChip.setText(label);
        levelChip.setTextColor(color);
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
        bg.setCornerRadius(18 * getResources().getDisplayMetrics().density);
        bg.setColor(Color.argb(30, Color.red(color), Color.green(color), Color.blue(color)));
        bg.setStroke((int) (1 * getResources().getDisplayMetrics().density),
                Color.argb(150, Color.red(color), Color.green(color), Color.blue(color)));
        levelChip.setBackground(bg);
    }

    private void updateLevelChip(double db) {
        if (db < 45) {
            setLevelChip("安静", getColor(R.color.level_green));
        } else if (db < 60) {
            setLevelChip("正常", getColor(R.color.accent));
        } else if (db < 75) {
            setLevelChip("偏吵", getColor(R.color.level_yellow));
        } else if (db < 90) {
            setLevelChip("嘈杂", getColor(R.color.level_orange));
        } else {
            setLevelChip("危险", getColor(R.color.level_red));
        }
    }

    private void updateAlarm(double db) {
        if (!prefs.isAlarmEnabled()) {
            if (alarmActive) {
                alarmActive = false;
                meterView.setAlarmVisual(false);
            }
            return;
        }
        double threshold = prefs.getAlarmThreshold();
        if (db >= threshold) {
            long now = SystemClock.elapsedRealtime();
            if (!alarmActive && now - lastAlarmMs > 1500L) {
                lastAlarmMs = now;
                alarmActive = true;
                meterView.setAlarmVisual(true);
                pulseVibrate();
            }
        } else if (db < threshold - 2.0 && alarmActive) {
            alarmActive = false;
            meterView.setAlarmVisual(false);
        }
    }

    @SuppressWarnings("deprecation")
    private void pulseVibrate() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                VibratorManager vm = (VibratorManager) getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                if (vm != null) {
                    vm.getDefaultVibrator().vibrate(
                            VibrationEffect.createOneShot(180, VibrationEffect.DEFAULT_AMPLITUDE));
                }
            } else {
                Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
                if (v != null) {
                    v.vibrate(VibrationEffect.createOneShot(180, VibrationEffect.DEFAULT_AMPLITUDE));
                }
            }
        } catch (RuntimeException ignored) { }
    }

    private int colorForDb(double db) {
        int c = getColor(R.color.level_green);
        if (db >= 85) c = getColor(R.color.level_red);
        else if (db >= 70) c = getColor(R.color.level_orange);
        else if (db >= 55) c = getColor(R.color.level_yellow);
        return c;
    }

    private static String fmt(double v) {
        return Double.isInfinite(v) || Double.isNaN(v) ? "--.-" : String.format(Locale.CHINA, "%.1f", v);
    }

    private void showPermissionDialog(boolean rationale) {
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(R.string.permission_title)
                .setMessage(rationale ? getString(R.string.permission_message)
                        : getString(R.string.permission_denied))
                .setNegativeButton(R.string.cancel, null);
        if (rationale) {
            builder.setPositiveButton(R.string.go_settings, (d, w) -> openAppSettings());
        } else {
            builder.setPositiveButton("允许并继续", (d, w) -> requestPermissions(new String[]{
                    Manifest.permission.RECORD_AUDIO,
                    Manifest.permission.POST_NOTIFICATIONS
            }, REQ_PERMISSIONS));
        }
        styleDialog(builder.show());
    }

    private void showMessageDialog(String msg, boolean offerSettings) {
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("提示")
                .setMessage(msg)
                .setPositiveButton("知道了", null);
        if (offerSettings) {
            b.setNeutralButton(R.string.go_settings, (d, w) -> openAppSettings());
        }
        styleDialog(b.show());
    }

    private void openAppSettings() {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (RuntimeException e) {
            Toast.makeText(this, "无法打开系统设置", Toast.LENGTH_SHORT).show();
        }
    }

    private File[] listWavFiles() {
        File dir = WavRecorder.getRecordingsDir(this);
        File[] files = dir.listFiles((d, name) -> name.toLowerCase(Locale.ROOT).endsWith(".wav"));
        if (files == null) return new File[0];
        Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
        return files;
    }

    private void refreshRecordingsButton() {
        btnRecordings.setText("录音 " + listWavFiles().length);
    }

    private AlertDialog styleDialog(AlertDialog d) {
        if (d != null && d.getWindow() != null) {
            d.getWindow().setBackgroundDrawableResource(R.drawable.bg_dialog);
        }
        return d;
    }

    private static String sizeLabel(long bytes) {
        if (bytes < 1024 * 1024) return String.format(Locale.CHINA, "%.0f KB", bytes / 1024.0);
        return String.format(Locale.CHINA, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    /**
     * Scans/repairs recordings on a background thread, then builds the dialog
     * on the main thread. Keeps large libraries from blocking the UI.
     */
    private void showRecordingsDialog() {
        if (scanningRecordings) return;
        scanningRecordings = true;
        final AlertDialog loading = new AlertDialog.Builder(this)
                .setTitle("录音文件")
                .setMessage("正在读取录音列表…")
                .setCancelable(true)
                .create();
        styleDialog(loading);
        loading.show();
        new Thread(() -> {
            File[] files = listWavFiles();
            double[] secs = new double[files.length];
            for (int i = 0; i < files.length; i++) {
                try {
                    WavRecorder.repairIfNeeded(files[i]);
                    secs[i] = WavRecorder.durationSeconds(files[i]);
                } catch (RuntimeException e) {
                    secs[i] = -1;
                }
            }
            mainHandler.post(() -> {
                scanningRecordings = false;
                try { loading.dismiss(); } catch (RuntimeException ignored) { }
                if (isFinishing() || isDestroyed()) return;
                refreshRecordingsButton();
                buildRecordingsDialog(files, secs);
            });
        }, "decibel-scan").start();
    }

    private void buildRecordingsDialog(File[] files, double[] secs) {
        final AlertDialog[] dlgRef = new AlertDialog[1];
        float density = getResources().getDisplayMetrics().density;
        int pad = (int) (16 * density);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad, pad, pad);

        TextView path = new TextView(this);
        path.setText("保存位置：" + WavRecorder.getRecordingsDir(this).getAbsolutePath());
        path.setTextColor(getColor(R.color.text_secondary));
        path.setTextSize(11f);
        box.addView(path);

        final java.util.Set<File> selected = new java.util.LinkedHashSet<>();
        final List<CheckBox> checks = new ArrayList<>();
        final Runnable[] updateSelUiRef = new Runnable[1];
        if (files.length > 0) {
            Button exportBtn = new Button(this);
            exportBtn.setText("一键导出全部 (" + files.length + ") 到 Music/DecibelMeter");
            exportBtn.setAllCaps(false);
            exportBtn.setTextSize(13f);
            exportBtn.setTextColor(getColor(R.color.accent));
            exportBtn.setBackgroundResource(R.drawable.chip_active);
            exportBtn.setStateListAnimator(null);
            exportBtn.setMinHeight(0);
            exportBtn.setMinWidth(0);
            exportBtn.setPadding(pad, (int) (10 * density), pad, (int) (10 * density));
            exportBtn.setOnClickListener(v -> {
                dlgRef[0].dismiss();
                exportAllRecordings();
            });
            LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            elp.topMargin = (int) (10 * density);
            elp.bottomMargin = (int) (6 * density);
            box.addView(exportBtn, elp);

            TextView hint = new TextView(this);
            hint.setText("点一行勾选（支持多选），点右侧 ▶ 试听。");
            hint.setTextColor(getColor(R.color.text_secondary));
            hint.setTextSize(10.5f);
            hint.setPadding(0, 0, 0, (int) (6 * density));
            box.addView(hint);

            final Button selectAllBtn = new Button(this);
            selectAllBtn.setText("全选");
            selectAllBtn.setAllCaps(false);
            selectAllBtn.setTextSize(12.5f);
            selectAllBtn.setTextColor(getColor(R.color.text_primary));
            selectAllBtn.setBackgroundResource(R.drawable.chip_idle);
            selectAllBtn.setStateListAnimator(null);
            selectAllBtn.setMinHeight(0);
            selectAllBtn.setMinWidth(0);
            selectAllBtn.setPadding((int) (8 * density), (int) (9 * density),
                    (int) (8 * density), (int) (9 * density));

            final Button deleteBtn = new Button(this);
            deleteBtn.setText("删除选中 (0)");
            deleteBtn.setAllCaps(false);
            deleteBtn.setTextSize(12.5f);
            deleteBtn.setTextColor(Color.WHITE);
            deleteBtn.setBackgroundResource(R.drawable.btn_danger);
            deleteBtn.setStateListAnimator(null);
            deleteBtn.setMinHeight(0);
            deleteBtn.setMinWidth(0);
            deleteBtn.setPadding((int) (8 * density), (int) (9 * density),
                    (int) (8 * density), (int) (9 * density));
            deleteBtn.setEnabled(false);
            deleteBtn.setAlpha(0.4f);

            final Runnable updateSelUi = () -> {
                int n = selected.size();
                deleteBtn.setText("删除选中 (" + n + ")");
                deleteBtn.setEnabled(n > 0);
                deleteBtn.setAlpha(n > 0 ? 1f : 0.4f);
                selectAllBtn.setText(n > 0 && n == files.length ? "取消全选" : "全选");
            };
            updateSelUiRef[0] = updateSelUi;

            selectAllBtn.setOnClickListener(v -> {
                boolean clear = selected.size() == files.length;
                selected.clear();
                if (!clear) {
                    for (File f : files) selected.add(f);
                }
                for (CheckBox c : checks) c.setChecked(!clear);
                updateSelUi.run();
            });

            deleteBtn.setOnClickListener(v -> {
                if (selected.isEmpty()) return;
                if (measuring) {
                    Toast.makeText(this, "请先停止测量再删除（正在写入的录音尚未封口）", Toast.LENGTH_LONG).show();
                    return;
                }
                final File[] targets = selected.toArray(new File[0]);
                AlertDialog confirm = new AlertDialog.Builder(this)
                        .setTitle("删除录音")
                        .setMessage("确定删除选中的 " + targets.length + " 个录音？删除后不可恢复。")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("删除", (d, w) -> {
                            int ok = 0, fail = 0;
                            for (File t : targets) {
                                if (t.exists() && t.delete()) ok++;
                                else fail++;
                            }
                            selected.clear();
                            refreshRecordingsButton();
                            try { if (dlgRef[0] != null) dlgRef[0].dismiss(); } catch (RuntimeException ignored) { }
                            showRecordingsDialog();
                            Toast.makeText(this, fail == 0
                                    ? "已删除 " + ok + " 个录音"
                                    : "已删除 " + ok + " 个，失败 " + fail + " 个", Toast.LENGTH_LONG).show();
                        })
                        .create();
                styleDialog(confirm);
                confirm.show();
            });

            LinearLayout actionRow = new LinearLayout(this);
            actionRow.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            slp.rightMargin = (int) (8 * density);
            actionRow.addView(selectAllBtn, slp);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            actionRow.addView(deleteBtn, dlp);
            LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            alp.bottomMargin = (int) (8 * density);
            box.addView(actionRow, alp);
        }
        if (files.length == 0) {
            TextView empty = new TextView(this);
            empty.setText("暂无录音文件。点击「开始测量」即自动同步录音（WAV）。");
            empty.setTextColor(getColor(R.color.text_primary));
            empty.setTextSize(13f);
            empty.setPadding(0, (int) (24 * density), 0, (int) (16 * density));
            box.addView(empty);
        } else {
            for (int fi = 0; fi < files.length; fi++) {
                final File f = files[fi];
                double sec = secs[fi];
                String dur = sec >= 0
                        ? String.format(Locale.CHINA, "%02d:%02d", (int) sec / 60, (int) sec % 60)
                        : "--:--";
                android.widget.LinearLayout row = new android.widget.LinearLayout(this);
                row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
                row.setGravity(android.view.Gravity.CENTER_VERTICAL);
                row.setBackgroundResource(R.drawable.bg_stat);
                row.setPadding((int) (10 * density), (int) (8 * density),
                        (int) (10 * density), (int) (8 * density));
                row.setClickable(true);
                row.setFocusable(true);

                CheckBox cb = new CheckBox(this);
                cb.setClickable(false);
                cb.setFocusable(false);
                cb.setPadding(0, 0, 0, 0);
                row.addView(cb, new android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT));

                TextView label = new TextView(this);
                label.setText(f.getName() + "\n"
                        + WavRecorder.timestampLabel(f) + " · " + sizeLabel(f.length()) + " · " + dur);
                label.setTextSize(12f);
                label.setTextColor(getColor(R.color.text_primary));
                label.setLineSpacing(2 * density, 1f);
                label.setPadding((int) (8 * density), 0, (int) (8 * density), 0);
                row.addView(label, new android.widget.LinearLayout.LayoutParams(
                        0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

                Button playBtn = new Button(this);
                playBtn.setText("▶");
                playBtn.setAllCaps(false);
                playBtn.setTextSize(13f);
                playBtn.setTextColor(getColor(R.color.accent));
                playBtn.setBackgroundResource(R.drawable.chip_active);
                playBtn.setStateListAnimator(null);
                playBtn.setMinWidth(0);
                playBtn.setMinHeight(0);
                playBtn.setPadding((int) (12 * density), (int) (6 * density),
                        (int) (12 * density), (int) (6 * density));
                playBtn.setOnClickListener(v -> new PlayerDialog(this, f, this::refreshRecordingsButton).show());
                row.addView(playBtn, new android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT));

                row.setOnClickListener(v -> {
                    boolean now = !selected.contains(f);
                    if (now) selected.add(f); else selected.remove(f);
                    cb.setChecked(now);
                    if (updateSelUiRef[0] != null) updateSelUiRef[0].run();
                });
                row.setOnLongClickListener(v -> {
                    row.performClick();
                    return true;
                });

                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                lp.bottomMargin = (int) (8 * density);
                box.addView(row, lp);
            }
        }

        ScrollView scroll = new ScrollView(this);
        scroll.addView(box);
        dlgRef[0] = new AlertDialog.Builder(this)
                .setTitle("录音文件 (" + files.length + ")")
                .setView(scroll)
                .setPositiveButton("关闭", null)
                .create();
        styleDialog(dlgRef[0]);
        dlgRef[0].show();
    }

    /** Copies every WAV from app-private storage to public Music/DecibelMeter. */
    private void exportAllRecordings() {
        if (exporting) return;
        if (measuring) {
            Toast.makeText(this, "请先停止测量再导出（正在写入的录音尚未封口）", Toast.LENGTH_LONG).show();
            return;
        }
        final File[] files = listWavFiles();
        if (files.length == 0) {
            Toast.makeText(this, "没有可导出的录音", Toast.LENGTH_SHORT).show();
            return;
        }
        exporting = true;

        final AlertDialog progress = new AlertDialog.Builder(this)
                .setTitle("正在导出录音")
                .setMessage("0/" + files.length)
                .setCancelable(false)
                .create();
        styleDialog(progress);
        progress.show();

        new Thread(() -> {
            int ok = 0, fail = 0;
            String lastError = null;
            for (int i = 0; i < files.length; i++) {
                final int cur = i;
                final File f = files[i];
                mainHandler.post(() -> {
                    if (progress.isShowing()) {
                        progress.setMessage((cur + 1) + "/" + files.length + "  " + f.getName());
                    }
                });
                try {
                    exportOne(f);
                    ok++;
                } catch (Exception e) {
                    fail++;
                    lastError = f.getName() + ": " + e.getMessage();
                }
            }
            final int okF = ok, failF = fail;
            final String errF = lastError;
            mainHandler.post(() -> {
                exporting = false;
                try { progress.dismiss(); } catch (RuntimeException ignored) { }
                String dest = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                        ? "Music/DecibelMeter"
                        : new File(Environment.getExternalStoragePublicDirectory(
                                Environment.DIRECTORY_MUSIC), "DecibelMeter").getAbsolutePath();
                StringBuilder sb = new StringBuilder();
                sb.append("已导出 ").append(okF).append(" 个音频到公共目录：\n").append(dest);
                if (failF > 0) {
                    sb.append("\n\n失败 ").append(failF).append(" 个");
                    if (errF != null) sb.append("：\n").append(errF);
                }
                sb.append("\n\n可在文件管理器或音乐 App 中查看。");
                showMessageDialog(sb.toString(), false);
            });
        }, "decibel-export").start();
    }

    private void exportOne(File src) throws IOException {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentResolver cr = getContentResolver();
            String relPath = Environment.DIRECTORY_MUSIC + "/DecibelMeter/";
            Uri existing = null;
            try (Cursor c = cr.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    new String[]{MediaStore.Audio.Media._ID},
                    MediaStore.Audio.Media.RELATIVE_PATH + "=? AND " + MediaStore.Audio.Media.DISPLAY_NAME + "=?",
                    new String[]{relPath, src.getName()}, null)) {
                if (c != null && c.moveToFirst()) {
                    existing = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, c.getLong(0));
                }
            }
            Uri target;
            boolean created = false;
            if (existing != null) {
                target = existing;
            } else {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Audio.Media.DISPLAY_NAME, src.getName());
                cv.put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav");
                cv.put(MediaStore.Audio.Media.RELATIVE_PATH, relPath);
                cv.put(MediaStore.Audio.Media.IS_PENDING, 1);
                target = cr.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cv);
                if (target == null) throw new IOException("MediaStore insert failed");
                created = true;
            }
            try (InputStream in = new FileInputStream(src);
                 OutputStream out = cr.openOutputStream(target, "wt")) {
                if (out == null) throw new IOException("openOutputStream failed");
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            if (created) {
                ContentValues done = new ContentValues();
                done.put(MediaStore.Audio.Media.IS_PENDING, 0);
                cr.update(target, done, null, null);
            }
        } else {
            File dir = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_MUSIC), "DecibelMeter");
            if (!dir.exists() && !dir.mkdirs()) throw new IOException("无法创建目录 " + dir);
            File dst = new File(dir, src.getName());
            try (InputStream in = new FileInputStream(src);
                 OutputStream out = new FileOutputStream(dst)) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
        }
    }

    private void showSettingsDialog() {
        float density = getResources().getDisplayMetrics().density;
        int pad = (int) (20 * density);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad, pad, pad);

        box.addView(sectionTitle("声压校准"));

        TextView hint = new TextView(this);
        hint.setText("使用 94 dB @ 1 kHz 声校准器（或已知稳定声源），将麦克风置于声场中，待读数稳定后点击校准。默认按 -26 dBFS @ 94 dB SPL 的 MEMS 典型灵敏度估算。");
        hint.setTextColor(getColor(R.color.text_secondary));
        hint.setTextSize(12f);
        hint.setPadding(0, 0, 0, (int) (10 * density));
        box.addView(hint);

        EditText refInput = new EditText(this);
        refInput.setInputType(android.text.InputType.TYPE_CLASS_NUMBER | android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL);
        refInput.setText("94");
        refInput.setHint("参考声压 dB SPL");
        box.addView(refInput);

        Button calibrateBtn = new Button(this);
        calibrateBtn.setText("按参考声压一键校准");
        calibrateBtn.setAllCaps(false);
        box.addView(calibrateBtn);

        final TextView offsetText = new TextView(this);
        offsetText.setTextColor(getColor(R.color.text_primary));
        offsetText.setTextSize(14f);
        offsetText.setPadding(0, (int) (8 * density), 0, (int) (8 * density));
        box.addView(offsetText);

        LinearLayout tuneRow = new LinearLayout(this);
        tuneRow.setOrientation(LinearLayout.HORIZONTAL);
        Button minus = new Button(this);
        minus.setText("-1 dB");
        Button plus = new Button(this);
        plus.setText("+1 dB");
        Button restore = new Button(this);
        restore.setText("恢复默认");
        minus.setAllCaps(false);
        plus.setAllCaps(false);
        restore.setAllCaps(false);
        tuneRow.addView(minus, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        tuneRow.addView(plus, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        tuneRow.addView(restore, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        box.addView(tuneRow);

        final Runnable refreshOffset = () -> {
            double off = service != null ? service.getEngine().getOffsetDb() : prefs.getOffset();
            offsetText.setText(String.format(Locale.CHINA, "当前校准偏移：+%.2f dB（0 dBFS ≈ %.1f dB SPL）", off, off));
        };
        refreshOffset.run();

        calibrateBtn.setOnClickListener(v -> {
            double ref = 94.0;
            try { ref = Double.parseDouble(refInput.getText().toString().trim()); } catch (NumberFormatException ignored) { }
            ref = Math.max(40.0, Math.min(130.0, ref));
            if (service == null || !service.getEngine().isRunning()) {
                Toast.makeText(this, "请先开始测量，待读数稳定后再校准", Toast.LENGTH_LONG).show();
                return;
            }
            if (!service.getEngine().calibrate(ref)) {
                Toast.makeText(this, getString(R.string.calibrate_wait), Toast.LENGTH_LONG).show();
                return;
            }
            refreshOffset.run();
            Toast.makeText(this, String.format(Locale.CHINA, "校准完成：偏移 %.2f dB",
                    service.getEngine().getOffsetDb()), Toast.LENGTH_LONG).show();
        });
        minus.setOnClickListener(v -> {
            if (service != null) service.getEngine().setOffsetDb(service.getEngine().getOffsetDb() - 1.0);
            else prefs.setOffset(prefs.getOffset() - 1.0f);
            refreshOffset.run();
        });
        plus.setOnClickListener(v -> {
            if (service != null) service.getEngine().setOffsetDb(service.getEngine().getOffsetDb() + 1.0);
            else prefs.setOffset(prefs.getOffset() + 1.0f);
            refreshOffset.run();
        });
        restore.setOnClickListener(v -> {
            if (service != null) service.getEngine().resetCalibration();
            else prefs.resetCalibration();
            refreshOffset.run();
        });

        box.addView(sectionTitle("报警与显示"));
        Switch alarmSwitch = new Switch(this);
        alarmSwitch.setText("超过阈值时震动并闪红");
        alarmSwitch.setChecked(prefs.isAlarmEnabled());
        box.addView(alarmSwitch);

        final TextView thresholdText = new TextView(this);
        thresholdText.setTextColor(getColor(R.color.text_secondary));
        thresholdText.setTextSize(12f);
        thresholdText.setText(String.format(Locale.CHINA, "报警阈值：%.0f dB", prefs.getAlarmThreshold()));
        box.addView(thresholdText);

        SeekBar thresholdBar = new SeekBar(this);
        thresholdBar.setMax(80);
        thresholdBar.setProgress((int) (prefs.getAlarmThreshold() - 40));
        thresholdBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                if (!fromUser) return;
                prefs.setAlarmThreshold(40 + p);
                thresholdText.setText(String.format(Locale.CHINA, "报警阈值：%.0f dB", 40 + p));
                refreshControlLabels();
            }
        });
        box.addView(thresholdBar);

        Switch dbfsSwitch = new Switch(this);
        dbfsSwitch.setText("同时显示原始 dBFS");
        dbfsSwitch.setChecked(prefs.isShowDbfs());
        dbfsSwitch.setOnCheckedChangeListener((b, checked) -> prefs.setShowDbfs(checked));
        box.addView(dbfsSwitch);

        Switch screenSwitch = new Switch(this);
        screenSwitch.setText("测量时保持屏幕常亮");
        screenSwitch.setChecked(prefs.isKeepScreenOn());
        screenSwitch.setOnCheckedChangeListener((b, checked) -> {
            prefs.setKeepScreenOn(checked);
            applyScreenOn();
        });
        box.addView(screenSwitch);

        box.addView(sectionTitle("录音与回声分离"));
        Switch recordSwitch = new Switch(this);
        recordSwitch.setText("开始测量时同步录音（WAV）");
        recordSwitch.setChecked(prefs.isRecordEnabled());
        recordSwitch.setOnCheckedChangeListener((b, checked) -> {
            if (service != null) service.getEngine().setRecordEnabled(checked);
            else prefs.setRecordEnabled(checked);
        });
        box.addView(recordSwitch);

        Switch aecSwitch = new Switch(this);
        aecSwitch.setText("分离手机自身声音（AEC 回声消除）");
        aecSwitch.setChecked(prefs.isEchoCancelEnabled());
        aecSwitch.setOnCheckedChangeListener((b, checked) -> {
            if (service != null) service.getEngine().setEchoCancelEnabled(checked);
            else prefs.setEchoCancelEnabled(checked);
            Toast.makeText(this, "下次开始测量生效", Toast.LENGTH_SHORT).show();
        });
        box.addView(aecSwitch);

        TextView recHint = new TextView(this);
        recHint.setText("录音目录：" + WavRecorder.getRecordingsDir(this).getAbsolutePath()
                + "\nAEC 默认开启：开始测量时会请求授权「捕获手机播放的音频」，用软件自适应滤波从麦克风中扣除手机自身播放的音乐/视频/游戏声，并关闭 AGC。关闭 AEC 时优先 UNPROCESSED。");
        recHint.setTextColor(getColor(R.color.text_secondary));
        recHint.setTextSize(11f);
        recHint.setPadding(0, 0, 0, (int) (8 * density));
        box.addView(recHint);

        Button recListBtn = new Button(this);
        recListBtn.setText("查看录音文件 (" + listWavFiles().length + ")");
        recListBtn.setAllCaps(false);
        recListBtn.setOnClickListener(v -> showRecordingsDialog());
        box.addView(recListBtn);

        Button exportAllBtn = new Button(this);
        exportAllBtn.setText("一键导出全部录音到公共音乐目录");
        exportAllBtn.setAllCaps(false);
        exportAllBtn.setOnClickListener(v -> exportAllRecordings());
        box.addView(exportAllBtn);

        alarmSwitch.setOnCheckedChangeListener((b, checked) -> {
            prefs.setAlarmEnabled(checked);
            refreshControlLabels();
        });

        box.addView(sectionTitle("机型适配与说明"));
        TextView info = new TextView(this);
        info.setText("目标机型：REDMI K90 Max (prague) / 澎湃OS 4.0.6.0 (Android 17)\n"
                + "· 默认开启软件 AEC：授权捕获手机播放音频作参考 + NLMS 抵消，同步录制 WAV\n"
                + "· 采样率回退 48k/44.1k/16k，FLOAT 优先，全零输入自动降级（16k 下 A 计权高频段仅作参考）\n"
                + "· 录音每 2 秒回填 WAV 头并带硬件帧时钟时间戳锚点，异常中断的文件下次打开列表自动修复\n"
                + "· 前台麦克风服务 (FOREGROUND_SERVICE_TYPE_MICROPHONE) 防后台断采\n"
                + "· 165 Hz 屏幕下采集 20 Hz 回调 / 仪表 20 Hz 重绘，降低功耗\n"
                + "· 中置挖孔屏安全区与横竖屏自适应\n"
                + "· 若被澎湃OS省电策略限制，请在下方「应用信息」中将省电设为无限制\n"
                + "· 本机带主动风冷风扇，风扇噪声可能串入麦克风，请避开出风口测噪\n"
                + "· 手机麦克风与音频前端非计量级，本读数仅作参考");
        info.setTextColor(getColor(R.color.text_secondary));
        info.setTextSize(12f);
        info.setLineSpacing(3 * density, 1f);
        box.addView(info);

        Button diagBtn = new Button(this);
        diagBtn.setText("查看音频诊断信息");
        diagBtn.setAllCaps(false);
        diagBtn.setOnClickListener(v -> {
            String log = service != null ? service.getEngine().getDiagnostics() : "";
            if (log == null || log.isEmpty()) log = "暂无诊断记录，请先点击「开始测量」。";
            AlertDialog dlg = new AlertDialog.Builder(this)
                    .setTitle("音频诊断")
                    .setMessage(log)
                    .setPositiveButton("关闭", null)
                    .create();
            styleDialog(dlg);
            dlg.show();
        });
        box.addView(diagBtn);

        Button appInfoBtn = new Button(this);
        appInfoBtn.setText("打开应用信息（权限 / 省电策略）");
        appInfoBtn.setAllCaps(false);
        appInfoBtn.setOnClickListener(v -> openAppSettings());
        box.addView(appInfoBtn);

        // Unify every Button inside the sheet with the dark pill style
        for (int i = 0; i < box.getChildCount(); i++) {
            View child = box.getChildAt(i);
            if (child instanceof Button) {
                styleSheetButton((Button) child);
            } else if (child instanceof LinearLayout) {
                LinearLayout row = (LinearLayout) child;
                for (int j = 0; j < row.getChildCount(); j++) {
                    if (row.getChildAt(j) instanceof Button) {
                        styleSheetButton((Button) row.getChildAt(j));
                    }
                }
            }
        }

        ScrollView scroll = new ScrollView(this);
        scroll.addView(box);
        AlertDialog settingsDialog = new AlertDialog.Builder(this)
                .setTitle("设置与校准")
                .setView(scroll)
                .setPositiveButton("完成", null)
                .create();
        styleDialog(settingsDialog);
        settingsDialog.show();
    }

    private void styleSheetButton(Button b) {
        float d = getResources().getDisplayMetrics().density;
        b.setAllCaps(false);
        b.setTextSize(13f);
        b.setTextColor(getColor(R.color.text_primary));
        b.setBackgroundResource(R.drawable.chip_idle);
        b.setStateListAnimator(null);
        b.setMinWidth(0);
        b.setMinHeight(0);
        b.setPadding((int) (10 * d), (int) (8 * d), (int) (10 * d), (int) (8 * d));
    }

    private TextView sectionTitle(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(getColor(R.color.accent));
        tv.setTextSize(15f);
        tv.setPadding(0, (int) (10 * getResources().getDisplayMetrics().density),
                0, (int) (6 * getResources().getDisplayMetrics().density));
        return tv;
    }
}
