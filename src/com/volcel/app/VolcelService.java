package com.volcel.app;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;

import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

public class VolcelService extends AccessibilityService {
    private static final String TAG = "Volcel";
    static final String PREFS = "volcel";
    static final String KEY_ENABLED = "enabled";

    // Winning curve: FrameLock-33ms-Gear6 (stall 12/5)
    private static final long INITIAL_DELAY_MS = 210L;
    private static final long TICK_MS = 33L; // ~30.3 Hz (2f@60Hz, 3f@90Hz SM-A155M, 4f@120Hz)
    private static final int[] DELTAS = {
        1, 0, 1, 0,
        1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
        2, 2,
        3, 3, 3,
        4, 4, 4, 4, 4, 4,
        5, 5, 5
    };
    private static final int CRUISE_DELTA = 6; // 181.8 steps/s; x14 -> exact 150 / 0
    private static final long FALLBACK_TICK_MS = 50L; // Path B: 20 Hz, strictly 1 IPC/tick
    private static final long MIN_TICK_GAP_MS = 4L;
    private static final long MAX_HOLD_MS = 15000L;

    private static final int FINE_MIN = 0;
    private static final int FINE_MAX = 150;
    private static final int SAFE_MEDIA_CHECK_THRESHOLD = 85;
    private static final int STALL_CHECK_INTERVAL_IPCS = 12;
    private static final int STALL_CHECK_INTERVAL_HIGH_IPCS = 5;

    private static final Object TAP_TOKEN = new Object();
    private static final Object HOLD_TOKEN = new Object();

    private final Object stateLock = new Object();
    private final AtomicInteger holdGen = new AtomicInteger(0);
    private final AtomicInteger cancelGen = new AtomicInteger(0);

    private AudioManager audioManager;
    private PowerManager powerManager;
    private SharedPreferences prefs;
    private volatile boolean enabled = true;

    private HandlerThread workerThread;
    private volatile Handler workerHandler;
    private volatile boolean destroyed = false;

    private volatile Method semGetFineVolumeMethod;
    private volatile Method semSetFineVolumeMethod;

    private int heldKeyCode = KeyEvent.KEYCODE_UNKNOWN;

    private final SharedPreferences.OnSharedPreferenceChangeListener prefListener =
            (sharedPrefs, key) -> {
                if (KEY_ENABLED.equals(key)) {
                    boolean next = sharedPrefs.getBoolean(KEY_ENABLED, true);
                    enabled = next;
                    if (!next) {
                        stopHold(true);
                    }
                }
            };

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        powerManager = (PowerManager) getSystemService(Context.POWER_SERVICE);

        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        enabled = prefs.getBoolean(KEY_ENABLED, true);
        prefs.unregisterOnSharedPreferenceChangeListener(prefListener);
        prefs.registerOnSharedPreferenceChangeListener(prefListener);

        resolveSamsungFineVolumeMethods();
        Log.d(TAG, "onServiceConnected fineApiReady="
                + (semGetFineVolumeMethod != null && semSetFineVolumeMethod != null));

