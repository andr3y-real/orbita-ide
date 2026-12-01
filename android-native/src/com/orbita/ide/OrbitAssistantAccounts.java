package com.orbita.ide;

import static com.orbita.ide.OrbitStrings.localized;

import android.content.res.ColorStateList;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Locale;
import java.util.function.Consumer;

import static com.orbita.ide.OrbitAssistantViewVisual.*;

/** Account controls backed by the paired Órbita service. */
final class OrbitAssistantAccounts {
    private static final int MATCH = -1, WRAP = -2;
    private final MainActivity activity;
    private final OrbitAssistantView screens;
    private final OrbitAssistantController controller;
    private final OrbitAssistantViewVisual ui;
    private final OrbitGoogleLogin googleLogin;
    private final OrbitCodexLogin codexLogin;
    private LinearLayout body;
    private TextView notice;
    private int generation;

    OrbitAssistantAccounts(MainActivity activity, OrbitAssistantView screens, OrbitAssistantController controller,
                           OrbitAssistantBridge bridge) {
        this.activity = activity;
        this.screens = screens;
        this.controller = controller;
        this.ui = screens.ui;
        googleLogin = new OrbitGoogleLogin(activity, screens::request, bridge::port);
        codexLogin = new OrbitCodexLogin(ui, screens::request);
    }

    FrameLayout open() {
        generation++;
        OrbitAssistantViewVisual.Backdrop frame = screens.backdrop();
        LinearLayout outer = screens.columnOver(frame);
        ui.add(outer, screens.top(localized(R.string.accounts_and_models), "", true,
                () -> controller.navigate("assistant.settings"), null, null), MATCH, 52);
        ScrollView scroll = ui.scroll();
        body = ui.column();
        ui.padding(body, 14, 16);
        scroll.addView(body);
        ui.flex(outer, scroll);
        refresh();
        return frame;
    }

    void destroy() {
        generation++;
        googleLogin.cancel();
        codexLogin.cancel();
    }

    private JSONObject data(Object... entries) { return OrbitAssistantView.json(entries); }

    private void refresh() {
        int screen = generation;
        body.removeAllViews();
        notice = ui.text(localized(R.string.loading_accounts), 13, OrbitAssistantViewVisual.MUTED);
        ui.add(body, notice, MATCH, WRAP);
        controller.request("google.status", data(), new OrbitAssistantView.Result() {
            @Override public void success(JSONObject value) {
                if (screen == generation) render(value);
            }
            @Override public void failure(String message) {
                if (screen == generation) {
                    notice.setText(message);
                    action(body, localized(R.string.try_again), OrbitAssistantAccounts.this::refresh);
                }
            }
        });
    }

    private void render(JSONObject result) {
        body.removeAllViews();
        LinearLayout login = ui.boxed(16);
        ui.add(body, login, MATCH, WRAP);
        ui.add(login, ui.title("Google", 17), MATCH, 31);
        notice = ui.text("", 13, OrbitAssistantViewVisual.MUTED);
        ui.add(login, notice, MATCH, WRAP);
        JSONArray accounts = result.optJSONArray("accounts");
        if (result.optBoolean("configured")) {
            if (googleLogin.running()) {
                notice.setText(localized(R.string.authorize_in_the_browser_and_return_to));
            }
            action(login, accounts == null || accounts.length() == 0
                    ? localized(R.string.sign_in_with_google) : localized(R.string.connect_another_google_account), this::startLogin);
        } else {
            notice.setText(localized(R.string.signing_in_with_google_waits_for_orbita));
        }
        action(login, localized(R.string.update_accounts), this::refresh);
        action(login, localized(R.string.automatic_switching_and_priorities), this::failover);
        action(login, localized(R.string.codex_accounts), this::showCodex);

        String selected = result.isNull("active_account") ? "" : result.optString("active_account");
        for (int index = 0; accounts != null && index < accounts.length(); index++) {
            JSONObject account = accounts.optJSONObject(index);
            if (account != null) accountCard(account, selected);
        }
    }

