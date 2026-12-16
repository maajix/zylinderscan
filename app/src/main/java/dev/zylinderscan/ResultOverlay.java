package dev.zylinderscan;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;

/** Draws the measured circles onto the overview frame, turned like the live preview. */
final class ResultOverlay {
    private static final int POINTS = 64;

    private ResultOverlay() {}

    /** quarterTurns: clockwise 90° turns from the camera image to the preview orientation. */
    static Bitmap render(ScanFrame frame, CylinderAnalyzer.Measurement m, int quarterTurns) {
        int w = frame.width;
        int h = frame.height;
        int[] pixels = new int[w * h];
        for (int i = 0; i < pixels.length; i++) pixels[i] = 0xff000000 | (frame.gray[i] & 0xff) * 0x010101;
        Bitmap gray = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888);

        int turns = Math.floorMod(quarterTurns, 4);
        boolean swap = (turns & 1) == 1;
        Bitmap out = Bitmap.createBitmap(swap ? h : w, swap ? w : h, Bitmap.Config.ARGB_8888);
        Matrix toView = new Matrix();
        toView.setRotate(90 * turns);
        if (turns == 1) toView.postTranslate(h, 0);
        else if (turns == 2) toView.postTranslate(w, h);
        else if (turns == 3) toView.postTranslate(0, w);
        Canvas canvas = new Canvas(out);
        canvas.drawBitmap(gray, toView, new Paint(Paint.FILTER_BITMAP_FLAG));
        gray.recycle();

        float stroke = Math.max(2f, Math.max(w, h) / 450f);
        drawCircle(canvas, frame, toView, m.screw(), Color.YELLOW, null, stroke);
        drawCircle(canvas, frame, toView, m.leftFace(), Color.GREEN, "L", stroke);
        drawCircle(canvas, frame, toView, m.rightFace(), Color.MAGENTA, "R", stroke);
        return out;
    }

    private static void drawCircle(Canvas canvas, ScanFrame frame, Matrix toView,
            CylinderAnalyzer.Circle3 circle, int color, String label, float stroke) {
        if (circle == null || circle.center() == null || circle.normal() == null || !(circle.radius() > 0)) return;
        double[][] basis = Geo.basis(circle.normal());
        Path path = new Path();
        boolean drawing = false;
        float[] point = new float[2];
        float topX = 0;
        float topY = Float.POSITIVE_INFINITY;
        for (int i = 0; i <= POINTS; i++) {
            double t = 2 * Math.PI * i / POINTS;
            double[] world = Geo.axpy(Geo.axpy(circle.center(), circle.radius() * Math.cos(t), basis[0]),
                    circle.radius() * Math.sin(t), basis[1]);
            double[] pixel = frame.project(world);
            if (pixel == null || !Double.isFinite(pixel[0]) || !Double.isFinite(pixel[1])) {
                drawing = false;
                continue;
            }
            // Pixel centres sit at integer coordinates, bitmap pixels span [u, u + 1].
            point[0] = (float) pixel[0] + 0.5f;
            point[1] = (float) pixel[1] + 0.5f;
            toView.mapPoints(point);
            if (drawing) path.lineTo(point[0], point[1]);
            else path.moveTo(point[0], point[1]);
            drawing = true;
            if (point[1] < topY) {
                topX = point[0];
                topY = point[1];
            }
        }
        Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeWidth(stroke);
        line.setColor(color);
        canvas.drawPath(path, line);
        if (label == null || topY == Float.POSITIVE_INFINITY) return;
        Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        text.setColor(color);
        text.setTextSize(stroke * 14);
        text.setTextAlign(Paint.Align.CENTER);
        text.setShadowLayer(stroke, 0, 0, Color.BLACK);
        canvas.drawText(label, topX, Math.max(topY - stroke * 3, text.getTextSize()), text);
    }
}
