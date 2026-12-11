package com.youcef.boxremote;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;

import java.io.IOException;

/**
 * One injection engine used by both the accessibility remapper and the web
 * remote. Auto mode is a strict root -> local ADB -> accessibility chain.
 */
final class KeyInjector {

    static final class Result {
        final boolean ok;
        final String method;
        final String detail;

        private Result(boolean ok, String method, String detail) {
            this.ok = ok;
            this.method = method;
            this.detail = detail;
        }

        static Result ok(String method) {
            return new Result(true, method, "");
        }

        static Result fail(String method, String detail) {
            return new Result(false, method, detail);
        }
    }

    private KeyInjector() {
    }

    static Result injectKey(Context context, int keyCode) {
        int mode = Prefs.getMode(context);
        switch (mode) {
            case Prefs.MODE_ROOT:
                return viaRoot(keyCode);
            case Prefs.MODE_ADB:
                return viaAdb(context, keyCode);
            case Prefs.MODE_ACCESSIBILITY:
                return viaAccessibility(context, keyCode);
            default:
                return autoKey(context, keyCode);
        }
    }

    static Result injectText(Context context, String text) {
        if (text == null || text.trim().isEmpty()) {
            return Result.fail("input", "Nothing to type");
        }
        int mode = Prefs.getMode(context);
        switch (mode) {
            case Prefs.MODE_ROOT:
                return textViaRoot(text);
            case Prefs.MODE_ADB:
                return textViaAdb(context, text);
            case Prefs.MODE_ACCESSIBILITY:
                return textViaAccessibility(text);
            default:
                return autoText(context, text);
        }
    }

    private static Result autoKey(Context context, int keyCode) {
        Result root = viaRootIfAvailable(keyCode);
        if (root.ok) {
            return root;
        }
        Result adb = viaAdbIfConnected(context, keyCode);
        if (adb.ok) {
            return adb;
        }
        Result access = viaAccessibility(context, keyCode);
        if (access.ok) {
            return access;
        }
        return Result.fail("auto", "root: " + root.detail + "  - adb: " + adb.detail
                + "  - accessibility: " + access.detail);
    }

    private static Result viaRootIfAvailable(int keyCode) {
        if (!RootShell.get().isAvailable()) {
            return Result.fail("root", "su not available");
        }
        return rootKey(keyCode);
    }

    private static Result viaRoot(int keyCode) {
        if (!RootShell.get().isAvailable()) {
            RootShell.get().reset();
            if (!RootShell.get().isAvailable()) {
                return Result.fail("root", "su not available. Root the box or switch to Auto/ADB.");
            }
        }
        return rootKey(keyCode);
    }

    private static Result rootKey(int keyCode) {
        boolean sent = RootShell.get().exec("input keyevent " + keyCode);
        return sent ? Result.ok("root")
                : Result.fail("root", "su shell is not responding");
    }

    private static Result viaAdbIfConnected(Context context, int keyCode) {
        if (!AdbClient.get().isConnected()) {
            return Result.fail("adb", "not connected (run Test local ADB)");
        }
        return viaAdb(context, keyCode);
    }

    private static Result viaAdb(Context context, int keyCode) {
        try {
            String output = AdbClient.get().shell(context, "input keyevent " + keyCode);
            if (output.toLowerCase().contains("error")
                    || output.toLowerCase().contains("exception")) {
                return Result.fail("adb", output);
            }
            return Result.ok("adb");
        } catch (IOException e) {
            return Result.fail("adb", e.getMessage() == null ? "ADB failed" : e.getMessage());
        }
    }

    private static Result textViaRoot(String text) {
        if (!RootShell.get().isAvailable()) {
            return Result.fail("root", "su not available");
        }
        boolean sent = RootShell.get().exec(inputTextCommand(text));
        return sent ? Result.ok("root") : Result.fail("root", "su shell is not responding");
    }

    private static Result textViaAdb(Context context, String text) {
        try {
            String output = AdbClient.get().shell(context, inputTextCommand(text));
            if (output.toLowerCase().contains("error")
                    || output.toLowerCase().contains("exception")) {
                return Result.fail("adb", output);
            }
            return Result.ok("adb");
        } catch (IOException e) {
            return Result.fail("adb", e.getMessage() == null ? "ADB failed" : e.getMessage());
        }
    }

    private static Result autoText(Context context, String text) {
        Result root = textViaRoot(text);
        if (root.ok) {
            return root;
        }
        Result adb = AdbClient.get().isConnected()
                ? textViaAdb(context, text)
                : Result.fail("adb", "not connected (run Test local ADB)");
        if (adb.ok) {
            return adb;
        }
        Result access = textViaAccessibility(text);
        if (access.ok) {
            return access;
        }
        return Result.fail("auto", "root: " + root.detail + "  - adb: " + adb.detail
                + "  - accessibility: " + access.detail);
    }

    private static String inputTextCommand(String text) {
        String escaped = text.replace("\r", " ")
                .replace("\n", " ")
                .replace(" ", "%s")
                .replace("'", "'\\''");
        return "input text '" + escaped + "'";
    }

    // ---------------------------------------------------------------- accessibility

