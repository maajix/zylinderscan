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
 * Dimensioned top view of the cylinder (mockup m11, 304 units wide). Compact mode is the flatter
 * placeholder in the analysis card; the full mode shows the measured lengths with Innen/Außen badges.
 */
public final class DrawingView extends View {
    enum State { PENDING, MEASURED, EMPTY }

    private static final float CENTER = 152;
    private static final float DIM_Y = 72;
    private static final float OUTER_LEFT = 61;
    private static final float OUTER_RIGHT = 243;

    private final int ink;
    private final int inkMuted;
    private final int pending;
    private final int blue;
    private final int metal;
    private final float textScale;
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF box = new RectF();
    private final DashPathEffect axisDash = new DashPathEffect(new float[]{9, 2.2f, 1.6f, 2.2f}, 0);
    private final DashPathEffect calcDash = new DashPathEffect(new float[]{3, 2.4f}, 0);
    private final DashPathEffect hiddenDash = new DashPathEffect(new float[]{2.4f, 1.6f}, 0);

    private boolean compact;
    private State state = State.PENDING;
    private String left = "";
    private String right = "";
    private String screw = "";
    private boolean innerLeft = true;
    private String innerLabel = "Innen";
    private String outerLabel = "Außen";

    public DrawingView(Context context, AttributeSet attrs) {
        super(context, attrs);
        ink = context.getColor(R.color.ink);
        inkMuted = context.getColor(R.color.ink_muted);
        pending = context.getColor(R.color.ink_pending);
        blue = context.getColor(R.color.ink_blue);
        metal = context.getColor(R.color.metal);
        // Lettering follows the font size setting, capped so the numbers stay between the extension lines.
        textScale = Math.min(1.5f, context.getResources().getConfiguration().fontScale);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        text.setTextAlign(Paint.Align.CENTER);
    }

    void setCompact(boolean compact) {
        this.compact = compact;
        requestLayout();
    }

    void setLabels(String inner, String outer) {
        innerLabel = inner;
        outerLabel = outer;
    }

    void showPending(String screwLabel) {
        state = State.PENDING;
        screw = screwLabel;
        invalidate();
    }

    void showMeasured(String leftValue, String rightValue, boolean innerLeft, String screwLabel) {
        state = State.MEASURED;
        left = leftValue;
        right = rightValue;
        this.innerLeft = innerLeft;
        screw = screwLabel;
        invalidate();
    }

    void showEmpty(String screwLabel) {
        state = State.EMPTY;
        screw = screwLabel;
        invalidate();
    }

