package com.orbita.ide;

import static com.orbita.ide.OrbitStrings.localized;

import android.app.Dialog;
import android.content.DialogInterface;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import static com.orbita.ide.OrbitAssistantViewVisual.*;

final class OrbitAssistantSheet extends Dialog {
    private final Button[] buttons = new Button[3];
    private final OrbitAssistantViewVisual ui;
    private View entryPanel;
    private LinearLayout choicesGroup;

    private OrbitAssistantSheet(OrbitAssistantViewVisual ui) {
        super(ui.activity);
        this.ui = ui;
        requestWindowFeature(Window.FEATURE_NO_TITLE);
    }

    @Override protected void onStart() {
        super.onStart();
        if (entryPanel != null && android.animation.ValueAnimator.areAnimatorsEnabled()) {
            entryPanel.animate().cancel();
            entryPanel.setAlpha(0f);
            entryPanel.setTranslationY(ui.dp(62));
            entryPanel.setScaleX(.955f);
            entryPanel.setScaleY(.955f);
            entryPanel.animate()
                    .alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
                    .setDuration(380)
                    .setInterpolator(SPRING_SNAPPY)
                    .start();
            if (choicesGroup != null) {
                ui.staggerChildren(choicesGroup, 55, 28);
            }
        }
    }

    Button getButton(int which) {
        return buttons[-which - 1];
    }

    private void dragToDismiss(View target, View panel, int threshold) {
        final float[] start = new float[1];
        target.setOnTouchListener((view, event) -> {
            switch (event.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    panel.animate().cancel();
                    start[0] = event.getRawY() - panel.getTranslationY();
                    return true;
                case android.view.MotionEvent.ACTION_MOVE:
                    float dy = event.getRawY() - start[0];
                    if (dy >= 0f) {
                        panel.setTranslationY(dy);
                    } else {
                        // Subtle rubber-band resistance when pulling upward
                        panel.setTranslationY(dy * 0.14f);
                    }
                    return true;
                case android.view.MotionEvent.ACTION_UP:
                    if (panel.getTranslationY() >= threshold) {
                        dismiss();
                        return true;
                    }
                    snapBack(panel);
                    return true;
                case android.view.MotionEvent.ACTION_CANCEL:
                    snapBack(panel);
                    return true;
                default:
                    return false;
            }
        });
    }

