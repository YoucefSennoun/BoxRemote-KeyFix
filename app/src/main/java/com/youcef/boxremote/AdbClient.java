package com.youcef.boxremote;

import android.content.Context;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;

/**
 * Minimal ADB-over-TCP client, implemented from the wire protocol so the app
 * stays dependency-free. It connects to adbd on 127.0.0.1:5555, authorises with
 * an on-device RSA key (the TV shows the usual "Allow USB debugging?" prompt
 * once), and runs "input keyevent ..." through the legacy shell service.
 */
final class AdbClient {

    private static final int A_CNXN = 0x4e584e43;
    private static final int A_AUTH = 0x48545541;
    private static final int A_OPEN = 0x4e45504f;
    private static final int A_OKAY = 0x59414b4f;
    private static final int A_CLSE = 0x45534c43;
    private static final int A_WRTE = 0x45545257;
    private static final int A_STLS = 0x534c5453;

    private static final int MAX_DATA = 256 * 1024;
    private static final int ADB_VERSION = 0x01000000;
    private static final String ADB_HOST = "127.0.0.1";
    private static final int ADB_PORT = 5555;

    private static final AdbClient INSTANCE = new AdbClient();

    private Socket socket;
    private DataInputStream in;
    private DataOutputStream out;
    private int nextId = 1;
    private String lastError = "ADB not connected";

    private PrivateKey privateKey;
    private byte[] publicKey;

    private AdbClient() {
    }

    static AdbClient get() {
        return INSTANCE;
    }

    synchronized boolean isConnected() {
        return socket != null && socket.isConnected() && !socket.isClosed();
    }

    synchronized String getLastError() {
        return lastError;
    }

    /** Called from a background thread when the user selects ADB mode or tests it. */
    synchronized boolean warmUp(Context context, long authWaitMs) {
        if (isConnected()) {
            return true;
        }
        return connect(context, authWaitMs);
    }

    synchronized String shell(Context context, String command) throws IOException {
        if (!isConnected() && !connect(context, 1500L)) {
            throw new IOException(lastError);
        }
        try {
            return doShell(command);
        } catch (IOException first) {
            close();
            if (!connect(context, 1500L)) {
                throw new IOException(lastError);
            }
            return doShell(command);
        }
    }

    private boolean connect(Context context, long authWaitMs) {
        close();
        lastError = "";
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(ADB_HOST, ADB_PORT), 1500);
            s.setTcpNoDelay(true);
            // While waiting for the user to accept the TV prompt, allow a long
            // read; normal shell traffic falls back to 3 s after CNXN.
            s.setSoTimeout((int) Math.max(3000L, Math.min(35000L, authWaitMs + 1000L)));
            socket = s;
            in = new DataInputStream(s.getInputStream());
            out = new DataOutputStream(s.getOutputStream());

            send(A_CNXN, ADB_VERSION, MAX_DATA, "host::\0".getBytes(StandardCharsets.UTF_8));

            boolean signatureSent = false;
            boolean publicKeySent = false;
            long deadline = System.currentTimeMillis() + 4000L;

