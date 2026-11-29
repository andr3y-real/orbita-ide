package com.orbita.ide;

import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;

import static com.orbita.ide.OrbitAssistantView.array;
import static com.orbita.ide.OrbitAssistantView.json;
import static com.orbita.ide.OrbitAssistantViewVisual.*;

final class OrbitAssistantMemory {
    private final OrbitAssistantView owner;
    private final OrbitAssistantViewVisual ui;

    OrbitAssistantMemory(OrbitAssistantView owner) {
        this.owner = owner;
        ui = owner.ui;
    }

    void open(String session, String title, JSONArray selected) {
        LinearLayout group = ui.column();
        TextView status = ui.text("Conectando à Órbita Memory…", 11, MUTED);
        ui.add(group, status, MATCH, WRAP);
        ui.gap(group, 7);
        EditText filter = ui.field("Pesquisar memórias", "", false);
        ui.add(group, filter, MATCH, 42);
        LinearLayout buttons = ui.row();
        ui.add(group, buttons, MATCH, 40);
        LinearLayout list = ui.column();
        ScrollView listScroll = ui.scroll();
        listScroll.addView(list);
        ui.add(group, listScroll, MATCH, 320);
        String scope = session == null ? "" : session;
        Runnable refresh = () -> list(scope, filter.getText().toString(), list, null);
        ui.add(buttons, ui.pill("Buscar", "search", true, refresh), WRAP, 32);
        ui.gap(buttons, 5);
        if (selected != null) ui.add(buttons, ui.pill("Todas as memórias", null, false, refresh), WRAP, 32);
        filter.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        filter.setOnEditorActionListener((field, action, event) -> {
            if (action != android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) return false;
            refresh.run();
            return true;
        });
        new OrbitAssistantSheet.Builder(ui).setTitle(title).setView(group).setPositiveButton("Fechar", null).show();
        owner.request("memory.status", json("session_id", scope), result -> {
            JSONObject mcp = result.optJSONObject("mcp");
            status.setText((mcp == null ? "MCP indisponível" : "MCP conectado · " + mcp.optString("version"))
                    + (result.optBoolean("hooks") ? " · Hooks ativos" : ""));
            String warning = result.optString("import_warning");
            if (!warning.isEmpty()) status.append("\n" + warning);
            JSONArray servers = result.optJSONArray("external_servers");
            if (servers != null && servers.length() > 0) status.append("\nServidores adicionais · " + servers.length());
        }, status::setText);
        list(scope, "", list, selected);
    }

    private void list(String session, String query, LinearLayout list, JSONArray selected) {
        Object request = new Object();
        list.setTag(request);
        list.removeAllViews();
        if (selected != null && selected.length() > 0) {
            ArrayList<Integer> ids = new ArrayList<>();
            for (int i = 0; i < selected.length(); i++) if (selected.optInt(i) > 0 && !ids.contains(selected.optInt(i))) ids.add(selected.optInt(i));
            for (int id : ids) {
                owner.request("memory.get", json("session_id", session, "id", id), result -> {
                    if (list.getTag() != request) return;
                    JSONObject item = result.optJSONObject("item");
                    if (item != null) item(session, list, item, () -> list(session, query, list, selected));
                }, error -> { if (list.getTag() == request) ui.add(list, ui.text(error, 12, MUTED), MATCH, 35); });
            }
            return;
        }
        owner.request("memory.list", json("session_id", session, "query", query), result -> {
            if (list.getTag() != request) return;
            JSONArray items = array(result, "items");
            if (items.length() == 0) ui.add(list, ui.text("Nenhuma memória encontrada.", 12, MUTED), MATCH, 34);
            for (int i = 0; i < items.length(); i++) {
                JSONObject entry = items.optJSONObject(i);
                if (entry != null) item(session, list, entry, () -> list(session, query, list, null));
            }
        }, error -> { if (list.getTag() == request) ui.add(list, ui.text(error, 12, MUTED), MATCH, 36); });
    }

    private void item(String session, LinearLayout list, JSONObject item, Runnable refreshed) {
        String content = item.optString("content");
        int id = item.optInt("id");
        View tile = ui.tile("memory", content, item.optString("category"), "", TEXT, () -> {
            EditText editor = ui.field("Memória", content, true);
            OrbitAssistantSheet sheet = new OrbitAssistantSheet.Builder(ui).setTitle("Editar memória").setView(editor)
                    .setNeutralButton("Apagar", (dialog, button) ->
                            ui.confirm("Apagar memória", "Remover este registro da Órbita Memory?", "Apagar",
                                    () -> owner.request("memory.delete", json("session_id", session, "id", id), ignored -> refreshed.run())))
                    .setNegativeButton("Cancelar", null).setPositiveButton("Salvar", null).create();
            sheet.setOnShowListener(dialog -> sheet.getButton(-1).setOnClickListener(view -> {
                if (editor.getText().toString().trim().isEmpty()) { editor.setError("Digite o conteúdo da memória."); return; }
                owner.request("memory.edit", json("session_id", session, "id", id, "content", editor.getText().toString()),
                        result -> { sheet.dismiss(); refreshed.run(); }, editor::setError);
            }));
            sheet.show();
        });
        ui.add(list, tile, MATCH, WRAP);
        ui.gap(list, 5);
    }
}
