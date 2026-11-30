package com.orbita.ide;

import static com.orbita.ide.OrbitStrings.localized;

import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONException;
import org.json.JSONObject;

import java.text.NumberFormat;
import java.util.Locale;
import java.util.function.Consumer;

import static com.orbita.ide.OrbitAssistantViewVisual.*;

final class OrbitContextSheet {
    interface Requester {
        void request(String action, JSONObject payload, Consumer<JSONObject> ok, Consumer<String> fail);
    }

    static final int AMBER_TEXT = 0xffe5b869;
    static final int AMBER_BG = 0xff241e14;
    static final int AMBER_BORDER = 0xff4a3b20;
    static final int RED_TEXT = 0xffe57373;
    static final int RED_BG = 0xff261616;
    static final int RED_BORDER = 0xff4d2626;

    private final OrbitAssistantViewVisual ui;
    private final Requester requester;
    private final String sessionId;
    private final String scope;
    private final String fallbackModel;
    private final boolean busy;
    private final Consumer<JSONObject> onUsageUpdated;
    private final Consumer<JSONObject> onCompacted;
    private final Consumer<String> onToast;

    private OrbitAssistantSheet sheet;
    private LinearLayout content;
    private JSONObject usage;
    private boolean compacting;
    private String compactFeedback = "";
    private String compactError = "";
    private boolean editingLimit;
    private boolean savingLimit;
    private String limitError = "";
    private EditText limitInput;

    private OrbitContextSheet(OrbitAssistantViewVisual ui, Requester requester, String sessionId, String scope,
                              String fallbackModel, JSONObject initialUsage, boolean busy,
                              Consumer<JSONObject> onUsageUpdated, Consumer<JSONObject> onCompacted,
                              Consumer<String> onToast) {
        this.ui = ui;
        this.requester = requester;
        this.sessionId = sessionId == null ? "" : sessionId;
        this.scope = "dev".equals(scope) ? "dev" : "chat";
        this.fallbackModel = fallbackModel == null ? "" : fallbackModel;
        this.usage = initialUsage;
        this.busy = busy;
        this.onUsageUpdated = onUsageUpdated;
        this.onCompacted = onCompacted;
        this.onToast = onToast;
    }

    static void show(OrbitAssistantViewVisual ui, Requester requester, String sessionId, String scope,
                     String fallbackModel, JSONObject initialUsage, boolean busy,
                     Consumer<JSONObject> onUsageUpdated, Consumer<JSONObject> onCompacted,
                     Consumer<String> onToast) {
        new OrbitContextSheet(ui, requester, sessionId, scope, fallbackModel, initialUsage, busy,
                onUsageUpdated, onCompacted, onToast).open();
    }

    static String formatCompactTokens(long tokens) {
        if (tokens < 0) tokens = 0;
        if (tokens < 1000) return Long.toString(tokens);
        if (tokens < 10_000) {
            double k = tokens / 1000.0;
            long rounded = Math.round(k * 10.0);
            if (rounded % 10 == 0) return (rounded / 10) + "k";
            return String.format(Locale.US, "%.1fk", rounded / 10.0);
        }
        if (tokens < 1_000_000) {
            return Math.round(tokens / 1000.0) + "k";
        }
        double m = tokens / 1_000_000.0;
        long rounded = Math.round(m * 10.0);
        if (rounded % 10 == 0) return (rounded / 10) + "M";
        return String.format(Locale.US, "%.1fM", rounded / 10.0);
    }

    static String formatPillText(JSONObject usage) {
        long ctx = usage == null ? 0 : Math.max(0, usage.optLong("context_tokens", 0));
        long limit = usage == null ? 128_000 : Math.max(1, usage.optLong("context_limit", 128_000));
        boolean estimated = usage != null && usage.optBoolean("estimated", false);
        int pct = (int) Math.min(100, Math.round((ctx * 100.0) / limit));
        String prefix = (estimated && ctx > 0) ? "~" : "";
        return prefix + formatCompactTokens(ctx) + "/" + formatCompactTokens(limit) + " · " + pct + "%";
    }

    static double usagePercent(JSONObject usage) {
        if (usage == null) return 0.0;
        long ctx = Math.max(0, usage.optLong("context_tokens", 0));
        long limit = Math.max(1, usage.optLong("context_limit", 128_000));
        return Math.min(100.0, (ctx * 100.0) / limit);
    }

