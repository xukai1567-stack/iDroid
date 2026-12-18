// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.xukai1567.idroid;

import android.content.Context;
import android.graphics.Canvas;
import android.content.SharedPreferences;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;

import java.util.function.Supplier;

/**
 * The watch around its panel (PanelView, under this view): the case, and on its right side
 * the Digital Crown and the side button, which are what this view takes touches for. The
 * crown turns under a finger moved along it, and goes on turning for a moment when the
 * finger leaves it moving; each detent is a tick of this device's vibrator, as the watch's
 * own crown ticks. A tap presses it, and a finger resting on it holds it down. The side
 * button is down for as long as a finger is on it. This device's volume keys turn the crown
 * too (spin).
 *
 * The watch is a thing in space: a finger moved over the dark around it turns it, all the
 * way around (its back has the sensor's glass) and up to TILT_MOST degrees up or down, and
 * two taps there set it straight again. It has a depth then (the case's side, in layers
 * from the far side to the near one), and the panel is drawn and touched through the same
 * view of it (PanelView.pose). A band goes through the case, bent
 * away behind it; one button at the bottom takes it off and puts it back, and the one beside
 * it changes its colour. All of it is drawn here, from nothing but shapes.
 */
final class WatchCase extends View {
    /** Of the panel's width: the case around the panel, and how far the crown and the button stand out. */
    private static final float BEZEL = 0.075f, CROWN_OUT = 0.085f, BUTTON_OUT = 0.03f;
    /** Of the panel's height: where the crown and the button are, and how long. */
    private static final float CROWN_AT = 0.30f, CROWN_LONG = 0.20f, BUTTON_AT = 0.60f, BUTTON_LONG = 0.20f;
    /** A scroll event's units for a pixel the finger moves, of a panel drawn 1:1. */
    private static final float TURN_PER_PIXEL = 0.9f;
    /** Coasting: what is left of the speed after a frame, and the speed (pixels a second) it ends at. */
    private static final float COAST_KEEPS = 0.94f, COAST_ENDS = 40f;
    private static final long HOLD_MS = 350;
    /** Of the panel's width: how deep the case is, and how wide the band where it meets the case and at its end. */
    private static final float DEPTH = 0.24f, BAND_WIDE = 0.86f, BAND_NARROW = 0.74f;
    /** The eye's distance, in panel heights; degrees the watch turns to a side, and up or down, at most. */
    private static final float EYE = 3.4f, TILT_MOST = 55f;
    /** Degrees for a pixel a finger moves, of a panel drawn 1:1. */
    private static final float DEGREES_PER_PIXEL = 0.2f;
    /** The band: its bend's radius in panel heights, how far around it goes (degrees), and in how many pieces along and across. */
    private static final float BAND_RADIUS = 1.5f, BAND_ARC = 72f;
    private static final int BAND_ALONG = 24, BAND_ACROSS = 12;
    /** The band's mesh: two triangles a piece, the farthest pieces first. */
    private static final short[] MESH_ORDER = meshOrder(false), MESH_ORDER_BEHIND = meshOrder(true);

    /** `behind`: for the watch seen from its back, where the band's ends are the nearest. */
    private static short[] meshOrder(boolean behind) {
        short[] order = new short[BAND_ALONG * BAND_ACROSS * 6];
        int n = 0, columns = BAND_ACROSS + 1;
        for (int j = BAND_ALONG - 1; j >= 0; j--) {
            int i = behind ? BAND_ALONG - 1 - j : j;
            for (int k = 0; k < BAND_ACROSS; k++) {
                short a = (short) (i * columns + k), b = (short) (a + 1), c = (short) (a + columns), d = (short) (c + 1);
                order[n++] = a; order[n++] = b; order[n++] = c;
                order[n++] = b; order[n++] = d; order[n++] = c;
            }
        }
        return order;
    }
    /** A volume key's push of the crown, pixels a second of a panel drawn 1:1: one press, and the most while held. */
    private static final float KEY_SPEED = 130f, KEY_SPEED_MOST = 900f;
    private static final long TWO_TAPS_MS = 320;
    /** The bands' colours, the dark ones first: midnight (the first worn), black, navy, forest, plum, starlight, orange. */
    private static final int[] BANDS = {0xFF20242E, 0xFF19191B, 0xFF21355A, 0xFF2E3B30, 0xFF4A2632, 0xFFE4DDCD, 0xFFE2632B};

