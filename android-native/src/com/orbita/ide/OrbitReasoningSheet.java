package com.orbita.ide;

import static com.orbita.ide.OrbitAssistantViewVisual.*;
import static com.orbita.ide.OrbitStrings.localized;

import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.function.BiConsumer;

final class OrbitReasoningSheet {
    private static final class Option {
        final String model;
        final String level;
        final String label;

        Option(String model, String level, String label) {
            this.model = model;
            this.level = level;
            this.label = label;
        }
    }

    private OrbitReasoningSheet() {}

    static Collection<ArrayList<JSONObject>> googleFamilies(JSONArray models) {
        LinkedHashMap<String, ArrayList<JSONObject>> families = new LinkedHashMap<>();
        for (int i = 0; i < models.length(); i++) {
            JSONObject model = models.optJSONObject(i);
            if (model == null) continue;
            JSONObject thinking = model.optJSONObject("thinking");
            String key = thinking == null ? "model:" + model.optString("id") : "family:" + thinking.optString("family");
            families.computeIfAbsent(key, ignored -> new ArrayList<>()).add(model);
        }
        return families.values();
    }

    static String googleTitle(List<JSONObject> family) {
        JSONObject first = family.get(0);
        String name = first.optString("name", first.optString("id"));
        JSONObject thinking = first.optJSONObject("thinking");
        return thinking == null ? name : thinking.optString("family_name", name);
    }

    static boolean googleHasReasoning(List<JSONObject> family) {
        JSONObject model = family.get(0);
        JSONArray levels = model.optJSONArray("thinking_levels");
        return model.optJSONObject("thinking") != null || model.optBoolean("supports_thinking")
                || levels != null && levels.length() > 0;
    }

    static void chooseGoogle(OrbitAssistantViewVisual ui, OrbitModelPicker.Requester requester, String account,
                             ArrayList<JSONObject> family, String selectedModel, String selectedLevel,
                             BiConsumer<String, String> select) {
        JSONObject model = family.get(0);
        String id = model.optString("id");
        if (!googleHasReasoning(family)) {
            select.accept(id, "");
            return;
        }

        ArrayList<Option> options;
        if (model.optJSONObject("thinking") != null) {
            family.sort(Comparator.comparingInt(item -> item.optJSONObject("thinking").optInt("order")));
            options = new ArrayList<>();
            for (JSONObject variant : family) {
                JSONObject thinking = variant.optJSONObject("thinking");
                String level = thinking.optString("level");
                options.add(new Option(variant.optString("id"), null, label(level, thinking.optString("label"))));
            }
            show(ui, googleTitle(family), options, selectedModel, selectedLevel, select);
            return;
        }

        boolean check = model.optBoolean("can_detect_reasoning") && model.optLong("reasoning_checked_at") == 0
                && !hasLevels(model);
        showModel(ui, requester, model, googleTitle(family), selectedModel, selectedLevel, select,
                check ? "google.reasoning" : null, OrbitAssistantBridge.object("account_id", account, "model", id));
    }

    static void chooseExternal(OrbitAssistantViewVisual ui, OrbitModelPicker.Requester requester, String provider,
                               JSONObject model, String selectedModel, String selectedLevel,
                               BiConsumer<String, String> select) {
        String id = model.optString("id");
        if (!model.optBoolean("reasoning") && !hasLevels(model)) {
            select.accept(id, null);
            return;
        }
        showModel(ui, requester, model, model.optString("name", id), selectedModel, selectedLevel, select,
                hasLevels(model) || model.has("thinking_levels") ? null : "providers.reasoning",
                OrbitAssistantBridge.object("provider_id", provider, "model", id));
    }

    private static boolean hasLevels(JSONObject model) {
        JSONArray levels = model.optJSONArray("thinking_levels");
        return levels != null && levels.length() > 0;
    }

    private static ArrayList<Option> options(JSONObject model) {
        String id = model.optString("id");
        ArrayList<Option> options = new ArrayList<>();
        options.add(new Option(id, "", localized(R.string.automatic)));
        JSONArray levels = model.optJSONArray("thinking_levels");
        for (int i = 0; levels != null && i < levels.length(); i++) {
            String level = levels.optString(i);
            if (!level.isEmpty()) options.add(new Option(id, level, label(level, "")));
        }
        return options;
    }

    private static void showModel(OrbitAssistantViewVisual ui, OrbitModelPicker.Requester requester, JSONObject model,
                                  String title, String selectedModel, String selectedLevel,
                                  BiConsumer<String, String> select, String route, JSONObject input) {
        LinearLayout content = ui.column();
        OrbitAssistantSheet modal = new OrbitAssistantSheet.Builder(ui).setTitle(title).setView(content)
                .setNegativeButton(localized(R.string.close), null).show();
        String status = route != null ? localized(R.string.reasoning_checking)
                : hasLevels(model) ? "" : localized(R.string.reasoning_no_levels);
        render(ui, modal, content, options(model), selectedModel, selectedLevel, select, status);
        if (route == null) return;
        requester.request(route, input, result -> {
            JSONArray detected = result.optJSONArray("thinking_levels");
            try {
                model.put("thinking_levels", detected == null ? new JSONArray() : detected);
                if ("google.reasoning".equals(route)) model.put("reasoning_checked_at", System.currentTimeMillis() / 1000);
            } catch (JSONException ignored) { }
            if (modal.isShowing()) render(ui, modal, content, options(model), selectedModel, selectedLevel, select,
                    hasLevels(model) ? "" : localized(R.string.reasoning_no_levels));
        }, error -> {
            if (modal.isShowing()) render(ui, modal, content, options(model), selectedModel, selectedLevel, select, error);
        });
    }

    private static void show(OrbitAssistantViewVisual ui, String title, List<Option> options,
                             String selectedModel, String selectedLevel, BiConsumer<String, String> select) {
        LinearLayout content = ui.column();
        OrbitAssistantSheet modal = new OrbitAssistantSheet.Builder(ui).setTitle(title).setView(content)
                .setNegativeButton(localized(R.string.close), null).show();
        render(ui, modal, content, options, selectedModel, selectedLevel, select, "");
    }

    private static void render(OrbitAssistantViewVisual ui, OrbitAssistantSheet modal, LinearLayout content,
                               List<Option> options, String selectedModel, String selectedLevel,
                               BiConsumer<String, String> select, String status) {
        content.removeAllViews();
        ui.add(content, ui.text(localized(R.string.reasoning), 13, MUTED), MATCH, WRAP);
        ui.gap(content, 8);
        for (Option option : options) {
            boolean active = option.model.equals(selectedModel)
                    && (option.level == null || option.level.equals(selectedLevel));
            ui.add(content, ui.tile("ai", option.label, "", active ? "✓" : "", TEXT, () -> {
                modal.dismiss();
                select.accept(option.model, option.level);
            }), MATCH, WRAP);
            ui.gap(content, 5);
        }
        if (!status.isEmpty()) {
            TextView notice = ui.text(status, 12, MUTED);
            notice.setAccessibilityLiveRegion(android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE);
            ui.add(content, notice, MATCH, WRAP);
        }
    }

    static String label(String level, String fallback) {
        switch (level == null ? "" : level) {
            case "": return localized(R.string.automatic);
            case "minimal": return localized(R.string.minimum);
            case "low": return localized(R.string.low);
            case "medium": return localized(R.string.medium);
            case "high": return localized(R.string.high);
            case "xhigh": return "Extra";
            default:
                if (!fallback.isEmpty()) return fallback;
                return level.substring(0, 1).toUpperCase(Locale.ROOT) + level.substring(1);
        }
    }
}
