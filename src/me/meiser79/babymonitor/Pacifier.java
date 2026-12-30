package me.meiser79.babymonitor;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;

/**
 * The plugin's pacifier, from the front, in one colour: its shield behind the ring, the teat's foot
 * seen through it and the knob on top, as in the plugin's icon and the app's button. The icon set
 * has no pacifier. Strokes on a grid of 256, filling its bounds like the icons beside it.
 */
final class Pacifier extends Drawable {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path strokes = new Path();
    private final Path knob = new Path();

    Pacifier(int color) {
        paint.setColor(color);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(19);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        // The shield.
        strokes.moveTo(79, 170);
        strokes.cubicTo(51, 160, 31, 142, 31.8f, 118);
        strokes.cubicTo(33, 90, 59, 70, 93, 70);
        strokes.cubicTo(115, 70, 131, 58, 147, 46);
        strokes.cubicTo(163, 34, 191, 30, 211, 44);
        strokes.cubicTo(231, 60, 229, 98, 211, 130);
        // The ring, open where the knob covers it.
        strokes.arcTo(new RectF(147 - 68, 155 - 68, 147 + 68, 155 + 68), -94.5f, 330.5f, true);
        // The teat's foot.
        strokes.arcTo(new RectF(146.9f - 38, 157 - 38, 146.9f + 38, 157 + 38), -68f, 279.1f, true);
        strokes.moveTo(115, 171);
        strokes.quadTo(149, 168, 181, 148.4f);
        knob.addCircle(133, 115, 29, Path.Direction.CW);
    }

    @Override public void draw(Canvas canvas) {
        android.graphics.Rect b = getBounds();
        int save = canvas.save();
        canvas.translate(b.left, b.top);
        canvas.scale(b.width() / 256f, b.height() / 256f);
        // The strokes span 212 of the 256, around (128.5, 129); they fill 248, in the middle.
        canvas.translate(128, 128);
        canvas.scale(248f / 212.5f, 248f / 212.5f);
        canvas.translate(-128.5f, -129f);
        canvas.drawPath(strokes, paint);
        canvas.drawPath(knob, paint);
        canvas.restoreToCount(save);
    }

    @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); invalidateSelf(); }
    @Override public void setColorFilter(ColorFilter filter) { paint.setColorFilter(filter); invalidateSelf(); }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    @Override public int getIntrinsicWidth() { return -1; }
    @Override public int getIntrinsicHeight() { return -1; }
}