            while (System.currentTimeMillis() < deadline) {
                Message message = readMessage();
                if (message.command == A_CNXN) {
                    lastError = "";
                    s.setSoTimeout(3000);
                    return true;
                }
                if (message.command == A_AUTH && message.arg0 == 1) {
                    if (!signatureSent && ensureKey(context)) {
                        byte[] signature = sign(message.data);
                        if (signature != null) {
                            send(A_AUTH, 2, 0, signature);
                            signatureSent = true;
                            continue;
                        }
                    }
                    if (!publicKeySent && ensureKey(context)) {
                        byte[] payload = publicKeyPayload();
                        send(A_AUTH, 3, 0, payload);
                        publicKeySent = true;
                        deadline = System.currentTimeMillis() + Math.max(1500L, authWaitMs);
                        lastError = "Waiting for the TV to accept the ADB key...";
                        UiEvents.fire(UiEvents.REFRESH);
                        continue;
                    }
                    lastError = "TV rejected the ADB key. Accept the prompt on the TV, or revoke USB debugging authorisations and try again.";
                    return false;
                }
                if (message.command == A_STLS) {
                    lastError = "adbd requires TLS. Use classic USB debugging with adb tcpip 5555.";
                    return false;
                }
            }
            lastError = publicKeySent
                    ? "No answer from the TV. Accept the \"Allow USB debugging?\" prompt on screen."
                    : "ADB handshake timed out.";
            return false;
        } catch (IOException e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            if (msg.toLowerCase().contains("refused")) {
                lastError = "Local ADB is not listening on 127.0.0.1:5555. Enable USB debugging and run \"adb tcpip 5555\" once.";
            } else if (msg.toLowerCase().contains("timed out")) {
                lastError = "Local ADB connection timed out.";
            } else {
                lastError = "ADB: " + msg;
            }
            return false;
        } catch (Throwable t) {
            lastError = "ADB: " + t.getClass().getSimpleName();
            return false;
        } finally {
            if (lastError != null && !lastError.isEmpty()) {
                close();
            }
        }
    }

    private String doShell(String command) throws IOException {
        int localId = nextId++;
        if (nextId <= 0) {
            nextId = 1;
        }
        String service = "shell:" + command;
        send(A_OPEN, localId, 0, (service + "\0").getBytes(StandardCharsets.UTF_8));

        int remoteId = -1;
        StringBuilder output = new StringBuilder();
        long deadline = System.currentTimeMillis() + 6000L;

        while (System.currentTimeMillis() < deadline) {
            Message message = readMessage();

            if (message.command == A_OKAY && message.arg1 == localId) {
                remoteId = message.arg0;
                continue;
            }
            if (message.command == A_WRTE && message.arg1 == localId) {
                if (message.data != null && message.data.length > 0) {
                    output.append(new String(message.data, StandardCharsets.UTF_8));
                }
                if (remoteId >= 0) {
                    send(A_OKAY, localId, remoteId, new byte[0]);
                }
                continue;
            }
            if (message.command == A_CLSE && (message.arg1 == localId || message.arg0 == remoteId)) {
                if (remoteId >= 0) {
                    send(A_CLSE, localId, remoteId, new byte[0]);
                }
                return output.toString().trim();
            }
        }
        throw new IOException("ADB shell timed out while running: " + command);
    }

    private Message readMessage() throws IOException {
        byte[] header = new byte[24];
        in.readFully(header);
        ByteBuffer bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
        int command = bb.getInt();
        int arg0 = bb.getInt();
        int arg1 = bb.getInt();
        int length = bb.getInt();
        bb.getInt(); // checksum, unused by adbd
        int magic = bb.getInt();
        if (magic != (command ^ 0xffffffff)) {
            throw new IOException("Bad ADB packet magic");
        }
        if (length < 0 || length > 1024 * 1024) {
            throw new IOException("Bad ADB packet length " + length);
        }
        byte[] data = new byte[length];
        in.readFully(data);
        return new Message(command, arg0, arg1, data);
    }

    private void send(int command, int arg0, int arg1, byte[] data) throws IOException {
        byte[] header = new byte[24];
        ByteBuffer bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(command);
        bb.putInt(arg0);
        bb.putInt(arg1);
        bb.putInt(data.length);
        bb.putInt(0);
        bb.putInt(command ^ 0xffffffff);
        out.write(header);
        out.write(data);
        out.flush();
    }

    private void close() {
        try {
            if (socket != null) {
                socket.close();
            }
        } catch (IOException ignored) {
        }
        socket = null;
        in = null;
        out = null;
    }

    private boolean ensureKey(Context context) {
        if (privateKey != null && publicKey != null && publicKey.length == 524) {
            return true;
        }
        try {
            File dir = context.getFilesDir();
            File privFile = new File(dir, "adbkey");
            File pubFile = new File(dir, "adbkey.pub");
            if (privFile.exists() && pubFile.exists()) {
                try {
                    byte[] priv = readFile(privFile);
                    byte[] pub = readFile(pubFile);
                    if (priv.length > 0 && pub.length == 524) {
                        privateKey = KeyFactory.getInstance("RSA")
                                .generatePrivate(new PKCS8EncodedKeySpec(priv));
                        publicKey = pub;
                        return true;
                    }
                } catch (Throwable ignored) {
                    // Corrupt key files: fall through and create a fresh pair.
                }
            }

            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            KeyPair pair = generator.generateKeyPair();
            privateKey = pair.getPrivate();
            publicKey = encodeAdbPublicKey((RSAPublicKey) pair.getPublic());
            writeFile(privFile, pair.getPrivate().getEncoded());
            writeFile(pubFile, publicKey);
            return true;
        } catch (Throwable t) {
            lastError = "Could not create ADB key: " + t.getClass().getSimpleName();
            return false;
        }
    }

    private byte[] sign(byte[] token) {
        try {
            Signature signature = Signature.getInstance("SHA1withRSA");
            signature.initSign(privateKey);
            signature.update(token);
            return signature.sign();
        } catch (Throwable t) {
            return null;
        }
    }

    private byte[] publicKeyPayload() {
        String text = Base64.encodeToString(publicKey, Base64.NO_WRAP);
        byte[] encoded = text.getBytes(StandardCharsets.US_ASCII);
        byte[] payload = new byte[encoded.length + 1];
        System.arraycopy(encoded, 0, payload, 0, encoded.length);
        payload[encoded.length] = 0;
        return payload;
    }

    /**
     * Encodes a 2048-bit RSA key in the Android adb public-key format:
     * modulus_size_words, n0inv, modulus (LE), rr (LE), exponent.
     */
    private static byte[] encodeAdbPublicKey(RSAPublicKey key) {
        BigInteger n = key.getModulus();
        BigInteger e = key.getPublicExponent();
        BigInteger inv = n.modInverse(BigInteger.ONE.shiftLeft(32));
        long n0 = inv.longValue() & 0xffffffffL;
        long n0inv = (0x100000000L - n0) & 0xffffffffL;
        BigInteger rr = BigInteger.ONE.shiftLeft(4096).mod(n);

        ByteBuffer bb = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(2048 / 32);
        bb.putInt((int) n0inv);
        bb.put(leFixed(n, 256));
        bb.put(leFixed(rr, 256));
        bb.putInt(e.intValue());
        return bb.array();
    }

    private static byte[] leFixed(BigInteger value, int size) {
        byte[] be = value.toByteArray();
        byte[] result = new byte[size];
        for (int i = 0; i < size && i < be.length; i++) {
            result[i] = be[be.length - 1 - i];
        }
        return result;
    }

    private static byte[] readFile(File file) throws IOException {
        try (FileInputStream fis = new FileInputStream(file)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buffer = new byte[2048];
            int read;
            while ((read = fis.read(buffer)) > 0) {
                bos.write(buffer, 0, read);
            }
            return bos.toByteArray();
        }
    }

    private static void writeFile(File file, byte[] data) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(data);
            fos.getFD().sync();
        }
    }

    private static final class Message {
        final int command;
        final int arg0;
        final int arg1;
        final byte[] data;

        Message(int command, int arg0, int arg1, byte[] data) {
            this.command = command;
            this.arg0 = arg0;
            this.arg1 = arg1;
            this.data = data;
        }
    }
}
