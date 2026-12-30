package com.redmi.decibelmeter;

import android.content.Context;
import android.content.SharedPreferences;

/** Persistent user settings; calibration offset is device-specific. */
final class Prefs {
    /** Default: -26 dBFS @ 94 dB SPL, a typical MEMS microphone sensitivity. */
    static final float DEFAULT_OFFSET_DB = 120.0f;
    static final float DEFAULT_ALARM_DB = 85.0f;

    private static final String NAME = "decibel_meter_prefs";
    private final SharedPreferences sp;

    Prefs(Context context) {
        sp = context.getApplicationContext().getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    float getOffset() {
        return sp.getFloat("offset_db", DEFAULT_OFFSET_DB);
    }

    void setOffset(float v) {
        sp.edit().putFloat("offset_db", Math.max(60f, Math.min(160f, v))).apply();
    }

    boolean isAWeighting() {
        return sp.getBoolean("a_weighting", true);
    }

    void setAWeighting(boolean v) {
        sp.edit().putBoolean("a_weighting", v).apply();
    }

    boolean isFastResponse() {
        return sp.getBoolean("fast_response", true);
    }

    void setFastResponse(boolean v) {
        sp.edit().putBoolean("fast_response", v).apply();
    }

    boolean isAlarmEnabled() {
        return sp.getBoolean("alarm_enabled", false);
    }

    void setAlarmEnabled(boolean v) {
        sp.edit().putBoolean("alarm_enabled", v).apply();
    }

    float getAlarmThreshold() {
        return sp.getFloat("alarm_db", DEFAULT_ALARM_DB);
    }

    void setAlarmThreshold(float v) {
        sp.edit().putFloat("alarm_db", Math.max(40f, Math.min(120f, v))).apply();
    }

    boolean isShowDbfs() {
        return sp.getBoolean("show_dbfs", false);
    }

    void setShowDbfs(boolean v) {
        sp.edit().putBoolean("show_dbfs", v).apply();
    }

    boolean isKeepScreenOn() {
        return sp.getBoolean("keep_screen_on", true);
    }

    void setKeepScreenOn(boolean v) {
        sp.edit().putBoolean("keep_screen_on", v).apply();
    }

    /** Recording starts together with measurement by default. */
    boolean isRecordEnabled() {
        return sp.getBoolean("record_enabled", true);
    }

    void setRecordEnabled(boolean v) {
        sp.edit().putBoolean("record_enabled", v).apply();
    }

    /** Separate phone's own speaker playback via AEC by default. */
    boolean isEchoCancelEnabled() {
        return sp.getBoolean("echo_cancel_enabled", true);
    }

    void setEchoCancelEnabled(boolean v) {
        sp.edit().putBoolean("echo_cancel_enabled", v).apply();
    }

    void resetCalibration() {
        sp.edit().putFloat("offset_db", DEFAULT_OFFSET_DB).apply();
    }
}
