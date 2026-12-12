package com.uurustdesk;

import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;

/** 用原版布局的 dp 坐标绘制鼠标外壳、按键和十字滚轮。 */
final class VirtualMouseArt {
    private static final int SHELL = 0xFFDEEAFF;
    private static final int PRESSED = 0xFF8CB8FF;
    private static final int BORDER = 0xFF8A8D91;
    private static final int WHITE = 0xFFFFFFFF;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path left = leftShell();
    private final Path bottom = bottomShell();
    private final Path triangle = polygon(0, -3.4f, -3.5f, 1, 3.5f, 1);
    private final Path wheelCross = wheelCross();
    private final Path thumb = new Path();

    VirtualMouseArt() {
        thumb.setFillType(Path.FillType.EVEN_ODD);
        thumb.addRoundRect(10, 8, 26, 28, 7, 7, Path.Direction.CW);
        thumb.addRoundRect(11.5f, 17, 24.5f, 18.5f, 0.75f, 0.75f, Path.Direction.CW);
        thumb.addRoundRect(17.25f, 9.5f, 18.75f, 16, 0.75f, 0.75f, Path.Direction.CW);
    }

    void drawThumb(Canvas canvas) {
        paint.setColor(0xA8000000);
        canvas.drawCircle(18, 18, 16, paint);
        paint.setColor(WHITE);
        canvas.drawPath(thumb, paint);
    }

    void drawMouse(Canvas canvas, boolean leftDown, boolean rightDown, boolean middleDown,
                   boolean bodyDown) {
        int saved = canvas.save();
        canvas.translate(24, 0);
        drawShell(canvas, left, leftDown);
        canvas.translate(108, 0);
        canvas.scale(-1, 1);
        drawShell(canvas, left, rightDown);
        canvas.restoreToCount(saved);

        saved = canvas.save();
        canvas.translate(24, 68);
        drawShell(canvas, bottom, bodyDown);
        canvas.restoreToCount(saved);

        drawKey(canvas, 11, 47, false);
        drawArrow(canvas, 78, 22, 0, BORDER);
        drawArrow(canvas, 78, 36, 180, BORDER);
        drawKey(canvas, 55, 83, middleDown);
        paint.setColor(BORDER);
        canvas.drawRoundRect(72, 64, 84, 66, 1, 1, paint);
        canvas.drawRoundRect(72, 72, 84, 74, 1, 1, paint);

        paint.setColor(0x33F0F2F5);
        canvas.drawCircle(144, 12, 12, paint);
        stroke(WHITE, 1.5f);
        paint.setStrokeCap(Paint.Cap.ROUND);
        canvas.drawLine(140, 8, 148, 16, paint);
        canvas.drawLine(148, 8, 140, 16, paint);
        paint.setStrokeCap(Paint.Cap.BUTT);
        paint.setStyle(Paint.Style.FILL);
    }

    void drawWheel(Canvas canvas, float horizontal, float vertical) {
        paint.setColor(0x80000000);
        canvas.drawPath(wheelCross, paint);
        stroke(BORDER, 1);
        canvas.drawPath(wheelCross, paint);
        paint.setStyle(Paint.Style.FILL);
        drawArrow(canvas, 55, 13, 0, BORDER);
        drawArrow(canvas, 97, 55, 90, BORDER);
        drawArrow(canvas, 55, 97, 180, BORDER);
        drawArrow(canvas, 13, 55, 270, BORDER);
        float x = 55 + 40 * horizontal;
        float y = 55 + 40 * vertical;
        paint.setColor(WHITE);
        canvas.drawCircle(x, y, 15, paint);
        paint.setColor(PRESSED);
        canvas.drawCircle(x, y, 13.75f, paint);
    }

    private void drawShell(Canvas canvas, Path shape, boolean pressed) {
        paint.setColor(pressed ? PRESSED : SHELL);
        canvas.drawPath(shape, paint);
        int saved = canvas.save();
        canvas.clipPath(shape);
        if (!pressed) {
            stroke(WHITE, 5);
            canvas.drawPath(shape, paint);
        }
        stroke(BORDER, 4);
        canvas.drawPath(shape, paint);
        paint.setStyle(Paint.Style.FILL);
        canvas.restoreToCount(saved);
    }

    private void drawKey(Canvas canvas, float top, float bottom, boolean pressed) {
        paint.setColor(BORDER);
        canvas.drawRoundRect(64, top, 92, bottom, 8, 8, paint);
        paint.setColor(pressed ? PRESSED : WHITE);
        canvas.drawRoundRect(66, top + 2, 90, bottom - 2, 6, 6, paint);
        if (!pressed) {
            paint.setColor(SHELL);
            canvas.drawRoundRect(66.5f, top + 2.5f, 89.5f, bottom - 2.5f, 5.5f, 5.5f, paint);
        }
    }

    private void drawArrow(Canvas canvas, float x, float y, int angle, int color) {
        int saved = canvas.save();
        canvas.translate(x, y);
        canvas.rotate(angle);
        paint.setColor(color);
        canvas.drawPath(triangle, paint);
        canvas.restoreToCount(saved);
    }

    private void stroke(int color, float width) {
        paint.setColor(color);
        paint.setStrokeWidth(width);
        paint.setStyle(Paint.Style.STROKE);
    }

    private static Path leftShell() {
        Path path = new Path();
        path.moveTo(0, 40);
        path.arcTo(0, 0, 80, 80, 180, 90, false);
        path.lineTo(55, 0);
        path.lineTo(55, 13);
        path.lineTo(48, 13);
        path.arcTo(42, 13, 54, 25, 270, -90, false);
        path.lineTo(42, 39);
        path.arcTo(42, 33, 54, 45, 180, -90, false);
        path.lineTo(55, 45);
        path.lineTo(55, 57);
        path.lineTo(48, 57);
        path.arcTo(42, 57, 54, 69, 270, -90, false);
        path.lineTo(42, 70);
        path.lineTo(0, 70);
        path.close();
        return path;
    }

    private static Path bottomShell() {
        Path path = new Path();
        path.moveTo(0, 0);
        path.lineTo(42, 0);
        path.lineTo(42, 7);
        path.arcTo(42, 1, 54, 13, 180, -90, false);
        path.lineTo(60, 13);
        path.arcTo(54, 1, 66, 13, 90, -90, false);
        path.lineTo(66, 0);
        path.lineTo(108, 0);
        path.lineTo(108, 21);
        path.arcTo(48, -9, 108, 51, 0, 90, false);
        path.lineTo(30, 51);
        path.arcTo(0, -9, 60, 51, 90, 90, false);
        path.close();
        return path;
    }

    private static Path wheelCross() {
        Path path = new Path();
        Matrix rotation = new Matrix();
        rotation.setRotate(-90, 55, 55);
        path.moveTo(38, 8);
        for (int arm = 0; arm < 4; arm++) {
            path.quadTo(38, 1, 45, 1);
            path.lineTo(65, 1);
            path.quadTo(72, 1, 72, 8);
            path.lineTo(72, 35);
            path.quadTo(72, 38, 75, 38);
            path.lineTo(102, 38);
            path.transform(rotation);
        }
        path.close();
        return path;
    }

    private static Path polygon(float... points) {
        Path path = new Path();
        path.moveTo(points[0], points[1]);
        for (int i = 2; i < points.length; i += 2) path.lineTo(points[i], points[i + 1]);
        path.close();
        return path;
    }
}