    void showCodex() {
        LinearLayout content = ui.column();
        OrbitAssistantSheet sheet = new OrbitAssistantSheet.Builder(ui).setTitle("Codex")
                .setView(content).setPositiveButton(localized(R.string.close), null).show();
        renderCodex(sheet, content);
    }

    private void renderCodex(OrbitAssistantSheet sheet, LinearLayout content) {
        content.removeAllViews();
        TextView status = ui.text(localized(R.string.loading_accounts), 13, MUTED);
        ui.add(content, status, MATCH, WRAP);
        screens.request("codex.status", data(), result -> {
            if (!sheet.isShowing()) return;
            JSONArray accounts = result.optJSONArray("accounts");
            content.removeAllViews();
            for (int i = 0; accounts != null && i < accounts.length(); i++) {
                JSONObject account = accounts.optJSONObject(i);
                if (account == null) continue;
                String id = account.optString("id");
                LinearLayout card = ui.boxed(14);
                ui.add(card, ui.title("Codex", 15), MATCH, WRAP);
                String plan = account.optString("plan");
                if (!plan.isEmpty()) ui.add(card, ui.text(plan, 12, MUTED), MATCH, WRAP);
                action(card, localized(R.string.quotas), () -> showCodexQuotas(id));
                action(card, localized(R.string.update_templates), () -> {
                    status.setText(localized(R.string.loading_providers));
                    if (status.getParent() == null) ui.add(content, status, MATCH, WRAP);
                    screens.request("providers.fetch_models", data("provider_id", id),
                            value -> renderCodex(sheet, content), status::setText);
                });
                action(card, localized(R.string.codex_disconnect), () -> ui.confirm(
                        localized(R.string.codex_disconnect), "Codex", localized(R.string.codex_disconnect),
                        () -> screens.request("codex.disconnect", data("account_id", id),
                                value -> renderCodex(sheet, content), activity::toast)));
                ui.add(content, card, MATCH, WRAP);
                ui.gap(content, 8);
            }
            action(content, localized(R.string.codex_sign_in), () -> codexLogin.start(id -> {
                renderCodex(sheet, content);
                screens.request("providers.fetch_models", data("provider_id", id),
                        value -> renderCodex(sheet, content), activity::toast);
            }));
        }, status::setText);
    }

    private void showCodexQuotas(String id) {
        LinearLayout quotas = ui.column();
        TextView status = ui.text(localized(R.string.checking_account_quotas), 13, MUTED);
        ui.add(quotas, status, MATCH, WRAP);
        OrbitAssistantSheet sheet = new OrbitAssistantSheet.Builder(ui).setTitle(localized(R.string.ui_quotas) + "Codex")
                .setView(quotas).setPositiveButton(localized(R.string.close), null).show();
        screens.request("codex.quotas", data("account_id", id), result -> {
            if (!sheet.isShowing()) return;
            quotas.removeAllViews();
            String plan = result.isNull("plan") ? "" : result.optString("plan");
            if (!plan.isEmpty()) ui.add(quotas, ui.title(plan, 14), MATCH, WRAP);
            LinearLayout windows = ui.column();
            ui.add(quotas, windows, MATCH, WRAP);
            quotaBars(windows, result);
        }, status::setText);
    }

    private void failover() {
        LinearLayout content = ui.column();
        TextView status = ui.text(localized(R.string.loading_configuration), 12, MUTED);
        ui.add(content, status, MATCH, WRAP);
        LinearLayout order = ui.column();
        ui.add(content, order, MATCH, WRAP);
        new OrbitAssistantSheet.Builder(ui).setTitle(localized(R.string.automatic_account_switching)).setView(content)
                .setPositiveButton(localized(R.string.close), null).show();
        screens.request("google.failover", data(), result -> renderFailover(status, order, result), status::setText);
    }