    private static Result viaAccessibility(Context context, int keyCode) {
        KeyRemapService service = KeyRemapService.getInstance();
        if (service == null) {
            return Result.fail("accessibility", "Accessibility service is not enabled");
        }

        if (keyCode == 24 || keyCode == 25 || keyCode == 164) {
            return viaAudio(context, keyCode);
        }

        if (Build.VERSION.SDK_INT >= 31) {
            int global = globalActionFor(keyCode);
            if (global != 0) {
                try {
                    if (service.performGlobalAction(global)) {
                        return Result.ok("accessibility");
                    }
                } catch (Throwable ignored) {
                }
            }
        }

        switch (keyCode) {
            case 3:
            case 4:
                return globalAction(service, keyCode == 3
                        ? AccessibilityService.GLOBAL_ACTION_HOME
                        : AccessibilityService.GLOBAL_ACTION_BACK);
            case 23:
                return clickFocused(service);
            case 19:
            case 20:
            case 21:
            case 22:
                return focusMove(service, keyCode);
            default:
                return Result.fail("accessibility",
                        "Key " + keyCode + " needs root or local ADB in this mode");
        }
    }

    private static Result globalAction(KeyRemapService service, int action) {
        try {
            return service.performGlobalAction(action)
                    ? Result.ok("accessibility")
                    : Result.fail("accessibility", "The foreground app refused the global action");
        } catch (Throwable t) {
            return Result.fail("accessibility", "Global action failed");
        }
    }

    private static int globalActionFor(int keyCode) {
        switch (keyCode) {
            case 19:
                return AccessibilityService.GLOBAL_ACTION_DPAD_UP;
            case 20:
                return AccessibilityService.GLOBAL_ACTION_DPAD_DOWN;
            case 21:
                return AccessibilityService.GLOBAL_ACTION_DPAD_LEFT;
            case 22:
                return AccessibilityService.GLOBAL_ACTION_DPAD_RIGHT;
            case 23:
                return AccessibilityService.GLOBAL_ACTION_DPAD_CENTER;
            default:
                return 0;
        }
    }

    private static Result focusMove(KeyRemapService service, int keyCode) {
        int direction;
        switch (keyCode) {
            case 19:
                direction = View.FOCUS_UP;
                break;
            case 20:
                direction = View.FOCUS_DOWN;
                break;
            case 21:
                direction = View.FOCUS_LEFT;
                break;
            default:
                direction = View.FOCUS_RIGHT;
                break;
        }
        AccessibilityNodeInfo root = null;
        AccessibilityNodeInfo focused = null;
        AccessibilityNodeInfo target = null;
        try {
            root = service.getRootInActiveWindow();
            if (root == null) {
                return Result.fail("accessibility", "No active window to navigate");
            }
            focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (focused == null) {
                focused = root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY);
            }
            if (focused != null) {
                target = focused.focusSearch(direction);
            }
            if (target == null) {
                target = root.focusSearch(direction);
            }
            if (target == null) {
                return Result.fail("accessibility", "No focusable item in that direction");
            }
            boolean moved = target.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
            if (!moved) {
                moved = target.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS);
            }
            return moved ? Result.ok("accessibility")
                    : Result.fail("accessibility", "The app did not accept focus");
        } catch (Throwable t) {
            return Result.fail("accessibility", "Focus navigation failed");
        } finally {
            if (target != null) {
                target.recycle();
            }
            if (focused != null) {
                focused.recycle();
            }
            if (root != null) {
                root.recycle();
            }
        }
    }

    private static Result clickFocused(KeyRemapService service) {
        AccessibilityNodeInfo root = null;
        AccessibilityNodeInfo focused = null;
        try {
            root = service.getRootInActiveWindow();
            if (root == null) {
                return Result.fail("accessibility", "No active window");
            }
            focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (focused == null) {
                focused = root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY);
            }
            if (focused == null) {
                return Result.fail("accessibility", "Nothing is focused to click");
            }
            boolean clicked = focused.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            if (!clicked) {
                clicked = focused.performAction(AccessibilityNodeInfo.ACTION_SELECT);
            }
            return clicked ? Result.ok("accessibility")
                    : Result.fail("accessibility", "Focused item is not clickable");
        } catch (Throwable t) {
            return Result.fail("accessibility", "Click action failed");
        } finally {
            if (focused != null) {
                focused.recycle();
            }
            if (root != null) {
                root.recycle();
            }
        }
    }

    private static Result viaAudio(Context context, int keyCode) {
        try {
            AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) {
                return Result.fail("audio", "Audio service unavailable");
            }
            int direction;
            if (keyCode == 24) {
                direction = AudioManager.ADJUST_RAISE;
            } else if (keyCode == 25) {
                direction = AudioManager.ADJUST_LOWER;
            } else {
                direction = AudioManager.ADJUST_TOGGLE_MUTE;
            }
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction,
                    AudioManager.FLAG_SHOW_UI);
            return Result.ok("audio");
        } catch (Throwable t) {
            return Result.fail("audio", "Volume control failed");
        }
    }

    private static Result textViaAccessibility(String text) {
        KeyRemapService service = KeyRemapService.getInstance();
        if (service == null) {
            return Result.fail("accessibility", "Accessibility service is not enabled");
        }
        AccessibilityNodeInfo root = null;
        AccessibilityNodeInfo focused = null;
        try {
            root = service.getRootInActiveWindow();
            if (root == null) {
                return Result.fail("accessibility", "No active window");
            }
            focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (focused == null) {
                return Result.fail("accessibility", "Focus a text field first");
            }
            if (!focused.isEditable()) {
                return Result.fail("accessibility", "The focused item is not a text field");
            }
            Bundle args = new Bundle();
            args.putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
            boolean ok = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
            return ok ? Result.ok("accessibility")
                    : Result.fail("accessibility", "The app refused ACTION_SET_TEXT");
        } catch (Throwable t) {
            return Result.fail("accessibility", "Text insertion failed");
        } finally {
            if (focused != null) {
                focused.recycle();
            }
            if (root != null) {
                root.recycle();
            }
        }
    }
}
