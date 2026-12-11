package com.youcef.boxremote;

import android.os.Build;

/**
 * Embedded HTTP server (no NanoHTTPD/Ktor). Three worker threads handle short
 * requests; every socket has a timeout and is closed in a finally block.
 */
public class RemoteServerService extends android.app.Service {

    static final String ACTION_START = "com.youcef.boxremote.START";
    static final String ACTION_STOP = "com.youcef.boxremote.STOP";

    private static final String CHANNEL_ID = "remote_server";
    private static final int NOTIFICATION_ID = 7;
    private static final int MAX_HEADER_LINES = 40;
    private static final int MAX_LINE = 8192;
    private static final int MAX_TEXT = 220;

    private static volatile boolean running;
    private static volatile String lastError;

    private java.net.ServerSocket serverSocket;
    private Thread acceptThread;
    private java.util.concurrent.ExecutorService clients;
    private byte[] html;

    static boolean isRunning() {
        return running;
    }

    static String getLastError() {
        return lastError;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        html = loadHtml();
    }

    @Override
    public int onStartCommand(android.content.Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopServer();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }

        startForeground(NOTIFICATION_ID, buildNotification());
        startServer();
        return START_NOT_STICKY;
    }

    @Override
    public android.os.IBinder onBind(android.content.Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        stopServer();
        super.onDestroy();
    }

    // ------------------------------------------------------------------ server

    private synchronized void startServer() {
        if (running) {
            return;
        }
        lastError = null;
        try {
            java.net.ServerSocket socket = new java.net.ServerSocket();
            socket.setReuseAddress(true);
            socket.bind(new java.net.InetSocketAddress(Prefs.PORT));
            serverSocket = socket;
            clients = java.util.concurrent.Executors.newFixedThreadPool(3, r -> {
                Thread t = new Thread(r, "boxremote-http");
                t.setDaemon(true);
                return t;
            });
            running = true;
            acceptThread = new Thread(this::acceptLoop, "boxremote-accept");
            acceptThread.setDaemon(true);
            acceptThread.start();
            updateNotification();
            UiEvents.fire(UiEvents.REFRESH);
        } catch (Throwable t) {
            running = false;
            lastError = "Could not open port " + Prefs.PORT + ": " + t.getMessage();
            try {
                if (serverSocket != null) {
                    serverSocket.close();
                }
            } catch (Exception ignored) {
            }
            serverSocket = null;
            UiEvents.fire(UiEvents.REFRESH);
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
    }

    private synchronized void stopServer() {
        running = false;
        if (acceptThread != null) {
            acceptThread.interrupt();
            acceptThread = null;
        }
        try {
            if (serverSocket != null) {
                serverSocket.close();
            }
        } catch (Exception ignored) {
        }
        serverSocket = null;
        if (clients != null) {
            clients.shutdownNow();
            clients = null;
        }
        UiEvents.fire(UiEvents.REFRESH);
    }

    private void acceptLoop() {
        while (running) {
            java.net.ServerSocket current = serverSocket;
            if (current == null || current.isClosed()) {
                break;
            }
            try {
                java.net.Socket client = current.accept();
                client.setSoTimeout(5000);
                java.util.concurrent.ExecutorService pool = clients;
                if (pool != null && !pool.isShutdown()) {
                    pool.execute(() -> handle(client));
                } else {
                    client.close();
                }
            } catch (java.net.SocketException e) {
                break;
            } catch (Throwable t) {
                if (!running) {
                    break;
                }
                // Keep accepting; a single broken client must not kill the server.
            }
        }
    }

    private void handle(java.net.Socket socket) {
        try (java.net.Socket s = socket;
             java.io.InputStream raw = s.getInputStream();
             java.io.OutputStream out = s.getOutputStream()) {
            java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(raw, java.nio.charset.StandardCharsets.UTF_8),
                    MAX_LINE);
            String requestLine = readLine(reader);
            if (requestLine == null || requestLine.isEmpty()) {
                return;
            }
            int headerCount = 0;
            String line;
            while ((line = readLine(reader)) != null && !line.isEmpty()) {
                if (++headerCount > MAX_HEADER_LINES) {
                    break;
                }
            }

            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                respondText(out, 400, "Bad Request", "Bad request");
                return;
            }
            String method = parts[0];
            String target = parts[1];
            int q = target.indexOf('?');
            String path = q >= 0 ? target.substring(0, q) : target;
            String query = q >= 0 ? target.substring(q + 1) : "";
            java.util.Map<String, String> params = parseQuery(query);

            if (!"GET".equals(method) && !"POST".equals(method) && !"HEAD".equals(method)) {
                respondText(out, 405, "Method Not Allowed", "Use GET or POST");
                return;
            }

            if ("/".equals(path) || "/index.html".equals(path)) {
                byte[] body = html != null ? html : "<h1>Remote UI missing</h1>".getBytes(
                        java.nio.charset.StandardCharsets.UTF_8);
                respond(out, 200, "OK", "text/html; charset=utf-8", body);
                return;
            }
            if ("/key".equals(path)) {
                int code = parseInt(params.get("code"), -1);
                if (code < 0 || code > 400) {
                    respondText(out, 400, "Bad Request", "Bad keycode");
                    return;
                }
                KeyInjector.Result result = KeyInjector.injectKey(this, code);
                respondJson(out, result.ok ? 200 : 503, result);
                return;
            }
            if ("/text".equals(path)) {
                String text = params.get("text");
                if (text == null || text.trim().isEmpty()) {
                    respondText(out, 400, "Bad Request", "Missing text");
                    return;
                }
                if (text.length() > MAX_TEXT) {
                    text = text.substring(0, MAX_TEXT);
                }
                KeyInjector.Result result = KeyInjector.injectText(this, text);
                respondJson(out, result.ok ? 200 : 503, result);
                return;
            }
            if ("/status".equals(path)) {
                String mode = Prefs.modeLabel(Prefs.getMode(this));
                boolean access = KeyRemapService.getInstance() != null;
                boolean adb = AdbClient.get().isConnected();
                String ip = NetUtils.localIp(this);
                String json = "{\"server\":true,\"mode\":\"" + jsonEscape(mode)
                        + "\",\"accessibility\":" + access
                        + ",\"adb\":" + adb
                        + ",\"ip\":\"" + jsonEscape(ip == null ? "" : ip) + "\""
                        + ",\"port\":" + Prefs.PORT + "}";
                respond(out, 200, "OK", "application/json; charset=utf-8",
                        json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                return;
            }
            if ("/favicon.ico".equals(path)) {
                respond(out, 204, "No Content", "text/plain", new byte[0]);
                return;
            }
            respondText(out, 404, "Not Found", "Not found");
        } catch (Throwable ignored) {
            // Client disconnected or timed out; nothing to clean up beyond the try-with-resources.
        }
    }

    private static String readLine(java.io.BufferedReader reader) throws java.io.IOException {
        String line = reader.readLine();
        if (line != null && line.length() > MAX_LINE) {
            return line.substring(0, MAX_LINE);
        }
        return line;
    }

    private static java.util.Map<String, String> parseQuery(String query) {
        java.util.Map<String, String> map = new java.util.HashMap<>();
        if (query == null || query.isEmpty()) {
            return map;
        }
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String key = eq >= 0 ? pair.substring(0, eq) : pair;
            String value = eq >= 0 ? pair.substring(eq + 1) : "";
            try {
                key = java.net.URLDecoder.decode(key, "UTF-8");
                value = java.net.URLDecoder.decode(value, "UTF-8");
            } catch (Exception ignored) {
            }
            map.put(key, value);
        }
        return map;
    }

    private static int parseInt(String value, int fallback) {
        if (value == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static void respondJson(java.io.OutputStream out, int status,
                                    KeyInjector.Result result) throws java.io.IOException {
        String reason = status == 200 ? "OK" : "Service Unavailable";
        String json = "{\"ok\":" + result.ok
                + ",\"method\":\"" + jsonEscape(result.method) + "\""
                + ",\"detail\":\"" + jsonEscape(result.detail) + "\"}";
        respond(out, status, reason, "application/json; charset=utf-8",
                json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static void respondText(java.io.OutputStream out, int status, String reason,
                                    String message) throws java.io.IOException {
        respond(out, status, reason, "text/plain; charset=utf-8",
                message.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static void respond(java.io.OutputStream out, int status, String reason,
                                String type, byte[] body) throws java.io.IOException {
        String headers = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "\r\n";
        out.write(headers.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    private static String jsonEscape(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder b = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"':
                    b.append("\\\"");
                    break;
                case '\\':
                    b.append("\\\\");
                    break;
                case '\n':
                    b.append("\\n");
                    break;
                case '\r':
                    b.append("\\r");
                    break;
                case '\t':
                    b.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        b.append(String.format("\\u%04x", (int) c));
                    } else {
                        b.append(c);
                    }
            }
        }
        return b.toString();
    }

    // ------------------------------------------------------------- notification

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            android.app.NotificationManager nm =
                    getSystemService(android.app.NotificationManager.class);
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                android.app.NotificationChannel channel = new android.app.NotificationChannel(
                        CHANNEL_ID, getString(R.string.notification_channel),
                        android.app.NotificationManager.IMPORTANCE_LOW);
                channel.setShowBadge(false);
                channel.setSound(null, null);
                nm.createNotificationChannel(channel);
            }
        }
    }

    private android.app.Notification buildNotification() {
        android.content.Intent open = new android.content.Intent(this, MainActivity.class)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
        int piFlags = android.app.PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) {
            piFlags |= android.app.PendingIntent.FLAG_IMMUTABLE;
        }
        android.app.PendingIntent pending = android.app.PendingIntent
                .getActivity(this, 0, open, piFlags);
        String ip = NetUtils.localIp(this);
        String url = "http://" + (ip == null ? "box-ip" : ip) + ":" + Prefs.PORT;

        android.app.Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new android.app.Notification.Builder(this, CHANNEL_ID)
                : new android.app.Notification.Builder(this);
        return builder
                .setSmallIcon(R.drawable.ic_stat_remote)
                .setContentTitle("Wi-Fi remote ready")
                .setContentText(url)
                .setContentIntent(pending)
                .setOngoing(true)
                .setCategory(android.app.Notification.CATEGORY_SERVICE)
                .setShowWhen(false)
                .build();
    }

    private void updateNotification() {
        try {
            android.app.NotificationManager nm =
                    (android.app.NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIFICATION_ID, buildNotification());
            }
        } catch (Throwable ignored) {
        }
    }

    private byte[] loadHtml() {
        try (java.io.InputStream is = getResources().openRawResource(R.raw.remote)) {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = is.read(buffer)) > 0) {
                bos.write(buffer, 0, read);
            }
            return bos.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }
}
