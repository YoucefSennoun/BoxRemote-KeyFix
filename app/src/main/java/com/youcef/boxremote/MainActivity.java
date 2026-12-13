package com.youcef.boxremote;

import android.Manifest;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.RadioGroup;
import android.widget.TextView;
import android.widget.Toast;

public class MainActivity extends Activity {

    private TextView urlText;
    private TextView serverStatus;
    private TextView accessStatus;
    private TextView upKey;
    private TextView downKey;
    private TextView modeHint;
    private TextView mapWarning;
    private TextView injectStatus;
    private Button serverButton;
    private CheckBox bootCheck;
    private RadioGroup modeGroup;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private int captureSlot = 0;
    private AlertDialog captureDialog;
    private boolean updatingUi;

    private final Runnable captureTimeout = () -> {
        if (captureSlot != 0) {
            cancelCapture(false);
            toast("No button received. Press Capture and try again.");
        }
    };

    private final UiEvents.Listener uiListener = what -> {
        if (what == UiEvents.CAPTURED) {
            if (captureSlot != 0) {
                int slot = captureSlot;
                finishCaptureUi(slot);
            }
        } else if (what == UiEvents.CAPTURE_CANCELLED) {
            if (captureSlot != 0) {
                cancelCapture(false);
                toast("Capture cancelled.");
            }
        } else {
            refresh();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        urlText = findViewById(R.id.url_text);
        serverStatus = findViewById(R.id.server_status);
        accessStatus = findViewById(R.id.access_status);
        upKey = findViewById(R.id.up_key);
        downKey = findViewById(R.id.down_key);
        modeHint = findViewById(R.id.mode_hint);
        mapWarning = findViewById(R.id.map_warning);
        injectStatus = findViewById(R.id.inject_status);
        serverButton = findViewById(R.id.btn_server);
        bootCheck = findViewById(R.id.cb_boot);
        modeGroup = findViewById(R.id.mode_group);

        urlText.setOnClickListener(v -> copyUrl());
        serverButton.setOnClickListener(v -> toggleServer());
        findViewById(R.id.btn_access).setOnClickListener(v -> openAccessibilitySettings());

        bootCheck.setOnClickListener(v -> {
            Prefs.setBootEnabled(this, bootCheck.isChecked());
            if (bootCheck.isChecked()) {
                requestNotificationPermission();
                toast("The Wi-Fi remote will start after reboot.");
            }
        });

        findViewById(R.id.btn_capture_up).setOnClickListener(v -> beginCapture(Prefs.SLOT_UP));
        findViewById(R.id.btn_capture_down).setOnClickListener(v -> beginCapture(Prefs.SLOT_DOWN));
        findViewById(R.id.btn_test_up).setOnClickListener(v -> testKey(19));
        findViewById(R.id.btn_test_down).setOnClickListener(v -> testKey(20));
        findViewById(R.id.btn_clear_up).setOnClickListener(v -> clearMapping(Prefs.SLOT_UP));
        findViewById(R.id.btn_clear_down).setOnClickListener(v -> clearMapping(Prefs.SLOT_DOWN));
        findViewById(R.id.btn_adb_test).setOnClickListener(v -> warmAdb(30_000L));
        findViewById(R.id.btn_diag).setOnClickListener(v -> showDiagnostics());

        modeGroup.setOnCheckedChangeListener((group, checkedId) -> {
            if (updatingUi) {
                return;
            }
            int mode = modeForId(checkedId);
            Prefs.setMode(this, mode);
            refreshModeHint();
            if (mode == Prefs.MODE_ADB) {
                warmAdb(20_000L);
            } else if (mode == Prefs.MODE_ROOT) {
                checkRoot();
            }
        });

        refresh();
    }

    @Override
    protected void onStart() {
        super.onStart();
        UiEvents.add(uiListener);
        refresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    @Override
    protected void onStop() {
        UiEvents.remove(uiListener);
        if (captureSlot != 0) {
            cancelCapture(false);
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    // ------------------------------------------------------------------- refresh

    private void refresh() {
        String ip = NetUtils.localIp(this);
        urlText.setText("http://" + (ip == null ? "box-ip" : ip) + ":" + Prefs.PORT);

        boolean running = RemoteServerService.isRunning();
        String error = RemoteServerService.getLastError();
        if (running) {
            serverStatus.setText("[ON] Server running - " + Prefs.modeLabel(Prefs.getMode(this))
                    + " mode");
            serverStatus.setTextColor(getColorCompat(R.color.good));
        } else if (error != null && !error.isEmpty()) {
            serverStatus.setText("[ERR] " + error);
            serverStatus.setTextColor(getColorCompat(R.color.bad));
        } else {
            serverStatus.setText("[OFF] Server stopped");
            serverStatus.setTextColor(getColorCompat(R.color.muted));
        }
        serverButton.setText(running ? "Stop server" : "Start server");

        boolean access = isAccessibilityEnabled();
        if (access) {
            accessStatus.setText("[ON] Accessibility service enabled");
            accessStatus.setTextColor(getColorCompat(R.color.good));
        } else {
            accessStatus.setText("[OFF] Accessibility service not enabled");
            accessStatus.setTextColor(getColorCompat(R.color.warn));
        }

        int up = Prefs.getMapUp(this);
        int down = Prefs.getMapDown(this);
        upKey.setText(describeMapping(Prefs.SLOT_UP));
        downKey.setText(describeMapping(Prefs.SLOT_DOWN));
        mapWarning.setVisibility(up != 0 && up == down
                ? android.view.View.VISIBLE : android.view.View.GONE);

        updatingUi = true;
        bootCheck.setChecked(Prefs.isBootEnabled(this));
        modeGroup.check(idForMode(Prefs.getMode(this)));
        updatingUi = false;

        refreshModeHint();
        refreshInjectionStatus();
    }

    private void refreshInjectionStatus() {
        String record = KeyInjector.lastRecord();
        if (record == null || record.isEmpty()) {
            injectStatus.setText("Injection status: no key sent yet");
            injectStatus.setTextColor(getColorCompat(R.color.muted));
            return;
        }
        injectStatus.setText("Last injection: " + record);
        injectStatus.setTextColor(getColorCompat(KeyInjector.lastOk() ? R.color.good : R.color.warn));
    }

    private String describeMapping(int slot) {
        int key = Prefs.getMapping(this, slot);
        if (key == 0) {
            return "Not mapped - press Capture, then press a working remote button.";
        }
        int scan = Prefs.getMappingScan(this, slot);
        return "Mapped: " + Prefs.keyLabel(key)
                + (scan != 0 ? "   scan " + scan : "")
                + " -> inject keyevent " + (slot == Prefs.SLOT_UP ? "19" : "20");
    }

    private void refreshModeHint() {
        int mode = Prefs.getMode(this);
        switch (mode) {
            case Prefs.MODE_ROOT:
                modeHint.setText("One persistent su shell. Fastest path; requires root and a one-time su grant.");
                break;
            case Prefs.MODE_ADB:
                modeHint.setText("ADB shell over 127.0.0.1:5555. Enable USB debugging and run \"adb tcpip 5555\" once."
                        + adbSuffix());
                break;
            case Prefs.MODE_ACCESSIBILITY:
                modeHint.setText("No root or ADB. Works in normal TV apps (SnapTube, launcher). "
                        + "TizenTube Cobalt and on-screen keyboards usually need Local ADB.");
                break;
            default:
                modeHint.setText("Tries root first, then an already connected local ADB, then accessibility. "
                        + "Press Test local ADB once to authorise it." + adbSuffix());
                break;
        }
    }

    private String adbSuffix() {
        return AdbClient.get().isConnected() ? "\nADB: connected" : "\nADB: not connected";
    }

    // -------------------------------------------------------------------- server

    private void toggleServer() {
        if (RemoteServerService.isRunning()) {
            startService(new Intent(this, RemoteServerService.class)
                    .setAction(RemoteServerService.ACTION_STOP));
            ui.postDelayed(this::refresh, 350L);
            return;
        }
        requestNotificationPermission();
        Intent intent = new Intent(this, RemoteServerService.class)
                .setAction(RemoteServerService.ACTION_START);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                startForegroundService(intent);
            } else {
                startService(intent);
            }
        } catch (Throwable t) {
            toast("Could not start the server: " + t.getClass().getSimpleName());
        }
        ui.postDelayed(this::refresh, 600L);
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 33);
        }
    }

