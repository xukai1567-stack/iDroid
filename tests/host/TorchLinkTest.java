// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.xukai1567.idroid;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Host JVM unit tests for TorchLinkState ownership and TorchCallback ordering.
 */
public final class TorchLinkTest {
    private static int failures;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            System.err.println("FAIL: " + msg);
            failures++;
        }
    }

    private static TorchLinkState newFlashState(int maxStrength) {
        TorchLinkState s = new TorchLinkState();
        s.configureHardware(true, maxStrength);
        return s;
    }

    private static int statusFlags(TorchLinkState s) {
        return ByteBuffer.wrap(s.encodeStatus()).order(ByteOrder.LITTLE_ENDIAN).getInt(4);
    }

    private static float statusLevel(TorchLinkState s) {
        return ByteBuffer.wrap(s.encodeStatus()).order(ByteOrder.LITTLE_ENDIAN).getFloat(12);
    }

    // Delayed OFF from an earlier local OFF arrives BEFORE the new ON's barrier,
    // and the new ON's callback arrives AFTER the barrier: ownership and published ON status
    // must both survive without emitting a stale OFF.
    private static void testDelayedOffBeforeBarrierAndOnAfter() {
        TorchLinkState s = newFlashState(5);
        long e1 = s.onLocalOnSucceeded(3);
        check(s.onTorchModeChanged(true, 3), "initial ON callback publishes");
        s.onOwnershipBarrier(e1);
        check(s.isOwnedOn(), "initial ON should be owned");

        boolean expectOff = s.beginLocalOff(true);
        check(expectOff, "local OFF from ON should expect OFF callback");
        s.finishLocalOff();
        check(!s.isOwnedOn(), "OFF should clear ownership");

        long e2 = s.onLocalOnSucceeded(4);
        check(s.isOwnedOn(), "second ON should claim ownership");
        check((statusFlags(s) & TorchLinkState.FLAG_ON) != 0 &&
                Math.abs(statusLevel(s) - 0.8f) < 1e-6f,
                "second ON publishes ON at level 0.8");

        // Delayed OFF from the earlier OFF arrives before the barrier and must be suppressed.
        check(!s.onTorchModeChanged(false, 0),
                "delayed local OFF before barrier must not publish stale OFF");
        check(s.isOn() && s.strength() == 4,
                "suppressed delayed OFF must preserve ON state");
        check((statusFlags(s) & TorchLinkState.FLAG_ON) != 0 &&
                Math.abs(statusLevel(s) - 0.8f) < 1e-6f,
                "encoded status must remain ON after suppressed delayed OFF");
        // Barrier runs before the second ON's callback reaches the Handler.
        s.onOwnershipBarrier(e2);
        check(s.isOwnedOn(), "delayed local OFF before barrier must not clear ownership");

        // Second ON callback arrives after the barrier.
        check(s.onTorchModeChanged(true, 4), "second ON callback should publish");
        check(s.isOn() && s.strength() == 4, "second ON callback should update state");
        check(s.isOwnedOn(), "ownership must remain set after second ON callback");

        int release = s.beginReleaseIfOwned(true, true);
        check(release == TorchLinkState.RELEASE_OFF_EXPECT_CB,
                "release after delayed OFF/ON must turn LED off");
    }

    // Delayed OFF from an earlier local OFF arrives AFTER the new ON's barrier,
    // followed by the new ON callback: ownership and published ON status must still survive.
    private static void testDelayedOffAfterBarrierAndOnAfter() {
        TorchLinkState s = newFlashState(5);
        long e1 = s.onLocalOnSucceeded(2);
        check(s.onTorchModeChanged(true, 2), "initial ON callback publishes");
        s.onOwnershipBarrier(e1);

        check(s.beginLocalOff(true), "OFF from ON expects callback");
        s.finishLocalOff();
        long e2 = s.onLocalOnSucceeded(5);

        // Barrier runs immediately before either binder callback arrives.
        s.onOwnershipBarrier(e2);
        check(!s.onTorchModeChanged(false, 0),
                "delayed local OFF after barrier must not publish stale OFF");
        check(s.isOwnedOn() && s.isOn() && s.strength() == 5,
                "delayed local OFF after barrier must keep ownership and ON state");
        check((statusFlags(s) & TorchLinkState.FLAG_ON) != 0 &&
                Math.abs(statusLevel(s) - 1.0f) < 1e-6f,
                "encoded status must stay ON after delayed local OFF");

        check(s.onTorchModeChanged(true, 5), "second ON callback should publish");
        check(s.isOwnedOn() && s.isOn() && s.strength() == 5,
                "ownership and state must remain intact after ON callback");

        // Subsequent real external OFF must publish OFF and clear ownership.
        check(s.onTorchModeChanged(false, 0), "external OFF after local OFFs drain must publish");
        check(!s.isOwnedOn() && !s.isOn(),
                "external OFF after local OFFs drain must clear ownership and ON");
        check((statusFlags(s) & TorchLinkState.FLAG_ON) == 0 && statusLevel(s) == 0.0f,
                "external OFF must clear FLAG_ON and level");
    }

    // Multiple rapid ON -> OFF -> ON -> OFF -> ON before any callbacks arrive.
    private static void testRapidSuccessiveToggles() {
        TorchLinkState s = newFlashState(1);
        s.onLocalOnSucceeded(1);
        check(s.beginLocalOff(true), "first OFF expects callback");
        s.finishLocalOff();
        s.onLocalOnSucceeded(1);
        check(s.beginLocalOff(true), "second OFF expects callback");
        s.finishLocalOff();
        long lastEpoch = s.onLocalOnSucceeded(1);

        check(s.onTorchModeChanged(true, 1), "first ON callback publishes");
        check(!s.onTorchModeChanged(false, 0), "first delayed OFF must be suppressed");
        check(s.isOn(), "state stays ON after first delayed OFF");
        check(s.onTorchModeChanged(true, 1), "second ON callback publishes");
        check(!s.onTorchModeChanged(false, 0), "second delayed OFF must be suppressed");
        check(s.isOn(), "state stays ON after second delayed OFF");
        s.onOwnershipBarrier(lastEpoch);
        check(s.onTorchModeChanged(true, 1), "final ON callback publishes");
        check(s.isOwnedOn(), "ownership must survive all prior local OFFs");

        // Now an external OFF must publish and revoke ownership.
        check(s.onTorchModeChanged(false, 0), "external OFF publishes after local OFFs drain");
        check(!s.isOwnedOn() && !s.isOn(),
                "external OFF must revoke ownership after local OFFs drain");
    }

    // Controller release (REQUEST_RELEASE -> setTorchMode(false)) immediately followed by
    // a new controller's ON must not lose ownership or publish OFF from the release's callback.
    private static void testReleaseFollowedByOn() {
        TorchLinkState s = newFlashState(5);
        long e1 = s.onLocalOnSucceeded(3);
        check(s.onTorchModeChanged(true, 3), "initial ON callback publishes");
        s.onOwnershipBarrier(e1);

        int rel = s.beginReleaseIfOwned(true, true);
        check(rel == TorchLinkState.RELEASE_OFF_EXPECT_CB, "release should issue OFF");
        s.finishReleaseOff();

        long e2 = s.onLocalOnSucceeded(5);
        check(!s.onTorchModeChanged(false, 0),
                "delayed OFF from release must be suppressed after new ON");
        check(s.isOn() && s.strength() == 5, "new ON stays lit after suppressed release OFF");
        s.onOwnershipBarrier(e2);
        check(s.onTorchModeChanged(true, 5), "new ON callback publishes");
        check(s.isOwnedOn(), "new controller ON must stay owned after release's OFF");
    }

    // A genuine external OFF arriving after our ON (before the barrier) must clear ownership
    // at the barrier, and a later external ON must not re-grant ownership to iDroid.
    private static void testExternalOffBeforeBarrier() {
        TorchLinkState s = newFlashState(1);
        long e1 = s.onLocalOnSucceeded(1);
        s.onTorchModeChanged(true, 1);
        s.onTorchModeChanged(false, 0);  // external user turned torch off
        s.onOwnershipBarrier(e1);
        check(!s.isOwnedOn(), "external OFF before barrier must clear ownership at barrier");

        // User turns Android flashlight back on externally: iDroid must NOT own it.
        s.onTorchModeChanged(true, 1);
        check(!s.isOwnedOn(), "external ON must not restore iDroid ownership");
        check(s.beginReleaseIfOwned(true, true) == TorchLinkState.RELEASE_NOOP,
                "release must not turn off user-toggled flashlight");
    }

    // External OFF while already settled, followed by guest OFF then ON, must not leak a
    // stale pendingLocalOffs entry when hardware was already off.
    private static void testNoPendingOffLeakWhenAlreadyOff() {
        TorchLinkState s = newFlashState(1);
        long e1 = s.onLocalOnSucceeded(1);
        s.onTorchModeChanged(true, 1);
        s.onOwnershipBarrier(e1);

        // External OFF sets on=false, plannedOn=false, ownedOn=false.
        s.onTorchModeChanged(false, 0);
        check(!s.isOwnedOn(), "external OFF clears ownership");

        // Guest sends redundant OFF when already OFF -> should not expect a callback.
        check(!s.beginLocalOff(true), "redundant OFF while already off must not expect callback");
        s.finishLocalOff();

        long e2 = s.onLocalOnSucceeded(1);
        s.onTorchModeChanged(true, 1);
        s.onOwnershipBarrier(e2);

        // Next external OFF must immediately revoke ownership.
        s.onTorchModeChanged(false, 0);
        check(!s.isOwnedOn(), "external OFF must not be swallowed by redundant prior OFF");
    }

    // Delayed ON callback arriving between two guest OFF calls must not make the second
    // redundant OFF expect a second OFF callback from CameraManager.
    private static void testRedundantOffAfterDelayedOnCallback() {
        TorchLinkState s = newFlashState(5);
        long e1 = s.onLocalOnSucceeded(4);

        // First guest OFF transitions hardware ON -> OFF before the ON callback arrives.
        check(s.beginLocalOff(true), "first OFF from planned ON expects callback");
        s.finishLocalOff();

        // Delayed ON callback from the first ON arrives before the first OFF callback.
        s.onTorchModeChanged(true, 4);
        s.onOwnershipBarrier(e1);
        check(s.isOn() && !s.isOwnedOn(), "delayed ON updates visible state without ownership");

        // Second guest OFF is redundant (hardware is already off) -> must not expect a callback.
        check(!s.beginLocalOff(true),
                "redundant OFF while prior local OFF is pending must not expect a second callback");
        s.finishLocalOff();

        // The single real OFF callback drains the one pending local OFF.
        s.onTorchModeChanged(false, 0);

        // Later guest ON succeeds and settles.
        long e2 = s.onLocalOnSucceeded(3);
        s.onTorchModeChanged(true, 3);
        s.onOwnershipBarrier(e2);
        check(s.isOwnedOn(), "later guest ON should be owned");

        // External Android OFF must immediately clear ownership (no stale pendingLocalOffs left).
        s.onTorchModeChanged(false, 0);
        check(!s.isOwnedOn(), "external OFF must clear ownership after redundant prior OFF");

        // If the Android user turns the flashlight back on, guest disconnect must leave it on.
        s.onTorchModeChanged(true, 3);
        check(!s.isOwnedOn(), "external ON must not grant iDroid ownership");
        check(s.beginReleaseIfOwned(true, true) == TorchLinkState.RELEASE_NOOP,
                "release must not turn off externally-owned flashlight");
    }

    // CameraLink opening the rear camera triggers onTorchModeUnavailable, which must clear
    // ownership and report unavailable until the camera closes.
    private static void testCameraUnavailableInteraction() {
        TorchLinkState s = newFlashState(5);
        long e1 = s.onLocalOnSucceeded(3);
        s.onTorchModeChanged(true, 3);
        s.onOwnershipBarrier(e1);

        s.onTorchModeUnavailable();
        check(!s.isAvailable() && !s.isOn() && !s.isOwnedOn(),
                "onTorchModeUnavailable must clear availability, on, and ownership");

        // Camera closes -> CameraManager reports available & off.
        s.onTorchModeChanged(false, 0);
        check(s.isAvailable() && !s.isOn() && !s.isOwnedOn(),
                "closing camera restores availability without ownership");
    }

    // A failed local OFF rolls back pendingLocalOffs so future external OFFs still work.
    private static void testFailedLocalOffRollsBackCounter() {
        TorchLinkState s = newFlashState(1);
        long e1 = s.onLocalOnSucceeded(1);
        s.onTorchModeChanged(true, 1);
        s.onOwnershipBarrier(e1);

        boolean expectOff = s.beginLocalOff(true);
        check(expectOff, "OFF expects callback");
        s.failLocalOp(true, expectOff);
        check(!s.isAvailable() && !s.isOwnedOn(), "failed op marks unavailable & unowned");

        long e2 = s.onLocalOnSucceeded(1);
        s.onTorchModeChanged(true, 1);
        s.onOwnershipBarrier(e2);
        s.onTorchModeChanged(false, 0);
        check(!s.isOwnedOn(), "rolled-back OFF must not swallow a later external OFF");
    }

    private static void testLevelAndStatusEncoding() {
        check(TorchLinkState.levelToStrength(0.5f, 1) == 1, "maxStrength 1 -> 1");
        check(TorchLinkState.levelToStrength(0.01f, 5) == 1, "low positive level clamps to 1");
        check(TorchLinkState.levelToStrength(0.5f, 5) == 3, "0.5 of 5 rounds to 3");
        check(TorchLinkState.levelToStrength(2.0f, 5) == 5, ">1 clamps to maxStrength");
        check(TorchLinkState.strengthToLevel(false, 3, 5) == 0.0f, "off -> 0.0");
        check(Math.abs(TorchLinkState.strengthToLevel(true, 3, 5) - 0.6f) < 1e-6f, "3/5 -> 0.6");

        TorchLinkState s = newFlashState(5);
        s.onLocalOnSucceeded(3);
        ByteBuffer buf = ByteBuffer.wrap(s.encodeStatus()).order(ByteOrder.LITTLE_ENDIAN);
        check(buf.getInt() == TorchLinkState.STATUS_MAGIC, "status magic");
        int flags = buf.getInt();
        int wantFlags = TorchLinkState.FLAG_KNOWN | TorchLinkState.FLAG_HAS_FLASH
                | TorchLinkState.FLAG_AVAILABLE | TorchLinkState.FLAG_ON;
        check(flags == wantFlags, "status flags");
        check(buf.getInt() == 5, "status maxStrength");
        check(Math.abs(buf.getFloat() - 0.6f) < 1e-6f, "status level");

        TorchLinkState noFlash = new TorchLinkState();
        noFlash.configureHardware(false, 0);
        ByteBuffer nfBuf = ByteBuffer.wrap(noFlash.encodeStatus()).order(ByteOrder.LITTLE_ENDIAN);
        check(nfBuf.getInt() == TorchLinkState.STATUS_MAGIC, "flashless status magic");
        check(nfBuf.getInt() == TorchLinkState.FLAG_KNOWN, "flashless status flags");
        check(nfBuf.getInt() == 0, "flashless maxStrength");
        check(nfBuf.getFloat() == 0.0f, "flashless level");
    }

    public static void main(String[] args) {
        testDelayedOffBeforeBarrierAndOnAfter();
        testDelayedOffAfterBarrierAndOnAfter();
        testRapidSuccessiveToggles();
        testReleaseFollowedByOn();
        testExternalOffBeforeBarrier();
        testNoPendingOffLeakWhenAlreadyOff();
        testRedundantOffAfterDelayedOnCallback();
        testCameraUnavailableInteraction();
        testFailedLocalOffRollsBackCounter();
        testLevelAndStatusEncoding();
        if (failures != 0) {
            System.err.println(failures + " TorchLinkTest failure(s)");
            System.exit(1);
        }
        System.out.println("TorchLinkTest: ok");
    }
}
