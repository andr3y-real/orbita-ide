package com.orbita.ide;

import static com.orbita.ide.OrbitStrings.localized;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.DateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.function.Consumer;

final class OrbitAssistantViewVisual {
    static final int MATCH = -1;
    static final int WRAP = -2;
    static final int BG = 0xff0a0a0b;
    static final int TERMINAL = 0xff0a0a0a;
    static final int SURFACE = 0xff121212;
    static final int ITEM = 0xff1a1a1a;
    static final int BORDER = 0xff292929;
    static final int SURFACE_ELEVATED = 0xff161616;
    static final int BORDER_SUBTLE = 0xff222222;
    static final int BORDER_FOCUS = 0xff5a5a5a;
    static final android.view.animation.Interpolator EASE_OUT = input -> 1f - (float) Math.pow(1f - input, 3);
    static final android.view.animation.Interpolator EASE_OUT_EXPO = input ->
            input >= 1f ? 1f : 1f - (float) Math.pow(2.0, -10.0 * input);
    static final android.view.animation.Interpolator SPRING = input ->
            input >= 1f ? 1f : 1f - (float) (Math.exp(-5.8 * input) * Math.cos(7.4 * input));
    static final android.view.animation.Interpolator SPRING_SNAPPY = input ->
            input >= 1f ? 1f : 1f - (float) (Math.exp(-6.6 * input) * Math.cos(7.8 * input));
    static final android.view.animation.Interpolator SPRING_BOUNCY = input ->
            input >= 1f ? 1f : 1f - (float) (Math.exp(-4.7 * input) * Math.cos(8.8 * input));
    static final int ACCENT = 0xffd4d4d4;
    static final int TEXT = 0xffededed;
    static final int BODY = TEXT;
    static final int MUTED = 0xffa1a1aa;
    static final int FAINT = 0xff787878;
    static final int GREEN = 0xff2ea043;
    static final int ERROR = 0xffe5484d;
    static final int WARNING = 0xffd99b26;
    static final int ROSE = ERROR;

    final Activity activity;
    private final Typeface font;
    private final Typeface bold;
    private final Typeface inputFont;
    OrbitAssistantViewVisual(Activity activity) {
        this.activity = activity;
        Typeface original;
        try {
            original = Typeface.createFromAsset(activity.getAssets(), "fonts/OrbitInter.ttf");
        } catch (RuntimeException unavailable) {
            original = Typeface.create("sans-serif", Typeface.NORMAL);
        }
        inputFont = original;
        Typeface regular;
        try {
            regular = activity.getResources().getFont(R.font.geist);
        } catch (RuntimeException unavailable) {
            regular = inputFont;
        }
        font = regular;
        bold = android.os.Build.VERSION.SDK_INT >= 28 ? Typeface.create(font, 550, false)
                : Typeface.create("sans-serif-medium", Typeface.NORMAL);
    }

    int dp(float value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }

    TextView text(CharSequence value, float size, int color) {
        TextView view = new TextView(activity);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setTypeface(font);
        view.setIncludeFontPadding(false);
        view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }

    TextView title(CharSequence value, float size) {
        TextView view = text(value, size, TEXT);
        view.setTypeface(bold);
        if (size >= 18) view.setLetterSpacing(-.018f);
        return view;
    }

    void single(TextView view) {
        view.setSingleLine(true);
        view.setEllipsize(TextUtils.TruncateAt.END);
    }

    LinearLayout column() {
        LinearLayout view = new LinearLayout(activity);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    LinearLayout row() {
        LinearLayout view = new LinearLayout(activity);
        view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }

    void padding(View view, int horizontal, int vertical) {
        view.setPadding(dp(horizontal), dp(vertical), dp(horizontal), dp(vertical));
    }

    void add(LinearLayout parent, View child, int width, int height) {
        parent.addView(child, new LinearLayout.LayoutParams(width < 0 ? width : dp(width), height < 0 ? height : dp(height)));
    }

    void flex(LinearLayout parent, View child) {
        boolean horizontal = parent.getOrientation() == LinearLayout.HORIZONTAL;
        parent.addView(child, new LinearLayout.LayoutParams(horizontal ? 0 : MATCH, horizontal ? WRAP : 0, 1));
    }

    void gap(LinearLayout parent, int amount) {
        boolean horizontal = parent.getOrientation() == LinearLayout.HORIZONTAL;
        add(parent, new View(activity), horizontal ? amount : 1, horizontal ? 1 : amount);
    }

    GradientDrawable background(int color, int radius, int stroke) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        if (stroke != 0) shape.setStroke(dp(1), stroke);
        return shape;
    }

