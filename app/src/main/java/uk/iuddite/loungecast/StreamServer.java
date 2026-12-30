package uk.iuddite.loungecast;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Serves the TV page and pushes the live stream to it. Slow Wi-Fi never builds up delay: when a
 * client falls behind, stale video is thrown away and it restarts from a fresh key frame.
 */
final class StreamServer {
    interface Listener {
        /** The next encoded frame should be a key frame. */
        void onKeyFrameNeeded();
        /** The network can't keep up; lower the bitrate. */
        void onCongestion();
        void onClients(int count);
        /** mode is "video" or "pic". */
        void onStats(String mode, int delayMs);
    }

    static final int V_INIT = 1, V_FRAG = 2, A_INIT = 3, A_FRAG = 4, JPEG = 5, PCM = 6;
    private static final int MAX_CLIENTS = 3;
    private static final long STALE_NS = 900_000_000L;

    private final String code;
    private final byte[] page;
    private final Listener listener;
    private final List<Client> clients = new CopyOnWriteArrayList<>();
    private ServerSocket server;
    private volatile boolean closed;

    private String mode;
    private boolean audioExpected;
    private String vCodec, aCodec;
    private byte[] vInit, aInit;

    StreamServer(String code, byte[] page, String mode, boolean audio, Listener listener) {
        this.code = code;
        this.page = page;
        this.mode = mode;
        this.audioExpected = audio;
        this.listener = listener;
    }

    /** Binds the preferred port, or one of the next few if it is taken. Returns the port used. */
    int start(int preferred) throws IOException {
        IOException last = null;
        for (int p = preferred; p < preferred + 10; p++) {
            ServerSocket s = new ServerSocket();
            try {
                s.setReuseAddress(true);
                s.bind(new InetSocketAddress(p));
                server = s;
                Thread t = new Thread(this::acceptLoop, "http");
                t.start();
                return p;
            } catch (IOException e) {
                last = e;
                s.close();
            }
        }
        throw last;
    }

    private void acceptLoop() {
        while (!closed) {
            try {
                Socket s = server.accept();
                new Thread(() -> serve(s), "http-client").start();
            } catch (IOException e) {
                if (!closed) try { Thread.sleep(200); } catch (InterruptedException x) { return; }
            }
        }
    }

