package dev.zylinderscan;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

/**
 * Over the camera: before the lock is tapped a reticle in the middle; after that the target ring on the
 * lock and the fixed centre dot (bring the ring around the dot), with a dashed line towards the lock, a
 * dashed target circle for the distance, or an edge marker when the lock is off screen.
 * show() may be called from the GL thread on every frame; the view only redraws.
 */
public final class AimView extends View {
    interface TapListener {
        /** x, y: 0..1 of the view; the middle when tapped through accessibility. */
        void onTap(float x, float y);
    }

    /**
     * ndcX/ndcY: the lock on screen (-1..1, y up); inFront false: behind the camera. ringScale: target
     * distance / distance (1 = right distance, NaN = unknown: estimated lock, dashed ring).
     */
    record State(boolean anchored, boolean inFront, float ndcX, float ndcY, float ringScale, ScanGuide.Hint hint) {
        static final State TAP = new State(false, false, 0, 0, Float.NaN, ScanGuide.Hint.TAP);
    }

    private final float density = getResources().getDisplayMetrics().density;
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dashed = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final int white = 0xFFFFFFFF;
    private final int yellow;
    private final int green;
    private final int ink;
    private final int touchSlop;
    private volatile State state;
    private TapListener listener;
    private boolean tapEnabled;
    private float downX;
    private float downY;
    private boolean touchClick;

    public AimView(Context context, AttributeSet attrs) {
        super(context, attrs);
        yellow = context.getColor(R.color.accent_yellow);
        green = context.getColor(R.color.dot_ready);
        ink = context.getColor(R.color.ink);
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        int shadow = 0x73000000;
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setShadowLayer(dp(3), 0, dp(1), shadow);
        dashed.setStyle(Paint.Style.STROKE);
        dashed.setStrokeCap(Paint.Cap.ROUND);
        dashed.setStrokeWidth(dp(2.5f));
        dashed.setPathEffect(new DashPathEffect(new float[]{dp(5), dp(5)}, 0));
        dashed.setShadowLayer(dp(3), 0, dp(1), shadow);
        fill.setStyle(Paint.Style.FILL);
        fill.setShadowLayer(dp(3), 0, dp(1), shadow);
    }

    void setTapListener(TapListener listener) {
        this.listener = listener;
    }

    /** Taps place the lock only on the camera screen before a recording. */
    void setTapEnabled(boolean enabled) {
        tapEnabled = enabled;
        setClickable(enabled);
        setImportantForAccessibility(enabled ? IMPORTANT_FOR_ACCESSIBILITY_YES : IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    /** Any thread. null hides the overlay. */
    void show(State next) {
        State current = state;
        if (next == null ? current == null : next.equals(current)) return;
        state = next;
        postInvalidateOnAnimation();
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (!tapEnabled || listener == null) return false;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                downX = event.getX();
                downY = event.getY();
            }
            case MotionEvent.ACTION_UP -> {
                if (Math.hypot(event.getX() - downX, event.getY() - downY) <= touchSlop
                        && event.getEventTime() - event.getDownTime() < ViewConfiguration.getLongPressTimeout()) {
                    touchClick = true;
                    performClick();
                    touchClick = false;
                    listener.onTap(event.getX() / getWidth(), event.getY() / getHeight());
                }
            }
            default -> { }
        }
        return true;
    }

    @Override public boolean performClick() {
        boolean handled = super.performClick();
        // TalkBack: the lock in the middle of the picture.
        if (!touchClick && tapEnabled && listener != null) listener.onTap(0.5f, 0.5f);
        return handled;
    }

    @Override protected void onDraw(Canvas canvas) {
        State s = state;
        if (s == null) return;
        float cx = getWidth() / 2f, cy = getHeight() / 2f;
        if (!s.anchored()) {
            drawReticle(canvas, cx, cy);
            return;
        }
        boolean ok = s.hint() == ScanGuide.Hint.OK || s.hint() == ScanGuide.Hint.TOO_FAST
                || s.hint() == ScanGuide.Hint.MORE_FRAMES;
        int accent = ok ? green : yellow;
        float x = (s.ndcX() + 1) / 2 * getWidth();
        float y = (1 - s.ndcY()) / 2 * getHeight();
        boolean onScreen = s.inFront() && Math.abs(s.ndcX()) <= 1 && Math.abs(s.ndcY()) <= 1;
        float scale = Float.isNaN(s.ringScale()) ? 1 : Math.max(0.45f, Math.min(1.8f, s.ringScale()));
        float ring = dp(34) * scale;
        float dot = dp(8);

        if (!onScreen) {
            drawEdgeCue(canvas, cx, cy, s, dot);
        } else {
            boolean distance = s.hint() == ScanGuide.Hint.CLOSER || s.hint() == ScanGuide.Hint.FARTHER;
            if (distance) {
                dashed.setColor(white);
                dashed.setStrokeWidth(dp(2));
                canvas.drawCircle(x, y, dp(34), dashed);
            }
            if (Float.isNaN(s.ringScale())) {
                // Distance only estimated (no measured point on the lock): the ring is dashed.
                dashed.setColor(ok ? green : white);
                dashed.setStrokeWidth(dp(2.5f));
                canvas.drawCircle(x, y, ring, dashed);
            } else {
                stroke.setColor(ok ? green : white);
                stroke.setStrokeWidth(dp(2.5f));
                canvas.drawCircle(x, y, ring, stroke);
            }
            stroke.setColor(ok ? green : white);
            stroke.setStrokeWidth(dp(2));
            float a = ring + dp(6), b = ring + dp(13);
            canvas.drawLine(x, y - a, x, y - b, stroke);
            canvas.drawLine(x, y + a, x, y + b, stroke);
            canvas.drawLine(x - a, y, x - b, y, stroke);
            canvas.drawLine(x + a, y, x + b, y, stroke);
            boolean offset = s.hint() == ScanGuide.Hint.CENTER || s.hint() == ScanGuide.Hint.LOWER
                    || s.hint() == ScanGuide.Hint.HIGHER;
            float gap = (float) Math.hypot(x - cx, y - cy);
            if (offset && gap > ring + dot + dp(16)) drawArrowLine(canvas, cx, cy, x, y, dot + dp(4), ring + dp(4));
        }
        fill.setColor(accent);
        canvas.drawCircle(cx, cy, dot, fill);
        stroke.setColor(white);
        stroke.setStrokeWidth(dp(2));
        canvas.drawCircle(cx, cy, dot, stroke);
    }

