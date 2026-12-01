package com.orbita.ide;

import static com.orbita.ide.OrbitStrings.localized;

import android.app.Dialog;
import android.content.DialogInterface;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.view.Gravity;
import android.view.View;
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

    private OrbitAssistantSheet(OrbitAssistantViewVisual ui) {
        super(ui.activity);
        this.ui = ui;
        requestWindowFeature(Window.FEATURE_NO_TITLE);
    }

    @Override protected void onStart() {
        super.onStart();
        scaleBackdrop(.98f);
    }

    @Override protected void onStop() {
        super.onStop();
        scaleBackdrop(1f);
    }

    private void scaleBackdrop(float target) {
        if (!android.animation.ValueAnimator.areAnimatorsEnabled()) return;
        View content = ui.activity.findViewById(android.R.id.content);
        if (content == null) return;
        content.animate().scaleX(target).scaleY(target).setDuration(240)
                .setInterpolator(OrbitAssistantViewVisual.SPRING).start();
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
                    panel.setTranslationY(Math.max(0f, event.getRawY() - start[0]));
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
            panel.animate().translationY(0).setDuration(240)
                    .setInterpolator(OrbitAssistantViewVisual.SPRING).start();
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

        Builder(OrbitAssistantViewVisual ui) { this.ui = ui; }

        Builder setTitle(CharSequence value) { title = value; return this; }
        Builder setMessage(CharSequence value) { message = value; return this; }
        Builder setView(View value) { content = value; return this; }
        Builder setFixedView(View value) { content = value; fixedContent = true; return this; }
        Builder setIcons(String[] value) { icons = value; return this; }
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
            int inset = ui.dp(fixedContent ? 16 : 14);
            panel.setPadding(inset, ui.dp(6), inset, ui.dp(14));
            panel.setBackground(ui.background(onboardingStyle ? 0xff101010 : SURFACE,
                    fixedContent ? 22 : onboardingStyle ? 19 : 16, BORDER));
            View handle = new View(ui.activity);
            handle.setBackground(ui.background(0x65ffffff, 3, 0));
            FrameLayout dragRegion = new FrameLayout(ui.activity);
            dragRegion.addView(handle, new FrameLayout.LayoutParams(ui.dp(31), ui.dp(4), Gravity.CENTER));
            LinearLayout.LayoutParams handleLayout = new LinearLayout.LayoutParams(ui.dp(96), ui.dp(22));
            handleLayout.gravity = Gravity.CENTER_HORIZONTAL;
            handleLayout.bottomMargin = ui.dp(2);
            panel.addView(dragRegion, handleLayout);
            sheet.dragToDismiss(dragRegion, panel, ui.dp(58));

            LinearLayout header = ui.row();
            if (!fixedContent) {
                View mark = ui.icon("ai", 17, ACCENT);
                mark.setBackground(ui.background(ITEM, 14, BORDER));
                ui.add(header, mark, 38, 38);
                ui.gap(header, 11);
            }
            TextView heading = ui.title(title, fixedContent ? 24 : 21);
            heading.setLetterSpacing(-.025f);
            if (android.os.Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
            heading.setMaxLines(2);
            heading.setEllipsize(android.text.TextUtils.TruncateAt.END);
            ui.flex(header, heading);
            View dismiss = ui.icon("close", 14, TEXT);
            dismiss.setContentDescription(localized(R.string.close));
            ui.materialAction(dismiss, 17, sheet::dismiss);
            ui.add(header, dismiss, fixedContent ? 44 : 34, fixedContent ? 44 : 34);
            ui.add(panel, header, MATCH, WRAP);
            ui.gap(panel, 8);
            if (!fixedContent) {
                ui.add(panel, ui.line(), MATCH, 1);
                ui.gap(panel, 9);
            }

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
                        group.setBackground(ui.background(ITEM, 18, BORDER));
                        group.setClipToOutline(true);
                        addChoices(sheet, group);
                        ui.add(body, group, MATCH, WRAP);
                    }
                    scroll.addView(body);
                }
                panel.addView(scroll, new LinearLayout.LayoutParams(MATCH, WRAP, 1));
            }

            LinearLayout footer = ui.row();
            for (int slot : new int[]{2, 1, 0}) {
                if (captions[slot] == null) continue;
                if (footer.getChildCount() > 0) ui.gap(footer, 6);
                Button button = new Button(ui.activity);
                button.setAllCaps(false);
                button.setText(captions[slot]);
                button.setTextSize(13);
                button.setTextColor(slot == 0 ? BG : TEXT);
                button.setAlpha(1);
                button.setMinHeight(ui.dp(48));
                button.setMinimumWidth(0);
                ui.padding(button, 6, 8);
                final int which = -slot - 1;
                DialogInterface.OnClickListener action = actions[slot];
                Runnable invoke = () -> {
                    sheet.dismiss();
                    if (action != null) action.onClick(sheet, which);
                };
                if (slot == 0) {
                    ui.clickable(button, TEXT, 9, 0, invoke);
                    ui.tactile(button);
                } else ui.materialAction(button, 9, invoke);
                button.setBackgroundTintList(null);
                footer.addView(button, new LinearLayout.LayoutParams(0, WRAP, 1));
                sheet.buttons[slot] = button;
            }
            if (footer.getChildCount() > 0) {
                ui.gap(panel, 12);
                ui.add(panel, footer, MATCH, WRAP);
            }

            FrameLayout shell = new FrameLayout(ui.activity);
            shell.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(10));
            shell.setFocusableInTouchMode(true);
            shell.addView(panel, new FrameLayout.LayoutParams(MATCH, fixedContent ? MATCH : WRAP));
            sheet.setContentView(shell);
            shell.requestFocus();
            sheet.setCanceledOnTouchOutside(true);
            Window window = sheet.getWindow();
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            android.util.DisplayMetrics metrics = ui.activity.getResources().getDisplayMetrics();
            window.setLayout(Math.min(ui.dp(540), metrics.widthPixels),
                    fixedContent ? Math.round(metrics.heightPixels * .85f) : WRAP);
            window.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(onboardingStyle ? .72f : .60f);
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
                    separator.leftMargin = ui.dp(12);
                    separator.rightMargin = ui.dp(12);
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
                ui.padding(row, 13, 12);
                row.setMinimumHeight(ui.dp(50));
                if (icons != null && i < icons.length) {
                    View icon = ui.icon(icons[i], 17, ACCENT);
                    icon.setBackground(ui.background(ITEM, 11, BORDER));
                    ui.add(row, icon, 34, 34);
                    ui.gap(row, 10);
                }
                TextView label = ui.title(choices[i], 15);
                label.setLineSpacing(ui.dp(3), 1);
                ui.flex(row, label);
                ui.gap(row, 8);
                ui.add(row, ui.icon("chevron", 15, ACCENT), 19, 22);
                ui.tactile(row);
                ui.clickable(row, 0, 12, 0, () -> {
                    sheet.dismiss();
                    selection.onClick(sheet, index);
                });
                ui.add(body, row, MATCH, WRAP);
            }
        }
    }
}
