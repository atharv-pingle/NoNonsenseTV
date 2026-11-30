package io.freemytv;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;

import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Ensures the home screen always displays the real, calibrated time.
 * Prevents displaying the TV's un-synchronized firmware build timestamp (1:42 AM, April 12, 2026)
 * while Android connects to network after boot or wake.
 */
public final class TimeSync {
    // Oct 15, 2026: any epoch before this is guaranteed to be the un-synced April 12 1:42 AM build time or 1970
    public static final long MIN_REAL_TIME = 1792000000000L;

    private static volatile long calibratedOffset = 0;
    private static volatile boolean calibrated = false;

    public static long now(Context c) {
        long sys = System.currentTimeMillis();
        if (isReal(c, sys)) {
            saveRealTime(c, sys);
            return sys;
        }
        if (calibrated) {
            return sys + calibratedOffset;
        }
        long saved = getSavedRealTime(c);
        if (saved > sys) {
            return saved;
        }
        return sys;
    }

    public static boolean isReal(Context c, long time) {
        if (time < MIN_REAL_TIME) return false;
        long saved = getSavedRealTime(c);
        if (saved > MIN_REAL_TIME && time < saved - 120_000L) return false;
        return true;
    }

    public static boolean isReady(Context c) {
        return isReal(c, System.currentTimeMillis()) || calibrated;
    }

    public static synchronized void setCalibratedTime(long realTime) {
        long sys = System.currentTimeMillis();
        calibratedOffset = realTime - sys;
        calibrated = true;
    }

    public static synchronized void onSystemTimeChanged(Context c) {
        long sys = System.currentTimeMillis();
        if (isReal(c, sys)) {
            calibratedOffset = 0;
            calibrated = false;
            saveRealTime(c, sys);
        }
    }

    private static long getSavedRealTime(Context c) {
        try {
            return c.getSharedPreferences("time_sync", Context.MODE_PRIVATE).getLong("last_real", MIN_REAL_TIME);
        } catch (Exception e) {
            return MIN_REAL_TIME;
        }
    }

    public static void saveRealTime(Context c, long time) {
        if (time < MIN_REAL_TIME) return;
        try {
            c.getSharedPreferences("time_sync", Context.MODE_PRIVATE)
                    .edit()
                    .putLong("last_real", time)
                    .apply();
        } catch (Exception ignored) {}
    }

    /**
     * Fast network time resolution: fetches the HTTP Date header in ~100-200ms
     * to avoid waiting several seconds for Android's internal NTP service.
     */
    public static void syncNetworkTimeAsync(Context c, Runnable onDone) {
        new Thread(() -> {
            try {
                URL url = new URL("https://www.google.com");
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("HEAD");
                conn.setConnectTimeout(2500);
                conn.setReadTimeout(2500);
                long t0 = SystemClock.elapsedRealtime();
                conn.connect();
                long serverTime = conn.getDate();
                long latency = (SystemClock.elapsedRealtime() - t0) / 2;
                conn.disconnect();
                if (serverTime > MIN_REAL_TIME) {
                    setCalibratedTime(serverTime + latency);
                    saveRealTime(c, serverTime + latency);
                }
            } catch (Exception ignored) {
            }
            if (onDone != null) onDone.run();
        }, "TimeSync").start();
    }
}