    private void snapBack(View panel) {
        if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
            panel.animate().translationY(0).setDuration(360)
                    .setInterpolator(OrbitAssistantViewVisual.SPRING_BOUNCY).start();
        } else panel.setTranslationY(0);
    }

    static final class Builder {
        private final OrbitAssistantViewVisual ui;
        private final String[] captions = new String[3];
        private final DialogInterface.OnClickListener[] actions = new DialogInterface.OnClickListener[3];
        private CharSequence title;
        private CharSequence message;
        private View content;
        private boolean fixedContent;
        private String[] choices;
        private String[] icons;
        private boolean[] selected;
        private DialogInterface.OnClickListener selection;
        private DialogInterface.OnMultiChoiceClickListener toggle;
        private boolean onboardingStyle;
        private boolean fullHeight;
        private CharSequence conversationSubtitle;
        private boolean historyHeader;

        Builder(OrbitAssistantViewVisual ui) { this.ui = ui; }

        Builder setConversationSubtitle(CharSequence value) { conversationSubtitle = value; return this; }
        Builder setHistoryHeader(CharSequence value) { historyHeader = true; return setConversationSubtitle(value); }
        Builder setTitle(CharSequence value) { title = value; return this; }
        Builder setMessage(CharSequence value) { message = value; return this; }
        Builder setView(View value) { content = value; return this; }
        Builder setFixedView(View value) { content = value; fixedContent = true; return this; }
        Builder setIcons(String[] value) { icons = value; return this; }
        Builder setFullHeight() { fullHeight = true; return this; }
        Builder setOnboardingStyle(boolean enabled) { onboardingStyle = enabled; return this; }

        Builder setItems(String[] values, DialogInterface.OnClickListener action) {
            choices = values;
            selection = action;
            return this;
        }

        Builder setMultiChoiceItems(String[] values, boolean[] checked, DialogInterface.OnMultiChoiceClickListener action) {
            choices = values;
            selected = checked;
            toggle = action;
            return this;
        }

        Builder setPositiveButton(String label, DialogInterface.OnClickListener action) { return button(0, label, action); }
        Builder setNegativeButton(String label, DialogInterface.OnClickListener action) { return button(1, label, action); }
        Builder setNeutralButton(String label, DialogInterface.OnClickListener action) { return button(2, label, action); }

        private Builder button(int slot, String label, DialogInterface.OnClickListener action) {
            captions[slot] = label;
            actions[slot] = action;
            return this;
        }

        OrbitAssistantSheet show() {
            OrbitAssistantSheet sheet = create();
            sheet.show();
            return sheet;
        }

        OrbitAssistantSheet create() {
            OrbitAssistantSheet sheet = new OrbitAssistantSheet(ui);
            LinearLayout panel = ui.column();
            sheet.entryPanel = panel;
            int inset = ui.dp(conversationSubtitle != null ? 15 : fixedContent ? 16 : 14);
            panel.setPadding(inset, ui.dp(6), inset, ui.dp(14));
            panel.setBackground(conversationSubtitle != null ? ui.background(0xff131316, 22, BORDER) : onboardingStyle
                    ? ui.background(0xff101010, fullHeight ? 0 : 18, fullHeight ? 0 : BORDER)
                    : ui.surface(fullHeight ? 0 : fixedContent ? 18 : 16, fullHeight ? 0 : 0xff2d2d2d));
            View handle = new View(ui.activity);
            handle.setBackground(ui.background(0x65ffffff, 3, 0));
            FrameLayout dragRegion = new FrameLayout(ui.activity);
            dragRegion.addView(handle, new FrameLayout.LayoutParams(ui.dp(31), ui.dp(4), Gravity.CENTER));
            LinearLayout.LayoutParams handleLayout = new LinearLayout.LayoutParams(ui.dp(96), ui.dp(22));
            handleLayout.gravity = Gravity.CENTER_HORIZONTAL;
            handleLayout.bottomMargin = ui.dp(2);
            if (!fullHeight) panel.addView(dragRegion, handleLayout);
            sheet.dragToDismiss(dragRegion, panel, ui.dp(58));

            LinearLayout header = ui.row();
            if (conversationSubtitle != null) {
                View mark = historyHeader ? ui.icon("message", 18, MUTED) : ui.moon(27);
                mark.setBackground(ui.background(0xff101012, 12, BORDER));
                ui.add(header, mark, 42, 42);
                ui.gap(header, 14);
            } else if (onboardingStyle) {
                View mark = ui.icon("ai", 17, ACCENT);
                mark.setBackground(ui.background(ITEM, 14, BORDER));
                ui.add(header, mark, 38, 38);
                ui.gap(header, 11);
            }
            TextView heading = ui.title(title, onboardingStyle ? 21 : 19);
            heading.setLetterSpacing(-.025f);
            if (android.os.Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
            heading.setMaxLines(2);
            heading.setEllipsize(android.text.TextUtils.TruncateAt.END);
            if (conversationSubtitle != null) {
                LinearLayout identity = ui.column();
                heading.setTextSize(20);
                ui.add(identity, heading, MATCH, WRAP);
                ui.add(identity, ui.text(conversationSubtitle, 12, MUTED), MATCH, WRAP);
                ui.flex(header, identity);
            } else ui.flex(header, heading);
            View dismiss = ui.icon("close", 14, TEXT);
            dismiss.setContentDescription(localized(R.string.close));
            ui.clickable(dismiss, conversationSubtitle == null ? 0 : ITEM, 24, 0, sheet::dismiss);
            ui.tactile(dismiss);
            int closeSize = conversationSubtitle == null ? 42 : 32;
            ui.add(header, dismiss, closeSize, closeSize);
            ui.add(panel, header, MATCH, WRAP);
            ui.gap(panel, conversationSubtitle == null ? 6 : 18);

            if (content != null && content.getParent() instanceof ViewGroup)
                ((ViewGroup) content.getParent()).removeView(content);
            if (fixedContent) {
                panel.addView(content, new LinearLayout.LayoutParams(MATCH, 0, 1));
            } else {
                ScrollView scroll = content instanceof ScrollView ? (ScrollView) content : ui.scroll();
                if (scroll != content) {
                    LinearLayout body = ui.column();
                    if (message != null) {
                        TextView copy = ui.text(message, 14, TEXT);
                        copy.setLineSpacing(ui.dp(3), 1);
                        ui.padding(copy, 4, 8);
                        ui.add(body, copy, MATCH, WRAP);
                    }
                    if (content != null) ui.add(body, content, MATCH, WRAP);
                    if (choices != null) {
                        LinearLayout group = ui.column();
                        sheet.choicesGroup = group;
                        addChoices(sheet, group);
                        ui.add(body, group, MATCH, WRAP);
                    }
                    scroll.addView(body);
                }
                panel.addView(scroll, new LinearLayout.LayoutParams(MATCH, WRAP, 1));
            }

            LinearLayout footer = ui.row();
            footer.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            for (int slot : new int[]{2, 1, 0}) {
                if (captions[slot] == null) continue;
                if (footer.getChildCount() > 0) ui.gap(footer, 6);
                Button button = new Button(ui.activity);
                button.setAllCaps(false);
                button.setText(captions[slot]);
                button.setTextSize(13);
                button.setTextColor(slot == 0 ? BG : TEXT);
                button.setAlpha(1);
                button.setMinHeight(ui.dp(onboardingStyle ? 48 : 44));
                button.setMinimumWidth(0);
                ui.padding(button, 14, 6);
                final int which = -slot - 1;
                DialogInterface.OnClickListener action = actions[slot];
                Runnable invoke = () -> {
                    sheet.dismiss();
                    if (action != null) action.onClick(sheet, which);
                };
                if (slot == 0) {
                    ui.clickable(button, Color.WHITE, 8, 0, invoke);
                    ui.tactile(button);
                } else ui.clickable(button, 0, 8, 0, invoke);
                button.setBackgroundTintList(null);
                footer.addView(button, onboardingStyle || captions[2] != null
                        ? new LinearLayout.LayoutParams(0, WRAP, 1)
                        : new LinearLayout.LayoutParams(WRAP, WRAP));
                sheet.buttons[slot] = button;
            }
            if (footer.getChildCount() > 0) {
                ui.gap(panel, 12);
                ui.add(panel, footer, MATCH, WRAP);
            }

            FrameLayout shell = new FrameLayout(ui.activity);
            if (!fullHeight) {
                int margin = ui.dp(conversationSubtitle == null ? 10 : 7);
                shell.setPadding(margin, ui.dp(8), margin, margin);
            }
            shell.setFocusableInTouchMode(true);
            shell.addView(panel, new FrameLayout.LayoutParams(MATCH, fixedContent ? MATCH : WRAP));
            sheet.setContentView(shell);
            shell.requestFocus();
            sheet.setCanceledOnTouchOutside(true);
            Window window = sheet.getWindow();
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            android.util.DisplayMetrics metrics = ui.activity.getResources().getDisplayMetrics();
            window.setLayout(fullHeight ? MATCH : Math.min(ui.dp(540), metrics.widthPixels),
                    fullHeight ? MATCH : fixedContent ? Math.round(metrics.heightPixels * .85f) : WRAP);
            window.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(onboardingStyle ? .72f : .45f);
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                    | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
            window.setWindowAnimations(R.style.OrbitAssistantSheetMotion);
            return sheet;
        }

        private void addChoices(OrbitAssistantSheet sheet, LinearLayout body) {
            for (int i = 0; i < choices.length; i++) {
                final int index = i;
                if (i > 0) {
                    View line = new View(ui.activity);
                    line.setBackgroundColor(BORDER);
                    LinearLayout.LayoutParams separator = new LinearLayout.LayoutParams(MATCH, ui.dp(1));
                    separator.leftMargin = ui.dp(8);
                    separator.rightMargin = ui.dp(8);
                    body.addView(line, separator);
                }
                if (selected != null) {
                    CheckBox choice = new CheckBox(ui.activity);
                    choice.setText(choices[i]);
                    choice.setTextColor(TEXT);
                    choice.setButtonTintList(ColorStateList.valueOf(ACCENT));
                    choice.setChecked(selected[i]);
                    choice.setBackground(ui.ripple(0, 14, 0));
                    choice.setMinHeight(ui.dp(48));
                    ui.padding(choice, 10, 8);
                    choice.setOnCheckedChangeListener((view, checked) -> toggle.onClick(sheet, index, checked));
                    ui.add(body, choice, MATCH, WRAP);
                    continue;
                }

                LinearLayout row = ui.row();
                ui.padding(row, 8, 7);
                row.setMinimumHeight(ui.dp(46));
                if (icons != null && i < icons.length) {
                    View icon = ui.icon(icons[i], 16, MUTED);
                    ui.add(row, icon, 24, 26);
                    ui.gap(row, 9);
                }
                TextView label = ui.title(choices[i], 15);
                label.setLineSpacing(ui.dp(3), 1);
                ui.flex(row, label);
                ui.gap(row, 8);
                ui.clickable(row, 0, 12, 0, () -> {
                    sheet.dismiss();
                    selection.onClick(sheet, index);
                });
                ui.tactile(row);
                ui.add(body, row, MATCH, WRAP);
            }
        }
    }
}