    private void copyUrl() {
        String url = urlText.getText().toString();
        try {
            ClipboardManager clipboard =
                    (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard != null) {
                clipboard.setPrimaryClip(ClipData.newPlainText("BoxRemote URL", url));
                toast("URL copied: " + url);
            }
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------- remapper

    private boolean isAccessibilityEnabled() {
        try {
            AccessibilityManager manager =
                    (AccessibilityManager) getSystemService(Context.ACCESSIBILITY_SERVICE);
            if (manager != null) {
                for (AccessibilityServiceInfo info : manager.getEnabledAccessibilityServiceList(
                        AccessibilityServiceInfo.FEEDBACK_ALL_MASK)) {
                    String id = info.getId();
                    if (id != null && id.startsWith(getPackageName())) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return KeyRemapService.getInstance() != null;
    }

    private void openAccessibilitySettings() {
        try {
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
        } catch (Throwable t) {
            try {
                startActivity(new Intent(Settings.ACTION_SETTINGS));
            } catch (Throwable ignored) {
                toast("Open Settings -> Accessibility manually.");
            }
        }
    }

    private void beginCapture(int slot) {
        if (captureDialog != null) {
            return;
        }
        captureSlot = slot;
        KeyRemapService.requestCapture(slot);

        TextView body = new TextView(this);
        body.setText("Press the working remote button you want to use for "
                + (slot == Prefs.SLOT_UP ? "DPAD_UP" : "DPAD_DOWN")
                + ".\n\nAny button works - a number key, channel key or coloured key.\n\nPress BACK to cancel.");
        body.setTextSize(18f);
        body.setTextColor(getColorCompat(R.color.text));
        int pad = Math.round(24f * getResources().getDisplayMetrics().density);
        body.setPadding(pad, pad / 2, pad, pad / 2);

        captureDialog = new AlertDialog.Builder(this)
                .setTitle(slot == Prefs.SLOT_UP ? "Record button -> UP" : "Record button -> DOWN")
                .setView(body)
                .setNegativeButton("Cancel", (dialog, which) -> cancelCapture(true))
                .setOnCancelListener(dialog -> cancelCapture(true))
                .create();
        // An AlertDialog owns a separate window, so Activity.dispatchKeyEvent is
        // not enough: listen on the dialog itself for boxes without the a11y service.
        captureDialog.setOnKeyListener((dialog, keyCode, event) -> {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                if (keyCode == KeyEvent.KEYCODE_BACK) {
                    cancelCapture(true);
                } else {
                    completeCapture(keyCode, event.getScanCode());
                }
            }
            return true;
        });
        captureDialog.show();
        ui.postDelayed(captureTimeout, 30_000L);
    }

    private void cancelCapture(boolean notifyUser) {
        boolean wasActive = captureSlot != 0;
        captureSlot = 0;
        KeyRemapService.cancelCapture();
        ui.removeCallbacks(captureTimeout);
        if (captureDialog != null) {
            AlertDialog dialog = captureDialog;
            captureDialog = null;
            try {
                dialog.dismiss();
            } catch (Throwable ignored) {
            }
        }
        if (wasActive && notifyUser) {
            toast("Capture cancelled.");
        }
    }

    private void completeCapture(int keyCode, int scanCode) {
        if (captureSlot == 0) {
            return;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
            toast("That is the broken target key. Press a different working button.");
            return;
        }
        int slot = captureSlot;
        Prefs.setMapping(this, slot, keyCode, scanCode);
        finishCaptureUi(slot);
    }

    private void finishCaptureUi(int slot) {
        captureSlot = 0;
        KeyRemapService.cancelCapture();
        ui.removeCallbacks(captureTimeout);
        if (captureDialog != null) {
            AlertDialog dialog = captureDialog;
            captureDialog = null;
            try {
                dialog.dismiss();
            } catch (Throwable ignored) {
            }
        }
        refresh();
        int key = Prefs.getMapping(this, slot);
        if (key != 0) {
            toast("Saved " + (slot == Prefs.SLOT_UP ? "UP" : "DOWN")
                    + " -> " + Prefs.keyLabel(key));
        }
    }

    private void clearMapping(int slot) {
        Prefs.clearMapping(this, slot);
        refresh();
        toast((slot == Prefs.SLOT_UP ? "UP" : "DOWN") + " mapping cleared.");
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (captureSlot != 0) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                int keyCode = event.getKeyCode();
                if (keyCode == KeyEvent.KEYCODE_BACK) {
                    cancelCapture(true);
                } else {
                    completeCapture(keyCode, event.getScanCode());
                }
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    // ---------------------------------------------------------------------- tests

    private void testKey(final int keyCode) {
        final String name = keyCode == 19 ? "DPAD_UP" : "DPAD_DOWN";
        toast("Sending " + name + "...");
        new Thread(() -> {
            final KeyInjector.Result result =
                    KeyInjector.injectKey(getApplicationContext(), keyCode);
            runOnUiThread(() -> {
                if (result.ok) {
                    toast(name + " sent via " + result.method + ".");
                } else {
                    toast(name + " failed: " + result.detail);
                }
                refresh();
            });
        }, "boxremote-test").start();
    }

    private void warmAdb(long waitMs) {
        toast("Connecting to local ADB... accept the prompt on the TV if it appears.");
        new Thread(() -> {
            final boolean ok = AdbClient.get().warmUp(getApplicationContext(), waitMs);
            final String error = AdbClient.get().getLastError();
            runOnUiThread(() -> {
                if (ok) {
                    toast("ADB connected. Try Test UP / Test DOWN.");
                } else {
                    toast("ADB: " + (error == null || error.isEmpty()
                            ? "not connected" : error));
                }
                refresh();
            });
        }, "boxremote-adb").start();
    }

    private void checkRoot() {
        new Thread(() -> {
            final boolean root = RootShell.get().isAvailable();
            runOnUiThread(() -> {
                if (!root) {
                    toast("No su binary. Use Local ADB or Accessibility mode.");
                } else {
                    toast("Root shell ready.");
                }
                refresh();
            });
        }, "boxremote-root-check").start();
    }

    private void showDiagnostics() {
        toast("Checking root and local ADB...");
        new Thread(() -> {
            final boolean root = RootShell.get().isAvailable();
            final boolean adb = AdbClient.get().isConnected();
            final String adbError = AdbClient.get().getLastError();
            runOnUiThread(() -> {
                boolean access = isAccessibilityEnabled();
                int mode = Prefs.getMode(this);
                StringBuilder text = new StringBuilder();
                text.append("Mode: ").append(Prefs.modeLabel(mode)).append("\n\n");
                text.append("Accessibility service: ").append(access ? "ON" : "OFF").append('\n');
                text.append("Root (su): ").append(root ? "available" : "not available").append('\n');
                text.append("Local ADB: ").append(adb ? "connected" : "not connected");
                if (!adb && adbError != null && !adbError.isEmpty()) {
                    text.append(" (").append(adbError).append(')');
                }
                text.append("\n\n").append(recommendation(mode, access, root, adb));

                new AlertDialog.Builder(this)
                        .setTitle("Injection diagnostics")
                        .setMessage(text.toString())
                        .setPositiveButton("OK", null)
                        .show();
            });
        }, "boxremote-diag").start();
    }

    private String recommendation(int mode, boolean access, boolean root, boolean adb) {
        if (mode == Prefs.MODE_ROOT) {
            return root ? "Root is ready. Keys are injected as real hardware events, so "
                    + "TizenTube Cobalt and its keyboard will work."
                    : "There is no su binary. Switch to Local ADB for real key injection.";
        }
        if (mode == Prefs.MODE_ADB) {
            return adb ? "Local ADB is connected. Keys are injected as real hardware events."
                    : "ADB is not connected. On a PC run \"adb tcpip 5555\" once, then press "
                    + "\"Test local ADB connection\" and accept the prompt on the TV.";
        }
        if (mode == Prefs.MODE_ACCESSIBILITY) {
            if (adb) {
                return "Local ADB is connected, but the mode is Accessibility only. Switch to "
                        + "Local ADB (or Auto) so TizenTube Cobalt and its on-screen keyboard "
                        + "receive real hardware keys.";
            }
            return "Accessibility only sends focus actions, not hardware keys. It works in "
                    + "normal TV apps and the launcher, but TizenTube Cobalt, its virtual "
                    + "keyboard and some games ignore it. To fix those, enable Local ADB once "
                    + "from a PC with \"adb tcpip 5555\", or root the box.";
        }
        if (root) {
            return "Auto will use root. Real hardware keys work in every app.";
        }
        if (adb) {
            return "Auto will use local ADB. Real hardware keys work in every app.";
        }
        return "Auto falls back to accessibility, which cannot drive TizenTube Cobalt or its "
                + "virtual keyboard. Enable Local ADB (adb tcpip 5555) or root the box for those.";
    }

    // -------------------------------------------------------------------- helpers

    private int modeForId(int id) {
        if (id == R.id.mode_root) {
            return Prefs.MODE_ROOT;
        }
        if (id == R.id.mode_adb) {
            return Prefs.MODE_ADB;
        }
        if (id == R.id.mode_access) {
            return Prefs.MODE_ACCESSIBILITY;
        }
        return Prefs.MODE_AUTO;
    }

    private int idForMode(int mode) {
        switch (mode) {
            case Prefs.MODE_ROOT:
                return R.id.mode_root;
            case Prefs.MODE_ADB:
                return R.id.mode_adb;
            case Prefs.MODE_ACCESSIBILITY:
                return R.id.mode_access;
            default:
                return R.id.mode_auto;
        }
    }

    private int getColorCompat(int colorRes) {
        return getResources().getColor(colorRes);
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }
}
