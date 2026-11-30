package com.orbita.ide;

import static com.orbita.ide.OrbitAssistantViewVisual.*;
import static com.orbita.ide.OrbitStrings.localized;

import android.graphics.Typeface;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.LineBackgroundSpan;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;

final class OrbitDiffView {
    private static final int GREEN = 0xff83dfa6;
    private static final int GREEN_BG = 0xff172b20;
    private static final int RED = 0xfff6a3a3;
    private static final int RED_BG = 0xff321c20;
    private static final int HUNK = 0xffaeb9e9;

    private final OrbitAssistantViewVisual ui;
    private final List<OrbitUnifiedDiff.FilePatch> patches;
    private int additions;
    private int removals;

    OrbitDiffView(OrbitAssistantViewVisual ui, String diff) {
        this.ui = ui;
        patches = OrbitUnifiedDiff.parse(diff);
        for (OrbitUnifiedDiff.FilePatch patch : patches) {
            additions += patch.added;
            removals += patch.removed;
        }
    }

    private static CharSequence render(OrbitUnifiedDiff.FilePatch patch) {
        SpannableStringBuilder text = new SpannableStringBuilder();
        for (OrbitUnifiedDiff.Line line : patch.lines) {
            int foreground = BODY;
            int background = 0;
            switch (line.kind) {
                case ADD: foreground = GREEN; background = GREEN_BG; break;
                case REMOVE: foreground = RED; background = RED_BG; break;
                case HUNK: foreground = HUNK; break;
                case HEADER: foreground = MUTED; break;
                default: break;
            }
            int start = text.length();
            if (line.before != 0 || line.after != 0) {
                gutter(text, line.before);
                gutter(text, line.after);
                text.append("  ");
            }
            int content = text.length();
            text.append(line.text).append('\n');
            text.setSpan(new ForegroundColorSpan(foreground), content, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            if (content > start) text.setSpan(new ForegroundColorSpan(MUTED), start, content, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            if (background != 0) {
                int tint = background;
                LineBackgroundSpan fill = (canvas, paint, left, right, top, baseline, bottom,
                                           value, begin, end, number) -> {
                    int previous = paint.getColor();
                    paint.setColor(tint);
                    canvas.drawRect(left, top, right, bottom, paint);
                    paint.setColor(previous);
                };
                text.setSpan(fill, start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
        return text;
    }

    private static void gutter(SpannableStringBuilder target, long number) {
        String value = number == 0 ? "" : Long.toString(number);
        for (int i = value.length(); i < 4; i++) target.append(' ');
        target.append(value).append(' ');
    }

    View summary(Runnable open) {
        LinearLayout summary = ui.row();
        ui.materialAction(summary, 11, open);
        ui.padding(summary, 12, 7);
        ui.add(summary, ui.icon("code", 16, TEXT), 22, 28);
        ui.gap(summary, 8);
        ui.flex(summary, ui.title(localized(R.string.diff_open), 13));
        ui.add(summary, count(additions, removals), WRAP, WRAP);
        ui.gap(summary, 8);
        ui.add(summary, ui.icon("chevron", 13, MUTED), 16, 24);
        return summary;
    }

    View content(int maxHeight) {
        LinearLayout body = ui.column();
        for (OrbitUnifiedDiff.FilePatch patch : patches) {
            if (body.getChildCount() > 0) ui.gap(body, 10);
            LinearLayout file = ui.column();
            file.setBackground(ui.background(TERMINAL, 10, BORDER));
            file.setClipToOutline(true);
            LinearLayout header = ui.row();
            header.setBackgroundColor(ITEM);
            ui.padding(header, 10, 9);
            ui.add(header, ui.icon("file", 14, MUTED), 17, 17);
            ui.gap(header, 7);
            TextView filename = ui.title(patch.path.isEmpty() ? localized(R.string.diff_view_title) : patch.path, 12);
            filename.setGravity(Gravity.CENTER_VERTICAL);
            ui.flex(header, filename);
            ui.gap(header, 8);
            ui.add(header, count(patch.added, patch.removed), WRAP, WRAP);
            ui.add(file, header, MATCH, WRAP);
            ui.add(file, ui.line(), MATCH, 1);
            ui.add(file, code(ui, render(patch)), MATCH, WRAP);
            ui.add(body, file, MATCH, WRAP);
        }
        if (maxHeight <= 0) return body;
        ScrollView scroll = new ScrollView(body.getContext()) {
            @Override protected void onMeasure(int width, int height) {
                int limit = ui.dp(maxHeight);
                if (MeasureSpec.getMode(height) != MeasureSpec.UNSPECIFIED) {
                    limit = Math.min(limit, MeasureSpec.getSize(height));
                }
                super.onMeasure(width, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST));
            }
        };
        scroll.setNestedScrollingEnabled(true);
        scroll.addView(body, new FrameLayout.LayoutParams(MATCH, WRAP));
        return scroll;
    }

    static View code(OrbitAssistantViewVisual ui, CharSequence text) {
        TextView value = ui.text(text, 12, BODY);
        value.setTypeface(Typeface.MONOSPACE);
        value.setLineSpacing(ui.dp(3), 1f);
        value.setGravity(Gravity.TOP);
        value.setTextIsSelectable(true);
        value.setHorizontallyScrolling(true);
        ui.padding(value, 10, 8);
        HorizontalScrollView horizontal = new HorizontalScrollView(value.getContext());
        horizontal.setFillViewport(true);
        horizontal.setHorizontalScrollBarEnabled(true);
        horizontal.addView(value, new FrameLayout.LayoutParams(WRAP, WRAP));
        return horizontal;
    }

    private TextView count(int plus, int minus) {
        SpannableStringBuilder text = new SpannableStringBuilder("+" + plus + "   −" + minus);
        text.setSpan(new ForegroundColorSpan(GREEN), 0, text.toString().indexOf(' '), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        text.setSpan(new ForegroundColorSpan(RED), text.toString().indexOf('−'), text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        TextView view = ui.title(text, 11);
        view.setFontFeatureSettings("tnum");
        return view;
    }
}
