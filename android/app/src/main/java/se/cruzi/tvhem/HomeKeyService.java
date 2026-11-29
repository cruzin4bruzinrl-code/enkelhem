package se.cruzi.tvhem;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.util.ArrayDeque;

/**
 * 1) Sends the remote's HOME button to this launcher (Telia's launcher stays installed for Telia Play).
 * 2) Opens a section inside Telia (Tv, Mitt innehåll, Mitt konto) by steering Telia's side menu with
 *    the D-pad behind a cover screen, so Telia's start page is never seen. For "Tv" it also starts the
 *    first channel in the guide.
 */
public class HomeKeyService extends AccessibilityService {
    static final String TELIA = "se.telia.androidtv.launcher";
    private static final String TAG = "HemTv";
    private static HomeKeyService instance;
    private static String pending;
    /** true while the user is in Telia because we sent them there (a channel, Mitt innehåll …). */
    static volatile boolean teliaAllowed;
    static volatile boolean teliaPage;
    static volatile String lastApp;
    static volatile String fgPkg, fgCls;
    private long lastBounce;
    private static String channel;
    private static int scans;
    private static int channelRow, rowDowns = -1, sameTop, lastTop = -1;
    private static boolean atTop;
    private static String channelNum, numSig = "";
    private static long digitsAt;
    private static boolean digitsRetried;
    private static int numDir = 1, numSame;
    private static long pendingUntil;
    private static int presses;
    private static int phase;
    private static long phaseUntil;
    private static long phaseStart;
    private static int settle;
    private static int retries;
    private static int stuck;
    private static int backs;
    private static int liveClicks;
    private static boolean liveDone;
    private static int rights;
    static volatile long requestAt;
    private static String lastFocus = "";
    private final Handler h = new Handler(Looper.getMainLooper());

