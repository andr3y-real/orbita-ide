package com.orbita.ide;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PathMeasure;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.Build;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.LinearInterpolator;

/**
 * Minimalist Cursor/Vercel-inspired orbital splash screen matching Órbita's exact monochrome palette.
 * Pure Canvas, hardware-accelerated, zero purple, skippable on tap, safe lifecycle cleanup.
 */
final class OrbitSplashOverlay extends View {
    private static final int BG = OrbitAssistantViewVisual.BG;           // #0a0a0a
    private static final int SURFACE = OrbitAssistantViewVisual.SURFACE; // #121212
    private static final int BORDER = OrbitAssistantViewVisual.BORDER;   // #292929
    private static final int ACCENT = OrbitAssistantViewVisual.ACCENT;   // #d4d4d4
    private static final int TEXT = OrbitAssistantViewVisual.TEXT;       // #f5f5f5
    private static final int MUTED = OrbitAssistantViewVisual.MUTED;     // #a3a3a3

    private static final long TOTAL_DURATION_MS = 1620L;
    private static final float EXIT_START = 0.74f;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint subPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path crescent = new Path();
    private final Path orbitRing = new Path();
    private final Path orbitArc = new Path();
    private final PathMeasure orbitMeasure = new PathMeasure();
    private final RectF ringBounds = new RectF();
    private final Matrix shimmerMatrix = new Matrix();
    private final float density;

    private Shader ambientGlow;
    private Shader moonSurface;
    private Shader moonSheen;
    private Shader textShimmer;
    private Shader ringComet;
    private ValueAnimator timeline;
    private float progress = 0f;
    private boolean finished = false;
    private boolean exitNotified = false;
    private final Runnable onExitStart;
    private final Runnable onComplete;
    private long createdAt;

    OrbitSplashOverlay(Context context, Runnable onExitStart, Runnable onComplete) {
        super(context);
        this.onExitStart = onExitStart;
        this.onComplete = onComplete;
        this.density = context.getResources().getDisplayMetrics().density;
        this.createdAt = SystemClock.uptimeMillis();
        setClickable(true);
        setFocusable(true);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);

        Typeface baseFont;
        try {
            baseFont = context.getResources().getFont(R.font.geist);
        } catch (RuntimeException unavailable) {
            baseFont = Typeface.create("sans-serif", Typeface.NORMAL);
        }
        Typeface mediumFont = Build.VERSION.SDK_INT >= 28
                ? Typeface.create(baseFont, 600, false)
                : Typeface.create("sans-serif-medium", Typeface.NORMAL);

        textPaint.setTypeface(mediumFont);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTextSize(30f * density);
        textPaint.setColor(TEXT);

        subPaint.setTypeface(Typeface.MONOSPACE);
        subPaint.setTextAlign(Paint.Align.CENTER);
        subPaint.setTextSize(10.5f * density);
        subPaint.setLetterSpacing(0.22f);
        subPaint.setColor(MUTED);