    static void styleContextPill(OrbitAssistantViewVisual ui, TextView pill, JSONObject usage) {
        double pct = usagePercent(usage);
        int textColor = MUTED;
        int bgColor = ITEM;
        int borderColor = BORDER;
        if (pct >= 90.0) {
            textColor = RED_TEXT;
            bgColor = RED_BG;
            borderColor = RED_BORDER;
        } else if (pct >= 70.0) {
            textColor = AMBER_TEXT;
            bgColor = AMBER_BG;
            borderColor = AMBER_BORDER;
        }
        pill.setText(formatPillText(usage));
        pill.setTextColor(textColor);
        pill.setBackground(ui.ripple(bgColor, 8, borderColor));
    }

    private static String formatFullNumber(long value) {
        return NumberFormat.getIntegerInstance(new Locale("pt", "BR")).format(Math.max(0, value));
    }

    private void open() {
        content = ui.column();
        ScrollView scroll = ui.scroll();
        scroll.addView(content);

        sheet = new OrbitAssistantSheet.Builder(ui)
                .setTitle(localized(R.string.context_and_tokens))
                .setView(scroll)
                .setNegativeButton(localized(R.string.close), null)
                .show();

        render();
        refreshFromBridge();
    }

    private void refreshFromBridge() {
        JSONObject payload = new JSONObject();
        try {
            if (!sessionId.isEmpty()) payload.put("session_id", sessionId);
            payload.put("scope", scope);
        } catch (JSONException ignored) { }
        requester.request("chat.usage", payload, result -> {
            if (sheet == null || !sheet.isShowing()) return;
            usage = result;
            if (onUsageUpdated != null) onUsageUpdated.accept(result);
            render();
        }, err -> { });
    }

    private void render() {
        if (content == null) return;
        ui.expand(content);
        content.removeAllViews();

        JSONObject data = usage == null ? new JSONObject() : usage;
        String model = data.optString("model", "");
        if (model.isEmpty()) model = fallbackModel.isEmpty() ? localized(R.string.active_model) : fallbackModel;
        if (model.contains("/")) model = model.substring(model.lastIndexOf('/') + 1);
        boolean estimated = data.optBoolean("estimated", false);
        long ctxTokens = Math.max(0, data.optLong("context_tokens", 0));
        long ctxLimit = Math.max(1, data.optLong("context_limit", 128_000));
        double pct = Math.min(100.0, (ctxTokens * 100.0) / ctxLimit);

        // Header badges: model + measurement precision
        LinearLayout badges = ui.row();
        TextView modelBadge = ui.text(model, 11, TEXT);
        ui.single(modelBadge);
        ui.padding(modelBadge, 9, 4);
        modelBadge.setBackground(ui.background(ITEM, 8, BORDER));
        ui.add(badges, modelBadge, WRAP, WRAP);
        ui.gap(badges, 6);

        String precisionLabel = ctxTokens == 0 ? localized(R.string.no_shifts) : (estimated ? localized(R.string.ui_estimated) : localized(R.string.ui_reported_api));
        TextView precisionBadge = ui.text(precisionLabel, 11, estimated ? AMBER_TEXT : MUTED);
        ui.padding(precisionBadge, 9, 4);
        precisionBadge.setBackground(ui.background(estimated ? AMBER_BG : SURFACE, 8, estimated ? AMBER_BORDER : BORDER));
        ui.add(badges, precisionBadge, WRAP, WRAP);
        ui.add(content, badges, MATCH, WRAP);
        ui.gap(content, 10);

        // Context window progress card
        String limitSource = data.optString("context_limit_source", "");
        String sourceLabel = sourceCaption(limitSource);
        LinearLayout windowCard = ui.boxed(12);
        LinearLayout windowTop = ui.row();
        windowTop.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout windowTitleRow = ui.row();
        windowTitleRow.setGravity(Gravity.CENTER_VERTICAL);
        ui.add(windowTitleRow, ui.title(localized(R.string.context_window), 13), WRAP, WRAP);
        if (!sourceLabel.isEmpty()) {
            ui.gap(windowTitleRow, 6);
            boolean isManual = "manual".equals(limitSource);
            TextView srcBadge = ui.text(sourceLabel, 10, isManual ? ACCENT : MUTED);
            ui.padding(srcBadge, 6, 2);
            srcBadge.setBackground(ui.background(ITEM, 6, isManual ? ACCENT : BORDER));
            ui.add(windowTitleRow, srcBadge, WRAP, WRAP);
        }
        ui.flex(windowTop, windowTitleRow);
        int pctColor = pct >= 90.0 ? RED_TEXT : (pct >= 70.0 ? AMBER_TEXT : TEXT);
        TextView pctLabel = ui.title(String.format(new Locale("pt", "BR"), "%.1f%%", pct), 13);
        pctLabel.setTextColor(pctColor);
        ui.add(windowTop, pctLabel, WRAP, WRAP);
        ui.gap(windowTop, 8);
        TextView adjustBtn = ui.text(editingLimit ? localized(R.string.close) : localized(R.string.ui_adjust), 11, ACCENT);
        ui.padding(adjustBtn, 8, 3);
        ui.clickable(adjustBtn, ITEM, 7, BORDER, () -> {
            editingLimit = !editingLimit;
            limitError = "";
            render();
        });
        ui.add(windowTop, adjustBtn, WRAP, WRAP);
        ui.add(windowCard, windowTop, MATCH, WRAP);
        ui.gap(windowCard, 8);

        FrameLayout track = new FrameLayout(ui.activity);
        track.setBackground(ui.background(ITEM, 6, BORDER));
        View fill = new View(ui.activity);
        int fillColor = pct >= 90.0 ? RED_TEXT : (pct >= 70.0 ? AMBER_TEXT : TEXT);
        GradientDrawable fillBg = ui.background(fillColor, 5, 0);
        fill.setBackground(fillBg);
        track.addView(fill, new FrameLayout.LayoutParams(0, MATCH));
        ui.add(windowCard, track, MATCH, 10);
        track.post(() -> {
            int w = track.getWidth();
            if (w <= 0) return;
            int targetW = ctxTokens == 0 ? 0 : Math.max(ui.dp(6), (int) Math.round(w * (pct / 100.0)));
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) fill.getLayoutParams();
            lp.width = Math.min(w, targetW);
            fill.setLayoutParams(lp);
        });

