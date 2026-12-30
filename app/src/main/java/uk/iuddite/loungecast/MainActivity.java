package uk.iuddite.loungecast;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

public final class MainActivity extends Activity {
    static final String CAST_NOW = "castNow";
    private static final int ASK_PERMISSIONS = 1, ASK_CAPTURE = 2;
    private static final int BG = 0xff14161a, CARD = 0xff1f2329, INK = 0xfff2efe9, DIM = 0xffa7adb8,
            ACCENT = 0xffffb74a, ON_ACCENT = 0xff231600, STOP_BG = 0xff3a414c;

    private Prefs prefs;
    private TextView state, detail, tvName, note;
    private Button cast, find;
    private RadioGroup quality;
    private Switch sound;
    private boolean searching;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = new Prefs(this);
        setContentView(build());
        if (b == null) maybeCastNow(getIntent());
        if (b == null && prefs.tv() == null && !CastService.active) search();
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        maybeCastNow(i);
    }

    private void maybeCastNow(Intent i) {
        if (i != null && CAST_NOW.equals(i.getAction()) && !CastService.active) {
            i.setAction(null);
            if (prefs.tv() != null) begin();
        }
    }

    @Override protected void onStart() {
        super.onStart();
        CastService.watcher = this::refresh;
        refresh();
    }

    @Override protected void onStop() {
        CastService.watcher = null;
        super.onStop();
    }

    // ---- casting ----

    private void begin() {
        if (Net.localIp(this) == null) {
            message("No Wi-Fi", "Connect the phone to the same Wi-Fi as the TV, then try again.");
            return;
        }
        List<String> need = new ArrayList<>();
        if (prefs.sound() && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.POST_NOTIFICATIONS);
        if (need.isEmpty()) askCapture();
        else requestPermissions(need.toArray(new String[0]), ASK_PERMISSIONS);
    }

    @Override public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        // Casting still works, silently, if the sound permission was refused.
        if (code == ASK_PERMISSIONS && names.length > 0) askCapture();
    }

    @SuppressWarnings("deprecation")
    private void askCapture() {
        MediaProjectionManager m = getSystemService(MediaProjectionManager.class);
        startActivityForResult(Build.VERSION.SDK_INT >= 34
                ? m.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                : m.createScreenCaptureIntent(), ASK_CAPTURE);
    }

    @Override protected void onActivityResult(int code, int result, Intent data) {
        if (code != ASK_CAPTURE || result != RESULT_OK || data == null) return;
        startForegroundService(new Intent(this, CastService.class)
                .putExtra(CastService.RESULT, result).putExtra(CastService.DATA, data));
    }

    // ---- choosing a TV ----

    private void search() {
        if (searching) return;
        String ip = Net.localIp(this);
        if (ip == null) { message("No Wi-Fi", "Connect the phone to the same Wi-Fi as the TV, then try again."); return; }
        searching = true;
        refresh();
        WifiManager.MulticastLock lock = ((WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE))
                .createMulticastLock("loungecast:find");
        lock.acquire();
        new Thread(() -> {
            List<Finder.Tv> l;
            try { l = Finder.find(ip); } finally { lock.release(); }
            List<Finder.Tv> found = l;
            runOnUiThread(() -> {
                searching = false;
                if (isFinishing() || isDestroyed()) return;
                if (found.size() == 1 && prefs.tv() == null) prefs.setTv(found.get(0));
                else choose(found);
                refresh();
            });
        }, "find-tv").start();
    }

    private void choose(List<Finder.Tv> found) {
        AlertDialog.Builder d = new AlertDialog.Builder(this).setTitle(found.isEmpty() ? "No LG TV found" : "Choose a TV")
                .setNeutralButton("Enter address", (x, w) -> typeAddress())
                .setNegativeButton("Cancel", null);
        if (found.isEmpty()) {
            d.setMessage("Turn the TV on and check it's on the same Wi-Fi as the phone."
                    + (Net.vpnActive(this) ? " A VPN is running on this phone, which can hide the TV. Try turning it off." : ""));
            d.setPositiveButton("Search again", (x, w) -> search());
        } else {
            String[] names = new String[found.size()];
            for (int i = 0; i < names.length; i++) names[i] = found.get(i).name + "  (" + found.get(i).ip + ")";
            d.setItems(names, (x, i) -> { prefs.setTv(found.get(i)); refresh(); });
        }
        d.show();
    }

    private void typeAddress() {
        EditText e = new EditText(this);
        e.setHint("192.168.1.50");
        e.setInputType(InputType.TYPE_CLASS_PHONE);
        LinearLayout box = new LinearLayout(this);
        box.setPadding(dp(24), dp(8), dp(24), 0);
        box.addView(e, new LinearLayout.LayoutParams(-1, -2));
        new AlertDialog.Builder(this).setTitle("TV address")
                .setMessage("On the TV: Settings, Network, then the Wi-Fi or wired connection you use.")
                .setView(box).setNegativeButton("Cancel", null)
                .setPositiveButton("Save", (x, w) -> {
                    String s = e.getText().toString().trim();
                    boolean ok = s.matches("\\d{1,3}(\\.\\d{1,3}){3}");
                    if (ok) for (String n : s.split("\\.")) ok &= Integer.parseInt(n) < 256;
                    if (ok) { prefs.setTv(new Finder.Tv(s, "LG TV", s)); refresh(); }
                    else message("Not an address", "It should look like 192.168.1.50.");
                }).show();
    }

    private void message(String title, String text) {
        new AlertDialog.Builder(this).setTitle(title).setMessage(text).setPositiveButton("OK", null).show();
    }

    // ---- screen ----

    private void refresh() {
        boolean on = CastService.active;
        Finder.Tv tv = prefs.tv();
        String s = CastService.status;
        state.setText(on ? s : s.isEmpty() ? (tv == null ? "No TV chosen" : "Ready to cast") : s);
        detail.setText(on ? CastService.detail : "");
        detail.setVisibility(detail.getText().length() > 0 ? View.VISIBLE : View.GONE);
        tvName.setText(searching ? "Searching your Wi-Fi" : tv == null ? "None yet" : tv.name + "\n" + tv.ip);
        find.setText(tv == null ? "Find TV" : "Change");
        find.setEnabled(!searching && !on);
        cast.setText(on ? "Stop casting" : tv == null ? "Cast without choosing a TV" : "Cast screen");
        cast.setTextColor(on ? INK : ON_ACCENT);
        cast.setBackground(pill(on ? STOP_BG : ACCENT));
        for (int i = 0; i < quality.getChildCount(); i++) quality.getChildAt(i).setEnabled(!on);
        sound.setEnabled(!on);
        note.setVisibility(on ? View.VISIBLE : View.GONE);
    }

    private View build() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(20), dp(28), dp(20), dp(28));

        state = text("", 26, INK, true);
        detail = text("", 17, ACCENT, false);
        detail.setTextIsSelectable(true);
        col.addView(state);
        col.addView(detail, top(6));

        cast = new Button(this);
        cast.setAllCaps(false);
        cast.setTextSize(18);
        cast.setStateListAnimator(null);
        cast.setOnClickListener(v -> {
            if (CastService.active) startService(new Intent(this, CastService.class).setAction(CastService.STOP));
            else begin();
        });
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(-1, dp(58));
        cp.topMargin = dp(22);
        col.addView(cast, cp);

        note = text("On the TV, press OK on the remote once for full screen and sound.", 15, DIM, false);
        col.addView(note, top(12));

        LinearLayout tvCard = card(col);
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout names = new LinearLayout(this);
        names.setOrientation(LinearLayout.VERTICAL);
        names.addView(text("TV", 14, DIM, false));
        tvName = text("", 17, INK, false);
        names.addView(tvName);
        row.addView(names, new LinearLayout.LayoutParams(0, -2, 1));
        find = new Button(this);
        find.setAllCaps(false);
        find.setTextColor(new ColorStateList(new int[][]{{-android.R.attr.state_enabled}, {}}, new int[]{DIM, INK}));
        find.setBackground(pill(STOP_BG));
        find.setStateListAnimator(null);
        find.setPadding(dp(18), 0, dp(18), 0);
        find.setOnClickListener(v -> search());
        row.addView(find, new LinearLayout.LayoutParams(-2, dp(48)));
        tvCard.addView(row);

        LinearLayout q = card(col);
        q.addView(text("Quality", 14, DIM, false));
        quality = radios(new String[]{"720p, for weak Wi-Fi", "1080p", "1080p at 60 frames a second"}, prefs.quality(), prefs::setQuality);
        q.addView(quality);

        LinearLayout m = card(col);
        m.addView(text("Method", 14, DIM, false));
        String[] keys = {"auto", "video", "pic"};
        int at = 0;
        for (int i = 0; i < 3; i++) if (keys[i].equals(prefs.mode())) at = i;
        m.addView(radios(new String[]{"Automatic", "Video: smoothest", "Pictures: use if video is black or freezes"}, at,
                i -> { prefs.setMode(keys[i]); CastService.changeMode(keys[i]); }));

        LinearLayout s = card(col);
        sound = new Switch(this);
        sound.setText("Send sound to the TV");
        sound.setTextColor(INK);
        sound.setTextSize(17);
        sound.setMinHeight(dp(48));
        sound.setChecked(prefs.sound());
        sound.setOnCheckedChangeListener((v, on) -> prefs.setSound(on));
        s.addView(sound, new LinearLayout.LayoutParams(-1, -2));
        s.addView(text("The phone keeps playing too, so turn its volume down.", 14, DIM, false));

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.setFillViewport(true);
        scroll.addView(col);
        return scroll;
    }

    private interface Pick { void pick(int i); }

    private RadioGroup radios(String[] labels, int checked, Pick pick) {
        RadioGroup g = new RadioGroup(this);
        for (int i = 0; i < labels.length; i++) {
            RadioButton r = new RadioButton(this);
            r.setId(View.generateViewId());
            r.setText(labels[i]);
            r.setTextColor(INK);
            r.setTextSize(17);
            r.setMinHeight(dp(48));
            r.setButtonTintList(ColorStateList.valueOf(ACCENT));
            int n = i;
            g.addView(r, new RadioGroup.LayoutParams(-1, -2));
            if (i == checked) g.check(r.getId());
            r.setOnClickListener(v -> pick.pick(n));
        }
        return g;
    }

    private LinearLayout card(LinearLayout parent) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(18), dp(14), dp(18), dp(14));
        GradientDrawable g = new GradientDrawable();
        g.setColor(CARD);
        g.setCornerRadius(dp(14));
        c.setBackground(g);
        parent.addView(c, top(16));
        return c;
    }

    private RippleDrawable pill(int color) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(29));
        return new RippleDrawable(ColorStateList.valueOf(0x33ffffff), g, null);
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return t;
    }

    private LinearLayout.LayoutParams top(int m) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(m);
        return p;
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
}
