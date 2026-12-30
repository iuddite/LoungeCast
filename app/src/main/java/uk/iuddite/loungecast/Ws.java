package uk.iuddite.loungecast;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/** Bare WebSocket framing, used both as server (TV page) and client (TV control). */
final class Ws {
    static final int TEXT = 1, BINARY = 2, CLOSE = 8, PING = 9, PONG = 10;
    private static final int MAX = 4 << 20;

    static final class Msg {
        final int op;
        final byte[] data;
        Msg(int op, byte[] data) { this.op = op; this.data = data; }
        String text() { return new String(data, StandardCharsets.UTF_8); }
    }

    private final InputStream in;
    private final OutputStream out;
    private final boolean mask;
    private final SecureRandom rnd = new SecureRandom();

    Ws(InputStream in, OutputStream out, boolean client) {
        this.in = in;
        this.out = out;
        this.mask = client;
    }

    static String accept(String key) throws IOException {
        try {
            byte[] h = MessageDigest.getInstance("SHA-1")
                    .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII));
            return Base64.getEncoder().encodeToString(h);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    /** Reads an HTTP header block (up to the blank line). */
    static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int state = 0;
        while (state < 4) {
            int c = in.read();
            if (c < 0) throw new EOFException();
            b.write(c);
            if (b.size() > 16384) throw new IOException("header too long");
            if (c == (state % 2 == 0 ? '\r' : '\n')) state++;
            else state = c == '\r' ? 1 : 0;
        }
        return b.toString("ISO-8859-1");
    }

    static String header(String head, String name) {
        for (String line : head.split("\r\n")) {
            int c = line.indexOf(':');
            if (c > 0 && line.substring(0, c).trim().equalsIgnoreCase(name)) return line.substring(c + 1).trim();
        }
        return null;
    }

    void send(int op, byte[]... parts) throws IOException {
        int n = 0;
        for (byte[] p : parts) n += p.length;
        ByteArrayOutputStream f = new ByteArrayOutputStream(n + 14);
        f.write(0x80 | op);
        int m = mask ? 0x80 : 0;
        if (n < 126) f.write(m | n);
        else if (n < 65536) { f.write(m | 126); f.write(n >> 8); f.write(n); }
        else {
            f.write(m | 127);
            for (int i = 0; i < 4; i++) f.write(0);
            f.write(n >> 24); f.write(n >> 16); f.write(n >> 8); f.write(n);
        }
        if (mask) {
            byte[] k = new byte[4];
            rnd.nextBytes(k);
            f.write(k, 0, 4);
            int i = 0;
            for (byte[] p : parts) for (byte v : p) f.write(v ^ k[i++ & 3]);
        } else {
            for (byte[] p : parts) f.write(p, 0, p.length);
        }
        synchronized (out) {
            f.writeTo(out);
            out.flush();
        }
    }

    void text(String s) throws IOException { send(TEXT, s.getBytes(StandardCharsets.UTF_8)); }

    /** Next text or binary message; answers pings; null once closed. */
    Msg read() throws IOException {
        ByteArrayOutputStream acc = new ByteArrayOutputStream();
        int op = 0;
        while (true) {
            int a = in.read();
            if (a < 0) return null;
            int b = u8();
            long n = b & 127;
            if (n == 126) n = (u8() << 8) | u8();
            else if (n == 127) { n = 0; for (int i = 0; i < 8; i++) n = (n << 8) | u8(); }
            if (n < 0 || n + acc.size() > MAX) throw new IOException("message too long");
            byte[] k = (b & 128) != 0 ? fully(4) : null;
            byte[] d = fully((int) n);
            if (k != null) for (int i = 0; i < d.length; i++) d[i] ^= k[i & 3];
            int o = a & 15;
            if (o == CLOSE) return null;
            if (o == PING) { send(PONG, d); continue; }
            if (o == PONG) continue;
            if (o != 0) op = o;
            acc.write(d, 0, d.length);
            if ((a & 128) != 0) return new Msg(op, acc.toByteArray());
        }
    }

    private int u8() throws IOException {
        int v = in.read();
        if (v < 0) throw new EOFException();
        return v;
    }

    private byte[] fully(int n) throws IOException {
        byte[] d = new byte[n];
        int p = 0;
        while (p < n) {
            int r = in.read(d, p, n - p);
            if (r < 0) throw new EOFException();
            p += r;
        }
        return d;
    }
}
