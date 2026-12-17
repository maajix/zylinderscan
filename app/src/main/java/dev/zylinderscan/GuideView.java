package dev.zylinderscan;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.util.AttributeSet;
import android.view.View;

/**
 * Top view of the door edge with the camera path around it (mockup m11, 216 x 104 units).
 * The blue arc and the camera glyph follow the swing angle from the pose only: from the front (the screw tap) out to
 * the left and to the right side.
 */
public final class GuideView extends View {
    private static final float W = 216;
    private static final float H = 104;
    private static final float CX = 108;
    private static final float CY = 26;
    private static final float RX = 96;
    private static final float RY = 70;
    private static final float[][] BALLOONS = {{45.4f, 47.3f}, {86, 79}, {170.6f, 47.3f}};
    /** Order of the steps: 1 tap the screw from the front, 2 left side, 3 right side (or 3 and 2). */
    private static final String[] LABELS = {"2", "1", "3"};

    private final int ink;
    private final int inkMuted;
    private final int pending;
    private final int blue;
    private final int paper;
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path door = new Path();
    private final Path rosettes = new Path();
    private final Path path = new Path();
    private final RectF oval = new RectF(CX - RX, CY - RY, CX + RX, CY + RY);
    private final DashPathEffect dots = new DashPathEffect(new float[]{0.1f, 3.6f}, 0);
    private final DashPathEffect axisDash = new DashPathEffect(new float[]{9, 2.2f, 1.6f, 2.2f}, 0);
    private final DashPathEffect balloonDash = new DashPathEffect(new float[]{2, 1.6f}, 0);

    private boolean recording;
    private float left;
    private float right;
    private float position = 0.5f;
    private int next = -1;

    public GuideView(Context context, AttributeSet attrs) {
        super(context, attrs);
        ink = context.getColor(R.color.ink);
        inkMuted = context.getColor(R.color.ink_muted);
        pending = context.getColor(R.color.ink_pending);
        blue = context.getColor(R.color.ink_blue);
        paper = context.getColor(R.color.paper);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        text.setTextAlign(Paint.Align.CENTER);
        text.setTypeface(Typeface.create("sans-serif-condensed", Typeface.BOLD));
        text.setTextSize(9.5f);

        door.moveTo(76, 58);
        door.lineTo(76, 8);
        door.cubicTo(85, 4, 94, 12, 108, 8);
        door.cubicTo(122, 4, 131, 4, 140, 8);
        door.lineTo(140, 58);
        door.close();
        rosette(rosettes, 76, -1);
        rosette(rosettes, 140, 1);
    }

    /** Rosette outline on one door face: outward = -1 left, +1 right. */
    private static void rosette(Path p, float face, int outward) {
        float outer = face + outward * 9.6f;
        p.moveTo(face, 18);
        p.lineTo(outer - outward * 3, 18);
        p.quadTo(outer, 18, outer, 21);
        p.lineTo(outer, 41);
        p.quadTo(outer, 44, outer - outward * 3, 44);
        p.lineTo(face, 44);
        p.close();
    }

    /** Before the capture: camera at the front (the screw tap), nothing filled. */
    void showReady() {
        recording = false;
        left = 0;
        right = 0;
        position = 0.5f;
        next = -1;
        invalidate();
    }

    /**
     * left, right: 0..1 of each side (never decreasing); position: camera on the arc (0 left target, 0.5 front,
     * 1 right target); next: side to swing to, -1 left, +1 right, 0 none.
     */
    void showSweep(float left, float right, float position, int next) {
        if (recording && left == this.left && right == this.right && position == this.position && next == this.next) return;
        recording = true;
        this.left = left;
        this.right = right;
        this.position = position;
        this.next = next;
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        float scale = Math.min((getWidth() - getPaddingLeft() - getPaddingRight()) / W,
                (getHeight() - getPaddingTop() - getPaddingBottom()) / H);
        canvas.save();
        canvas.translate(getPaddingLeft() + (getWidth() - getPaddingLeft() - getPaddingRight() - W * scale) / 2,
                getPaddingTop() + (getHeight() - getPaddingTop() - getPaddingBottom() - H * scale) / 2);
        canvas.scale(scale, scale);
        drawPath(canvas);
        drawDoor(canvas);
        drawBalloons(canvas);
        drawCamera(canvas);
        canvas.restore();
    }

