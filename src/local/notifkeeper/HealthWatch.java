package local.notifkeeper;

import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.PowerManager;
import android.os.Process;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.text.TextUtils;
import android.util.Log;
import java.util.ArrayList;
import java.util.List;

/**
 * Watches what Gmail notifications depend on, so that a break shows up as one clear alert instead of
 * mail silently not notifying (added 2026-12-14, after one of my accounts got no Gmail notification for days
 * and nothing said so). Every alert goes away by itself once the problem is gone.
 *
 * 1. Late mail. A new Gmail Go mail posted more than 10 minutes after its email time, although this
 *    Googlebook's screen was on the whole time, means Gmail Go did not get Google's push. The first
 *    one renews the push sign-up (PushRenewal, called from GmailMirror). If mail keeps arriving late
 *    like that (three within a day), the alert says Gmail's pushes are not arriving. A new mail that
 *    arrives on time clears it. Mail that arrives late because the laptop slept is never counted.
 * 2. Renewal failure. When PushRenewal cannot run, or cannot put Gmail Go's category back on.
 * 3. After an update of GooglebookOS, Google Play services or Gmail Go: renew the push sign-up at once,
 *    then check everything the Gmail notifications depend on. The same check also runs at every guard
 *    pass (listener start and every 6 hours), and only what fails is reported.
 */
final class HealthWatch {
    static final int ID_RENEWAL = 3;
    static final int ID_LATE = 4;
    static final int ID_SELFCHECK = 5;
    static final int ID_HELPER = 6;
    private static final int HELPER_ALERT_FAILURES = 2;
    private static final String P_HELPER_FAILS = "health_helper_failures";

    private static final long LATE_MS = PushRenewal.LATE_MAIL_MS;
    private static final long ON_TIME_MS = 2L * 60 * 1000;
    private static final long LATE_WINDOW_MS = 24L * 60 * 60 * 1000;
    private static final int LATE_ALERT_COUNT = 3;
    private static final String GMS = "com.google.android.gms";

    private static final String P_NEWEST_WHEN = "health_newest_when_";
    private static final String P_LATE_COUNT = "health_late_count";
    private static final String P_LATE_FIRST = "health_late_first";
    private static final String P_UPDATE_FP = "health_update_fingerprint";
    private static final String P_ALERTED = "health_alerted_";

    /** When the screen last came on (wall clock), or 0 while it is off. */
    private static volatile long screenOnSince;
    private static BroadcastReceiver screenReceiver;

    private HealthWatch() {}

    // ---- the screen, to tell "late although awake" from "late because the laptop slept" ----------

