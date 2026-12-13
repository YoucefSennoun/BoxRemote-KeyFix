package com.youcef.boxremote;

import android.accessibilityservice.AccessibilityService;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * Global hardware-key filter. It is intentionally tiny: no polling, no event
 * inspection beyond key events, and only the two configured buttons are
 * consumed. Injected D-pad events themselves are never remapped (loop guard).
 */
public class KeyRemapService extends AccessibilityService {

    private static volatile KeyRemapService instance;
    private static volatile int captureSlot = 0;

    private ExecutorService injector;
    private long lastRepeatAt;
    private int lastRepeatKey;

    static KeyRemapService getInstance() {
        return instance;
    }

    static void requestCapture(int slot) {
        captureSlot = slot;
    }

    static void cancelCapture() {
        captureSlot = 0;
    }

    static boolean isCapturing() {
        return captureSlot != 0;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        if (injector == null) {
            injector = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "boxremote-inject");
                t.setDaemon(true);
                return t;
            });
        }
        try {
            android.accessibilityservice.AccessibilityServiceInfo info = getServiceInfo();
            if (info != null) {
                info.flags |= android.accessibilityservice.AccessibilityServiceInfo
                        .FLAG_REQUEST_FILTER_KEY_EVENTS
                        | android.accessibilityservice.AccessibilityServiceInfo
                        .FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
                setServiceInfo(info);
            }
        } catch (Throwable ignored) {
        }
        Prefs.setAccessibilityConfirmed(this, true);
        UiEvents.fire(UiEvents.REFRESH);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Only key filtering is needed.
    }

    @Override
    public void onInterrupt() {
        // Nothing to interrupt.
    }

    @Override
    public boolean onKeyEvent(KeyEvent event) {
        int keyCode = event.getKeyCode();

        if (captureSlot != 0) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                if (keyCode == KeyEvent.KEYCODE_BACK
                        || keyCode == KeyEvent.KEYCODE_DPAD_UP
                        || keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                    captureSlot = 0;
                    UiEvents.fire(UiEvents.CAPTURE_CANCELLED);
                } else {
                    int slot = captureSlot;
                    captureSlot = 0;
                    Prefs.setMapping(this, slot, keyCode, event.getScanCode());
                    UiEvents.fire(UiEvents.CAPTURED);
                }
            }
            return true;
        }

        // Native D-pad events are the target of the mapping; never consume them.
        if (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
            return false;
        }

        int up = Prefs.getMapUp(this);
        int down = Prefs.getMapDown(this);
        boolean isUp = up != 0 && keyCode == up;
        boolean isDown = down != 0 && keyCode == down;
        if (!isUp && !isDown) {
            return false;
        }

        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            long now = SystemClock.uptimeMillis();
            boolean first = event.getRepeatCount() == 0 || keyCode != lastRepeatKey;
            if (first || now - lastRepeatAt >= 100L) {
                lastRepeatAt = now;
                lastRepeatKey = keyCode;
                final int target = isUp ? KeyEvent.KEYCODE_DPAD_UP : KeyEvent.KEYCODE_DPAD_DOWN;
                try {
                    if (injector != null) {
                        injector.execute(() -> KeyInjector.injectKey(
                                getApplicationContext(), target));
                    }
                } catch (RejectedExecutionException ignored) {
                }
            }
        }
        return true;
    }

    @Override
    public void onDestroy() {
        instance = null;
        captureSlot = 0;
        if (injector != null) {
            injector.shutdownNow();
            injector = null;
        }
        UiEvents.fire(UiEvents.REFRESH);
        super.onDestroy();
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        instance = null;
        UiEvents.fire(UiEvents.REFRESH);
        return super.onUnbind(intent);
    }
}
