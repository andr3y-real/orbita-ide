package com.orbita.ide;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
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
import java.util.Comparator;
import java.util.LinkedHashMap;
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
    private final OrbitAssistantBridge bridge;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private LinearLayout body;
    private TextView notice;
    private int generation;
    private String loginAttempt = "";

    OrbitAssistantAccounts(MainActivity activity, OrbitAssistantView screens, OrbitAssistantController controller,
                           OrbitAssistantBridge bridge) {
        this.activity = activity;
        this.screens = screens;
        this.controller = controller;
        this.ui = screens.ui;
        this.bridge = bridge;
    }

    FrameLayout open() {
        generation++;
        OrbitAssistantViewVisual.Backdrop frame = screens.backdrop();
        LinearLayout outer = screens.columnOver(frame);
        ui.add(outer, screens.top("Contas e modelos", "", true,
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
        loginAttempt = "";
        handler.removeCallbacksAndMessages(null);
    }

    private JSONObject data(Object... entries) { return OrbitAssistantView.json(entries); }

    private void refresh() {
        int screen = generation;
        body.removeAllViews();
        notice = ui.text("Carregando contas…", 13, OrbitAssistantViewVisual.MUTED);
        ui.add(body, notice, MATCH, WRAP);
        controller.request("google.status", data(), new OrbitAssistantView.Result() {
            @Override public void success(JSONObject value) {
                if (screen == generation) render(value);
            }
            @Override public void failure(String message) {
                if (screen == generation) {
                    notice.setText(message);
                    action(body, "Tentar novamente", OrbitAssistantAccounts.this::refresh);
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
            if (!loginAttempt.isEmpty()) {
                notice.setText("Autorize no navegador e volte ao Órbita.");
            }
            action(login, accounts == null || accounts.length() == 0
                    ? "Entrar com Google" : "Conectar outra conta Google", this::startLogin);
        } else {
            notice.setText("O login com Google aguarda a configuração da ponte do Órbita.");
        }
        action(login, "Atualizar contas", this::refresh);
        action(login, "Troca automática e prioridades", this::failover);

        String selected = result.isNull("active_account") ? "" : result.optString("active_account");
        for (int index = 0; accounts != null && index < accounts.length(); index++) {
            JSONObject account = accounts.optJSONObject(index);
            if (account != null) accountCard(account, selected);
        }
    }

    private void failover() {
        LinearLayout content = ui.column();
        TextView status = ui.text("Carregando configuração…", 12, MUTED);
        ui.add(content, status, MATCH, WRAP);
        LinearLayout order = ui.column();
        ui.add(content, order, MATCH, WRAP);
        new OrbitAssistantSheet.Builder(ui).setTitle("Troca automática de conta").setView(content)
                .setPositiveButton("Fechar", null).show();
        screens.request("google.failover", data(), result -> renderFailover(status, order, result), status::setText);
    }

    private void renderFailover(TextView status, LinearLayout order, JSONObject data) {
        status.setText("");
        order.removeAllViews();
        android.widget.Switch toggle = new android.widget.Switch(activity);
        toggle.setTextColor(TEXT);
        toggle.setText("Troca automática ao atingir cota");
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
        ui.add(order, ui.title("Ordem de prioridade", 13), MATCH, 35);
        for (int i = 0; i < accounts.length(); i++) {
            JSONObject account = accounts.optJSONObject(i);
            if (account == null) continue;
            LinearLayout row = ui.row();
            TextView level = ui.text("Conta " + (i + 1) + " · " + account.optString("email"), 12, TEXT);
            ui.single(level);
            ui.flex(row, level);
            int index = i;
            if (i > 0) ui.add(row, ui.iconButton("up", "Mover conta para cima", 15, () -> {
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
        String email = account.optString("email", "Conta Google");
        boolean active = id.equals(selected);
        ui.gap(body, 12);
        LinearLayout card = ui.boxed(16);
        ui.add(body, card, MATCH, WRAP);
        ui.add(card, ui.title(email, 15), MATCH, 35);
        String model = selectedModelLabel(account);
        ui.add(card, ui.text((active ? "Conta ativa" : "Conta conectada") + " · "
                + (model.isEmpty() ? "Catálogo por carregar" : model), 13, OrbitAssistantViewVisual.MUTED), MATCH, WRAP);
        if (!active) action(card, "Usar esta conta", () -> select(id, null));
        action(card, "Escolher modelo", () -> models(id, email));
        action(card, "Ver cotas", () -> quotas(id, email));
        action(card, "Desconectar deste Órbita", () -> ui.confirm("Desconectar conta",
                "O Órbita vai remover a sessão local de " + email + ".", "Desconectar",
                () -> request("google.disconnect", data("account_id", id), result -> refresh())));
    }

    private void startLogin() {
        request("google.login.start", data(), result -> {
            Uri url = Uri.parse(result.optString("url"));
            String attempt = result.optString("attempt");
            if (!"http".equals(url.getScheme()) || !"127.0.0.1".equals(url.getHost())
                    || url.getPort() != bridge.port() || !"/v1/orbita/google/browser".equals(url.getPath())
                    || !attempt.equals(url.getQueryParameter("state")) || attempt.isEmpty()) {
                activity.toast("O endereço de login recebido é inválido.");
                return;
            }
            try {
                activity.startActivity(new Intent(Intent.ACTION_VIEW, url).addCategory(Intent.CATEGORY_BROWSABLE));
            } catch (ActivityNotFoundException ex) {
                activity.toast("Abra o login em um navegador disponível.");
                return;
            }
            loginAttempt = attempt;
            long deadline = SystemClock.elapsedRealtime() + 1000L * result.optInt("expires_in", 600);
            if (notice != null) notice.setText("Autorize no navegador e volte ao Órbita.");
            poll(attempt, deadline);
        });
    }

    private void poll(String attempt, long deadline) {
        if (!attempt.equals(loginAttempt)) return;
        if (SystemClock.elapsedRealtime() >= deadline) {
            loginAttempt = "";
            if (notice != null) notice.setText("O login expirou. Inicie outra tentativa.");
            return;
        }
        handler.postDelayed(() -> {
            if (!attempt.equals(loginAttempt)) return;
            controller.request("google.login.poll", data("attempt", attempt), new OrbitAssistantView.Result() {
                @Override public void success(JSONObject result) {
                    if (!attempt.equals(loginAttempt)) return;
                    String state = result.optString("status");
                    if (state.equals("connected")) {
                        loginAttempt = "";
                        activity.toast("Conta Google conectada. Escolha um modelo.");
                        if (body != null && body.isAttachedToWindow()) refresh();
                    } else if (state.equals("failed")) {
                        loginAttempt = "";
                        if (notice != null) notice.setText(result.optString("error", "O login falhou."));
                    } else {
                        poll(attempt, deadline);
                    }
                }
                @Override public void failure(String message) {
                    if (!attempt.equals(loginAttempt)) return;
                    if (notice != null) notice.setText(message);
                    poll(attempt, deadline);
                }
            });
        }, 1700);
    }

    private void models(String id, String email) {
        if (notice != null) notice.setText("Buscando modelos desta conta…");
        request("google.models", data("account_id", id), result -> {
            if (notice != null) notice.setText("Escolha um modelo para " + email + ".");
            LinearLayout list = ui.column();
            ScrollView scroll = ui.scroll();
            scroll.addView(list);
            OrbitAssistantSheet sheet = new OrbitAssistantSheet.Builder(ui).setTitle("Modelo do agente")
                    .setView(scroll).setPositiveButton("Fechar", null).show();
            renderModelOptions(list, result, model -> {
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
            activity.toast(option == null ? "Conta ativa atualizada." : "Modelo salvo para as próximas execuções.");
        });
    }

    void quickModels(Consumer<String> changed) {
        LinearLayout content = ui.column();
        ScrollView scroll = ui.scroll();
        scroll.addView(content);
        TextView status = ui.text("Carregando conta Google…", 13, OrbitAssistantViewVisual.MUTED);
        ui.add(content, status, MATCH, WRAP);
        OrbitAssistantSheet sheet = new OrbitAssistantSheet.Builder(ui).setTitle("Trocar modelo")
                .setView(scroll).setPositiveButton("Fechar", null).show();
        screens.request("google.status", data(), result -> {
            if (!sheet.isShowing()) return;
            JSONObject account = activeAccount(result);
            if (account == null) {
                status.setText("Conecte uma conta Google para escolher um modelo.");
                action(content, "Abrir contas Google", () -> {
                    sheet.dismiss();
                    controller.navigate("accounts");
                });
                return;
            }
            String id = account.optString("id");
            status.setText(account.optString("email", "Conta Google"));
            LinearLayout modelList = ui.column();
            ui.add(content, modelList, MATCH, WRAP);
            ui.gap(content, 16);
            ui.add(content, ui.title("Cotas da conta", 15), MATCH, WRAP);
            LinearLayout quotaList = ui.column();
            ui.add(content, quotaList, MATCH, WRAP);
            TextView quotaStatus = ui.text("Consultando cotas…", 12, OrbitAssistantViewVisual.MUTED);
            ui.add(quotaList, quotaStatus, MATCH, WRAP);
            TextView loading = ui.text("Atualizando modelos e níveis disponíveis…", 12, OrbitAssistantViewVisual.MUTED);
            ui.add(modelList, loading, MATCH, WRAP);
            screens.request("google.models", data("account_id", id), catalog -> {
                if (sheet.isShowing()) renderQuickModels(sheet, modelList, status, id, catalog, changed);
            }, error -> {
                if (!sheet.isShowing()) return;
                JSONArray cached = account.optJSONArray("models");
                if (cached != null && cached.length() > 0) {
                    status.setText("Exibindo o catálogo salvo.");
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
        renderModelOptions(list, catalog, model -> {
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

    private void renderModelOptions(LinearLayout list, JSONObject catalog, Consumer<JSONObject> select) {
        list.removeAllViews();
        JSONArray models = catalog.optJSONArray("models");
        if (models == null || models.length() == 0) {
            ui.add(list, ui.text("A conta ainda está sem modelos.", 12, OrbitAssistantViewVisual.MUTED), MATCH, WRAP);
            return;
        }
        String selected = catalog.optString("model");
        String selectedLevel = selectedLevel(catalog);
        LinkedHashMap<String, ArrayList<JSONObject>> families = new LinkedHashMap<>();
        for (int i = 0; i < models.length(); i++) {
            JSONObject model = models.optJSONObject(i);
            if (model == null) continue;
            JSONObject thinking = model.optJSONObject("thinking");
            String key = thinking == null ? "model:" + model.optString("id") : "family:" + thinking.optString("family");
            families.computeIfAbsent(key, ignored -> new ArrayList<>()).add(model);
        }
        for (ArrayList<JSONObject> family : families.values()) {
            JSONObject model = family.get(0);
            JSONObject thinking = model.optJSONObject("thinking");
            JSONArray explicit = model.optJSONArray("thinking_levels");
            if (explicit != null && explicit.length() > 0) {
                ArrayList<JSONObject> options = new ArrayList<>();
                options.add(data("id", model.optString("id"), "request_level", "", "thinking", data("level", "")));
                for (int i = 0; i < explicit.length(); i++) {
                    String level = explicit.optString(i);
                    if (!level.isEmpty()) options.add(data("id", model.optString("id"), "request_level", level,
                            "thinking", data("level", level)));
                }
                thinkingCard(list, options, displayName(model), selected, selectedLevel, select);
            } else if (family.size() == 1) {
                String caption = thinking == null && model.optBoolean("supports_thinking")
                        ? "Raciocínio definido pelo catálogo" : "";
                boolean active = selected.equals(model.optString("id"));
                ui.gap(list, 7);
                ui.add(list, ui.tile("ai", modelLabel(model), caption, active ? "✓" : "",
                        OrbitAssistantViewVisual.TEXT, () -> select.accept(model)), MATCH, WRAP);
            } else {
                family.sort(Comparator.comparingInt(variant -> variant.optJSONObject("thinking").optInt("order")));
                thinkingCard(list, family, thinking.optString("family_name", displayName(model)), selected, selectedLevel, select);
            }
        }
    }

    private void thinkingCard(LinearLayout list, ArrayList<JSONObject> variants, String name, String selected,
                              String selectedLevel, Consumer<JSONObject> select) {
        ui.gap(list, 9);
        LinearLayout card = ui.boxed(12);
        card.setBackground(ui.background(SURFACE, 10, BORDER));
        ui.add(list, card, MATCH, WRAP);
        ui.add(card, ui.title(name, 15), MATCH, WRAP);
        ui.add(card, ui.text("Raciocínio", 12, OrbitAssistantViewVisual.MUTED), MATCH, WRAP);
        for (int start = 0; start < variants.size(); start += 4) {
            ui.gap(card, 6);
            LinearLayout row = ui.row();
            for (int i = start; i < Math.min(start + 4, variants.size()); i++) {
                JSONObject variant = variants.get(i);
                String level = thinkingLabel(variant.optJSONObject("thinking"));
                boolean active = selected.equals(variant.optString("id"))
                        && (!variant.has("request_level") || selectedLevel.equals(variant.optString("request_level")));
                if (i > start) ui.gap(row, 4);
                TextView chip = ui.title(level, 13);
                chip.setGravity(android.view.Gravity.CENTER);
                chip.setMinHeight(ui.dp(42));
                ui.padding(chip, 3, 8);
                chip.setSingleLine();
                chip.setSelected(active);
                chip.setContentDescription(name + " · " + level + (active ? " · Selecionado" : ""));
                chip.setTextColor(active ? BG : TEXT);
                ui.clickable(chip, active ? TEXT : ITEM, 8, active ? 0 : BORDER,
                        () -> select.accept(variant));
                ui.flex(row, chip);
            }
            ui.add(card, row, MATCH, WRAP);
        }
    }

    private static String thinkingLabel(JSONObject thinking) {
        switch (thinking.optString("level")) {
            case "": return "Padrão";
            case "minimal": return "Mínimo";
            case "low": return "Baixo";
            case "medium": return "Médio";
            case "high": return "Alto";
            case "xhigh": return "Extra";
            default: return thinking.optString("label", thinking.optString("level"));
        }
    }

    private static String displayName(JSONObject model) {
        String id = model.optString("id");
        String name = model.optString("name", id);
        return id.equals(name) && id.equals("gemini-4-hydrogen-sonar") ? "Gemini 4 Hydrogen Sonar" : name;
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
        if (notice != null) notice.setText("Consultando cotas da conta…");
        request("google.quotas", data("account_id", id), result -> {
            if (notice != null) notice.setText("Cotas atualizadas.");
            LinearLayout list = ui.column();
            quotaBars(list, result);
            ScrollView scroll = ui.scroll();
            scroll.addView(list);
            new OrbitAssistantSheet.Builder(ui).setTitle("Cotas · " + email)
                    .setView(scroll).setPositiveButton("Fechar", null).show();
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
            ui.add(card, ui.title(group.optString("name", "Cotas"), 13), MATCH, WRAP);
            for (int j = 0; j < buckets.length(); j++) {
                JSONObject bucket = buckets.optJSONObject(j);
                if (bucket == null) continue;
                ui.gap(card, 9);
                LinearLayout row = ui.row();
                String label = bucket.optString("name", "Cota");
                String window = bucket.optString("window");
                if (!window.isEmpty()) label += " · " + window;
                ui.flex(row, ui.text(label, 12, OrbitAssistantViewVisual.TEXT));
                double percent = bucket.optDouble("remaining_percent", Double.NaN);
                boolean measured = !bucket.optBoolean("disabled") && Double.isFinite(percent);
                String value = measured ? String.format(new Locale("pt", "BR"), "%.0f%%", percent)
                        : bucket.optBoolean("disabled") || bucket.isNull("remaining_amount")
                        ? "Indisponível" : bucket.optString("remaining_amount");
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
                    bar.setContentDescription(label + " · " + value + " restante");
                    ui.add(card, bar, MATCH, 9);
                }
                String reset = formatDate(bucket.opt("reset_at"));
                if (!reset.isEmpty()) {
                    ui.add(card, ui.text("Renova em " + reset, 10, OrbitAssistantViewVisual.MUTED), MATCH, WRAP);
                }
            }
        }
        if (list.getChildCount() == 0) {
            ui.add(list, ui.text("A conta está sem janelas de cota.", 12, OrbitAssistantViewVisual.MUTED), MATCH, WRAP);
        }
    }

    private static String formatDate(Object value) {
        try {
            Instant instant = value instanceof Number ? Instant.ofEpochSecond(((Number) value).longValue())
                    : Instant.parse(String.valueOf(value));
            return DateTimeFormatter.ofPattern("dd/MM 'às' HH:mm", new Locale("pt", "BR"))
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
