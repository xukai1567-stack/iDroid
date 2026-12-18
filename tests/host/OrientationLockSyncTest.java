// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.xukai1567.idroid;

/**
 * Host JVM unit tests for OrientationLockSyncState bidirectional synchronization.
 */
public final class OrientationLockSyncTest {
    private static final long ECHO = OrientationLockSyncState.PUSH_ECHO_WINDOW_MS;
    private static final long SETTLE = OrientationLockSyncState.IPAD_ORIENTATION_SETTLE_MS;
    private static final long FALLBACK = OrientationLockSyncState.IPAD_ORIENTATION_FALLBACK_MS;
    private static final int FOLLOW = OrientationLockSyncState.MODE_FOLLOW_ANDROID;
    private static final int OVERRIDE = OrientationLockSyncState.MODE_UNLOCKED_OVERRIDE;
    private static final int PORTRAIT = OrientationLockSyncState.MODE_LOCKED_PORTRAIT;
    private static final int CURRENT = OrientationLockSyncState.MODE_LOCKED_CURRENT;

    private static int failures;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            System.err.println("FAIL: " + msg);
            failures++;
        } else {
            System.out.println("ok " + msg);
        }
    }

    private static boolean pushes(OrientationLockSyncState.Decision d, boolean locked, long delay, boolean unlockFirst) {
        return d.shouldPush && d.pushLocked == locked && d.pushDelayMs == delay && d.unlockFirst == unlockFirst
                && !d.resyncFirst;
    }

    /** A tablet lock released after the settle time with the panel's orientation sent again first. */
    private static boolean resyncsThenLocks(OrientationLockSyncState.Decision d) {
        return d.shouldPush && d.pushLocked && d.pushDelayMs == SETTLE && !d.unlockFirst && d.resyncFirst;
    }

    /** A system booted and synced: Android's setting confirmed by iOS at `now`. */
    private static OrientationLockSyncState synced(boolean pad, boolean androidLocked, long now) {
        OrientationLockSyncState s = new OrientationLockSyncState(pad, androidLocked);
        s.onFreshBoot(androidLocked);
        s.onHomeReady(true, now);
        s.onPushSent(now);
        s.onGuestReport(androidLocked, now + 50);
        return s;
    }

    private static void testColdBootPhone() {
        // Android auto-rotate OFF (locked): iPhone locks activity to portrait, pushes lock on HomeReady.
        OrientationLockSyncState s = new OrientationLockSyncState(false, true);
        OrientationLockSyncState.Decision boot = s.onFreshBoot(true);
        check(boot.activityMode == PORTRAIT && !boot.shouldPush,
                "phone cold boot locked uses MODE_LOCKED_PORTRAIT without pre-ready push");
        check(s.syncedAndroid() == -1, "nothing is recorded before iOS confirms");

        // SpringBoard's first report (its kept unlock) comes before the app saw the Home Screen.
        OrientationLockSyncState.Decision early = s.onGuestReport(false, 900L);
        check(early.activityMode == PORTRAIT && s.hasPendingPush(),
                "a report before the boot's push is not taken for iOS's choice");

        OrientationLockSyncState.Decision ready = s.onHomeReady(false, 1000L);
        check(pushes(ready, true, 0L, false), "phone pushes lock at once on HomeReady (no tablet wait)");
        s.onPushSent(1000L);
        check(s.pendingDeadlineMs() == 1000L + ECHO, "echo window starts when the command is written");

        OrientationLockSyncState.Decision echo = s.onGuestReport(true, 1100L);
        check(echo.activityMode == PORTRAIT && !s.hasPendingPush() && s.pendingDeadlineMs() == 0L,
                "phone locked echo clears pending push");
        check(s.syncedAndroid() == 1, "confirmed Android lock is recorded");

        // Android auto-rotate ON (unlocked): iPhone follows Android, pushes unlock on HomeReady.
        OrientationLockSyncState u = new OrientationLockSyncState(false, false);
        OrientationLockSyncState.Decision uBoot = u.onFreshBoot(false);
        check(uBoot.activityMode == FOLLOW && !uBoot.shouldPush,
                "phone cold boot unlocked uses MODE_FOLLOW_ANDROID");
        OrientationLockSyncState.Decision uReady = u.onHomeReady(false, 2000L);
        check(pushes(uReady, false, 0L, false), "phone cold boot unlocked pushes unlock on HomeReady");
    }

    private static void testPadLandscapeBootWaitsForOrientation() {
        // Continuous frames after HomeReady: the panel's resync comes ~1.8 s later.
        OrientationLockSyncState s = new OrientationLockSyncState(true, true);
        OrientationLockSyncState.Decision boot = s.onFreshBoot(true);
        check(boot.activityMode == FOLLOW && !boot.shouldPush,
                "iPad cold boot with Android locked keeps MODE_FOLLOW_ANDROID for landscape boot");

        OrientationLockSyncState.Decision ready = s.onHomeReady(false, 1000L);
        check(pushes(ready, true, FALLBACK, true) && ready.activityMode == FOLLOW,
                "landscape iPad unlocks first and holds the lock until the panel's orientation resync");
        check(s.pendingDeadlineMs() == 1000L + FALLBACK + ECHO, "held lock is due by its fallback");

        // The echo of the unlock ahead of the lock, and SpringBoard's kept lock, change nothing.
        s.onGuestReport(false, 1100L);
        s.onGuestReport(true, 1150L);
        check(s.hasPendingPush() && s.activityMode() == FOLLOW,
                "reports while the lock waits for the orientation resync are ignored");

        OrientationLockSyncState.Decision settled = s.onOrientationSettled(2800L);
        check(pushes(settled, true, SETTLE, false), "orientation resync releases the lock after its settle time");
        check(s.pendingDeadlineMs() == 2800L + SETTLE + ECHO, "released lock keeps its echo window after the delay");
        check(!s.onOrientationSettled(3000L).shouldPush, "a second resync (respring) does not push again");

        s.onPushSent(3800L);
        OrientationLockSyncState.Decision echo = s.onGuestReport(true, 3900L);
        check(!s.hasPendingPush() && echo.activityMode == CURRENT,
                "confirmed iPad lock keeps the window's current orientation");

        // Delayed first frame: no frames for 3 s, so the resync comes ~3.3 s after HomeReady.
        OrientationLockSyncState late = new OrientationLockSyncState(true, true);
        late.onFreshBoot(true);
        late.onHomeReady(false, 1000L);
        check(!late.onGuestReport(false, 1300L).shouldPush, "the lift's echo alone does not release the lock");
        OrientationLockSyncState.Decision lateSettled = late.onOrientationSettled(4300L);
        check(pushes(lateSettled, true, SETTLE, false), "late orientation resync still releases the lock");
    }

    private static void testPadSlowLift() {
        // The resync goes before iOS has confirmed the lift (its helper was slow): SpringBoard
        // may have stayed upright, so the panel's orientation is sent again before the lock.
        OrientationLockSyncState s = new OrientationLockSyncState(true, true);
        s.onFreshBoot(true);
        s.onHomeReady(false, 1000L);
        OrientationLockSyncState.Decision early = s.onOrientationSettled(1600L);
        check(!early.shouldPush && s.hasPendingPush() && s.pendingDeadlineMs() == 1000L + FALLBACK + ECHO,
                "a resync before the lift's confirmation keeps the lock (and its fallback) waiting");
        check(!s.onGuestReport(true, 1800L).shouldPush, "a report that iOS still holds a lock changes nothing");
        OrientationLockSyncState.Decision lifted = s.onGuestReport(false, 2900L);
        check(resyncsThenLocks(lifted) && lifted.activityMode == FOLLOW,
                "the lift's confirmation sends the orientation again and locks after the settle time");
        check(s.pendingDeadlineMs() == 2900L + SETTLE + ECHO, "that lock is due with its echo window");
        check(!s.onOrientationSettled(3000L).shouldPush, "a later resync does not push it twice");
        s.onPushSent(2900L + SETTLE);
        s.onGuestReport(true, 3000L + SETTLE);
        check(!s.hasPendingPush() && s.activityMode() == CURRENT, "and the lock is confirmed");

        // The same on a respring of a locked tablet.
        OrientationLockSyncState r = synced(true, true, 100L);
        r.onHomeReady(false, 5000L);
        r.onGuestReport(true, 5100L);  // SpringBoard's startup report: still locked
        r.onOrientationSettled(5600L);
        OrientationLockSyncState.Decision rl = r.onGuestReport(false, 6500L);
        check(resyncsThenLocks(rl) && rl.activityMode == CURRENT,
                "a respring's slow lift gets another resync too, the window kept");

        // No confirmation at all: the fallback still sends the lock.
        OrientationLockSyncState f = new OrientationLockSyncState(true, true);
        f.onFreshBoot(true);
        f.onHomeReady(false, 1000L);
        f.onOrientationSettled(1600L);
        f.onPushSent(1000L + FALLBACK);
        f.onGuestReport(true, 1100L + FALLBACK);
        check(!f.hasPendingPush() && f.activityMode() == CURRENT, "without the lift's echo the fallback lock goes");

        // A failed send forgets the waits: the retry lifts and waits again.
        OrientationLockSyncState x = new OrientationLockSyncState(true, true);
        x.onFreshBoot(true);
        x.onHomeReady(false, 1000L);
        x.onOrientationSettled(1600L);
        x.onPushFailed();
        OrientationLockSyncState.Decision retry = x.onResumeRunning(true, 1, false, 3000L);
        check(pushes(retry, true, FALLBACK, true), "a retried lock lifts again");
        check(!x.onGuestReport(false, 3200L).shouldPush, "and its echo waits for the new resync");
        check(pushes(x.onOrientationSettled(3600L), true, SETTLE, false), "which releases it without another");
    }

    private static void testPadLandscapeBootFallback() {
        OrientationLockSyncState s = new OrientationLockSyncState(true, true);
        s.onFreshBoot(true);
        s.onHomeReady(false, 1000L);
        // No resync ever came: the held push goes at its fallback.
        s.onPushSent(1000L + FALLBACK);
        check(!s.onOrientationSettled(1000L + FALLBACK + 100L).shouldPush,
                "a resync after the fallback lock does not push it twice");
        s.onGuestReport(true, 1000L + FALLBACK + 200L);
        check(!s.hasPendingPush() && s.activityMode() == CURRENT, "fallback lock confirms like any other");
    }

    private static void testPadOtherBoots() {
        OrientationLockSyncState portrait = new OrientationLockSyncState(true, true);
        portrait.onFreshBoot(true);
        OrientationLockSyncState.Decision ready = portrait.onHomeReady(true, 1000L);
        check(pushes(ready, true, FALLBACK, true) && ready.activityMode == FOLLOW,
                "upright iPad lifts any held lock first");
        OrientationLockSyncState.Decision lifted = portrait.onGuestReport(false, 1200L);
        check(pushes(lifted, true, SETTLE, false), "and locks the settle time after iOS confirmed the lift");
        check(portrait.pendingDeadlineMs() == 1200L + SETTLE + ECHO, "that lock is due with its echo window");

        OrientationLockSyncState unlocked = new OrientationLockSyncState(true, false);
        unlocked.onFreshBoot(false);
        OrientationLockSyncState.Decision unlock = unlocked.onHomeReady(false, 1000L);
        check(pushes(unlock, false, 0L, false), "landscape iPad pushes unlock at once (only a lock waits)");

        // Android turns auto-rotate on while the lock waits: the unlock goes at once.
        OrientationLockSyncState flip = new OrientationLockSyncState(true, true);
        flip.onFreshBoot(true);
        flip.onHomeReady(false, 1000L);
        OrientationLockSyncState.Decision on = flip.onAndroidChanged(false, false, 1500L);
        check(pushes(on, false, 0L, false) && on.activityMode == FOLLOW,
                "Android unlock replaces a waiting lock and is not held");
        check(!flip.onOrientationSettled(2000L).shouldPush, "the replaced lock is not released later");
    }

    private static void testLiveAndroidToggle() {
        // iPhone: unlocked -> locked -> unlocked.
        OrientationLockSyncState phone = synced(false, false, 100L);

        OrientationLockSyncState.Decision lock = phone.onAndroidChanged(true, true, 200L);
        check(pushes(lock, true, 0L, false) && lock.activityMode == PORTRAIT,
                "phone live Android lock pushes lock and uses MODE_LOCKED_PORTRAIT");
        phone.onPushSent(200L);
        phone.onGuestReport(true, 250L);

        OrientationLockSyncState.Decision unlock = phone.onAndroidChanged(false, true, 300L);
        check(pushes(unlock, false, 0L, false) && unlock.activityMode == FOLLOW,
                "phone live Android unlock pushes unlock and uses MODE_FOLLOW_ANDROID");

        // iPad: unlocked -> locked -> unlocked.
        OrientationLockSyncState pad = synced(true, false, 100L);

        OrientationLockSyncState.Decision padLock = pad.onAndroidChanged(true, true, 200L);
        check(pushes(padLock, true, FALLBACK, true) && padLock.activityMode == FOLLOW,
                "iPad live Android lock lifts first and follows Android until confirmed");
        OrientationLockSyncState.Decision padLifted = pad.onGuestReport(false, 230L);
        check(pad.hasPendingPush() && pushes(padLifted, true, SETTLE, false),
                "the echo of the unlock ahead of it releases the lock, and is not the lock's");
        pad.onPushSent(230L + SETTLE);
        pad.onGuestReport(true, 250L + SETTLE);
        check(pad.activityMode() == CURRENT, "iPad confirmed lock keeps the current orientation");

        OrientationLockSyncState.Decision padUnlock = pad.onAndroidChanged(false, true, 300L);
        check(pushes(padUnlock, false, 0L, false) && padUnlock.activityMode == FOLLOW,
                "iPad live Android unlock pushes unlock and uses MODE_FOLLOW_ANDROID");

        // A ContentObserver call without a change keeps iOS's own choice.
        OrientationLockSyncState same = synced(false, true, 100L);
        same.onGuestReport(false, 500L);
        OrientationLockSyncState.Decision spurious = same.onAndroidChanged(true, true, 600L);
        check(!spurious.shouldPush && spurious.activityMode == OVERRIDE,
                "an unchanged Android setting does not undo iOS's unlock");
    }

    private static void testIosToggles() {
        OrientationLockSyncState s = synced(false, true, 100L);
        OrientationLockSyncState.Decision d = s.onGuestReport(false, 500L);
        check(!d.shouldPush && d.activityMode == OVERRIDE,
                "iOS Control Center unlock while Android locked enables MODE_UNLOCKED_OVERRIDE without pushback");

        OrientationLockSyncState phone = synced(false, false, 100L);
        OrientationLockSyncState.Decision pd = phone.onGuestReport(true, 500L);
        check(!pd.shouldPush && pd.activityMode == PORTRAIT,
                "iOS Control Center lock on iPhone while Android unlocked locks activity to portrait");

        OrientationLockSyncState pad = synced(true, false, 100L);
        OrientationLockSyncState.Decision id = pad.onGuestReport(true, 500L);
        check(!id.shouldPush && id.activityMode == CURRENT,
                "iOS Control Center lock on iPad while Android unlocked freezes current orientation");
    }

    private static void testPadRelockAfterOverride() {
        // Android locked in landscape; iPadOS unlocked, turned to portrait, locked again.
        OrientationLockSyncState s = synced(true, true, 100L);
        check(s.activityMode() == CURRENT, "iPad boot lock confirmed: window keeps its orientation");
        OrientationLockSyncState.Decision unlock = s.onGuestReport(false, 500L);
        check(unlock.activityMode == OVERRIDE, "iPadOS unlock lets the window follow the sensor");
        // (The window turns to portrait under FULL_SENSOR.)
        OrientationLockSyncState.Decision relock = s.onGuestReport(true, 900L);
        check(!relock.shouldPush && relock.activityMode == CURRENT,
                "iPadOS relock keeps the window's current orientation instead of Android's saved one");

        // Android auto-rotate on, then off again: Android's lock is pushed and confirmed.
        s.onAndroidChanged(false, true, 1000L);
        s.onPushSent(1000L);
        s.onGuestReport(false, 1050L);
        OrientationLockSyncState.Decision off = s.onAndroidChanged(true, true, 2000L);
        check(pushes(off, true, FALLBACK, true) && off.activityMode == FOLLOW,
                "Android lock after the override follows Android's frozen rotation until confirmed");
        s.onPushSent(2000L + SETTLE);
        s.onGuestReport(true, 2050L + SETTLE);
        check(s.activityMode() == CURRENT, "then keeps the orientation iPadOS locked");
    }

    private static void testEchoWindow() {
        OrientationLockSyncState s = synced(false, false, 100L);

        // Push lock at t=200 (deadline = 200 + ECHO).
        s.onAndroidChanged(true, true, 200L);
        s.onPushSent(200L);
        OrientationLockSyncState.Decision stale = s.onGuestReport(false, 500L);
        check(stale.activityMode == PORTRAIT && s.hasPendingPush(),
                "stale in-flight unlock report is ignored during echo window");

        // Matching echo clears pending immediately, allowing an immediate subsequent CC unlock.
        s.onGuestReport(true, 600L);
        check(!s.hasPendingPush(), "matching echo clears pending push");
        OrientationLockSyncState.Decision ccUnlock = s.onGuestReport(false, 650L);
        check(ccUnlock.activityMode == OVERRIDE, "guest unlock right after confirmation echo takes effect immediately");

        // A report after the deadline is iOS's own.
        OrientationLockSyncState r = synced(false, false, 100L);
        r.onAndroidChanged(true, true, 1000L);
        r.onPushSent(1000L);
        OrientationLockSyncState.Decision expired = r.onGuestReport(false, 1000L + ECHO + 100L);
        check(!r.hasPendingPush() && expired.activityMode == OVERRIDE,
                "guest report after expired push deadline clears pending and adopts guest state");
    }

    private static void testEchoWindowExpiryWithoutReport() {
        // Lock confirmed and then unlocked in Control Center before the app read the file:
        // both events read "0", inside the echo window; no further report comes.
        OrientationLockSyncState s = synced(false, false, 100L);
        s.onAndroidChanged(true, true, 1000L);
        s.onPushSent(1000L);
        s.onGuestReport(false, 1100L);
        s.onGuestReport(false, 1110L);
        check(s.hasPendingPush() && s.activityMode() == PORTRAIT, "both reads are ignored inside the window");
        check(!s.onEchoWindowExpired(0, 2000L).shouldPush && s.hasPendingPush(),
                "reconciliation before the deadline changes nothing");
        OrientationLockSyncState.Decision expired = s.onEchoWindowExpired(0, 1000L + ECHO);
        check(!expired.shouldPush && !s.hasPendingPush() && expired.activityMode == OVERRIDE,
                "at the deadline iOS's last report (unlocked) is taken without another file event");
        OrientationLockSyncState.Decision resume = s.onResumeRunning(true, 0, true, 5000L);
        check(!resume.shouldPush && resume.activityMode == OVERRIDE,
                "resume does not push the obsolete lock again");
        check(s.syncedAndroid() == 1, "Android's setting stays recorded beside iOS's own choice");

        // The echo itself was missed: the last report matches and confirms.
        OrientationLockSyncState m = synced(false, false, 100L);
        m.onAndroidChanged(true, true, 1000L);
        m.onPushSent(1000L);
        m.onEchoWindowExpired(1, 1000L + ECHO);
        check(!m.hasPendingPush() && m.activityMode() == PORTRAIT, "a missed echo is confirmed at the deadline");

        // iOS never said anything: the push is kept to send again.
        OrientationLockSyncState n = new OrientationLockSyncState(false, true);
        n.onFreshBoot(true);
        n.onHomeReady(true, 1000L);
        n.onPushSent(1000L);
        n.onEchoWindowExpired(-1, 1000L + ECHO);
        check(n.hasPendingPush() && n.pendingDeadlineMs() == 0L, "no report at all keeps the push, with no timer");
        OrientationLockSyncState.Decision retry = n.onResumeRunning(true, -1, true, 9000L);
        check(pushes(retry, true, 0L, false), "and resume sends it again");
        OrientationLockSyncState.Decision again = n.onHomeReady(true, 9500L);
        check(pushes(again, true, 0L, false), "as does the next Home Screen");
    }

    private static void testLateAnswer() {
        // The helper answered after the echo window, with no report before it.
        OrientationLockSyncState s = new OrientationLockSyncState(false, true);
        s.onFreshBoot(true);
        s.onHomeReady(true, 1000L);
        s.onPushSent(1000L);
        s.onEchoWindowExpired(-1, 1000L + ECHO);
        OrientationLockSyncState.Decision late = s.onGuestReport(true, 1000L + ECHO + 2000L);
        check(!late.shouldPush && !s.hasPendingPush() && late.activityMode == PORTRAIT,
                "a late echo confirms the push");
        check(s.syncedAndroid() == 1, "and records Android's setting");
        OrientationLockSyncState.Decision cc = s.onGuestReport(false, 1000L + ECHO + 3000L);
        check(cc.activityMode == OVERRIDE, "a Control Center unlock after it takes effect");

        // The first report after a silent window is iOS's own choice when it differs.
        OrientationLockSyncState d = new OrientationLockSyncState(false, true);
        d.onFreshBoot(true);
        d.onHomeReady(true, 1000L);
        d.onPushSent(1000L);
        d.onEchoWindowExpired(-1, 1000L + ECHO);
        OrientationLockSyncState.Decision own = d.onGuestReport(false, 1000L + ECHO + 2000L);
        check(!d.hasPendingPush() && own.activityMode == OVERRIDE, "a late report that differs is iOS's own");
        OrientationLockSyncState.Decision relock = d.onGuestReport(true, 1000L + ECHO + 3000L);
        check(relock.activityMode == PORTRAIT, "and later Control Center changes are followed");

        // A late echo read only on resume.
        OrientationLockSyncState r = new OrientationLockSyncState(false, true);
        r.onFreshBoot(true);
        r.onHomeReady(true, 1000L);
        r.onPushSent(1000L);
        r.onEchoWindowExpired(-1, 1000L + ECHO);
        OrientationLockSyncState.Decision resumed = r.onResumeRunning(true, 1, true, 20000L);
        check(!resumed.shouldPush && !r.hasPendingPush(), "resume confirms a late echo in the file");
        OrientationLockSyncState o = new OrientationLockSyncState(false, true);
        o.onFreshBoot(true);
        o.onHomeReady(true, 1000L);
        o.onPushSent(1000L);
        o.onEchoWindowExpired(-1, 1000L + ECHO);
        OrientationLockSyncState.Decision taken = o.onResumeRunning(true, 0, true, 20000L);
        check(!taken.shouldPush && !o.hasPendingPush() && taken.activityMode == OVERRIDE,
                "resume takes a late report that differs as iOS's own");
    }

    private static void testPadRespring() {
        // Android locked, iPadOS's lock confirmed in landscape; SpringBoard restarts.
        OrientationLockSyncState s = synced(true, true, 100L);
        OrientationLockSyncState.Decision again = s.onHomeReady(false, 5000L);
        check(pushes(again, true, FALLBACK, true) && again.activityMode == CURRENT,
                "respring of a turned iPad lifts its lock, and the window keeps its orientation");
        check(s.syncedAndroid() == 1, "Android's setting stays recorded meanwhile");
        s.onGuestReport(false, 5100L);
        check(s.hasPendingPush() && s.activityMode() == CURRENT, "the lift's echo moves nothing");
        OrientationLockSyncState.Decision settled = s.onOrientationSettled(5600L);
        check(pushes(settled, true, SETTLE, false) && settled.activityMode == CURRENT,
                "the lock goes back once the panel has turned SpringBoard");
        s.onPushSent(5600L + SETTLE);
        s.onGuestReport(true, 5700L + SETTLE);
        check(!s.hasPendingPush() && s.activityMode() == CURRENT && s.syncedAndroid() == 1,
                "and is confirmed");

        // iPadOS's own lock (Android unlocked) is put back the same way.
        OrientationLockSyncState own = synced(true, false, 100L);
        own.onGuestReport(true, 500L);
        OrientationLockSyncState.Decision ownAgain = own.onHomeReady(false, 5000L);
        check(pushes(ownAgain, true, FALLBACK, true) && ownAgain.activityMode == CURRENT,
                "iPadOS's own lock is put back after a respring");
        check(own.syncedAndroid() == 0, "with Android's setting still recorded");

        // A lock that did not take: iOS's answer is followed.
        OrientationLockSyncState lost = synced(true, true, 100L);
        lost.onHomeReady(false, 5000L);
        lost.onGuestReport(false, 5100L);
        lost.onOrientationSettled(5600L);
        lost.onPushSent(5600L + SETTLE);
        lost.onEchoWindowExpired(0, 5600L + SETTLE + ECHO);
        check(!lost.hasPendingPush() && lost.activityMode() == OVERRIDE, "a lock iPadOS refused is not insisted on");

        // Upright, unlocked or iPhone: nothing to put back.
        OrientationLockSyncState upright = synced(true, true, 100L);
        check(!upright.onHomeReady(true, 5000L).shouldPush, "an upright iPad's respring pushes nothing");
        OrientationLockSyncState unlocked = synced(true, false, 100L);
        check(!unlocked.onHomeReady(false, 5000L).shouldPush, "an unlocked iPad's respring pushes nothing");
        OrientationLockSyncState phone = synced(false, true, 100L);
        check(!phone.onHomeReady(false, 5000L).shouldPush, "an iPhone's respring pushes nothing");

        // Android changes while the lock is being put back: Android's setting goes.
        OrientationLockSyncState flip = synced(true, true, 100L);
        flip.onHomeReady(false, 5000L);
        flip.onGuestReport(false, 5100L);
        OrientationLockSyncState.Decision on = flip.onAndroidChanged(false, false, 5200L);
        check(pushes(on, false, 0L, false) && on.activityMode == FOLLOW, "an Android unlock replaces it");
        check(!flip.onOrientationSettled(5600L).shouldPush, "and the lock is not set afterwards");
    }

    private static void testPushFailureRetry() {
        OrientationLockSyncState s = new OrientationLockSyncState(false, true);
        OrientationLockSyncState.Decision first = s.onHomeReady(true, 1000L);
        check(first.shouldPush && first.pushLocked, "initial HomeReady requests lock push");
        s.onPushFailed();
        check(s.hasPendingPush() && s.pendingDeadlineMs() == 0L, "onPushFailed retains pending push unsent");
        check(s.onGuestReport(false, 1200L).activityMode == PORTRAIT && s.hasPendingPush(),
                "reports while the push is unsent are ignored");

        OrientationLockSyncState.Decision retry = s.onHomeReady(true, 2000L);
        check(retry.shouldPush && retry.pushLocked, "subsequent HomeReady retries failed push");
    }

    private static void testResumeRunning() {
        // Unchanged Android setting preserves iOS override.
        OrientationLockSyncState s1 = synced(false, true, 100L);
        s1.onGuestReport(false, 200L);  // iOS unlocked -> MODE_UNLOCKED_OVERRIDE
        OrientationLockSyncState.Decision r1 = s1.onResumeRunning(true, 0, true, 500L);
        check(!r1.shouldPush && r1.activityMode == OVERRIDE,
                "resume with unchanged Android setting preserves iOS override");

        // Changed Android setting while away pushes new Android state to iOS.
        OrientationLockSyncState.Decision r2 = s1.onResumeRunning(false, 0, true, 600L);
        check(pushes(r2, false, 0L, false) && r2.activityMode == FOLLOW,
                "resume with changed Android setting pushes Android state to iOS");

        // A push still inside its echo window is left to arrive.
        s1.onPushSent(600L);
        OrientationLockSyncState.Decision r3 = s1.onResumeRunning(false, 0, true, 700L);
        check(!r3.shouldPush && !s1.hasPendingPush(), "resume confirms a push whose echo is in the file");

        // Interrupted held lock retries on resume, held again until the panel's resync.
        OrientationLockSyncState s2 = new OrientationLockSyncState(true, true);
        s2.onHomeReady(false, 100L);
        s2.onPushFailed();
        OrientationLockSyncState.Decision r4 = s2.onResumeRunning(true, 0, false, 500L);
        check(pushes(r4, true, FALLBACK, true), "resume retries an interrupted lock, held for the resync");
        OrientationLockSyncState s3 = new OrientationLockSyncState(true, true);
        s3.onHomeReady(false, 100L);
        s3.onPushFailed();
        OrientationLockSyncState.Decision r5 = s3.onResumeRunning(true, 1, true, 500L);
        check(pushes(r5, true, FALLBACK, true), "an unsent lock is sent (lifted first) even when iOS already reports locked");
    }

    private static void testReattach() {
        // A new app process finds iOS running with Control Center's unlock (Android still locked).
        OrientationLockSyncState s = new OrientationLockSyncState(false, true);
        OrientationLockSyncState.Decision keep = s.onReattach(true, 1, 0);
        check(!keep.shouldPush && !s.hasPendingPush() && keep.activityMode == OVERRIDE,
                "reattach keeps iOS's override when Android's setting is unchanged");
        check(!s.onHomeReady(true, 1000L).shouldPush, "and the Home Screen already up pushes nothing");

        // Android's setting changed while no app process ran.
        OrientationLockSyncState c = new OrientationLockSyncState(false, false);
        OrientationLockSyncState.Decision changed = c.onReattach(false, 1, 1);
        check(!changed.shouldPush && c.hasPendingPush() && changed.activityMode == FOLLOW,
                "reattach after an Android change prepares Android's setting for iOS");
        check(pushes(c.onHomeReady(true, 1000L), false, 0L, false), "and pushes it when the Home Screen is seen");

        // Nothing recorded for this boot, or nothing from iOS: Android's setting is pushed.
        OrientationLockSyncState none = new OrientationLockSyncState(false, true);
        none.onReattach(true, -1, 0);
        check(none.hasPendingPush(), "reattach without a record seeds Android's setting");
        OrientationLockSyncState silent = new OrientationLockSyncState(false, true);
        silent.onReattach(true, 1, -1);
        check(silent.hasPendingPush(), "reattach without iOS's report seeds Android's setting");

        // iPad locked by iPadOS (Android locked in landscape; unlocked, turned, locked again in
        // Control Center). The new window took Android's rotation, which may not be the one
        // iPadOS locked: the lock is put back facing the window's way.
        OrientationLockSyncState pad = new OrientationLockSyncState(true, true);
        OrientationLockSyncState.Decision padKeep = pad.onReattach(true, 1, 1);
        check(!padKeep.shouldPush && padKeep.activityMode == CURRENT && pad.syncedAndroid() == 1,
                "reattached iPad lock keeps the window as it is");
        OrientationLockSyncState.Decision padHome = pad.onHomeReady(false, 1000L);
        check(pushes(padHome, true, FALLBACK, true) && padHome.activityMode == CURRENT,
                "and lifts iPadOS's lock until the panel has turned SpringBoard");
        pad.onGuestReport(false, 1200L);
        OrientationLockSyncState.Decision padSettled = pad.onOrientationSettled(1400L);
        check(pushes(padSettled, true, SETTLE, false), "then sets it facing the window's way");
        pad.onPushSent(1400L + SETTLE);
        pad.onGuestReport(true, 1500L + SETTLE);
        check(!pad.hasPendingPush() && pad.activityMode() == CURRENT, "which iPadOS confirms");

        OrientationLockSyncState upright = new OrientationLockSyncState(true, false);
        upright.onReattach(false, 0, 1);
        check(pushes(upright.onHomeReady(true, 1000L), true, FALLBACK, true),
                "an upright reattached iPad lifts the lock too: SpringBoard may face another way");
        check(pushes(upright.onGuestReport(false, 1300L), true, SETTLE, false),
                "and sets it once iOS confirmed the lift (no resync upright)");
        OrientationLockSyncState padOpen = new OrientationLockSyncState(true, true);
        padOpen.onReattach(true, 1, 0);
        check(!padOpen.hasPendingPush() && !padOpen.onHomeReady(false, 1000L).shouldPush,
                "an unlocked reattached iPad pushes nothing");
    }

    private static void testParseReport() {
        check(OrientationLockSyncState.parseReport("0") == 0, "parse '0' -> 0");
        check(OrientationLockSyncState.parseReport("1") == 1, "parse '1' -> 1");
        check(OrientationLockSyncState.parseReport("0\n") == 0, "parse '0\\n' -> 0");
        check(OrientationLockSyncState.parseReport("1\n") == 1, "parse '1\\n' -> 1");
        check(OrientationLockSyncState.parseReport("") == -1, "parse '' -> -1");
        check(OrientationLockSyncState.parseReport(null) == -1, "parse null -> -1");
        check(OrientationLockSyncState.parseReport("2") == -1, "parse '2' -> -1");
        check(OrientationLockSyncState.parseReport("abc") == -1, "parse 'abc' -> -1");
    }

    public static void main(String[] args) {
        testColdBootPhone();
        testPadLandscapeBootWaitsForOrientation();
        testPadLandscapeBootFallback();
        testPadSlowLift();
        testPadOtherBoots();
        testLiveAndroidToggle();
        testIosToggles();
        testPadRelockAfterOverride();
        testEchoWindow();
        testEchoWindowExpiryWithoutReport();
        testLateAnswer();
        testPadRespring();
        testPushFailureRetry();
        testResumeRunning();
        testReattach();
        testParseReport();
        if (failures != 0) {
            System.err.println(failures + " OrientationLockSyncTest failure(s)");
            System.exit(1);
        }
        System.out.println("OrientationLockSyncTest: ok");
    }
}