    private void renderFailover(TextView status, LinearLayout order, JSONObject data) {
        status.setText("");
        order.removeAllViews();
        android.widget.Switch toggle = new android.widget.Switch(activity);
        toggle.setTextColor(TEXT);
        toggle.setText(localized(R.string.automatic_exchange_when_reaching_quota));
        toggle.setChecked(data.optBoolean("enabled", true));
        android.content.res.ColorStateList neutral = android.content.res.ColorStateList.valueOf(TEXT);
        toggle.setThumbTintList(neutral);
        toggle.setTrackTintList(android.content.res.ColorStateList.valueOf(0xff626262));
        ui.add(order, toggle, MATCH, 46);
        toggle.setOnClickListener(view -> {
            boolean requested = toggle.isChecked();
            toggle.setEnabled(false);
            screens.request("google.failover", data("enabled", requested),
                    result -> renderFailover(status, order, result),
                    error -> { toggle.setChecked(!requested); toggle.setEnabled(true); status.setText(error); });
        });
        JSONArray accounts = data.optJSONArray("accounts");
        if (accounts == null || accounts.length() == 0) return;
        ui.add(order, ui.title(localized(R.string.priority_order), 13), MATCH, 35);
        for (int i = 0; i < accounts.length(); i++) {
            JSONObject account = accounts.optJSONObject(i);
            if (account == null) continue;
            LinearLayout row = ui.row();
            TextView level = ui.text(localized(R.string.account) + (i + 1) + " · " + account.optString("email"), 12, TEXT);
            ui.single(level);
            ui.flex(row, level);
            int index = i;
            if (i > 0) ui.add(row, ui.iconButton("up", localized(R.string.move_account_up), 15, () -> {
                JSONArray priority = new JSONArray();
                for (int j = 0; j < accounts.length(); j++) {
                    int selected = j == index - 1 ? index : j == index ? index - 1 : j;
                    JSONObject entry = accounts.optJSONObject(selected);
                    if (entry != null) priority.put(entry.optString("id"));
                }
                screens.request("google.failover", data("priority", priority),
                        result -> renderFailover(status, order, result), status::setText);
            }), 37, 35);
            ui.add(order, row, MATCH, 37);
        }
    }

    private void accountCard(JSONObject account, String selected) {
        String id = account.optString("id");
        String email = account.optString("email", localized(R.string.google_account));
        boolean active = id.equals(selected);
        ui.gap(body, 12);
        LinearLayout card = ui.boxed(16);
        ui.add(body, card, MATCH, WRAP);
        ui.add(card, ui.title(email, 15), MATCH, 35);
        String model = selectedModelLabel(account);
        ui.add(card, ui.text((active ? localized(R.string.active_account) : localized(R.string.connected_account)) + " · "
                + (model.isEmpty() ? localized(R.string.catalog_to_be_loaded) : model), 13, OrbitAssistantViewVisual.MUTED), MATCH, WRAP);
        if (!active) action(card, localized(R.string.use_this_account), () -> select(id, null));
        action(card, localized(R.string.choose_model), () -> models(id, email));
        action(card, localized(R.string.ui_view_quotas), () -> quotas(id, email));
        action(card, localized(R.string.ui_disconnect_from_orbita), () -> ui.confirm(localized(R.string.disconnect_account),
                localized(R.string.orbita_will_remove_the_local_session_from) + email + ".", localized(R.string.ui_disconnect),
                () -> request("google.disconnect", data("account_id", id), result -> refresh())));
    }

    private void startLogin() {
        googleLogin.start(this::loginNotice, accountId -> {
            activity.toast(localized(R.string.google_account_connected_choose_a_template));
            if (body != null && body.isAttachedToWindow()) refresh();
        }, message -> {
            loginNotice(message);
            activity.toast(message);
        });
    }

    private void loginNotice(String message) {
        if (notice != null) notice.setText(message);
    }

