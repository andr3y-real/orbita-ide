package com.orbita.ide;

import static com.orbita.ide.OrbitStrings.localized;

import android.content.res.ColorStateList;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import static com.orbita.ide.OrbitAssistantViewVisual.*;

final class OrbitModelPicker {
    interface Requester {
        void request(String action, JSONObject payload, Consumer<JSONObject> ok, Consumer<String> fail);
    }

    private final OrbitAssistantViewVisual ui;
    private final Requester requester;
    private final Runnable openGoogleAccounts;
    private final BiConsumer<String, String> onSelectionsChanged;
    private final Consumer<String> onToast;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private OrbitAssistantSheet sheet;
    private LinearLayout scopeBar;
    private LinearLayout providerStrip;
    private HorizontalScrollView providerScroll;
    private LinearLayout searchContainer;
    private EditText searchInput;
    private View clearSearch;
    private LinearLayout filterBar;
    private LinearLayout list;
    private ScrollView scroll;

    private String activeScope;
    private String selectedProviderId = "google";
    private String searchQuery = "";
    private String filterMode = "all"; // all | free | fav
    private JSONObject catalogData;
    private Runnable pendingFilter;

    private OrbitModelPicker(OrbitAssistantViewVisual ui, Requester requester, String initialScope,
                             Runnable openGoogleAccounts, BiConsumer<String, String> onSelectionsChanged,
                             Consumer<String> onToast) {
        this.ui = ui;
        this.requester = requester;
        this.activeScope = "dev".equals(initialScope) ? "dev" : "chat";
        this.openGoogleAccounts = openGoogleAccounts;
        this.onSelectionsChanged = onSelectionsChanged;
        this.onToast = onToast;
    }

    static void show(OrbitAssistantViewVisual ui, Requester requester, String initialScope,
                     Runnable openGoogleAccounts, BiConsumer<String, String> onSelectionsChanged,
                     Consumer<String> onToast) {
        new OrbitModelPicker(ui, requester, initialScope, openGoogleAccounts, onSelectionsChanged, onToast).open();
    }

    static String formatSelectionLabel(JSONObject catalog, String scope) {
        if (catalog == null) return "";
        JSONObject selections = catalog.optJSONObject("selections");
        JSONObject sel = selections == null ? null : selections.optJSONObject(scope);
        if (sel == null) return "";
        String pid = sel.optString("provider_id", "google");
        String model = sel.optString("model", "");
        if (model.isEmpty()) return "";
        if ("google".equals(pid)) {
            String level = sel.isNull("thinking_level") ? "" : sel.optString("thinking_level", "");
            String shortModel = model;
            JSONObject google = catalog.optJSONObject("google");
            if (google != null) {
                JSONArray accounts = google.optJSONArray("accounts");
                String accId = sel.optString("account_id", google.optString("active_account"));
                for (int i = 0; accounts != null && i < accounts.length(); i++) {
                    JSONObject acc = accounts.optJSONObject(i);
                    if (acc != null && accId.equals(acc.optString("id"))) {
                        JSONArray models = acc.optJSONArray("models");
                        for (int j = 0; models != null && j < models.length(); j++) {
                            JSONObject m = models.optJSONObject(j);
                            if (m != null && model.equals(m.optString("id"))) {
                                JSONObject th = m.optJSONObject("thinking");
                                if (th != null) {
                                    String fam = th.optString("family_name", m.optString("name", model));
                                    String thLvl = th.optString("level");
                                    shortModel = fam + " · " + thinkingLabel(thLvl);
                                } else {
                                    shortModel = m.optString("name", model);
                                }
                                break;
                            }
                        }
                        break;
                    }
                }
            }
            if (!level.isEmpty()) {
                return shortModel + localized(R.string.reasoning_3) + thinkingLabel(level).toLowerCase(Locale.ROOT);
            }
            return shortModel;
        }
        String pname = sel.optString("provider_name", "");
        if (pname.isEmpty()) {
            JSONArray providers = catalog.optJSONArray("providers");
            for (int i = 0; providers != null && i < providers.length(); i++) {
                JSONObject p = providers.optJSONObject(i);
                if (p != null && pid.equals(p.optString("id"))) {
                    pname = p.optString("name", "");
                    break;
                }
            }
        }
        String shortId = model.contains("/") ? model.substring(model.lastIndexOf('/') + 1) : model;
        return pname.isEmpty() ? shortId : pname + " · " + shortId;
    }

