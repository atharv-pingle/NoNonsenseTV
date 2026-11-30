package io.freemytv;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.widget.TextView;

/**
 * The Free My TV home screen (Android's "Home" role in Free My TV mode). It runs in the :home process: if it crashes,
 * the safety net in the main process keeps working. On the 3rd crash within 5 min, the Watchdog gives the home screen
 * back to the TV's original one.
 */
public class HomeActivity extends Activity {
    private HomeView home;
    private int prefsVersion = Prefs.version;   // settings changed while we were away: start over
    private boolean homeReady;
    private Handler bootHandler;
    private BroadcastReceiver bootReceiver;
    private Runnable bootCheck;
    private boolean resumed;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0xFF000000));
        Watchdog.install(this);
        if (Watchdog.crashedTooOften(this)) {
            // Don't try to draw again: only show a notice while the main process restores the original home screen.
            HomeMode.requestRevertHome(this);
            TextView t = new TextView(this);
            t.setText(Ui.tr("Free My TV's home screen ran into a problem.\nGoing back to the TV's original home screen…"));
            t.setTextColor(Color.WHITE);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
            t.setGravity(Gravity.CENTER);
            t.setBackgroundColor(Color.rgb(7, 11, 30));
            setContentView(t);
            return;
        }

        if (TimeSync.isReady(this)) {
            initHome();
        } else {
            // Cold boot or standby wake with un-synchronized clock (1:42 AM April 12 build time).
            // Keep window black until network or NTP sets real time, then load.
            bootHandler = new Handler(Looper.getMainLooper());
            bootReceiver = new BroadcastReceiver() {
                @Override public void onReceive(Context context, Intent intent) {
                    TimeSync.onSystemTimeChanged(HomeActivity.this);
                    if (TimeSync.isReady(HomeActivity.this)) {
                        finishBootWait();
                    }
                }
            };
            IntentFilter filter = new IntentFilter();
            filter.addAction("android.intent.action.TIME_SET");
            filter.addAction(Intent.ACTION_TIME_CHANGED);
            filter.addAction(Intent.ACTION_TIMEZONE_CHANGED);
            registerReceiver(bootReceiver, filter);

            // Fast network time resolution
            TimeSync.syncNetworkTimeAsync(this, () -> {
                if (bootHandler != null) {
                    bootHandler.post(() -> {
                        if (TimeSync.isReady(HomeActivity.this)) finishBootWait();
                    });
                }
            });

            final long startTime = SystemClock.uptimeMillis();
            bootCheck = new Runnable() {
                @Override public void run() {
                    if (homeReady) return;
                    if (TimeSync.isReady(HomeActivity.this) || SystemClock.uptimeMillis() - startTime >= 4000) {
                        finishBootWait();
                    } else if (bootHandler != null) {
                        bootHandler.postDelayed(this, 80);
                    }
                }
            };
            bootHandler.postDelayed(bootCheck, 80);
        }
    }

    private void finishBootWait() {
        if (homeReady) return;
        homeReady = true;
        if (bootReceiver != null) {
            try { unregisterReceiver(bootReceiver); } catch (Exception ignored) {}
            bootReceiver = null;
        }
        if (bootHandler != null && bootCheck != null) {
            bootHandler.removeCallbacks(bootCheck);
        }
        initHome();
    }

    private void initHome() {
        if (home != null || isFinishing()) return;
        Ui.init(this);
        home = new HomeView(this);
        setContentView(home);
        if (resumed) home.resume();
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (prefsVersion != Prefs.version) {
            prefsVersion = Prefs.version;
            HomeData.get(this).settingsChanged();
            recreate();   // a new language or city: draw everything again
            return;
        }
        if (home != null) home.resume();
    }

    @Override protected void onPause() {
        resumed = false;
        if (home != null) home.pause();
        super.onPause();
    }

    /** Home button pressed on the home screen: back to the entry state (focus on the first app, sheet closed). */
    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (home != null) home.reset(true);
    }

    @Override protected void onDestroy() {
        finishBootWait();
        if (home != null) home.destroy();
        super.onDestroy();
    }

    @Override public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_COMPLETE) Recs.get(this).trim();
    }

    private boolean settingsPressed = false;

    private static boolean isSettingsKey(int code) {
        return code == KeyEvent.KEYCODE_SETTINGS
                || code == KeyEvent.KEYCODE_NOTIFICATION // 83 on VU TV remote
                || code == 83
                || code == KeyEvent.KEYCODE_MENU
                || code == 312 /* KEYCODE_QUICK_SETTINGS */
                || code == 257 /* KEYCODE_TV_MEDIA_CONTEXT_MENU */
                || code == 170 /* KEYCODE_TV_DATA_SERVICE / TV_SYS_SETTINGS */
                || code == 165 /* KEYCODE_INFO */
                || code == 259 /* KEYCODE_HELP */;
    }

    private void openSystemSettings() {
        AppLog.w("openSystemSettings triggered");
        try {
            Intent intent = new Intent(android.provider.Settings.ACTION_SETTINGS);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            startActivity(intent);
            return;
        } catch (Exception e) {
            AppLog.w("ACTION_SETTINGS failed: " + e.getMessage());
        }

        try {
            Intent alt = new Intent("com.android.tv.settings.action.SETTINGS");
            alt.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            startActivity(alt);
            return;
        } catch (Exception e) {
            AppLog.w("com.android.tv.settings.action.SETTINGS failed: " + e.getMessage());
        }

        try {
            Intent alt2 = new Intent(Intent.ACTION_MAIN)
                    .setComponent(new android.content.ComponentName("com.android.tv.settings", "com.android.tv.settings.MainSettings"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            startActivity(alt2);
        } catch (Exception e) {
            AppLog.w("MainSettings explicit intent failed: " + e.getMessage());
        }
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        if (isSettingsKey(code)) {
            AppLog.w("HomeActivity.dispatchKeyEvent settings key: " + code + " action: " + event.getAction());
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                settingsPressed = true;
                if (event.getRepeatCount() == 0) openSystemSettings();
            } else if (event.getAction() == KeyEvent.ACTION_UP) {
                if (!settingsPressed) {
                    openSystemSettings();
                }
                settingsPressed = false;
            }
            return true;
        }
        if (RemoteKeys.onKey(this, event)) return true;
        if (home != null && home.onKey(event)) return true;
        return super.dispatchKeyEvent(event);
    }

    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (isSettingsKey(keyCode)) {
            openSystemSettings();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (isSettingsKey(keyCode)) return true;
        return super.onKeyUp(keyCode, event);
    }
}
