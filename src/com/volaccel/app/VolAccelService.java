package com.volaccel.app;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;

public class VolAccelService extends AccessibilityService {
    static final String PREFS = "volaccel";
    static final String KEY_ENABLED = "enabled";

    private static final long INITIAL_DELAY_MS = 320L;
    private static final long MAX_HOLD_MS = 15000L;

    private AudioManager audioManager;
    private Handler handler;
    private int heldKeyCode = KeyEvent.KEYCODE_UNKNOWN;
    private int heldDirection = 0;
    private long holdStartMs = 0L;

    private final Runnable repeatRunnable = new Runnable() {
        @Override
        public void run() {
            if (heldKeyCode == KeyEvent.KEYCODE_UNKNOWN) return;
            long elapsed = SystemClock.uptimeMillis() - holdStartMs;
            if (elapsed > MAX_HOLD_MS) {
                stopHold();
                return;
            }
            int steps;
            long nextDelay;
            if (elapsed < 700L) {
                steps = 1;
                nextDelay = 55L;
            } else if (elapsed < 1150L) {
                steps = 2;
                nextDelay = 45L;
            } else if (elapsed < 1650L) {
                steps = 4;
                nextDelay = 40L;
            } else {
                steps = 6;
                nextDelay = 35L;
            }
            stepVolume(heldDirection, steps);
            handler.postDelayed(this, nextDelay);
        }
    };

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        handler = new Handler(Looper.getMainLooper());
    }

    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        if (code != KeyEvent.KEYCODE_VOLUME_UP && code != KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (heldKeyCode != KeyEvent.KEYCODE_UNKNOWN) stopHold();
            return false;
        }
        if (!getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_ENABLED, true)) {
            stopHold();
            return false;
        }
        if (audioManager == null) {
            audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        }
        int action = event.getAction();
        int dir = (code == KeyEvent.KEYCODE_VOLUME_UP)
                ? AudioManager.ADJUST_RAISE
                : AudioManager.ADJUST_LOWER;

        if (action == KeyEvent.ACTION_DOWN) {
            if (event.getRepeatCount() == 0) {
                if (heldKeyCode != KeyEvent.KEYCODE_UNKNOWN && heldKeyCode != code) {
                    stopHold();
                    return false;
                }
                stopHold();
                heldKeyCode = code;
                heldDirection = dir;
                holdStartMs = SystemClock.uptimeMillis();
                stepVolume(dir, 1);
                handler.postDelayed(repeatRunnable, INITIAL_DELAY_MS);
            }
            return true;
        }
        if (action == KeyEvent.ACTION_UP) {
            if (code == heldKeyCode) {
                stopHold();
                return true;
            }
        }
        return false;
    }

    private void stepVolume(int direction, int count) {
        if (audioManager == null) return;
        for (int i = 0; i < count; i++) {
            int flags = (i == count - 1) ? AudioManager.FLAG_SHOW_UI : 0;
            audioManager.adjustSuggestedStreamVolume(direction, AudioManager.USE_DEFAULT_STREAM_TYPE, flags);
        }
    }

    private void stopHold() {
        heldKeyCode = KeyEvent.KEYCODE_UNKNOWN;
        heldDirection = 0;
        if (handler != null) handler.removeCallbacks(repeatRunnable);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {}

    @Override
    public void onInterrupt() {
        stopHold();
    }

    @Override
    public boolean onUnbind(Intent intent) {
        stopHold();
        return super.onUnbind(intent);
    }
}
