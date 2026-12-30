package com.redmi.decibelmeter;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

/**
 * Foreground microphone service for HyperOS 4 / Android 14+.
 * startForeground() MUST precede AudioRecord.startRecording().
 */
public class MeterService extends Service {
    private static final String CHANNEL_ID = "decibel_meter_live";
    private static final int NOTIFICATION_ID = 20261223;

    public static final String ACTION_START = "com.redmi.decibelmeter.START";
    public static final String ACTION_STOP = "com.redmi.decibelmeter.STOP";

    private static volatile MeterService activeInstance;
    private static volatile int pendingResultCode;
    private static volatile Intent pendingProjectionData;

    /** Store the consent result; getMediaProjection() is called only after startForeground(). */
    static void setPendingProjectionRequest(int resultCode, Intent data) {
        pendingResultCode = resultCode;
        pendingProjectionData = data;
    }

    private final IBinder binder = new LocalBinder();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private AudioMeterEngine engine;
    private volatile AudioMeterEngine.Listener uiListener;
    private volatile String pendingError;
    private volatile boolean foregroundActive;
    private long lastNotificationMs;
    private double lastDb = Double.NaN;

    private final Runnable captureStarter = this::launchCapture;

    class LocalBinder extends Binder {
        MeterService getService() {
            return MeterService.this;
        }
    }

    static boolean isActive() {
        return activeInstance != null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        Log.w("DecibelMeter", "MeterService.onCreate");
        activeInstance = this;
        engine = new AudioMeterEngine(this);
        engine.setListener(new AudioMeterEngine.Listener() {
            @Override
            public void onSample(final AudioMeterEngine.Snapshot s) {
                lastDb = s.db;
                long now = SystemClock.elapsedRealtime();
                if (foregroundActive && now - lastNotificationMs >= 1000L) {
                    lastNotificationMs = now;
                    updateNotification();
                }
                AudioMeterEngine.Listener l = uiListener;
                if (l != null) mainHandler.post(() -> l.onSample(s));
            }

            @Override
            public void onError(final String msg) {
                // Keep the foreground service alive ONLY while actually capturing.
                if (!"CANCELLED".equals(msg)) {
                    stopMeasurement();
                    stopSelf();
                }
                reportError(msg);
            }

            @Override
            public void onRecordingError(final String msg) {
                AudioMeterEngine.Listener l = uiListener;
                if (l != null) mainHandler.post(() -> l.onRecordingError(msg));
            }
        });
    }

    private void reportError(final String code) {
        AudioMeterEngine.Listener l = uiListener;
        if (l == null) {
            pendingError = code;
            return;
        }
        pendingError = null;
        mainHandler.post(() -> l.onError(code));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? "" : intent.getAction();
        Log.w("DecibelMeter", "onStartCommand action=" + action + " startId=" + startId);
        if (ACTION_STOP.equals(action)) {
            stopMeasurement();
            stopSelf();
            return START_NOT_STICKY;
        }
        startMeasurement();
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onDestroy() {
        stopMeasurement();
        uiListener = null;
        activeInstance = null;
        super.onDestroy();
    }

    AudioMeterEngine getEngine() {
        return engine;
    }

    void setUiListener(AudioMeterEngine.Listener l) {
        uiListener = l;
        if (l != null && pendingError != null) {
            final String err = pendingError;
            pendingError = null;
            mainHandler.post(() -> l.onError(err));
        }
    }

    boolean isMeasuring() {
        return engine.isRunning() || engine.isStartPending();
    }

    void startMeasurement() {
        Log.w("DecibelMeter", "startMeasurement fg=" + foregroundActive
                + " running=" + engine.isRunning() + " pending=" + engine.isStartPending());
        // Guard against re-entrant onStartCommand while startForeground or the
        // 250 ms capture delay is in flight.
        if (foregroundActive || engine.isRunning() || engine.isStartPending()) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            reportError("NO_PERMISSION");
            stopSelf();
            return;
        }
        try {
            createChannel();
            Notification n = buildNotification();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, n,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                                | ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } else {
                startForeground(NOTIFICATION_ID, n);
            }
            foregroundActive = true;
            Log.w("DecibelMeter", "startForeground OK");
        } catch (RuntimeException e) {
            Log.w("DecibelMeter", "startForeground FAILED: " + e);
            foregroundActive = false;
            String code = "FOREGROUND_FAILED::"
                    + e.getClass().getSimpleName() + ": " + e.getMessage();
            reportError(code);
            stopSelf();
            return;
        }

        // HyperOS audio policy needs a short moment to register this service as
        // an active microphone foreground service before AudioRecord opens.
        mainHandler.removeCallbacks(captureStarter);
        mainHandler.postDelayed(captureStarter, 250L);
    }

    private void launchCapture() {
        if (!foregroundActive || engine.isRunning() || engine.isStartPending()) return;
        new Thread(() -> {
            try {
                engine.applyPreferences();
                int rc = pendingResultCode;
                Intent data = pendingProjectionData;
                pendingResultCode = 0;
                pendingProjectionData = null;
                if (rc != 0 && data != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    MediaProjectionManager mpm =
                            (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
                    if (mpm != null) {
                        MediaProjection projection = mpm.getMediaProjection(rc, data);
                        engine.setPlaybackProjection(projection);
                    }
                }
                engine.start();
            } catch (AudioMeterEngine.AudioInitException e) {
                if (!"CANCELLED".equals(e.reason)) {
                    reportError(e.errorCode());
                }
            }
        }, "decibel-start").start();
    }

    void stopMeasurement() {
        mainHandler.removeCallbacks(captureStarter);
        foregroundActive = false;
        engine.stop();
        stopForeground(true);
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, getString(R.string.channel_notification),
                NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("保持麦克风采集不被系统后台策略中断");
        ch.setShowBadge(false);
        ch.enableVibration(false);
        ch.setSound(null, null);
        nm.createNotificationChannel(ch);
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, flags);

        String text;
        if (Double.isNaN(lastDb)) {
            text = getString(R.string.notification_waiting);
        } else {
            text = String.format(java.util.Locale.CHINA, "%.1f dB %s · %s",
                    lastDb, engine.getWeightingLabel(), engine.getSourceLabel());
        }

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        return b.setContentTitle(getString(R.string.notification_title))
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_stat_mic)
                .setContentIntent(pi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .build();
    }

    private void updateNotification() {
        if (!foregroundActive || !engine.isRunning()) return;
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIFICATION_ID, buildNotification());
    }
}