        buildCrescent(34f * density);
    }

    private void buildCrescent(float radius) {
        crescent.reset();
        crescent.addCircle(0f, 0f, radius, Path.Direction.CW);
        Path cutout = new Path();
        cutout.addCircle(radius * 0.31f, -radius * 0.27f, radius * 1.03f, Path.Direction.CW);
        crescent.op(cutout, Path.Op.DIFFERENCE);
    }

    void start() {
        if (!ValueAnimator.areAnimatorsEnabled()) {
            finishNow();
            return;
        }
        if (timeline != null) timeline.cancel();
        timeline = ValueAnimator.ofFloat(0f, 1f);
        timeline.setDuration(TOTAL_DURATION_MS);
        timeline.setInterpolator(new LinearInterpolator());
        timeline.addUpdateListener(anim -> {
            progress = (float) anim.getAnimatedValue();
            if (!exitNotified && progress >= EXIT_START) {
                exitNotified = true;
                if (onExitStart != null) onExitStart.run();
            }
            invalidate();
        });
        timeline.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator animation) {
                finishNow();
            }
        });
        timeline.start();
    }

    void skip() {
        if (finished) return;
        if (timeline != null && timeline.isRunning()) {
            if (progress < EXIT_START) {
                timeline.cancel();
                if (!exitNotified) {
                    exitNotified = true;
                    if (onExitStart != null) onExitStart.run();
                }
                timeline = ValueAnimator.ofFloat(Math.max(progress, EXIT_START), 1f);
                timeline.setDuration(260L);
                timeline.setInterpolator(new LinearInterpolator());
                timeline.addUpdateListener(anim -> {
                    progress = (float) anim.getAnimatedValue();
                    invalidate();
                });
                timeline.addListener(new AnimatorListenerAdapter() {
                    @Override public void onAnimationEnd(Animator animation) {
                        finishNow();
                    }
                });
                timeline.start();
            }
        } else {
            finishNow();
        }
    }

    void cancel() {
        if (timeline != null) {
            timeline.cancel();
            timeline = null;
        }
        finished = true;
    }

    private void finishNow() {
        if (finished) return;
        finished = true;
        if (!exitNotified) {
            exitNotified = true;
            if (onExitStart != null) onExitStart.run();
        }
        if (getParent() instanceof ViewGroup) {
            ((ViewGroup) getParent()).removeView(this);
        }
        if (onComplete != null) onComplete.run();
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            skip();
            return true;
        }
        return super.onTouchEvent(event);
    }

    @Override protected void onDetachedFromWindow() {
        if (timeline != null) {
            timeline.cancel();
            timeline = null;
        }
        super.onDetachedFromWindow();
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w <= 0 || h <= 0) return;
        float cx = w * 0.5f;
        float cy = h * 0.46f;
        float r = 64f * density;

        ambientGlow = new RadialGradient(cx, cy, Math.min(w, h) * 0.48f,
                new int[]{0x22ffffff, 0x0cd4d4d4, 0x000a0a0a},
                new float[]{0f, 0.38f, 1f}, Shader.TileMode.CLAMP);

        float mr = 34f * density;
        moonSurface = new LinearGradient(-mr, mr, mr * 0.7f, -mr * 0.8f,
                new int[]{0xffffffff, 0xffd4d4d4, 0xff8a8a8a},
                new float[]{0f, 0.45f, 1f}, Shader.TileMode.CLAMP);

        moonSheen = new LinearGradient(-mr * 1.4f, 0f, mr * 1.4f, 0f,
                new int[]{0x00ffffff, 0x99ffffff, 0x00ffffff},
                new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP);

        textShimmer = new LinearGradient(-110f * density, 0f, 110f * density, 0f,
                new int[]{MUTED, TEXT, 0xffffffff, TEXT, MUTED},
                new float[]{0f, 0.35f, 0.5f, 0.65f, 1f}, Shader.TileMode.CLAMP);

        ringComet = new LinearGradient(cx - r, cy - r, cx + r, cy + r,
                new int[]{0x18ffffff, 0x88d4d4d4, 0xffffffff},
                new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP);

        ringBounds.set(cx - r, cy - r, cx + r, cy + r);
        orbitRing.reset();
        orbitRing.addOval(ringBounds, Path.Direction.CW);
        orbitMeasure.setPath(orbitRing, true);
    }

    @Override protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        float cx = w * 0.5f;
        float cy = h * 0.46f;

        // Exit choreography (0.74 -> 1.0)
        float exitT = clamp((progress - EXIT_START) / (1f - EXIT_START));
        float exitEase = easeOutExpo(exitT);
        float masterAlpha = 1f - exitEase;

        // 1. Solid app background (#0a0a0a) fading cleanly on exit
        paint.reset();
        paint.setAntiAlias(true);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(BG);
        paint.setAlpha(Math.round(255f * masterAlpha));
        canvas.drawRect(0f, 0f, w, h, paint);

        if (masterAlpha <= 0.005f) return;

        // 2. Subtle Vercel-style radial dot grid
        float gridIntro = easeOutCubic(clamp(progress / 0.35f));
        float gridAlpha = gridIntro * (1f - exitEase) * 0.85f;
        if (gridAlpha > 0.01f) {
            drawDotGrid(canvas, w, h, cx, cy, gridAlpha);
        }

        // 3. Subtle monochrome ambient radial glow
        if (ambientGlow != null) {
            float glowIntro = easeOutCubic(clamp((progress - 0.04f) / 0.38f));
            float glowPulse = 1f + 0.08f * (float) Math.sin(progress * Math.PI * 2.5f);
            paint.setStyle(Paint.Style.FILL);
            paint.setShader(ambientGlow);
            paint.setAlpha(Math.round(255f * glowIntro * masterAlpha * (1f - 0.25f * exitEase)));
            int save = canvas.save();
            canvas.scale(glowPulse + exitEase * 0.35f, glowPulse + exitEase * 0.35f, cx, cy);
            canvas.drawRect(0f, 0f, w, h, paint);
            canvas.restoreToCount(save);
            paint.setShader(null);
        }

        // 4. Staggered hairline orbital rings + shockwave expansion on exit
        drawOrbitalRings(canvas, cx, cy, masterAlpha, exitEase);

        // 5. Sweeping comet arc around the inner ring
        drawCometArc(canvas, masterAlpha, exitEase);

        // 6. Crescent Moon with juicy elastic spring arrival + metallic sheen
        float moonT = clamp((progress - 0.06f) / 0.42f);
        float moonSpring = springBouncy(moonT);
        float moonAlpha = easeOutCubic(clamp((progress - 0.05f) / 0.18f)) * masterAlpha;
        float moonScale = (0.38f + 0.62f * moonSpring) * (1f + exitEase * 0.28f);
        float moonRotate = -24f * (1f - moonSpring) + exitEase * 10f;
        float moonLift = -exitEase * 24f * density;

        if (moonAlpha > 0.01f) {
            int save = canvas.save();
            canvas.translate(cx, cy + moonLift);
            canvas.scale(moonScale, moonScale);
            canvas.rotate(moonRotate);

            // Soft crisp rim halo behind moon
            paint.setStyle(Paint.Style.FILL);
            paint.setShader(moonSurface);
            paint.setAlpha(Math.round(255f * moonAlpha));
            canvas.drawPath(crescent, paint);

            // Specular metallic glint sweep across crescent
            float sheenT = clamp((progress - 0.28f) / 0.38f);
            if (sheenT > 0f && sheenT < 1f && moonSheen != null) {
                int clip = canvas.save();
                canvas.clipPath(crescent);
                float sweepX = (-90f + 180f * easeOutCubic(sheenT)) * density;
                shimmerMatrix.setTranslate(sweepX, 0f);
                shimmerMatrix.postRotate(-25f);
                moonSheen.setLocalMatrix(shimmerMatrix);
                paint.setShader(moonSheen);
                paint.setAlpha(Math.round(220f * moonAlpha * (float) Math.sin(Math.PI * sheenT)));
                canvas.drawRect(-60f * density, -60f * density, 60f * density, 60f * density, paint);
                canvas.restoreToCount(clip);
            }

            // Crisp razor hairline outline on crescent
            paint.setShader(null);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.1f * density);
            paint.setColor(0xffffffff);
            paint.setAlpha(Math.round(130f * moonAlpha));
            canvas.drawPath(crescent, paint);

            canvas.restoreToCount(save);
        }

        // 7. Wordmark "Órbita" with animated tracking contraction + metallic shimmer
        float wordT = clamp((progress - 0.22f) / 0.34f);
        float wordEase = easeOutExpo(wordT);
        float wordAlpha = easeOutCubic(clamp((progress - 0.22f) / 0.22f)) * masterAlpha;
        if (wordAlpha > 0.01f) {
            float wordY = cy + 104f * density + (1f - wordEase) * 18f * density - exitEase * 12f * density;
            float tracking = 0.22f * (1f - wordEase) - 0.025f;
            textPaint.setLetterSpacing(tracking);
            textPaint.setAlpha(Math.round(255f * wordAlpha));

            float shimmerT = clamp((progress - 0.34f) / 0.42f);
            if (textShimmer != null && shimmerT > 0f && shimmerT < 1f) {
                shimmerMatrix.setTranslate(cx + (-160f + 320f * shimmerT) * density, 0f);
                textShimmer.setLocalMatrix(shimmerMatrix);
                textPaint.setShader(textShimmer);
            } else {
                textPaint.setShader(null);
                textPaint.setColor(TEXT);
            }
            canvas.drawText("Órbita", cx, wordY, textPaint);
            textPaint.setShader(null);

            // Minimalist Cursor/Vercel monospace badge pill ("IDE _")
            float subT = clamp((progress - 0.36f) / 0.26f);
            float subEase = easeOutExpo(subT);
            float subAlpha = subEase * masterAlpha;
            if (subAlpha > 0.01f) {
                float subY = wordY + 24f * density + (1f - subEase) * 8f * density;
                boolean blink = ((SystemClock.uptimeMillis() - createdAt) / 360L) % 2 == 0;
                String label = blink ? "NATIVE IDE _" : "NATIVE IDE  ";
                subPaint.setAlpha(Math.round(175f * subAlpha));
                canvas.drawText(label, cx, subY, subPaint);

                // Ultra-thin animated progress hairline underneath
                float barW = 72f * density;
                float barY = subY + 14f * density;
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setStrokeWidth(1.5f * density);
                paint.setColor(BORDER);
                paint.setAlpha(Math.round(180f * subAlpha));
                canvas.drawLine(cx - barW * 0.5f, barY, cx + barW * 0.5f, barY, paint);

                float fill = easeOutExpo(clamp((progress - 0.34f) / 0.42f));
                paint.setColor(ACCENT);
                paint.setAlpha(Math.round(235f * subAlpha));
                canvas.drawLine(cx - barW * 0.5f, barY, cx - barW * 0.5f + barW * fill, barY, paint);
            }
        }
    }

    private void drawDotGrid(Canvas canvas, int w, int h, float cx, float cy, float alpha) {
        float step = 22f * density;
        float maxDist = Math.min(w, h) * 0.46f;
        float dotR = 1.05f * density;
        paint.setShader(null);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0xffffffff);

        int cols = (int) (maxDist / step);
        for (int ix = -cols; ix <= cols; ix++) {
            float x = cx + ix * step;
            for (int iy = -cols; iy <= cols; iy++) {
                float y = cy + iy * step;
                float dist = (float) Math.hypot(x - cx, y - cy);
                if (dist > maxDist) continue;
                float falloff = 1f - (dist / maxDist);
                int dotAlpha = Math.round(34f * falloff * falloff * alpha);
                if (dotAlpha <= 1) continue;
                paint.setAlpha(dotAlpha);
                canvas.drawCircle(x, y, dotR, paint);
            }
        }
    }

    private void drawOrbitalRings(Canvas canvas, float cx, float cy, float masterAlpha, float exitEase) {
        paint.setShader(null);
        paint.setStyle(Paint.Style.STROKE);
        float[] baseRadii = {64f * density, 102f * density, 146f * density};
        float[] delays = {0.02f, 0.09f, 0.16f};
        int[] baseAlphas = {95, 52, 26};

        for (int i = 0; i < baseRadii.length; i++) {
            float t = clamp((progress - delays[i]) / 0.42f);
            if (t <= 0f) continue;
            float spring = springSnappy(t);
            float radius = baseRadii[i] * (0.55f + 0.45f * spring) + exitEase * (42f + i * 28f) * density;
            paint.setColor(i == 0 ? 0xff3a3a3a : BORDER);
            paint.setStrokeWidth((i == 0 ? 1.15f : 0.9f) * density);
            paint.setAlpha(Math.round(baseAlphas[i] * clamp(t * 2f) * masterAlpha));
            canvas.drawCircle(cx, cy, radius, paint);
        }
    }

    private void drawCometArc(Canvas canvas, float masterAlpha, float exitEase) {
        float length = orbitMeasure.getLength();
        if (length <= 0f) return;
        float sweepT = clamp((progress - 0.08f) / 0.68f);
        if (sweepT <= 0f) return;

        float head = (easeOutCubic(sweepT) * 1.18f) % 1f;
        float arcLen = length * (0.28f * (1f - 0.4f * exitEase));
        float endDist = head * length;
        float startDist = endDist - arcLen;

        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setShader(ringComet);

        float alpha = (float) Math.sin(Math.PI * clamp(sweepT)) * masterAlpha;
        paint.setStrokeWidth(2.1f * density);
        paint.setAlpha(Math.round(235f * alpha));

        orbitArc.reset();
        if (startDist >= 0f) {
            orbitMeasure.getSegment(startDist, endDist, orbitArc, true);
            canvas.drawPath(orbitArc, paint);
        } else {
            orbitMeasure.getSegment(length + startDist, length, orbitArc, true);
            canvas.drawPath(orbitArc, paint);
            orbitArc.reset();
            orbitMeasure.getSegment(0f, endDist, orbitArc, true);
            canvas.drawPath(orbitArc, paint);
        }
        paint.setShader(null);
    }

    private static float clamp(float value) {
        return Math.max(0f, Math.min(1f, value));
    }

    private static float easeOutCubic(float t) {
        float inv = 1f - clamp(t);
        return 1f - inv * inv * inv;
    }

    private static float easeOutExpo(float t) {
        float c = clamp(t);
        return c >= 1f ? 1f : 1f - (float) Math.pow(2.0, -10.0 * c);
    }

    private static float springSnappy(float t) {
        float c = clamp(t);
        return c >= 1f ? 1f : 1f - (float) (Math.exp(-6.5 * c) * Math.cos(7.5 * c));
    }

    private static float springBouncy(float t) {
        float c = clamp(t);
        return c >= 1f ? 1f : 1f - (float) (Math.exp(-4.8 * c) * Math.cos(8.8 * c));
    }
}