    static synchronized void watchScreen(Context c) {
        Context app = c.getApplicationContext();
        PowerManager pm = app.getSystemService(PowerManager.class);
        // Started while the screen is on: count from now (it may have been on longer; never less).
        if (screenOnSince == 0 && pm != null && pm.isInteractive()) screenOnSince = System.currentTimeMillis();
        if (screenReceiver != null) return;
        screenReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent i) {
                if (Intent.ACTION_SCREEN_ON.equals(i.getAction())) screenOnSince = System.currentTimeMillis();
                else if (Intent.ACTION_SCREEN_OFF.equals(i.getAction())) screenOnSince = 0;
            }
        };
        IntentFilter f = new IntentFilter(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        app.registerReceiver(screenReceiver, f);
    }

    // ---- 1. late mail -------------------------------------------------------------------------------

    /**
     * A Gmail Go mail was shown with a pop-up. Only a mail newer than every mail seen before for its
     * account counts: Gmail Go re-posts older unread mail with each new one, and those are not news.
     */
    static void onMailShown(Context c, String account, long when) {
        if (when <= 0) return;
        SharedPreferences p = Keeper.prefs(c);
        String key = P_NEWEST_WHEN + (account == null ? "" : account);
        if (when <= p.getLong(key, 0)) return;
        p.edit().putLong(key, when).apply();
        long now = System.currentTimeMillis();
        long late = now - when;
        if (late < ON_TIME_MS) {
            // On time: pushes work. Forget earlier late mail and clear the alert.
            if (p.getInt(P_LATE_COUNT, 0) > 0) p.edit().remove(P_LATE_COUNT).remove(P_LATE_FIRST).apply();
            clear(c, ID_LATE);
            return;
        }
        if (late <= LATE_MS) return;
        long on = screenOnSince;
        if (on == 0 || on > when) {
            Log.i(Keeper.TAG, "health: a mail for " + account + " arrived " + late / 60000
                    + " min late, but the screen was off for part of that time; not counted");
            return;
        }
        long first = p.getLong(P_LATE_FIRST, 0);
        int count = p.getInt(P_LATE_COUNT, 0);
        if (first == 0 || now - first > LATE_WINDOW_MS) {
            first = now;
            count = 0;
        }
        count++;
        p.edit().putLong(P_LATE_FIRST, first).putInt(P_LATE_COUNT, count).apply();
        Log.w(Keeper.TAG, "health: a mail for " + account + " arrived " + late / 60000
                + " min late while the screen was on (" + count + " within a day)");
        if (count >= LATE_ALERT_COUNT) {
            alert(c, ID_LATE, c.getString(R.string.alert_late_title),
                    c.getString(R.string.alert_late_text, count), "late");
        }
    }

    // ---- 2. renewal failure ---------------------------------------------------------------------------

    static void renewalFailed(Context c, String reason) {
        Log.w(Keeper.TAG, "health: push renewal failed: " + reason);
        alert(c, ID_RENEWAL, c.getString(R.string.alert_renewal_title),
                c.getString(R.string.alert_renewal_text, reason), reason);
    }

    static void renewalOk(Context c) {
        clear(c, ID_RENEWAL);
    }

    // ---- the Gmail helper ------------------------------------------------------------------------------

    /**
     * The Gmail helper finished a tap, Reply or Delete. Two failures in a row mean something is wrong that
     * will not pass by itself (most likely Google changed the web Gmail's page, or the web Gmail is signed
     * out of the account), so say so; the next success clears it.
     */
    static void helperResult(Context c, boolean done, String what) {
        SharedPreferences p = Keeper.prefs(c);
        if (done) {
            if (p.getInt(P_HELPER_FAILS, 0) > 0) p.edit().remove(P_HELPER_FAILS).apply();
            clear(c, ID_HELPER);
            return;
        }
        int fails = p.getInt(P_HELPER_FAILS, 0) + 1;
        p.edit().putInt(P_HELPER_FAILS, fails).apply();
        if (fails >= HELPER_ALERT_FAILURES) {
            alert(c, ID_HELPER, c.getString(R.string.alert_helper_title),
                    c.getString(R.string.alert_helper_text, fails, what), "helper");
        }
    }

    // ---- 3. updates and the self-check ----------------------------------------------------------------

    /**
     * At every guard pass: if GooglebookOS, Google Play services or Gmail Go changed since the last
     * pass, renew the push sign-up now (the update may have changed what Google holds for Gmail Go),
     * then check everything. s may be null when the listener is not connected.
     */
    static void guardPass(Context c, NotificationListenerService s) {
        try {
            String fp = Build.FINGERPRINT + "|gms " + version(c, GMS) + "|go " + version(c, Keeper.GMAIL_GO);
            SharedPreferences p = Keeper.prefs(c);
            String before = p.getString(P_UPDATE_FP, null);
            if (!fp.equals(before)) {
                p.edit().putString(P_UPDATE_FP, fp).apply();
                if (before != null) {
                    String what = describeChange(before, fp);
                    Log.i(Keeper.TAG, "health: update detected (" + what + "): renewing and checking");
                    if (s != null) PushRenewal.renew(s, "after an update (" + what + ")", false);
                }
            }
            selfCheck(c, s);
        } catch (RuntimeException e) {
            Log.w(Keeper.TAG, "health: guard pass failed", e);
        }
    }

    /** Checks what the Gmail notifications depend on that no other alert covers; reports only failures. */
    static void selfCheck(Context c, NotificationListenerService s) {
        List<String> problems = new ArrayList<>();
        // Notification access and Gmail Go itself already have their own alerts (Keeper.runGuard).
        if (s != null && GmailMirror.engineOk(c)) {
            try {
                s.getNotificationChannels(Keeper.GMAIL_GO, Process.myUserHandle());
            } catch (SecurityException e) {
                problems.add(c.getString(R.string.problem_companion));
            } catch (RuntimeException e) {
                // the listener is busy reconnecting: not a finding
            }
        }
        if (!helperOn(c)) problems.add(c.getString(R.string.problem_helper));
        // Gmail's unread-count permission: without it, reads elsewhere are only caught by the slower
        // scheduled check (ReadSense). The Gmail Ghost app grants it back by itself within 15 minutes.
        if (GmailMirror.engineOk(c) && !GoCounts.allowed(c)) problems.add(c.getString(R.string.problem_counts));
        if (problems.isEmpty()) {
            clear(c, ID_SELFCHECK);
        } else {
            String text = TextUtils.join(" ", problems);
            Log.w(Keeper.TAG, "health: self-check found: " + text);
            alert(c, ID_SELFCHECK, c.getString(R.string.alert_check_title),
                    c.getString(R.string.alert_check_text, text), text);
        }
    }

    /** Is the Keeper's Gmail helper (WebGmailHelper) in Android's list of switched-on services? */
    private static boolean helperOn(Context c) {
        try {
            String me = new ComponentName(c, WebGmailHelper.class).flattenToString();
            String cur = Settings.Secure.getString(c.getContentResolver(), "enabled_accessibility_services");
            if (TextUtils.isEmpty(cur)) return false;
            for (String x : cur.split(":")) if (me.equals(x)) return true;
            return false;
        } catch (RuntimeException e) {
            return true; // cannot tell: not a finding
        }
    }

    private static long version(Context c, String pkg) {
        try {
            return c.getPackageManager().getPackageInfo(pkg, 0).getLongVersionCode();
        } catch (PackageManager.NameNotFoundException e) {
            return -1;
        }
    }

    private static String describeChange(String before, String now) {
        String[] a = before.split("\\|"), b = now.split("\\|");
        List<String> changed = new ArrayList<>();
        String[] names = {"GooglebookOS", "Google Play services", "Gmail Go"};
        for (int i = 0; i < names.length; i++) {
            if (i >= a.length || i >= b.length || !a[i].equals(b[i])) changed.add(names[i]);
        }
        return changed.isEmpty() ? "unknown" : TextUtils.join(", ", changed);
    }

    // ---- tests (DebugReceiver only, adb) --------------------------------------------------------------

    /**
     * Runs the real late-mail watch on three made-up late mails (screen on the whole time), then one on
     * time, under a test account; the late alert must appear and then clear. The screen time is put back.
     */
    static void testLate(Context c, android.os.Handler h) {
        final long saved = screenOnSince;
        final String acct = "healthtest@example.invalid";
        final long now = System.currentTimeMillis();
        screenOnSince = now - 60L * 60 * 1000;
        Keeper.prefs(c).edit().remove(P_NEWEST_WHEN + acct).apply();
        for (int m = 15; m >= 13; m--) onMailShown(c, acct, now - m * 60L * 1000);
        h.postDelayed(() -> {
            onMailShown(c, acct, System.currentTimeMillis() - 30_000);
            screenOnSince = saved;
            Log.i(Keeper.TAG, "health test: late mail done (alert shown, then cleared by an on-time mail)");
        }, 15_000);
    }

    /** Makes the last seen Gmail Go version look different, then runs a guard pass: an update must be found. */
    static void testUpdate(Context c, NotificationListenerService s) {
        SharedPreferences p = Keeper.prefs(c);
        String fp = p.getString(P_UPDATE_FP, null);
        if (fp == null) {
            guardPass(c, s); // stores the first fingerprint
            fp = p.getString(P_UPDATE_FP, "");
        }
        p.edit().putString(P_UPDATE_FP, fp.replaceAll("\\|go -?\\d+", "|go 0")).apply();
        guardPass(c, s);
    }

    /** Two made-up helper failures (the alert must show), then a success after 15 s (it must clear). */
    static void testHelper(Context c, android.os.Handler h) {
        helperResult(c, false, "TEST: test only, nothing is wrong");
        helperResult(c, false, "TEST: test only, nothing is wrong");
        h.postDelayed(() -> {
            helperResult(c, true, "TEST: success");
            Log.i(Keeper.TAG, "health test: helper alert shown and cleared");
        }, 15_000);
    }

    /** Shows the renewal-failure alert, then clears it as a successful renewal would. */
    static void testRenewalAlert(Context c, android.os.Handler h) {
        renewalFailed(c, "test only, nothing is wrong");
        h.postDelayed(() -> {
            renewalOk(c);
            Log.i(Keeper.TAG, "health test: renewal alert shown and cleared");
        }, 15_000);
    }

    // ---- alerts -------------------------------------------------------------------------------------

    /** Posts the alert once per distinct problem (no repeat every guard pass). */
    private static void alert(Context c, int id, String title, String text, String what) {
        SharedPreferences p = Keeper.prefs(c);
        if (what.equals(p.getString(P_ALERTED + id, null))) return;
        p.edit().putString(P_ALERTED + id, what).apply();
        Keeper.alert(c, id, title, text);
    }

    private static void clear(Context c, int id) {
        SharedPreferences p = Keeper.prefs(c);
        if (!p.contains(P_ALERTED + id)) return;
        p.edit().remove(P_ALERTED + id).apply();
        c.getSystemService(NotificationManager.class).cancel(id);
        Log.i(Keeper.TAG, "health: alert " + id + " cleared, the problem is gone");
    }
}