    private void open() {
        LinearLayout root = ui.column();

        scopeBar = ui.row();
        scopeBar.setGravity(Gravity.CENTER_VERTICAL);
        ui.add(root, scopeBar, MATCH, WRAP);
        ui.gap(root, 10);

        providerStrip = ui.row();
        providerScroll = new HorizontalScrollView(ui.activity);
        providerScroll.setHorizontalScrollBarEnabled(false);
        providerScroll.addView(providerStrip);
        ui.add(root, providerScroll, MATCH, WRAP);
        ui.gap(root, 10);

        searchContainer = ui.column();
        LinearLayout searchBox = ui.row();
        searchBox.setBackground(ui.background(ITEM, 12, BORDER));
        searchBox.setPadding(ui.dp(10), ui.dp(2), ui.dp(6), ui.dp(2));
        ui.add(searchBox, ui.icon("search", 16, MUTED), 22, 22);
        ui.gap(searchBox, 8);

        searchInput = ui.field(localized(R.string.search_model), "", false);
        searchInput.setBackgroundColor(Color.TRANSPARENT);
        searchInput.setPadding(0, ui.dp(8), 0, ui.dp(8));
        ui.flex(searchBox, searchInput);

        clearSearch = ui.iconButton("close", localized(R.string.clear_search_2), 15, () -> {
            searchInput.setText("");
            searchInput.requestFocus();
        });
        clearSearch.setVisibility(View.GONE);
        ui.add(searchBox, clearSearch, 36, 36);
        ui.add(searchContainer, searchBox, MATCH, WRAP);
        ui.gap(searchContainer, 8);

        filterBar = ui.row();
        ui.add(searchContainer, filterBar, MATCH, WRAP);
        searchContainer.setVisibility(View.GONE);
        ui.add(root, searchContainer, MATCH, WRAP);

        int screenHeight = ui.activity.getResources().getDisplayMetrics().heightPixels;
        int listHeight = Math.min(ui.dp(440), Math.max(ui.dp(250), Math.round(screenHeight * 0.48f)));

        list = ui.column();
        scroll = ui.scroll();
        scroll.addView(list);
        LinearLayout.LayoutParams scrollParams = new LinearLayout.LayoutParams(MATCH, listHeight);
        scrollParams.topMargin = ui.dp(8);
        root.addView(scroll, scrollParams);

        sheet = new OrbitAssistantSheet.Builder(ui)
                .setTitle(localized(R.string.provider_and_model))
                .setView(root)
                .setPositiveButton(localized(R.string.close), null)
                .show();

        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override public void afterTextChanged(Editable s) {
                String next = s == null ? "" : s.toString().trim();
                if (next.isEmpty() && clearSearch.getVisibility() == View.VISIBLE) {
                    clearSearch.setVisibility(View.GONE);
                } else if (!next.isEmpty() && clearSearch.getVisibility() != View.VISIBLE) {
                    clearSearch.setVisibility(View.VISIBLE);
                    ui.popIn(clearSearch, 0);
                }
                if (next.equals(searchQuery)) return;
                searchQuery = next;
                if (pendingFilter != null) handler.removeCallbacks(pendingFilter);
                pendingFilter = () -> renderModels();
                handler.postDelayed(pendingFilter, next.isEmpty() ? 0 : 120);
            }
        });

        renderScopeBar();
        loadCatalog(true);
    }

    private void renderScopeBar() {
        ui.expand(scopeBar);
        scopeBar.removeAllViews();
        ui.add(scopeBar, ui.pill(localized(R.string.chat_model), "chat", "chat".equals(activeScope), () -> switchScope("chat")), WRAP, 34);
        ui.gap(scopeBar, 8);
        ui.add(scopeBar, ui.pill(localized(R.string.dev_model), "code", "dev".equals(activeScope), () -> switchScope("dev")), WRAP, 34);
    }

    private void switchScope(String scope) {
        if (scope.equals(activeScope)) return;
        activeScope = scope;
        syncSelectedProviderToScope();
        renderScopeBar();
        renderProviderStrip();
        renderModels();
    }

    private void syncSelectedProviderToScope() {
        if (catalogData == null) return;
        JSONObject selections = catalogData.optJSONObject("selections");
        JSONObject sel = selections == null ? null : selections.optJSONObject(activeScope);
        if (sel != null && !sel.optString("provider_id").isEmpty()) {
            selectedProviderId = sel.optString("provider_id");
        } else {
            selectedProviderId = "google";
        }
    }

    private void showLoading(String message) {
        list.removeAllViews();
        LinearLayout box = ui.row();
        box.setGravity(Gravity.CENTER);
        ui.padding(box, 12, 28);
        ui.add(box, new OrbitDotsView(ui.activity), WRAP, WRAP);
        ui.gap(box, 10);
        ShimmerLabel label = new ShimmerLabel(ui.activity);
        label.setText(message);
        ui.add(box, label, WRAP, WRAP);
        ui.add(list, box, MATCH, WRAP);
        ui.reveal(box, 6, 0);
    }

    private void loadCatalog(boolean syncProvider) {
        if (sheet == null || !sheet.isShowing()) return;
        showLoading(localized(R.string.loading_providers));
        requester.request("providers.list", new JSONObject(), result -> {
            if (sheet == null || !sheet.isShowing()) return;
            catalogData = result;
            if (syncProvider) syncSelectedProviderToScope();
            renderProviderStrip();
            renderModels();
        }, error -> {
            if (sheet == null || !sheet.isShowing()) return;
            list.removeAllViews();
            LinearLayout err = ui.boxed(14);
            ui.add(err, ui.text(error, 13, MUTED), MATCH, WRAP);
            ui.add(list, err, MATCH, WRAP);
        });
    }

    private void renderProviderStrip() {
        ui.expand(providerStrip);
        providerStrip.removeAllViews();
        if (catalogData == null) return;

        boolean googleActive = "google".equals(selectedProviderId);
        ui.add(providerStrip, ui.pill("Google", "ai", googleActive, () -> selectProviderTab("google")), WRAP, 36);
        ui.gap(providerStrip, 6);

        JSONArray providers = catalogData.optJSONArray("providers");
        for (int i = 0; providers != null && i < providers.length(); i++) {
            JSONObject p = providers.optJSONObject(i);
            if (p == null) continue;
            String pid = p.optString("id");
            String name = p.optString("name");
            int count = p.optInt("model_count", 0);
            String label = count > 0 ? name + " (" + count + ")" : name;
            boolean active = pid.equals(selectedProviderId);
            ui.add(providerStrip, ui.pill(label, "cloud", active, () -> selectProviderTab(pid)), WRAP, 36);
            ui.gap(providerStrip, 6);
        }

        ui.add(providerStrip, ui.pill(localized(R.string.add_provider), "plus", false, () -> openEditor(null)), WRAP, 36);
    }

    private void selectProviderTab(String pid) {
        if (pid.equals(selectedProviderId)) return;
        selectedProviderId = pid;
        searchQuery = "";
        if (searchInput != null) searchInput.setText("");
        renderProviderStrip();
        renderModels();
    }

    private void renderFilterBar(JSONObject provider) {
        ui.expand(filterBar);
        filterBar.removeAllViews();
        ui.add(filterBar, ui.pill(localized(R.string.ui_all), "", "all".equals(filterMode), () -> {
            filterMode = "all";
            renderFilterBar(provider);
            renderExternalModels(provider);
        }), WRAP, 32);
        ui.gap(filterBar, 6);
        ui.add(filterBar, ui.pill(localized(R.string.free_free), "", "free".equals(filterMode), () -> {
            filterMode = "free";
            renderFilterBar(provider);
            renderExternalModels(provider);
        }), WRAP, 32);
        ui.gap(filterBar, 6);
        ui.add(filterBar, ui.pill(localized(R.string.ui_favorites), "star", "fav".equals(filterMode), () -> {
            filterMode = "fav";
            renderFilterBar(provider);
            renderExternalModels(provider);
        }), WRAP, 32);
        ui.gap(filterBar, 6);
        ui.add(filterBar, ui.iconButton("refresh", localized(R.string.update_templates), 16, () -> refreshExternalModels(provider)), 32, 32);
        ui.gap(filterBar, 4);
        ui.add(filterBar, ui.iconButton("edit", localized(R.string.edit_provider), 16, () -> openEditor(provider)), 32, 32);
    }

    private void renderModels() {
        if (catalogData == null) return;
        if ("google".equals(selectedProviderId)) {
            searchContainer.setVisibility(View.GONE);
            renderGoogleSection();
        } else {
            JSONObject provider = findExternalProvider(selectedProviderId);
            if (provider == null) {
                selectedProviderId = "google";
                renderProviderStrip();
                searchContainer.setVisibility(View.GONE);
                renderGoogleSection();
                return;
            }
            searchContainer.setVisibility(View.VISIBLE);
            renderFilterBar(provider);
            renderExternalModels(provider);
        }
        scroll.scrollTo(0, 0);
    }

    private JSONObject findExternalProvider(String pid) {
        JSONArray providers = catalogData == null ? null : catalogData.optJSONArray("providers");
        for (int i = 0; providers != null && i < providers.length(); i++) {
            JSONObject p = providers.optJSONObject(i);
            if (p != null && pid.equals(p.optString("id"))) return p;
        }
        return null;
    }

    private void renderGoogleSection() {
        list.removeAllViews();
        JSONObject google = catalogData.optJSONObject("google");
        JSONArray accounts = google == null ? null : google.optJSONArray("accounts");
        if (accounts == null || accounts.length() == 0) {
            LinearLayout empty = ui.boxed(16);
            empty.setGravity(Gravity.CENTER_HORIZONTAL);
            ui.add(empty, ui.text(localized(R.string.no_google_account_connected), 13, MUTED), MATCH, WRAP);
            ui.gap(empty, 10);
            ui.add(empty, ui.pill(localized(R.string.connect_google_account), "ai", true, () -> {
                sheet.dismiss();
                openGoogleAccounts.run();
            }), WRAP, 36);
            ui.add(list, empty, MATCH, WRAP);
            return;
        }

        String activeAccId = google.optString("active_account");
        JSONObject activeAcc = null;
        for (int i = 0; i < accounts.length(); i++) {
            JSONObject acc = accounts.optJSONObject(i);
            if (acc != null && activeAccId.equals(acc.optString("id"))) {
                activeAcc = acc;
                break;
            }
        }
        if (activeAcc == null) activeAcc = accounts.optJSONObject(0);
        final String accId = activeAcc.optString("id");

        LinearLayout accRow = ui.row();
        accRow.setGravity(Gravity.CENTER_VERTICAL);
        ui.flex(accRow, ui.text(activeAcc.optString("email", localized(R.string.google_account)), 12, MUTED));
        ui.add(accRow, ui.pill(localized(R.string.accounts), "settings", false, () -> {
            sheet.dismiss();
            openGoogleAccounts.run();
        }), WRAP, 32);
        ui.add(list, accRow, MATCH, WRAP);
        ui.gap(list, 8);

        JSONObject selections = catalogData.optJSONObject("selections");
        JSONObject scopeSel = selections == null ? null : selections.optJSONObject(activeScope);
        String selectedModel = (scopeSel != null && "google".equals(scopeSel.optString("provider_id")))
                ? scopeSel.optString("model") : activeAcc.optString("model");
        String selectedLevel = (scopeSel != null && "google".equals(scopeSel.optString("provider_id")))
                ? (scopeSel.isNull("thinking_level") ? "" : scopeSel.optString("thinking_level"))
                : (activeAcc.isNull("thinking_level") ? "" : activeAcc.optString("thinking_level"));

        JSONArray models = activeAcc.optJSONArray("models");
        if (models == null || models.length() == 0) {
            ui.add(list, ui.text(localized(R.string.loading_google_catalog), 12, MUTED), MATCH, WRAP);
            JSONObject req = new JSONObject();
            try { req.put("account_id", accId); } catch (JSONException ignored) { }
            requester.request("google.models", req, res -> loadCatalog(false), err -> { });
        } else {
            LinkedHashMap<String, ArrayList<JSONObject>> families = new LinkedHashMap<>();
            for (int i = 0; i < models.length(); i++) {
                JSONObject m = models.optJSONObject(i);
                if (m == null) continue;
                JSONObject thinking = m.optJSONObject("thinking");
                String key = thinking == null ? "model:" + m.optString("id") : "family:" + thinking.optString("family");
                families.computeIfAbsent(key, k -> new ArrayList<>()).add(m);
            }
            for (ArrayList<JSONObject> family : families.values()) {
                JSONObject m = family.get(0);
                JSONArray explicit = m.optJSONArray("thinking_levels");
                if (explicit != null && explicit.length() > 0) {
                    ArrayList<JSONObject> opts = new ArrayList<>();
                    opts.add(makeGoogleOpt(m.optString("id"), ""));
                    for (int i = 0; i < explicit.length(); i++) {
                        String lvl = explicit.optString(i);
                        if (!lvl.isEmpty()) opts.add(makeGoogleOpt(m.optString("id"), lvl));
                    }
                    renderGoogleThinkingCard(accId, opts, m.optString("name", m.optString("id")), selectedModel, selectedLevel);
                } else if (family.size() == 1) {
                    boolean active = selectedModel.equals(m.optString("id"));
                    ui.gap(list, 6);
                    ui.add(list, ui.tile("ai", m.optString("name", m.optString("id")), m.optString("id"),
                            active ? "✓" : "", TEXT, () -> selectModel("google", accId, m.optString("id"), null)), MATCH, WRAP);
                } else {
                    family.sort(Comparator.comparingInt(variant -> {
                        JSONObject th = variant.optJSONObject("thinking");
                        return th == null ? 0 : th.optInt("order");
                    }));
                    JSONObject thinking = family.get(0).optJSONObject("thinking");
                    String famName = thinking != null ? thinking.optString("family_name", m.optString("name")) : m.optString("name");
                    renderGoogleThinkingCard(accId, family, famName, selectedModel, selectedLevel);
                }
            }
        }

        ui.gap(list, 14);
        ui.add(list, ui.title(localized(R.string.account_quotas), 14), MATCH, WRAP);
        LinearLayout quotaBox = ui.column();
        ui.add(list, quotaBox, MATCH, WRAP);
        TextView qStatus = ui.text(localized(R.string.ui_checking_quotas), 12, MUTED);
        ui.add(quotaBox, qStatus, MATCH, WRAP);
        JSONObject qReq = new JSONObject();
        try { qReq.put("account_id", accId); } catch (JSONException ignored) { }
        requester.request("google.quotas", qReq, quotas -> {
            if (sheet == null || !sheet.isShowing() || !"google".equals(selectedProviderId)) return;
            quotaBox.removeAllViews();
            JSONArray groups = quotas.optJSONArray("groups");
            for (int i = 0; groups != null && i < groups.length(); i++) {
                JSONObject group = groups.optJSONObject(i);
                if (group == null) continue;
                JSONArray buckets = group.optJSONArray("buckets");
                if (buckets == null || buckets.length() == 0) continue;
                ui.gap(quotaBox, 8);
                LinearLayout card = ui.boxed(12);
                card.setBackground(ui.background(SURFACE, 10, BORDER));
                ui.add(quotaBox, card, MATCH, WRAP);
                ui.add(card, ui.title(group.optString("name", localized(R.string.quotas)), 13), MATCH, WRAP);
                for (int j = 0; j < buckets.length(); j++) {
                    JSONObject bucket = buckets.optJSONObject(j);
                    if (bucket == null) continue;
                    ui.gap(card, 8);
                    LinearLayout row = ui.row();
                    String label = bucket.optString("name", localized(R.string.quota));
                    String window = bucket.optString("window");
                    if (!window.isEmpty()) label += " · " + window;
                    ui.flex(row, ui.text(label, 12, TEXT));
                    double percent = bucket.optDouble("remaining_percent", Double.NaN);
                    boolean measured = !bucket.optBoolean("disabled") && Double.isFinite(percent);
                    String value = measured ? String.format(new Locale("pt", "BR"), "%.0f%%", percent)
                            : bucket.optBoolean("disabled") || bucket.isNull("remaining_amount")
                            ? localized(R.string.unavailable) : bucket.optString("remaining_amount");
                    ui.gap(row, 8);
                    ui.add(row, ui.title(value, 12), WRAP, WRAP);
                    ui.add(card, row, MATCH, WRAP);
                    if (measured) {
                        ProgressBar bar = new ProgressBar(ui.activity, null, android.R.attr.progressBarStyleHorizontal);
                        bar.setMax(1000);
                        bar.setProgress((int) Math.round(Math.max(0, Math.min(100, percent)) * 10));
                        bar.setProgressTintList(ColorStateList.valueOf(percent < 20 ? ACCENT : GREEN));
                        bar.setProgressBackgroundTintList(ColorStateList.valueOf(BORDER));
                        ui.add(card, bar, MATCH, 9);
                    }
                }
            }
            if (quotaBox.getChildCount() == 0) {
                ui.add(quotaBox, ui.text(localized(R.string.the_account_has_no_quota_windows), 12, MUTED), MATCH, WRAP);
            }
        }, qStatus::setText);
    }

    private JSONObject makeGoogleOpt(String id, String level) {
        JSONObject o = new JSONObject();
        try {
            o.put("id", id);
            o.put("request_level", level);
        } catch (JSONException ignored) { }
        return o;
    }

    private void renderGoogleThinkingCard(String accId, ArrayList<JSONObject> variants, String name,
                                          String selectedModel, String selectedLevel) {
        ui.gap(list, 8);
        LinearLayout card = ui.boxed(12);
        card.setBackground(ui.background(SURFACE, 10, BORDER));
        ui.add(list, card, MATCH, WRAP);
        ui.add(card, ui.title(name, 14), MATCH, WRAP);
        for (int start = 0; start < variants.size(); start += 4) {
            ui.gap(card, 6);
            LinearLayout row = ui.row();
            for (int i = start; i < Math.min(start + 4, variants.size()); i++) {
                JSONObject v = variants.get(i);
                boolean hasReqLevel = v.has("request_level");
                String reqLevel = hasReqLevel ? v.optString("request_level") : null;
                String lvl = hasReqLevel ? reqLevel
                        : (v.optJSONObject("thinking") != null ? v.optJSONObject("thinking").optString("level") : "");
                String label = thinkingLabel(lvl);
                boolean active = selectedModel.equals(v.optString("id"))
                        && (!hasReqLevel || selectedLevel.equals(reqLevel));
                if (i > start) ui.gap(row, 4);
                TextView chip = ui.title(label, 12);
                chip.setGravity(Gravity.CENTER);
                chip.setMinHeight(ui.dp(38));
                ui.padding(chip, 3, 6);
                chip.setSingleLine();
                chip.setTextColor(active ? BG : TEXT);
                ui.clickable(chip, active ? TEXT : ITEM, 8, active ? 0 : BORDER,
                        () -> selectModel("google", accId, v.optString("id"), reqLevel));
                ui.flex(row, chip);
            }
            ui.add(card, row, MATCH, WRAP);
        }
    }

    private void renderExternalModels(JSONObject provider) {
        list.removeAllViews();
        String pid = provider.optString("id");
        JSONArray models = provider.optJSONArray("models");
        if (models == null || models.length() == 0) {
            LinearLayout empty = ui.boxed(16);
            empty.setGravity(Gravity.CENTER_HORIZONTAL);
            ui.add(empty, ui.text(localized(R.string.no_cached_models_for) + provider.optString("name") + ".", 13, MUTED), MATCH, WRAP);
            ui.gap(empty, 10);
            ui.add(empty, ui.pill(localized(R.string.search_models_now), "refresh", true, () -> refreshExternalModels(provider)), WRAP, 36);
            ui.add(list, empty, MATCH, WRAP);
            return;
        }

        Set<String> favSet = new HashSet<>();
        JSONArray favs = catalogData.optJSONArray("favorites");
        for (int i = 0; favs != null && i < favs.length(); i++) {
            JSONObject f = favs.optJSONObject(i);
            if (f != null && pid.equals(f.optString("provider_id"))) {
                favSet.add(f.optString("model_id"));
            }
        }

        JSONObject selections = catalogData.optJSONObject("selections");
        JSONObject scopeSel = selections == null ? null : selections.optJSONObject(activeScope);
        String activeModelId = (scopeSel != null && pid.equals(scopeSel.optString("provider_id")))
                ? scopeSel.optString("model") : "";

        String q = searchQuery.toLowerCase(Locale.ROOT);
        int shown = 0;
        for (int i = 0; i < models.length(); i++) {
            JSONObject m = models.optJSONObject(i);
            if (m == null) continue;
            String id = m.optString("id");
            String name = m.optString("name", id);
            boolean isFree = m.optBoolean("is_free", false);
            boolean isFav = favSet.contains(id);

            if ("free".equals(filterMode) && !isFree) continue;
            if ("fav".equals(filterMode) && !isFav) continue;
            if (!q.isEmpty() && !id.toLowerCase(Locale.ROOT).contains(q) && !name.toLowerCase(Locale.ROOT).contains(q)) {
                continue;
            }

            boolean active = id.equals(activeModelId);
            LinearLayout row = ui.row();
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(ui.ripple(active ? SURFACE : ITEM, 12, active ? ACCENT : BORDER));
            ui.padding(row, 12, 10);
            ui.clickable(row, active ? SURFACE : ITEM, 12, active ? ACCENT : BORDER,
                    () -> selectModel(pid, null, id, null));

            LinearLayout info = ui.column();
            LinearLayout titleRow = ui.row();
            titleRow.setGravity(Gravity.CENTER_VERTICAL);
            TextView titleTv = ui.title(name, 14);
            titleTv.setSingleLine(true);
            ui.flex(titleRow, titleTv);
            long ctxLen = m.optLong("context_length", 0);
            if (ctxLen > 0) {
                ui.gap(titleRow, 6);
                TextView ctxBadge = ui.text(OrbitContextSheet.formatCompactTokens(ctxLen), 10, MUTED);
                ctxBadge.setBackground(ui.background(SURFACE, 6, BORDER));
                ui.padding(ctxBadge, 6, 2);
                ui.add(titleRow, ctxBadge, WRAP, WRAP);
            }
            if (isFree) {
                ui.gap(titleRow, 6);
                TextView badge = ui.text("FREE", 10, ACCENT);
                badge.setBackground(ui.background(SURFACE, 6, ACCENT));
                ui.padding(badge, 6, 2);
                ui.add(titleRow, badge, WRAP, WRAP);
            }
            ui.add(info, titleRow, MATCH, WRAP);
            StringBuilder sub = new StringBuilder();
            if (!id.equals(name)) sub.append(id);
            if (m.optBoolean("reasoning", false)) {
                if (sub.length() > 0) sub.append(" · ");
                sub.append(localized(R.string.reasoning));
            }
            if (m.optBoolean("tool_call", false)) {
                if (sub.length() > 0) sub.append(" · ");
                sub.append("Tools");
            }
            if (sub.length() > 0) {
                ui.add(info, ui.text(sub.toString(), 11, MUTED), MATCH, WRAP);
            }
            ui.flex(row, info);

            ui.gap(row, 6);
            ImageView starBtn = ui.iconButton(isFav ? "star_filled" : "star", localized(R.string.ui_add_to_favorites), 16, () -> toggleFavorite(pid, id));
            ui.add(row, starBtn, 34, 34);
            if (active) {
                TextView check = ui.title("✓", 15);
                check.setTextColor(ACCENT);
                ui.padding(check, 4, 0);
                ui.add(row, check, WRAP, WRAP);
            }

            ui.add(list, row, MATCH, WRAP);
            ui.gap(list, 6);
            if (shown < 12) ui.popIn(row, shown * 16);
            shown++;
        }

        if (shown == 0) {
            LinearLayout empty = ui.boxed(14);
            ui.add(empty, ui.text(localized(R.string.no_templates_match_the_current_filter), 13, MUTED), MATCH, WRAP);
            ui.add(list, empty, MATCH, WRAP);
        }
    }

    private void refreshExternalModels(JSONObject provider) {
        showLoading(localized(R.string.updating_templates) + provider.optString("name") + "…");
        JSONObject payload = new JSONObject();
        try { payload.put("provider_id", provider.optString("id")); } catch (JSONException ignored) { }
        requester.request("providers.fetch_models", payload, res -> {
            onToast.accept(res.optInt("count", 0) + localized(R.string.updated_models));
            loadCatalog(false);
        }, err -> {
            onToast.accept(err);
            renderModels();
        });
    }

    private void toggleFavorite(String pid, String modelId) {
        JSONObject payload = new JSONObject();
        try {
            payload.put("provider_id", pid);
            payload.put("model_id", modelId);
        } catch (JSONException ignored) { }
        requester.request("providers.favorite", payload, res -> {
            if (catalogData != null) {
                try { catalogData.put("favorites", res.optJSONArray("favorites")); } catch (JSONException ignored) { }
            }
            renderModels();
        }, onToast);
    }

    private void selectModel(String providerId, String accountId, String modelId, String thinkingLevel) {
        JSONObject payload = new JSONObject();
        try {
            payload.put("scope", activeScope);
            payload.put("provider_id", providerId);
            payload.put("model", modelId);
            if (accountId != null && !accountId.isEmpty()) payload.put("account_id", accountId);
            if (thinkingLevel != null) payload.put("thinking_level", thinkingLevel);
        } catch (JSONException ignored) { }
        requester.request("providers.select", payload, res -> {
            if (catalogData != null) {
                JSONObject selections = catalogData.optJSONObject("selections");
                if (selections == null) selections = new JSONObject();
                try {
                    selections.put(activeScope, res.optJSONObject("selection"));
                    catalogData.put("selections", selections);
                } catch (JSONException ignored) { }
            }
            String chatLabel = formatSelectionLabel(catalogData, "chat");
            String devLabel = formatSelectionLabel(catalogData, "dev");
            onSelectionsChanged.accept(chatLabel, devLabel);
            if (sheet != null && sheet.isShowing()) sheet.dismiss();
        }, onToast);
    }

    private void openEditor(JSONObject existing) {
        OrbitProviderEditor.show(ui, requester::request, existing, saved -> {
            if (saved != null) selectedProviderId = saved.optString("id", selectedProviderId);
            loadCatalog(false);
        }, deletedId -> {
            if (deletedId.equals(selectedProviderId)) selectedProviderId = "google";
            loadCatalog(false);
        }, onToast);
    }

    private static String thinkingLabel(String level) {
        switch (level == null ? "" : level) {
            case "": return localized(R.string.action_default);
            case "minimal": return localized(R.string.minimum);
            case "low": return localized(R.string.low);
            case "medium": return localized(R.string.medium);
            case "high": return localized(R.string.high);
            case "xhigh": return "Extra";
            default: return level;
        }
    }
}
