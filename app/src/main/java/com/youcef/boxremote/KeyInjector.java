package com.youcef.boxremote;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * One injection engine used by both the accessibility remapper and the web
 * remote. Auto mode is a strict root -> local ADB -> accessibility chain.
 *
 * The accessibility path is deliberately defensive: Android 10/11 has no
 * GLOBAL_ACTION_DPAD_*, so it first uses the normal focus search and then falls
 * back to a bounded geometric search over the accessibility tree. Chromium-based
 * TV apps (TizenTube Cobalt) expose their web UI as a virtual accessibility
 * tree, but often do not implement focusSearch, which is why the geometric
 * fallback is needed. Typing uses ACTION_SET_TEXT when a real text field is
 * focused and otherwise taps the on-screen keyboard keys by label.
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

    // --------------------------------------------------------------- diagnostics

    private static volatile String lastRecord = "";
    private static volatile boolean lastOk;

    static String lastRecord() {
        return lastRecord;
    }

    static boolean lastOk() {
        return lastOk;
    }

    private static Result remember(String action, Result result) {
        lastOk = result.ok;
        lastRecord = action + " -> " + result.method
                + (result.ok ? " (sent)" : " (failed: " + result.detail + ")");
        return result;
    }

    // ------------------------------------------------------------- key/text entry

    static Result injectKey(Context context, int keyCode) {
        int mode = Prefs.getMode(context);
        Result result;
        switch (mode) {
            case Prefs.MODE_ROOT:
                result = viaRoot(keyCode);
                break;
            case Prefs.MODE_ADB:
                result = viaAdb(context, keyCode);
                break;
            case Prefs.MODE_ACCESSIBILITY:
                result = viaAccessibility(context, keyCode);
                break;
            default:
                result = autoKey(context, keyCode);
                break;
        }
        return remember("Key " + keyCode, result);
    }

    static Result injectText(Context context, String text) {
        if (text == null || text.trim().isEmpty()) {
            return remember("Text", Result.fail("input", "Nothing to type"));
        }
        int mode = Prefs.getMode(context);
        Result result;
        switch (mode) {
            case Prefs.MODE_ROOT:
                result = textViaRoot(text);
                break;
            case Prefs.MODE_ADB:
                result = viaAdbText(context, text);
                break;
            case Prefs.MODE_ACCESSIBILITY:
                result = textViaAccessibility(context, text);
                break;
            default:
                result = autoText(context, text);
                break;
        }
        return remember("Text", result);
    }

    // ---------------------------------------------------------------- root / ADB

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

    private static Result viaAdbText(Context context, String text) {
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
                ? viaAdbText(context, text)
                : Result.fail("adb", "not connected (run Test local ADB)");
        if (adb.ok) {
            return adb;
        }
        Result access = textViaAccessibility(context, text);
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

    private static final long CURSOR_TTL_MS = 30_000L;
    private static final Rect lastCursor = new Rect();
    private static long lastCursorAt;

    private static final String[] SHIFT_LABELS = {
            "shift", "caps", "caps lock", "capslock", "⇧"
    };
    private static final String[] SYMBOL_LABELS = {
            "?123", "123", "sym", "symbols", "&123", "!#1"
    };
    private static final String[] SPACE_LABELS = {
            "space", "spacebar", "␣"
    };
    private static final String[] DELETE_LABELS = {
            "delete", "backspace", "⌫", "del"
    };
    private static final String[] ENTER_LABELS = {
            "enter", "return", "go", "done", "send", "⏎"
    };
    private static final String[] SEARCH_LABELS = {
            "search", "enter", "return", "go", "done", "send", "⏎"
    };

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
                return clickFocused(context, service);
            case 66:
                Result enter = pressLabel(service, ENTER_LABELS, "Enter");
                return enter.ok ? enter : clickFocused(context, service);
            case 67:
                return pressLabel(service, DELETE_LABELS, "Delete");
            case 62:
                return pressLabel(service, SPACE_LABELS, "Space");
            case 84:
                return pressLabel(service, SEARCH_LABELS, "Search");
            case 19:
            case 20:
            case 21:
            case 22:
                return focusMove(context, service, keyCode);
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

    // ------------------------------------------------------- D-pad focus movement

    private static int directionFor(int keyCode) {
        switch (keyCode) {
            case 19:
                return View.FOCUS_UP;
            case 20:
                return View.FOCUS_DOWN;
            case 21:
                return View.FOCUS_LEFT;
            default:
                return View.FOCUS_RIGHT;
        }
    }

    private static Result focusMove(Context context, KeyRemapService service, int keyCode) {
        // While the system keyboard is open, the D-pad must stay inside it.
        List<AccessibilityNodeInfo> ime = rootsOfType(
                service, AccessibilityWindowInfo.TYPE_INPUT_METHOD);
        try {
            if (!ime.isEmpty()) {
                Result inKeyboard = focusMoveIn(context, ime, keyCode);
                if (inKeyboard.ok) {
                    return inKeyboard;
                }
            }
        } finally {
            recycleRoots(ime);
        }

        List<AccessibilityNodeInfo> roots = roots(service);
        if (roots.isEmpty()) {
            return Result.fail("accessibility", "No active window to navigate");
        }
        try {
            return focusMoveIn(context, roots, keyCode);
        } finally {
            recycleRoots(roots);
        }
    }

    private static Result focusMoveIn(Context context, List<AccessibilityNodeInfo> roots,
                                      int keyCode) {
        final int direction = directionFor(keyCode);
        Rect reference = new Rect();
        boolean haveReference = false;
        {
            // 1. Normal focus search: fast and exact when the app implements it.
            for (AccessibilityNodeInfo root : roots) {
                AccessibilityNodeInfo focused = null;
                AccessibilityNodeInfo target = null;
                try {
                    focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
                    if (focused == null) {
                        focused = root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY);
                    }
                    if (focused == null) {
                        continue;
                    }
                    Rect r = new Rect();
                    focused.getBoundsInScreen(r);
                    if (!r.isEmpty()) {
                        reference.set(r);
                        haveReference = true;
                    }
                    target = focused.focusSearch(direction);
                    if (target == null) {
                        target = root.focusSearch(direction);
                    }
                    if (target != null && target != focused) {
                        Result result = applyFocus(target);
                        if (result.ok) {
                            remember(target);
                            return result;
                        }
                    }
                } catch (Throwable ignored) {
                    // Try the next window.
                } finally {
                    if (target != null && target != focused) {
                        target.recycle();
                    }
                    if (focused != null) {
                        focused.recycle();
                    }
                }
            }

            // 2. Geometric fallback for virtual trees (Chromium/Cobalt, WebView).
            if (!haveReference) {
                long now = SystemClock.uptimeMillis();
                if (!lastCursor.isEmpty() && now - lastCursorAt < CURSOR_TTL_MS) {
                    reference.set(lastCursor);
                } else {
                    android.util.DisplayMetrics dm = context.getResources().getDisplayMetrics();
                    reference.set(0, 0, Math.max(1, dm.widthPixels), Math.max(1, dm.heightPixels));
                }
            }

            FocusFinder finder = new FocusFinder(direction, reference);
            for (AccessibilityNodeInfo root : roots) {
                finder.walk(root, 0);
            }
            AccessibilityNodeInfo best = finder.best;
            if (best == null) {
                finder.recycleTrash();
                return Result.fail("accessibility",
                        "No focusable item in that direction. TizenTube Cobalt needs Local ADB.");
            }
            try {
                Result result = applyFocus(best);
                if (result.ok) {
                    remember(best);
                }
                return result;
            } finally {
                finder.recycleTrash();
                try {
                    best.recycle();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static Result applyFocus(AccessibilityNodeInfo node) {
        try {
            if (node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) {
                return Result.ok("accessibility");
            }
            if (node.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)) {
                return Result.ok("accessibility");
            }
        } catch (Throwable ignored) {
        }
        return Result.fail("accessibility",
                "The app did not accept focus. TizenTube Cobalt and some keyboards need Local ADB.");
    }

    private static void remember(AccessibilityNodeInfo node) {
        try {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            if (!r.isEmpty()) {
                lastCursor.set(r);
                lastCursorAt = SystemClock.uptimeMillis();
            }
        } catch (Throwable ignored) {
        }
    }

    private static Result clickFocused(Context context, KeyRemapService service) {
        List<AccessibilityNodeInfo> roots = roots(service);
        try {
            for (AccessibilityNodeInfo root : roots) {
                AccessibilityNodeInfo focused = null;
                try {
                    focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
                    if (focused == null) {
                        focused = root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY);
                    }
                    if (focused == null) {
                        continue;
                    }
                    Result result = clickNode(focused);
                    if (result.ok) {
                        remember(focused);
                        return result;
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (focused != null) {
                        focused.recycle();
                    }
                }
            }

            long now = SystemClock.uptimeMillis();
            if (!lastCursor.isEmpty() && now - lastCursorAt < CURSOR_TTL_MS) {
                ClickFinder finder = new ClickFinder(lastCursor.centerX(), lastCursor.centerY());
                for (AccessibilityNodeInfo root : roots) {
                    finder.walk(root, 0);
                }
                AccessibilityNodeInfo best = finder.best;
                if (best != null) {
                    try {
                        return clickNode(best);
                    } finally {
                        finder.recycleTrash();
                        try {
                            best.recycle();
                        } catch (Throwable ignored) {
                        }
                    }
                }
                finder.recycleTrash();
            }
            return Result.fail("accessibility",
                    "Nothing is selected to click. Move the selection with the D-pad first.");
        } finally {
            recycleRoots(roots);
        }
    }

    private static Result clickNode(AccessibilityNodeInfo node) {
        return clickNodeQuiet(node) ? Result.ok("accessibility")
                : Result.fail("accessibility", "The selected item is not clickable");
    }

    private static boolean clickNodeQuiet(AccessibilityNodeInfo node) {
        try {
            return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    || node.performAction(AccessibilityNodeInfo.ACTION_SELECT);
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------------- windows

    private static List<AccessibilityNodeInfo> roots(KeyRemapService service) {
        List<AccessibilityNodeInfo> roots = new ArrayList<>(4);
        try {
            List<AccessibilityWindowInfo> windows = service.getWindows();
            if (windows != null) {
                // The IME window sits on top; give it priority for D-pad and OK.
                for (AccessibilityWindowInfo window : windows) {
                    if (window.getType() == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                        addRoot(roots, window);
                    }
                }
            }
            addRoot(roots, service.getRootInActiveWindow());
            if (windows != null) {
                for (AccessibilityWindowInfo window : windows) {
                    if (window.getType() != AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                        addRoot(roots, window);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return roots;
    }

    private static List<AccessibilityNodeInfo> rootsOfType(KeyRemapService service, int type) {
        List<AccessibilityNodeInfo> roots = new ArrayList<>(2);
        try {
            List<AccessibilityWindowInfo> windows = service.getWindows();
            if (windows != null) {
                for (AccessibilityWindowInfo window : windows) {
                    if (window.getType() == type) {
                        addRoot(roots, window);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return roots;
    }

    private static void addRoot(List<AccessibilityNodeInfo> roots, AccessibilityWindowInfo window) {
        try {
            addRoot(roots, window == null ? null : window.getRoot());
        } catch (Throwable ignored) {
        }
    }

    private static void addRoot(List<AccessibilityNodeInfo> roots, AccessibilityNodeInfo root) {
        if (root == null) {
            return;
        }
        for (AccessibilityNodeInfo existing : roots) {
            if (existing.equals(root)) {
                root.recycle();
                return;
            }
        }
        roots.add(root);
    }

    private static void recycleRoots(List<AccessibilityNodeInfo> roots) {
        for (AccessibilityNodeInfo root : roots) {
            if (root != null) {
                try {
                    root.recycle();
                } catch (Throwable ignored) {
                }
            }
        }
        roots.clear();
    }

    // ------------------------------------------------------------ geometric search

    private static boolean isFocusCandidate(AccessibilityNodeInfo node) {
        if (node.isClickable() || node.isFocusable() || node.isAccessibilityFocused()) {
            return true;
        }
        int actions = node.getActions();
        return (actions & (AccessibilityNodeInfo.ACTION_FOCUS
                | AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)) != 0;
    }

    private static final class FocusFinder {
        private final int direction;
        private final Rect reference;
        private final List<AccessibilityNodeInfo> trash = new ArrayList<>();
        private AccessibilityNodeInfo best;
        private double bestScore = Double.MAX_VALUE;
        private int visited;

        FocusFinder(int direction, Rect reference) {
            this.direction = direction;
            this.reference = new Rect(reference);
        }

        void walk(AccessibilityNodeInfo node, int depth) {
            if (node == null || depth > 26 || visited >= 600) {
                return;
            }
            visited++;
            if (depth > 0) {
                evaluate(node);
            }
            int count = node.getChildCount();
            for (int i = 0; i < count; i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child == null) {
                    continue;
                }
                trash.add(child);
                walk(child, depth + 1);
            }
        }

        private void evaluate(AccessibilityNodeInfo node) {
            if (!node.isVisibleToUser() || !isFocusCandidate(node)) {
                return;
            }
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            if (r.width() < 8 || r.height() < 8) {
                return;
            }
            if (r.contains(reference.centerX(), reference.centerY())) {
                return;
            }

            int dx = r.centerX() - reference.centerX();
            int dy = r.centerY() - reference.centerY();
            int primary;
            int perpendicular;
            boolean overlap;
            switch (direction) {
                case View.FOCUS_UP:
                    if (dy >= -4) {
                        return;
                    }
                    primary = -dy;
                    perpendicular = Math.abs(dx);
                    overlap = r.left < reference.right && r.right > reference.left;
                    break;
                case View.FOCUS_DOWN:
                    if (dy <= 4) {
                        return;
                    }
                    primary = dy;
                    perpendicular = Math.abs(dx);
                    overlap = r.left < reference.right && r.right > reference.left;
                    break;
                case View.FOCUS_LEFT:
                    if (dx >= -4) {
                        return;
                    }
                    primary = -dx;
                    perpendicular = Math.abs(dy);
                    overlap = r.top < reference.bottom && r.bottom > reference.top;
                    break;
                default:
                    if (dx <= 4) {
                        return;
                    }
                    primary = dx;
                    perpendicular = Math.abs(dy);
                    overlap = r.top < reference.bottom && r.bottom > reference.top;
                    break;
            }

            double score = primary + perpendicular * 0.65;
            if (overlap) {
                score -= Math.min(primary, 80) * 0.5;
            }
            if (score < bestScore) {
                bestScore = score;
                best = node;
            }
        }

        void recycleTrash() {
            for (AccessibilityNodeInfo node : trash) {
                if (node != null && node != best) {
                    try {
                        node.recycle();
                    } catch (Throwable ignored) {
                    }
                }
            }
            trash.clear();
        }
    }

    private static final class ClickFinder {
        private final int x;
        private final int y;
        private final List<AccessibilityNodeInfo> trash = new ArrayList<>();
        private AccessibilityNodeInfo best;
        private int bestArea = Integer.MAX_VALUE;
        private int visited;

        ClickFinder(int x, int y) {
            this.x = x;
            this.y = y;
        }

        void walk(AccessibilityNodeInfo node, int depth) {
            if (node == null || depth > 26 || visited >= 600) {
                return;
            }
            visited++;
            if (depth > 0 && node.isVisibleToUser() && node.isClickable()) {
                Rect r = new Rect();
                node.getBoundsInScreen(r);
                if (!r.isEmpty() && r.contains(x, y)) {
                    int area = r.width() * r.height();
                    if (area < bestArea) {
                        bestArea = area;
                        best = node;
                    }
                }
            }
            int count = node.getChildCount();
            for (int i = 0; i < count; i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child == null) {
                    continue;
                }
                trash.add(child);
                walk(child, depth + 1);
            }
        }

        void recycleTrash() {
            for (AccessibilityNodeInfo node : trash) {
                if (node != null && node != best) {
                    try {
                        node.recycle();
                    } catch (Throwable ignored) {
                    }
                }
            }
            trash.clear();
        }
    }

    // --------------------------------------------------------------------- typing

    private static Result textViaAccessibility(Context context, String text) {
        KeyRemapService service = KeyRemapService.getInstance();
        if (service == null) {
            return Result.fail("accessibility", "Accessibility service is not enabled");
        }

        List<AccessibilityNodeInfo> roots = roots(service);
        try {
            // Fast path: a real editable field already has input focus.
            for (AccessibilityNodeInfo root : roots) {
                AccessibilityNodeInfo focused = null;
                try {
                    focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
                    if (focused == null) {
                        focused = root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY);
                    }
                    if (focused == null || !focused.isEditable()) {
                        continue;
                    }
                    Result result = setText(focused, text);
                    if (result.ok) {
                        return result;
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (focused != null) {
                        focused.recycle();
                    }
                }
            }

            // Second chance: find an editable node anywhere in the active window.
            for (AccessibilityNodeInfo root : roots) {
                List<AccessibilityNodeInfo> all = new ArrayList<>();
                AccessibilityNodeInfo editable = findEditable(root, all, 0);
                if (editable != null) {
                    try {
                        editable.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
                        Result result = setText(editable, text);
                        if (result.ok) {
                            return result;
                        }
                    } finally {
                        for (AccessibilityNodeInfo node : all) {
                            if (node != null) {
                                try {
                                    node.recycle();
                                } catch (Throwable ignored) {
                                }
                            }
                        }
                    }
                } else {
                    for (AccessibilityNodeInfo node : all) {
                        if (node != null) {
                            try {
                                node.recycle();
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            recycleRoots(roots);
        }

        // No usable text field: tap the keys of the visible on-screen keyboard.
        Result keyboard = clickKeyboardText(service, text);
        if (keyboard.ok) {
            return keyboard;
        }
        return Result.fail("accessibility",
                "No focused text field and the on-screen keyboard could not be used. "
                        + "Enable Local ADB for reliable text entry.");
    }

    private static Result setText(AccessibilityNodeInfo node, String text) {
        try {
            Bundle args = new Bundle();
            args.putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
            if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                return Result.ok("accessibility");
            }
            if (node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                    && node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                return Result.ok("accessibility");
            }
        } catch (Throwable ignored) {
        }
        return Result.fail("accessibility", "The text field did not accept the text");
    }

    private static AccessibilityNodeInfo findEditable(AccessibilityNodeInfo node,
                                                       List<AccessibilityNodeInfo> all,
                                                       int depth) {
        if (node == null || depth > 24 || all.size() > 600) {
            return null;
        }
        if (node.isVisibleToUser() && node.isEditable()) {
            return node;
        }
        AccessibilityNodeInfo fallback = null;
        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) {
                continue;
            }
            all.add(child);
            AccessibilityNodeInfo found = findEditable(child, all, depth + 1);
            if (found != null) {
                if (found.isFocused()) {
                    return found;
                }
                if (fallback == null) {
                    fallback = found;
                }
            }
        }
        return fallback;
    }

    // -------------------------------------------------------- on-screen keyboard

    private static final class KeyNode {
        final String label;
        final AccessibilityNodeInfo node;

        KeyNode(String label, AccessibilityNodeInfo node) {
            this.label = label;
            this.node = node;
        }
    }

    private static final class KeyBatch {
        final List<AccessibilityNodeInfo> all = new ArrayList<>();
        final List<KeyNode> keys = new ArrayList<>();

        void close() {
            for (AccessibilityNodeInfo node : all) {
                if (node != null) {
                    try {
                        node.recycle();
                    } catch (Throwable ignored) {
                    }
                }
            }
            all.clear();
            keys.clear();
        }
    }

    private static Result clickKeyboardText(KeyRemapService service, String text) {
        if (text.length() > 80) {
            return Result.fail("accessibility",
                    "Text is too long for on-screen key taps; use Local ADB for long text.");
        }
        KeyBatch batch = collectKeys(service);
        try {
            if (!keyboardReady(batch)) {
                return Result.fail("accessibility", "No on-screen keyboard detected");
            }
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (c == '\r') {
                    continue;
                }
                if (c == '\n') {
                    if (!clickLabels(batch, ENTER_LABELS)) {
                        return Result.fail("accessibility", "The on-screen keyboard has no Enter key");
                    }
                    batch = refreshKeys(batch, service);
                    continue;
                }

                KeyNode key = findChar(batch.keys, c);
                if (key == null && Character.isUpperCase(c)) {
                    if (clickLabels(batch, SHIFT_LABELS)) {
                        batch = refreshKeys(batch, service);
                        key = findChar(batch.keys, c);
                        if (key == null) {
                            key = findChar(batch.keys, Character.toLowerCase(c));
                        }
                    }
                }
                if (key == null) {
                    key = findChar(batch.keys, Character.toLowerCase(c));
                }
                if (key == null && clickLabels(batch, SYMBOL_LABELS)) {
                    batch = refreshKeys(batch, service);
                    key = findChar(batch.keys, c);
                }
                if (key == null) {
                    return Result.fail("accessibility", "Typed \"" + text.substring(0, i)
                            + "\" but the on-screen keyboard has no key for '" + c
                            + "'. Enable Local ADB for full text entry.");
                }
                if (!clickNodeQuiet(key.node)) {
                    return Result.fail("accessibility",
                            "The on-screen keyboard did not react. Enable Local ADB for text entry.");
                }
                SystemClock.sleep(35L);
                batch = refreshKeys(batch, service);
            }
            return Result.ok("keyboard");
        } finally {
            batch.close();
        }
    }

    private static Result pressLabel(KeyRemapService service, String[] labels, String name) {
        KeyBatch batch = collectKeys(service);
        try {
            if (!keyboardReady(batch)) {
                return Result.fail("accessibility", "No on-screen keyboard detected");
            }
            if (clickLabels(batch, labels)) {
                return Result.ok("keyboard");
            }
            return Result.fail("accessibility", "No " + name + " key on the on-screen keyboard");
        } finally {
            batch.close();
        }
    }

    private static KeyBatch refreshKeys(KeyBatch old, KeyRemapService service) {
        old.close();
        return collectKeys(service);
    }

    private static KeyBatch collectKeys(KeyRemapService service) {
        KeyBatch batch = new KeyBatch();
        List<AccessibilityNodeInfo> roots = roots(service);
        for (AccessibilityNodeInfo root : roots) {
            batch.all.add(root);
            walkKeys(root, batch, 0);
        }
        return batch;
    }

    private static void walkKeys(AccessibilityNodeInfo node, KeyBatch batch, int depth) {
        if (node == null || depth > 22 || batch.all.size() >= 600) {
            return;
        }
        if (node.isVisibleToUser() && node.isClickable()) {
            String label = labelOf(node);
            if (!label.isEmpty() && label.length() <= 18) {
                batch.keys.add(new KeyNode(label, node));
            }
        }
        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) {
                continue;
            }
            batch.all.add(child);
            walkKeys(child, batch, depth + 1);
        }
    }

    private static String labelOf(AccessibilityNodeInfo node) {
        CharSequence text = node.getText();
        if (text != null) {
            String raw = text.toString();
            String trimmed = raw.trim();
            if (trimmed.isEmpty() && raw.length() > 0) {
                return "space";
            }
            if (!trimmed.isEmpty()) {
                return trimmed;
            }
        }
        CharSequence description = node.getContentDescription();
        if (description != null) {
            String trimmed = description.toString().trim();
            if (!trimmed.isEmpty()) {
                return trimmed;
            }
        }
        return "";
    }

    private static boolean keyboardReady(KeyBatch batch) {
        int singles = 0;
        boolean space = false;
        boolean delete = false;
        for (KeyNode key : batch.keys) {
            if (key.label.length() == 1) {
                singles++;
            }
            String lower = key.label.toLowerCase(Locale.ROOT);
            if (lower.equals("space") || lower.equals("spacebar") || key.label.equals("␣")) {
                space = true;
            }
            if (lower.equals("delete") || lower.equals("backspace")
                    || lower.equals("del") || key.label.equals("⌫")) {
                delete = true;
            }
        }
        return singles >= 8 && (space || delete);
    }

    private static KeyNode findChar(List<KeyNode> keys, char c) {
        String target = String.valueOf(c);
        for (KeyNode key : keys) {
            if (key.label.equals(target)) {
                return key;
            }
        }
        for (KeyNode key : keys) {
            if (key.label.equalsIgnoreCase(target)) {
                return key;
            }
        }
        return null;
    }

    private static boolean clickLabels(KeyBatch batch, String[] labels) {
        for (String label : labels) {
            for (KeyNode key : batch.keys) {
                if (key.label.equalsIgnoreCase(label)
                        || key.label.toLowerCase(Locale.ROOT).equals(label)) {
                    if (clickNodeQuiet(key.node)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    // ---------------------------------------------------------------------- audio

    private static Result viaAudio(Context context, int keyCode) {
        try {
            android.media.AudioManager am =
                    (android.media.AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) {
                return Result.fail("audio", "Audio service unavailable");
            }
            int direction;
            if (keyCode == 24) {
                direction = android.media.AudioManager.ADJUST_RAISE;
            } else if (keyCode == 25) {
                direction = android.media.AudioManager.ADJUST_LOWER;
            } else {
                direction = android.media.AudioManager.ADJUST_TOGGLE_MUTE;
            }
            am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, direction,
                    android.media.AudioManager.FLAG_SHOW_UI);
            return Result.ok("audio");
        } catch (Throwable t) {
            return Result.fail("audio", "Volume control failed");
        }
    }
}
