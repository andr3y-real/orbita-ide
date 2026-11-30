package com.orbita.ide;

import static com.orbita.ide.OrbitStrings.localized;

import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.function.Consumer;

import static com.orbita.ide.OrbitAssistantView.json;
import static com.orbita.ide.OrbitAssistantViewVisual.*;

final class OrbitSubagentSheet {
    private final OrbitAssistantView owner;
    private final OrbitAssistantViewVisual ui;
    private final String job;
    private final Consumer<JSONArray> onUpdate;
    private final Consumer<String> copyResult;
    private final LinearLayout body;
    private final OrbitAssistantSheet dialog;
    private JSONArray agents;
    private String selectedId = "";
    private JSONObject detail;
    private String detailError = "";
    private String stoppingId = "";
    private int requestVersion;

    OrbitSubagentSheet(OrbitAssistantView owner, String job, JSONArray agents,
                       Consumer<JSONArray> onUpdate, Consumer<String> copyResult) {
        this.owner = owner;
        this.ui = owner.ui;
        this.job = job;
        this.agents = agents;
        this.onUpdate = onUpdate;
        this.copyResult = copyResult;
        body = ui.column();
        dialog = new OrbitAssistantSheet.Builder(ui).setTitle(localized(R.string.ui_subagents))
                .setView(body).setPositiveButton(localized(R.string.close), null).create();
        render();
        dialog.show();
    }

    void dismiss() {
        dialog.dismiss();
    }

    void update(String runId, JSONArray latest) {
        if (!dialog.isShowing() || !job.equals(runId) || agents.toString().equals(latest.toString())) return;
        JSONObject previous = find(selectedId);
        agents = latest;
        render();
        JSONObject selected = find(selectedId);
        if (selected != null && (previous == null || !previous.toString().equals(selected.toString()))) {
            loadDetail(selectedId);
        }
    }

    private JSONObject find(String id) {
        if (id.isEmpty()) return null;
        for (int i = 0; i < agents.length(); i++) {
            JSONObject agent = agents.optJSONObject(i);
            if (agent != null && id.equals(agent.optString("id"))) return agent;
        }
        return null;
    }

    private void select(String id) {
        selectedId = id;
        detail = null;
        detailError = "";
        render();
        if (!id.isEmpty()) loadDetail(id);
    }

    private void loadDetail(String id) {
        int version = ++requestVersion;
        owner.request("chat.subagent.detail", json("id", job, "subagent_id", id), result -> {
            if (!dialog.isShowing() || version != requestVersion || !selectedId.equals(id)) return;
            detail = result;
            detailError = "";
            render();
        }, error -> {
            if (!dialog.isShowing() || version != requestVersion || !selectedId.equals(id)) return;
            detailError = error;
            render();
        });
    }

    private void render() {
        body.removeAllViews();
        JSONObject selected = find(selectedId);
        if (selected != null) {
            renderDetail(selected);
            return;
        }
        for (int i = 0; i < agents.length(); i++) {
            JSONObject agent = agents.optJSONObject(i);
            if (agent == null) continue;
            LinearLayout card = ui.boxed(12);
            addHeading(card, agent);
            String currentTool = agent.optString("current_tool");
            TextView task = ui.text(currentTool.isEmpty() ? agent.optString("task") : currentTool, 13, MUTED);
            task.setMaxLines(2);
            task.setEllipsize(android.text.TextUtils.TruncateAt.END);
            ui.gap(card, 6);
            ui.add(card, task, MATCH, WRAP);
            ui.clickable(card, ITEM, 11, BORDER, () -> select(agent.optString("id")));
            ui.tactile(card);
            ui.add(body, card, MATCH, WRAP);
            ui.gap(body, 7);
        }
    }

