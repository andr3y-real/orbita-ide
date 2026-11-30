package com.orbita.ide;

import android.graphics.Color;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.text.method.PasswordTransformationMethod;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Locale;
import java.util.function.Consumer;

import static com.orbita.ide.OrbitAssistantViewVisual.*;

final class OrbitProviderEditor {
    interface Requester {
        void request(String action, JSONObject payload, Consumer<JSONObject> ok, Consumer<String> fail);
    }

    private final OrbitAssistantViewVisual ui;
    private final Requester requester;
    private final JSONObject existing;
    private final Consumer<JSONObject> onSaved;
    private final Consumer<String> onDeleted;
    private final Consumer<String> onToast;
    private final boolean onboarding;

    private OrbitAssistantSheet sheet;
    private EditText nameInput;
    private EditText urlInput;
    private EditText keyInput;
    private EditText contextLimitInput;
    private EditText headersInput;
    private LinearLayout headersBox;
    private LinearLayout statusBox;
    private JSONArray testedModels;
    private boolean keyVisible = false;
    private boolean saving;

    private OrbitProviderEditor(OrbitAssistantViewVisual ui, Requester requester, JSONObject existing,
                                Consumer<JSONObject> onSaved, Consumer<String> onDeleted, Consumer<String> onToast,
                                boolean onboarding) {
        this.ui = ui;
        this.requester = requester;
        this.existing = existing;
        this.onSaved = onSaved;
        this.onDeleted = onDeleted;
        this.onToast = onToast;
        this.onboarding = onboarding;
    }

    static void show(OrbitAssistantViewVisual ui, Requester requester, JSONObject existing,
                     Consumer<JSONObject> onSaved, Consumer<String> onDeleted, Consumer<String> onToast) {
        new OrbitProviderEditor(ui, requester, existing, onSaved, onDeleted, onToast, false).open();
    }

    static void showInOnboarding(OrbitAssistantViewVisual ui, Requester requester, JSONObject existing,
                                 Consumer<JSONObject> onSaved, Consumer<String> onDeleted, Consumer<String> onToast) {
        new OrbitProviderEditor(ui, requester, existing, onSaved, onDeleted, onToast, true).open();
    }

