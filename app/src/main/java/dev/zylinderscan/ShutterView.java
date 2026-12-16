package dev.zylinderscan;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

/** Round camera shutter: white disc to start; while recording a stop square inside a ring that fills with the swing. */
public final class ShutterView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF ring = new RectF();
    private final int stop;
    private boolean recording;
    private float progress;

    public ShutterView(Context context, AttributeSet attrs) {
        super(context, attrs);
        stop = context.getColor(R.color.dot_recording);
    }

    void showStart() {
        recording = false;
        invalidate();
    }

    void showRecording(float progress) {
        if (recording && progress == this.progress) return;
        recording = true;
        this.progress = progress;
        invalidate();
    }

    @Override public void setEnabled(boolean enabled) {
        super.setEnabled(enabled);
        setAlpha(enabled ? 1 : 0.4f);
    }

    @Override protected void drawableStateChanged() {
        super.drawableStateChanged();
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        float size = Math.min(getWidth(), getHeight());
        float unit = size / 80;
        float cx = getWidth() / 2f;
        float cy = getHeight() / 2f;
        paint.setStyle(Paint.Style.STROKE);
        if (!recording) {
            paint.setColor(0xFFFFFFFF);
            paint.setStrokeWidth(4 * unit);
            canvas.drawCircle(cx, cy, 38 * unit, paint);
            paint.setStyle(Paint.Style.FILL);
            canvas.drawCircle(cx, cy, (isPressed() ? 28 : 32) * unit, paint);
            return;
        }
        paint.setStrokeWidth(3.5f * unit);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setColor(0x52FFFFFF);
        canvas.drawCircle(cx, cy, 38 * unit, paint);
        paint.setColor(0xFFFFFFFF);
        ring.set(cx - 38 * unit, cy - 38 * unit, cx + 38 * unit, cy + 38 * unit);
        canvas.drawArc(ring, -90, 360 * Math.max(0, Math.min(1, progress)), false, paint);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(stop);
        float half = (isPressed() ? 12 : 14) * unit;
        canvas.drawRoundRect(cx - half, cy - half, cx + half, cy + half, 7 * unit, 7 * unit, paint);
    }
}