    private void models(String id, String email) {
        if (notice != null) notice.setText(localized(R.string.looking_for_models_from_this_account));
        request("google.models", data("account_id", id), result -> {
            if (notice != null) notice.setText(localized(R.string.choose_a_template_for) + email + ".");
            LinearLayout list = ui.column();
            ScrollView scroll = ui.scroll();
            scroll.addView(list);
            OrbitAssistantSheet sheet = new OrbitAssistantSheet.Builder(ui).setTitle(localized(R.string.agent_model))
                    .setView(scroll).setPositiveButton(localized(R.string.close), null).show();
            renderModelOptions(list, id, result, model -> {
                sheet.dismiss();
                select(id, model);
            });
        });
    }

    private JSONObject modelSelection(String account, JSONObject option) {
        JSONObject input = data("account_id", account);
        if (option != null) {
            OrbitAssistantView.put(input, "model", option.optString("id"));
            if (option.has("request_level")) {
                OrbitAssistantView.put(input, "thinking_level", option.optString("request_level"));
            }
        }
        return input;
    }

    private void select(String id, JSONObject option) {
        request("google.select", modelSelection(id, option), result -> {
            render(result);
            activity.toast(option == null ? localized(R.string.updated_active_account) : localized(R.string.model_saved_for_future_runs));
        });
    }

    void quickModels(Consumer<String> changed) {
        LinearLayout content = ui.column();
        ScrollView scroll = ui.scroll();
        scroll.addView(content);
        TextView status = ui.text(localized(R.string.loading_google_account), 13, OrbitAssistantViewVisual.MUTED);
        ui.add(content, status, MATCH, WRAP);
        OrbitAssistantSheet sheet = new OrbitAssistantSheet.Builder(ui).setTitle(localized(R.string.change_model))
                .setView(scroll).setPositiveButton(localized(R.string.close), null).show();
        screens.request("google.status", data(), result -> {
            if (!sheet.isShowing()) return;
            JSONObject account = activeAccount(result);
            if (account == null) {
                status.setText(localized(R.string.connect_a_google_account_to_choose_a));
                action(content, localized(R.string.open_google_accounts), () -> {
                    sheet.dismiss();
                    controller.navigate("accounts");
                });
                return;
            }
            String id = account.optString("id");
            status.setText(account.optString("email", localized(R.string.google_account)));
            LinearLayout modelList = ui.column();
            ui.add(content, modelList, MATCH, WRAP);
            ui.gap(content, 16);
            ui.add(content, ui.title(localized(R.string.account_quotas), 15), MATCH, WRAP);
            LinearLayout quotaList = ui.column();
            ui.add(content, quotaList, MATCH, WRAP);
            TextView quotaStatus = ui.text(localized(R.string.ui_checking_quotas), 12, OrbitAssistantViewVisual.MUTED);
            ui.add(quotaList, quotaStatus, MATCH, WRAP);
            TextView loading = ui.text(localized(R.string.updating_available_models_and_levels), 12, OrbitAssistantViewVisual.MUTED);
            ui.add(modelList, loading, MATCH, WRAP);
            screens.request("google.models", data("account_id", id), catalog -> {
                if (sheet.isShowing()) renderQuickModels(sheet, modelList, status, id, catalog, changed);
            }, error -> {
                if (!sheet.isShowing()) return;
                JSONArray cached = account.optJSONArray("models");
                if (cached != null && cached.length() > 0) {
                    status.setText(localized(R.string.displaying_the_saved_catalog));
                    renderQuickModels(sheet, modelList, status, id, account, changed);
                } else loading.setText(error);
            });
            screens.request("google.quotas", data("account_id", id), quotas -> {
                if (sheet.isShowing()) {
                    quotaList.removeAllViews();
                    quotaBars(quotaList, quotas);
                }
            }, quotaStatus::setText);
        }, status::setText);
    }