    // Viewport in drawing units: full 304 x 244, compact 216 x 134.
    private float vx() { return compact ? 44 : 0; }
    private float vy() { return compact ? 40 : 0; }
    private float vw() { return compact ? 216 : 304; }
    private float vh() { return compact ? 134 : 244; }
    private float doorBottom() { return compact ? 154 : 214; }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec);
        int height = Math.round(width * vh() / vw());
        if (MeasureSpec.getMode(heightSpec) == MeasureSpec.AT_MOST) {
            int max = MeasureSpec.getSize(heightSpec);
            if (height > max) {
                height = max;
                width = Math.round(max * vw() / vh());
            }
        }
        setMeasuredDimension(resolveSize(width, widthSpec), resolveSize(height, heightSpec));
    }

    @Override protected void onDraw(Canvas canvas) {
        float scale = Math.min(getWidth() / vw(), getHeight() / vh());
        canvas.save();
        canvas.translate((getWidth() - vw() * scale) / 2, (getHeight() - vh() * scale) / 2);
        canvas.scale(scale, scale);
        canvas.translate(-vx(), -vy());
        drawSection(canvas);
        drawDimensions(canvas);
        if (!compact) drawScrewNote(canvas);
        if (!compact && state == State.MEASURED) drawBadges(canvas);
        canvas.restore();
    }

    private void drawSection(Canvas canvas) {
        float bottom = doorBottom();
        stroke.setPathEffect(axisDash);
        stroke.setColor(inkMuted);
        stroke.setStrokeWidth(0.7f);
        canvas.drawLine(CENTER, 38, CENTER, bottom + 22, stroke);
        stroke.setPathEffect(null);

        path.reset();
        path.moveTo(82, bottom);
        path.lineTo(82, 94);
        path.cubicTo(104, 86, 122, 102, 152, 94);
        path.cubicTo(182, 86, 200, 86, 222, 94);
        path.lineTo(222, bottom);
        path.close();
        canvas.save();
        canvas.clipPath(path);
        stroke.setColor(GuideView.withAlpha(ink, 0.42f));
        stroke.setStrokeWidth(0.75f);
        for (float x = 82 - 140; x < 222 + 8; x += 7.8f) canvas.drawLine(x, bottom + 4, x + 140, bottom - 136, stroke);
        canvas.restore();
        stroke.setColor(ink);
        stroke.setStrokeWidth(1.3f);
        canvas.drawPath(path, stroke);

        float top = compact ? 101 : 106;
        float low = compact ? 139 : 176;
        drawRosette(canvas, 82, -1, top, low);
        drawRosette(canvas, 222, 1, top, low);

        fill.setColor(metal);
        canvas.drawRect(110, bottom, 194, bottom + 7, fill);
        stroke.setColor(ink);
        stroke.setStrokeWidth(1.3f);
        canvas.drawRect(110, bottom, 194, bottom + 7, stroke);
        fill.setColor(ink);
        canvas.drawRoundRect(135.9f, bottom + 7, 168.1f, bottom + 12, 2.2f, 2.2f, fill);

        stroke.setPathEffect(hiddenDash);
        stroke.setColor(inkMuted);
        stroke.setStrokeWidth(0.8f);
        float hiddenTop = compact ? 124 : 150;
        canvas.drawLine(146, hiddenTop, 146, bottom, stroke);
        canvas.drawLine(158, hiddenTop, 158, bottom, stroke);
        stroke.setPathEffect(null);
    }

    private void drawRosette(Canvas canvas, float face, int outward, float top, float low) {
        float outer = face + outward * 21;
        path.reset();
        path.moveTo(face, top);
        path.lineTo(outer - outward * 5, top);
        path.quadTo(outer, top, outer, top + 5);
        path.lineTo(outer, low - 5);
        path.quadTo(outer, low, outer - outward * 5, low);
        path.lineTo(face, low);
        path.close();
        if (state == State.PENDING) {
            fill.setColor(GuideView.withAlpha(blue, 0.12f));
            canvas.drawPath(path, fill);
            stroke.setColor(blue);
            stroke.setStrokeWidth(1.4f);
            stroke.setPathEffect(calcDash);
            canvas.drawPath(path, stroke);
            stroke.setPathEffect(null);
            return;
        }
        if (state == State.EMPTY) {
            stroke.setColor(pending);
            stroke.setStrokeWidth(1.2f);
            stroke.setPathEffect(calcDash);
            canvas.drawPath(path, stroke);
            stroke.setPathEffect(null);
            return;
        }
        fill.setColor(metal);
        canvas.drawPath(path, fill);
        canvas.save();
        canvas.clipPath(path);
        stroke.setColor(GuideView.withAlpha(ink, 0.35f));
        stroke.setStrokeWidth(0.55f);
        for (float y = top - 30; y < low + 30; y += 4.2f) canvas.drawLine(Math.min(face, outer), y, Math.max(face, outer), y + 21, stroke);
        canvas.restore();
        stroke.setColor(ink);
        stroke.setStrokeWidth(1.3f);
        canvas.drawPath(path, stroke);
    }

    private void drawDimensions(Canvas canvas) {
        boolean measured = state == State.MEASURED;
        int color = state == State.PENDING ? blue : measured ? ink : pending;
        stroke.setColor(color);
        stroke.setStrokeWidth(0.7f);
        if (!measured) stroke.setPathEffect(calcDash);
        canvas.drawLine(OUTER_LEFT, 66, OUTER_LEFT, 102, stroke);
        canvas.drawLine(OUTER_RIGHT, 66, OUTER_RIGHT, 102, stroke);
        stroke.setStrokeWidth(0.9f);
        canvas.drawLine(OUTER_LEFT, DIM_Y, OUTER_RIGHT, DIM_Y, stroke);
        stroke.setPathEffect(null);
        fill.setColor(color);
        arrow(canvas, OUTER_LEFT, 1);
        arrow(canvas, CENTER, -1);
        arrow(canvas, CENTER, 1);
        arrow(canvas, OUTER_RIGHT, -1);

        float leftX = (OUTER_LEFT + CENTER) / 2 + 0.5f;
        float rightX = (CENTER + OUTER_RIGHT) / 2 + 0.5f;
        if (measured) {
            text.setColor(ink);
            text.setTypeface(Typeface.create("sans-serif-condensed", Typeface.BOLD));
            text.setFontFeatureSettings("tnum");
            text.setTextSize(22 * textScale);
            canvas.drawText(left, leftX, DIM_Y - 9, text);
            canvas.drawText(right, rightX, DIM_Y - 9, text);
        } else {
            fill.setColor(GuideView.withAlpha(state == State.PENDING ? blue : pending, 0.22f));
            canvas.drawRoundRect(leftX - 17, DIM_Y - 20, leftX + 17, DIM_Y - 10, 5, 5, fill);
            canvas.drawRoundRect(rightX - 17, DIM_Y - 20, rightX + 17, DIM_Y - 10, 5, 5, fill);
        }
    }

    /** Filled arrow head with its tip at x on the dimension line, pointing in direction dir. */
    private void arrow(Canvas canvas, float x, int dir) {
        path.reset();
        path.moveTo(x, DIM_Y);
        path.lineTo(x + dir * 10, DIM_Y - 3);
        path.lineTo(x + dir * 10, DIM_Y + 3);
        path.close();
        canvas.drawPath(path, fill);
    }

    private void drawScrewNote(Canvas canvas) {
        float bottom = doorBottom();
        stroke.setColor(ink);
        stroke.setStrokeWidth(0.8f);
        path.reset();
        path.moveTo(167, bottom + 11);
        path.lineTo(188, bottom + 22);
        path.lineTo(302, bottom + 22);
        canvas.drawPath(path, stroke);
        fill.setColor(ink);
        canvas.drawCircle(167, bottom + 11, 1.6f, fill);
        text.setColor(inkMuted);
        text.setTypeface(Typeface.create("sans-serif-condensed", Typeface.ITALIC));
        text.setFontFeatureSettings(null);
        text.setTextSize(10 * textScale);
        text.setLetterSpacing(0.06f);
        text.setTextAlign(Paint.Align.LEFT);
        canvas.drawText(screw, 192, bottom + 19, text);
        text.setTextAlign(Paint.Align.CENTER);
        text.setLetterSpacing(0);
    }

    private void drawBadges(Canvas canvas) {
        badge(canvas, 106.5f, innerLeft);
        badge(canvas, 197.5f, !innerLeft);
    }

    private void badge(Canvas canvas, float x, boolean inner) {
        String label = inner ? innerLabel : outerLabel;
        text.setTypeface(Typeface.create("sans-serif-condensed", Typeface.BOLD_ITALIC));
        text.setFontFeatureSettings(null);
        text.setTextSize(12 * textScale);
        float half = Math.max(33, text.measureText(label) / 2 + 10);
        float h = 13 * Math.max(1, textScale * 0.9f);
        box.set(x - half, 15 - h, x + half, 15 + h);
        if (inner) {
            fill.setColor(blue);
            canvas.drawRoundRect(box, h, h, fill);
            text.setColor(0xFFFFFFFF);
        } else {
            stroke.setColor(ink);
            stroke.setStrokeWidth(1.3f);
            canvas.drawRoundRect(box, h, h, stroke);
            text.setColor(ink);
        }
        Paint.FontMetrics m = text.getFontMetrics();
        canvas.drawText(label, x, 15 - (m.ascent + m.descent) / 2, text);
    }
}
