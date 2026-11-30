package com.orbita.ide;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PathMeasure;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.SystemClock;
import android.view.View;
import android.view.animation.PathInterpolator;

final class OrbitOnboardingMotion {
    static final int BLACK = 0xff080808;
    static final int MINT = 0xff4cec94;
    static final PathInterpolator EASE = new PathInterpolator(.18f, .82f, .22f, 1f);

    static final class Horizon extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF planet = new RectF();
        private final Path arc = new Path();
        private final PathMeasure orbit = new PathMeasure();
        private final Path flare = new Path();
        private Shader rim;
        private Shader haze;
        private float span;
        private long changed = 0;

        Horizon(Context context) {
            super(context);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        void lightSweep() {
            changed = SystemClock.uptimeMillis();
            invalidate();
        }

        @Override protected void onSizeChanged(int width, int height, int previousWidth, int previousHeight) {
            if (width == 0 || height == 0) return;
            span = Math.min(width, height * .93f);
            float x = width + span * .073f;
            float y = span * .94f;
            planet.set(x - span * .59f, y - span * .59f, x + span * .59f, y + span * .59f);
            arc.rewind();
            arc.addArc(planet, 193, 96);
            orbit.setPath(arc, false);
            rim = new LinearGradient(x - span * .60f, y, x, y - span * .59f,
                    new int[]{0x00101010, 0x11101010, 0x996e6e6e, 0xffdddddd, 0x15565656},
                    new float[]{0, .33f, .59f, .78f, 1}, Shader.TileMode.CLAMP);
            haze = new LinearGradient(0, 0, width, height,
                    new int[]{0xff101010, BLACK, 0xff050505}, new float[]{0, .48f, 1}, Shader.TileMode.CLAMP);
        }

        @Override protected void onDraw(Canvas canvas) {
            if (rim == null) return;
            paint.setStyle(Paint.Style.FILL);
            paint.setShader(haze);
            canvas.drawPaint(paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setShader(rim);
            for (int ring = 16; ring >= 1; ring--) {
                float fraction = ring / 16f;
                paint.setStrokeWidth(span * .097f * fraction);
                paint.setAlpha(Math.round(3 + 9 * (1f - fraction)));
                canvas.drawPath(arc, paint);
            }
            paint.setAlpha(150);
            paint.setStrokeWidth(Math.max(1f, span * .0023f));
            canvas.drawPath(arc, paint);

            long elapsed = SystemClock.uptimeMillis() - changed;
            if (elapsed < 1250 && ValueAnimator.areAnimatorsEnabled() && isShown()) {
                float time = elapsed / 1250f;
                float center = (.25f + EASE.getInterpolation(time) * .68f) * orbit.getLength();
                float radius = .16f * orbit.getLength();
                flare.rewind();
                orbit.getSegment(center - radius, center + radius, flare, true);
                paint.setAlpha((int) (105 * Math.sin(Math.PI * time)));
                paint.setStrokeWidth(Math.max(2f, span * .0035f));
                canvas.drawPath(flare, paint);
                postInvalidateOnAnimation();
            }
            paint.setShader(null);
            paint.setAlpha(255);
        }
    }

    static final class Checkmark extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path check = new Path();
        private final Path visible = new Path();
        private final PathMeasure measure = new PathMeasure();
        private long started;

        Checkmark(Context context) {
            super(context);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            started = SystemClock.uptimeMillis();
        }

        @Override protected void onSizeChanged(int w, int h, int oldW, int oldH) {
            check.rewind();
            check.moveTo(w * .24f, h * .53f);
            check.lineTo(w * .42f, h * .70f);
            check.lineTo(w * .77f, h * .32f);
            measure.setPath(check, false);
        }

        @Override protected void onDraw(Canvas canvas) {
            float progress = ValueAnimator.areAnimatorsEnabled()
                    ? Math.max(0f, Math.min(1f, (SystemClock.uptimeMillis() - started - 90) / 460f)) : 1f;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStrokeWidth(getWidth() * .11f);
            paint.setColor(MINT);
            visible.rewind();
            measure.getSegment(0, measure.getLength() * EASE.getInterpolation(progress), visible, true);
            canvas.drawPath(visible, paint);
            if (progress < 1f && isShown()) postInvalidateOnAnimation();
        }
    }
}
