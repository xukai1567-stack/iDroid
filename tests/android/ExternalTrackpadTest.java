// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.xukai1567.idroid;

public final class ExternalTrackpadTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static void checkNear(float actual, float expected, float eps, String msg) {
        if (Float.isNaN(actual) || Math.abs(actual - expected) > eps) {
            throw new AssertionError(msg + ": expected " + expected + " got " + actual);
        }
    }

    private static void checkIsotropic(int viewW, int viewH, int panelW, int panelH, String label) {
        float aspect = (float) panelW / panelH;
        float cx = viewW * 0.5f;
        float cy = viewH * 0.5f;
        float step = Math.min(viewW, viewH) * 0.1f;

        float nx0 = ExternalTrackpad.normalizeX(cx, viewW, viewH, aspect);
        float ny0 = ExternalTrackpad.normalizeY(cy, viewW, viewH, aspect);
        checkNear(nx0, 0.5f, 1e-5f, label + " center X");
        checkNear(ny0, 0.5f, 1e-5f, label + " center Y");

        float nx1 = ExternalTrackpad.normalizeX(cx + step, viewW, viewH, aspect);
        float ny1 = ExternalTrackpad.normalizeY(cy + step, viewW, viewH, aspect);
        float guestDx = (nx1 - nx0) * panelW;
        float guestDy = (ny1 - ny0) * panelH;
        check(guestDx > 0f && guestDy > 0f, label + " positive delta");
        checkNear(guestDx, guestDy, 1e-3f, label + " isotropic guest delta");

        // All 4 view corners stay inside [0, 1] without pre-clamping loss across the view.
        float leftX = ExternalTrackpad.normalizeX(0f, viewW, viewH, aspect);
        float rightX = ExternalTrackpad.normalizeX(viewW, viewW, viewH, aspect);
        float topY = ExternalTrackpad.normalizeY(0f, viewW, viewH, aspect);
        float botY = ExternalTrackpad.normalizeY(viewH, viewW, viewH, aspect);
        check(leftX >= 0f && rightX <= 1f && rightX > leftX, label + " X bounds");
        check(topY >= 0f && botY <= 1f && botY > topY, label + " Y bounds");
        checkNear((rightX - leftX) * panelW / viewW, (botY - topY) * panelH / viewH, 1e-3f,
                label + " full-span isotropy");
    }

    public static void main(String[] args) {
        // Portrait phone (1080x2340) driving 1920x1080 external display:
        // Previously raw_dx / raw_dy = (1920/1080) / (1080/2340) = 3.85x.
        checkIsotropic(1080, 2340, 1920, 1080, "portrait 1080x2340 -> 1920x1080");
        // Verify full-swipe pixel speed in X was reduced from 1920/1080 (1.778) to 1080/2340 (0.462).
        float xSpan = ExternalTrackpad.normalizeX(1080f, 1080, 2340, 1920f / 1080f)
                - ExternalTrackpad.normalizeX(0f, 1080, 2340, 1920f / 1080f);
        checkNear(xSpan * 1920f / 1080f, 1080f / 2340f, 1e-4f, "portrait X speed matches Y speed");

        // Landscape phone (2340x1080) driving 1920x1080 external display.
        checkIsotropic(2340, 1080, 1920, 1080, "landscape 2340x1080 -> 1920x1080");

        // Ultrawide external display (2560x1080) & square view (1000x1000).
        checkIsotropic(1080, 2340, 2560, 1080, "portrait -> ultrawide 2560x1080");
        checkIsotropic(1000, 1000, 2560, 1080, "square -> ultrawide 2560x1080");

        // Guard checks for non-positive or non-finite inputs.
        checkNear(ExternalTrackpad.verticalScale(0, 100, 1.5f), 0f, 1e-6f, "zero viewW");
        checkNear(ExternalTrackpad.verticalScale(100, -1, 1.5f), 0f, 1e-6f, "negative viewH");
        checkNear(ExternalTrackpad.verticalScale(100, 100, Float.NaN), 0f, 1e-6f, "NaN aspect");
        checkNear(ExternalTrackpad.verticalScale(100, 100, Float.POSITIVE_INFINITY), 0f, 1e-6f, "Inf aspect");
        checkNear(ExternalTrackpad.normalizeX(50f, 100, 100, 0f), 0.5f, 1e-6f, "zero aspect fallback");
        checkNear(ExternalTrackpad.normalizeY(150f, 100, 100, 0f), 1.0f, 1e-6f, "clamped fallback");
        checkNear(ExternalTrackpad.normalizeX(10f, 0, 100, 1.5f), 0.5f, 1e-6f, "zero width fallback");
        // Mouse coordinates from the phone view (2608x1200) while a 4K external display
        // (3840x2160) owns `screen` must normalize against the phone view, not `screen`.
        float[] pt = new float[2];
        check(ExternalTrackpad.normalizeMouse(2608f, 1200f, 2608, 1200,
                true, false, 0f, 0f, 3840f, 2160f, pt), "phone mouse with 4K external display");
        checkNear(pt[0], 1.0f, 1e-6f, "phone mouse reaches right edge of 4K display");
        checkNear(pt[1], 1.0f, 1e-6f, "phone mouse reaches bottom edge of 4K display");
        check(ExternalTrackpad.normalizeMouse(1304f, 600f, 2608, 1200,
                true, false, 0f, 0f, 3840f, 2160f, pt), "phone mouse center with 4K external display");
        checkNear(pt[0], 0.5f, 1e-6f, "phone mouse center X");
        checkNear(pt[1], 0.5f, 1e-6f, "phone mouse center Y");

        // Mouse coordinates originating directly on the external Presentation display
        // use its letterboxed `screen` rect.
        check(ExternalTrackpad.normalizeMouse(1920f, 1080f, 3840, 2160,
                true, true, 0f, 180f, 3840f, 1800f, pt), "external mouse center");
        checkNear(pt[0], 0.5f, 1e-6f, "external mouse letterboxed center X");
        checkNear(pt[1], 0.5f, 1e-6f, "external mouse letterboxed center Y");
        check(ExternalTrackpad.normalizeMouse(3840f, 1980f, 3840, 2160,
                true, true, 0f, 180f, 3840f, 1800f, pt), "external mouse bottom-right");
        checkNear(pt[0], 1.0f, 1e-6f, "external mouse letterboxed right edge");
        checkNear(pt[1], 1.0f, 1e-6f, "external mouse letterboxed bottom edge");

        // Phone-only macOS (no external display) continues to use the phone `screen` rect.
        check(ExternalTrackpad.normalizeMouse(200f, 100f, 2608, 1200,
                false, false, 200f, 100f, 2208f, 1000f, pt), "phone-only mouse top-left");
        checkNear(pt[0], 0.0f, 1e-6f, "phone-only mouse letterboxed left");
        checkNear(pt[1], 0.0f, 1e-6f, "phone-only mouse letterboxed top");

        // Teardown race (external display detached while event came from Presentation) falls back to view.
        check(ExternalTrackpad.normalizeMouse(1920f, 1080f, 3840, 2160,
                false, true, 0f, 0f, 2608f, 1200f, pt), "teardown race fallback");
        checkNear(pt[0], 0.5f, 1e-6f, "teardown race X");
        checkNear(pt[1], 0.5f, 1e-6f, "teardown race Y");

        // Guard against invalid dimensions.
        check(!ExternalTrackpad.normalizeMouse(10f, 10f, 0, 0,
                true, false, 0f, 0f, 3840f, 2160f, pt), "zero view size rejected");

        System.out.println("ExternalTrackpadTest: ok");
    }
}