        ui.gap(windowCard, 7);
        String prefix = (estimated && ctxTokens > 0) ? "~" : "";
        TextView counts = ui.text(
                prefix + formatFullNumber(ctxTokens) + " / " + formatFullNumber(ctxLimit) + " tokens",
                12, MUTED);
        counts.setFontFeatureSettings("tnum");
        ui.add(windowCard, counts, MATCH, WRAP);
        JSONObject modelMeta = data.optJSONObject("model_meta");
        if (modelMeta != null) {
            long outLimit = modelMeta.optLong("output_limit", 0);
            double sessCost = modelMeta.optDouble("session_cost_usd", -1);
            StringBuilder metaLine = new StringBuilder();
            if (outLimit > 0) metaLine.append(localized(R.string.max_output)).append(formatCompactTokens(outLimit));
            if (sessCost > 0.0) {
                if (metaLine.length() > 0) metaLine.append(" · ");
                metaLine.append(String.format(Locale.US, localized(R.string.estimated_cost_4f), sessCost));
            }
            if (metaLine.length() > 0) {
                ui.gap(windowCard, 4);
                TextView metaTv = ui.text(metaLine.toString(), 11, MUTED);
                metaTv.setFontFeatureSettings("tnum");
                ui.add(windowCard, metaTv, MATCH, WRAP);
            }
        }
        if (editingLimit) {
            ui.gap(windowCard, 10);
            ui.add(windowCard, ui.text(localized(R.string.manual_limit_for_this_model_ex_256k), 11, MUTED), MATCH, WRAP);
            ui.gap(windowCard, 4);
            String prefill = "manual".equals(limitSource) ? Long.toString(ctxLimit) : "";
            limitInput = ui.field(localized(R.string.automatic_empty_detect), prefill, false);
            ui.add(windowCard, limitInput, MATCH, WRAP);
            if (!limitError.isEmpty()) {
                ui.gap(windowCard, 6);
                ui.add(windowCard, ui.text(limitError, 11, RED_TEXT), MATCH, WRAP);
            }
            ui.gap(windowCard, 8);
            if (savingLimit) {
                LinearLayout savingRow = ui.row();
                savingRow.setGravity(Gravity.CENTER_VERTICAL);
                ui.add(savingRow, new OrbitDotsView(ui.activity), WRAP, WRAP);
                ui.gap(savingRow, 8);
                ui.add(savingRow, ui.text(localized(R.string.saving_limit), 12, MUTED), WRAP, WRAP);
                ui.add(windowCard, savingRow, MATCH, WRAP);
            } else {
                LinearLayout limitActions = ui.row();
                ui.flex(limitActions, ui.pill(localized(R.string.save_limit), "check", true, () -> {
                    String raw = limitInput == null ? "" : limitInput.getText().toString().trim();
                    saveContextLimit(raw, data);
                }));
                ui.gap(limitActions, 8);
                ui.add(limitActions, ui.pill(localized(R.string.automatic), "refresh", false, () -> saveContextLimit("", data)), WRAP, 36);
                ui.add(windowCard, limitActions, MATCH, WRAP);
            }
        }
        ui.add(content, windowCard, MATCH, WRAP);
        ui.gap(content, 10);