    GradientDrawable surface(int radius, int stroke) {
        GradientDrawable shape = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xff161616, 0xff101010});
        shape.setCornerRadius(dp(radius));
        if (stroke != 0) shape.setStroke(dp(1), stroke);
        return shape;
    }

    GradientDrawable elevatedSurface(int radius, int stroke) {
        GradientDrawable shape = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xff1d1d1d, 0xff151515});
        shape.setCornerRadius(dp(radius));
        if (stroke != 0) shape.setStroke(dp(1), stroke);
        return shape;
    }

    void materialAction(View view, int radius, Runnable action) {
        clickable(view, ITEM, radius, BORDER, action);
        tactile(view);
    }

    void tactile(View view) {
        if (!android.animation.ValueAnimator.areAnimatorsEnabled()) return;
        android.animation.StateListAnimator press = new android.animation.StateListAnimator();
        press.addState(new int[]{android.R.attr.state_pressed}, pressMotion(view, .925f, .86f, 75));
        press.addState(new int[0], pressMotion(view, 1f, 1f, 340));
        view.setStateListAnimator(press);
    }

    private android.animation.ObjectAnimator pressMotion(View view, float scaleValue, float alphaValue, int duration) {
        android.animation.ObjectAnimator animator = android.animation.ObjectAnimator.ofPropertyValuesHolder(view,
                android.animation.PropertyValuesHolder.ofFloat(View.SCALE_X, scaleValue),
                android.animation.PropertyValuesHolder.ofFloat(View.SCALE_Y, scaleValue),
                android.animation.PropertyValuesHolder.ofFloat(View.ALPHA, alphaValue));
        animator.setDuration(duration);
        animator.setInterpolator(scaleValue == 1f ? SPRING_BOUNCY : EASE_OUT_EXPO);
        return animator;
    }

    void spinNudge(View view, float degrees) {
        if (view == null || !android.animation.ValueAnimator.areAnimatorsEnabled()) return;
        view.animate().cancel();
        view.setRotation(degrees);
        view.setScaleX(.86f);
        view.setScaleY(.86f);
        view.animate().rotation(0f).scaleX(1f).scaleY(1f)
                .setDuration(360).setInterpolator(SPRING_BOUNCY).start();
    }

    void staggerChildren(android.view.ViewGroup group, int baseDelay, int stepDelay) {
        if (group == null || !android.animation.ValueAnimator.areAnimatorsEnabled()) return;
        int limit = Math.min(group.getChildCount(), 12);
        for (int i = 0; i < limit; i++) {
            View child = group.getChildAt(i);
            if (child.getVisibility() == View.VISIBLE) {
                reveal(child, 10, baseDelay + i * stepDelay);
            }
        }
    }

    void animateBorder(GradientDrawable shape, int fromColor, int toColor, int duration) {
        if (shape == null) return;
        if (!android.animation.ValueAnimator.areAnimatorsEnabled()) {
            shape.setStroke(dp(1), toColor);
            return;
        }
        android.animation.ValueAnimator anim = android.animation.ValueAnimator.ofArgb(fromColor, toColor);
        anim.setDuration(duration);
        anim.setInterpolator(EASE_OUT_EXPO);
        anim.addUpdateListener(v -> shape.setStroke(dp(1), (int) v.getAnimatedValue()));
        anim.start();
    }

    ImageView moon(int size) {
        ImageView view = new ImageView(activity);
        view.setImageResource(R.drawable.orbita_logo);
        view.setScaleType(ImageView.ScaleType.CENTER_CROP);
        view.setBackground(background(BG, 50, BORDER));
        view.setClipToOutline(true);
        return view;
    }

    TextView pill(String label, String glyph, boolean primary, Runnable action) {
        TextView view = title(label, 12);
        view.setGravity(Gravity.CENTER);
        view.setTextColor(primary ? BG : TEXT);
        view.setSingleLine();
        view.setEllipsize(TextUtils.TruncateAt.END);
        padding(view, 8, 0);
        if (glyph != null) {
            Drawable icon = new Glyph(glyph, primary ? BG : TEXT, dp(14));
            icon.setBounds(0, 0, dp(14), dp(14));
            view.setCompoundDrawablesRelative(icon, null, null, null);
            view.setCompoundDrawablePadding(dp(4));
        }
        clickable(view, primary ? TEXT : ITEM, 8, primary ? 0 : BORDER, action);
        tactile(view);
        return view;
    }

    View line() {
        View line = new View(activity);
        line.setBackgroundColor(BORDER);
        return line;
    }

    void expand(LinearLayout container) {
        if (!android.animation.ValueAnimator.areAnimatorsEnabled()) return;
        android.transition.TransitionManager.beginDelayedTransition(container,
                new android.transition.TransitionSet().setOrdering(android.transition.TransitionSet.ORDERING_TOGETHER)
                        .addTransition(new android.transition.Fade()).addTransition(new android.transition.ChangeBounds())
                        .setDuration(280).setInterpolator(EASE_OUT_EXPO));
    }

    private android.animation.ObjectAnimator scale(View view, float value, int duration) {
        android.animation.ObjectAnimator animator = android.animation.ObjectAnimator.ofPropertyValuesHolder(view,
                android.animation.PropertyValuesHolder.ofFloat(View.SCALE_X, value),
                android.animation.PropertyValuesHolder.ofFloat(View.SCALE_Y, value));
        animator.setDuration(duration);
        animator.setInterpolator(value == 1f ? SPRING : EASE_OUT);
        return animator;
    }

    static final class OrbitDotsView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float density;

        OrbitDotsView(android.content.Context context) {
            super(context);
            density = context.getResources().getDisplayMetrics().density;
            paint.setStyle(Paint.Style.FILL);
        }

        @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            setMeasuredDimension(Math.round(26 * density), Math.round(14 * density));
        }

        @Override protected void onDraw(Canvas canvas) {
            float cy = getHeight() * .5f;
            float baseR = 2.1f * density;
            float spacing = 7.2f * density;
            float startX = getWidth() * .5f - spacing;
            boolean animate = android.animation.ValueAnimator.areAnimatorsEnabled() && isShown();
            long now = android.os.SystemClock.uptimeMillis();
            for (int i = 0; i < 3; i++) {
                float phase = animate ? ((now % 980L) / 980f) * (float) (2 * Math.PI) - i * .92f : 0f;
                float wave = animate ? (float) Math.sin(phase) : 0f;
                float lift = animate ? (float) Math.pow(Math.max(0f, wave), 1.35) : 0f;
                float y = cy - wave * 3.1f * density;
                float r = baseR * (.78f + .42f * lift);
                int alpha = Math.round(105 + 150 * (.5f + .5f * wave));
                paint.setColor((alpha << 24) | (TEXT & 0x00ffffff));
                canvas.drawCircle(startX + i * spacing, y, r, paint);
            }
            if (animate) postInvalidateOnAnimation();
        }
    }

    static final class ShimmerLabel extends TextView {
        private final android.graphics.Matrix position = new android.graphics.Matrix();
        private android.graphics.LinearGradient gradient;
        private int span;
        private View pulseView;

        ShimmerLabel(android.content.Context context) {
            super(context);
            setTextSize(12);
            setTextColor(TEXT);
        }

        void setPulseView(View view) { pulseView = view; }

        @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
            super.onSizeChanged(width, height, oldWidth, oldHeight);
            span = Math.max(1, width);
            gradient = new android.graphics.LinearGradient(0, 0, span, 0,
                    new int[]{FAINT, MUTED, 0xffffffff, MUTED, FAINT},
                    new float[]{0f, .32f, .5f, .68f, 1f}, android.graphics.Shader.TileMode.CLAMP);
        }

        @Override protected void onDraw(android.graphics.Canvas canvas) {
            if (gradient == null || !android.animation.ValueAnimator.areAnimatorsEnabled() || !isShown()) {
                super.onDraw(canvas);
                return;
            }
            float phase = android.os.SystemClock.uptimeMillis() % 1400L / 1400f;
            if (pulseView != null && pulseView.getVisibility() == VISIBLE)
                pulseView.setAlpha(.84f + .16f * (float) Math.cos(phase * 2 * Math.PI));
            position.setTranslate(span * (2f * phase - 1f), 0);
            gradient.setLocalMatrix(position);
            getPaint().setShader(gradient);
            super.onDraw(canvas);
            getPaint().setShader(null);
            postInvalidateOnAnimation();
        }
    }

    final class Backdrop extends FrameLayout {
        Backdrop() {
            super(activity);
            setBackgroundColor(BG);
        }
    }

    Drawable ripple(int color, int radius, int stroke) {
        return new RippleDrawable(ColorStateList.valueOf(0x30a0a0a0),
                background(color, radius, stroke), background(Color.WHITE, radius, 0));
    }

    void clickable(View view, int color, int radius, int stroke, Runnable action) {
        view.setBackground(ripple(color, radius, stroke));
        view.setFocusable(true);
        view.setOnClickListener(v -> {
            v.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK);
            action.run();
        });
    }

    void radialPulse(View view) {
        if (!android.animation.ValueAnimator.areAnimatorsEnabled()) return;
        view.animate().cancel();
        view.setScaleX(.86f);
        view.setScaleY(.86f);
        view.setAlpha(.50f);
        if (view.getBackground() instanceof RippleDrawable) {
            RippleDrawable ripple = (RippleDrawable) view.getBackground();
            view.post(() -> {
                ripple.setHotspot(view.getWidth() * .5f, view.getHeight() * .5f);
                ripple.setState(new int[]{android.R.attr.state_enabled, android.R.attr.state_pressed});
                view.postDelayed(() -> ripple.setState(view.getDrawableState()), 210);
            });
        }
        view.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(420).setInterpolator(SPRING_BOUNCY).start();
    }

    void popIn(View view, int delay) {
        if (view == null || !android.animation.ValueAnimator.areAnimatorsEnabled()) return;
        view.animate().cancel();
        view.setAlpha(0f);
        view.setScaleX(.80f);
        view.setScaleY(.80f);
        view.setTranslationY(dp(16));
        view.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f)
                .setStartDelay(delay).setDuration(390).setInterpolator(SPRING_BOUNCY).start();
    }

    void pulseLoop(View view) {
        if (view == null || !android.animation.ValueAnimator.areAnimatorsEnabled()) return;
        stopPulse(view);
        android.animation.ObjectAnimator pulse = android.animation.ObjectAnimator.ofPropertyValuesHolder(view,
                android.animation.PropertyValuesHolder.ofFloat(View.ALPHA, 1f, .76f),
                android.animation.PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, .988f),
                android.animation.PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, .988f));
        pulse.setDuration(900);
        pulse.setRepeatCount(android.animation.ValueAnimator.INFINITE);
        pulse.setRepeatMode(android.animation.ValueAnimator.REVERSE);
        pulse.setInterpolator(new android.view.animation.AccelerateDecelerateInterpolator());
        view.setTag(0x7f0a0001, pulse);
        pulse.start();
    }

    void stopPulse(View view) {
        if (view == null) return;
        Object tag = view.getTag(0x7f0a0001);
        if (tag instanceof android.animation.ObjectAnimator) {
            ((android.animation.ObjectAnimator) tag).cancel();
            view.setTag(0x7f0a0001, null);
        }
        view.setAlpha(1f);
        view.setScaleX(1f);
        view.setScaleY(1f);
    }

    View runningDot() {
        View dot = new View(activity) {
            private final android.animation.ObjectAnimator pulse = pulse();

            private android.animation.ObjectAnimator pulse() {
                android.animation.ObjectAnimator animator =
                        android.animation.ObjectAnimator.ofFloat(this, View.ALPHA, 1f, .45f);
                animator.setDuration(700);
                animator.setRepeatMode(android.animation.ValueAnimator.REVERSE);
                animator.setRepeatCount(android.animation.ValueAnimator.INFINITE);
                animator.setInterpolator(new android.view.animation.AccelerateDecelerateInterpolator());
                return animator;
            }

            @Override public void onVisibilityAggregated(boolean visible) {
                super.onVisibilityAggregated(visible);
                if (visible && android.animation.ValueAnimator.areAnimatorsEnabled()) {
                    if (!pulse.isStarted()) pulse.start();
                } else {
                    pulse.cancel();
                    setAlpha(1f);
                }
            }

            @Override protected void onDetachedFromWindow() {
                pulse.cancel();
                super.onDetachedFromWindow();
            }
        };
        dot.setBackground(background(WARNING, 6, 0));
        dot.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return dot;
    }

    void reveal(View view, int offset, int delay) {
        if (view == null || !android.animation.ValueAnimator.areAnimatorsEnabled()) return;
        view.animate().cancel();
        view.setAlpha(0f);
        view.setTranslationY(dp(offset * 1.45f));
        view.setScaleX(.965f);
        view.setScaleY(.965f);
        view.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
                .setStartDelay(delay).setDuration(340)
                .setInterpolator(SPRING_SNAPPY).start();
    }

    void chatArrival(View row) {
        if (row == null || !android.animation.ValueAnimator.areAnimatorsEnabled()) return;
        row.animate().cancel();
        row.setAlpha(0f);
        row.setTranslationY(dp(22));
        row.setScaleX(.93f);
        row.setScaleY(.93f);
        row.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f).setDuration(390)
                .setInterpolator(SPRING_BOUNCY).start();
    }

    ImageView icon(String kind, int size, int color) {
        ImageView view = new ImageView(activity);
        view.setImageDrawable(new Glyph(kind, color, dp(size)));
        view.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        return view;
    }

    ImageView iconButton(String kind, String description, int size, Runnable action) {
        ImageView view = icon(kind, size, TEXT);
        view.setContentDescription(description);
        clickable(view, 0x08000000, 16, 0, action);
        tactile(view);
        return view;
    }

    TextView button(String caption, Runnable action) {
        TextView view = title(caption, 13);
        view.setGravity(Gravity.CENTER);
        view.setMinHeight(dp(42));
        padding(view, 14, 8);
        clickable(view, ITEM, 8, BORDER, action);
        return view;
    }

    ScrollView scroll() {
        ScrollView view = new ScrollView(activity);
        view.setVerticalScrollBarEnabled(false);
        view.setClipToPadding(false);
        view.setFillViewport(false);
        return view;
    }

    LinearLayout boxed(int padding) {
        LinearLayout view = column();
        padding(view, padding, padding);
        view.setBackground(surface(13, BORDER));
        return view;
    }

    LinearLayout tile(String glyph, String label, String detail, String trail, int tint, Runnable action) {
        LinearLayout view = row();
        view.setMinimumHeight(dp(51));
        view.setPadding(dp(7), dp(6), dp(7), dp(6));
        ImageView image = icon(glyph, 18, TEXT);
        image.setBackground(background(ITEM, 8, BORDER));
        add(view, image, 38, 38);
        gap(view, 9);
        LinearLayout copy = column();
        TextView headline = title(label, 12);
        single(headline);
        add(copy, headline, MATCH, WRAP);
        if (!detail.isEmpty()) {
            gap(copy, 3);
            TextView caption = text(detail, 10, MUTED);
            single(caption);
            add(copy, caption, MATCH, WRAP);
        }
        flex(view, copy);
        if (!trail.isEmpty()) {
            gap(view, 5);
            TextView right = text(trail, 9, FAINT);
            single(right);
            add(view, right, WRAP, WRAP);
        }
        if (action != null) {
            add(view, icon("chevron", 14, MUTED), 17, 27);
            materialAction(view, 8, action);
        } else {
            view.setBackground(background(ITEM, 8, BORDER));
        }
        return view;
    }

    LinearLayout operationRow(String label, boolean complete) {
        LinearLayout row = row();
        row.setMinimumHeight(dp(31));
        View marker = icon(complete ? "check" : "layers", 13, complete ? GREEN : ACCENT);
        marker.setBackground(background(complete ? BORDER : ITEM, 11, 0));
        add(row, marker, 22, 22);
        gap(row, 9);
        TextView copy = text(label, 12, TEXT);
        copy.setMaxLines(3);
        copy.setEllipsize(TextUtils.TruncateAt.END);
        flex(row, copy);
        return row;
    }

    void detail(String title, CharSequence detail) {
        TextView view = text(detail, 14, TEXT);
        view.setTextIsSelectable(true);
        padding(view, 24, 16);
        ScrollView frame = scroll();
        frame.addView(view);
        new OrbitAssistantSheet.Builder(this).setTitle(title).setView(frame)
                .setPositiveButton(localized(R.string.close), null).show();
    }

    void choose(String title, String[] choices, java.util.function.IntConsumer action) {
        new OrbitAssistantSheet.Builder(this).setTitle(title).setItems(choices, (dialog, position) -> action.accept(position))
                .show();
    }

    void choose(String title, String[] choices, String[] icons, java.util.function.IntConsumer action) {
        new OrbitAssistantSheet.Builder(this).setTitle(title).setIcons(icons)
                .setItems(choices, (dialog, position) -> action.accept(position)).show();
    }

    void confirm(String title, String detail, String label, Runnable action) {
        new OrbitAssistantSheet.Builder(this).setTitle(title).setMessage(detail)
                .setNegativeButton(localized(R.string.cancel), null).setPositiveButton(label, (dialog, which) -> action.run()).show();
    }

    EditText field(String hint, String value, boolean multiline) {
        EditText view = new EditText(activity);
        view.setHint(hint);
        view.setText(value);
        view.setTextColor(TEXT);
        view.setHintTextColor(MUTED);
        view.setHighlightColor(0x66737373);
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            GradientDrawable cursor = background(TEXT, 1, 0);
            cursor.setSize(dp(2), dp(18));
            view.setTextCursorDrawable(cursor);
        }
        view.setTextSize(14);
        GradientDrawable fieldBg = background(ITEM, 10, BORDER);
        view.setBackground(fieldBg);
        view.setOnFocusChangeListener((field, focused) -> {
            animateBorder(fieldBg, focused ? BORDER : BORDER_FOCUS, focused ? BORDER_FOCUS : BORDER, 200);
            if (focused && android.animation.ValueAnimator.areAnimatorsEnabled()) {
                field.animate().scaleX(1.008f).scaleY(1.008f).setDuration(110).setInterpolator(EASE_OUT_EXPO)
                        .withEndAction(() -> field.animate().scaleX(1f).scaleY(1f).setDuration(240)
                                .setInterpolator(SPRING_SNAPPY).start()).start();
            }
        });
        view.setMinHeight(dp(48));
        padding(view, 13, 11);
        view.setInputType(InputType.TYPE_CLASS_TEXT | (multiline ? InputType.TYPE_TEXT_FLAG_MULTI_LINE : 0));
        view.setSingleLine(!multiline);
        view.setTypeface(inputFont);
        view.setSelectAllOnFocus(!multiline);
        if (multiline) {
            view.setMinLines(3);
            view.setGravity(Gravity.TOP);
        }
        return view;
    }

    void ask(String title, String hint, String value, boolean multiline, Consumer<String> action) {
        EditText field = field(hint, value, multiline);
        LinearLayout form = column();
        padding(form, 23, 6);
        add(form, field, MATCH, WRAP);
        OrbitAssistantSheet dialog = new OrbitAssistantSheet.Builder(this).setTitle(title).setView(form)
                .setNegativeButton(localized(R.string.cancel), null).setPositiveButton(localized(R.string.continue_action), null).create();
        dialog.setOnShowListener(open -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
            String input = field.getText().toString();
            if (input.trim().isEmpty()) {
                field.setError(localized(R.string.fill_in_this_field));
                return;
            }
            dialog.dismiss();
            action.accept(multiline ? input : input.trim());
        }));
        dialog.show();
    }

    String day(long seconds) {
        if (seconds <= 0) return "";
        long millis = seconds > 100000000000L ? seconds : seconds * 1000;
        java.util.Calendar day = java.util.Calendar.getInstance();
        java.util.Calendar today = java.util.Calendar.getInstance();
        day.setTimeInMillis(millis);
        if (day.get(java.util.Calendar.YEAR) == today.get(java.util.Calendar.YEAR)
                && day.get(java.util.Calendar.DAY_OF_YEAR) == today.get(java.util.Calendar.DAY_OF_YEAR)) return localized(R.string.today);
        return DateFormat.getDateInstance(DateFormat.MEDIUM, new Locale("pt", "BR")).format(new Date(millis));
    }

    String time(long seconds) {
        if (seconds <= 0) return "";
        return DateFormat.getTimeInstance(DateFormat.SHORT, new Locale("pt", "BR"))
                .format(new Date(seconds > 100000000000L ? seconds : seconds * 1000));
    }

    String ago(long seconds) {
        if (seconds <= 0) return "";
        long elapsed = Math.max(0, System.currentTimeMillis() / 1000 - (seconds > 100000000000L ? seconds / 1000 : seconds));
        if (elapsed < 60) return localized(R.string.now);
        if (elapsed < 3600) return localized(R.string.there_is) + elapsed / 60 + " min";
        if (elapsed < 86400) return localized(R.string.there_is) + elapsed / 3600 + " h";
        return localized(R.string.there_is) + elapsed / 86400 + (elapsed < 172800 ? " dia" : " dias");
    }

    static String size(long bytes) {
        if (bytes < 1024) return bytes + " B";
        final String[] unit = {"KB", "MB", "GB", "TB"};
        double value = bytes / 1024d;
        int index = 0;
        while (value >= 1024 && index < unit.length - 1) {
            value /= 1024;
            index++;
        }
        return String.format(new Locale("pt", "BR"), value >= 10 ? "%.0f %s" : "%.1f %s", value, unit[index]);
    }

    private static final class Glyph extends Drawable {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final String icon;
        private final int size;
        private final int color;
        private final OrbitGlyph generic;
        private final Path path = new Path();

        Glyph(String icon, int color, int size) {
            this.size = size;
            this.icon = icon;
            this.color = color;
            generic = new OrbitGlyph(icon, color, size);
        }

        @Override public void draw(Canvas canvas) {
            p.setColor(color);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(1.75f);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
            int checkpoint = canvas.save();
            canvas.translate(getBounds().left, getBounds().top);
            canvas.scale(getBounds().width() / 24f, getBounds().height() / 24f);
            switch (icon) {
                case "ai":
                    path.rewind();
                    path.moveTo(16, 3);
                    path.cubicTo(1, 0, 1, 23, 16, 21);
                    path.cubicTo(19, 20, 21, 18, 22, 15);
                    path.cubicTo(12, 22, 5, 7, 16, 3);
                    canvas.drawPath(path, p);
                    break;
                case "memory":
                    canvas.drawCircle(12, 12, 8.5f, p);
                    canvas.drawCircle(12, 12, 3, p);
                    break;
                case "image":
                    canvas.drawRoundRect(3, 4, 21, 20, 3, 3, p);
                    canvas.drawCircle(8, 9, 1.35f, p);
                    trace(canvas, false, 4, 17, 10, 12, 13, 15, 16, 12, 20, 16);
                    break;
                case "clipboard":
                    canvas.drawRoundRect(5, 5, 19, 21, 2, 2, p);
                    canvas.drawRoundRect(9, 3, 15, 7, 1.25f, 1.25f, p);
                    trace(canvas, false, 8, 12, 16, 12);
                    trace(canvas, false, 8, 16, 14, 16);
                    break;
                case "camera":
                    trace(canvas, true, 3, 7, 7, 7, 9, 4, 15, 4, 17, 7, 21, 7, 21, 20, 3, 20);
                    canvas.drawCircle(12, 13, 3.6f, p);
                    break;
                case "capture":
                    trace(canvas, false, 3, 9, 3, 4, 8, 4);
                    trace(canvas, false, 16, 4, 21, 4, 21, 9);
                    trace(canvas, false, 21, 15, 21, 20, 16, 20);
                    trace(canvas, false, 8, 20, 3, 20, 3, 15);
                    canvas.drawCircle(12, 12, 3.3f, p);
                    break;
                case "regenerate":
                    canvas.drawArc(4, 4, 20, 20, -42, 303, false, p);
                    trace(canvas, false, 20, 4, 20, 8, 16, 8);
                    break;
                case "undo":
                    canvas.drawArc(4, 5, 20, 21, -132, 255, false, p);
                    trace(canvas, false, 4, 4, 4, 9, 9, 9);
                    break;
                case "message":
                    trace(canvas, false, 8, 18, 4, 21, 4, 16);
                    canvas.drawRoundRect(3, 4, 21, 18, 5, 5, p);
                    break;
                case "clock":
                    canvas.drawCircle(12, 12, 9, p);
                    trace(canvas, false, 12, 7, 12, 12, 16, 14);
                    break;
                case "speaker":
                    trace(canvas, true, 3, 9, 7, 9, 12, 5, 12, 19, 7, 15, 3, 15);
                    canvas.drawArc(9, 6, 20, 18, -52, 104, false, p);
                    canvas.drawArc(7, 3, 24, 21, -45, 90, false, p);
                    break;
                case "down": trace(canvas, false, 6, 9, 12, 15, 18, 9); break;
                case "up":
                    trace(canvas, false, 12, 19, 12, 5);
                    trace(canvas, false, 6, 11, 12, 5, 18, 11);
                    break;
                case "play":
                    trace(canvas, true, 6, 4, 20, 12, 6, 20);
                    break;
                case "wand":
                    trace(canvas, false, 4, 20, 17, 7, 20, 10, 7, 23);
                    trace(canvas, false, 5, 3, 5, 9);
                    trace(canvas, false, 2, 6, 8, 6);
                    trace(canvas, false, 19, 1, 19, 5);
                    trace(canvas, false, 17, 3, 21, 3);
                    break;
                case "dots":
                    p.setStyle(Paint.Style.FILL);
                    for (int y = 6; y < 20; y += 6) canvas.drawCircle(12, y, 1.35f, p);
                    break;
                case "dots_h":
                    p.setStyle(Paint.Style.FILL);
                    for (int x = 6; x < 20; x += 6) canvas.drawCircle(x, 12, 1.35f, p);
                    break;
                case "close":
                    trace(canvas, false, 6, 6, 18, 18);
                    trace(canvas, false, 18, 6, 6, 18);
                    break;
                case "chevron": trace(canvas, false, 8, 4, 16, 12, 8, 20); break;
                case "plus": trace(canvas, false, 12, 5, 12, 19); trace(canvas, false, 5, 12, 19, 12); break;
                case "add": trace(canvas, false, 12, 2, 12, 22); trace(canvas, false, 2, 12, 22, 12); break;
                case "stop": canvas.drawRoundRect(6, 6, 18, 18, 2, 2, p); break;
                case "star":
                    trace(canvas, true, 12, 3, 14.7f, 9.2f, 21.4f, 10, 16.4f, 14.3f,
                            17.8f, 21, 12, 17.5f, 6.2f, 21, 7.6f, 14.3f, 2.6f, 10, 9.3f, 9.2f);
                    break;
                case "share":
                    trace(canvas, false, 7, 7, 12, 2, 17, 7);
                    trace(canvas, false, 12, 2, 12, 15);
                    trace(canvas, false, 7, 11, 4, 11, 4, 22, 20, 22, 20, 11, 17, 11);
                    break;
                case "text":
                    trace(canvas, false, 4, 5, 20, 5);
                    trace(canvas, false, 12, 5, 12, 20);
                    trace(canvas, false, 8, 20, 16, 20);
                    break;
                case "copy":
                    canvas.drawRoundRect(8, 8, 21, 21, 2, 2, p);
                    trace(canvas, false, 4, 16, 4, 4, 16, 4);
                    break;
                case "check": trace(canvas, false, 4, 12, 9, 18, 20, 6); break;
                case "folder":
                case "folder_add":
                    trace(canvas, true, 2, 5, 9, 5, 11, 8, 22, 8, 22, 19, 2, 19);
                    if (icon.equals("folder_add")) {
                        trace(canvas, false, 12, 10, 12, 17);
                        trace(canvas, false, 8.5f, 13.5f, 15.5f, 13.5f);
                    }
                    break;
                case "expand":
                    trace(canvas, false, 14, 4, 20, 4, 20, 10);
                    trace(canvas, false, 20, 4, 14, 10);
                    trace(canvas, false, 4, 14, 4, 20, 10, 20);
                    trace(canvas, false, 4, 20, 10, 14);
                    break;
                case "file":
                    trace(canvas, true, 5, 2, 14, 2, 20, 8, 20, 22, 5, 22);
                    trace(canvas, false, 14, 2, 14, 8, 20, 8);
                    break;
                case "download":
                    trace(canvas, false, 12, 3, 12, 15);
                    trace(canvas, false, 7, 11, 12, 16, 17, 11);
                    trace(canvas, false, 4, 17, 4, 21, 20, 21, 20, 17);
                    break;
                case "code":
                    trace(canvas, false, 8, 6, 2, 12, 8, 18);
                    trace(canvas, false, 16, 6, 22, 12, 16, 18);
                    trace(canvas, false, 14, 4, 10, 20);
                    break;
                case "layers":
                    trace(canvas, true, 12, 3, 22, 8.5f, 12, 14, 2, 8.5f);
                    trace(canvas, false, 2, 12.5f, 12, 18, 22, 12.5f);
                    trace(canvas, false, 2, 16, 12, 21.5f, 22, 16);
                    break;
                case "terminal":
                    trace(canvas, false, 4, 5, 10, 12, 4, 18);
                    trace(canvas, false, 12, 18, 21, 18);
                    break;
                case "link":
                    canvas.save();
                    canvas.rotate(-42, 12, 12);
                    canvas.drawRoundRect(2, 8, 11, 16, 3.8f, 3.8f, p);
                    canvas.drawRoundRect(13, 8, 22, 16, 3.8f, 3.8f, p);
                    trace(canvas, false, 8, 12, 16, 12);
                    canvas.restore();
                    break;
                case "device":
                    canvas.drawRoundRect(6, 2, 18, 22, 2, 2, p);
                    trace(canvas, false, 10, 5, 14, 5);
                    trace(canvas, false, 11, 19, 13, 19);
                    break;
                case "wifi":
                    canvas.drawArc(0, 4, 24, 28, 224, 92, false, p);
                    canvas.drawArc(4, 8, 20, 24, 224, 92, false, p);
                    canvas.drawArc(8, 12, 16, 20, 224, 92, false, p);
                    canvas.drawCircle(12, 19, .7f, p);
                    break;
                case "arrow_right":
                    trace(canvas, false, 4, 12, 20, 12, 14, 6);
                    trace(canvas, false, 20, 12, 14, 18);
                    break;
                case "arrow_left":
                    trace(canvas, false, 20, 12, 4, 12, 10, 6);
                    trace(canvas, false, 4, 12, 10, 18);
                    break;
                case "edit":
                    trace(canvas, true, 3, 21, 4, 15, 17, 2, 22, 7, 9, 20);
                    trace(canvas, false, 15, 4, 20, 9);
                    break;
                case "git":
                    trace(canvas, false, 6, 8, 6, 16);
                    trace(canvas, false, 6, 14, 17, 14, 17, 8);
                    canvas.drawCircle(6, 5, 3, p);
                    canvas.drawCircle(17, 5, 3, p);
                    canvas.drawCircle(6, 19, 3, p);
                    break;
                case "box":
                    trace(canvas, true, 12, 2, 21, 7, 21, 17, 12, 22, 3, 17, 3, 7);
                    trace(canvas, false, 3, 7, 12, 12, 21, 7);
                    trace(canvas, false, 12, 12, 12, 22);
                    break;
                case "sync":
                    canvas.drawArc(3, 3, 21, 21, 206, 119, false, p);
                    canvas.drawArc(3, 3, 21, 21, 25, 119, false, p);
                    trace(canvas, false, 21, 3, 21, 9, 15, 9);
                    trace(canvas, false, 3, 21, 3, 15, 9, 15);
                    break;
                case "mic":
                    canvas.drawRoundRect(9, 2, 15, 14, 3, 3, p);
                    canvas.drawArc(6, 5, 18, 18, 0, 180, false, p);
                    trace(canvas, false, 12, 18, 12, 22);
                    trace(canvas, false, 9, 22, 15, 22);
                    break;
                case "send": trace(canvas, true, 3, 10, 22, 2, 16, 22, 11, 13); trace(canvas, false, 11, 13, 22, 2); break;
                case "trash":
                    trace(canvas, false, 3, 6, 21, 6);
                    trace(canvas, false, 5, 6, 7, 21, 17, 21, 19, 6);
                    trace(canvas, false, 8, 6, 8, 3, 16, 3, 16, 6);
                    break;
                default:
                    canvas.restoreToCount(checkpoint);
                    generic.setBounds(getBounds());
                    generic.draw(canvas);
                    return;
            }
            canvas.restoreToCount(checkpoint);
        }

        private void trace(Canvas canvas, boolean close, float... points) {
            path.rewind();
            path.moveTo(points[0], points[1]);
            for (int i = 2; i < points.length; i += 2) path.lineTo(points[i], points[i + 1]);
            if (close) path.close();
            canvas.drawPath(path, p);
        }

        @Override public void setAlpha(int alpha) { p.setAlpha(alpha); }
        @Override public void setColorFilter(ColorFilter filter) { p.setColorFilter(filter); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        @Override public int getIntrinsicWidth() { return size; }
        @Override public int getIntrinsicHeight() { return size; }
    }
}
