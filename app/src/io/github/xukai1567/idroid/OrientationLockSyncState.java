// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.xukai1567.idroid;

/**
 * Pure state machine for bidirectional orientation-lock synchronization between
 * Android's system auto-rotate setting and iOS's SpringBoard orientation lock.
 *
 * <p>Android's setting is pushed to iOS when it changes (and once per boot, when the Home
 * Screen is up); iOS's own lock (Control Center) only moves the app's window. A push waits
 * for iOS to echo it: a report from before the command arrived is ignored for
 * {@link #PUSH_ECHO_WINDOW_MS}, and when that window ends without the echo, what iOS last
 * reported is taken ({@link #onEchoWindowExpired}); with no report at all, iOS's first one.
 *
 * <p>iPadOS locks the orientation SpringBoard shows, so a tablet's lock is set only once
 * SpringBoard shows the panel's: it is lifted first (a lock iPadOS holds may face another way)
 * and set again once iOS has confirmed the lift and the panel has re-sent its orientation (sent
 * again when it went while the lock still held). iPadOS's own lock is put back that way too
 * when SpringBoard starts again (a respring) and for an app process that finds the system
 * running.
 *
 * <p>Kept free of Android framework dependencies so host JVM tests can verify
 * every transition directly.
 */
final class OrientationLockSyncState {
    /** Android auto-rotate controls the activity (FULL_USER). */
    static final int MODE_FOLLOW_ANDROID = 0;
    /** Android auto-rotate is off, but iOS unlocked rotation (FULL_SENSOR). */
    static final int MODE_UNLOCKED_OVERRIDE = 1;
    /** Locked in portrait on iPhone (PORTRAIT). */
    static final int MODE_LOCKED_PORTRAIT = 2;
    /** iPadOS locked the orientation it shows: the window keeps its current one (LOCKED). */
    static final int MODE_LOCKED_CURRENT = 3;

    /**
     * idroid-installd answers a command from a helper process it starts for it, usually in
     * well under this; an answer that comes later still settles the push.
     */
    static final long PUSH_ECHO_WINDOW_MS = 3000L;
    /**
     * A tablet is locked this long after iOS confirmed its lock lifted, or, when it is not
     * upright, after the panel has (then) re-sent its orientation to SpringBoard (PanelView's
     * resync after the Home Screen appears, #1360): for SpringBoard to turn to the panel's
     * orientation.
     */
    static final long IPAD_ORIENTATION_SETTLE_MS = 1000L;
    /** The longest such a lock waits for the lift's confirmation and that re-send. */
    static final long IPAD_ORIENTATION_FALLBACK_MS = 8000L;

    static final class Decision {
        final int activityMode;
        final boolean shouldPush;
        final boolean pushLocked;
        final long pushDelayMs;
        /**
         * Unlock iPadOS now, ahead of the delayed lock: a lock it already holds (it keeps one
         * across a respring) may face another way than the panel, and would hold SpringBoard so.
         */
        final boolean unlockFirst;
        /**
         * Have the panel re-send its orientation now, ahead of the delayed lock: its resync
         * went while iPadOS's lock still held SpringBoard.
         */
        final boolean resyncFirst;

        Decision(int activityMode, boolean shouldPush, boolean pushLocked, long pushDelayMs, boolean unlockFirst) {
            this(activityMode, shouldPush, pushLocked, pushDelayMs, unlockFirst, false);
        }

        Decision(int activityMode, boolean shouldPush, boolean pushLocked, long pushDelayMs,
                 boolean unlockFirst, boolean resyncFirst) {
            this.activityMode = activityMode;
            this.shouldPush = shouldPush;
            this.pushLocked = pushLocked;
            this.pushDelayMs = pushDelayMs;
            this.unlockFirst = unlockFirst;
            this.resyncFirst = resyncFirst;
        }
    }

    private final boolean isPad;
    private boolean androidLocked;
    private boolean effectiveLocked;
    private boolean guestReady;
    // Android's setting on its way to iOS. Not sent: waiting for the Home Screen, for the
    // panel's orientation (awaitingOrientation) or its delay, or the last try failed.
    private boolean hasPendingPush;
    private boolean pendingPushLocked;
    private boolean pushSent;
    // A tablet lock waits for the panel's resync (awaitingOrientation) and for iOS to confirm
    // the lift ahead of it (awaitingLift); resyncedWhileLocked: the resync came first.
    private boolean awaitingOrientation;
    private boolean awaitingLift;
    private boolean resyncedWhileLocked;
    // The pending lock is iPadOS's own, put back facing the panel's way (respring, reattach):
    // the window keeps its orientation meanwhile, and Android's setting stays synced.
    private boolean restoringLock;
    // Sent: until when a report that differs is taken for one from before the command; 0 once
    // that window is over with no report at all (iOS's first report settles it).
    // Scheduled: until when it is due with its echo window. Unsent: 0.
    private long pendingPushDeadlineMs;