    /* ---- screensaver: after N seconds without a key press, and only when nothing plays ---- */
    static volatile long lastInput = System.currentTimeMillis();
    private long lastPlaying;
    static void touch() { lastInput = System.currentTimeMillis(); }
    static int saverSec(android.content.Context c) { return c.getSharedPreferences("hem", MODE_PRIVATE).getInt("saverSec", 30); }
    private final Runnable idle = new Runnable() {
        @Override public void run() {
            h.postDelayed(this, 3000);
            int sec = saverSec(HomeKeyService.this);
            if (sec <= 0 || SaverActivity.showing || pending != null) return;
            long now = System.currentTimeMillis();
            // watched on every tick, not only once the remote has been idle: a short gap (an ad ending, the next
            // video loading, buffering) must not count as "nothing plays"
            if (somethingPlays()) { lastPlaying = now; return; }
            long quiet = Math.max(sec * 1000L, now - lastPlaying < 600000 ? 120000 : 0); // after watching: at least 2 min of real silence
            if (now - lastInput < sec * 1000L || now - lastPlaying < quiet || now - requestAt < 90000) return;
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null && !pm.isInteractive()) return;
            Log.d(TAG, "skärmsläckare efter " + sec + " s");
            try {
                startActivity(new Intent(HomeKeyService.this, SaverActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS));
            } catch (Exception e) { Log.d(TAG, "skärmsläckaren startade inte: " + e); }
            lastInput = now;
        }
    };
    private boolean somethingPlays() {
        try {
            android.media.AudioManager am = (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
            if (am != null && am.isMusicActive()) return true;
            android.media.session.MediaSessionManager msm = (android.media.session.MediaSessionManager) getSystemService(MEDIA_SESSION_SERVICE);
            for (android.media.session.MediaController mc : msm.getActiveSessions(new android.content.ComponentName(this, MediaListener.class))) {
                android.media.session.PlaybackState st = mc.getPlaybackState();
                int ps = st == null ? 0 : st.getState();
                if (ps == android.media.session.PlaybackState.STATE_PLAYING || ps == android.media.session.PlaybackState.STATE_BUFFERING
                    || ps == android.media.session.PlaybackState.STATE_CONNECTING || ps == android.media.session.PlaybackState.STATE_SKIPPING_TO_NEXT
                    || ps == android.media.session.PlaybackState.STATE_FAST_FORWARDING || ps == android.media.session.PlaybackState.STATE_REWINDING) return true;
            }
        } catch (Exception ignored) {}
        String c = fgCls == null ? "" : fgCls;
        return c.contains("Player") && !c.contains("se.cruzi"); // a video player on screen (e.g. Telia live) counts as playing
    }
    private View overlay;
    private Remote remote;

    /** Between 04:00 and 05:00, while nobody watches: close everything in the background, so the box is fresh in the morning. */
    private final Runnable night = new Runnable() {
        @Override public void run() {
            h.postDelayed(this, 20 * 60000);
            java.util.Calendar c = java.util.Calendar.getInstance();
            if (c.get(java.util.Calendar.HOUR_OF_DAY) != 4) return;
            android.content.SharedPreferences sp = getSharedPreferences("hem", MODE_PRIVATE);
            int day = c.get(java.util.Calendar.DAY_OF_YEAR);
            if (sp.getInt("nightDay", -1) == day) return;
            String cls = fgCls == null ? "" : fgCls;
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
            if (pm.isInteractive() && !cls.contains("HomeActivity") && !cls.contains("Dream")) return;
            sp.edit().putInt("nightDay", day).apply();
            java.util.List<String> stop = new java.util.ArrayList<>();
            for (android.content.pm.ApplicationInfo ai : getPackageManager().getInstalledApplications(0)) {
                boolean user = (ai.flags & android.content.pm.ApplicationInfo.FLAG_SYSTEM) == 0;
                if ((user || ai.packageName.equals(TELIA)) && !ai.packageName.equals(getPackageName())) stop.add(ai.packageName);
            }
            try { android.provider.Settings.Global.putString(getContentResolver(), "hem_stop", android.text.TextUtils.join(",", stop) + "@" + System.currentTimeMillis()); } catch (Exception ignored) {}
            android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
            for (String pk : stop) am.killBackgroundProcesses(pk);
            Log.d(TAG, "nattrensning: " + stop.size() + " appar");
        }
    };

    static boolean running() { return instance != null; }

    static void request(String label) {
        channel = null;
        int c = label.indexOf(':');
        if (c > 0) { channel = label.substring(c + 1).trim(); label = label.substring(0, c); }
        channelRow = 0; rowDowns = -1; atTop = false; sameTop = 0; lastTop = -1; channelNum = null; digitsAt = 0; digitsRetried = false; numDir = 1; numSame = 0; numSig = "";
        if (channel != null && channel.contains("#")) {
            // "Kanal#16": find the channel by its number in Telia's guide (newer Telia app shows numbers on the logos)
            channelNum = channel.substring(channel.indexOf('#') + 1).trim();
            channel = channel.substring(0, channel.indexOf('#')).trim();
        }
        pendingUntil = SystemClock.uptimeMillis() + (channelNum != null ? 45000 : 20000);
        if (channel != null && channel.contains("@")) {
            // "Kanal@7": the channel is row 7 in this box's Telia guide (boxes with other channel packages)
            try { channelRow = Integer.parseInt(channel.substring(channel.indexOf('@') + 1).trim()); } catch (Exception ignored) {}
            channel = channel.substring(0, channel.indexOf('@')).trim();
        }
        scans = 0;
        teliaAllowed = true;
        teliaPage = channel == null;   // Telia's own pages (recordings, account, guide) asked for by the user
        pending = label;
        if (channelNum == null) pendingUntil = SystemClock.uptimeMillis() + 20000;
        presses = 0;
        phase = 0;
        settle = 0;
        retries = 0;
        stuck = 0;
        backs = 0;
        liveClicks = 0;
        liveDone = false;
        rights = 0;
        requestAt = SystemClock.uptimeMillis();
        lastFocus = "";
        HomeKeyService s = instance;
        Log.d(TAG, "öppnar " + label + ", tjänst " + (s == null ? "SAKNAS" : "igång"));
        if (s != null) {
            s.showOverlay(label);
            s.schedule(1100);
        }
    }

    @Override
    protected void onServiceConnected() {
        instance = this;
        Log.d(TAG, "tjänsten startad");
        if (pending != null) { showOverlay(pending); schedule(900); }
        h.removeCallbacks(shot);
        h.postDelayed(shot, 15000);
        if (Remote.get() == null) { remote = new Remote(this); remote.start(); }
        else { remote = Remote.get(); remote.attach(this); }
        h.removeCallbacks(night);
        h.postDelayed(night, 60000);
        h.removeCallbacks(idle);
        touch();
        h.postDelayed(idle, 3000);
    }

    /** Every 15 s while a video plays in another app: keep a small picture of it for "Fortsätt titta" on the home screen. */
    private final Runnable shot = new Runnable() {
        @Override public void run() {
            h.postDelayed(this, 15000);
            final String pk = fgPkg, cls = fgCls == null ? "" : fgCls;
            if (pk == null || cls.contains("HomeActivity") || (pk.equals(getPackageName()) && !cls.contains("Player"))) return;
            if (!videoPlaying(pk) && !cls.contains("Player")) return;
            if (HomeActivity.isMusic(HomeKeyService.this, pk)) return;
            try {
                takeScreenshot(android.view.Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
                    @Override public void onSuccess(ScreenshotResult r) {
                        new Thread(() -> saveShot(r, pk)).start();
                    }
                    @Override public void onFailure(int code) {}
                });
            } catch (Throwable ignored) {}
        }
    };

    private boolean videoPlaying(String pk) {
        try {
            android.media.session.MediaSessionManager msm = (android.media.session.MediaSessionManager) getSystemService(MEDIA_SESSION_SERVICE);
            for (android.media.session.MediaController mc : msm.getActiveSessions(new android.content.ComponentName(this, MediaListener.class))) {
                android.media.session.PlaybackState st = mc.getPlaybackState();
                if (mc.getPackageName().equals(pk) && st != null && st.getState() == android.media.session.PlaybackState.STATE_PLAYING) return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    private void saveShot(ScreenshotResult r, String pk) {
        try {
            android.hardware.HardwareBuffer hb = r.getHardwareBuffer();
            android.graphics.Bitmap hw = android.graphics.Bitmap.wrapHardwareBuffer(hb, r.getColorSpace());
            hb.close();
            if (hw == null) return;
            android.graphics.Bitmap sw = hw.copy(android.graphics.Bitmap.Config.ARGB_8888, false);
            hw.recycle();
            android.graphics.Bitmap sm = android.graphics.Bitmap.createScaledBitmap(sw, 480, 270, true);
            sw.recycle();
            long sum = 0; int n = 0;
            for (int y = 10; y < 270; y += 20) for (int x = 10; x < 480; x += 20) {
                int c = sm.getPixel(x, y); sum += ((c >> 16) & 255) + ((c >> 8) & 255) + (c & 255); n++;
            }
            if (sum / (3 * n) < 14) { sm.recycle(); return; } // black: protected video (DRM) or nothing yet
            java.io.File f = new java.io.File(getFilesDir(), "shot.jpg");
            try (java.io.FileOutputStream o = new java.io.FileOutputStream(f)) { sm.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, o); }
            sm.recycle();
            getSharedPreferences("hem", MODE_PRIVATE).edit().putString("shotPkg", pk).putLong("shotT", System.currentTimeMillis()).apply();
        } catch (Throwable ignored) {}
    }

    @Override
    public boolean onUnbind(Intent intent) {
        instance = null;
        hideOverlay();
        return super.onUnbind(intent);
    }

    @Override
    protected boolean onKeyEvent(KeyEvent e) {
        touch();
        // Back while watching a Telia channel: straight home to Hem instead of into Telia's guide/start page
        if (e.getKeyCode() == KeyEvent.KEYCODE_BACK && pending == null && teliaAllowed && inTelia()) {
            if (e.getAction() == KeyEvent.ACTION_UP) {
                Log.d(TAG, "Bakåt i Telia, tillbaka till Hem");
                goHem();
            }
            return true;
        }
        if (e.getKeyCode() != KeyEvent.KEYCODE_HOME) return false;
        if (e.getAction() == KeyEvent.ACTION_UP) {
            Log.d(TAG, "HOME-knappen" + (inTelia() ? " i Telia" : ""));
            finish("HOME");
            goHem();
        }
        return true;
    }

    /** Back to Hem, and tell the guard right away that Telia is no longer allowed. */
    private void goHem() {
        teliaAllowed = false;
        try { android.provider.Settings.Global.putString(getContentResolver(), "hem_telia", "0"); } catch (Exception ignored) {}
        try {
            startActivity(new Intent(this, HomeActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
        } catch (Exception ignored) {}
    }

    /** Telia really is on screen without us asking: bounce to Hem, and look again shortly in case it comes back. */
    private int watchTries;
    private String lastCls = "";
    private final Runnable watch = new Runnable() {
        @Override public void run() {
            if (pending != null || teliaAllowed) { watchTries = 0; return; }
            if (!inTelia()) { watchTries = 0; return; }
            Log.d(TAG, "Telias launcher dök upp av sig själv (" + lastCls + "), tillbaka till Hem");
            coverNow();
            goHem();
            if (++watchTries < 6) h.postDelayed(this, 400); else watchTries = 0;
        }
    };

    /** A plain dark screen over everything (same colour as Hem), so Telia's start page is never seen. */
    private View cover;
    private final Runnable uncoverR = new Runnable() {
        @Override public void run() {
            View v = cover;
            cover = null;
            if (v != null) try { ((WindowManager) getSystemService(WINDOW_SERVICE)).removeView(v); } catch (Exception ignored) {}
        }
    };

    private void coverNow() {
        h.removeCallbacks(uncoverR);
        h.postDelayed(uncoverR, 3000);   // never stays longer than this
        if (cover != null) return;
        try {
            View v = new View(this);
            v.setBackgroundColor(0xFF010208);
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.OPAQUE);
            ((WindowManager) getSystemService(WINDOW_SERVICE)).addView(v, lp);
            cover = v;
        } catch (Exception ex) { Log.d(TAG, "täcke: " + ex); }
    }

    /** Hem is on screen again: lift the cover once it has drawn. */
    static void uncover() {
        HomeKeyService s = instance;
        if (s != null) { s.h.removeCallbacks(s.uncoverR); s.h.postDelayed(s.uncoverR, 250); }
    }

    private boolean inTelia() {
        try {
            AccessibilityNodeInfo r = getRootInActiveWindow();
            CharSequence p = r == null ? null : r.getPackageName();
            return p != null && TELIA.contentEquals(p);
        } catch (Exception ex) { return false; }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent e) {
        if (e == null) return;
        CharSequence p = e.getPackageName();
        // remember which app was last on screen, so Hem can close it when you come back with HOME
        if (p != null && e.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            String pk = p.toString();
            if (!pk.equals("com.android.systemui") && !pk.startsWith("com.google.android.inputmethod") && !pk.equals("android")) {
                fgPkg = pk; fgCls = e.getClassName() == null ? "" : e.getClassName().toString();
            }
            if (!pk.equals(getPackageName()) && !pk.equals("com.android.systemui") && !pk.equals("android")
                    && !pk.startsWith("com.google.android.inputmethod") && !pk.contains("droidlogic")) lastApp = pk;
        }
        // Telia's own HOME handling (or anything else) opened Telia's launcher without us asking: go back to Hem.
        // Telia's start page showing when we are not steering a fresh channel request (e.g. Telia's player
        // went back to it by itself after HOME): bounce too, even while a Telia channel is allowed.
        if (pending == null && p != null && TELIA.contentEquals(p)
                && e.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            CharSequence cls = e.getClassName();
            String c = cls == null ? "" : cls.toString();
            Log.d(TAG, "Telia-fönster: " + c);
            // Anything of Telia's own except its player (start page, guide, menus) is only allowed while Hem
            // steers to a channel. Telia's player itself may stay (TV4/Axess); its dialogs (android.*) too.
            boolean teliaScreen = (c.startsWith("se.telia") || c.startsWith("se.tv4")) && !c.toLowerCase().contains("player");
            if (teliaScreen && !(teliaAllowed && teliaPage) && SystemClock.uptimeMillis() - finishedAt > 2000) {
                // cover it at once (before Telia has drawn anything) and go home; the cover lifts when Hem is back
                coverNow();
                Log.d(TAG, "Telias sida utan att Hem bett om den, tillbaka till Hem");
                teliaAllowed = false;
            }
        }
        if (pending == null && !teliaAllowed && p != null && TELIA.contentEquals(p)
                && e.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            lastCls = String.valueOf(e.getClassName());
            h.removeCallbacks(watch);
            h.post(watch);
            return;
        }
        if (pending == null) return;
        if (p != null && TELIA.contentEquals(p) && !h.hasCallbacks(tick)) schedule(500);
    }

    @Override
    public void onInterrupt() {}

    private void schedule(long ms) {
        h.removeCallbacks(tick);
        h.postDelayed(tick, ms);
    }

    private long finishedAt;

    private void finish(String why) {
        if (pending != null) {
            Log.d(TAG, "klar: " + why);
            finishedAt = SystemClock.uptimeMillis();
            // the channel is chosen: Telia may keep playing, but its start page is no longer allowed
            if (teliaAllowed) try { android.provider.Settings.Global.putString(getContentResolver(), "hem_telia", "2"); } catch (Exception ignored) {}
        }
        pending = null;
        h.removeCallbacks(tick);
        hideOverlay();
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (pending == null) return;
            if (SystemClock.uptimeMillis() > pendingUntil || presses > (channelNum != null ? 90 : 30)) {
                boolean wasChannel = channel != null;
                finish("gav upp");
                // never leave the user on Telia's own pages: back to Hem, and say so
                if (wasChannel) { goHem(); h.postDelayed(() -> HomeActivity.runJs("window.toast&&toast('Kanalen gick inte att starta – försök igen')"), 900); }
                return;
            }
            // the channel is playing (number typed on the remote, or chosen in the grid): done
            String fc = fgCls == null ? "" : fgCls;
            if (channelNum != null && digitsAt > 0 && fc.toLowerCase().contains("player")) { finish("lyckades (" + fc + ")"); return; }
            boolean done = false;
            try { done = step(); } catch (Exception ex) { Log.d(TAG, "fel: " + ex); }
            if (done) finish("lyckades");
            else schedule(380);
        }
    };

    /** One move per call. Returns true when finished. */
    private boolean step() {
        if (Build.VERSION.SDK_INT < 33) return true;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return false;
        CharSequence pkg = root.getPackageName();
        if (pkg == null || !TELIA.contentEquals(pkg)) return false;
        Rect s = new Rect(), f = new Rect(), t = new Rect();
        root.getBoundsInScreen(s);
        AccessibilityNodeInfo focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (focus != null) focus.getBoundsInScreen(f);

        if (phase == 2) {
            // After a channel is chosen Telia asks what to do ("Titta live" or "Titta på kanalen", sometimes below
            // "Starta"/"Se från början"): move the focus to the live choice and press OK.
            AccessibilityNodeInfo live = findLabel(root, "Titta live");
            if (live == null) live = findLabel(root, "Titta på kanalen");
            if (live != null && live.isVisibleToUser() && !liveDone && liveClicks < 8) {
                liveClicks++;
                live.getBoundsInScreen(t);
                if (focus != null && f.contains(t.centerX(), t.centerY())) {
                    Log.d(TAG, "väljer " + live.getText());
                    press(GLOBAL_ACTION_DPAD_CENTER);
                    liveDone = true;
                    phaseStart = 0;
                    phaseUntil = SystemClock.uptimeMillis() + 6000;
                } else if (focus != null && t.centerY() > f.centerY()) {
                    press(GLOBAL_ACTION_DPAD_DOWN);
                } else if (focus != null && t.centerY() < f.centerY()) {
                    press(GLOBAL_ACTION_DPAD_UP);
                } else {
                    click(live);
                    liveDone = true;
                }
                return false;
            }
            if (live != null) return SystemClock.uptimeMillis() > phaseUntil;
            // a channel was chosen: Telia's question box comes a moment later, wait for it before letting go
            if (channel != null && !liveDone && SystemClock.uptimeMillis() < phaseUntil) return false;
            boolean guide = findLabel(root, "Favoritkanaler") != null || findLabel(root, "Tv-guide") != null;
            if (!guide && phaseStart == 0) phaseStart = SystemClock.uptimeMillis();
            if (guide) phaseStart = 0;
            if (phaseStart != 0 && SystemClock.uptimeMillis() - phaseStart > 700) return true;
            return SystemClock.uptimeMillis() > phaseUntil;
        }

        if (phase == 1) {
            // Tv-guide: wait until it has loaded, move focus into the channel grid, then start the channel
            if (findLabel(root, "Favoritkanaler") == null && findLabel(root, "Tv-guide") == null && findNumber(root, null, s.width()) == null) {
                Log.d(TAG, "väntar på tv-guiden");
                if (SystemClock.uptimeMillis() - phaseStart > 1600 && retries < 2) {
                    AccessibilityNodeInfo tv = findLabel(root, "Tv");
                    if (tv != null && focus != null) {
                        tv.getBoundsInScreen(t);
                        if (f.contains(t.centerX(), t.centerY())) {
                            retries++;
                            Log.d(TAG, "försöker igen " + retries);
                            click(focus);
                            phaseStart = SystemClock.uptimeMillis();
                        } else {
                            phase = 0; settle = 0;   // focus moved away: steer back to the Tv row
                        }
                    }
                }
                return false;
            }
            Log.d(TAG, "guide fokus=" + (focus == null ? "inget" : f.toShortString()));
            if (focus == null) return false;
            if (channelNum != null) return numberStep(root, f, s);
            if (f.left < s.width() * 0.2f && rights < 2) { rights++; press(GLOBAL_ACTION_DPAD_RIGHT); return false; }
            if (f.centerY() < s.height() * 0.47f) { if (channelRow > 0 && rowDowns < 0) atTop = true; press(GLOBAL_ACTION_DPAD_DOWN); return false; }
            if (channelNum != null) {
                if (scans == 0) dumpLeft(root, s.width());
                AccessibilityNodeInfo nn = findNumber(root, channelNum, s.width());
                if (nn != null && nn.isVisibleToUser()) {
                    Rect c = new Rect();
                    nn.getBoundsInScreen(c);
                    if (c.bottom < f.top + 10 && scans++ < 200) { press(GLOBAL_ACTION_DPAD_UP); return false; }
                    if (c.top > f.bottom - 10 && scans++ < 200) { press(GLOBAL_ACTION_DPAD_DOWN); return false; }
                    Log.d(TAG, "rätt kanal: nummer " + channelNum + " (" + channel + ")");
                } else if (scans++ < 160) { press(GLOBAL_ACTION_DPAD_DOWN); return false; }
                else Log.d(TAG, "hittade inte kanal nummer " + channelNum + ", tar markerad kanal");
            }
            if (channelRow > 0) {
                // count rows from the first channel: climb to the top, then step down (row - 1) times
                if (rowDowns < 0) {
                    if (f.top == lastTop) sameTop++; else sameTop = 0;
                    lastTop = f.top;
                    if (!atTop && sameTop < 2 && scans++ < 120) { press(GLOBAL_ACTION_DPAD_UP); return false; }
                    rowDowns = 0;
                    Log.d(TAG, "guiden: överst, går ner till rad " + channelRow);
                }
                if (rowDowns < channelRow - 1) { rowDowns++; press(GLOBAL_ACTION_DPAD_DOWN); return false; }
                Log.d(TAG, "rätt rad för " + channel + ": " + channelRow);
            }
            if (channel != null && channelRow == 0 && channelNum == null) {
                AccessibilityNodeInfo ch = findContains(root, channel, s.width());
                if (ch != null && ch.isVisibleToUser()) {
                    Rect c = new Rect();
                    ch.getBoundsInScreen(c);
                    if (c.centerY() < f.top) { press(GLOBAL_ACTION_DPAD_UP); return false; }
                    if (c.centerY() > f.bottom) { press(GLOBAL_ACTION_DPAD_DOWN); return false; }
                    Log.d(TAG, "rätt kanal: " + channel);
                } else if (ROWS.containsKey(channel.toLowerCase())) {
                    // the channel logos have no text: use the channel's row in Telia's guide
                    if (scans++ == 0) dumpLeft(root, s.width());
                    int want = ROWS.get(channel.toLowerCase());
                    int cur = Math.round((f.top - 540) / 76f) + 1;
                    if (cur < want && scans < 20) { Log.d(TAG, "rad " + cur + " -> " + want); press(GLOBAL_ACTION_DPAD_DOWN); return false; }
                    if (cur > want && scans < 20) { Log.d(TAG, "rad " + cur + " -> " + want); press(GLOBAL_ACTION_DPAD_UP); return false; }
                    Log.d(TAG, "rätt rad för " + channel + ": " + cur);
                } else if (scans++ < 14) {
                    Log.d(TAG, "letar efter " + channel);
                    press(GLOBAL_ACTION_DPAD_DOWN);
                    return false;
                } else {
                    Log.d(TAG, "hittade inte " + channel + ", tar markerad kanal");
                }
            }
            press(GLOBAL_ACTION_DPAD_CENTER);
            phase = 2;
            phaseStart = 0;
            phaseUntil = SystemClock.uptimeMillis() + 10000;
            return false;
        }

        AccessibilityNodeInfo target = findLabel(root, pending);
        if (target != null) target.getBoundsInScreen(t);
        Log.d(TAG, "steg " + presses + " mål=" + (target == null ? "saknas" : t.toShortString() + (target.isVisibleToUser() ? " synlig" : " dold"))
            + " fokus=" + (focus == null ? "inget" : f.toShortString()));
        boolean smallFocus = focus != null && f.width() < s.width() * 0.45f && f.height() < s.height() * 0.3f;
        if (target != null && target.isVisibleToUser() && smallFocus) {
            if (f.contains(t.centerX(), t.centerY())) {
                if (settle++ < 1) { Log.d(TAG, "väntar in markeringen"); return false; }
                Log.d(TAG, "OK på " + pending);
                click(focus);
                if ("Tv".equalsIgnoreCase(pending)) { phase = 1; phaseStart = SystemClock.uptimeMillis(); return false; }
                phase = 2;
                phaseUntil = SystemClock.uptimeMillis() + 900;
                return false;
            }
            settle = 0;
            boolean sameColumn = t.centerX() >= f.left - 40 && t.centerX() <= f.right + 40;
            if (sameColumn) {
                press(t.centerY() > f.centerY() ? GLOBAL_ACTION_DPAD_DOWN : GLOBAL_ACTION_DPAD_UP);
                return false;
            }
        }
        String fk = f.toShortString();
        if (fk.equals(lastFocus)) stuck++; else stuck = 0;
        lastFocus = fk;
        if (stuck >= 2 && backs < 4) {
            backs++; stuck = 0;
            Log.d(TAG, "fast på en undersida, trycker Bakåt");
            press(GLOBAL_ACTION_BACK);
            return false;
        }
        press(GLOBAL_ACTION_DPAD_LEFT);
        return false;
    }

    /** Click the focused row directly; fall back to the OK key. */
    private void click(AccessibilityNodeInfo node) {
        boolean ok = node != null && node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        Log.d(TAG, "klick " + (ok ? "direkt" : "via OK-knappen"));
        if (ok) presses++;
        else press(GLOBAL_ACTION_DPAD_CENTER);
    }

    private void press(int action) {
        Log.d(TAG, "tryck " + action);
        presses++;
        performGlobalAction(action);
    }

    /** Walks the whole tree ourselves: Telia's menu is not found by findAccessibilityNodeInfosByText. */
    private static AccessibilityNodeInfo findLabel(AccessibilityNodeInfo root, String want) {
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        int seen = 0;
        while (!q.isEmpty() && seen < 3000) {
            AccessibilityNodeInfo n = q.poll();
            if (n == null) continue;
            seen++;
            if (matches(n.getText(), want) || matches(n.getContentDescription(), want)) return n;
            for (int i = 0; i < n.getChildCount(); i++) q.add(n.getChild(i));
        }
        return null;
    }

    /** First small node whose text or description contains the word (channel logos carry a description). */
    /** Row of each channel in Telia's guide (1 = top row): svt1, svt2, TV4, Kunskapskanalen, Axess, SVT Barn. */
    private static final java.util.Map<String, Integer> ROWS = new java.util.HashMap<>();
    static { ROWS.put("tv4", 3); ROWS.put("axess", 5); }

    /** Log what Telia shows in the channel column, so the guide's layout can be checked from adb. */
    private static void dumpLeft(AccessibilityNodeInfo root, int screenW) {
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        Rect r = new Rect();
        int seen = 0;
        while (!q.isEmpty() && seen < 1500) {
            AccessibilityNodeInfo n = q.poll();
            if (n == null) continue;
            seen++;
            n.getBoundsInScreen(r);
            if (r.left < 300 && r.top > 500 && r.width() < 400)
                Log.d(TAG, "kolumn " + r.toShortString() + " text=" + n.getText() + " beskr=" + n.getContentDescription() + " id=" + n.getViewIdResourceName());
            for (int i = 0; i < n.getChildCount(); i++) q.add(n.getChild(i));
        }
    }

    private static AccessibilityNodeInfo findContains(AccessibilityNodeInfo root, String want, int screenW) {
        String w = want.toLowerCase();
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        int seen = 0;
        Rect r = new Rect();
        while (!q.isEmpty() && seen < 3000) {
            AccessibilityNodeInfo n = q.poll();
            if (n == null) continue;
            seen++;
            CharSequence t = n.getText(), d = n.getContentDescription();
            boolean hit = (t != null && t.toString().toLowerCase().contains(w)) || (d != null && d.toString().toLowerCase().contains(w));
            if (hit) { n.getBoundsInScreen(r); if (r.width() < screenW / 2) return n; }
            for (int i = 0; i < n.getChildCount(); i++) q.add(n.getChild(i));
        }
        return null;
    }

    /**
     * Newer Telia app ("Tv-kanaler": a grid of channel cards with numbers). First the fast way: type the number
     * (through the guard, like the remote's digit keys). If Telia does not switch, walk the grid to the card.
     */
    private boolean numberStep(AccessibilityNodeInfo root, Rect f, Rect s) {
        long now = SystemClock.uptimeMillis();
        if (digitsAt == 0) {
            digitsAt = now;
            Remote r = Remote.get();
            if (r != null) { r.digits(channelNum); Log.d(TAG, "skriver kanalnummer " + channelNum); }
            return false;
        }
        if (now - digitsAt < 4200) return false;   // give Telia a moment to switch by number
        if (!digitsRetried) {
            // once more: the first digits can arrive before Telia listens
            digitsRetried = true;
            digitsAt = now;
            Remote r = Remote.get();
            if (r != null) { r.digits(channelNum); Log.d(TAG, "skriver kanalnumret igen " + channelNum); }
            return false;
        }
        if (f.bottom < s.height() * 0.2f) { press(GLOBAL_ACTION_DPAD_DOWN); return false; }   // focus in the tabs: into the grid
        AccessibilityNodeInfo nn = findNumber(root, channelNum, Integer.MAX_VALUE / 4);
        if (nn != null && nn.isVisibleToUser()) {
            Rect c = new Rect();
            nn.getBoundsInScreen(c);
            int px = c.centerX() + 150, py = c.top - 60;   // inside the card: the number sits in its lower left corner
            if (f.contains(px, py) || (f.contains(c.centerX(), c.centerY()))) {
                Log.d(TAG, "rätt kanal: nummer " + channelNum + " (" + channel + ")");
                press(GLOBAL_ACTION_DPAD_CENTER);
                phase = 2;
                phaseStart = 0;
                phaseUntil = SystemClock.uptimeMillis() + 10000;
                return false;
            }
            if (py < f.top) press(GLOBAL_ACTION_DPAD_UP);
            else if (py > f.bottom) press(GLOBAL_ACTION_DPAD_DOWN);
            else if (px < f.left) press(GLOBAL_ACTION_DPAD_LEFT);
            else press(GLOBAL_ACTION_DPAD_RIGHT);
            return false;
        }
        // not on screen: scroll, and turn around at the end of the list
        String sig = numbersOnScreen(root);
        if (sig.equals(numSig)) { if (++numSame >= 2) { numDir = -numDir; numSame = 0; } } else numSame = 0;
        numSig = sig;
        press(numDir > 0 ? GLOBAL_ACTION_DPAD_DOWN : GLOBAL_ACTION_DPAD_UP);
        return false;
    }

    private static String numbersOnScreen(AccessibilityNodeInfo root) {
        StringBuilder b = new StringBuilder();
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        int seen = 0;
        while (!q.isEmpty() && seen < 3000) {
            AccessibilityNodeInfo n = q.poll();
            if (n == null) continue;
            seen++;
            CharSequence t = n.getText();
            if (t != null && t.toString().trim().matches("\\d{1,3}")) b.append(t).append(',');
            for (int i = 0; i < n.getChildCount(); i++) q.add(n.getChild(i));
        }
        return b.toString();
    }

    /** A channel number in the guide's left column ("16" on the TV4 Sportkanalen logo). want == null: any number. */
    private static AccessibilityNodeInfo findNumber(AccessibilityNodeInfo root, String want, int screenW) {
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        int seen = 0;
        Rect r = new Rect();
        while (!q.isEmpty() && seen < 3000) {
            AccessibilityNodeInfo n = q.poll();
            if (n == null) continue;
            seen++;
            CharSequence t = n.getText();
            if (t != null) {
                String v = t.toString().trim();
                if (v.matches("\\d{1,3}") && (want == null || v.equals(want))) { n.getBoundsInScreen(r); if (r.left < screenW * 0.3f) return n; }
            }
            for (int i = 0; i < n.getChildCount(); i++) q.add(n.getChild(i));
        }
        return null;
    }

    private static boolean matches(CharSequence c, String want) {
        return c != null && c.toString().trim().equalsIgnoreCase(want);
    }

    // ---------- cover screen while Telia is being steered ----------
    private void showOverlay(final String label) {
        h.post(new Runnable() {
            @Override
            public void run() {
                if (overlay != null) return;
                try {
                    LinearLayout box = new LinearLayout(HomeKeyService.this);
                    box.setOrientation(LinearLayout.VERTICAL);
                    box.setGravity(Gravity.CENTER);
                    box.setBackgroundColor(0xFF010208);
                    ProgressBar pb = new ProgressBar(HomeKeyService.this);
                    TextView tv = new TextView(HomeKeyService.this);
                    tv.setText("Tv".equalsIgnoreCase(label) ? "Startar tv…" : "Öppnar " + label + "…");
                    tv.setTextColor(0xFFFFFFFF);
                    tv.setTextSize(26);
                    tv.setPadding(0, 36, 0, 0);
                    tv.setGravity(Gravity.CENTER);
                    tv.setAlpha(0.8f);
                    box.addView(pb);
                    box.addView(tv, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
                    WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                        WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        PixelFormat.OPAQUE);
                    ((WindowManager) getSystemService(WINDOW_SERVICE)).addView(box, lp);
                    overlay = box;
                } catch (Exception ex) {
                    Log.d(TAG, "täckskärm: " + ex);
                }
            }
        });
    }

    private void hideOverlay() {
        h.post(new Runnable() {
            @Override
            public void run() {
                final View v = overlay;
                overlay = null;
                if (v == null) return;
                v.animate().alpha(0f).setDuration(350).withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        try { ((WindowManager) getSystemService(WINDOW_SERVICE)).removeView(v); } catch (Exception ignored) {}
                    }
                }).start();
            }
        });
    }
}
