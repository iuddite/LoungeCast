package uk.iuddite.loungecast;

import android.content.Context;
import android.content.SharedPreferences;

import java.security.SecureRandom;

/** Everything the app remembers. */
final class Prefs {
    private final SharedPreferences p;

    Prefs(Context c) { p = c.getSharedPreferences("loungecast", Context.MODE_PRIVATE); }

    Finder.Tv tv() {
        String ip = p.getString("tvIp", null);
        return ip == null ? null : new Finder.Tv(ip, p.getString("tvName", "LG TV"), p.getString("tvId", ip));
    }

    void setTv(Finder.Tv t) {
        p.edit().putString("tvIp", t.ip).putString("tvName", t.name).putString("tvId", t.id).apply();
    }

    /** Pairing details, kept per TV. */
    LgTv.Store store(String tvId) {
        return new LgTv.Store() {
            @Override public String get(String name) { return p.getString("pair_" + name + "_" + tvId, null); }
            @Override public void put(String name, String value) {
                p.edit().putString("pair_" + name + "_" + tvId, value).apply();
            }
        };
    }

    /** Secret part of the address, so nobody else on the Wi-Fi can open the screen by guessing. */
    String code() {
        String c = p.getString("code", null);
        if (c == null) {
            String abc = "abcdefghjkmnpqrstuvwxyz23456789"; // no look-alike characters
            SecureRandom r = new SecureRandom();
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < 7; i++) b.append(abc.charAt(r.nextInt(abc.length())));
            c = b.toString();
            p.edit().putString("code", c).apply();
        }
        return c;
    }

    int quality() { return p.getInt("quality", 1); }
    void setQuality(int q) { p.edit().putInt("quality", q).apply(); }

    String mode() { return p.getString("mode", "auto"); }
    void setMode(String m) { p.edit().putString("mode", m).apply(); }

    boolean sound() { return p.getBoolean("sound", true); }
    void setSound(boolean s) { p.edit().putBoolean("sound", s).apply(); }
}
