// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.xukai1567.idroid;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Hardware status and cleanup-ownership state machine for TorchLink.
 *
 * Kept free of Android framework types so callback-ordering edge cases can be verified
 * directly in host JVM unit tests. Callers synchronize access under TorchLink's state lock.
 */
final class TorchLinkState {
    static final int STATUS_MAGIC = 0x53544449;   // 'IDTS'
    static final int FLAG_AVAILABLE = 1 << 0;
    static final int FLAG_ON = 1 << 1;
    static final int FLAG_HAS_FLASH = 1 << 2;
    static final int FLAG_KNOWN = 1 << 3;

    static final int RELEASE_NOOP = 0;
    static final int RELEASE_OFF_NO_CB = 1;
    static final int RELEASE_OFF_EXPECT_CB = 2;

    private boolean hardwareKnown;
    private boolean hasFlash;
    private int maxStrength;
    private boolean available;
    private boolean on;
    private int strength;
    private boolean ownedOn;           // cleanup ownership, tracked separately from callback state
    private boolean plannedOn;         // latest boolean hardware state commanded by iDroid
    private boolean pendingOff;        // unexpected OFF/unavailable seen before ownership barrier
    private int pendingLocalOffs;      // local ON->OFF transitions whose OFF callback is still in flight
    private long ownershipEpoch;       // bumped on every ownership transition by iDroid
    private long settledEpoch;         // advanced by a barrier on callbackHandler after ON succeeds

    static int levelToStrength(float level, int maxStrength) {
        if (maxStrength <= 1) return 1;
        float clamped = Math.max(0.0f, Math.min(1.0f, level));
        return Math.max(1, Math.min(maxStrength, Math.round(clamped * maxStrength)));
    }

    static float strengthToLevel(boolean on, int strength, int maxStrength) {
        if (!on || maxStrength <= 0) return 0.0f;
        if (maxStrength <= 1) return 1.0f;
        int clamped = Math.max(1, Math.min(maxStrength, strength));
        return (float) clamped / (float) maxStrength;
    }

    void configureHardware(boolean hasFlash, int maxStrength) {
        this.hardwareKnown = true;
        this.hasFlash = hasFlash;
        this.maxStrength = hasFlash ? Math.max(1, maxStrength) : 0;
        available = hasFlash;
        on = false;
        strength = 0;
        ownedOn = false;
        plannedOn = false;
        pendingOff = false;
        pendingLocalOffs = 0;
        ownershipEpoch = 0;
        settledEpoch = 0;
    }

    boolean isAvailable() {
        return available;
    }

    boolean isOn() {
        return on;
    }

    int strength() {
        return strength;
    }

    boolean isOwnedOn() {
        return ownedOn;
    }

    long onLocalOnSucceeded(int targetStrength) {
        available = true;
        on = true;
        strength = targetStrength;
        plannedOn = true;
        ownedOn = true;
        pendingOff = false;
        return ++ownershipEpoch;
    }

    boolean beginLocalOff(boolean hasCallbackHandler) {
        ownedOn = false;
        pendingOff = false;
        // When a prior local OFF callback is still in flight (pendingLocalOffs > 0) and
        // our last local command was OFF (plannedOn == false), an intervening delayed ON
        // callback can temporarily set on == true even though hardware is already off and
        // CameraManager will not emit a second OFF callback.
        boolean expectOffCb = hasCallbackHandler && (plannedOn || (on && pendingLocalOffs == 0));
        if (expectOffCb) pendingLocalOffs++;
        plannedOn = false;
        ownershipEpoch++;
        return expectOffCb;
    }

    void finishLocalOff() {
        on = false;
        strength = 0;
    }

    int beginReleaseIfOwned(boolean hasCallbackHandler, boolean hasHardware) {
        boolean shouldTurnOff = ownedOn && hasHardware;
        ownedOn = false;
        pendingOff = false;
        if (!shouldTurnOff) return RELEASE_NOOP;
        boolean expectOffCb = hasCallbackHandler && (plannedOn || (on && pendingLocalOffs == 0));
        if (expectOffCb) pendingLocalOffs++;
        plannedOn = false;
        ownershipEpoch++;
        return expectOffCb ? RELEASE_OFF_EXPECT_CB : RELEASE_OFF_NO_CB;
    }

    void finishReleaseOff() {
        on = false;
        strength = 0;
    }

    void failReleaseOff(boolean rollbackOffCb) {
        if (rollbackOffCb && pendingLocalOffs > 0) pendingLocalOffs--;
    }

    void failLocalOp(boolean cameraUnavailable, boolean rollbackOffCb) {
        if (cameraUnavailable) available = false;
        on = false;
        strength = 0;
        ownedOn = false;
        plannedOn = false;
        pendingOff = false;
        if (rollbackOffCb && pendingLocalOffs > 0) pendingLocalOffs--;
        ownershipEpoch++;
    }

    void onTorchModeUnavailable() {
        available = false;
        on = false;
        strength = 0;
        if (ownedOn) {
            if (settledEpoch == ownershipEpoch) {
                ownedOn = false;
                plannedOn = false;
            } else {
                pendingOff = true;
            }
        } else {
            plannedOn = false;
        }
    }

    boolean onTorchModeChanged(boolean enabled, int curStrength) {
        if (!enabled && pendingLocalOffs > 0 && plannedOn && on) {
            // Delayed OFF callback from an earlier local setTorchMode(false) that has already
            // been superseded by a successful ON must neither revoke ownership nor publish a
            // stale OFF status while the hardware LED is lit.
            pendingLocalOffs--;
            available = true;
            return false;
        }
        available = true;
        on = enabled;
        strength = enabled ? curStrength : 0;
        if (!enabled) {
            if (pendingLocalOffs > 0) {
                // Delayed OFF notification from an earlier local setTorchMode(false)
                // must not revoke ownership of a subsequent ON command.
                pendingLocalOffs--;
            } else if (ownedOn) {
                if (settledEpoch == ownershipEpoch) {
                    ownedOn = false;
                    plannedOn = false;
                } else {
                    pendingOff = true;
                }
            } else {
                plannedOn = false;
            }
        } else if (ownedOn) {
            pendingOff = false;
        }
        return true;
    }

    void onTorchStrengthLevelChanged(int newStrengthLevel) {
        int clamped = Math.max(0, Math.min(maxStrength, newStrengthLevel));
        available = true;
        strength = clamped;
        on = clamped > 0;
        if (ownedOn) {
            if (on) {
                pendingOff = false;
            } else if (settledEpoch == ownershipEpoch) {
                ownedOn = false;
                plannedOn = false;
            } else {
                pendingOff = true;
            }
        } else if (!on) {
            plannedOn = false;
        }
    }

    void onOwnershipBarrier(long epoch) {
        if (epoch > settledEpoch) settledEpoch = epoch;
        if (epoch == ownershipEpoch && ownedOn && pendingOff) {
            ownedOn = false;
            plannedOn = false;
            pendingOff = false;
        }
    }

    byte[] encodeStatus() {
        ByteBuffer b = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
        int flags = 0;
        if (hardwareKnown) flags |= FLAG_KNOWN;
        if (hasFlash) flags |= FLAG_HAS_FLASH;
        if (hasFlash && available) flags |= FLAG_AVAILABLE;
        if (hasFlash && on) flags |= FLAG_ON;
        float level = strengthToLevel(hasFlash && on, strength, maxStrength);
        b.putInt(STATUS_MAGIC);
        b.putInt(flags);
        b.putInt(hasFlash ? maxStrength : 0);
        b.putFloat(level);
        return b.array();
    }
}
