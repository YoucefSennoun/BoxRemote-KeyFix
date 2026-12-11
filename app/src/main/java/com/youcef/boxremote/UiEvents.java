package com.youcef.boxremote;

import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.CopyOnWriteArrayList;

/**
 * In-process, allocation-light event bus. The app never polls: the service and
 * the capture helper simply notify the visible activity when something changes.
 */
final class UiEvents {

    static final int REFRESH = 1;
    static final int CAPTURED = 2;
    static final int CAPTURE_CANCELLED = 3;

    interface Listener {
        void onUiEvent(int what);
    }

    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private UiEvents() {
    }

    static void add(Listener listener) {
        if (listener != null) {
            LISTENERS.addIfAbsent(listener);
        }
    }

    static void remove(Listener listener) {
        LISTENERS.remove(listener);
    }

    static void fire(final int what) {
        MAIN.post(() -> {
            for (Listener listener : LISTENERS) {
                listener.onUiEvent(what);
            }
        });
    }
}
