package com.orbita.ide;

import static com.orbita.ide.OrbitAssistantViewVisual.*;
import static com.orbita.ide.OrbitStrings.localized;

import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import org.json.JSONArray;
import org.json.JSONObject;

final class OrbitMonitorLog {
    private static final int DISPLAY_CHARS = 128 * 1024;

    final String id;
    private final OrbitAssistantViewVisual ui;
    private final String description;
    private final String source;
    private final StringBuilder output = new StringBuilder();
    private final LinearLayout card;
    private final TextView status;
    private boolean ended;
    private boolean controllable;
    private Runnable stop;
    private OrbitAssistantSheet dialog;
    private ScrollView scroll;
    private LinearLayout logBody;
    private TextView logText;

    OrbitMonitorLog(OrbitAssistantViewVisual ui, JSONObject event) {
        this.ui = ui;
        id = event.optString("id");
        description = event.optString("description", localized(R.string.monitor_title));
        source = localized(event.optString("source").equals("websocket") ? R.string.monitor_websocket : R.string.monitor_shell);
        card = ui.row();
        ui.materialAction(card, 11, this::open);
        ui.padding(card, 10, 8);
        ui.add(card, ui.icon("terminal", 17, TEXT), 25, 30);
        ui.gap(card, 8);
        LinearLayout labels = ui.column();
        TextView title = ui.title(description, 13);
        title.setMaxLines(2);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        ui.add(labels, title, MATCH, WRAP);
        ui.gap(labels, 3);
        status = ui.text("", 11, MUTED);
        ui.add(labels, status, MATCH, WRAP);
        ui.flex(card, labels);
        ui.gap(card, 8);
        ui.add(card, ui.icon("chevron", 14, MUTED), 18, 28);
    }

    View card() {
        return card;
    }

    void control(boolean live, Runnable stop) {
        controllable = live && !ended;
        this.stop = stop;
        status.setText(source + " · " + localized(controllable ? R.string.monitor_live : R.string.monitor_ended));
        if (dialog != null && dialog.isShowing()) dialog.getButton(-2).setVisibility(controllable ? View.VISIBLE : View.GONE);
    }

    void update(JSONObject event) {
        JSONArray lines = event.optJSONArray("lines");
        for (int i = 0; lines != null && i < lines.length(); i++) append(lines.optString(i));
        if (event.optString("kind").equals("ended")) {
            ended = true;
            append(event.optString("reason"));
        }
        if (dialog != null && dialog.isShowing()) {
            boolean follow = logBody.getHeight() - scroll.getScrollY() - scroll.getHeight() < ui.dp(40);
            logText.setText(output);
            if (follow) scroll.post(() -> scroll.scrollTo(0, logBody.getHeight()));
        }
    }

    private void append(String line) {
        if (line.isEmpty()) return;
        if (output.length() > 0) output.append('\n');
        output.append(line);
        if (output.length() > DISPLAY_CHARS) {
            int next = output.indexOf("\n", output.length() - DISPLAY_CHARS);
            if (next >= 0) output.delete(0, next + 1);
        }
    }

    private void open() {
        if (dialog != null && dialog.isShowing()) return;
        scroll = ui.scroll();
        scroll.setVerticalScrollBarEnabled(true);
        logBody = ui.column();
        TextView kind = ui.text(status.getText(), 11, MUTED);
        ui.add(logBody, kind, MATCH, WRAP);
        ui.gap(logBody, 9);
        View code = OrbitDiffView.code(ui, output.length() == 0 ? localized(R.string.monitor_no_output) : output);
        code.setBackground(ui.background(TERMINAL, 9, BORDER));
        logText = (TextView) ((ViewGroup) code).getChildAt(0);
        ui.add(logBody, code, MATCH, WRAP);
        scroll.addView(logBody);
        dialog = new OrbitAssistantSheet.Builder(ui).setTitle(description).setView(scroll)
                .setNegativeButton(localized(R.string.monitor_stop), (view, which) -> { if (controllable) stop.run(); })
                .setPositiveButton(localized(R.string.close), null).show();
        dialog.getButton(-2).setVisibility(controllable ? View.VISIBLE : View.GONE);
        scroll.post(() -> scroll.scrollTo(0, logBody.getHeight()));
    }
}