    /** The mock's tap target: ripple, ring, cross with a gap and a small centre point. */
    private void drawReticle(Canvas canvas, float cx, float cy) {
        stroke.setColor(0x59FFFFFF);
        stroke.setStrokeWidth(dp(1.5f));
        canvas.drawCircle(cx, cy, dp(40), stroke);
        stroke.setColor(white);
        stroke.setStrokeWidth(dp(2));
        canvas.drawCircle(cx, cy, dp(24), stroke);
        float a = dp(14), b = dp(38);
        canvas.drawLine(cx, cy - b, cx, cy - a, stroke);
        canvas.drawLine(cx, cy + a, cx, cy + b, stroke);
        canvas.drawLine(cx - b, cy, cx - a, cy, stroke);
        canvas.drawLine(cx + a, cy, cx + b, cy, stroke);
        fill.setColor(white);
        canvas.drawCircle(cx, cy, dp(2.2f), fill);
    }

    /** Dashed line from the dot towards the ring, ending in an arrow head just before it. */
    private void drawArrowLine(Canvas canvas, float x0, float y0, float x1, float y1, float startGap, float endGap) {
        float length = (float) Math.hypot(x1 - x0, y1 - y0);
        float ux = (x1 - x0) / length, uy = (y1 - y0) / length;
        float head = dp(10);
        float sx = x0 + ux * startGap, sy = y0 + uy * startGap;
        float tipX = x1 - ux * endGap, tipY = y1 - uy * endGap;
        dashed.setColor(yellow);
        dashed.setStrokeWidth(dp(2.5f));
        canvas.drawLine(sx, sy, tipX - ux * head, tipY - uy * head, dashed);
        path.rewind();
        path.moveTo(tipX, tipY);
        path.lineTo(tipX - ux * head - uy * head * 0.65f, tipY - uy * head + ux * head * 0.65f);
        path.lineTo(tipX - ux * head + uy * head * 0.65f, tipY - uy * head - ux * head * 0.65f);
        path.close();
        fill.setColor(yellow);
        canvas.drawPath(path, fill);
    }

    /** Lock off screen or behind: a yellow half disc at the edge in its direction, with an arrow. */
    private void drawEdgeCue(Canvas canvas, float cx, float cy, State s, float dot) {
        float dx = s.ndcX() * cx, dy = -s.ndcY() * cy;
        if (!s.inFront()) {
            dx = -dx;
            dy = -dy;
        }
        if (Math.abs(dx) < 1e-3f && Math.abs(dy) < 1e-3f) dx = -1;
        // Where the ray from the centre leaves the view.
        float t = Math.min(Math.abs(dx) > 1e-3f ? cx / Math.abs(dx) : Float.MAX_VALUE,
                Math.abs(dy) > 1e-3f ? cy / Math.abs(dy) : Float.MAX_VALUE);
        float ex = cx + dx * t, ey = cy + dy * t;
        float length = (float) Math.hypot(ex - cx, ey - cy);
        float ux = (ex - cx) / length, uy = (ey - cy) / length;
        float radius = dp(24);
        dashed.setColor(yellow);
        dashed.setStrokeWidth(dp(2.5f));
        canvas.drawLine(cx + ux * (dot + dp(4)), cy + uy * (dot + dp(4)), ex - ux * (radius + dp(6)),
                ey - uy * (radius + dp(6)), dashed);
        fill.setColor(yellow);
        canvas.drawCircle(ex, ey, radius, fill);
        // Arrow inside the visible half, pointing out of the screen.
        float ax = ex - ux * dp(11), ay = ey - uy * dp(11);
        float arm = dp(6);
        stroke.setColor(ink);
        stroke.setStrokeWidth(dp(2.6f));
        stroke.clearShadowLayer();
        canvas.drawLine(ax - ux * arm, ay - uy * arm, ax + ux * arm, ay + uy * arm, stroke);
        canvas.drawLine(ax + ux * arm, ay + uy * arm, ax + ux * arm - (ux + uy) * arm * 0.7f,
                ay + uy * arm - (uy - ux) * arm * 0.7f, stroke);
        canvas.drawLine(ax + ux * arm, ay + uy * arm, ax + ux * arm - (ux - uy) * arm * 0.7f,
                ay + uy * arm - (uy + ux) * arm * 0.7f, stroke);
        stroke.setShadowLayer(dp(3), 0, dp(1), 0x73000000);
    }

    private float dp(float value) {
        return value * density;
    }
}