    private void open() {
        boolean editing = existing != null && !existing.optString("id").isEmpty();
        LinearLayout root = ui.column();
        ScrollView scroll = ui.scroll();
        scroll.addView(root);

        ui.add(root, ui.pill("Importar do models.dev", "cloud", false, this::openModelsDevPicker), MATCH, 38);
        ui.gap(root, 12);

        ui.add(root, ui.text("Nome do provedor", 12, MUTED), MATCH, WRAP);
        ui.gap(root, 4);
        nameInput = ui.field("Ex: OpenRouter, Groq, Meu Proxy", editing ? existing.optString("name") : "", false);
        ui.add(root, nameInput, MATCH, WRAP);
        ui.gap(root, 12);

        ui.add(root, ui.text("Base URL (OpenAI-compatible)", 12, MUTED), MATCH, WRAP);
        ui.gap(root, 4);
        urlInput = ui.field("https://.../v1", editing ? existing.optString("base_url") : "", false);
        urlInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        ui.add(root, urlInput, MATCH, WRAP);
        ui.gap(root, 12);

        ui.add(root, ui.text(editing ? "API Key (deixe vazio para manter a atual)" : "API Key", 12, MUTED), MATCH, WRAP);
        ui.gap(root, 4);
        LinearLayout keyRow = ui.row();
        keyRow.setBackground(ui.background(ITEM, 12, BORDER));
        keyRow.setPadding(ui.dp(10), ui.dp(2), ui.dp(6), ui.dp(2));
        keyInput = ui.field(editing ? existing.optString("api_key_masked", "sk-••••") : "sk-...", "", true);
        keyInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        keyInput.setTransformationMethod(PasswordTransformationMethod.getInstance());
        keyInput.setSaveEnabled(false);
        keyInput.setBackgroundColor(0);
        keyInput.setPadding(0, ui.dp(8), 0, ui.dp(8));
        ui.flex(keyRow, keyInput);
        ImageView eyeBtn = ui.iconButton("eye", "Mostrar ou ocultar chave", 16, () -> {
            keyVisible = !keyVisible;
            keyInput.setTransformationMethod(keyVisible ? null : PasswordTransformationMethod.getInstance());
            keyInput.setSelection(keyInput.getText().length());
        });
        ui.add(keyRow, eyeBtn, 36, 36);
        ui.add(root, keyRow, MATCH, WRAP);
        ui.gap(root, 12);

        ui.add(root, ui.text("Janela de contexto padrão (opcional)", 12, MUTED), MATCH, WRAP);
        ui.gap(root, 4);
        long existingCtx = editing ? existing.optLong("context_length", 0) : 0;
        contextLimitInput = ui.field("Automático (ex: 256k, 1M, 200000)", existingCtx > 0 ? Long.toString(existingCtx) : "", false);
        ui.add(root, contextLimitInput, MATCH, WRAP);
        ui.gap(root, 10);

        TextView toggleHeaders = ui.text("Headers opcionais (JSON) ⌄", 12, ACCENT);
        ui.padding(toggleHeaders, 2, 6);
        ui.clickable(toggleHeaders, BG, 6, 0, () -> {
            boolean show = headersBox.getVisibility() != View.VISIBLE;
            headersBox.setVisibility(show ? View.VISIBLE : View.GONE);
            if (show) ui.popIn(headersBox, 0);
        });
        ui.add(root, toggleHeaders, WRAP, WRAP);

        headersBox = ui.column();
        String initialHeaders = "";
        if (editing && existing.optJSONObject("headers") != null && existing.optJSONObject("headers").length() > 0) {
            initialHeaders = existing.optJSONObject("headers").toString();
            headersBox.setVisibility(View.VISIBLE);
        } else {
            headersBox.setVisibility(View.GONE);
        }
        headersInput = ui.field("{\"HTTP-Referer\": \"https://orbita.local\"}", initialHeaders, false);
        ui.add(headersBox, headersInput, MATCH, WRAP);
        ui.add(root, headersBox, MATCH, WRAP);
        ui.gap(root, 12);

        statusBox = ui.column();
        statusBox.setVisibility(View.GONE);
        ui.add(root, statusBox, MATCH, WRAP);
        ui.gap(root, 8);

        LinearLayout actions = ui.row();
        ui.flex(actions, ui.pill("Testar e buscar modelos", "refresh", false, this::testConnection));
        if (editing) {
            ui.gap(actions, 8);
            ui.add(actions, ui.pill("Excluir", "trash", false, this::confirmDelete), WRAP, 38);
        }
        ui.add(root, actions, MATCH, WRAP);
        ui.gap(root, 10);
        ui.add(root, ui.pill("Salvar provedor", "check", true, this::save), MATCH, 42);

        sheet = new OrbitAssistantSheet.Builder(ui)
                .setOnboardingStyle(onboarding)
                .setTitle(editing ? "Editar provedor" : "Adicionar provedor")
                .setView(scroll)
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private JSONObject buildPayload(boolean requireKey) {
        String name = nameInput.getText().toString().trim();
        String baseUrl = urlInput.getText().toString().trim();
        String apiKey = keyInput.getText().toString().trim();
        String rawContextLimit = contextLimitInput.getText().toString().trim();
        String rawHeaders = headersInput.getText().toString().trim();

        if (name.isEmpty()) {
            showStatus("Informe o nome do provedor.", true);
            return null;
        }
        if (baseUrl.isEmpty()) {
            showStatus("Informe a Base URL do provedor.", true);
            return null;
        }
        boolean editing = existing != null && !existing.optString("id").isEmpty();
        if (requireKey && !editing && apiKey.isEmpty()) {
            showStatus("Informe a API Key do provedor.", true);
            return null;
        }
        JSONObject headers = null;
        if (!rawHeaders.isEmpty()) {
            try {
                headers = new JSONObject(rawHeaders);
            } catch (JSONException e) {
                showStatus("Headers opcionais devem ser um JSON válido.", true);
                return null;
            }
        }
        JSONObject payload = new JSONObject();
        try {
            if (editing) {
                payload.put("id", existing.optString("id"));
                payload.put("provider_id", existing.optString("id"));
            }
            payload.put("name", name);
            payload.put("base_url", baseUrl);
            if (!apiKey.isEmpty()) payload.put("api_key", apiKey);
            payload.put("context_length", rawContextLimit);
            if (headers != null) payload.put("headers", headers);
            if (testedModels != null) payload.put("models", testedModels);
        } catch (JSONException ignored) { }
        return payload;
    }

    private void showLoading(String msg) {
        statusBox.setVisibility(View.VISIBLE);
        statusBox.removeAllViews();
        LinearLayout row = ui.row();
        row.setBackground(ui.background(ITEM, 10, BORDER));
        row.setGravity(Gravity.CENTER_VERTICAL);
        ui.padding(row, 12, 10);
        ui.add(row, new OrbitDotsView(ui.activity), WRAP, WRAP);
        ui.gap(row, 10);
        ShimmerLabel label = new ShimmerLabel(ui.activity);
        label.setText(msg);
        ui.add(row, label, WRAP, WRAP);
        ui.add(statusBox, row, MATCH, WRAP);
        ui.popIn(row, 0);
    }

    private void showStatus(String msg, boolean error) {
        statusBox.setVisibility(View.VISIBLE);
        statusBox.removeAllViews();
        LinearLayout box = ui.boxed(10);
        box.setBackground(ui.background(ITEM, 10, error ? 0xff6b2d2d : BORDER));
        TextView tv = ui.text(msg, 12, error ? 0xffff9b9b : ACCENT);
        ui.add(box, tv, MATCH, WRAP);
        ui.add(statusBox, box, MATCH, WRAP);
        ui.popIn(box, 0);
    }

    private void testConnection() {
        JSONObject payload = buildPayload(true);
        if (payload == null) return;
        showLoading("Consultando /models…");
        requester.request("providers.fetch_models", payload, result -> {
            if (sheet == null || !sheet.isShowing()) return;
            testedModels = result.optJSONArray("models");
            int count = result.optInt("count", testedModels == null ? 0 : testedModels.length());
            showStatus("Conexão OK · " + count + (count == 1 ? " modelo encontrado." : " modelos encontrados."), false);
        }, error -> {
            if (sheet == null || !sheet.isShowing()) return;
            showStatus(error, true);
        });
    }

    private void save() {
        if (saving) return;
        JSONObject payload = buildPayload(true);
        if (payload == null) return;
        saving = true;
        showLoading("Salvando provedor…");
        requester.request("providers.save", payload, result -> {
            if (sheet == null || !sheet.isShowing()) return;
            JSONObject saved = result.optJSONObject("provider");
            if (saved != null && testedModels == null && saved.optInt("model_count", 0) == 0) {
                JSONObject fetchPayload = new JSONObject();
                try { fetchPayload.put("provider_id", saved.optString("id")); } catch (JSONException ignored) { }
                requester.request("providers.fetch_models", fetchPayload, fetched -> {
                    JSONObject updated = fetched.optJSONObject("provider");
                    sheet.dismiss();
                    onSaved.accept(updated != null ? updated : saved);
                }, err -> {
                    sheet.dismiss();
                    onSaved.accept(saved);
                });
            } else {
                sheet.dismiss();
                onSaved.accept(saved);
            }
        }, error -> {
            saving = false;
            if (sheet == null || !sheet.isShowing()) return;
            showStatus(error, true);
        });
    }

    private void confirmDelete() {
        if (existing == null) return;
        String id = existing.optString("id");
        String name = existing.optString("name", "este provedor");
        new OrbitAssistantSheet.Builder(ui)
                .setOnboardingStyle(onboarding)
                .setTitle("Excluir provedor")
                .setMessage("Remover \"" + name + "\" e seus modelos salvos?")
                .setNegativeButton("Cancelar", null)
                .setPositiveButton("Excluir", (d, w) -> {
                    JSONObject payload = new JSONObject();
                    try { payload.put("id", id); } catch (JSONException ignored) { }
                    requester.request("providers.delete", payload, res -> {
                        if (sheet != null && sheet.isShowing()) sheet.dismiss();
                        onDeleted.accept(id);
                    }, onToast);
                })
                .show();
    }

    private void openModelsDevPicker() {
        LinearLayout root = ui.column();

        LinearLayout searchRow = ui.row();
        searchRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout searchBox = ui.row();
        searchBox.setBackground(ui.background(ITEM, 12, BORDER));
        searchBox.setPadding(ui.dp(10), ui.dp(2), ui.dp(6), ui.dp(2));
        ui.add(searchBox, ui.icon("search", 16, MUTED), 22, 22);
        ui.gap(searchBox, 8);
        EditText searchInput = ui.field("Buscar provedor (OpenRouter, Groq, DeepSeek…)", "", false);
        searchInput.setBackgroundColor(Color.TRANSPARENT);
        searchInput.setPadding(0, ui.dp(8), 0, ui.dp(8));
        ui.flex(searchBox, searchInput);
        ui.flex(searchRow, searchBox);
        ui.gap(searchRow, 6);

        LinearLayout list = ui.column();
        TextView statusTv = ui.text("Carregando catálogo models.dev…", 11, MUTED);

        final OrbitAssistantSheet[] pickerRef = new OrbitAssistantSheet[1];
        final JSONArray[] allProviders = new JSONArray[]{new JSONArray()};

        Runnable renderList = () -> {
            list.removeAllViews();
            String q = searchInput.getText() == null ? "" : searchInput.getText().toString().trim().toLowerCase(Locale.ROOT);
            JSONArray arr = allProviders[0];
            int shown = 0;
            for (int i = 0; arr != null && i < arr.length(); i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item == null) continue;
                String pid = item.optString("id");
                String pname = item.optString("name", pid);
                String api = item.optString("api");
                int count = item.optInt("model_count", 0);
                if (!q.isEmpty()
                        && !pid.toLowerCase(Locale.ROOT).contains(q)
                        && !pname.toLowerCase(Locale.ROOT).contains(q)
                        && !api.toLowerCase(Locale.ROOT).contains(q)) {
                    continue;
                }
                LinearLayout row = ui.row();
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setBackground(ui.ripple(ITEM, 12, BORDER));
                ui.padding(row, 12, 10);
                ui.clickable(row, ITEM, 12, BORDER, () -> {
                    nameInput.setText(pname);
                    urlInput.setText(api);
                    testedModels = null;
                    if (pickerRef[0] != null && pickerRef[0].isShowing()) pickerRef[0].dismiss();
                    keyInput.requestFocus();
                    showStatus("Preenchido via models.dev (" + count + " modelos). Cole sua API Key.", false);
                });

                LinearLayout info = ui.column();
                LinearLayout titleRow = ui.row();
                titleRow.setGravity(Gravity.CENTER_VERTICAL);
                TextView titleTv = ui.title(pname, 14);
                titleTv.setSingleLine(true);
                ui.flex(titleRow, titleTv);
                if (count > 0) {
                    ui.gap(titleRow, 6);
                    TextView badge = ui.text(count + " modelos", 10, MUTED);
                    badge.setBackground(ui.background(SURFACE, 6, BORDER));
                    ui.padding(badge, 6, 2);
                    ui.add(titleRow, badge, WRAP, WRAP);
                }
                ui.add(info, titleRow, MATCH, WRAP);
                ui.add(info, ui.text(api, 11, MUTED), MATCH, WRAP);
                ui.flex(row, info);

                ui.add(list, row, MATCH, WRAP);
                ui.gap(list, 6);
                if (shown < 10) ui.popIn(row, shown * 14);
                shown++;
                if (shown >= 80) break;
            }
            if (shown == 0) {
                LinearLayout empty = ui.boxed(14);
                ui.add(empty, ui.text("Nenhum provedor encontrado no catálogo.", 12, MUTED), MATCH, WRAP);
                ui.add(list, empty, MATCH, WRAP);
            }
        };

        Runnable loadProviders = () -> {
            statusTv.setText("Consultando catálogo models.dev…");
            JSONObject req = new JSONObject();
            try {
                req.put("only_with_api", true);
                req.put("limit", 350);
            } catch (JSONException ignored) { }
            requester.request("models_dev.providers", req, res -> {
                if (pickerRef[0] == null || !pickerRef[0].isShowing()) return;
                allProviders[0] = res.optJSONArray("providers");
                JSONObject st = res.optJSONObject("status");
                int totalModels = st == null ? 0 : st.optInt("model_count", 0);
                int totalProviders = allProviders[0] == null ? 0 : allProviders[0].length();
                if (totalProviders > 0) {
                    statusTv.setText(totalProviders + " provedores · " + totalModels + " modelos no models.dev");
                } else {
                    String err = st == null ? "" : st.optString("last_error", "");
                    statusTv.setText(err.isEmpty() ? "Catálogo vazio. Toque em atualizar." : err);
                }
                renderList.run();
            }, err -> {
                if (pickerRef[0] == null || !pickerRef[0].isShowing()) return;
                statusTv.setText(err);
            });
        };

        ui.add(searchRow, ui.iconButton("refresh", "Sincronizar models.dev", 16, () -> {
            statusTv.setText("Sincronizando models.dev/api.json…");
            JSONObject syncReq = new JSONObject();
            try { syncReq.put("force", true); } catch (JSONException ignored) { }
            requester.request("models_dev.sync", syncReq, res -> loadProviders.run(), err -> {
                if (pickerRef[0] != null && pickerRef[0].isShowing()) statusTv.setText(err);
            });
        }), 36, 36);
        ui.add(root, searchRow, MATCH, WRAP);
        ui.gap(root, 6);
        ui.add(root, statusTv, MATCH, WRAP);
        ui.gap(root, 8);

        int screenHeight = ui.activity.getResources().getDisplayMetrics().heightPixels;
        int listHeight = Math.min(ui.dp(400), Math.max(ui.dp(220), Math.round(screenHeight * 0.44f)));
        ScrollView scroll = ui.scroll();
        scroll.addView(list);
        root.addView(scroll, new LinearLayout.LayoutParams(MATCH, listHeight));

        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override public void afterTextChanged(Editable s) { renderList.run(); }
        });

        pickerRef[0] = new OrbitAssistantSheet.Builder(ui)
                .setOnboardingStyle(onboarding)
                .setTitle("Provedores (models.dev)")
                .setView(root)
                .setNegativeButton("Fechar", null)
                .show();

        loadProviders.run();
    }
}
