package com.orbita.ide;

import static com.orbita.ide.OrbitAssistantViewVisual.*;
import static com.orbita.ide.OrbitStrings.localized;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.text.Editable;
import android.text.InputType;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextWatcher;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.LeadingMarginSpan;
import android.text.style.QuoteSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.PathInterpolator;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class OrbitPlanSheet extends Dialog {
    private static final int SELECTED_SURFACE = 0xff242424;
    private static final int SELECTED_BORDER = 0xff767676;
    private static final PathInterpolator ENTER = new PathInterpolator(.20f, .80f, .24f, 1f);
    private static final PathInterpolator EXIT = new PathInterpolator(.40f, 0f, 1f, 1f);
    private static final Pattern DOCUMENT_BLOCK = Pattern.compile(
            "(?m)^ {0,3}(?:(" + OrbitChatMarkdown.FENCE_MARKER + ")"
            + "[ \\t]*([^\\r\\n]*)|#{1,6}[ \\t]+\\S[^\\r\\n]*|(?:---|\\*\\*\\*|___)[ \\t]*)\\r?$");
    private static final Pattern RULE = Pattern.compile("^(?:---|\\*\\*\\*|___)$");

    private final OrbitAssistantViewVisual ui;
    private final FrameLayout root;
    private final View scrim;
    private final LinearLayout panel;
    private final LinearLayout header;
    private final TextView title;
    private final ScrollView scroll;
    private final LinearLayout body;
    private final LinearLayout footer;
    private boolean closing;

    private OrbitPlanSheet(Activity activity, OrbitAssistantViewVisual ui, String glyph,
                           String label, String heading, boolean document) {
        super(activity, R.style.OrbitPlanDialog);
        this.ui = ui;
        root = new FrameLayout(activity);
        scrim = new View(activity);
        scrim.setBackgroundColor(0xb8000000);
        scrim.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        root.addView(scrim, new FrameLayout.LayoutParams(MATCH, MATCH));
        root.setOnClickListener(v -> close(null));

        panel = new LinearLayout(activity) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int available = MeasureSpec.getSize(heightSpec);
                int limit = Math.round(available * (document ? .94f : .88f));
                super.onMeasure(MeasureSpec.makeMeasureSpec(Math.min(ui.dp(640), MeasureSpec.getSize(widthSpec)),
                        MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(limit, MeasureSpec.getMode(heightSpec)));
            }
        };
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(ui.background(SURFACE, 20, BORDER));
        panel.setClipToOutline(true);
        panel.setClickable(true);
        panel.setFocusableInTouchMode(true);
        FrameLayout.LayoutParams panelLayout = new FrameLayout.LayoutParams(MATCH, document ? MATCH : WRAP,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        panelLayout.setMargins(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(10));
        root.addView(panel, panelLayout);

        header = ui.row();
        ui.padding(header, 16, 12);
        ui.add(header, iconTile(ui, glyph, 19), 40, 40);
        ui.gap(header, 12);
        LinearLayout identity = ui.column();
        TextView context = ui.title(label, 11);
        context.setTextColor(MUTED);
        ui.add(identity, context, MATCH, WRAP);
        ui.gap(identity, 4);
        title = ui.title(heading, 17);
        title.setMaxLines(2);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        accessibilityHeading(title);
        ui.add(identity, title, MATCH, WRAP);
        ui.flex(header, identity);
        ui.gap(header, 4);
        ui.add(header, ui.iconButton("close", localized(R.string.plan_close), 17, () -> close(null)), 48, 48);
        ui.add(panel, header, MATCH, WRAP);
        ui.add(panel, ui.line(), MATCH, 1);

        scroll = new ScrollView(activity);
        scroll.setVerticalScrollBarEnabled(true);
        scroll.setClipToPadding(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        body = ui.column();
        ui.padding(body, 18, 18);
        scroll.addView(body, new FrameLayout.LayoutParams(MATCH, WRAP));
        panel.addView(scroll, new LinearLayout.LayoutParams(MATCH, document ? 0 : WRAP, 1f));
        ui.add(panel, ui.line(), MATCH, 1);
        footer = ui.column();
        ui.padding(footer, 14, 12);
        ui.add(panel, footer, MATCH, WRAP);

        setContentView(root);
        Window window = getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        window.setWindowAnimations(0);
        window.setStatusBarColor(TERMINAL);
        window.setNavigationBarColor(TERMINAL);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
    }

    @Override protected void onStart() {
        super.onStart();
        getWindow().setLayout(MATCH, MATCH);
    }

    @Override public void onBackPressed() {
        close(null);
    }

    private void present() {
        panel.requestFocus();
        boolean motion = ValueAnimator.areAnimatorsEnabled();
        if (motion) {
            scrim.setAlpha(0f);
            panel.setAlpha(0f);
            panel.setTranslationY(ui.dp(36));
        }
        show();
        if (!motion) return;
        scrim.animate().alpha(1f).setDuration(240).start();
        panel.animate().alpha(1f).translationY(0f).setDuration(300).setInterpolator(ENTER).start();
    }

    private void close(Runnable decision) {
        if (closing || !isShowing()) return;
        closing = true;
        hideKeyboard();
        if (decision != null) panel.performHapticFeedback(HapticFeedbackConstants.CONFIRM);
        if (ValueAnimator.areAnimatorsEnabled()) {
            scrim.animate().cancel();
            panel.animate().cancel();
            scrim.animate().alpha(0f).setDuration(150).start();
            panel.animate().alpha(0f).translationY(ui.dp(28)).setDuration(170)
                    .setInterpolator(EXIT).withEndAction(this::dismiss).start();
        } else {
            dismiss();
        }
        if (decision != null) decision.run();
    }

    static ImageView iconTile(OrbitAssistantViewVisual ui, String glyph, int iconSize) {
        ImageView icon = ui.icon(glyph, iconSize, TEXT);
        icon.setBackground(ui.background(ITEM, 10, BORDER));
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return icon;
    }

    static void styleToggle(OrbitAssistantViewVisual ui, TextView button, boolean enabled) {
        button.setBackground(ui.ripple(enabled ? TEXT : ITEM, 9, enabled ? 0 : BORDER));
        button.setTextColor(enabled ? BG : MUTED);
        for (android.graphics.drawable.Drawable glyph : button.getCompoundDrawablesRelative()) {
            if (glyph != null) glyph.setTint(enabled ? BG : MUTED);
        }
        button.setSelected(enabled);
    }

    static View decisionCard(OrbitAssistantViewVisual ui, String glyph, String status, String heading,
                             String action, Runnable open) {
        LinearLayout card = ui.row();
        ui.clickable(card, SURFACE, 14, BORDER, open);
        ui.tactile(card);
        ui.padding(card, 10, 9);
        ui.add(card, iconTile(ui, glyph, 17), 36, 36);
        ui.gap(card, 10);
        LinearLayout copy = ui.column();
        ui.add(copy, ui.text(status, 10, MUTED), MATCH, WRAP);
        ui.gap(copy, 4);
        TextView name = ui.title(heading, 13);
        name.setMaxLines(2);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        ui.add(copy, name, MATCH, WRAP);
        ui.flex(card, copy);
        if (action != null) {
            ui.gap(card, 8);
            ui.add(card, ui.title(action, 12), WRAP, WRAP);
            ui.gap(card, 3);
            ui.add(card, ui.icon("chevron", 13, MUTED), 13, 16);
        }
        card.setContentDescription(status + ". " + heading + (action == null ? "" : ". " + action));
        return card;
    }

    static Dialog showPlan(Activity activity, OrbitAssistantViewVisual ui, JSONObject control,
                           Runnable onApprove, Consumer<String> onAdjust) {
        OrbitPlanSheet sheet = new OrbitPlanSheet(activity, ui, "plan", localized(R.string.plan_review),
                control.optString("title", localized(R.string.plan_default_title)), true);
        sheet.renderDocument(control.optString("plan"));

        LinearLayout review = ui.column();
        LinearLayout feedbackCard = ui.column();
        ui.padding(feedbackCard, 12, 12);
        feedbackCard.setBackground(ui.background(ITEM, 12, BORDER));
        TextView feedbackLabel = ui.title(localized(R.string.plan_feedback_label), 13);
        ui.add(feedbackCard, feedbackLabel, MATCH, WRAP);
        ui.gap(feedbackCard, 8);
        EditText feedback = sheet.input(R.string.plan_feedback_hint);
        feedbackLabel.setLabelFor(feedback.getId());
        ui.add(feedbackCard, feedback, MATCH, WRAP);
        ui.add(review, feedbackCard, MATCH, WRAP);
        ui.gap(review, 14);
        review.setVisibility(View.GONE);
        sheet.body.addView(review, 0, new LinearLayout.LayoutParams(MATCH, WRAP));
        int[] reviewScroll = {0};

        LinearLayout actions = ui.row();
        TextView adjust = sheet.button(R.string.plan_adjust, "edit", false);
        TextView approve = sheet.button(R.string.plan_approve_execute, "play", true);
        TextView cancel = sheet.button(R.string.plan_back, "arrow_left", false);
        TextView send = sheet.button(R.string.plan_send_feedback, "arrow_right", true);
        send.setContentDescription(localized(R.string.plan_submit_revision));
        sheet.actionPair(actions, adjust, approve);
        LinearLayout reviewActions = ui.row();
        sheet.actionPair(reviewActions, cancel, send);
        reviewActions.setVisibility(View.GONE);
        ui.add(sheet.footer, actions, MATCH, WRAP);
        ui.add(sheet.footer, reviewActions, MATCH, WRAP);

        adjust.setOnClickListener(v -> {
            reviewScroll[0] = sheet.scroll.getScrollY();
            actions.setVisibility(View.GONE);
            reviewActions.setVisibility(View.VISIBLE);
            review.setVisibility(View.VISIBLE);
            ui.reveal(review, 8, 0);
            sheet.scroll.scrollTo(0, 0);
            sheet.focusInput(feedback);
        });
        cancel.setOnClickListener(v -> {
            sheet.hideKeyboard();
            sheet.panel.requestFocus();
            review.setVisibility(View.GONE);
            reviewActions.setVisibility(View.GONE);
            actions.setVisibility(View.VISIBLE);
            ui.reveal(actions, 6, 0);
            sheet.scroll.post(() -> sheet.scroll.scrollTo(0, reviewScroll[0]));
        });
        approve.setOnClickListener(v -> sheet.close(onApprove));
        send.setOnClickListener(v -> sheet.close(() -> onAdjust.accept(feedback.getText().toString().trim())));
        sheet.present();
        return sheet;
    }

    static Dialog showQuestions(Activity activity, OrbitAssistantViewVisual ui, JSONObject control,
                                Consumer<String> onSubmit) {
        ArrayList<JSONObject> questions = new ArrayList<>();
        JSONArray supplied = control.optJSONArray("questions");
        for (int i = 0; supplied != null && i < supplied.length(); i++) {
            JSONObject question = supplied.optJSONObject(i);
            if (question != null) questions.add(question);
        }
        boolean singleText = questions.isEmpty();
        if (singleText) {
            if (control.optString("question").trim().isEmpty()) return null;
            questions.add(control);
        }
        OrbitPlanSheet sheet = new OrbitPlanSheet(activity, ui, "message", localized(R.string.agent_question),
                questions.size() == 1 && questions.get(0).optString("question").length() <= 55
                        ? questions.get(0).optString("question") : localized(R.string.plan_questions), false);
        sheet.new QuestionFlow(questions, singleText, onSubmit).render(0);
        sheet.present();
        return sheet;
    }

    private final class QuestionFlow {
        private final ArrayList<JSONObject> questions;
        private final boolean singleText;
        private final Consumer<String> submit;
        private final ArrayList<LinkedHashSet<String>> choices = new ArrayList<>();
        private final ArrayList<String> details = new ArrayList<>();
        private final ProgressBar progress;
        private final TextView counter;
        private final TextView back;
        private final TextView next;
        private int step;

        QuestionFlow(ArrayList<JSONObject> questions, boolean singleText, Consumer<String> submit) {
            this.questions = questions;
            this.singleText = singleText;
            this.submit = submit;
            for (JSONObject ignored : questions) {
                choices.add(new LinkedHashSet<>());
                details.add("");
            }
            progress = new ProgressBar(getContext(), null, android.R.attr.progressBarStyleHorizontal);
            progress.setMax(questions.size() * 100);
            progress.setProgressTintList(ColorStateList.valueOf(TEXT));
            progress.setProgressBackgroundTintList(ColorStateList.valueOf(BORDER));
            progress.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            if (questions.size() > 1) {
                panel.addView(progress, 2, new LinearLayout.LayoutParams(MATCH, ui.dp(4)));
            }
            counter = ui.text("", 11, MUTED);
            counter.setFontFeatureSettings("tnum");
            LinearLayout.LayoutParams counterLayout = new LinearLayout.LayoutParams(WRAP, WRAP);
            counterLayout.setMargins(ui.dp(8), 0, ui.dp(3), 0);
            if (questions.size() > 1) header.addView(counter, header.getChildCount() - 1, counterLayout);

            back = button(R.string.plan_back, "arrow_left", false);
            next = button(R.string.plan_next, "arrow_right", true);
            LinearLayout actions = ui.row();
            actions.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            ui.add(actions, back, WRAP, WRAP);
            ((LinearLayout.LayoutParams) back.getLayoutParams()).rightMargin = ui.dp(8);
            ui.flex(actions, next);
            ui.add(footer, actions, MATCH, WRAP);
            back.setOnClickListener(v -> move(-1));
            next.setOnClickListener(v -> {
                if (step + 1 < questions.size()) move(1);
                else submitAnswers();
            });
        }

        void render(int direction) {
            int index = step;
            JSONObject question = questions.get(index);
            counter.setText(getContext().getString(R.string.plan_question_progress, index + 1, questions.size()));
            progress.setProgress((index + 1) * 100, direction != 0 && ValueAnimator.areAnimatorsEnabled());
            back.setVisibility(index == 0 ? View.GONE : View.VISIBLE);
            next.setText(localized(index + 1 == questions.size() ? R.string.plan_send_answer : R.string.plan_next));

            LinearLayout page = ui.column();
            String category = question.optString("header");
            if (!category.isEmpty()) {
                TextView eyebrow = ui.title(category, 12);
                eyebrow.setTextColor(MUTED);
                ui.add(page, eyebrow, MATCH, WRAP);
                ui.gap(page, 7);
            }
            TextView prompt = ui.title(question.optString("question"), 21);
            prompt.setLineSpacing(ui.dp(3), 1.08f);
            accessibilityHeading(prompt);
            if (!title.getText().toString().equals(question.optString("question"))) ui.add(page, prompt, MATCH, WRAP);

            boolean multi = question.optBoolean("multiSelect");
            JSONArray options = question.optJSONArray("options");
            LinkedHashSet<String> selected = choices.get(index);
            EditText other = input(singleText ? R.string.plan_answer_hint : R.string.plan_detail_hint);
            other.setText(details.get(index));

            if (options != null && options.length() > 0) {
                ui.gap(page, 8);
                ui.add(page, ui.text(localized(multi ? R.string.plan_pick_many : R.string.plan_pick_one),
                        12, MUTED), MATCH, WRAP);
                ui.gap(page, 12);
                addOptions(page, options, selected, multi, other);
            } else {
                ui.gap(page, 14);
            }

            TextView custom = button(R.string.plan_add_detail, "plus", false);
            boolean showInput = singleText || !details.get(index).isEmpty();
            custom.setVisibility(showInput ? View.GONE : View.VISIBLE);
            other.setVisibility(showInput ? View.VISIBLE : View.GONE);
            custom.setOnClickListener(v -> {
                custom.setVisibility(View.GONE);
                other.setVisibility(View.VISIBLE);
                ui.reveal(other, 6, 0);
                focusInput(other);
            });
            other.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                    details.set(index, s.toString());
                    updateNext();
                }
                @Override public void afterTextChanged(Editable s) {}
            });
            ui.add(page, custom, WRAP, WRAP);
            ui.add(page, other, MATCH, WRAP);

            body.removeAllViews();
            ui.add(body, page, MATCH, WRAP);
            scroll.scrollTo(0, 0);
            updateNext();
            if (direction != 0 && ValueAnimator.areAnimatorsEnabled()) {
                page.setAlpha(0f);
                page.setTranslationX(ui.dp(direction * 18));
                page.animate().alpha(1f).translationX(0f).setDuration(230).setInterpolator(ENTER).start();
            }
        }

        private void addOptions(LinearLayout page, JSONArray options, LinkedHashSet<String> selected,
                                boolean multi, EditText other) {
            ArrayList<Option> rows = new ArrayList<>();
            int index = step;
            for (int i = 0; i < options.length(); i++) {
                JSONObject data = options.optJSONObject(i);
                if (data == null) continue;
                Option option = new Option(data, multi);
                rows.add(option);
                option.showSelected(selected.contains(option.label), false);
                option.row.setOnClickListener(v -> {
                    if (closing) return;
                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                    if (!multi) selected.clear();
                    if (!selected.add(option.label)) selected.remove(option.label);
                    for (Option row : rows) row.showSelected(selected.contains(row.label), true);
                    updateNext();
                    if (!multi && index + 1 < questions.size() && other.getVisibility() != View.VISIBLE) {
                        v.postDelayed(() -> {
                            if (isShowing() && !closing && page.getParent() == body
                                    && selected.contains(option.label) && other.getVisibility() != View.VISIBLE) {
                                move(1);
                            }
                        }, ValueAnimator.areAnimatorsEnabled() ? 180 : 0);
                    }
                });
                ui.add(page, option.row, MATCH, WRAP);
                ui.gap(page, 8);
            }
        }

        private void updateNext() {
            boolean ready = !choices.get(step).isEmpty() || !details.get(step).trim().isEmpty();
            next.setEnabled(ready);
            next.setAlpha(ready ? 1f : .43f);
        }

        private void move(int direction) {
            if (closing) return;
            hideKeyboard();
            panel.requestFocus();
            step += direction;
            render(direction);
        }

        private void submitAnswers() {
            if (singleText) {
                close(() -> submit.accept(details.get(0).trim()));
                return;
            }
            StringBuilder result = new StringBuilder();
            for (int i = 0; i < questions.size(); i++) {
                if (i > 0) result.append('\n');
                String detail = details.get(i).trim();
                LinkedHashSet<String> selected = choices.get(i);
                result.append(questions.get(i).optString("header", "Q" + (i + 1))).append(": ");
                result.append(String.join(", ", selected));
                if (!selected.isEmpty() && !detail.isEmpty()) result.append(" — ");
                result.append(detail);
            }
            close(() -> submit.accept(result.toString()));
        }
    }

    private final class Option {
        final LinearLayout row = ui.row();
        final FrameLayout indicator = new FrameLayout(getContext());
        final ImageView mark;
        final boolean multi;
        final String label;

        Option(JSONObject data, boolean multi) {
            this.multi = multi;
            label = data.optString("label");
            ui.padding(row, 12, 11);
            row.setMinimumHeight(ui.dp(54));
            row.setFocusable(true);
            ui.tactile(row);
            mark = ui.icon(multi ? "check" : "dot", multi ? 13 : 9, BG);
            mark.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            indicator.addView(mark, new FrameLayout.LayoutParams(MATCH, MATCH));
            ui.add(row, indicator, 20, 20);
            ui.gap(row, 12);
            LinearLayout copy = ui.column();
            ui.add(copy, ui.title(label, 14), MATCH, WRAP);
            String description = data.optString("description");
            if (!description.isEmpty()) {
                TextView supporting = ui.text(description, 13, MUTED);
                supporting.setLineSpacing(ui.dp(2), 1f);
                ui.gap(copy, 4);
                ui.add(copy, supporting, MATCH, WRAP);
            }
            ui.flex(row, copy);
            row.setContentDescription(description.isEmpty() ? label : label + ". " + description);
        }

        void showSelected(boolean selected, boolean animate) {
            if (animate && row.isSelected() == selected) return;
            row.setSelected(selected);
            row.setBackground(ui.ripple(selected ? SELECTED_SURFACE : ITEM, 12,
                    selected ? SELECTED_BORDER : BORDER));
            indicator.setBackground(ui.background(selected ? TEXT : BG, multi ? 5 : 20,
                    selected ? 0 : SELECTED_BORDER));
            mark.setVisibility(selected ? View.VISIBLE : View.INVISIBLE);
            mark.animate().cancel();
            mark.setScaleX(1f);
            mark.setScaleY(1f);
            if (selected && animate && ValueAnimator.areAnimatorsEnabled()) {
                mark.setScaleX(.65f);
                mark.setScaleY(.65f);
                mark.animate().scaleX(1f).scaleY(1f).setDuration(170).setInterpolator(ENTER).start();
            }
        }
    }

    private TextView button(int label, String glyph, boolean primary) {
        TextView button = ui.pill(localized(label), glyph, primary, null);
        button.setFocusable(true);
        button.setSingleLine(false);
        button.setEllipsize(null);
        button.setMinimumHeight(ui.dp(48));
        ui.padding(button, 10, 8);
        button.setBackground(ui.ripple(primary ? TEXT : ITEM, 10, primary ? 0 : BORDER));
        return button;
    }

    private void actionPair(LinearLayout row, TextView secondary, TextView primary) {
        row.addView(secondary, new LinearLayout.LayoutParams(0, WRAP, 1f));
        ui.gap(row, 8);
        row.addView(primary, new LinearLayout.LayoutParams(0, WRAP, 1.5f));
    }

    private EditText input(int hint) {
        EditText input = new EditText(getContext());
        input.setId(View.generateViewId());
        input.setHint(localized(hint));
        input.setHintTextColor(MUTED);
        input.setTextColor(TEXT);
        input.setTextSize(14);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setGravity(Gravity.TOP | Gravity.START);
        input.setMinLines(2);
        input.setMaxLines(4);
        input.setBackground(ui.background(BG, 10, BORDER));
        ui.padding(input, 12, 10);
        input.setOnFocusChangeListener((v, focused) -> v.setBackground(
                ui.background(BG, 10, focused ? SELECTED_BORDER : BORDER)));
        return input;
    }

    private void focusInput(EditText input) {
        input.requestFocus();
        input.post(() -> {
            if (isShowing() && input.isFocused()) {
                getContext().getSystemService(InputMethodManager.class)
                        .showSoftInput(input, InputMethodManager.SHOW_IMPLICIT);
            }
        });
    }

    private void hideKeyboard() {
        getContext().getSystemService(InputMethodManager.class)
                .hideSoftInputFromWindow(panel.getWindowToken(), 0);
    }

    private void renderDocument(String source) {
        if (source.trim().isEmpty()) {
            ui.add(body, ui.text(localized(R.string.plan_empty_document), 14, MUTED), MATCH, WRAP);
            return;
        }
        Matcher block = DOCUMENT_BLOCK.matcher(source);
        int cursor = 0;
        while (block.find(cursor)) {
            String fence = block.group(1);
            Matcher end = fence == null ? null : OrbitChatMarkdown.fenceEnd(source, fence);
            if (end != null && !end.find(block.end())) break;
            addProse(source.substring(cursor, block.start()).trim());
            String line = block.group().trim();
            if (end != null) {
                addCode(block.group(2).trim(), source.substring(block.end(), end.start())
                        .replaceFirst("^\\r?\\n", "").replaceFirst("\\r?\\n$", ""));
                cursor = end.end();
                continue;
            }
            blockGap();
            if (RULE.matcher(line).matches()) ui.add(body, ui.line(), MATCH, 1);
            else {
                TextView heading = ui.title(styled(line), line.startsWith("###") ? 15 : 18);
                accessibilityHeading(heading);
                heading.setTextIsSelectable(true);
                ui.add(body, heading, MATCH, WRAP);
            }
            cursor = block.end();
        }
        addProse(source.substring(cursor).trim());
    }

    private void blockGap() {
        if (body.getChildCount() > 0) ui.gap(body, 12);
    }

    private void addProse(String prose) {
        if (prose.isEmpty()) return;
        blockGap();
        TextView content = ui.text(styled(prose), 14, BODY);
        content.setLineSpacing(ui.dp(4), 1.12f);
        content.setTextIsSelectable(true);
        ui.add(body, content, MATCH, WRAP);
    }

    private void addCode(String language, String code) {
        blockGap();
        LinearLayout card = ui.column();
        ui.padding(card, 12, 10);
        card.setBackground(ui.background(TERMINAL, 10, BORDER));
        TextView label = ui.text(language.isEmpty() ? localized(R.string.code) : language, 11, MUTED);
        label.setTypeface(Typeface.MONOSPACE);
        ui.add(card, label, MATCH, WRAP);
        ui.gap(card, 8);
        HorizontalScrollView horizontal = new HorizontalScrollView(getContext());
        TextView snippet = ui.text(code, 12, TEXT);
        snippet.setTypeface(Typeface.MONOSPACE);
        snippet.setHorizontallyScrolling(true);
        snippet.setTextIsSelectable(true);
        horizontal.addView(snippet, new FrameLayout.LayoutParams(WRAP, WRAP));
        ui.add(card, horizontal, MATCH, WRAP);
        ui.add(body, card, MATCH, WRAP);
    }

    private CharSequence styled(String text) {
        OrbitChatMarkdown markdown = OrbitChatMarkdown.parse(text);
        SpannableStringBuilder styled = new SpannableStringBuilder(markdown.text);
        for (OrbitChatMarkdown.Run run : markdown.runs) {
            switch (run.style) {
                case BOLD:
                    span(styled, run, new StyleSpan(Typeface.BOLD));
                    span(styled, run, new ForegroundColorSpan(TEXT));
                    break;
                case ITALIC:
                    span(styled, run, new StyleSpan(Typeface.ITALIC));
                    break;
                case CODE:
                    span(styled, run, new TypefaceSpan("monospace"));
                    span(styled, run, new BackgroundColorSpan(SELECTED_SURFACE));
                    span(styled, run, new ForegroundColorSpan(TEXT));
                    break;
                case LIST:
                    span(styled, run, new LeadingMarginSpan.Standard(ui.dp(run.level * 10),
                            ui.dp(run.level * 10 + 14)));
                    break;
                case QUOTE:
                    span(styled, run, new QuoteSpan(SELECTED_BORDER, ui.dp(2), ui.dp(10)));
                    break;
                default:
                    break;
            }
        }
        return styled;
    }

    private static void accessibilityHeading(View view) {
        if (android.os.Build.VERSION.SDK_INT >= 28) view.setAccessibilityHeading(true);
    }

    private static void span(SpannableStringBuilder target, OrbitChatMarkdown.Run run, Object style) {
        target.setSpan(style, run.start, run.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }
}