    private void renderQuickModels(OrbitAssistantSheet sheet, LinearLayout list, TextView status, String account,
                                   JSONObject catalog, Consumer<String> changed) {
        renderModelOptions(list, account, catalog, model -> {
            list.setVisibility(View.INVISIBLE);
            screens.request("google.select", modelSelection(account, model), updated -> {
                changed.accept(activeModelLabel(updated));
                sheet.dismiss();
            }, error -> {
                list.setVisibility(View.VISIBLE);
                status.setText(error);
            });
        });
    }

    private void renderModelOptions(LinearLayout list, String account, JSONObject catalog, Consumer<JSONObject> select) {
        list.removeAllViews();
        JSONArray models = catalog.optJSONArray("models");
        if (models == null || models.length() == 0) {
            ui.add(list, ui.text(localized(R.string.the_account_is_still_without_models), 12, OrbitAssistantViewVisual.MUTED), MATCH, WRAP);
            return;
        }
        String selected = catalog.optString("model");
        String selectedLevel = selectedLevel(catalog);
        for (ArrayList<JSONObject> family : OrbitReasoningSheet.googleFamilies(models)) {
            boolean active = false;
            for (JSONObject option : family) active |= selected.equals(option.optString("id"));
            String caption = OrbitReasoningSheet.googleHasReasoning(family) ? localized(R.string.reasoning) : "";
            ui.gap(list, 7);
            ui.add(list, ui.tile("ai", OrbitReasoningSheet.googleTitle(family), caption, active ? "✓" : "",
                    TEXT, () -> OrbitReasoningSheet.chooseGoogle(ui, screens::request, account, family, selected,
                            selectedLevel, (id, level) -> {
                                JSONObject option = data("id", id);
                                if (level != null) OrbitAssistantView.put(option, "request_level", level);
                                select.accept(option);
                            })), MATCH, WRAP);
        }
    }

    private static String thinkingLabel(JSONObject thinking) {
        return OrbitReasoningSheet.label(thinking.optString("level"), thinking.optString("label"));
    }

    private static String displayName(JSONObject model) {
        return model.optString("name", model.optString("id"));
    }

    private static String modelLabel(JSONObject model) {
        JSONObject thinking = model.optJSONObject("thinking");
        String name = displayName(model);
        return thinking == null ? name : thinking.optString("family_name", name) + " · " + thinkingLabel(thinking);
    }

    private static String selectedLevel(JSONObject account) {
        return account.isNull("thinking_level") ? "" : account.optString("thinking_level");
    }

    static JSONObject activeAccount(JSONObject result) {
        String selected = result.optString("active_account");
        JSONArray accounts = result.optJSONArray("accounts");
        for (int i = 0; accounts != null && i < accounts.length(); i++) {
            JSONObject account = accounts.optJSONObject(i);
            if (account != null && selected.equals(account.optString("id"))) return account;
        }
        return null;
    }

    static String activeModelLabel(JSONObject result) {
        JSONObject account = activeAccount(result);
        return account == null ? "" : selectedModelLabel(account);
    }

    private static String selectedModelLabel(JSONObject account) {
        if (account.isNull("model")) return "";
        String selected = account.optString("model");
        JSONArray models = account.optJSONArray("models");
        for (int i = 0; models != null && i < models.length(); i++) {
            JSONObject model = models.optJSONObject(i);
            if (model != null && selected.equals(model.optString("id"))) {
                String level = selectedLevel(account);
                return level.isEmpty() ? modelLabel(model)
                        : modelLabel(model) + " · " + thinkingLabel(OrbitAssistantView.json("level", level));
            }
        }
        return selected;
    }

    private void quotas(String id, String email) {
        if (notice != null) notice.setText(localized(R.string.checking_account_quotas));
        request("google.quotas", data("account_id", id), result -> {
            if (notice != null) notice.setText(localized(R.string.ui_quotas_updated));
            LinearLayout list = ui.column();
            quotaBars(list, result);
            ScrollView scroll = ui.scroll();
            scroll.addView(list);
            new OrbitAssistantSheet.Builder(ui).setTitle(localized(R.string.ui_quotas) + email)
                    .setView(scroll).setPositiveButton(localized(R.string.close), null).show();
        });
    }

