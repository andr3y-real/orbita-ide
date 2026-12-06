package com.orbita.ide;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.os.SystemClock;
import android.view.View;

import java.util.Random;

/** A silver crescent and a planetary horizon painted over the chat's own background. */
final class OrbitConversationBanner extends View {
    static final int HEIGHT_DP = 142;
    private static final int ARRIVAL_MS = 620;
    private static final int DEPARTURE_MS = 900;
    private static final float HORIZON = 165f;
    private static final float MOON_Y = 83f;
    private static final float MOON_RADIUS = 35f;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path horizon = new Path();
    private final Path planet = new Path();
    private final Path crescent = new Path();
    private final Path trail = new Path();
    private final Shader ground = new LinearGradient(0f, HORIZON, 0f, 250f, 0xd9000000,
            0x00000000, Shader.TileMode.CLAMP);
    private final Shader atmosphere = new RadialGradient(0f, 0f, 279f,
            new int[]{0x44eaeaf5, 0x1fbfc0ca, 0x000a0a0a}, new float[]{0f, .42f, 1f},
            Shader.TileMode.CLAMP);
    private final Shader rim = new LinearGradient(-335f, 0f, 335f, 0f,
            new int[]{0x00ffffff, 0x37efeff6, 0xffececf4, 0x37efeff6, 0x00ffffff},
            new float[]{0f, .20f, .50f, .80f, 1f}, Shader.TileMode.CLAMP);
    private final Shader moonHalo = new RadialGradient(-7f, 5f, 53f,
            new int[]{0x46e1e1e7, 0x22c2c2c9, 0x000a0a0a}, new float[]{0f, .53f, 1f},
            Shader.TileMode.CLAMP);
    private final Shader moonSurface = new LinearGradient(-29f, 28f, 17f, -21f,
            new int[]{0xfff3f2f0, 0xffaeadaf, 0xff45454b, 0xff101015},
            new float[]{0f, .23f, .72f, 1f}, Shader.TileMode.CLAMP);
    private final Shader flightWake = new LinearGradient(0f, MOON_Y, 335f, -35f,
            new int[]{0x00ffffff, 0x44dddde8, 0xfff5f5fa}, new float[]{0f, .48f, 1f},
            Shader.TileMode.CLAMP);

    private final float[][] craters = new float[82][4];
    private final float[][] sparks = new float[26][3];
    private final long arrivingAt;
    private float departure;

    OrbitConversationBanner(Context context) {
        super(context);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        arrivingAt = ValueAnimator.areAnimatorsEnabled() ? SystemClock.uptimeMillis() : 0L;
        horizon.moveTo(-355f, 234f);
        horizon.quadTo(0f, 96f, 355f, 234f);
        planet.set(horizon);
        planet.lineTo(355f, 258f);
        planet.lineTo(-355f, 258f);
        planet.close();

        crescent.addCircle(0, 0, MOON_RADIUS, Path.Direction.CW);
        Path shadow = new Path();
        shadow.addCircle(10f, -10f, 36.3f, Path.Direction.CW);
        crescent.op(shadow, Path.Op.DIFFERENCE);

        Random texture = new Random(20261202);
        for (float[] crater : craters) {
            crater[0] = texture.nextFloat() * 70f - 35f;
            crater[1] = texture.nextFloat() * 70f - 35f;
            crater[2] = .5f + texture.nextFloat() * 4.3f;
            crater[3] = texture.nextInt(43);
        }
        for (float[] spark : sparks) {
            spark[0] = texture.nextFloat();
            spark[1] = texture.nextFloat() * 2f - 1f;
            spark[2] = .5f + texture.nextFloat() * 1.5f;
        }
    }

