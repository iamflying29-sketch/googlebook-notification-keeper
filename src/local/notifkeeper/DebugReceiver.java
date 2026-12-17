package local.notifkeeper;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.service.notification.StatusBarNotification;
import android.util.Log;

/**
 * Test trigger for the Gmail helper, usable only from adb (the receiver requires the DUMP
 * permission, which apps don't have): does exactly what tapping a Gmail notification (or its Reply
 * button) does, for an email that's already in the mailbox.
 *
 *   adb shell am broadcast -n local.notifkeeper/.DebugReceiver --es account A --es sender S
 *       --es subject T [--es address ADDR] [--es do open|reply|delete|read] [--el when MILLIS]
 *   adb shell am broadcast -n local.notifkeeper/.DebugReceiver --ez windows true   (logs the windows it sees)
 *   adb shell am broadcast -n local.notifkeeper/.DebugReceiver --ez renewpush true (renews Gmail Go's push
 *       sign-up now, see PushRenewal)
 *   adb shell am broadcast -n local.notifkeeper/.DebugReceiver --ez healthcheck true (runs the self-check now)
 *   adb shell am broadcast -n local.notifkeeper/.DebugReceiver --es healthtest late|update|renewalfail|helper
 *       (runs the real HealthWatch checks on made-up input; each alert clears itself after 15 s)
 */
