package dev.zylinderscan;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;

/** Light drawing paper with a faint 8dp grid; stays light in dark mode. Provides the outline for shadow and clipping. */
final class PaperDrawable extends Drawable {
    private final float radius;
    private final float grid;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint lines = new Paint();
    private final Paint edge = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF bounds = new RectF();
    private final Path shape = new Path();

    PaperDrawable(Context context, float radiusDp) {
        float density = context.getResources().getDisplayMetrics().density;
        radius = radiusDp * density;
        grid = 8 * density;
        fill.setColor(context.getColor(R.color.paper));
        lines.setColor(context.getColor(R.color.paper_grid));
        lines.setStrokeWidth(Math.max(1, density * 0.75f));
        edge.setStyle(Paint.Style.STROKE);
        edge.setStrokeWidth(Math.max(1, density * 0.5f));
        edge.setColor(0x1F000000);
    }

    @Override protected void onBoundsChange(Rect b) {
        bounds.set(b);
        shape.reset();
        shape.addRoundRect(bounds, radius, radius, Path.Direction.CW);
    }

    @Override public void draw(Canvas canvas) {
        canvas.drawPath(shape, fill);
        canvas.save();
        canvas.clipPath(shape);
        for (float x = bounds.left + grid; x < bounds.right; x += grid) canvas.drawLine(x, bounds.top, x, bounds.bottom, lines);
        for (float y = bounds.top + grid; y < bounds.bottom; y += grid) canvas.drawLine(bounds.left, y, bounds.right, y, lines);
        canvas.restore();
        canvas.drawPath(shape, edge);
    }

    @Override public void getOutline(Outline outline) {
        outline.setRoundRect(getBounds(), radius);
    }

    @Override public void setAlpha(int alpha) {
        fill.setAlpha(alpha);
    }

    @Override public void setColorFilter(ColorFilter filter) {
        fill.setColorFilter(filter);
    }

    @Override public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}