    OrientationLockSyncState(boolean isPad, boolean initialAndroidLocked) {
        this.isPad = isPad;
        onFreshBoot(initialAndroidLocked);
    }

    static int parseReport(String text) {
        if (text == null) return -1;
        String trimmed = text.trim();
        if ("1".equals(trimmed)) return 1;
        if ("0".equals(trimmed)) return 0;
        return -1;
    }

    int activityMode() {
        if (!effectiveLocked) {
            return androidLocked ? MODE_UNLOCKED_OVERRIDE : MODE_FOLLOW_ANDROID;
        }
        if (!isPad) {
            return MODE_LOCKED_PORTRAIT;
        }
        // Until Android's lock has reached iPadOS, the window takes Android's own rotation (a
        // tablet that boots in landscape, #1360). Then it keeps the one iPadOS locked: Android's
        // rotation button must not turn the window away from it.
        return hasPendingPush && !restoringLock ? MODE_FOLLOW_ANDROID : MODE_LOCKED_CURRENT;
    }

    boolean hasPendingPush() {
        return hasPendingPush;
    }

    /** When the pending push's echo window ends (uptime ms), or 0 when none is under way. */
    long pendingDeadlineMs() {
        return hasPendingPush ? pendingPushDeadlineMs : 0L;
    }

    /**
     * Android's setting as iOS has confirmed it for this boot (1 locked, 0 not), or -1 while
     * a push is pending. Kept beside the guest's report, so an app process that finds the
     * system running can tell iOS's own lock from a change Android made meanwhile.
     */
    int syncedAndroid() {
        return hasPendingPush && !restoringLock ? -1 : (androidLocked ? 1 : 0);
    }

    Decision onFreshBoot(boolean currentAndroidLocked) {
        guestReady = false;
        androidLocked = currentAndroidLocked;
        setPending(currentAndroidLocked);
        return noPush();
    }

    /**
     * A system an earlier app process booted: `syncedAndroid` is what that process last
     * recorded (syncedAndroid(), -1 for none), `guestReport` iOS's lock as it says.
     */
    Decision onReattach(boolean currentAndroidLocked, int syncedAndroid, int guestReport) {
        if (syncedAndroid == -1 || guestReport == -1 || (syncedAndroid == 1) != currentAndroidLocked) {
            // Never synced for this boot, iOS has said nothing, or Android's setting changed
            // while no app process watched it: Android's setting goes to iOS.
            return onFreshBoot(currentAndroidLocked);
        }
        guestReady = false;
        androidLocked = currentAndroidLocked;
        clearPending();
        effectiveLocked = guestReport == 1;  // what iOS has, Control Center's choice included
        // Which way iPadOS's lock faces is not known here, and the window may face another
        // (it took Android's rotation before this): the lock is put back facing the window's
        // way once the Home Screen is seen.
        if (isPad && effectiveLocked) setRestore();
        return noPush();
    }

    Decision onResumeRunning(boolean currentAndroidLocked, int currentGuestReport,
                             boolean orientationSettled, long nowMs) {
        if (currentAndroidLocked != androidLocked) {
            return onAndroidChanged(currentAndroidLocked, orientationSettled, nowMs);
        }
        if (hasPendingPush) {
            if (pushSent) {
                if (currentGuestReport != -1 && currentGuestReport == (pendingPushLocked ? 1 : 0)) {
                    confirm();
                    return noPush();
                }
                if (nowMs < pendingPushDeadlineMs) return noPush();  // still on its way
                if (currentGuestReport != -1) return settleSent(currentGuestReport);  // iOS's own state
                // iOS has said nothing: sent again.
            }
            return guestReady ? push(nowMs, orientationSettled) : noPush();
        }
        if (currentGuestReport != -1) effectiveLocked = currentGuestReport == 1;
        return noPush();
    }

    Decision onAndroidChanged(boolean currentAndroidLocked, boolean orientationSettled, long nowMs) {
        if (currentAndroidLocked == androidLocked) {
            return noPush();  // not a change: iOS's own choice stays
        }
        androidLocked = currentAndroidLocked;
        setPending(currentAndroidLocked);
        return guestReady ? push(nowMs, orientationSettled) : noPush();
    }

    Decision onHomeReady(boolean orientationSettled, long nowMs) {
        guestReady = true;
        if (!hasPendingPush) {
            // SpringBoard has started again (a respring) upright, and the panel is about to
            // turn it (#1360): iPadOS's lock would hold it upright. It is put back once
            // SpringBoard has turned.
            if (!isPad || !effectiveLocked || orientationSettled) return noPush();
            setRestore();
        }
        return push(nowMs, orientationSettled);
    }

    /** The panel re-sent its orientation to SpringBoard: a lock waiting for it follows. */
    Decision onOrientationSettled(long nowMs) {
        if (!hasPendingPush || !awaitingOrientation) {
            return noPush();
        }
        awaitingOrientation = false;
        if (awaitingLift) {
            resyncedWhileLocked = true;  // SpringBoard may not have turned: sent again after the lift
            return noPush();
        }
        return lockAfterSettle(nowMs, false);
    }

