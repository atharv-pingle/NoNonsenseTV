package io.freemytv;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;

/**
 * Sees the remote's keys before any app does, so the app buttons work from inside Netflix, Disney and the rest. The
 * system waits for it on every key (up to half a second), so it runs in a process of its own and does next to nothing.
 */
public class RemoteKeyService extends AccessibilityService {
    @Override protected boolean onKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        if (isSettingsKey(code, event.getScanCode())) {
            AppLog.w("RemoteKeyService intercepted settings key: " + code + " action: " + event.getAction());
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                Intent intent = new Intent(Settings.ACTION_SETTINGS);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                try {
                    startActivity(intent);
                } catch (Exception e) {
                    AppLog.w("RemoteKeyService startActivity failed: " + e.getMessage());
                }
            }
            return true;
        }
        return RemoteKeys.onKey(this, event);
    }

    private static boolean isSettingsKey(int code, int scanCode) {
        return code == KeyEvent.KEYCODE_SETTINGS
                || code == KeyEvent.KEYCODE_BUTTON_14 // MediaTek / ONVO gear key
                || scanCode == 384 // raw Linux KEY_TAPE gear scancode
                || code == KeyEvent.KEYCODE_NOTIFICATION // 83 on VU TV remote
                || code == 83
                || code == 312 /* KEYCODE_QUICK_SETTINGS */
                || code == 257 /* KEYCODE_TV_MEDIA_CONTEXT_MENU */
                || code == 170 /* KEYCODE_TV_SYS_SETTINGS */
                || code == 165 /* KEYCODE_INFO */
                || code == 259 /* KEYCODE_HELP */;
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {}

    @Override public void onInterrupt() {}
}