    private void serve(Socket s) {
        try (Socket sock = s) {
            sock.setTcpNoDelay(true);
            sock.setSoTimeout(5000);
            sock.setSendBufferSize(256 * 1024);
            BufferedInputStream in = new BufferedInputStream(sock.getInputStream());
            OutputStream out = sock.getOutputStream();
            String head = Ws.readHead(in);
            String[] req = head.split(" ", 3);
            String path = req.length > 1 ? req[1] : "";
            int q = path.indexOf('?');
            if (q >= 0) path = path.substring(0, q);
            while (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);
            String key = Ws.header(head, "Sec-WebSocket-Key");
            if (req[0].equals("GET") && path.equalsIgnoreCase("/" + code + "/ws") && key != null) {
                out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                        + "Sec-WebSocket-Accept: " + Ws.accept(key) + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                out.flush();
                sock.setSoTimeout(12000);
                new Client(sock, new Ws(in, out, false)).run();
            } else if (req[0].equals("GET") && path.equalsIgnoreCase("/" + code)) {
                reply(out, "200 OK", page);
            } else {
                reply(out, "404 Not Found", "Not found. Check the address shown on the phone."
                        .getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException | RuntimeException ignored) {
            // The TV went away; its page reconnects by itself.
        }
    }

    private static void reply(OutputStream out, String status, byte[] body) throws IOException {
        out.write(("HTTP/1.1 " + status + "\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: "
                + body.length + "\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\n"
                + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    // ---- what the capture side calls ----

    boolean needsVideo() {
        for (Client c : clients) if (c.wantVideo) return true;
        return false;
    }

    boolean needsPicture() {
        for (Client c : clients) if (c.wantPic && c.picsInFlight < 2) return true;
        return false;
    }

    int clientCount() { return clients.size(); }

    synchronized void setMode(String m) {
        mode = m;
        for (Client c : clients) c.config();
    }

    synchronized void setVideoInit(String codec, byte[] seg) {
        if (codec.equals(vCodec) && java.util.Arrays.equals(seg, vInit)) return;
        vCodec = codec;
        vInit = seg;
        for (Client c : clients) c.begin();
    }

    synchronized void setAudioInit(String codec, byte[] seg) {
        if (codec.equals(aCodec) && java.util.Arrays.equals(seg, aInit)) return;
        aCodec = codec;
        aInit = seg;
        for (Client c : clients) c.begin();
    }

    /** Sound capture failed: carry on with picture only. */
    synchronized void audioUnavailable() {
        if (!audioExpected) return;
        audioExpected = false;
        aCodec = null;
        aInit = null;
        for (Client c : clients) c.begin();
    }

    void video(long ptsMs, boolean key, byte[] frag) {
        for (Client c : clients) c.offerVideo(ptsMs, key, frag);
    }

    void audio(long ptsMs, byte[] frag) {
        for (Client c : clients) if (c.wantVideo && c.begun) c.offer(A_FRAG, false, ptsMs, frag);
    }

    void pcm(long ptsMs, byte[] pcm) {
        for (Client c : clients) if (c.wantPic) c.offer(PCM, false, ptsMs, pcm);
    }

    void picture(long ptsMs, byte[] jpeg) {
        for (Client c : clients) c.offerPicture(ptsMs, jpeg);
    }

    void stop() {
        closed = true;
        for (Client c : clients) c.say("{\"t\":\"end\"}");
        try { Thread.sleep(150); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        try { if (server != null) server.close(); } catch (IOException ignored) { }
        for (Client c : clients) c.close();
    }

    // ---- one connected TV page ----

    private static final class Item {
        final int type;
        final byte[] head, body;
        final long at = System.nanoTime();
        Item(int type, byte[] head, byte[] body) { this.type = type; this.head = head; this.body = body; }
    }

    private final class Client {
        final Socket sock;
        final Ws ws;
        final ArrayDeque<Item> queue = new ArrayDeque<>();
        volatile boolean wantVideo, wantPic, begun, dead;
        volatile int picsInFlight;
        boolean waitKey = true;

        Client(Socket sock, Ws ws) { this.sock = sock; this.ws = ws; }

        void run() {
            synchronized (StreamServer.this) {
                if (closed) return;
                while (clients.size() >= MAX_CLIENTS) {
                    Client old = clients.remove(0);
                    old.close();
                }
                clients.add(this);
                config();
            }
            listener.onClients(clients.size());
            Thread w = new Thread(this::writeLoop, "tv-writer");
            w.start();
            try {
                Ws.Msg m;
                while (!dead && (m = ws.read()) != null) if (m.op == Ws.TEXT) handle(m.text());
            } catch (IOException ignored) {
                // Timed out or dropped.
            } finally {
                close();
                clients.remove(this);
                if (!closed) listener.onClients(clients.size());
            }
        }

        private void handle(String m) {
            if (m.equals("mode video")) {
                synchronized (StreamServer.this) {
                    clear();
                    wantPic = false;
                    wantVideo = true;
                    begin();
                }
            } else if (m.equals("mode pic")) {
                synchronized (StreamServer.this) {
                    clear();
                    wantVideo = false;
                    begun = false;
                    picsInFlight = 0;
                    wantPic = true;
                }
            } else if (m.equals("ack")) {
                synchronized (queue) { if (picsInFlight > 0) picsInFlight--; }
            } else if (m.startsWith("stat ")) {
                String[] p = m.split(" ");
                if (p.length >= 3) try {
                    listener.onStats(p[1].equals("pic") ? "pic" : "video", Integer.parseInt(p[2]));
                } catch (NumberFormatException ignored) { }
            }
        }

        void config() { say("{\"t\":\"cfg\",\"mode\":\"" + mode + "\"}"); }

        /** Sends codec details, then waits for a key frame. Caller holds the server lock. */
        void begin() {
            if (!wantVideo) return;
            begun = false;
            if (vInit == null || (audioExpected && aInit == null)) {
                listener.onKeyFrameNeeded();
                return;
            }
            clear();
            say("{\"t\":\"codecs\",\"v\":\"" + vCodec + "\",\"a\":" + (aCodec == null ? "null" : "\"" + aCodec + "\"") + "}");
            offer(V_INIT, false, 0, vInit);
            if (aInit != null) offer(A_INIT, false, 0, aInit);
            synchronized (queue) { waitKey = true; }
            begun = true;
            listener.onKeyFrameNeeded();
        }

        void clear() { synchronized (queue) { queue.removeIf(i -> i.type != 0); } }

        void say(String json) { put(new Item(0, null, json.getBytes(StandardCharsets.UTF_8))); }

        void offer(int type, boolean key, long ptsMs, byte[] body) {
            byte[] h = {(byte) type, (byte) (key ? 1 : 0), 0, 0,
                    (byte) (ptsMs >> 24), (byte) (ptsMs >> 16), (byte) (ptsMs >> 8), (byte) ptsMs};
            put(new Item(type, h, body));
        }

        void offerVideo(long ptsMs, boolean key, byte[] frag) {
            if (!wantVideo || !begun) return;
            boolean behind = false;
            synchronized (queue) {
                Item first = queue.peekFirst();
                if (first != null && System.nanoTime() - first.at > STALE_NS) {
                    behind = true;
                    for (Iterator<Item> it = queue.iterator(); it.hasNext(); ) {
                        int t = it.next().type;
                        if (t == V_FRAG || t == A_FRAG) it.remove();
                    }
                    waitKey = true;
                }
                if (key) waitKey = false;
                if (!waitKey) offer(V_FRAG, key, ptsMs, frag);
            }
            if (behind) {
                listener.onCongestion();
                if (!key) listener.onKeyFrameNeeded();
            }
        }

        void offerPicture(long ptsMs, byte[] jpeg) {
            if (!wantPic) return;
            synchronized (queue) {
                if (picsInFlight >= 2) return;
                picsInFlight++;
                offer(JPEG, true, ptsMs, jpeg);
            }
        }

        private void put(Item i) {
            synchronized (queue) {
                if (i.type == PCM && queue.size() > 60) return;
                queue.addLast(i);
                queue.notifyAll();
            }
        }

        private void writeLoop() {
            try {
                while (!dead) {
                    Item i;
                    synchronized (queue) {
                        while (queue.isEmpty() && !dead) queue.wait(1000);
                        i = queue.pollFirst();
                    }
                    if (i == null) continue;
                    if (i.type == 0) ws.send(Ws.TEXT, i.body);
                    else ws.send(Ws.BINARY, i.head, i.body);
                }
            } catch (IOException | InterruptedException e) {
                close();
            }
        }

        void close() {
            dead = true;
            try { sock.close(); } catch (IOException ignored) { }
            synchronized (queue) { queue.notifyAll(); }
        }
    }
}