    private final PanelView panel;
    private final Supplier<PanelLink> link;
    private final RectF screen = new RectF(), body = new RectF(), crown = new RectF(), button = new RectF();
    private final RectF crownTouch = new RectF(), buttonTouch = new RectF();
    private final Path ring = new Path(), crownShape = new Path();
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private int slop;
    private final SharedPreferences kept;
    private float dp;

    // How the watch is seen: degrees about its upright (positive: its right side nearer) and
    // about its level (positive: its top nearer), and what follows from them.
    private float yaw, pitch;
    private final Matrix face = new Matrix(), faceBack = new Matrix(), middle = new Matrix(), layer = new Matrix();
    private final Path glass = new Path(), piece = new Path(), screenShape = new Path();
    private final float[] from = new float[8], to = new float[8], at = new float[3], spot = new float[2];
    private final RectF bandButton = new RectF(), colourButton = new RectF();
    private final float[] mesh = new float[(BAND_ALONG + 1) * (BAND_ACROSS + 1) * 2];
    private final int[] meshColours = new int[(BAND_ALONG + 1) * (BAND_ACROSS + 1)];
    private boolean band;
    private int colour;
    private float downX, downY, lastX;
    private long tappedAt;           // when the last tap on the dark ended
    private android.animation.ValueAnimator straighten;

    private float turned;            // how far the crown has turned, in pixels of its surface
    private float detent;            // pixels between two ticks
    private int touching;            // 0 nothing, 1 the crown, 2 the side button
    private float lastY, moved;
    private boolean turning, held, buttonDown, crownDown;
    private long downAt;
    private VelocityTracker velocity;
    private float coast;             // pixels a second, while the crown goes on by itself
    private long coastAt;
    private final Runnable hold = () -> {
        if (touching == 1 && !turning && !held) {
            held = true;
            press(true);
        }
    };
    private final Choreographer.FrameCallback coasting = this::coast;

    WatchCase(Context context, PanelView panel, Supplier<PanelLink> link) {
        super(context);
        this.panel = panel;
        this.link = link;
        slop = ViewConfiguration.get(context).getScaledTouchSlop();
        line.setStyle(Paint.Style.STROKE);
        dp = context.getResources().getDisplayMetrics().density;
        kept = context.getSharedPreferences("watch-look", Context.MODE_PRIVATE);
        band = kept.getBoolean("band", true);
        colour = Math.floorMod(kept.getInt("colour", 0), BANDS.length);
        yaw = kept.getFloat("yaw", 0);
        pitch = kept.getFloat("pitch", 0);
        panel.onLayout(this::place);
    }

    void onDensityChanged() {
        dp = getResources().getDisplayMetrics().density;
        slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
        place();
        invalidate();
    }

    /** The panel's place changed (its first frame, a turn of this device): everything goes around it. */
    private void place() {
        panel.screen(screen);
        float w = screen.width(), h = screen.height(), b = w * BEZEL;
        body.set(screen.left - b, screen.top - b, screen.right + b, screen.bottom + b);
        float crownTop = screen.top + h * (CROWN_AT - CROWN_LONG / 2), buttonTop = screen.top + h * (BUTTON_AT - BUTTON_LONG / 2);
        crown.set(body.right, crownTop, body.right + w * CROWN_OUT, crownTop + h * CROWN_LONG);
        button.set(body.right, buttonTop, body.right + w * BUTTON_OUT, buttonTop + h * BUTTON_LONG);
        // A finger is wider than either: from inside the case's edge to this screen's.
        crownTouch.set(body.right - b, crown.top - h * 0.06f, getWidth(), crown.bottom + h * 0.05f);
        buttonTouch.set(body.right - b, crownTouch.bottom, getWidth(), button.bottom + h * 0.08f);
        detent = Math.max(8f, h * 0.035f);
        ring.rewind();
        ring.setFillType(Path.FillType.EVEN_ODD);
        float outer = w * (PanelView.WATCH_CORNER + BEZEL), inner = w * PanelView.WATCH_CORNER;
        ring.addRoundRect(body, outer, outer, Path.Direction.CW);
        ring.addRoundRect(screen, inner, inner, Path.Direction.CW);
        crownShape.rewind();
        float r = crown.width() * 0.35f;
        crownShape.addRoundRect(crown, new float[] {0, 0, r, r, r, r, 0, 0}, Path.Direction.CW);
        screenShape.rewind();
        screenShape.addRoundRect(screen, inner, inner, Path.Direction.CW);
        // In the corner, clear of the band.
        float size = 44 * dp, gap = 12 * dp, left = 20 * dp, bottom = getHeight() - 96 * dp;
        bandButton.set(left, bottom - size, left + size, bottom);
        colourButton.set(left + size + gap, bottom - size, left + 2 * size + gap, bottom);
        see();
    }

