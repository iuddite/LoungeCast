package uk.iuddite.loungecast;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Finds LG TVs: asks the network first, then checks each address on it if nobody answers. */
final class Finder {
    static final class Tv {
        final String ip, name, id;
        Tv(String ip, String name, String id) { this.ip = ip; this.name = name; this.id = id; }
    }

    private static final String ST = "urn:lge-com:service:webos-second-screen:1";

    private Finder() {}

    static List<Tv> find(String myIp) {
        Map<String, Tv> found = new LinkedHashMap<>();
        try { ssdp(myIp, found); } catch (IOException ignored) { }
        if (found.isEmpty()) scan(myIp, found);
        return new ArrayList<>(found.values());
    }

    private static void ssdp(String myIp, Map<String, Tv> found) throws IOException {
        try (DatagramSocket s = new DatagramSocket(new InetSocketAddress(InetAddress.getByName(myIp), 0))) {
            byte[] q = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 1\r\nST: "
                    + ST + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
            long end = System.currentTimeMillis() + 3000, nextSend = 0;
            s.setSoTimeout(250);
            byte[] buf = new byte[4096];
            while (System.currentTimeMillis() < end) {
                if (System.currentTimeMillis() >= nextSend) {
                    s.send(new DatagramPacket(q, q.length, InetAddress.getByName("239.255.255.250"), 1900));
                    nextSend = System.currentTimeMillis() + 800;
                }
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try { s.receive(p); } catch (java.net.SocketTimeoutException e) { continue; }
                String r = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8);
                String ip = p.getAddress().getHostAddress();
                if (!r.contains(ST) || found.containsKey(ip)) continue;
                String usn = Ws.header(r, "USN");
                String id = usn == null ? ip : usn.split("::")[0];
                String name = Ws.header(r, "DLNADeviceName.lge.com");
                try { if (name != null) name = java.net.URLDecoder.decode(name, "UTF-8"); }
                catch (IllegalArgumentException ignored) { }
                found.put(ip, new Tv(ip, name == null || name.isEmpty() ? "LG TV" : name, id));
                end = Math.min(end, System.currentTimeMillis() + 1200);
            }
        }
    }

    private static void scan(String myIp, Map<String, Tv> found) {
        String base = myIp.substring(0, myIp.lastIndexOf('.') + 1);
        ExecutorService pool = Executors.newFixedThreadPool(48);
        for (int i = 1; i < 255; i++) {
            String ip = base + i;
            if (ip.equals(myIp)) continue;
            pool.execute(() -> {
                if (isOpen(ip, 3001) && isOpen(ip, 3000)) synchronized (found) {
                    found.put(ip, new Tv(ip, "Possible LG TV", ip));
                }
            });
        }
        pool.shutdown();
        try { pool.awaitTermination(12, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        pool.shutdownNow();
    }

    private static boolean isOpen(String ip, int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(ip, port), 700);
            return true;
        } catch (IOException e) {
            return false;
        }
    }
}
