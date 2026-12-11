package com.youcef.boxremote;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Keeps one "su" shell alive for near-zero-latency key injection. No command is
 * executed unless the user explicitly selects Root/Auto mode and a su binary
 * answers, so an unrooted box pays no cost.
 */
final class RootShell {

    private static final String OK_MARKER = "__BOXREMOTE_ROOT_OK__";
    private static final RootShell INSTANCE = new RootShell();

    private Process process;
    private BufferedWriter writer;
    private final LinkedBlockingQueue<String> output = new LinkedBlockingQueue<>(64);

    private boolean checked;
    private boolean usable;
    private long lastCheck;

    private RootShell() {
    }

    static RootShell get() {
        return INSTANCE;
    }

    synchronized boolean isAvailable() {
        long now = System.currentTimeMillis();
        if (!checked || (!usable && now - lastCheck > 60_000L)) {
            checked = true;
            lastCheck = now;
            usable = start();
        }
        return usable;
    }

    synchronized boolean exec(String command) {
        if (!usable) {
            return false;
        }
        if (process == null || !isAlive(process)) {
            usable = start();
            if (!usable) {
                return false;
            }
        }
        try {
            writer.write(command);
            writer.write('\n');
            writer.flush();
            return true;
        } catch (IOException e) {
            close();
            checked = true;
            lastCheck = System.currentTimeMillis();
            usable = false;
            return false;
        }
    }

    synchronized void reset() {
        close();
        checked = false;
        usable = false;
    }

    private boolean start() {
        close();
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder("su");
            pb.redirectErrorStream(true);
            p = pb.start();
            final Process started = p;
            BufferedWriter w = new BufferedWriter(new OutputStreamWriter(p.getOutputStream()));
            process = p;
            writer = w;

            Thread drain = new Thread(() -> {
                try (BufferedReader reader =
                             new BufferedReader(new InputStreamReader(started.getInputStream()))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (!output.offer(line)) {
                            // Keep draining, otherwise a chatty su could block.
                        }
                    }
                } catch (IOException ignored) {
                    // Process ended.
                }
            }, "boxremote-root-drain");
            drain.setDaemon(true);
            drain.start();

            w.write("echo " + OK_MARKER + "\n");
            w.flush();

            long deadline = System.currentTimeMillis() + 2500L;
            while (System.currentTimeMillis() < deadline) {
                if (!isAlive(p)) {
                    break;
                }
                String line = output.poll(100L, TimeUnit.MILLISECONDS);
                if (line != null && line.contains(OK_MARKER)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
            // su missing, denied or no shell.
        }
        close();
        return false;
    }

    private void close() {
        output.clear();
        if (writer != null) {
            try {
                writer.close();
            } catch (IOException ignored) {
            }
            writer = null;
        }
        if (process != null) {
            try {
                process.destroy();
            } catch (Throwable ignored) {
            }
            process = null;
        }
    }

    private static boolean isAlive(Process p) {
        try {
            p.exitValue();
            return false;
        } catch (IllegalThreadStateException e) {
            return true;
        } catch (Throwable t) {
            return false;
        }
    }
}