    private void quotaBars(LinearLayout list, JSONObject result) {
        JSONArray groups = result.optJSONArray("groups");
        for (int i = 0; groups != null && i < groups.length(); i++) {
            JSONObject group = groups.optJSONObject(i);
            if (group == null) continue;
            JSONArray buckets = group.optJSONArray("buckets");
            if (buckets == null || buckets.length() == 0) continue;
            ui.gap(list, 9);
            LinearLayout card = ui.boxed(12);
            ui.add(list, card, MATCH, WRAP);
            ui.add(card, ui.title(group.optString("name", localized(R.string.quotas)), 13), MATCH, WRAP);
            for (int j = 0; j < buckets.length(); j++) {
                JSONObject bucket = buckets.optJSONObject(j);
                if (bucket == null) continue;
                ui.gap(card, 9);
                LinearLayout row = ui.row();
                String label = bucket.optString("name", localized(R.string.quota));
                String window = bucket.optString("window");
                if (!window.isEmpty()) label += " · " + window;
                ui.flex(row, ui.text(label, 12, OrbitAssistantViewVisual.TEXT));
                double percent = bucket.optDouble("remaining_percent", Double.NaN);
                boolean measured = !bucket.optBoolean("disabled") && Double.isFinite(percent);
                String value = measured ? String.format(new Locale("pt", "BR"), "%.0f%%", percent)
                        : bucket.optBoolean("disabled") || bucket.isNull("remaining_amount")
                        ? localized(R.string.unavailable) : bucket.optString("remaining_amount");
                ui.gap(row, 8);
                ui.add(row, ui.title(value, 12), WRAP, WRAP);
                ui.add(card, row, MATCH, WRAP);
                if (measured) {
                    ProgressBar bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
                    bar.setMax(1000);
                    bar.setProgress((int) Math.round(Math.max(0, Math.min(100, percent)) * 10));
                    bar.setProgressTintList(ColorStateList.valueOf(percent < 20
                            ? OrbitAssistantViewVisual.ACCENT : OrbitAssistantViewVisual.GREEN));
                    bar.setProgressBackgroundTintList(ColorStateList.valueOf(BORDER));
                    bar.setContentDescription(label + " · " + value + localized(R.string.remainder));
                    ui.add(card, bar, MATCH, 9);
                }
                String reset = formatDate(bucket.opt("reset_at"));
                if (!reset.isEmpty()) {
                    ui.add(card, ui.text(localized(R.string.renew_in) + reset, 10, OrbitAssistantViewVisual.MUTED), MATCH, WRAP);
                }
            }
        }
        if (list.getChildCount() == 0) {
            ui.add(list, ui.text(localized(R.string.the_account_has_no_quota_windows), 12, OrbitAssistantViewVisual.MUTED), MATCH, WRAP);
        }
    }

    static String formatDate(Object value) {
        try {
            Instant instant = value instanceof Number ? Instant.ofEpochSecond(((Number) value).longValue())
                    : Instant.parse(String.valueOf(value));
            return DateTimeFormatter.ofPattern(localized(R.string.dd_mm_at_hh_mm), new Locale("pt", "BR"))
                    .withZone(ZoneId.systemDefault()).format(instant);
        } catch (RuntimeException error) {
            return "";
        }
    }

    private void action(LinearLayout container, String label, Runnable run) {
        ui.gap(container, 7);
        ui.add(container, ui.button(label, run), MATCH, WRAP);
    }

    private void request(String action, JSONObject input, java.util.function.Consumer<JSONObject> success) {
        int screen = generation;
        controller.request(action, input, new OrbitAssistantView.Result() {
            @Override public void success(JSONObject value) {
                if (screen == generation) success.accept(value);
            }
            @Override public void failure(String message) {
                if (screen == generation) {
                    if (notice != null) notice.setText(message);
                    activity.toast(message);
                }
            }
        });
    }
}