    /** Dotted path, a target mark at each end; blue from the front outwards for each side filmed. */
    private void drawPath(Canvas canvas) {
        stroke.setColor(pending);
        stroke.setStrokeWidth(1.3f);
        stroke.setPathEffect(dots);
        canvas.drawArc(oval, 180, -180, false, stroke);
        stroke.setPathEffect(null);
        stroke.setStrokeWidth(1.2f);
        for (float t : new float[]{0.01f, 0.99f}) {
            float[] p = point(t);
            float dx = CX - p[0];
            float dy = CY - p[1];
            float d = (float) Math.hypot(dx, dy);
            canvas.drawLine(p[0], p[1], p[0] + dx / d * 8.2f, p[1] + dy / d * 8.2f, stroke);
        }
        stroke.setColor(blue);
        stroke.setStrokeWidth(2.2f);
        // Android arcs: 90 degrees is the front (bottom of the view), positive sweeps turn towards the left end.
        if (left > 0) canvas.drawArc(oval, 90, 90 * left, false, stroke);
        if (right > 0) canvas.drawArc(oval, 90, -90 * right, false, stroke);
        int side = recording ? next : -1;
        if (side != 0) {
            // Direction chevron just beyond the filled part of the side to go.
            float done = side < 0 ? left : right;
            float t = side < 0 ? Math.max(0, 0.5f - 0.5f * done - 0.07f) : Math.min(1, 0.5f + 0.5f * done + 0.07f);
            float[] p = point(t);
            float[] q = point(t + side * 0.01f);
            canvas.save();
            canvas.translate(p[0], p[1]);
            canvas.rotate((float) Math.toDegrees(Math.atan2(q[1] - p[1], q[0] - p[0])));
            stroke.setColor(recording ? blue : pending);
            stroke.setStrokeWidth(1.6f);
            path.reset();
            path.moveTo(-3, -3.6f);
            path.lineTo(1.6f, 0);
            path.lineTo(-3, 3.6f);
            canvas.drawPath(path, stroke);
            canvas.restore();
        }
    }

    private void drawDoor(Canvas canvas) {
        stroke.setColor(inkMuted);
        stroke.setStrokeWidth(0.7f);
        stroke.setPathEffect(axisDash);
        canvas.drawLine(CX, 2, CX, 68, stroke);
        stroke.setPathEffect(null);

        canvas.save();
        canvas.clipPath(door);
        stroke.setColor(withAlpha(ink, 0.3f));
        stroke.setStrokeWidth(0.6f);
        for (float x = 76 - 60; x < 140 + 4; x += 6.4f) canvas.drawLine(x, 62, x + 60, 2, stroke);
        canvas.restore();

        fill.setColor(withAlpha(ink, 0.06f));
        canvas.drawPath(rosettes, fill);
        canvas.drawRect(89, 58, 127, 61.5f, fill);
        stroke.setColor(inkMuted);
        stroke.setStrokeWidth(1);
        canvas.drawPath(door, stroke);
        canvas.drawPath(rosettes, stroke);
        canvas.drawRect(89, 58, 127, 61.5f, stroke);
        fill.setColor(inkMuted);
        canvas.drawRoundRect(101, 61.5f, 115, 64.1f, 1.1f, 1.1f, fill);
    }

    private void drawBalloons(Canvas canvas) {
        for (int i = 0; i < BALLOONS.length; i++) {
            float x = BALLOONS[i][0];
            float y = BALLOONS[i][1];
            boolean done = recording && (i == 1 || (i == 0 ? left >= 1 : right >= 1));
            boolean active = recording ? !done && next == (i == 0 ? -1 : 1) : i == 1;
            stroke.setStrokeWidth(1);
            if (done) {
                fill.setColor(ink);
                canvas.drawCircle(x, y, 7.5f, fill);
                stroke.setColor(0xFFFFFFFF);
                stroke.setStrokeWidth(1.6f);
                path.reset();
                path.moveTo(x - 3, y + 0.2f);
                path.lineTo(x - 1, y + 2.3f);
                path.lineTo(x + 3, y - 2.1f);
                canvas.drawPath(path, stroke);
            } else if (active) {
                fill.setColor(blue);
                canvas.drawCircle(x, y, 7.5f, fill);
                text.setColor(0xFFFFFFFF);
                canvas.drawText(LABELS[i], x, y + 3.4f, text);
            } else {
                fill.setColor(paper);
                canvas.drawCircle(x, y, 7.5f, fill);
                stroke.setColor(pending);
                stroke.setPathEffect(balloonDash);
                canvas.drawCircle(x, y, 7.5f, stroke);
                stroke.setPathEffect(null);
                text.setColor(pending);
                canvas.drawText(LABELS[i], x, y + 3.4f, text);
            }
        }
    }

    /** Camera glyph on the arc, looking at the left rosette, the screw or the right rosette. */
    private void drawCamera(Canvas canvas) {
        float t = Math.max(-0.04f, Math.min(1.04f, position));
        float[] p = point(t);
        float k = Math.max(0, Math.min(1, t));
        float tx = k < 0.5f ? lerp(71, CX, k * 2) : lerp(CX, 145, k * 2 - 1);
        float ty = k < 0.5f ? lerp(31, 62, k * 2) : lerp(62, 31, k * 2 - 1);
        canvas.save();
        canvas.translate(p[0], p[1]);
        canvas.rotate((float) Math.toDegrees(Math.atan2(ty - p[1], tx - p[0])));
        fill.setColor(withAlpha(blue, 0.14f));
        path.reset();
        path.moveTo(2, 0);
        path.lineTo(34, -10.4f);
        path.lineTo(34, 10.4f);
        path.close();
        canvas.drawPath(path, fill);
        fill.setColor(blue);
        canvas.drawRoundRect(-1.8f, -7, 1.8f, 7, 1.2f, 1.2f, fill);
        canvas.restore();
    }

    /** Point on the lower half ellipse: t = 0 left end, 1 right end. */
    private static float[] point(float t) {
        double theta = Math.PI * (1 - t);
        return new float[]{(float) (CX + RX * Math.cos(theta)), (float) (CY + RY * Math.sin(theta))};
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    static int withAlpha(int color, float alpha) {
        return (Math.round(alpha * 255) << 24) | (color & 0xFFFFFF);
    }
}
