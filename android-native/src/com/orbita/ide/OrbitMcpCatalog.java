package com.orbita.ide;

import static com.orbita.ide.OrbitAssistantView.array;
import static com.orbita.ide.OrbitAssistantView.json;
import static com.orbita.ide.OrbitAssistantView.put;
import static com.orbita.ide.OrbitAssistantViewVisual.*;
import static com.orbita.ide.OrbitStrings.localized;

import android.text.InputFilter;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class OrbitMcpCatalog {
    private final OrbitAssistantView owner;
    private final OrbitAssistantViewVisual ui;
    private final String session;
    private final LinearLayout results;
    private final OrbitAssistantSheet sheet;
    private final EditText query;
    private int requestVersion;

    OrbitMcpCatalog(OrbitAssistantView owner, String session) {
        this.owner = owner;
        this.ui = owner.ui;
        this.session = session;
        LinearLayout panel = ui.column();
        LinearLayout form = ui.row();
        query = ui.field(localized(R.string.mcp_search_hint), "", false);
        query.setFilters(new InputFilter[]{new InputFilter.LengthFilter(256)});
        query.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        query.setOnEditorActionListener((view, action, event) -> {
            if (action != EditorInfo.IME_ACTION_SEARCH) return false;
            search();
            return true;
        });
        ui.flex(form, query);
        ui.gap(form, 6);
        ui.add(form, ui.iconButton("search", localized(R.string.search), 16, this::search), 44, 44);
        ui.add(panel, form, MATCH, WRAP);
        ui.gap(panel, 12);
        results = ui.column();
        ui.add(panel, results, MATCH, WRAP);
        sheet = new OrbitAssistantSheet.Builder(ui).setTitle(localized(R.string.mcp_catalog)).setView(panel)
                .setPositiveButton(localized(R.string.close), null).create();
    }

    void show() {
        sheet.show();
        search();
    }

    private JSONObject scope() {
        JSONObject data = json("scope", "dev");
        if (!session.isEmpty()) put(data, "session_id", session);
        return data;
    }

    private void search() {
        int version = ++requestVersion;
        results.removeAllViews();
        note(localized(R.string.mvp_loading), MUTED);
        owner.request("mcp.search", put(scope(), "query", query.getText().toString().trim()), reply -> {
            if (!sheet.isShowing() || requestVersion != version) return;
            render(reply);
        }, error -> {
            if (!sheet.isShowing() || requestVersion != version) return;
            results.removeAllViews();
            note(error, ERROR);
        });
    }

    private void render(JSONObject reply) {
        results.removeAllViews();
        if (reply.optJSONObject("inputSchema") != null) {
            showSchema(reply);
            return;
        }
        JSONArray servers = array(reply, "servers");
        if (servers.length() == 0) {
            note(localized(R.string.mcp_no_servers), MUTED);
            return;
        }
        java.util.ArrayList<String> names = new java.util.ArrayList<>();
        for (int i = 0; i < servers.length(); i++) names.add(servers.optString(i));
        note(ui.activity.getString(R.string.mcp_servers, String.join(" · ", names)), MUTED);
        JSONObject errors = reply.optJSONObject("errors");
        if (errors != null) {
            java.util.Iterator<String> keys = errors.keys();
            while (keys.hasNext()) {
                String server = keys.next();
                note(server + " · " + errors.optString(server), ERROR);
            }
        }
        JSONArray tools = array(reply, "tools");
        if (tools.length() == 0) note(localized(R.string.mcp_no_tools), MUTED);
        for (int i = 0; i < tools.length(); i++) {
            JSONObject item = tools.optJSONObject(i);
            if (item == null) continue;
            String name = item.optString("name"), server = item.optString("server");
            LinearLayout card = ui.boxed(14);
            ui.add(card, ui.title(name, 14), MATCH, WRAP);
            ui.add(card, ui.text(server + " · " + localized(R.string.mcp_configured_approval), 12, MUTED), MATCH, WRAP);
            String description = item.optString("description");
            if (!description.isEmpty()) {
                TextView summary = ui.text(description, 13, TEXT);
                summary.setMaxLines(2);
                summary.setEllipsize(android.text.TextUtils.TruncateAt.END);
                ui.gap(card, 5);
                ui.add(card, summary, MATCH, WRAP);
            }
            ui.clickable(card, SURFACE, 12, BORDER, () -> loadSchema(server, name));
            ui.gap(results, 7);
            ui.add(results, card, MATCH, WRAP);
        }
        if (reply.optBoolean("truncated")) note(localized(R.string.mcp_more_tools), MUTED);
        ui.reveal(results, 8, 0);
    }

    private void note(String text, int color) {
        TextView label = ui.text(text, 12, color);
        ui.padding(label, 2, 5);
        ui.add(results, label, MATCH, WRAP);
    }

    private void loadSchema(String server, String name) {
        owner.request("mcp.search", put(put(scope(), "server", server), "name", name), result -> {
            if (sheet.isShowing()) showSchema(result);
        }, error -> {
            if (sheet.isShowing()) owner.toast(error);
        });
    }

    private void showSchema(JSONObject reply) {
        JSONObject schema = reply.optJSONObject("inputSchema");
        if (schema == null) return;
        String code;
        try { code = schema.toString(2); }
        catch (JSONException invalid) { code = schema.toString(); }
        new OrbitAssistantSheet.Builder(ui).setTitle(reply.optString("name"))
                .setMessage(reply.optString("server") + "\n" + localized(R.string.mcp_configured_approval)
                        + "\n\n" + localized(R.string.mcp_schema))
                .setView(OrbitDiffView.code(ui, code)).setPositiveButton(localized(R.string.close), null).show();
    }
}
