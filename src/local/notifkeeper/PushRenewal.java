package local.notifkeeper;

import android.app.NotificationChannel;
import android.app.NotificationChannelGroup;
import android.app.NotificationManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.UserHandle;
import android.service.notification.NotificationListenerService;
import android.util.Log;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Keeps Gmail Go signed up for Google's new-mail pushes.
 *
 * Gmail Go is meant to renew its push sign-up (its Chime registration) for every account each time
 * its window opens. On GooglebookOS that renewal never runs: before renewing, Gmail Go deletes its old
 * rows from content://subscribedfeeds/feeds, a provider this Android does not have, and the exception
 * aborts the renewal for every account (Gmail Go logs "Failed to update Chime registration status").
 * Without renewals an account's sign-up can lapse. On 2026-12-14 one of my accounts had received no push for
 * days, so its mail only arrived with Gmail Go's slow scheduled sync, hours late and in batches.
 *
 * Gmail Go also renews the sign-up of every registered account, forced, when Android tells it that one
 * of its notification categories was switched off or on (NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED,
 * handled in Gmail Go's BlockStateChangedIntentHandler). Switching that account's notifications off and
 * on brought its pushes back on 2026-12-14. This class sends exactly that signal: it switches one Gmail
 * Go category that never shows anything you would see (Attachments, the download progress notice) off
 * for about a second and then back to exactly its previous setting. The mail categories are never
 * touched (the ghost link reacts only to those), and SettingsGuard skips the category while it is
 * briefly off, so it can never record it as switched off by you.
 *
 * When: once a day (from GuardJob), when the listener connects if the last renewal is over an hour
 * old, and when a Gmail Go mail shows up late (its email time is long before it was posted), which is
 * the sign that a push went missing.
 */
final class PushRenewal {
    /** Gmail Go's Attachments category: shows only while Gmail Go downloads an attachment. */
    static final String PREFERRED_CHANNEL = "^nc_~_z_gmail_attachments";
    /** Gmail Go's mail categories: "^nc_<n>_mail_<account>". Never used for the signal. */
    private static final String MAIL_CHANNEL_MARK = "_mail_";
    private static final long OFF_MS = 1500;
    /** SettingsGuard keeps ignoring the category this long after it is back on (late change callbacks). */
    private static final long GUARD_GRACE_MS = 4000;
    private static final long RESTORE_RETRY_MS = 1000;
    private static final int RESTORE_TRIES = 5;
    static final long DAILY_MS = 23L * 60 * 60 * 1000;
    private static final long ON_CONNECT_MIN_MS = 60L * 60 * 1000;
    private static final long LATE_MIN_GAP_MS = 30L * 60 * 1000;
    /** A mail posted this long after its email time is late (a push went missing, or the laptop slept). */
    static final long LATE_MAIL_MS = 10L * 60 * 1000;

    private static final String P_LAST = "push_renew_last";
    private static final String P_LAST_WHY = "push_renew_last_why";
    private static final String P_COUNT = "push_renew_count";
    private static final String P_PENDING_CHANNEL = "push_renew_pending_channel";
    private static final String P_PENDING_IMPORTANCE = "push_renew_pending_importance";

    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final Object LOCK = new Object();
    /** The category being switched right now, and until when SettingsGuard must leave it alone. */
    private static String pulsing;
    private static long pulsingUntil;
    private static boolean busy;

    private PushRenewal() {}

    /** True while the given Gmail Go category is part of a renewal signal (SettingsGuard skips it). */
    static boolean isPulsing(Context c, String channelId) {
        if (channelId == null) return false;
        synchronized (LOCK) {
            if (channelId.equals(pulsing) && System.currentTimeMillis() < pulsingUntil) return true;
        }
        // A renewal the process did not live to finish: the category stays ours until recover() runs.
        return channelId.equals(Keeper.prefs(c).getString(P_PENDING_CHANNEL, null));
    }

    /** Once a day, from GuardJob. */
    static void daily(NotificationListenerService s) {
        if (s == null) return;
        if (sinceLast(s) >= DAILY_MS) renew(s, "daily renewal", false);
    }

    /** The listener (re)connected: renew unless that was done within the last hour. */
    static void onConnected(NotificationListenerService s) {
        if (sinceLast(s) >= ON_CONNECT_MIN_MS) renew(s, "Keeper started", false);
    }

    /** A Gmail Go mail was posted long after its email time: its push probably went missing. */
    static void onLateMail(NotificationListenerService s, String account, long lateMs) {
        if (sinceLast(s) < LATE_MIN_GAP_MS) return;
        renew(s, "a mail for " + account + " arrived " + (lateMs / 60000) + " min late", false);
    }

    private static long sinceLast(Context c) {
        return System.currentTimeMillis() - Keeper.prefs(c).getLong(P_LAST, 0);
    }

    /**
     * After a restart: if a renewal was cut off while its category was switched off, put the category
     * back to its saved setting. Runs before SettingsGuard's first pass, which would otherwise take the
     * switched-off category for your own choice.
     */
    static void recover(NotificationListenerService s) {
        SharedPreferences p = Keeper.prefs(s);
        String id = p.getString(P_PENDING_CHANNEL, null);
        if (id == null) return;
        int importance = p.getInt(P_PENDING_IMPORTANCE, NotificationManager.IMPORTANCE_MIN);
        Log.w(Keeper.TAG, "push renewal: an earlier renewal did not finish; putting Gmail Go's category " + id + " back");
        if (restoreOnce(s, id, importance)) {
            p.edit().remove(P_PENDING_CHANNEL).remove(P_PENDING_IMPORTANCE).apply();
        }
    }

    /**
     * Sends Gmail Go the renewal signal. Returns false if it could not start (already running, Gmail Go
     * missing, no permission, or no suitable category).
     */
    static boolean renew(NotificationListenerService s, String why, boolean manual) {
        synchronized (LOCK) {
            if (busy) {
                Log.i(Keeper.TAG, "push renewal: already running, skipped (" + why + ")");
                return false;
            }
            busy = true;
        }
        boolean started = false;
        try {
            started = start(s, why, manual);
        } catch (RuntimeException e) {
            Log.w(Keeper.TAG, "push renewal: could not start (" + why + ")", e);
        } finally {
            if (!started) {
                synchronized (LOCK) {
                    busy = false;
                }
            }
        }
        return started;
    }

    private static boolean start(NotificationListenerService s, String why, boolean manual) {
        if (!GmailMirror.engineOk(s)) {
            Log.i(Keeper.TAG, "push renewal: Gmail Go is not the engine right now, skipped (" + why + ")");
            return false;
        }
        UserHandle user = Process.myUserHandle();
        List<NotificationChannel> channels;
        List<NotificationChannelGroup> groups;
        try {
            channels = s.getNotificationChannels(Keeper.GMAIL_GO, user);
            groups = s.getNotificationChannelGroups(Keeper.GMAIL_GO, user);
        } catch (SecurityException e) {
            Log.w(Keeper.TAG, "push renewal: not a companion app, cannot reach Gmail Go's categories (" + why + ")");
            HealthWatch.renewalFailed(s, "the Keeper lost its companion link to Gmail Go");
            return false;
        }
        NotificationChannel ch = pick(channels, groups);
        if (ch == null) {
            Log.w(Keeper.TAG, "push renewal: no Gmail Go category is free to send the signal with (" + why + ")");
            HealthWatch.renewalFailed(s, "no Gmail Go category was free to send the signal with");
            return false;
        }
        final String id = ch.getId();
        final int importance = ch.getImportance();
        long now = System.currentTimeMillis();
        synchronized (LOCK) {
            pulsing = id;
            pulsingUntil = now + OFF_MS + RESTORE_RETRY_MS * RESTORE_TRIES + GUARD_GRACE_MS;
        }
        // Written first (commit, not apply), so a crash while the category is off is repaired on restart.
        Keeper.prefs(s).edit().putString(P_PENDING_CHANNEL, id).putInt(P_PENDING_IMPORTANCE, importance).commit();
        try {
            ch.setImportance(NotificationManager.IMPORTANCE_NONE);
            s.updateNotificationChannel(Keeper.GMAIL_GO, user, ch);
        } catch (RuntimeException e) {
            Log.w(Keeper.TAG, "push renewal: could not switch Gmail Go's category " + id + " off (" + why + ")", e);
            // Nothing changed (or we cannot tell): make sure it is back as it was.
            restoreOnce(s, id, importance);
            Keeper.prefs(s).edit().remove(P_PENDING_CHANNEL).remove(P_PENDING_IMPORTANCE).apply();
            synchronized (LOCK) {
                pulsing = null;
            }
            HealthWatch.renewalFailed(s, "Android refused to change Gmail Go's category");
            return false;
        }
        Log.i(Keeper.TAG, "push renewal: signal sent to Gmail Go (category " + id + " off for "
                + OFF_MS + " ms), because: " + why);
        main.postDelayed(() -> restore(s, id, importance, why, manual, 1), OFF_MS);
        return true;
    }

    /** Attachments if it is on; otherwise any other Gmail Go category that is on and not a mail one. */
    private static NotificationChannel pick(List<NotificationChannel> channels, List<NotificationChannelGroup> groups) {
        Map<String, Boolean> blocked = new HashMap<>();
        for (NotificationChannelGroup g : groups) blocked.put(g.getId(), g.isBlocked());
        NotificationChannel fallback = null;
        for (NotificationChannel ch : channels) {
            String id = ch.getId();
            if (id == null || id.contains(MAIL_CHANNEL_MARK)) continue;
            if (ch.getImportance() == NotificationManager.IMPORTANCE_NONE) continue; // you switched it off: leave it
            if (ch.getGroup() != null && Boolean.TRUE.equals(blocked.get(ch.getGroup()))) continue;
            if (PREFERRED_CHANNEL.equals(id)) return ch;
            if (fallback == null) fallback = ch;
        }
        return fallback;
    }

    private static void restore(NotificationListenerService s, String id, int importance, String why,
            boolean manual, int attempt) {
        if (restoreOnce(s, id, importance)) {
            long now = System.currentTimeMillis();
            SharedPreferences p = Keeper.prefs(s);
            p.edit().remove(P_PENDING_CHANNEL).remove(P_PENDING_IMPORTANCE)
                    .putLong(P_LAST, now).putString(P_LAST_WHY, why)
                    .putInt(P_COUNT, p.getInt(P_COUNT, 0) + 1).apply();
            synchronized (LOCK) {
                pulsingUntil = now + GUARD_GRACE_MS;
                busy = false;
            }
            Log.i(Keeper.TAG, "push renewal: done, Gmail Go's category " + id + " is back to importance "
                    + importance + (manual ? " (manual)" : ""));
            HealthWatch.renewalOk(s);
            return;
        }
        if (attempt < RESTORE_TRIES) {
            main.postDelayed(() -> restore(s, id, importance, why, manual, attempt + 1), RESTORE_RETRY_MS);
            return;
        }
        // Still not back: keep the pending mark, so the next start puts it back (recover) and
        // SettingsGuard keeps treating it as ours instead of your choice.
        Log.w(Keeper.TAG, "push renewal: could not put Gmail Go's category " + id + " back after "
                + RESTORE_TRIES + " tries; it will be put back when the Keeper next starts");
        HealthWatch.renewalFailed(s, "Gmail Go's " + id + " category could not be switched back on");
        synchronized (LOCK) {
            busy = false;
        }
    }

    /** Sets the category back to the given importance, keeping every other setting as it is now. */
    private static boolean restoreOnce(NotificationListenerService s, String id, int importance) {
        try {
            UserHandle user = Process.myUserHandle();
            for (NotificationChannel ch : s.getNotificationChannels(Keeper.GMAIL_GO, user)) {
                if (!id.equals(ch.getId())) continue;
                if (ch.getImportance() == importance) return true;
                ch.setImportance(importance);
                s.updateNotificationChannel(Keeper.GMAIL_GO, user, ch);
                return true;
            }
            Log.w(Keeper.TAG, "push renewal: Gmail Go's category " + id + " no longer exists");
            return true; // nothing left to restore
        } catch (RuntimeException e) {
            Log.w(Keeper.TAG, "push renewal: putting Gmail Go's category " + id + " back failed", e);
            return false;
        }
    }

    /** For the Keeper's status screen and the debug log. */
    static String describe(Context c) {
        SharedPreferences p = Keeper.prefs(c);
        long last = p.getLong(P_LAST, 0);
        if (last == 0) return "never";
        return new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(new java.util.Date(last))
                + " (" + p.getString(P_LAST_WHY, "?") + "), " + p.getInt(P_COUNT, 0) + " in total";
    }
}