    Decision onGuestReport(boolean guestLocked, long nowMs) {
        if (hasPendingPush && !pushSent && awaitingLift && !guestLocked) {
            // iOS confirms the lift ahead of a tablet lock: once SpringBoard faces the panel's
            // way, the lock follows (with another resync when the last went while it held).
            awaitingLift = false;
            if (awaitingOrientation) return noPush();
            boolean resync = resyncedWhileLocked;
            resyncedWhileLocked = false;
            return lockAfterSettle(nowMs, resync);
        }
        if (hasPendingPush) {
            if (pushSent && guestLocked == pendingPushLocked) {
                confirm();
                return noPush();
            }
            // Before the command went (the Home Screen's first report, the echo of an unlock
            // ahead of a lock), or a report from before it arrived. After its window (or the
            // first report after a window that ended with none), iOS's own.
            if (!pushSent || nowMs < pendingPushDeadlineMs) {
                return noPush();
            }
            clearPending();
        }
        effectiveLocked = guestLocked;
        return noPush();
    }

    /**
     * The pending push's echo window has ended without its echo: take what iOS last reported
     * (`guestReport`). With no report at all, iOS's first one settles it (an answer may come
     * late), and the next Home Screen or resume sends it again; an unsent push waits for those.
     */
    Decision onEchoWindowExpired(int guestReport, long nowMs) {
        if (!hasPendingPush || pendingPushDeadlineMs == 0L || nowMs < pendingPushDeadlineMs) {
            return noPush();
        }
        if (!pushSent) {
            onPushFailed();
            return noPush();
        }
        if (guestReport == -1) {
            pendingPushDeadlineMs = 0L;  // sent, its window over: any report now is iOS's answer
            return noPush();
        }
        return settleSent(guestReport);
    }

    /** A sent push whose echo window is over, with iOS's report: its echo, or iOS's own choice. */
    private Decision settleSent(int guestReport) {
        if (guestReport == (pendingPushLocked ? 1 : 0)) {
            confirm();
        } else {
            clearPending();
            effectiveLocked = guestReport == 1;
        }
        return noPush();
    }

    /** The pending push's command was written to iOS at `nowMs`. */
    void onPushSent(long nowMs) {
        pushSent = true;
        clearWaits();
        pendingPushDeadlineMs = nowMs + PUSH_ECHO_WINDOW_MS;
    }

    /** The pending push did not reach iOS: it is sent again on the next Home Screen or resume. */
    void onPushFailed() {
        if (!hasPendingPush) return;
        pushSent = false;
        clearWaits();
        pendingPushDeadlineMs = 0L;
    }

    private Decision push(long nowMs, boolean orientationSettled) {
        pushSent = false;
        clearWaits();
        if (isPad && pendingPushLocked) {
            // Lifted now, set once iOS has confirmed the lift and, when the panel is not
            // upright, the panel has re-sent its orientation; at the latest at the fallback.
            awaitingLift = true;
            awaitingOrientation = !orientationSettled;
            pendingPushDeadlineMs = nowMs + IPAD_ORIENTATION_FALLBACK_MS + PUSH_ECHO_WINDOW_MS;
            return new Decision(activityMode(), true, true, IPAD_ORIENTATION_FALLBACK_MS, true);
        }
        pendingPushDeadlineMs = nowMs + PUSH_ECHO_WINDOW_MS;
        return new Decision(activityMode(), true, pendingPushLocked, 0L, false);
    }

    /** A tablet lock whose lift and resync are done: set after the settle time. */
    private Decision lockAfterSettle(long nowMs, boolean resyncFirst) {
        pendingPushDeadlineMs = nowMs + IPAD_ORIENTATION_SETTLE_MS + PUSH_ECHO_WINDOW_MS;
        return new Decision(activityMode(), true, pendingPushLocked, IPAD_ORIENTATION_SETTLE_MS, false, resyncFirst);
    }

    private void clearWaits() {
        awaitingOrientation = false;
        awaitingLift = false;
        resyncedWhileLocked = false;
    }

    private void setPending(boolean locked) {
        effectiveLocked = locked;
        hasPendingPush = true;
        pendingPushLocked = locked;
        pushSent = false;
        clearWaits();
        restoringLock = false;
        pendingPushDeadlineMs = 0L;
    }

    /** iPadOS's own lock (effectiveLocked) is to be set again, facing the panel's way. */
    private void setRestore() {
        hasPendingPush = true;
        pendingPushLocked = true;
        pushSent = false;
        clearWaits();
        restoringLock = true;
        pendingPushDeadlineMs = 0L;
    }

    private void confirm() {
        effectiveLocked = pendingPushLocked;
        clearPending();
    }

    private void clearPending() {
        hasPendingPush = false;
        pushSent = false;
        clearWaits();
        restoringLock = false;
        pendingPushDeadlineMs = 0L;
    }

    private Decision noPush() {
        return new Decision(activityMode(), false, false, 0L, false);
    }
}