public class DebugReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        if (i.getBooleanExtra("healthcheck", false)) {
            // The Gmail Ghost app sends this after it gave a permission back, so a stale alert clears at once.
            HealthWatch.selfCheck(c.getApplicationContext(), KeeperListener.current);
            return;
        }
        if (i.getStringExtra("healthtest") != null) {
            String what = i.getStringExtra("healthtest");
            android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
            if ("late".equals(what)) HealthWatch.testLate(c.getApplicationContext(), h);
            else if ("update".equals(what)) HealthWatch.testUpdate(c.getApplicationContext(), KeeperListener.current);
            else if ("renewalfail".equals(what)) HealthWatch.testRenewalAlert(c.getApplicationContext(), h);
            else if ("helper".equals(what)) HealthWatch.testHelper(c.getApplicationContext(), h);
            else Log.i(Keeper.TAG, "healthtest: late, update, renewalfail or helper");
            return;
        }
        if (i.getBooleanExtra("renewpush", false)) {
            KeeperListener l = KeeperListener.current;
            if (l == null) { Log.i(Keeper.TAG, "renewpush: listener not connected"); return; }
            Log.i(Keeper.TAG, "renewpush: last renewal " + PushRenewal.describe(c));
            PushRenewal.renew(l, "manual test", true);
            return;
        }
        if (i.hasExtra("readprobe")) {
            KeeperListener l = KeeperListener.current;
            if (l == null) { Log.i(Keeper.TAG, "readprobe: listener not connected"); return; }
            GmailMirror.probe(l, i.getStringExtra("readprobe"));
            return;
        }
        if (i.getStringExtra("probe") != null) {
            WebGmailHelper.probe(i.getStringExtra("probe"));
            return;
        }
        if (i.getBooleanExtra("windows", false)) {
            WebGmailHelper.logWindows();
            return;
        }

        if (i.getBooleanExtra("dumpgo", false)) {
            KeeperListener l = KeeperListener.current;
            if (l == null) { Log.i(Keeper.TAG, "dumpgo: listener not connected"); return; }
            java.util.List<StatusBarNotification> all = new java.util.ArrayList<>();
            try {
                for (StatusBarNotification x : l.getActiveNotifications()) if (Keeper.GMAIL_GO.equals(x.getPackageName())) all.add(x);
                StatusBarNotification[] sn = l.getSnoozedNotifications();
                if (sn != null) for (StatusBarNotification x : sn) if (Keeper.GMAIL_GO.equals(x.getPackageName())) all.add(x);
            } catch (RuntimeException e) { Log.w(Keeper.TAG, "dumpgo: " + e); return; }
            Log.i(Keeper.TAG, "dumpgo: " + all.size() + " Gmail Go notification(s)");
            for (StatusBarNotification x : all) {
                android.app.Notification n = x.getNotification();
                Log.i(Keeper.TAG, "dumpgo key=" + x.getKey() + " id=" + x.getId() + " posted=" + x.getPostTime() + " tag=" + x.getTag()
                        + " group=" + n.getGroup() + " shortcut=" + n.getShortcutId() + " sortKey=" + n.getSortKey());
                android.os.Bundle b = n.extras;
                for (String k : b.keySet()) {
                    Object v = b.get(k);
                    String sv = v instanceof Object[] ? java.util.Arrays.toString((Object[]) v) : String.valueOf(v);
                    if (sv.length() > 120) sv = sv.substring(0, 120) + "...";
                    Log.i(Keeper.TAG, "  extra " + k + " (" + (v == null ? "null" : v.getClass().getSimpleName()) + ") = " + sv);
                }
                scanUris("contentIntent", n.contentIntent);
                scanUris("deleteIntent", n.deleteIntent);
            }
            return;
        }
        if (i.hasExtra("query")) {
            // adb research probe: log the columns and first rows of a content URI
            // (adb shell am broadcast ... --es query <uri> [--es proj a,b] [--es sel ...] [--ei max N])
            String[] proj = i.hasExtra("proj") ? i.getStringExtra("proj").split(",") : null;
            int max = i.getIntExtra("max", 5);
            try (android.database.Cursor cur = c.getContentResolver().query(android.net.Uri.parse(i.getStringExtra("query")),
                    proj, i.getStringExtra("sel"), null, i.getStringExtra("sort"))) {
                if (cur == null) { Log.i(Keeper.TAG, "query: null cursor"); return; }
                Log.i(Keeper.TAG, "query: " + cur.getCount() + " rows; columns " + java.util.Arrays.toString(cur.getColumnNames()));
                int n = 0;
                while (cur.moveToNext() && n++ < max) {
                    StringBuilder sb = new StringBuilder();
                    for (int k = 0; k < cur.getColumnCount(); k++) {
                        String v;
                        try { v = cur.getType(k) == android.database.Cursor.FIELD_TYPE_BLOB ? "<blob>" : cur.getString(k); }
                        catch (RuntimeException e) { v = "<?>"; }
                        if (v != null && v.length() > 60) v = v.substring(0, 60) + "...";
                        sb.append(cur.getColumnName(k)).append('=').append(v).append(" | ");
                    }
                    Log.i(Keeper.TAG, "query row: " + sb);
                }
            } catch (RuntimeException e) {
                Log.w(Keeper.TAG, "query failed: " + e);
            }
            return;
        }
        if (i.hasExtra("counts")) {
            // adb test: log Gmail Go's unread counts for an account (adb shell am broadcast ... --es counts <address>)
            Log.i(Keeper.TAG, "go counts for " + i.getStringExtra("counts") + ": " + GoCounts.read(c, i.getStringExtra("counts")));
            return;
        }
        if (i.getBooleanExtra("hddetect", false)) {
            // adb recognition test (no card posted): checks the full "is this a Home Depot order email
            // from an email app" test with plain values, so any email app can be checked without a
            // real email (adb shell am broadcast -n local.notifkeeper/.DebugReceiver --ez hddetect true
            //    [--es pkg com.microsoft.office.outlook] [--es category email] [--es channel <id>]
            //    [--es address orders@homedepot.com] [--es sender "The Home Depot"]
            //    [--es subject "<subject>"]). With a subject it also logs whether that email is an order
            //    or sign-in email, the only kind that gets a card.
            Log.i(Keeper.TAG, "home depot recognize test: " + HomeDepotBridge.looksLikeHomeDepotEmail(
                    i.getStringExtra("pkg"), i.getStringExtra("category"), i.getStringExtra("channel"),
                    i.getStringExtra("address"), i.getStringExtra("sender")));
            if (i.hasExtra("subject")) {
                Log.i(Keeper.TAG, "home depot order or sign-in test: "
                        + HomeDepotBridge.isOrderOrSignIn(i.getStringExtra("subject")));
            }
            return;
        }
        if (i.hasExtra("hd")) {
            // adb test: post a Home Depot order notification without waiting for a real email
            // (adb shell am broadcast -n local.notifkeeper/.DebugReceiver --es hd "<subject>"
            //    [--es sender "The Home Depot"] [--es account you@gmail.com] [--es address noreply@homedepot.com]).
            // With an address or sender it also logs whether the Home Depot sender test matches.
            if (i.hasExtra("address") || i.hasExtra("sender")) {
                Log.i(Keeper.TAG, "home depot sender test: " + HomeDepotBridge.isHomeDepotSender(
                        i.getStringExtra("address"), i.getStringExtra("sender")));
            }
            HomeDepotBridge.showTest(c, i.getStringExtra("sender"), i.getStringExtra("hd"), i.getStringExtra("account"));
            return;
        }
        if (i.hasExtra("hdclear")) {
            // adb test cleanup: remove any Home Depot test notifications (adb ... --ez hdclear true).
            HomeDepotBridge.clearTests(c);
            return;
        }
        if ("markread".equals(i.getStringExtra("ghost"))) {
            // Test the ghost Mark-as-read path: send it both ways, exactly as the button does.
            GhostReceiver.markReadNow(c, i.getStringExtra("account"), i.getStringExtra("address"),
                    i.getStringExtra("subject"), i.getLongExtra("when", 0), null);
            return;
        }
        String subject = i.getStringExtra("subject");
        String sender = i.getStringExtra("sender");
        String account = i.getStringExtra("account");
        String what = i.getStringExtra("do");
        WebGmailHelper.Kind kind;
        try {
            kind = WebGmailHelper.Kind.valueOf(what == null ? "OPEN" : what.toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            Log.w(Keeper.TAG, "test trigger: unknown action " + what + " (use open, reply, delete, read or inbox)");
            return;
        }
        String url = GmailMirror.inboxUrl(account);
        Log.i(Keeper.TAG, "test trigger: " + kind + " in the web Gmail");
        WebGmailHelper.start(kind, subject, sender, i.getStringExtra("address"), account, i.getLongExtra("when", 0), url, null);
        if (!WebGmailHelper.isRunning()) GmailMirror.openWebGmail(c, url);
    }

    private static void scanUris(String label, android.app.PendingIntent pi) {
        if (pi == null) return;
        try {
            // PendingIntent hides its Intent; its creatorPackage and toString sometimes reveal the target.
            Log.i(Keeper.TAG, "  " + label + " -> " + pi + " creator=" + pi.getCreatorPackage());
        } catch (RuntimeException e) {
            // ignore
        }
    }
}