    void launch(Runnable finished) {
        ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(DEPARTURE_MS);
        animator.setInterpolator(new android.view.animation.LinearInterpolator());
        animator.addUpdateListener(value -> {
            if (!isAttachedToWindow()) {
                animator.cancel();
                return;
            }
            departure = (float) value.getAnimatedValue();
            invalidate();
        });
        animator.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(android.animation.Animator animation) {
                finished.run();
            }
        });
        animator.start();
    }

    @Override protected void onDraw(Canvas canvas) {
        if (getWidth() == 0 || getHeight() == 0) return;
        float scale = Math.min(getWidth() / 670f, getHeight() / 250f);
        long now = SystemClock.uptimeMillis();
        float intro = arrivingAt == 0L ? 1f : clamp((now - arrivingAt) / (float) ARRIVAL_MS);
        float revealed = easeOut(intro);
        boolean animateIdle = ValueAnimator.areAnimatorsEnabled() && isShown() && departure == 0f;
        float floatWave = animateIdle ? (float) Math.sin((now - arrivingAt) * 0.0018) : 0f;
        if (intro < 1f || animateIdle) postInvalidateOnAnimation();

        int frame = canvas.save();
        canvas.translate(getWidth() * .5f, (getHeight() - 250f * scale) * .5f);
        canvas.scale(scale, scale);
        drawHorizon(canvas, revealed, departure);
        drawMoon(canvas, revealed, departure, floatWave);
        canvas.restoreToCount(frame);
    }

    private void drawHorizon(Canvas canvas, float revealed, float progress) {
        float pulse = (float) Math.sin(Math.PI * clamp(progress / .64f));
        float closure = smooth((progress - .24f) / .76f);
        float strength = revealed * (1f - closure);
        float spread = 1f + pulse * .22f;
        int frame = canvas.save();
        canvas.translate(0f, HORIZON + (1f - revealed) * 10f + closure * 63f);
        canvas.scale(spread, 1f - closure * .77f);
        canvas.translate(0f, -HORIZON);

        int halo = canvas.save();
        canvas.translate(0f, HORIZON);
        canvas.scale(1.16f, .22f + pulse * .13f);
        fill(atmosphere, strength * (.73f + .27f * pulse));
        canvas.drawCircle(0f, 0f, 279f, paint);
        canvas.restoreToCount(halo);

        fill(ground, strength);
        canvas.drawPath(planet, paint);
        stroke(canvas, horizon, rim, 25f + pulse * 16f, strength * .032f);
        stroke(canvas, horizon, rim, 14f, strength * .06f);
        stroke(canvas, horizon, rim, 7f, strength * .12f);
        stroke(canvas, horizon, rim, 3.4f, strength * (.26f + pulse * .13f));
        stroke(canvas, horizon, rim, 1.15f, strength * .84f);
        canvas.restoreToCount(frame);
    }

    private void drawMoon(Canvas canvas, float revealed, float progress, float floatWave) {
        float travel = smooth(progress);
        float idleWeight = revealed * (1f - clamp(progress * 4f));
        float x = 6f + 348f * travel;
        float y = MOON_Y + (1f - revealed) * 14f + floatWave * 3.6f * idleWeight
                - 130f * travel - 56f * travel * (1f - travel);
        if (progress > 0f) drawTrail(canvas, x, y, progress);

        float departureFade = 1f - smooth((progress - .60f) / .34f);
        float brightness = revealed * departureFade;
        int frame = canvas.save();
        canvas.translate(x, y);
        float breathe = 1f + 0.018f * floatWave * idleWeight;
        float size = (.88f + .12f * revealed) * breathe * (1f + .22f * (float) Math.sin(Math.PI * travel) - .52f * travel);
        canvas.scale(size, size);
        canvas.rotate(-23f * travel + floatWave * 1.4f * idleWeight);
        fill(moonHalo, brightness);
        canvas.drawCircle(-7f, 5f, 53f, paint);
        fill(moonSurface, brightness);
        canvas.drawPath(crescent, paint);

        int texture = canvas.save();
        canvas.clipPath(crescent);
        paint.setShader(null);
        for (float[] crater : craters) {
            paint.setColor(0xff101018);
            paint.setAlpha(Math.round(crater[3] * brightness));
            canvas.drawCircle(crater[0], crater[1], crater[2], paint);
        }
        canvas.restoreToCount(texture);
        canvas.restoreToCount(frame);
    }

    private void drawTrail(Canvas canvas, float x, float y, float progress) {
        float energy = smooth(progress / .22f) * (1f - smooth((progress - .43f) / .57f));
        float tail = Math.max(0f, x - 148f);
        trail.reset();
        trail.moveTo(tail, MOON_Y + 8f - tail * .29f);
        trail.quadTo((x + tail) * .5f, y + 33f, x, y);
        stroke(canvas, trail, flightWake, 30f, energy * .11f);
        stroke(canvas, trail, flightWake, 12f, energy * .28f);
        stroke(canvas, trail, flightWake, 2.2f, energy * .88f);

        paint.setShader(null);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0xffededf5);
        for (float[] spark : sparks) {
            float lag = spark[0] * (92f + 48f * progress);
            float scatter = spark[1] * (9f + 35f * progress) * spark[0];
            float opacity = energy * (1f - spark[0] * .66f);
            paint.setAlpha(Math.round(216f * opacity));
            canvas.drawCircle(x - lag, y + lag * .30f + scatter, spark[2], paint);
        }
    }

    private void fill(Shader shader, float alpha) {
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0xffffffff);
        paint.setShader(shader);
        paint.setAlpha(Math.round(255f * clamp(alpha)));
    }

    private void stroke(Canvas canvas, Path path, Shader shader, float width, float alpha) {
        fill(shader, alpha);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(width);
        paint.setStrokeCap(Paint.Cap.ROUND);
        canvas.drawPath(path, paint);
    }

    private static float clamp(float value) {
        return Math.max(0f, Math.min(1f, value));
    }

    private static float smooth(float value) {
        float t = clamp(value);
        return t * t * (3f - 2f * t);
    }

    private static float easeOut(float value) {
        float t = 1f - clamp(value);
        return 1f - t * t * t;
    }
}