        // Last turn card
        JSONObject lastTurn = data.optJSONObject("last_turn");
        if (lastTurn == null) lastTurn = new JSONObject();
        LinearLayout lastCard = ui.boxed(12);
        ui.add(lastCard, ui.title(localized(R.string.last_turn), 13), MATCH, WRAP);
        ui.gap(lastCard, 6);
        addMetricRow(lastCard, localized(R.string.input), lastTurn.optLong("input", 0), estimated);
        addMetricRow(lastCard, localized(R.string.output), lastTurn.optLong("output", 0), estimated);
        long lastThinking = lastTurn.optLong("thinking", 0);
        if (lastThinking > 0) addMetricRow(lastCard, localized(R.string.reasoning_2), lastThinking, false);
        long lastCached = lastTurn.optLong("cached", 0);
        if (lastCached > 0) addMetricRow(lastCard, localized(R.string.ui_prompt_cache), lastCached, false);
        addMetricRow(lastCard, localized(R.string.shift_total), lastTurn.optLong("total", 0), estimated);
        ui.add(content, lastCard, MATCH, WRAP);
        ui.gap(content, 10);

        // Session totals card
        JSONObject session = data.optJSONObject("session");
        if (session == null) session = new JSONObject();
        LinearLayout sessionCard = ui.boxed(12);
        LinearLayout sessionHead = ui.row();
        ui.flex(sessionHead, ui.title(localized(R.string.session_total), 13));
        long turns = session.optLong("turns", 0);
        TextView turnsBadge = ui.text(turns == 1 ? "1 turno" : turns + " turnos", 11, MUTED);
        ui.add(sessionHead, turnsBadge, WRAP, WRAP);
        ui.add(sessionCard, sessionHead, MATCH, WRAP);
        ui.gap(sessionCard, 6);
        addMetricRow(sessionCard, localized(R.string.accumulated_entry), session.optLong("total_input", 0), false);
        addMetricRow(sessionCard, localized(R.string.accumulated_output), session.optLong("total_output", 0), false);
        long totalThinking = session.optLong("total_thinking", 0);
        if (totalThinking > 0) addMetricRow(sessionCard, localized(R.string.accumulated_reasoning), totalThinking, false);
        long totalCached = session.optLong("total_cached", 0);
        if (totalCached > 0) addMetricRow(sessionCard, localized(R.string.ui_total_cached), totalCached, false);
        addMetricRow(sessionCard, localized(R.string.ui_running_total), session.optLong("total_tokens", 0), false);
        ui.add(content, sessionCard, MATCH, WRAP);
        ui.gap(content, 12);

        // Compaction feedback / action
        if (!compactFeedback.isEmpty()) {
            LinearLayout okBox = ui.boxed(10);
            okBox.setBackground(ui.background(ITEM, 9, BORDER));
            TextView okText = ui.text(compactFeedback, 12, TEXT);
            ui.add(okBox, okText, MATCH, WRAP);
            ui.add(content, okBox, MATCH, WRAP);
            ui.gap(content, 8);
            ui.popIn(okBox, 0);
        }
        if (!compactError.isEmpty()) {
            LinearLayout errBox = ui.boxed(10);
            errBox.setBackground(ui.background(RED_BG, 9, RED_BORDER));
            TextView errText = ui.text(compactError, 12, RED_TEXT);
            ui.add(errBox, errText, MATCH, WRAP);
            ui.add(content, errBox, MATCH, WRAP);
            ui.gap(content, 8);
            ui.popIn(errBox, 0);
        }