    // ---- the watch in space ----

    /**
     * Where a point of the watch is seen: `x` and `y` from the panel's middle in this view's
     * pixels, `z` behind the middle of the case's depth. Into `spot`.
     */
    private void project(float x, float y, float z) {
        double a = Math.toRadians(yaw), b = Math.toRadians(pitch);
        double x1 = x * Math.cos(a) + z * Math.sin(a), z1 = -x * Math.sin(a) + z * Math.cos(a);
        double y2 = y * Math.cos(b) - z1 * Math.sin(b), z2 = y * Math.sin(b) + z1 * Math.cos(b);
        // The case's front, seen straight, is where the eye's scale is one: the opening in it is
        // the panel's own rectangle then, which the panel is drawn in without a view of its own.
        double eye = EYE * screen.height(), front = screen.width() * DEPTH / 2;
        double near = (eye - front) / Math.max(eye * 0.2, eye + z2);
        spot[0] = screen.centerX() + (float) (x1 * near);
        spot[1] = screen.centerY() + (float) (y2 * near);
    }

    /** How the plane `z` behind the case's middle is seen, into `m`: this view's flat picture of it becomes that. */
    private void plane(float z, Matrix m) {
        float[] corners = {body.left, body.top, body.right, body.top, body.right, body.bottom, body.left, body.bottom};
        for (int i = 0; i < 4; i++) {
            from[2 * i] = corners[2 * i];
            from[2 * i + 1] = corners[2 * i + 1];
            project(corners[2 * i] - screen.centerX(), corners[2 * i + 1] - screen.centerY(), z);
            to[2 * i] = spot[0];
            to[2 * i + 1] = spot[1];
        }
        m.setPolyToPoly(from, 0, to, 0, 4);
    }

    private boolean straight() {
        return yaw == 0 && pitch == 0;
    }

    /** The view of the watch changed (or its place did): the planes of it, and the panel's with them. */
    private void see() {
        if (screen.isEmpty()) return;
        if (!panel.canPose()) yaw = pitch = 0;  // the GPU's layer lies flat
        float depth = screen.width() * DEPTH;
        plane(-depth / 2, face);
        plane(0, middle);
        if (!face.invert(faceBack)) faceBack.reset();  // edge on
        screenShape.transform(face, glass);
        panel.pose(straight() ? null : face, !frontSeen());
        postInvalidateOnAnimation();
        removeCallbacks(flat);
        if (!straight()) postDelayed(flat, FLAT_CHECK_MS);
    }

    /** How often a turned watch looks whether the GPU's layer has come to show its panel. */
    private static final long FLAT_CHECK_MS = 150;
    /** The GPU's layer came while the watch was turned: it lies flat, and so does the case now. */
    private final Runnable flat = this::flat;

    private void flat() {
        if (straight()) return;
        if (panel.canPose()) postDelayed(flat, FLAT_CHECK_MS);
        else {
            if (straighten != null) straighten.cancel();
            see();
            keep();
        }
    }

    /** Whether the eye sees the watch's front (its panel): not its back, nor its edge alone. */
    private boolean frontSeen() {
        return Math.cos(Math.toRadians(yaw)) * Math.cos(Math.toRadians(pitch)) > 0.03;
    }

    private boolean backSeen() {
        return Math.cos(Math.toRadians(yaw)) * Math.cos(Math.toRadians(pitch)) < -0.03;
    }

    /** Turned to `yaw` (all the way around) and `pitch`, within what it tilts. */
    private void turnTo(float yaw, float pitch) {
        yaw %= 360;
        this.yaw = yaw > 180 ? yaw - 360 : yaw <= -180 ? yaw + 360 : yaw;
        this.pitch = Math.max(-TILT_MOST, Math.min(TILT_MOST, pitch));
        see();
    }

    private void straighten() {
        if (straighten != null) straighten.cancel();
        final float fromYaw = yaw, fromPitch = pitch;
        straighten = android.animation.ValueAnimator.ofFloat(1f, 0f).setDuration(320);
        straighten.setInterpolator(new android.view.animation.DecelerateInterpolator(1.6f));
        straighten.addUpdateListener(a -> {
            float left = (float) a.getAnimatedValue();
            turnTo(fromYaw * left, fromPitch * left);
            if (left == 0) keep();
        });
        straighten.start();
    }

    private void keep() {
        kept.edit().putBoolean("band", band).putInt("colour", colour).putFloat("yaw", yaw).putFloat("pitch", pitch).apply();
    }