    private void renderDetail(JSONObject agent) {
        String id = agent.optString("id");
        String state = agent.optString("state");
        ui.add(body, ui.pill(localized(R.string.ui_all_subagents), null, false, () -> select("")), WRAP, 36);
        ui.gap(body, 9);
        LinearLayout summary = ui.boxed(12);
        addHeading(summary, agent);
        ui.gap(summary, 8);
        TextView task = ui.text(agent.optString("task"), 13, TEXT);
        task.setTextIsSelectable(true);
        ui.add(summary, task, MATCH, WRAP);
        if (detail != null) {
            int seconds = detail.optInt("duration_seconds");
            String duration = seconds < 60 ? seconds + " s" : seconds / 60 + " min " + seconds % 60 + " s";
            String metrics = duration;
            if (detail.optBoolean("history_available")) {
                int calls = detail.optInt("tool_count");
                metrics += " · " + calls + (calls == 1 ? " chamada" : " chamadas");
            }
            JSONObject usage = detail.optJSONObject("usage");
            if (usage != null) {
                String prefix = usage.optBoolean("estimated") ? "~" : "";
                metrics += " · " + prefix + OrbitContextSheet.formatCompactTokens(usage.optLong("tokens")) + " tokens";
            } else if (detail.optBoolean("history_available")) {
                long estimate = detail.optLong("tokens_estimated");
                metrics += " · ~" + OrbitContextSheet.formatCompactTokens(estimate) + localized(R.string.tokens_in_history);
            }
            ui.gap(summary, 8);
            ui.add(summary, ui.text(metrics, 11, MUTED), MATCH, WRAP);
            String model = detail.optString("model");
            if (!model.isEmpty()) ui.add(summary, ui.text(model, 11, MUTED), MATCH, WRAP);
        }
        if (state.equals("running") || state.equals("waiting_for_approval")) {
            ui.gap(summary, 8);
            TextView stop = ui.pill(stoppingId.equals(id) ? "Interrompendo…" : "Interromper subagente",
                                    "stop", false, () -> stop(id));
            stop.setEnabled(!stoppingId.equals(id));
            ui.add(summary, stop, WRAP, 36);
        }
        ui.add(body, summary, MATCH, WRAP);

        String result = agent.optString("result");
        if (!result.isEmpty()) {
            ui.gap(body, 12);
            LinearLayout heading = ui.row();
            ui.flex(heading, ui.title(localized(R.string.result), 14));
            ui.add(heading, ui.iconButton("copy", localized(R.string.copy_result), 15, () -> copyResult.accept(result)), 35, 32);
            ui.add(body, heading, MATCH, WRAP);
            LinearLayout box = ui.boxed(12);
            TextView output = ui.text(result, 13, TEXT);
            output.setTextIsSelectable(true);
            ui.add(box, output, MATCH, WRAP);
            ui.add(body, box, MATCH, WRAP);
        }
        String failure = agent.optString("error");
        if (!failure.isEmpty()) {
            ui.gap(body, 8);
            ui.add(body, ui.text(failure, 12, ROSE), MATCH, WRAP);
        }

        if (!detailError.isEmpty()) {
            ui.gap(body, 10);
            ui.add(body, ui.text(detailError, 12, ROSE), MATCH, WRAP);
            ui.add(body, ui.pill(localized(R.string.reload_activity), null, false, () -> loadDetail(id)), WRAP, 36);
            return;
        }
        if (detail == null) {
            ui.gap(body, 10);
            ui.add(body, ui.text(localized(R.string.loading_activity), 12, MUTED), MATCH, WRAP);
            return;
        }
        JSONArray activity = detail.optJSONArray("activity");
        if (activity == null || activity.length() == 0) return;
        ui.gap(body, 12);
        ui.add(body, ui.title(localized(R.string.ui_activity), 14), MATCH, WRAP);
        ui.gap(body, 5);
        LinearLayout timeline = ui.boxed(10);
        for (int i = 0; i < activity.length(); i++) {
            JSONObject event = activity.optJSONObject(i);
            if (event == null) continue;
            LinearLayout row = ui.row();
            row.setGravity(Gravity.CENTER_VERTICAL);
            TextView name = ui.text(event.optString("name"), 12, TEXT);
            ui.single(name);
            ui.flex(row, name);
            ui.gap(row, 8);
            String status = event.has("exit_code") ? localized(R.string.exit) + event.optInt("exit_code")
                    : stateLabel(event.optString("state"));
            ui.add(row, ui.text(status, 11, stateColor(event.optString("state"))), WRAP, WRAP);
            if (timeline.getChildCount() > 0) ui.add(timeline, ui.line(), MATCH, 1);
            ui.add(timeline, row, MATCH, 34);
        }
        ui.add(body, timeline, MATCH, WRAP);
    }

    private void addHeading(LinearLayout card, JSONObject agent) {
        String state = agent.optString("state");
        LinearLayout heading = ui.row();
        heading.setGravity(Gravity.CENTER_VERTICAL);
        View dot = new View(ui.activity);
        dot.setBackground(ui.background(stateColor(state), 8, 0));
        ui.add(heading, dot, 7, 7);
        ui.gap(heading, 8);
        TextView title = ui.title(agent.optString("title", localized(R.string.ui_subagent)), 15);
        ui.flex(heading, title);
        ui.add(card, heading, MATCH, WRAP);
        String mode = agent.optString("mode").equals("research") ? localized(R.string.search_2) : localized(R.string.implementation);
        ui.gap(card, 3);
        ui.add(card, ui.text(mode + " · " + stateLabel(state), 11, stateColor(state)), MATCH, WRAP);
    }

    private void stop(String id) {
        if (!stoppingId.isEmpty()) return;
        stoppingId = id;
        render();
        owner.request("chat.subagent.cancel", json("id", job, "subagent_id", id), reply -> {
            stoppingId = "";
            JSONArray latest = reply.optJSONArray("subagents");
            if (latest != null) {
                update(job, latest);
                onUpdate.accept(latest);
            }
        }, error -> {
            stoppingId = "";
            if (!dialog.isShowing()) return;
            render();
            owner.toast(error);
        });
    }

    static boolean isActive(JSONObject agent) {
        String state = agent.optString("state");
        return state.equals("running") || state.equals("waiting_for_approval")
                || state.equals("stopping") || state.equals("paused_quota");
    }

    private static int stateColor(String state) {
        switch (state) {
            case "completed": return 0xff8bd1a7;
            case "running": return ACCENT;
            case "failed":
            case "unknown": return 0xffe69494;
            case "waiting_for_approval":
            case "paused_quota": return 0xffe5b869;
            default: return MUTED;
        }
    }

    private static String stateLabel(String state) {
        switch (state) {
            case "pending": return localized(R.string.ui_pending);
            case "queued": return localized(R.string.in_line);
            case "running": return localized(R.string.running);
            case "waiting_for_approval": return localized(R.string.awaiting_approval);
            case "paused_quota": return localized(R.string.paused_by_quota_2);
            case "stopping": return "Interrompendo";
            case "completed": return localized(R.string.completed_4);
            case "failed": return localized(R.string.ui_failed);
            case "unknown": return localized(R.string.uncertain_outcome);
            case "rejected": return localized(R.string.ui_declined);
            case "cancelled":
            case "interrupted": return localized(R.string.interrupted);
            default: return state;
        }
    }
}