        synchronized (stateLock) {
            destroyed = false;
            ensureWorkerLocked();
        }
    }

    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        int action = event.getAction();
        boolean canceled = event.isCanceled()
                || (event.getFlags() & KeyEvent.FLAG_CANCELED) != 0;

        if (code != KeyEvent.KEYCODE_VOLUME_UP && code != KeyEvent.KEYCODE_VOLUME_DOWN) {
            stopHoldIfActive(true);
            return false;
        }

        if (!enabled) {
            stopHoldIfActive(true);
            return false;
        }

        if (canceled || action == KeyEvent.ACTION_UP) {
            synchronized (stateLock) {
                boolean wasHeld = (code == heldKeyCode);
                if (canceled) {
                    stopHoldLocked(true);
                } else if (wasHeld) {
                    stopHoldLocked(false);
                }
                return wasHeld;
            }
        }

        if (!isScreenInteractive()) {
            stopHoldIfActive(true);
            return false;
        }

        if (action == KeyEvent.ACTION_DOWN) {
            if (event.getRepeatCount() == 0) {
                int dir = (code == KeyEvent.KEYCODE_VOLUME_UP)
                        ? AudioManager.ADJUST_RAISE
                        : AudioManager.ADJUST_LOWER;
                synchronized (stateLock) {
                    if (heldKeyCode != KeyEvent.KEYCODE_UNKNOWN && heldKeyCode != code) {
                        stopHoldLocked(true);
                        return false;
                    }
                    stopHoldLocked(false);
                    Handler wh = ensureWorkerLocked();
                    if (wh == null) {
                        return false;
                    }
                    heldKeyCode = code;
                    int gen = holdGen.get();
                    int tapCancelGen = cancelGen.get();
                    long holdStartMs = SystemClock.uptimeMillis();
                    wh.postAtTime(() -> handleInitialTap(gen, tapCancelGen, dir, holdStartMs),
                            TAP_TOKEN, holdStartMs);
                }
                return true;
            }
            synchronized (stateLock) {
                return code == heldKeyCode;
            }
        }

        return false;
    }

    private void handleInitialTap(int gen, int tapCancelGen, int dir, long holdStartMs) {
        if (destroyed || tapCancelGen != cancelGen.get()) return;

        AudioManager am = getAudioManager();
        if (am == null || !isScreenInteractive()) {
            stopHoldForGen(gen);
            return;
        }

        // If user already released a fast tap before worker ran, execute only the 1-step tap.
        if (gen != holdGen.get()) {
            am.adjustSuggestedStreamVolume(
                    dir, AudioManager.USE_DEFAULT_STREAM_TYPE, AudioManager.FLAG_SHOW_UI);
            return;
        }

        boolean eligibleBefore = canUseFineVolume(am);
        int fineBefore = eligibleBefore ? tryGetFineVolume(am) : -1;
        boolean fineAtBoundary = (fineBefore == FINE_MIN && dir < 0)
                || (fineBefore == FINE_MAX && dir > 0);
        int ringBefore = (fineBefore >= 0 && fineAtBoundary)
                ? safeGetStreamVolume(am, AudioManager.STREAM_RING)
                : -1;

        if (destroyed || tapCancelGen != cancelGen.get()) return;
        am.adjustSuggestedStreamVolume(
                dir, AudioManager.USE_DEFAULT_STREAM_TYPE, AudioManager.FLAG_SHOW_UI);

        if (gen != holdGen.get()) return;
        if (!isScreenInteractive()) {
            stopHoldForGen(gen);
            return;
        }

        long firstTickUptime = Math.max(
                SystemClock.uptimeMillis() + MIN_TICK_GAP_MS,
                holdStartMs + INITIAL_DELAY_MS);

        scheduleTaskAt(gen, new FirstHoldCheckTask(
                gen, dir, holdStartMs, fineBefore, fineAtBoundary, ringBefore, firstTickUptime),
                firstTickUptime);
    }

    private final class FirstHoldCheckTask implements Runnable {
        private final int gen;
        private final int dir;
        private final long holdStartMs;
        private final int fineBefore;
        private final boolean fineAtBoundary;
        private final int ringBefore;
        private final long scheduledUptime;

        FirstHoldCheckTask(int gen, int dir, long holdStartMs, int fineBefore,
                boolean fineAtBoundary, int ringBefore, long scheduledUptime) {
            this.gen = gen;
            this.dir = dir;
            this.holdStartMs = holdStartMs;
            this.fineBefore = fineBefore;
            this.fineAtBoundary = fineAtBoundary;
            this.ringBefore = ringBefore;
            this.scheduledUptime = scheduledUptime;
        }

        @Override
        public void run() {
            if (gen != holdGen.get()) return;

            long now = SystemClock.uptimeMillis();
            if (now - holdStartMs > MAX_HOLD_MS || !isScreenInteractive()) {
                stopHoldForGen(gen);
                return;
            }

            AudioManager am = getAudioManager();
            if (am == null) {
                stopHoldForGen(gen);
                return;
            }

            // Checked at t = INITIAL_DELAY_MS so MediaSessionService's async dispatch (3-37 ms) has committed.
            int fineAfter = -1;
            if (fineBefore >= 0 && canUseFineVolume(am)) {
                fineAfter = tryGetFineVolume(am);
                if (gen != holdGen.get()) return;

                boolean movedInDir = fineAfter >= 0
                        && ((dir > 0 && fineAfter > fineBefore) || (dir < 0 && fineAfter < fineBefore));
                if (movedInDir) {
                    if ((fineAfter == FINE_MIN && dir < 0) || (fineAfter == FINE_MAX && dir > 0)) {
                        Log.d(TAG, "hold=stop reason=endpoint fine=" + fineAfter);
                        stopHoldForGen(gen);
                        return;
                    }
                    Log.d(TAG, "hold=A fineBefore=" + fineBefore + " fineAfter=" + fineAfter + " dir=" + dir);
                    new PathAHoldTask(gen, dir, holdStartMs, fineAfter, scheduledUptime).run();
                    return;
                }

                if (fineAfter == fineBefore && fineAtBoundary) {
                    int ringAfter = safeGetStreamVolume(am, AudioManager.STREAM_RING);
                    if (gen != holdGen.get()) return;
                    if (ringBefore >= 0 && ringAfter == ringBefore) {
                        Log.d(TAG, "hold=stop reason=boundary fine=" + fineAfter);
                        stopHoldForGen(gen);
                        return;
                    }
                }
            }

            if (gen != holdGen.get()) return;
            Log.d(TAG, "hold=B fineBefore=" + fineBefore + " fineAfter=" + fineAfter + " dir=" + dir);
            int activeStream = getDeterminableActiveStream(am);
            if (activeStream >= 0 && isStreamAtEndpoint(am, activeStream, dir)) {
                Log.d(TAG, "hold=stop reason=stream_endpoint stream=" + activeStream);
                stopHoldForGen(gen);
                return;
            }
            new PathBHoldTask(gen, dir, holdStartMs, scheduledUptime).run();
        }
    }

    private final class PathAHoldTask implements Runnable {
        private final int gen;
        private final int dir;
        private final long holdStartMs;
        private int currentFine;
        private int lastVerifiedFine;
        private int tickIdx;
        private int sentIpcs;
        private int stallChecks;
        private long scheduledUptime;

        PathAHoldTask(int gen, int dir, long holdStartMs, int startFine, long firstTickUptime) {
            this.gen = gen;
            this.dir = dir;
            this.holdStartMs = holdStartMs;
            this.currentFine = startFine;
            this.lastVerifiedFine = startFine;
            this.scheduledUptime = firstTickUptime;
        }

        @Override
        public void run() {
            if (gen != holdGen.get()) return;

            long now = SystemClock.uptimeMillis();
            if (now - holdStartMs > MAX_HOLD_MS || !isScreenInteractive()) {
                stopHoldForGen(gen);
                return;
            }

            AudioManager am = getAudioManager();
            if (am == null) {
                stopHoldForGen(gen);
                return;
            }

            int delta = (tickIdx < DELTAS.length) ? DELTAS[tickIdx] : CRUISE_DELTA;
            tickIdx++;

            if (delta > 0) {
                int targetFine = clamp(currentFine + dir * delta, FINE_MIN, FINE_MAX);
                if (targetFine == currentFine) {
                    stopHoldForGen(gen);
                    return;
                }

                if (gen != holdGen.get()) return;
                if (!trySetFineVolume(am, targetFine)) {
                    if (gen != holdGen.get()) return;
                    long fallbackUptime = Math.max(
                            SystemClock.uptimeMillis() + MIN_TICK_GAP_MS,
                            scheduledUptime + FALLBACK_TICK_MS);
                    scheduleTaskAt(gen, new PathBHoldTask(gen, dir, holdStartMs, fallbackUptime), fallbackUptime);
                    return;
                }

                sentIpcs++;
                currentFine = targetFine;

                if ((targetFine == FINE_MIN && dir < 0) || (targetFine == FINE_MAX && dir > 0)) {
                    stopHoldForGen(gen);
                    return;
                }

                if (gen != holdGen.get()) return;
                boolean checkHigh = (dir > 0 && targetFine > SAFE_MEDIA_CHECK_THRESHOLD
                        && sentIpcs % STALL_CHECK_INTERVAL_HIGH_IPCS == 0);
                boolean checkPeriodic = (sentIpcs % STALL_CHECK_INTERVAL_IPCS == 0);
                if (stallChecks > 0 || checkHigh || checkPeriodic) {
                    int actual = tryGetFineVolume(am);
                    if (actual >= 0) {
                        boolean advanced = (dir > 0 && actual > lastVerifiedFine)
                                || (dir < 0 && actual < lastVerifiedFine);
                        currentFine = actual;
                        if (advanced) {
                            lastVerifiedFine = actual;
                            stallChecks = 0;
                        } else {
                            stallChecks++;
                            if (stallChecks >= 2) {
                                stopHoldForGen(gen);
                                return;
                            }
                        }
                    }
                }
            }

            if (gen != holdGen.get()) return;
            scheduledUptime = Math.max(
                    SystemClock.uptimeMillis() + MIN_TICK_GAP_MS,
                    scheduledUptime + TICK_MS);
            scheduleTaskAt(gen, this, scheduledUptime);
        }
    }

    private final class PathBHoldTask implements Runnable {
        private final int gen;
        private final int dir;
        private final long holdStartMs;
        private long scheduledUptime;

        PathBHoldTask(int gen, int dir, long holdStartMs, long firstTickUptime) {
            this.gen = gen;
            this.dir = dir;
            this.holdStartMs = holdStartMs;
            this.scheduledUptime = firstTickUptime;
        }

        @Override
        public void run() {
            if (gen != holdGen.get()) return;

            long now = SystemClock.uptimeMillis();
            if (now - holdStartMs > MAX_HOLD_MS || !isScreenInteractive()) {
                stopHoldForGen(gen);
                return;
            }

            AudioManager am = getAudioManager();
            if (am == null) {
                stopHoldForGen(gen);
                return;
            }

            int activeStream = getDeterminableActiveStream(am);
            if (activeStream >= 0 && isStreamAtEndpoint(am, activeStream, dir)) {
                stopHoldForGen(gen);
                return;
            }

            if (gen != holdGen.get()) return;
            am.adjustSuggestedStreamVolume(
                    dir, AudioManager.USE_DEFAULT_STREAM_TYPE, AudioManager.FLAG_SHOW_UI);

            if (gen != holdGen.get()) return;
            scheduledUptime = Math.max(
                    SystemClock.uptimeMillis() + MIN_TICK_GAP_MS,
                    scheduledUptime + FALLBACK_TICK_MS);
            scheduleTaskAt(gen, this, scheduledUptime);
        }
    }

    private void resolveSamsungFineVolumeMethods() {
        try {
            Method get = AudioManager.class.getMethod("semGetFineVolume", int.class);
            Method set = AudioManager.class.getMethod("semSetFineVolume", int.class, int.class, int.class);
            semGetFineVolumeMethod = get;
            semSetFineVolumeMethod = set;
        } catch (NoSuchMethodException | RuntimeException e) {
            Log.w(TAG, "resolveSamsungFineVolumeMethods failed: " + e);
            semGetFineVolumeMethod = null;
            semSetFineVolumeMethod = null;
        }
    }

    private boolean canUseFineVolume(AudioManager am) {
        if (semGetFineVolumeMethod == null || semSetFineVolumeMethod == null) return false;
        if (!isScreenInteractive()) return false;
        try {
            if (am.getMode() != AudioManager.MODE_NORMAL) return false;
            if (am.isVolumeFixed()) return false;
            return !hasPriorityNonMediaPlayback(am);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private boolean hasPriorityNonMediaPlayback(AudioManager am) {
        List<AudioPlaybackConfiguration> configs = am.getActivePlaybackConfigurations();
        if (configs == null) return false;
        for (AudioPlaybackConfiguration cfg : configs) {
            AudioAttributes attrs = cfg.getAudioAttributes();
            if (attrs == null) continue;
            int usage = attrs.getUsage();
            if (usage == AudioAttributes.USAGE_ALARM
                    || usage == AudioAttributes.USAGE_NOTIFICATION_RINGTONE) {
                return true;
            }
        }
        return false;
    }

    private int tryGetFineVolume(AudioManager am) {
        Method m = semGetFineVolumeMethod;
        if (m == null) return -1;
        try {
            Object res = m.invoke(am, AudioManager.STREAM_MUSIC);
            if (res instanceof Integer) {
                int v = (Integer) res;
                return (v >= FINE_MIN && v <= FINE_MAX) ? v : -1;
            }
        } catch (ReflectiveOperationException | SecurityException e) {
            Log.w(TAG, "tryGetFineVolume failed: " + e);
            semGetFineVolumeMethod = null;
            semSetFineVolumeMethod = null;
        } catch (RuntimeException e) {
            Log.w(TAG, "tryGetFineVolume runtime error: " + e);
        }
        return -1;
    }

    private boolean trySetFineVolume(AudioManager am, int targetFine) {
        Method m = semSetFineVolumeMethod;
        if (m == null) return false;
        try {
            m.invoke(am, AudioManager.STREAM_MUSIC, targetFine, AudioManager.FLAG_SHOW_UI);
            return true;
        } catch (ReflectiveOperationException | SecurityException e) {
            Log.w(TAG, "trySetFineVolume failed: " + e);
            semGetFineVolumeMethod = null;
            semSetFineVolumeMethod = null;
            return false;
        } catch (RuntimeException e) {
            Log.w(TAG, "trySetFineVolume runtime error: " + e);
            return false;
        }
    }

    private int safeGetStreamVolume(AudioManager am, int stream) {
        try {
            return am.getStreamVolume(stream);
        } catch (RuntimeException e) {
            return -1;
        }
    }

    private int getDeterminableActiveStream(AudioManager am) {
        try {
            int mode = am.getMode();
            if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION) {
                return AudioManager.STREAM_VOICE_CALL;
            }
            if (mode == AudioManager.MODE_RINGTONE) {
                return AudioManager.STREAM_RING;
            }
        } catch (RuntimeException ignored) {
        }
        return -1;
    }

    private boolean isStreamAtEndpoint(AudioManager am, int stream, int dir) {
        try {
            int vol = am.getStreamVolume(stream);
            if (dir < 0) return vol <= am.getStreamMinVolume(stream);
            if (dir > 0) return vol >= am.getStreamMaxVolume(stream);
        } catch (RuntimeException ignored) {
        }
        return false;
    }

    private AudioManager getAudioManager() {
        AudioManager am = audioManager;
        if (am == null) {
            am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            audioManager = am;
        }
        return am;
    }

    private boolean isScreenInteractive() {
        PowerManager pm = powerManager;
        if (pm == null) {
            pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            powerManager = pm;
        }
        if (pm == null) return false;
        try {
            return pm.isInteractive();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private Handler ensureWorkerLocked() {
        if (destroyed) return null;
        if (workerHandler == null) {
            workerThread = new HandlerThread("VolcelWorker", Process.THREAD_PRIORITY_MORE_FAVORABLE);
            workerThread.start();
            workerHandler = new Handler(workerThread.getLooper());
        }
        return workerHandler;
    }

    private void scheduleTaskAt(int gen, Runnable task, long uptimeMillis) {
        synchronized (stateLock) {
            if (gen != holdGen.get()) return;
            Handler wh = workerHandler;
            if (wh == null) return;
            wh.postAtTime(task, HOLD_TOKEN, uptimeMillis);
        }
    }

    private void stopHoldIfActive(boolean cancelPendingTap) {
        synchronized (stateLock) {
            if (heldKeyCode != KeyEvent.KEYCODE_UNKNOWN) {
                stopHoldLocked(cancelPendingTap);
            }
        }
    }

    private void stopHold(boolean cancelPendingTap) {
        synchronized (stateLock) {
            stopHoldLocked(cancelPendingTap);
        }
    }

    private void stopHoldForGen(int gen) {
        synchronized (stateLock) {
            if (holdGen.get() == gen) {
                stopHoldLocked(false);
            }
        }
    }

    private void stopHoldLocked(boolean cancelPendingTap) {
        heldKeyCode = KeyEvent.KEYCODE_UNKNOWN;
        holdGen.incrementAndGet();
        if (cancelPendingTap) {
            cancelGen.incrementAndGet();
        }
        Handler wh = workerHandler;
        if (wh != null) {
            wh.removeCallbacksAndMessages(cancelPendingTap ? null : HOLD_TOKEN);
        }
    }

    private void cleanupWorkerAndPrefs() {
        if (prefs != null) {
            prefs.unregisterOnSharedPreferenceChangeListener(prefListener);
        }
        HandlerThread thread;
        synchronized (stateLock) {
            destroyed = true;
            stopHoldLocked(true);
            thread = workerThread;
            workerThread = null;
            workerHandler = null;
        }
        if (thread != null) {
            thread.quitSafely();
        }
    }

    private static int clamp(int value, int min, int max) {
        if (value < min) return min;
        if (value > max) return max;
        return value;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {}

    @Override
    public void onInterrupt() {
        stopHold(true);
    }

    @Override
    public boolean onUnbind(Intent intent) {
        cleanupWorkerAndPrefs();
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        cleanupWorkerAndPrefs();
        super.onDestroy();
    }
}