    /** `rgb` as bright as `by` says (1: as it is), opaque. */
    private static int lit(int rgb, float by) {
        // A little of the light itself over the colour, so that a dark band has its form too.
        float sheen = Math.max(0, by - 0.9f) * 46;
        int r = Math.min(255, Math.round((rgb >> 16 & 255) * by + sheen)), g = Math.min(255, Math.round((rgb >> 8 & 255) * by + sheen)),
                b = Math.min(255, Math.round((rgb & 255) * by + sheen));
        return 0xFF000000 | r << 16 | g << 8 | b;
    }

    /**
     * One half of the band, above the case (`up`) or below: a strip bent away behind the watch
     * on a circle, in pieces, the farthest first. Each piece is lit by how it faces the light
     * (from the upper left, before the watch) and is darker towards its edges, as a rounded
     * strap is; the lower half has the row of holes of a pin-and-tuck band.
     */
    private void band(Canvas c, boolean up) {
        float w = screen.width(), h = screen.height(), depth = w * DEPTH, radius = h * BAND_RADIUS;
        float edge = (up ? body.top : body.bottom) - screen.centerY(), sign = up ? -1 : 1;
        float z0 = depth * 0.12f, tuck = h * 0.04f;
        int base = BANDS[colour];
        double a = Math.toRadians(yaw), b = Math.toRadians(pitch);
        fill.setShader(null);
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            // One mesh, its colours running smoothly from corner to corner of each piece.
            int rows = BAND_ALONG + 1, columns = BAND_ACROSS + 1;
            for (int i = 0; i < rows; i++) {
                double t = Math.toRadians(BAND_ARC * i / BAND_ALONG);
                float y = edge - sign * tuck + sign * (float) (radius * Math.sin(t)), z = z0 + (float) (radius * (1 - Math.cos(t)));
                float wide = w * (BAND_WIDE + (BAND_NARROW - BAND_WIDE) * i / BAND_ALONG) * (1 + 2 * BEZEL) / 2;
                double ny = sign * Math.sin(t), nz = -Math.cos(t);
                double nx1 = nz * Math.sin(a), nz1 = nz * Math.cos(a);
                double ny2 = ny * Math.cos(b) - nz1 * Math.sin(b), nz2 = ny * Math.sin(b) + nz1 * Math.cos(b);
                double facing = -(nx1 * 0.35 + ny2 * 0.45 + nz2 * 0.82);
                // Its inner side, where that is what the eye sees, is in the watch's own shade.
                float light = nz2 > 0 ? 0.5f + 0.2f * (float) Math.max(0, -facing) : 0.62f + 0.5f * (float) Math.max(0, facing);
                for (int k = 0; k < columns; k++) {
                    float u = -1 + 2f * k / BAND_ACROSS, sheen = (u + 0.38f) / 0.3f;
                    float across = 1 - 0.36f * u * u * u * u - 0.05f * u + 0.1f * (float) Math.exp(-sheen * sheen);
                    project(u * wide, y, z);
                    mesh[2 * (i * columns + k)] = spot[0];
                    mesh[2 * (i * columns + k) + 1] = spot[1];
                    meshColours[i * columns + k] = lit(base, light * across);
                }
            }
            short[] order = backSeen() ? MESH_ORDER_BEHIND : MESH_ORDER;
            c.drawVertices(Canvas.VertexMode.TRIANGLES, mesh.length, mesh, 0, null, 0, meshColours, 0,
                    order, 0, order.length, fill);
        }
        fill.setStyle(Paint.Style.FILL_AND_STROKE);
        fill.setStrokeWidth(1f);  // the pieces meet under it
        // Before Android 10 a view's canvas draws no mesh: the pieces one by one, each of one colour.
        for (int i = android.os.Build.VERSION.SDK_INT >= 29 ? -1 : BAND_ALONG - 1; i >= 0; i--) {
            double t0 = Math.toRadians(BAND_ARC * i / BAND_ALONG), t1 = Math.toRadians(BAND_ARC * (i + 1) / BAND_ALONG);
            float y0 = edge - sign * tuck + sign * (float) (radius * Math.sin(t0)), y1 = edge - sign * tuck + sign * (float) (radius * Math.sin(t1));
            float zA = z0 + (float) (radius * (1 - Math.cos(t0))), zB = z0 + (float) (radius * (1 - Math.cos(t1)));
            float wide0 = w * (BAND_WIDE + (BAND_NARROW - BAND_WIDE) * i / BAND_ALONG) * (1 + 2 * BEZEL) / 2;
            float wide1 = w * (BAND_WIDE + (BAND_NARROW - BAND_WIDE) * (i + 1) / BAND_ALONG) * (1 + 2 * BEZEL) / 2;
            // The piece's face looks out of the bend: towards the eye at the case, up or down farther on.
            double tm = (t0 + t1) / 2, nx = 0, ny = sign * Math.sin(tm), nz = -Math.cos(tm);
            double nx1 = nx * Math.cos(a) + nz * Math.sin(a), nz1 = -nx * Math.sin(a) + nz * Math.cos(a);
            double ny2 = ny * Math.cos(b) - nz1 * Math.sin(b), nz2 = ny * Math.sin(b) + nz1 * Math.cos(b);
            double facing = -(nx1 * 0.35 + ny2 * 0.45 + nz2 * 0.82);
            float light = nz2 > 0 ? 0.42f : 0.62f + 0.5f * (float) Math.max(0, facing);
            for (int k = 0; k < BAND_ACROSS; k++) {
                float u0 = -1 + 2f * k / BAND_ACROSS, u1 = -1 + 2f * (k + 1) / BAND_ACROSS, um = (u0 + u1) / 2;
                // Rounded across: full in the middle, falling off to the edges, the left a little lighter.
                float sheen = (um + 0.38f) / 0.3f;
                float across = 1 - 0.36f * um * um * um * um - 0.05f * um + 0.1f * (float) Math.exp(-sheen * sheen);
                piece.rewind();
                project(u0 * wide0, y0, zA);
                piece.moveTo(spot[0], spot[1]);
                project(u1 * wide0, y0, zA);
                piece.lineTo(spot[0], spot[1]);
                project(u1 * wide1, y1, zB);
                piece.lineTo(spot[0], spot[1]);
                project(u0 * wide1, y1, zB);
                piece.lineTo(spot[0], spot[1]);
                piece.close();
                fill.setColor(lit(base, light * across));
                c.drawPath(piece, fill);
            }
        }
        fill.setStyle(Paint.Style.FILL);
        // Its edges catch the light: a fine line down each.
        line.setStrokeWidth(Math.max(1f, w * 0.006f));
        for (int side = -1; side <= 1; side += 2) {
            piece.rewind();
            for (int i = 0; i <= BAND_ALONG; i++) {
                double t = Math.toRadians(BAND_ARC * i / BAND_ALONG);
                float wide = w * (BAND_WIDE + (BAND_NARROW - BAND_WIDE) * i / BAND_ALONG) * (1 + 2 * BEZEL) / 2;
                project(side * wide, edge - sign * tuck + sign * (float) (radius * Math.sin(t)), z0 + (float) (radius * (1 - Math.cos(t))));
                if (i == 0) piece.moveTo(spot[0], spot[1]); else piece.lineTo(spot[0], spot[1]);
            }
            line.setColor(lit(base, side < 0 ? 1.45f : 0.5f));
            line.setAlpha(150);
            c.drawPath(piece, line);
        }
        line.setAlpha(255);
        if (up) return;
        // The holes, each an oval on the strap where it is.
        for (int n = 0; n < 7; n++) {
            double t = Math.toRadians(13 + 7.5 * n);
            float y = edge - tuck + (float) (radius * Math.sin(t)), z = z0 + (float) (radius * (1 - Math.cos(t)));
            float rx = w * 0.034f, ry = w * 0.05f;
            piece.rewind();
            for (int v = 0; v < 14; v++) {
                double around = 2 * Math.PI * v / 14;
                double along = t + ry * Math.sin(around) / radius;
                project((float) (rx * Math.cos(around)), edge - tuck + (float) (radius * Math.sin(along)), z0 + (float) (radius * (1 - Math.cos(along))));
                if (v == 0) piece.moveTo(spot[0], spot[1]); else piece.lineTo(spot[0], spot[1]);
            }
            piece.close();
            fill.setColor(lit(base, 0.3f));
            c.drawPath(piece, fill);
        }
    }

    /** The watch's back: the case's plate, and in its middle the round dark glass over the sensors. */
    private void back(Canvas c) {
        float w = screen.width(), outer = w * (PanelView.WATCH_CORNER + BEZEL), x = body.centerX(), y = body.centerY();
        plane(w * DEPTH / 2, layer);
        c.save();
        c.concat(layer);
        fill.setShader(new LinearGradient(body.right, body.top, body.left, body.bottom,
                new int[] {0xFF3C3C40, 0xFF26262A, 0xFF18181A}, null, Shader.TileMode.CLAMP));
        c.drawRoundRect(body, outer, outer, fill);
        fill.setShader(null);
        line.setColor(0xFF55555A);
        line.setStrokeWidth(Math.max(1f, w * 0.004f));
        c.drawRoundRect(body, outer, outer, line);
        fill.setColor(0xFF0C0C0E);
        c.drawCircle(x, y, w * 0.37f, fill);
        line.setColor(0xFF3A3A3F);
        line.setStrokeWidth(Math.max(1f, w * 0.012f));
        c.drawCircle(x, y, w * 0.37f, line);
        line.setColor(0xFF232327);
        line.setStrokeWidth(Math.max(1f, w * 0.006f));
        c.drawCircle(x, y, w * 0.2f, line);
        for (int n = 0; n < 4; n++) {
            double around = Math.PI / 4 + n * Math.PI / 2;
            fill.setColor(n % 2 == 0 ? 0xFF1C2A22 : 0xFF2B1C1C);
            c.drawCircle(x + (float) (w * 0.2f * Math.cos(around)), y + (float) (w * 0.2f * Math.sin(around)), w * 0.045f, fill);
        }
        fill.setColor(0xFF15151A);
        c.drawCircle(x, y, w * 0.07f, fill);
        c.restore();
    }

    /** The crown and the side button, on the case's right side, in the plane of the middle of its depth. */
    private void side(Canvas c) {
        c.save();
        c.concat(middle);
        // The side button: a flat bar.
        fill.setShader(new LinearGradient(button.left, 0, button.right, 0, 0xFF2E2E31, buttonDown ? 0xFF2E2E31 : 0xFF57575C,
                Shader.TileMode.CLAMP));
        float inset = buttonDown ? button.width() * 0.5f : 0;
        float br = button.width() * 0.6f;
        c.drawRoundRect(button.left, button.top, button.right - inset, button.bottom, br, br, fill);

        // The crown: a knob with ridges across it, which move with it.
        if (crownDown) c.translate(-crown.width() * 0.25f, 0);
        fill.setShader(new LinearGradient(0, crown.top, 0, crown.bottom,
                new int[] {0xFF1E1E20, 0xFF6A6A70, 0xFF8A8A90, 0xFF6A6A70, 0xFF1E1E20},
                new float[] {0f, 0.3f, 0.5f, 0.7f, 1f}, Shader.TileMode.CLAMP));
        c.drawPath(crownShape, fill);
        c.clipPath(crownShape);
        float gap = crown.height() / 9f, shift = ((turned % gap) + gap) % gap;
        line.setStrokeWidth(Math.max(1f, gap * 0.22f));
        for (float y = crown.top - gap + shift; y < crown.bottom + gap; y += gap) {
            // Darker towards the ends: the knob is round.
            float edge = Math.abs((y - crown.centerY()) / (crown.height() / 2));
            line.setColor(edge > 0.75f ? 0xFF101012 : 0xFF2A2A2D);
            c.drawLine(crown.left + crown.width() * 0.18f, y, crown.right, y, line);
        }
        c.restore();
        fill.setShader(null);
    }

    /** The two buttons under the watch: the band off or on (a small watch, its band drawn or struck out), and its colour. */
    private void buttons(Canvas c) {
        float r = bandButton.width() / 2, x = bandButton.centerX(), y = bandButton.centerY();
        fill.setShader(null);
        fill.setColor(0xFF1C1C1E);
        c.drawCircle(x, y, r, fill);
        line.setColor(0xFF3A3A3C);
        line.setStrokeWidth(dp);
        c.drawCircle(x, y, r, line);
        int ink = band ? 0xFFE5E5EA : 0xFF8E8E93;
        fill.setColor(ink);
        float bw = 5 * dp, cw = 7.5f * dp, ch = 8.5f * dp;
        if (band) {
            c.drawRoundRect(x - bw, y - 15 * dp, x + bw, y - ch + dp, 2 * dp, 2 * dp, fill);
            c.drawRoundRect(x - bw, y + ch - dp, x + bw, y + 15 * dp, 2 * dp, 2 * dp, fill);
        }
        line.setColor(ink);
        line.setStrokeWidth(1.8f * dp);
        c.drawRoundRect(x - cw, y - ch, x + cw, y + ch, 3.5f * dp, 3.5f * dp, line);
        if (!band) {
            line.setStrokeCap(Paint.Cap.ROUND);
            c.drawLine(x - 12 * dp, y + 12 * dp, x + 12 * dp, y - 12 * dp, line);
            line.setStrokeCap(Paint.Cap.BUTT);
            return;
        }
        x = colourButton.centerX();
        fill.setColor(0xFF1C1C1E);
        c.drawCircle(x, y, r, fill);
        line.setColor(0xFF3A3A3C);
        line.setStrokeWidth(dp);
        c.drawCircle(x, y, r, line);
        fill.setColor(BANDS[colour]);
        c.drawCircle(x, y, 11 * dp, fill);
        line.setColor(0x66FFFFFF);
        c.drawCircle(x, y, 11 * dp, line);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldW, int oldH) {
        place();
    }

    @Override
    protected void onDraw(Canvas c) {
        if (screen.isEmpty()) return;
        float w = screen.width(), depth = w * DEPTH, outer = w * (PanelView.WATCH_CORNER + BEZEL);
        boolean front = frontSeen(), back = backSeen();
        c.save();
        if (front) c.clipOutPath(glass);  // the panel shows through the case, as it is seen
        // The band goes behind the watch: under the case seen from the front, over it from the back.
        if (band && !back) {
            band(c, true);
            band(c, false);
        }
        boolean rightNear = Math.sin(Math.toRadians(yaw)) > 0;
        if (!rightNear) side(c);
        // The case's side: its outline from the far side to the near one, lighter as it comes nearer.
        if (!straight()) {
            int layers = 14;
            for (int k = 0; k < layers; k++) {
                float z = depth / 2 - depth * k / layers;
                plane(back ? -z : z, layer);
                c.save();
                c.concat(layer);
                fill.setColor(lit(0x2C2C30, 0.55f + 0.75f * k / layers));
                c.drawRoundRect(body, outer, outer, fill);
                c.restore();
            }
        }
        if (rightNear) side(c);
        c.restore();
        if (back) {
            back(c);
            if (band) {
                band(c, true);
                band(c, false);
            }
        }
        if (!front) {
            buttons(c);
            return;
        }

        // The case's front: brushed metal, lighter at the top left.
        c.save();
        c.concat(face);
        fill.setShader(new LinearGradient(body.left, body.top, body.right, body.bottom,
                new int[] {0xFF4A4A4F, 0xFF2A2A2D, 0xFF1B1B1D}, null, Shader.TileMode.CLAMP));
        c.drawPath(ring, fill);
        fill.setShader(null);
        line.setColor(0xFF5E5E63);
        line.setStrokeWidth(Math.max(1f, w * 0.004f));
        c.drawRoundRect(body, outer, outer, line);
        c.restore();
        buttons(c);
    }

    // ---- touches ----

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                touching = where(e.getX(), e.getY());
                if (touching == 0) return false;  // the panel's
                getParent().requestDisallowInterceptTouchEvent(true);
                downX = lastX = e.getX();
                downY = lastY = e.getY();
                moved = 0;
                if (touching >= 3) {
                    if (straighten != null) straighten.cancel();
                    turning = false;
                    return true;
                }
                stopCoasting();
                if (touching == 2) {
                    buttonDown = true;
                    key(PanelLink.USAGE_POWER, true);
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                } else {
                    lastY = e.getY();
                    moved = 0;
                    turning = held = false;
                    downAt = SystemClock.uptimeMillis();
                    velocity = VelocityTracker.obtain();
                    velocity.addMovement(e);
                    postDelayed(hold, HOLD_MS);
                }
                invalidate();
                return true;
            case MotionEvent.ACTION_MOVE:
                if (touching == 3) {  // the watch itself, turned as if by its front
                    if (!turning && Math.hypot(e.getX() - downX, e.getY() - downY) > slop) turning = true;
                    float scale = Math.max(1f, panel.pixelScale()) / 2;
                    if (turning && panel.canPose())
                        turnTo(yaw - (e.getX() - lastX) * DEGREES_PER_PIXEL / scale, pitch + (e.getY() - lastY) * DEGREES_PER_PIXEL / scale);
                    lastX = e.getX();
                    lastY = e.getY();
                    return true;
                }
                if (touching != 1) return touching != 0;
                velocity.addMovement(e);
                float dy = e.getY() - lastY;
                lastY = e.getY();
                moved += dy;
                if (!turning && !held && Math.abs(moved) > slop) {
                    turning = true;
                    removeCallbacks(hold);
                    dy = moved;  // what it took to tell is turned too
                }
                if (turning) turn(dy);
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (touching >= 3) {
                    boolean tap = e.getActionMasked() == MotionEvent.ACTION_UP && !turning
                            && Math.hypot(e.getX() - downX, e.getY() - downY) <= slop;
                    long now = SystemClock.uptimeMillis();
                    if (tap && touching == 4) {
                        band = !band;
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    } else if (tap && touching == 5) {
                        colour = (colour + 1) % BANDS.length;
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    } else if (tap && touching == 3) {
                        if (now - tappedAt < TWO_TAPS_MS && !straight()) straighten();
                        tappedAt = now;
                    }
                    keep();
                    touching = 0;
                    turning = false;
                    invalidate();
                    return true;
                }
                if (touching == 2) {
                    buttonDown = false;
                    key(PanelLink.USAGE_POWER, false);
                } else if (touching == 1) {
                    removeCallbacks(hold);
                    if (held) {
                        press(false);
                    } else if (turning) {
                        velocity.computeCurrentVelocity(1000);
                        coast = velocity.getYVelocity();
                        if (Math.abs(coast) > COAST_ENDS * 4 && e.getActionMasked() == MotionEvent.ACTION_UP) {
                            coastAt = SystemClock.uptimeMillis();
                            Choreographer.getInstance().postFrameCallback(coasting);
                        } else {
                            coast = 0;
                        }
                    } else if (e.getActionMasked() == MotionEvent.ACTION_UP) {  // a tap: pressed and let go
                        press(true);
                        postDelayed(() -> press(false), 90);
                    }
                    if (velocity != null) velocity.recycle();
                    velocity = null;
                }
                boolean was = touching != 0;
                touching = 0;
                invalidate();
                return was;
            default:
                return touching != 0;
        }
    }

    /**
     * What a finger coming down there is on: 1 the crown, 2 the side button, 4 and 5 the two
     * buttons under the watch, 0 the watch's front (the panel's), and 3 the dark around it.
     */
    private int where(float x, float y) {
        if (bandButton.contains(x, y)) return 4;
        if (band && colourButton.contains(x, y)) return 5;
        at[0] = x;
        at[1] = y;
        faceBack.mapPoints(at, 0, at, 0, 1);  // where that is on the watch, seen from the front
        if (crownTouch.contains(at[0], at[1])) return 1;
        if (buttonTouch.contains(at[0], at[1])) return 2;
        return frontSeen() && body.contains(at[0], at[1]) ? 0 : 3;
    }

    /**
     * A volume key of this device turns the crown, `up` or down: a press is a short push, which
     * coasts to a stop as a flick of the crown does, and a key held (`repeats` counts) pushes
     * on, faster, up to KEY_SPEED_MOST.
     */
    void spin(boolean up, int repeats) {
        float scale = Math.max(1f, panel.pixelScale());
        // Volume up is towards the top of what the watch shows, as an up key is.
        float speed = Math.min(KEY_SPEED_MOST, KEY_SPEED * (1 + repeats * 0.35f)) * scale * (up ? 1 : -1);
        boolean going = coast != 0;
        coast = Math.abs(coast) > Math.abs(speed) && Math.signum(coast) == Math.signum(speed) ? coast : speed;
        if (!going) {
            coastAt = SystemClock.uptimeMillis();
            Choreographer.getInstance().postFrameCallback(coasting);
        }
    }

    /** The crown's surface moves `pixels` down under the finger: the watch scrolls the other way, as its own does. */
    private void turn(float pixels) {
        float before = turned;
        turned += pixels;
        if (Math.floor(before / detent) != Math.floor(turned / detent))
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        PanelLink l = link.get();
        float scale = panel.pixelScale();
        if (l != null && scale > 0) l.wheel(-pixels / scale * TURN_PER_PIXEL);
        invalidate();
    }

    private void coast(long frameNanos) {
        long now = SystemClock.uptimeMillis();
        float seconds = Math.min(0.05f, (now - coastAt) / 1000f);
        coastAt = now;
        turn(coast * seconds);
        coast *= (float) Math.pow(COAST_KEEPS, seconds * 60);
        if (Math.abs(coast) > COAST_ENDS) Choreographer.getInstance().postFrameCallback(coasting);
        else coast = 0;
    }

    private void stopCoasting() {
        coast = 0;
        Choreographer.getInstance().removeFrameCallback(coasting);
    }

    private void press(boolean down) {
        crownDown = down;
        key(PanelLink.USAGE_HOME, down);
        if (down) performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
        invalidate();
    }

    private void key(int usage, boolean down) {
        PanelLink l = link.get();
        if (l != null) l.key(usage, down);
    }

    @Override
    protected void onDetachedFromWindow() {
        stopCoasting();
        removeCallbacks(hold);
        removeCallbacks(flat);
        if (straighten != null) straighten.cancel();
        super.onDetachedFromWindow();
    }
}
