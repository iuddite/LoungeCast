package uk.iuddite.loungecast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.Base64;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/** Talks to an LG webOS TV's own control service, only to open and close the TV's web browser. */
final class LgTv implements Closeable {
    static final String BROWSER = "com.webos.app.browser";

    /** Where the pairing for this TV is remembered. */
    interface Store {
        String get(String name);
        void put(String name, String value);
    }

    interface Prompt { void onPrompt(); }

    static final class Denied extends IOException {
        Denied(String m) { super(m); }
    }

    private final Socket sock;
    private final Ws ws;
    private int next = 1;

    private LgTv(Socket sock, Ws ws) { this.sock = sock; this.ws = ws; }

    static LgTv connect(String ip, Store store, Prompt prompt) throws IOException {
        return connect(ip, 3001, 3000, store, prompt);
    }

    static LgTv connect(String ip, int tlsPort, int plainPort, Store store, Prompt prompt) throws IOException {
        LgTv tv;
        try {
            tv = open(ip, tlsPort, true, store);
        } catch (IOException e) {
            if (store.get("cert") != null) throw e; // never fall back to an open connection once paired securely
            tv = open(ip, plainPort, false, store);
        }
        try {
            tv.register(store, prompt);
            return tv;
        } catch (IOException | RuntimeException e) {
            tv.close();
            throw e;
        }
    }

    private static LgTv open(String ip, int port, boolean tls, Store store) throws IOException {
        Socket raw = new Socket();
        try {
            raw.connect(new InetSocketAddress(ip, port), 4000);
            raw.setSoTimeout(8000);
            raw.setTcpNoDelay(true);
            Socket s = raw;
            if (tls) {
                // TVs use a self-signed certificate, so no authority can vouch for it. Instead the
                // certificate seen when pairing is remembered; if it changes, the saved pairing key
                // is not sent and the TV asks for approval again.
                String[] seen = new String[1];
                SSLContext c = SSLContext.getInstance("TLS");
                c.init(null, new TrustManager[]{new Pin(seen)}, null);
                SSLSocket t = (SSLSocket) c.getSocketFactory().createSocket(raw, ip, port, true);
                t.startHandshake();
                if (!String.valueOf(seen[0]).equals(store.get("cert"))) {
                    store.put("key", null);
                    store.put("cert", seen[0]);
                }
                s = t;
            }
            byte[] n = new byte[16];
            new java.security.SecureRandom().nextBytes(n);
            String key = Base64.getEncoder().encodeToString(n);
            s.getOutputStream().write(("GET / HTTP/1.1\r\nHost: " + ip + ":" + port
                    + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: " + key
                    + "\r\nSec-WebSocket-Version: 13\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            s.getOutputStream().flush();
            BufferedInputStream in = new BufferedInputStream(s.getInputStream());
            String head = Ws.readHead(in);
            if (!head.startsWith("HTTP/1.1 101")) throw new IOException("Not an LG webOS TV");
            return new LgTv(s, new Ws(in, s.getOutputStream(), true));
        } catch (java.security.GeneralSecurityException e) {
            raw.close();
            throw new IOException(e);
        } catch (IOException | RuntimeException e) {
            raw.close();
            throw e;
        }
    }

    private void register(Store store, Prompt prompt) throws IOException {
        try {
            JSONArray perms = new JSONArray();
            perms.put("LAUNCH").put("LAUNCH_WEBAPP").put("APP_TO_APP").put("CLOSE");
            JSONObject manifest = new JSONObject().put("manifestVersion", 1)
                    .put("appId", "uk.iuddite.loungecast").put("vendorId", "uk.iuddite")
                    .put("localizedAppNames", new JSONObject().put("", "LoungeCast"))
                    .put("permissions", perms);
            JSONObject p = new JSONObject().put("forcePairing", false).put("pairingType", "PROMPT")
                    .put("manifest", manifest);
            String saved = store.get("key");
            if (saved != null) p.put("client-key", saved);
            ws.text(new JSONObject().put("type", "register").put("id", "register_0").put("payload", p).toString());
            sock.setSoTimeout(60000); // time to find the remote and press Allow
            while (true) {
                JSONObject r = next();
                if (!"register_0".equals(r.optString("id"))) continue;
                String type = r.optString("type");
                if (type.equals("registered")) {
                    JSONObject pl = r.optJSONObject("payload");
                    String k = pl == null ? "" : pl.optString("client-key");
                    if (!k.isEmpty()) store.put("key", k);
                    sock.setSoTimeout(8000);
                    return;
                }
                if (type.equals("error")) {
                    store.put("key", null);
                    throw new Denied("The TV refused the connection: " + r.optString("error"));
                }
                prompt.onPrompt();
            }
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    private JSONObject next() throws IOException, JSONException {
        Ws.Msg m = ws.read();
        if (m == null) throw new IOException("The TV closed the connection");
        return new JSONObject(m.text());
    }

    private JSONObject request(String uri, JSONObject payload) throws IOException {
        try {
            String id = "r" + next++;
            ws.text(new JSONObject().put("type", "request").put("id", id).put("uri", "ssap://" + uri)
                    .put("payload", payload).toString());
            while (true) {
                JSONObject r = next();
                if (!id.equals(r.optString("id"))) continue;
                if (r.optString("type").equals("error")) throw new IOException(r.optString("error"));
                JSONObject p = r.optJSONObject("payload");
                if (p != null && !p.optBoolean("returnValue", true)) throw new IOException(p.optString("errorText", "TV error"));
                return p;
            }
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    void openBrowser(String url) throws IOException {
        try {
            request("system.launcher/launch", new JSONObject().put("id", BROWSER).put("target", url)
                    .put("params", new JSONObject().put("target", url)));
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    /** Second way of doing the same thing, for firmware that ignores the first. */
    void openUrl(String url) throws IOException {
        try {
            request("system.launcher/open", new JSONObject().put("target", url));
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    void closeBrowser() throws IOException {
        try {
            request("system.launcher/close", new JSONObject().put("id", BROWSER));
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    @Override public void close() {
        try { sock.close(); } catch (IOException ignored) { }
    }

    private static final class Pin implements X509TrustManager {
        private final String[] seen;
        Pin(String[] seen) { this.seen = seen; }
        @Override public void checkClientTrusted(X509Certificate[] c, String a) { }
        @Override public void checkServerTrusted(X509Certificate[] c, String a) throws java.security.cert.CertificateException {
            try {
                seen[0] = Base64.getEncoder().encodeToString(
                        MessageDigest.getInstance("SHA-256").digest(c[0].getEncoded()));
            } catch (java.security.NoSuchAlgorithmException e) {
                throw new java.security.cert.CertificateException(e);
            }
        }
        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    }
}