        if (compacting) {
            LinearLayout loading = ui.row();
            loading.setGravity(Gravity.CENTER);
            loading.setBackground(ui.background(ITEM, 10, BORDER));
            ui.padding(loading, 12, 12);
            ui.add(loading, new OrbitDotsView(ui.activity), WRAP, WRAP);
            ui.gap(loading, 10);
            ShimmerLabel label = new ShimmerLabel(ui.activity);
            label.setText(localized(R.string.compressing_context));
            ui.add(loading, label, WRAP, WRAP);
            ui.add(content, loading, MATCH, WRAP);
        } else {
            boolean canCompact = !sessionId.isEmpty() && !busy;
            TextView compactBtn = ui.pill(localized(R.string.compress_context), "layers", canCompact, () -> {
                if (!canCompact) {
                    onToast.accept(busy ? localized(R.string.wait_for_the_current_response_to_finish) : localized(R.string.send_a_message_before_zipping));
                    return;
                }
                triggerCompact();
            });
            if (!canCompact) compactBtn.setAlpha(0.45f);
            ui.add(content, compactBtn, MATCH, 42);
        }
    }

    private void addMetricRow(LinearLayout parent, String label, long value, boolean estimated) {
        LinearLayout row = ui.row();
        ui.padding(row, 0, 2);
        ui.flex(row, ui.text(label, 12, MUTED));
        String prefix = (estimated && value > 0) ? "~" : "";
        TextView val = ui.title(prefix + formatFullNumber(value), 12);
        val.setFontFeatureSettings("tnum");
        ui.add(row, val, WRAP, WRAP);
        ui.add(parent, row, MATCH, WRAP);
    }

    private void triggerCompact() {
        compacting = true;
        compactError = "";
        compactFeedback = "";
        render();

        JSONObject payload = new JSONObject();
        try {
            payload.put("session_id", sessionId);
            payload.put("scope", scope);
        } catch (JSONException ignored) { }

        requester.request("chat.compact", payload, result -> {
            if (sheet == null || !sheet.isShowing()) return;
            compacting = false;
            long before = result.optLong("before_tokens", 0);
            long after = result.optLong("after_tokens", 0);
            compactFeedback = localized(R.string.compressed_context) + formatCompactTokens(before) + " → " + formatCompactTokens(after) + " tokens";
            JSONObject updated = result.optJSONObject("usage");
            if (updated != null) {
                usage = updated;
                if (onUsageUpdated != null) onUsageUpdated.accept(updated);
            }
            if (onCompacted != null) onCompacted.accept(result);
            render();
        }, error -> {
            if (sheet == null || !sheet.isShowing()) return;
            compacting = false;
            compactError = error == null || error.trim().isEmpty() ? localized(R.string.unable_to_compress_context) : error;
            render();
        });
    }

    private static String sourceCaption(String source) {
        if (source == null) return "";
        switch (source) {
            case "manual": return "Manual";
            case "api": return "API";
            case "provider": return localized(R.string.provider);
            case "models_dev": return "models.dev";
            case "known": return localized(R.string.model_2);
            case "default": return localized(R.string.action_default);
            default: return "";
        }
    }

    private void saveContextLimit(String rawLimit, JSONObject currentData) {
        savingLimit = true;
        limitError = "";
        render();

        JSONObject payload = new JSONObject();
        try {
            if (!sessionId.isEmpty()) payload.put("session_id", sessionId);
            payload.put("scope", scope);
            String model = currentData.optString("model", "");
            if (model.isEmpty()) model = fallbackModel;
            if (!model.isEmpty()) payload.put("model", model);
            String pid = currentData.optString("provider_id", "");
            if (!pid.isEmpty()) payload.put("provider_id", pid);
            payload.put("context_limit", rawLimit == null ? "" : rawLimit.trim());
        } catch (JSONException ignored) { }

        requester.request("chat.context_limit", payload, result -> {
            if (sheet == null || !sheet.isShowing()) return;
            savingLimit = false;
            editingLimit = false;
            limitError = "";
            JSONObject updated = result.optJSONObject("usage");
            if (updated != null) {
                usage = updated;
                if (onUsageUpdated != null) onUsageUpdated.accept(updated);
            }
            render();
        }, error -> {
            if (sheet == null || !sheet.isShowing()) return;
            savingLimit = false;
            limitError = error == null || error.trim().isEmpty() ? localized(R.string.unable_to_save_limit) : error;
            render();
        });
    }
}
