package com.orbita.ide;

import static com.orbita.ide.OrbitStrings.localized;

import android.app.AlertDialog;
import android.graphics.Typeface;
import android.graphics.drawable.ClipDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Locale;
import java.util.function.Consumer;

import static com.orbita.ide.OrbitAssistantView.*;
import static com.orbita.ide.OrbitAssistantViewVisual.*;

final class OrbitAssistantViewWork {
    private static final int BLUE = TEXT;
    private static final int LILAC = MUTED;

    private final OrbitAssistantView owner;
    private final OrbitAssistantViewVisual ui;
    private Page active;
    private String workspaceId = "";
    private String filePath = "";
    private int projectFilter;
    private int fileFilter;

    OrbitAssistantViewWork(OrbitAssistantView owner) {
        this.owner = owner;
        ui = owner.ui;
        workspaceId = owner.prefs.getString("workspace", "");
    }

    public View projects() {
        Page page = new Page(localized(R.string.projects), localized(R.string.your_ongoing_and_recent_projects), () -> searchProjects());
        projectList(page);
        return page.shell;
    }

    public View workspace() {
        Page page = new Page("Workspace", localized(R.string.your_integrated_work_environment), () -> workspaceSearch());
        workspaceOverview(page);
        return page.shell;
    }

    public View files() {
        Page page = new Page(localized(R.string.files_2), localized(R.string.your_files_organized_by_orbita), () -> searchFiles());
        browse(page, filePath);
        return page.shell;
    }

    boolean back() {
        return active != null && active.shell.isAttachedToWindow() && active.back();
    }

    void suspend() { active = null; }

    boolean openActivity(JSONObject event) {
        String route = event.optString("route");
        String projectId = event.optString("project_id");
        String path = event.optString("path");
        String workspace = event.optString("workspace");
        if (route.equals("terminal") && !workspace.isEmpty() && !event.optString("id").isEmpty()) {
            if (!event.optBoolean("keep_workspace")) selectWorkspace(workspace);
            owner.host.navigate("workspace");
            Page page = active;
            if (page != null) {
                page.push(() -> workspaceOverview(page));
                page.heading(localized(R.string.execution_terminal), "");
                page.load("workspace.terminal.poll", json("id", event.optString("id")), result ->
                        terminal(page, object(result, "process"), json("name", localized(R.string.execution_terminal))));
            }
            return true;
        }
        if (route.equals("files") && (!path.isEmpty() || !workspace.isEmpty())) {
            if (!workspace.isEmpty()) selectWorkspace(workspace);
            filePath = parent(path);
            owner.host.navigate("files");
            return true;
        }
        if (route.equals("workspace") && !workspace.isEmpty()) {
            selectWorkspace(workspace);
            owner.host.navigate("workspace");
            return true;
        }
        if (!projectId.isEmpty() && route.equals("projects")) {
            owner.host.navigate("projects");
            Page page = active;
            if (page != null) {
                page.revision++;
                projectById(page, projectId);
            }
            return true;
        }
        return false;
    }

    private void searchProjects() {
        Page page = active;
        if (page != null) ui.ask(localized(R.string.search_projects), localized(R.string.name_or_category), "", false, input -> projects(page, input));
    }

    private void projectList(Page page) {
        projects(page, "");
    }

    private void projects(Page page, String query) {
        page.heading(localized(R.string.projects), localized(R.string.your_ongoing_and_recent_projects));
        page.footer(localized(R.string.new_project), () -> projectForm(page, null));
        page.load("projects.list", json(), result -> {
            JSONArray items = array(result, "items");
            ui.add(page.content, filters(new String[]{localized(R.string.ui_all), localized(R.string.in_progress), localized(R.string.completed_3)}, projectFilter, index -> {
                projectFilter = index;
                projects(page, query);
            }), MATCH, 45);
            ui.gap(page.content, 8);
            String needle = query.toLowerCase(Locale.ROOT);
            int count = 0;
            for (int i = 0; i < items.length(); i++) {
                JSONObject project = items.optJSONObject(i);
                if (project == null || project.optBoolean("archived")) continue;
                int progress = percent(project.optDouble("progress"));
                if ((projectFilter == 1 && progress >= 100) || (projectFilter == 2 && progress < 100)) continue;
                String label = project.optString("title") + " " + project.optString("category");
                if (!label.toLowerCase(Locale.ROOT).contains(needle)) continue;
                ui.add(page.content, projectTile(page, project, progress), MATCH, WRAP);
                ui.gap(page.content, 6);
                count++;
            }
            if (count == 0) page.empty(query.isEmpty() ? localized(R.string.no_projects_in_this_category) : localized(R.string.no_projects_found));
            ui.add(page.content, ui.button(localized(R.string.archived_projects), () -> archivedProjects(page, items)), MATCH, 42);
        });
    }

    private void archivedProjects(Page page, JSONArray items) {
        page.push(() -> projectList(page));
        page.heading(localized(R.string.archived_projects), localized(R.string.blueprints_remain_available_for_restoration));
        page.noFooter();
        int count = 0;
        for (int i = 0; i < items.length(); i++) {
            JSONObject project = items.optJSONObject(i);
            if (project == null || !project.optBoolean("archived")) continue;
            ui.add(page.content, ui.tile("box", project.optString("title"), project.optString("category"), "", LILAC,
                    () -> ui.confirm(localized(R.string.restore_project), localized(R.string.this_project_will_return_to_the_main), localized(R.string.ui_restore),
                            () -> owner.request("projects.archive", json("id", project.optString("id"), "archived", false), answer -> {
                                page.previous.clear();
                                projectList(page);
                            }))), MATCH, WRAP);
            ui.gap(page.content, 6);
            count++;
        }
        if (count == 0) page.empty(localized(R.string.no_projects_archived));
    }

    private View projectTile(Page page, JSONObject project, int progress) {
        String id = project.optString("id");
        String title = project.optString("title", localized(R.string.project));
        String category = project.optString("category");
        LinearLayout tile = ui.row();
        ui.padding(tile, 6, 6);
        ui.materialAction(tile, 16, () -> projectById(page, id));
        FrameLayout thumb = new FrameLayout(owner.activity);
        thumb.setBackground(ui.background(ITEM, 10, BORDER));
        thumb.setClipToOutline(true);
        View mark = ui.icon(projectGlyph(category), 13, TEXT);
        mark.setBackground(ui.background(ITEM, 9, BORDER));
        FrameLayout.LayoutParams markLayout = new FrameLayout.LayoutParams(ui.dp(24), ui.dp(24),
                Gravity.BOTTOM | Gravity.END);
        markLayout.setMargins(0, 0, ui.dp(4), ui.dp(4));
        thumb.addView(mark, markLayout);
        ui.add(tile, thumb, 61, 61);
        ui.gap(tile, 9);
        LinearLayout copy = ui.column();
        TextView heading = ui.title(title, 13);
        ui.single(heading);
        ui.add(copy, heading, MATCH, WRAP);
        ui.gap(copy, 4);
        TextView meta = ui.text(category, 10, MUTED);
        ui.single(meta);
        ui.add(copy, meta, MATCH, WRAP);
        ui.gap(copy, 7);
        if (progress >= 100) {
            ui.add(copy, ui.text(localized(R.string.completed_2), 10, GREEN), MATCH, WRAP);
        } else {
            LinearLayout progressRow = ui.row();
            progressRow.addView(progress(progress), new LinearLayout.LayoutParams(0, ui.dp(4), 1));
            ui.gap(progressRow, 8);
            TextView percentage = ui.text(progress + "%", 10, MUTED);
            percentage.setFontFeatureSettings("tnum");
            ui.add(progressRow, percentage, WRAP, WRAP);
            ui.add(copy, progressRow, MATCH, WRAP);
        }
        ui.flex(tile, copy);
        ui.add(tile, ui.iconButton("dots", localized(R.string.options) + title, 14, () -> projectActions(page, project)), 30, 48);
        return tile;
    }

    private static String projectGlyph(String category) {
        String type = category.toLowerCase(Locale.ROOT);
        if (type.contains("jogo")) return "play";
        if (type.contains("livro") || type.contains("escrit")) return "notes";
        if (type.contains(localized(R.string.video)) || type.contains("video")) return "camera";
        return "code";
    }

    private void projectById(Page page, String id) {
        page.push(() -> projectList(page));
        owner.request("projects.get", json("id", id), result -> {
            if (active != page) return;
            showProject(page, object(result, "project"));
        });
    }

    private void showProject(Page page, JSONObject project) {
        String id = project.optString("id");
        String title = project.optString("title", localized(R.string.project));
        String meta = project.optString("category");
        if (project.optLong("updated_at") > 0) meta += "  ·  Atividade " + ui.ago(project.optLong("updated_at"));
        page.heading(title, meta);
        page.noFooter();

        LinearLayout card = ui.boxed(13);
        LinearLayout progressRow = ui.row();
        ui.flex(progressRow, ui.title(localized(R.string.estimated_progress), 13));
        int percent = percent(project.optDouble("progress"));
        ui.add(progressRow, ui.title(percent + "%", 16), WRAP, WRAP);
        ui.add(card, progressRow, MATCH, WRAP);
        ui.gap(card, 12);
        ui.add(card, progress(percent), MATCH, 5);
        String notes = project.optString("notes");
        if (!notes.isEmpty()) {
            ui.gap(card, 12);
            TextView text = ui.text(notes, 12, MUTED);
            text.setLineSpacing(ui.dp(3), 1);
            ui.add(card, text, MATCH, WRAP);
        }
        ui.add(page.content, card, MATCH, WRAP);
        ui.gap(page.content, 12);
        addGrid(page.content, new String[]{localized(R.string.ui_chat), localized(R.string.files_2), localized(R.string.tasks), localized(R.string.history), localized(R.string.memory), localized(R.string.settings)},
                new String[]{"message", "folder", "check", "clock", "notes", "settings"}, index -> {
                    if (index == 0) owner.chatForProject(project);
                    else if (index == 1) openProjectWorkspace(project);
                    else if (index == 2) taskList(page, project);
                    else if (index == 3) projectHistory(page, project);
                    else if (index == 4) projectMemory(page, project);
                    else projectActions(page, project);
                });
        owner.request("tasks.list", json("project_id", id), result -> {
            if (active != page || !page.title.getText().toString().equals(title)) return;
            JSONArray tasks = array(result, "items");
            if (tasks.length() == 0) return;
            ui.gap(page.content, 12);
            page.section(localized(R.string.recent_activity));
            for (int i = 0; i < Math.min(tasks.length(), 3); i++) {
                JSONObject task = tasks.optJSONObject(i);
                if (task != null) addTaskTile(page, project, task);
            }
        }, error -> { });
    }

    private void projectActions(Page page, JSONObject project) {
        ui.choose(project.optString("title", localized(R.string.project)),
                new String[]{localized(R.string.edit_project), localized(R.string.autonomy_permissions), localized(R.string.ui_archive)}, index -> {
                    if (index == 0) projectForm(page, project);
                    else if (index == 1) projectPermissions(page, project);
                    else ui.confirm(localized(R.string.archive_project), localized(R.string.the_project_will_be_removed_from_the),
                            localized(R.string.ui_archive), () -> owner.request("projects.archive", json("id", project.optString("id"), "archived", true), result -> {
                                page.previous.clear();
                                projectList(page);
                            }));
                });
    }

    private void projectForm(Page page, JSONObject project) {
        boolean editing = project != null;
        JSONObject initial = editing ? project : json();
        EditText title = ui.field(localized(R.string.ex_my_project), initial.optString("title"), false);
        EditText category = ui.field(localized(R.string.ex_game_video_or_study), initial.optString("category"), false);
        EditText notes = ui.field(localized(R.string.what_do_you_want_to_do_in), initial.optString("notes"), true);
        EditText progress = ui.field(localized(R.string.progress_from_0_to_100), String.valueOf(percent(initial.optDouble("progress"))), false);
        progress.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        EditText root = ui.field(localized(R.string.choose_environment), initial.optString("root"), false);
        root.setCompoundDrawablesWithIntrinsicBounds(null, null, ui.icon("chevron", 14, MUTED).getDrawable(), null);
        root.setCompoundDrawablePadding(ui.dp(8));
        root.setFocusable(false);
        root.setClickable(true);
        root.setOnClickListener(view -> ui.choose(localized(R.string.ui_linked_workspace), new String[]{localized(R.string.choose_environment), localized(R.string.remove_link)}, i -> {
            if (i == 0) chooseWorkspace(localized(R.string.link_environment), false, workspace -> root.setText(workspace.optString("id")));
            else root.setText("");
        }));
        EditText path = ui.field(localized(R.string.e_g_projects_my_project), initial.optString("path"), false);
        LinearLayout form = form(
                projectField(localized(R.string.project_name), title),
                projectField(localized(R.string.ui_category), category),
                projectField(localized(R.string.ui_goals_and_details), notes),
                projectField(localized(R.string.ui_progress), progress),
                projectField(localized(R.string.ui_linked_workspace), root),
                projectField(localized(R.string.ui_subfolder), path));
        TextView saveError = ui.text("", 13, ROSE);
        saveError.setVisibility(View.GONE);
        saveError.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.add(form, saveError, MATCH, WRAP);
        OrbitAssistantSheet dialog = editorDialog(editing ? localized(R.string.edit_project) : localized(R.string.new_project), form, localized(R.string.save));
        dialog.setOnShowListener(shown -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            if (fieldEmpty(title)) return;
            int number = parseInt(progress.getText().toString(), -1);
            if (number < 0 || number > 100) {
                progress.setError(localized(R.string.use_a_number_from_0_to_100));
                return;
            }
            String subfolder = string(path);
            if (subfolder.startsWith("/") || subfolder.contains("\\")
                    || java.util.Arrays.asList(subfolder.split("/")).contains("..")) {
                path.setError(localized(R.string.choose_a_subfolder_relative_to_the_environment));
                path.requestFocus();
                return;
            }
            JSONObject payload = json("title", string(title), "category", string(category),
                    "notes", string(notes), "progress", number, "root", string(root), "path", subfolder);
            if (editing) put(payload, "id", initial.optString("id"));
            android.widget.Button saveButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            saveButton.setEnabled(false);
            saveButton.setText(localized(R.string.ui_saving));
            saveError.setVisibility(View.GONE);
            owner.request(editing ? "projects.update" : "projects.create", payload, result -> {
                dialog.dismiss();
                JSONObject updated = object(result, "project");
                if (updated.has("title")) {
                    if (!editing) page.push(() -> projectList(page));
                    showProject(page, updated);
                } else projectList(page);
            }, error -> {
                saveButton.setEnabled(true);
                saveButton.setText(localized(R.string.save));
                saveError.setText(error);
                saveError.setVisibility(View.VISIBLE);
                saveError.post(() -> saveError.requestRectangleOnScreen(
                        new android.graphics.Rect(0, 0, saveError.getWidth(), saveError.getHeight())));
            });
        }));
        dialog.show();
    }

    private View projectField(String label, EditText field) {
        LinearLayout group = ui.column();
        TextView caption = ui.text(label, 12, ACCENT);
        if (field.getId() == View.NO_ID) field.setId(View.generateViewId());
        caption.setLabelFor(field.getId());
        ui.add(group, caption, MATCH, WRAP);
        ui.gap(group, 5);
        ui.add(group, field, MATCH, WRAP);
        return group;
    }

    private void projectPermissions(Page page, JSONObject project) {
        String[] labels = {localized(R.string.ui_observer), localized(R.string.ui_collaborative), localized(R.string.autonomous)};
        String[] values = {"observer", "collaborative", "autonomous"};
        ui.choose(localized(R.string.project_permissions), labels, index -> {
            JSONObject current = project.optJSONObject("permissions");
            boolean canSend = current != null && current.optBoolean("share_workspace_results");
            String mode = values[index];
            if (!mode.equals("autonomous")) {
                chooseProjectSharing(page, project, mode, new JSONArray(), canSend);
                return;
            }
            String[] options = {localized(R.string.list_files), localized(R.string.read_files), localized(R.string.search_files), localized(R.string.create_folders), localized(R.string.edit_files),
                    localized(R.string.move_files), localized(R.string.compile_project), localized(R.string.ui_run_tests)};
            String[] actions = {"files.list", "files.read", "files.search", "files.mkdir", "files.write", "files.move",
                    "workspace.build.start", "workspace.test.start"};
            boolean[] selected = new boolean[actions.length];
            JSONArray earlier = current == null ? new JSONArray() : array(current, "allowed_actions");
            for (int i = 0; i < selected.length; i++) {
                for (int j = 0; j < earlier.length(); j++) selected[i] |= actions[i].equals(earlier.optString(j));
            }
            new OrbitAssistantSheet.Builder(ui).setTitle(localized(R.string.actions_without_confirmation))
                    .setMultiChoiceItems(options, selected, (dialog, at, checked) -> selected[at] = checked)
                    .setNegativeButton(localized(R.string.cancel), null).setPositiveButton(localized(R.string.continue_action), (dialog, which) -> {
                        JSONArray allowed = new JSONArray();
                        for (int i = 0; i < actions.length; i++) if (selected[i]) allowed.put(actions[i]);
                        chooseProjectSharing(page, project, mode, allowed, canSend);
                    }).show();
        });
    }

    private void chooseProjectSharing(Page page, JSONObject project, String mode, JSONArray allowed, boolean canSend) {
        android.widget.CheckBox share = new android.widget.CheckBox(owner.activity);
        share.setText(localized(R.string.send_results_from_authorized_files_to_the));
        share.setChecked(canSend);
        new OrbitAssistantSheet.Builder(ui).setTitle(localized(R.string.workspace_results)).setView(form(share))
                .setNegativeButton(localized(R.string.cancel), null).setPositiveButton(localized(R.string.save), (dialog, button) -> {
                    JSONObject policy = json("mode", mode, "allowed_actions", allowed,
                            "share_workspace_results", share.isChecked());
                    owner.request("projects.update", json("id", project.optString("id"), "permissions", policy),
                            result -> showProject(page, object(result, "project")));
                }).show();
    }

    private void projectMemory(Page page, JSONObject project) {
        page.push(() -> showProject(page, project));
        page.heading(localized(R.string.memory), project.optString("title"));
        page.noFooter();
        page.load("projects.memory", json("id", project.optString("id")), result -> {
            JSONObject value = object(result, "project");
            String memory = value.optString("memory", project.optString("memory"));
            TextView body = ui.text(memory.isEmpty() ? localized(R.string.no_decisions_or_instructions_were_recorded) : memory, 13, MUTED);
            body.setTextIsSelectable(true);
            ui.padding(body, 13, 13);
            body.setBackground(ui.background(SURFACE, 14, 0x13ffffff));
            ui.add(page.content, body, MATCH, WRAP);
            page.footer(localized(R.string.edit_memory), () -> ui.ask(localized(R.string.project_memory), localized(R.string.context_decisions_and_instructions), memory, true,
                    input -> owner.request("projects.memory", json("id", project.optString("id"), "memory", input), answer -> {
                        JSONObject updated = object(answer, "project");
                        page.pop();
                        projectMemory(page, updated.has("id") ? updated : project);
                    })));
        });
    }

    private void projectHistory(Page page, JSONObject project) {
        page.push(() -> showProject(page, project));
        loadProjectHistory(page, project);
    }

    private void loadProjectHistory(Page page, JSONObject project) {
        String projectId = project.optString("id");
        page.heading(localized(R.string.history), project.optString("title"));
        page.noFooter();
        page.load("projects.history", json("id", projectId), result -> {
            JSONArray versions = array(result, "items");
            if (versions.length() == 0) page.empty(localized(R.string.no_previous_version_of_the_project));
            for (int i = 0; i < versions.length(); i++) {
                JSONObject version = versions.optJSONObject(i);
                if (version == null) continue;
                String action = version.optString("action");
                String label = action.equals("memory") ? localized(R.string.edited_memory) : action.equals("archive")
                        ? localized(R.string.ui_archive_status_updated) : localized(R.string.edited_project);
                ui.add(page.content, ui.tile("clock", label, version.optString("actor"), ui.ago(version.optLong("created_at")), LILAC,
                        () -> ui.confirm(localized(R.string.restore_project_version), localized(R.string.restore_data_progress_and_context_from_this),
                                localized(R.string.ui_restore), () -> owner.request("projects.restore",
                                        json("id", projectId, "revision_id", version.optString("id")),
                                        answer -> loadProjectHistory(page, object(answer, "project"))))), MATCH, WRAP);
                ui.gap(page.content, 6);
            }
            String root = project.optString("root");
            if (!root.isEmpty()) page.button(localized(R.string.view_file_changes), () -> {
                page.push(() -> loadProjectHistory(page, project));
                audit(page, root, () -> loadProjectHistory(page, project));
            });
        });
    }

    private void openProjectWorkspace(JSONObject project) {
        String root = project.optString("root");
        if (root.isEmpty()) {
            chooseWorkspace(localized(R.string.open_files_in), true, workspace -> {
                filePath = "";
                owner.host.navigate("files");
            });
        } else {
            selectWorkspace(root);
            filePath = project.optString("path");
            owner.host.navigate("files");
        }
    }

    private void taskList(Page page, JSONObject project) {
        page.push(() -> showProject(page, project));
        loadTasks(page, project);
    }

    private void loadTasks(Page page, JSONObject project) {
        page.heading(localized(R.string.tasks), project.optString("title"));
        page.footer(localized(R.string.delegate_task_2), () -> newTask(page, project));
        page.load("tasks.list", json("project_id", project.optString("id")), result -> {
            JSONArray items = array(result, "items");
            for (int i = 0; i < items.length(); i++) {
                JSONObject task = items.optJSONObject(i);
                if (task != null) addTaskTile(page, project, task);
            }
            if (items.length() == 0) page.empty(localized(R.string.no_delegated_tasks));
            ui.add(page.content, ui.button(localized(R.string.refresh), () -> loadTasks(page, project)), MATCH, 42);
        });
    }

    void delegateFromChat(String projectId, String prompt) {
        if (!projectId.isEmpty()) {
            owner.request("projects.get", json("id", projectId), response ->
                    workspaceTaskFromChat(object(response, "project"), prompt));
            return;
        }
        owner.request("projects.list", json(), response -> {
            JSONArray projects = array(response, "items");
            ArrayList<JSONObject> available = new ArrayList<>();
            ArrayList<String> labels = new ArrayList<>();
            for (int i = 0; i < projects.length(); i++) {
                JSONObject project = projects.optJSONObject(i);
                if (project == null || !canDelegate(project)) continue;
                available.add(project);
                labels.add(project.optString("title", localized(R.string.project)));
            }
            if (available.isEmpty()) {
                ui.confirm(localized(R.string.ui_run_in_workspace),
                        localized(R.string.link_an_environment_to_a_project_with),
                        localized(R.string.open_projects), () -> owner.host.navigate("projects"));
                return;
            }
            ui.choose(localized(R.string.execute_on_which_project), labels.toArray(new String[0]),
                    selected -> workspaceTaskFromChat(available.get(selected), prompt));
        });
    }

    private boolean canDelegate(JSONObject project) {
        JSONObject policy = project.optJSONObject("permissions");
        return !project.optBoolean("archived") && !optText(project, "root").isEmpty()
                && policy != null && !"observer".equals(policy.optString("mode", "observer"));
    }

    private void workspaceTaskFromChat(JSONObject project, String prompt) {
        if (canDelegate(project)) chooseLocalTask(null, project, prompt);
        else ui.confirm(localized(R.string.project_workspace),
                localized(R.string.link_an_environment_to_the_project_and),
                localized(R.string.open_project), () -> openActivity(json("route", "projects", "project_id", project.optString("id"))));
    }

    private void newTask(Page page, JSONObject project) {
        if (optText(project, "root").isEmpty()) {
            owner.toast(localized(R.string.link_a_workspace_to_the_project_to));
            return;
        }
        chooseLocalTask(page, project, "");
    }

    private void chooseLocalTask(Page page, JSONObject project, String initial) {
        JSONObject policy = project.optJSONObject("permissions");
        boolean readOnly = policy == null || "observer".equals(policy.optString("mode", "observer"));
        String[] labels = readOnly
                ? new String[]{localized(R.string.list_files), localized(R.string.search_in_project)}
                : new String[]{localized(R.string.list_files), localized(R.string.search_in_project), localized(R.string.ui_run_build), localized(R.string.ui_run_tests_2)};
        String[] actions = {"files.list", "files.search", "workspace.build.start", "workspace.test.start"};
        ui.choose(localized(R.string.local_task), labels, index -> taskForm(page, project, actions[index], labels[index], initial));
    }

    private void taskForm(Page page, JSONObject project, String action, String label, String initial) {
        EditText prompt = ui.field(localized(R.string.task_title), initial.isEmpty() ? label : initial, false);
        EditText path = ui.field(localized(R.string.folder_related_to_the_project_optional), "", false);
        EditText query = "files.search".equals(action) ? ui.field(localized(R.string.text_to_search), "", false) : null;
        LinearLayout fields = form(prompt, path);
        if (query != null) ui.add(fields, query, MATCH, WRAP);
        EditText schedule = ui.field(localized(R.string.minutes_until_start_optional), "", false);
        schedule.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        ui.add(fields, schedule, MATCH, WRAP);
        OrbitAssistantSheet dialog = editorDialog(label, fields, localized(R.string.create_task));
        dialog.setOnShowListener(dial -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            if (fieldEmpty(prompt) || (query != null && fieldEmpty(query))) return;
            int minutes = string(schedule).isEmpty() ? 0 : parseInt(string(schedule), -1);
            if (minutes < 0 || minutes > 525600) {
                schedule.setError(localized(R.string.use_a_value_from_0_to_525600));
                return;
            }
            String text = string(prompt);
            JSONObject operation = json("path", string(path));
            if (query != null) {
                put(operation, "query", string(query));
                put(operation, "content", true);
            }
            JSONObject input = json("project_id", project.optString("id"), "text", text,
                    "title", caption(text, 65), "kind", "workspace", "request_id", java.util.UUID.randomUUID().toString(),
                    "operation", json("action", action, "payload", operation));
            if (minutes > 0) put(input, "scheduled_at", System.currentTimeMillis() / 1000L + minutes * 60L);
            view.setEnabled(false);
            owner.request("tasks.create", input, result -> {
                dialog.dismiss();
                Page destination = page;
                if (destination == null) {
                    owner.host.navigate("projects");
                    destination = active;
                    if (destination == null) return;
                }
                String id = result.optString("id", object(result, "task").optString("id"));
                if (id.isEmpty()) loadTasks(destination, project);
                else taskDetails(destination, project, id, true);
            }, error -> {
                view.setEnabled(true);
                owner.toast(error);
            });
        }));
        dialog.show();
    }

    private void addTaskTile(Page page, JSONObject project, JSONObject task) {
        String state = state(task.optString("state"));
        ui.add(page.content, ui.tile("check", task.optString("title", localized(R.string.task)), state,
                ui.ago(task.optLong("updated_at")), ACCENT, () -> taskDetails(page, project, task.optString("id"), true)), MATCH, WRAP);
        ui.gap(page.content, 6);
    }

    private void taskDetails(Page page, JSONObject project, String id, boolean goDeeper) {
        if (goDeeper) page.push(() -> loadTasks(page, project));
        page.heading(localized(R.string.task), project.optString("title"));
        page.noFooter();
        page.load("tasks.get", json("id", id), result -> {
            JSONObject task = object(result, "task");
            String status = task.optString("state");
            String detail = task.optString("prompt", task.optString("text"));
            page.section(task.optString("title", localized(R.string.task)));
            page.paragraph(state(status) + "\n\n" + detail);
            if (task.optLong("scheduled_at") > System.currentTimeMillis() / 1000L) {
                java.text.DateFormat clock = java.text.DateFormat.getDateTimeInstance(
                        java.text.DateFormat.SHORT, java.text.DateFormat.SHORT, new Locale("pt", "BR"));
                page.paragraph(localized(R.string.scheduled_start) + clock.format(new java.util.Date(task.optLong("scheduled_at") * 1000L)));
            }
            String resultText = optText(task, "result");
            if (!resultText.isEmpty()) {
                page.section(localized(R.string.result));
                page.paragraph(resultText);
            }
            String errorText = optText(task, "error");
            if (!errorText.isEmpty()) {
                page.section(localized(R.string.error));
                page.paragraph(errorText);
            }
            LinearLayout timeline = ui.boxed(12);
            ui.add(timeline, ui.title(localized(R.string.task_activity), 15), MATCH, 28);
            android.widget.ProgressBar spinner = new android.widget.ProgressBar(owner.activity);
            spinner.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(TEXT));
            ui.add(timeline, spinner, 14, 14);
            LinearLayout activityRows = ui.column();
            ui.add(timeline, activityRows, MATCH, WRAP);
            ui.add(page.content, timeline, MATCH, WRAP);
            ui.reveal(timeline, 8, 0);
            updateTaskTimeline(page, project, id, activityRows, spinner, task, page.revision);
            JSONArray logs = task.optJSONArray("logs");
            if (logs != null && logs.length() > 0) {
                StringBuilder output = new StringBuilder();
                for (int i = 0; i < logs.length(); i++) output.append(logs.optString(i)).append('\n');
                page.button(localized(R.string.ui_view_full_logs), () -> ui.detail(localized(R.string.task_records), output));
            }
            if (status.equals("awaiting_approval") || status.equals("pending_approval") || status.equals("approval")
                    || status.equals("waiting_for_approval") || status.equals("unknown")) {
                page.button(localized(R.string.review_pending_decision), () -> owner.presentApproval("tasks", task,
                        answer -> taskDetails(page, project, id, false)));
            } else if (status.equals("queued") || status.equals("running") || status.equals("pending")
                    || status.equals("dispatching") || status.equals("stopping")) {
                page.button("Interromper", () -> owner.request("tasks.cancel", json("id", id), answer -> taskDetails(page, project, id, false)));
            }
            page.button(localized(R.string.refresh), () -> taskDetails(page, project, id, false));
        });
    }

    private void updateTaskTimeline(Page page, JSONObject project, String id, LinearLayout timeline,
                                    android.widget.ProgressBar spinner, JSONObject task, long revision) {
        if (active != page || page.revision != revision) return;
        String status = task.optString("state");
        boolean live = java.util.Arrays.asList("queued", "running", "pending", "dispatching", "stopping").contains(status);
        spinner.setVisibility(live ? View.VISIBLE : View.GONE);
        JSONArray events = task.optJSONArray("events");
        ArrayList<JSONObject> steps = new ArrayList<>();
        for (int i = 0; events != null && i < events.length(); i++) {
            JSONObject event = events.optJSONObject(i);
            if (event == null) continue;
            String type = event.optString("type");
            if (type.equals("workspace") || type.startsWith("tool.") || type.startsWith("subagent.")) steps.add(event);
        }
        String signature = status + ":" + steps.toString();
        if (!signature.equals(timeline.getTag())) {
            timeline.setTag(signature);
            timeline.removeAllViews();
            ui.add(timeline, ui.text(state(status), 12, live ? ACCENT : MUTED), MATCH, 29);
            for (int i = Math.max(0, steps.size() - 7); i < steps.size(); i++) {
                JSONObject event = steps.get(i);
                ui.add(timeline, ui.operationRow(OrbitAssistantView.executionLabel(event),
                        OrbitAssistantView.executionStepCompleted(event)), MATCH, WRAP);
            }
        }
        if (!live) return;
        timeline.postDelayed(() -> {
            if (active != page || page.revision != revision || !timeline.isAttachedToWindow()) return;
            owner.request("tasks.get", json("id", id), result -> {
                JSONObject updated = object(result, "task");
                if (active != page || page.revision != revision) return;
                if (!status.equals(updated.optString("state"))) taskDetails(page, project, id, false);
                else updateTaskTimeline(page, project, id, timeline, spinner, updated, revision);
            }, error -> updateTaskTimeline(page, project, id, timeline, spinner, task, revision));
        }, 1500);
    }

    private void workspaceSearch() {
        chooseWorkspace(localized(R.string.choose_environment), true, workspace -> workspaceOverview(active));
    }

    private void workspaceOverview(Page page) {
        if (page == null) return;
        page.heading("Workspace", localized(R.string.your_integrated_work_environment));
        page.footer(localized(R.string.new_environment), () -> workspaceForm(page, null));
        page.load("workspace.overview", json("workspace", workspaceId), result -> {
            JSONArray workspaces = array(result, "workspaces");
            JSONObject selected = select(workspaces);
            JSONObject metrics = result.optJSONObject("metrics");
            if (selected != null) {
            ui.add(page.content, storageCard(selected.optString("name"), selected.optString("absolutePath", selected.optString("path")), metrics,
                        () -> chooseWorkspace(localized(R.string.ui_workspaces), true, workspace -> workspaceOverview(page))), MATCH, WRAP);
                ui.gap(page.content, 13);
                addGrid(page.content, new String[]{"Terminal", "Editor", "Git", "Build", localized(R.string.ui_run), localized(R.string.ui_sync)},
                        new String[]{"terminal", "edit", "git", "box", "play", "sync"},
                        index -> workspaceAction(page, selected, index));
                ui.gap(page.content, 13);
                page.section(localized(R.string.ui_workspaces));
            }
            for (int i = 0; i < workspaces.length(); i++) {
                JSONObject item = workspaces.optJSONObject(i);
                if (item == null) continue;
                String caption = kind(item.optString("kind")) + (!item.optString("mode").isEmpty()
                        ? "  ·  " + state(item.optString("mode")) : "");
                final String id = item.optString("id");
                LinearLayout row = ui.row();
                ui.flex(row, ui.tile("folder", item.optString("name"), caption, "", LILAC, () -> {
                    selectWorkspace(id);
                    workspaceOverview(page);
                }));
                ui.add(row, ui.iconButton("dots", localized(R.string.configure) + item.optString("name"), 16, () -> workspaceForm(page, item)), 35, 46);
                ui.add(page.content, row, MATCH, WRAP);
                ui.gap(page.content, 6);
            }
            if (workspaces.length() == 0) page.empty(localized(R.string.create_an_environment_to_link_a_folder));
            if (selected != null) {
                JSONArray processes = array(result, "processes");
                ui.gap(page.content, 8);
                page.section(localized(R.string.ui_processes));
                if (processes.length() == 0) page.empty(localized(R.string.no_process_registered));
                for (int i = 0; i < processes.length(); i++) {
                    JSONObject process = processes.optJSONObject(i);
                    if (process != null) processTile(page, selected, process);
                }
                JSONArray recent = array(result, "activity");
                if (recent.length() > 0) {
                    ui.gap(page.content, 6);
                    page.section(localized(R.string.recent_activity));
                    for (int i = 0; i < Math.min(3, recent.length()); i++) {
                        JSONObject item = recent.optJSONObject(i);
                        if (item != null) auditTile(page, item);
                    }
                }
                page.button(localized(R.string.resource_monitor), () -> metrics(selected));
                page.button(localized(R.string.history_and_audit), () -> {
                    page.push(() -> workspaceOverview(page));
                    audit(page, selected.optString("id"), () -> workspaceOverview(page));
                });
                page.button(localized(R.string.application_preview), () -> preview(page, selected));
                JSONArray connections = array(result, "connections");
                if (connections.length() > 0) {
                    page.section(localized(R.string.connections));
                    for (int i = 0; i < connections.length(); i++) {
                        JSONObject link = connections.optJSONObject(i);
                        if (link != null) page.paragraph(link.optString("url"));
                    }
                }
            }
        });
    }

    private void workspaceAction(Page page, JSONObject selected, int index) {
        String workspace = selected.optString("id");
        if (index == 0) terminalList(page, selected, true);
        else if (index == 1) {
            selectWorkspace(workspace);
            filePath = "";
            owner.host.navigate("files");
        } else if (index == 2) git(page, selected, true);
        else if (index == 3) buildOptions(page, selected);
        else if (index == 4) {
            page.push(() -> workspaceOverview(page));
            runs(page, selected);
        }
        else syncWorktree(selected, () -> workspaceOverview(page));
    }

    private void workspaceForm(Page page, JSONObject existing) {
        owner.request("workspace.overview", json(), response -> {
            JSONArray grants = array(response, "roots");
            JSONObject value = existing == null ? json() : existing;
            EditText name = ui.field(localized(R.string.environment_name), value.optString("name"), false);
            EditText path = ui.field(localized(R.string.relative_folder_or_authorized_path), value.optString("path"), false);
            EditText root = ui.field(localized(R.string.authorized_directory), "", false);
            root.setFocusable(false);
            root.setClickable(true);
            String[] selected = {value.optString("root", grants.optJSONObject(0) == null ? "" : grants.optJSONObject(0).optString("id"))};
            root.setText(rootLabel(grants, selected[0]));
            root.setOnClickListener(view -> {
                ArrayList<String> labels = new ArrayList<>();
                ArrayList<String> ids = new ArrayList<>();
                for (int i = 0; i < grants.length(); i++) {
                    JSONObject grant = grants.optJSONObject(i);
                    if (grant == null) continue;
                    ids.add(grant.optString("id"));
                    labels.add(grant.optString("name", grant.optString("id")) + " · " + grant.optString("path"));
                }
                if (labels.isEmpty()) owner.toast(localized(R.string.no_portfolio_was_granted_by_the_bridge));
                else ui.choose(localized(R.string.authorized_folders), labels.toArray(new String[0]), i -> {
                    selected[0] = ids.get(i);
                    root.setText(rootLabel(grants, selected[0]));
                });
            });
            String[] kinds = {"Android", "Python", "Web", "Escrita", "Audiovisual", "Remoto", "Geral"};
            String[] selectedKind = {value.optString("kind", "Geral")};
            EditText kind = ui.field(localized(R.string.type_of_environment), kind(selectedKind[0]), false);
            kind.setFocusable(false);
            kind.setOnClickListener(view -> {
                String[] labels = java.util.Arrays.stream(kinds).map(OrbitAssistantViewWork::kind).toArray(String[]::new);
                ui.choose(localized(R.string.type_of_environment), labels, i -> {
                    selectedKind[0] = kinds[i];
                    kind.setText(labels[i]);
                });
            });
            if (existing != null) {
                root.setEnabled(false);
                path.setEnabled(false);
            }
            String[] modes = {"observer", "collaborative", "autonomous"};
            String[] labels = {localized(R.string.ui_observer), localized(R.string.ui_collaborative), localized(R.string.autonomous)};
            String[] mode = {value.optString("mode", "observer")};
            EditText permission = ui.field(localized(R.string.permission), state(mode[0]), false);
            permission.setFocusable(false);
            permission.setOnClickListener(view -> ui.choose(localized(R.string.permission), labels, index -> {
                mode[0] = modes[index];
                permission.setText(labels[index]);
            }));
            JSONObject settings = value.optJSONObject("settings");
            EditText battery = ui.field(localized(R.string.minimum_battery), optText(settings, "minBattery"), false);
            EditText heat = ui.field(localized(R.string.maximum_temperature_c), optText(settings, "maxTemperature"), false);
            battery.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
            heat.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
            android.widget.CheckBox create = new android.widget.CheckBox(owner.activity);
            create.setText(localized(R.string.create_folder_if_it_doesn_t_exist));
            create.setVisibility(existing == null ? View.VISIBLE : View.GONE);
            OrbitAssistantSheet dialog = editorDialog(existing == null ? localized(R.string.new_environment) : localized(R.string.edit_environment),
                    form(name, root, path, kind, permission, battery, heat, create), localized(R.string.save));
            dialog.setOnShowListener(shown -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
                if (fieldEmpty(name)) return;
                JSONObject payload = json("name", string(name), "root", selected[0], "path", string(path),
                        "kind", selectedKind[0], "mode", mode[0], "create", create.isChecked());
                if (existing != null) put(payload, "workspace", existing.optString("id"));
                JSONObject limits = json();
                if (!resourceLimit(battery, limits, "minBattery", 100) || !resourceLimit(heat, limits, "maxTemperature", 90)) return;
                put(payload, "settings", limits);
                Runnable submit = () -> owner.request(existing == null ? "workspace.create" : "workspace.update", payload, result -> {
                    dialog.dismiss();
                    JSONObject updated = object(result, "workspace");
                    if (!updated.optString("id").isEmpty()) selectWorkspace(updated.optString("id"));
                    workspaceOverview(page);
                });
                boolean modeChanged = existing != null && !existing.optString("mode").equals(mode[0]);
                if (modeChanged || mode[0].equals("autonomous") || create.isChecked()) {
                    ui.confirm(localized(R.string.save_environment), localized(R.string.permission_2) + state(mode[0]) + (create.isChecked() ? localized(R.string.the_folder_will_be_created_if_necessary) : ""),
                            localized(R.string.save), () -> {
                                put(payload, "confirm", true);
                                submit.run();
                            });
                } else submit.run();
            }));
            dialog.show();
        });
    }

    private String rootLabel(JSONArray grants, String id) {
        for (int i = 0; i < grants.length(); i++) {
            JSONObject grant = grants.optJSONObject(i);
            if (grant != null && grant.optString("id").equals(id)) return grant.optString("path", id);
        }
        return id;
    }

    private boolean resourceLimit(EditText field, JSONObject limits, String key, int maximum) {
        if (string(field).isEmpty()) {
            put(limits, key, JSONObject.NULL);
            return true;
        }
        int number = parseInt(string(field), -1);
        if (number < 0 || number > maximum) {
            field.setError(localized(R.string.use_a_value_from_0_to) + maximum);
            return false;
        }
        put(limits, key, number);
        return true;
    }

    private void terminalList(Page page, JSONObject workspace, boolean deeper) {
        if (deeper) page.push(() -> workspaceOverview(page));
        String id = workspace.optString("id");
        page.heading("Terminal", workspace.optString("name"));
        page.footer(localized(R.string.new_session), () -> ui.ask(localized(R.string.new_session), localized(R.string.name), "Terminal", false,
                name -> owner.request("workspace.terminal.start", json("workspace", id, "name", name), result -> {
                    page.push(() -> terminalList(page, workspace, false));
                    terminal(page, object(result, "process"), workspace);
                })));
        page.load("workspace.terminal.list", json("workspace", id), result -> {
            JSONArray processes = result.optJSONArray("processes");
            if (processes == null) processes = array(result, "items");
            for (int i = 0; i < processes.length(); i++) {
                JSONObject process = processes.optJSONObject(i);
                if (process != null) processTile(page, workspace, process);
            }
            if (processes.length() == 0) page.empty(localized(R.string.no_active_sessions));
        });
    }

    private void processTile(Page page, JSONObject workspace, JSONObject process) {
        String kind = process.optString("kind");
        String name = process.optString("name", process.optString("title", kind.isEmpty() ? localized(R.string.session) : kind(kind)));
        String processState = optText(process, "state");
        if (processState.isEmpty()) processState = optText(process, "status");
        ui.add(page.content, ui.tile("terminal", name, state(processState), "", BLUE, () -> {
            page.push(() -> workspaceOverview(page));
            terminal(page, process, workspace);
        }), MATCH, WRAP);
        ui.gap(page.content, 6);
    }

    private void terminal(Page page, JSONObject process, JSONObject workspace) {
        String id = process.optString("id");
        if (id.isEmpty()) {
            owner.toast(localized(R.string.the_process_did_not_provide_its_identifier));
            return;
        }
        String kind = process.optString("kind", "terminal");
        boolean terminal = kind.equals("terminal");
        boolean interactive = terminal || kind.equals("build");
        page.heading(process.optString("name", kind(kind)), workspace.optString("name"));
        page.noFooter();
        LinearLayout panel = ui.boxed(10);
        TextView status = ui.text("", 11, GREEN);
        ui.add(panel, status, MATCH, WRAP);
        TextView output = ui.text("", 12, TEXT);
        output.setTypeface(Typeface.MONOSPACE);
        output.setTextIsSelectable(true);
        output.setMinHeight(ui.dp(210));
        output.setPadding(ui.dp(1), ui.dp(10), ui.dp(1), ui.dp(3));
        ui.add(panel, output, MATCH, WRAP);
        ui.add(page.content, panel, MATCH, WRAP);
        ui.gap(page.content, 8);
        TextView stop = ui.button(localized(R.string.ui_stop_process), () -> ui.confirm(localized(R.string.ui_stop_process),
                localized(R.string.the_process_will_close_and_your_history), "Interromper",
                () -> owner.request("workspace.terminal.stop", json("id", id), result -> owner.toast(localized(R.string.process_interrupted)))));
        ui.add(page.content, stop, MATCH, 44);
        final EditText input = ui.field(localized(R.string.ui_command), "", false);
        if (terminal) {
            page.button(localized(R.string.rename_session), () -> ui.ask(localized(R.string.rename_session), localized(R.string.name), process.optString("name"), false,
                    name -> owner.request("workspace.terminal.rename", json("id", id, "name", name),
                            result -> terminal(page, object(result, "process"), workspace))));
        }
        if (interactive) {
            LinearLayout editor = ui.row();
            if (!terminal) {
                input.setHint(localized(R.string.input_requested_by_the_build));
                input.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
            }
            ui.flex(editor, input);
            ui.add(editor, ui.iconButton("send", localized(R.string.ui_run_command), 18, () -> {
                String command = string(input);
                if (!command.isEmpty()) owner.request("workspace.terminal.input", json("id", id, "input", command + "\n"), result -> input.setText(""));
            }), 45, 48);
            ui.add(page.content, editor, MATCH, 52);
        }
        final long revision = page.revision;
        page.shell.post(new Runnable() {
            String cursor = "0";
            StringBuilder logs = new StringBuilder();
            int failures;

            @Override public void run() {
                if (active != page || revision != page.revision || owner.activity.isDestroyed()) return;
                if (!page.shell.isAttachedToWindow()) {
                    page.shell.postDelayed(this, 250);
                    return;
                }
                owner.request("workspace.terminal.poll", json("id", id, "cursor", cursor), data -> {
                    if (active != page || revision != page.revision) return;
                    failures = 0;
                    JSONObject updated = object(data, "process");
                    String text = data.optString("output");
                    if (!text.isEmpty()) {
                        logs.append(text);
                        if (logs.length() > 100000) logs.delete(0, logs.length() - 100000);
                        output.setText(logs);
                    }
                    cursor = data.optString("cursor", cursor);
                    String state = optText(updated, "state");
                    if (state.isEmpty()) state = optText(updated, "status");
                    status.setText(state(state));
                    status.setTextColor(GREEN);
                    boolean stopped = data.optBoolean("done") || isStopped(state);
                    stop.setEnabled(!stopped);
                    input.setEnabled(!stopped);
                    if (!stopped) page.shell.postDelayed(this, 1600);
                    else if (updated.optJSONArray("artifacts") != null) {
                        JSONArray artifacts = updated.optJSONArray("artifacts");
                        for (int i = 0; i < artifacts.length(); i++) {
                            JSONObject artifact = artifacts.optJSONObject(i);
                            if (artifact == null) continue;
                            String artifactId = optText(artifact, "id");
                            String path = optText(artifact, "path");
                            if (artifactId.isEmpty() && path.isEmpty()) continue;
                            page.button(localized(R.string.open) + artifact.optString("name", "artefato"),
                                    () -> openArtifact(workspace.optString("id"), artifactId, path));
                        }
                    }
                }, error -> {
                    if (active != page || revision != page.revision) return;
                    status.setText(error);
                    status.setTextColor(ROSE);
                    if (++failures < 3) page.shell.postDelayed(this, 2500);
                    else stop.setEnabled(false);
                });
            }
        });
    }

    private boolean isStopped(String status) {
        return status.equals("exited") || status.equals("stopped") || status.equals("failed") ||
                status.equals("cancelled") || status.equals("finished") || status.equals("completed") ||
                status.equals("succeeded") || status.equals("interrupted") || status.equals("canceled");
    }

    private void runs(Page page, JSONObject workspace) {
        String id = workspace.optString("id");
        page.heading(localized(R.string.run_applications), workspace.optString("name"));
        page.footer(localized(R.string.new_process), () -> processStart(page, workspace));
        page.load("workspace.run.list", json("workspace", id, "kind", "run"), result -> {
            JSONArray entries = array(result, "processes");
            int count = 0;
            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.optJSONObject(i);
                if (entry == null || !"run".equals(entry.optString("kind"))) continue;
                count++;
                ui.add(page.content, ui.tile("play", entry.optString("name"), state(entry.optString("status")),
                        ui.time(entry.optLong("started")), BLUE, () -> {
                            page.push(() -> runs(page, workspace));
                            terminal(page, entry, workspace);
                        }), MATCH, WRAP);
                ui.gap(page.content, 6);
            }
            if (count == 0) page.empty(localized(R.string.no_applications_registered));
            page.button(localized(R.string.refresh), () -> runs(page, workspace));
        });
    }

    private void processStart(Page page, JSONObject workspace) {
        String id = workspace.optString("id");
        String label = localized(R.string.run_application);
        EditText name = ui.field(localized(R.string.application_name), "", false);
        EditText command = ui.field(localized(R.string.ui_command_in_workspace) + workspace.optString("name"), "", false);
        EditText portField = ui.field(localized(R.string.preview_port_optional), "", false);
        portField.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        OrbitAssistantSheet dialog = editorDialog(label, form(name, command, portField), localized(R.string.ui_review));
        dialog.setOnShowListener(dial -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            if (fieldEmpty(name) || fieldEmpty(command)) return;
            int port = string(portField).isEmpty() ? 0 : parseInt(string(portField), -1);
            if (port < 0 || port > 65535) {
                portField.setError(localized(R.string.enter_a_port_from_1_to_65535));
                return;
            }
            JSONObject payload = json("workspace", id, "name", string(name), "command", string(command), "confirm", true);
            if (port > 0) put(payload, "port", port);
            ui.confirm(label, localized(R.string.ui_run_in_termux_n_n) + string(command), localized(R.string.ui_run),
                    () -> owner.request("workspace.run.start", payload, result -> {
                        dialog.dismiss();
                        page.push(() -> runs(page, workspace));
                        terminal(page, object(result, "process"), workspace);
                    }));
        }));
        dialog.show();
    }

    private void buildOptions(Page page, JSONObject workspace) {
        String id = workspace.optString("id");
        if (id.isEmpty()) return;
        page.push(() -> workspaceOverview(page));
        buildHistory(page, workspace);
    }

    private void buildHistory(Page page, JSONObject workspace) {
        String id = workspace.optString("id");
        page.heading("Build", workspace.optString("name"));
        page.footer(localized(R.string.compile_project), () -> startRecipe(page, workspace, false));
        page.load("workspace.build.list", json("workspace", id), result -> {
            JSONArray items = result.has("builds") ? array(result, "builds") : array(result, "processes");
            if (items.length() == 0) page.empty(localized(R.string.no_builds_registered));
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item == null) continue;
                ui.add(page.content, ui.tile("box", item.optString("name", "Build"), state(item.optString("status")), "", BLUE, () -> {
                    page.push(() -> buildHistory(page, workspace));
                    terminal(page, item, workspace);
                }), MATCH, WRAP);
                ui.gap(page.content, 6);
            }
            page.button(localized(R.string.ui_run_tests), () -> startRecipe(page, workspace, true));
            page.button(localized(R.string.refresh), () -> buildHistory(page, workspace));
        });
    }

    private void startRecipe(Page page, JSONObject workspace, boolean tests) {
        String label = tests ? localized(R.string.ui_run_tests) : localized(R.string.compile_project);
        ui.confirm(label, localized(R.string.use_the_configuration_found_in_the_environment) + workspace.optString("name") + "?", localized(R.string.ui_run),
                () -> owner.request(tests ? "workspace.test.start" : "workspace.build.start",
                        json("workspace", workspace.optString("id"), "confirm", true), result -> {
                            page.push(() -> buildHistory(page, workspace));
                            terminal(page, object(result, "process"), workspace);
                        }));
    }

    private void git(Page page, JSONObject workspace, boolean deeper) {
        String id = workspace.optString("id");
        if (deeper) page.push(() -> workspaceOverview(page));
        page.heading("Git", workspace.optString("name"));
        page.noFooter();
        page.load("workspace.git.status", json("workspace", id), result -> {
            page.section(localized(R.string.current_branch));
            page.paragraph(result.optString("branch", localized(R.string.no_branch)));
            JSONArray changes = array(result, "changes");
            page.section(localized(R.string.changes_2));
            for (int i = 0; i < changes.length(); i++) {
                JSONObject change = changes.optJSONObject(i);
                String path = change == null ? changes.optString(i) : change.optString("path");
                if (path.isEmpty()) continue;
                ui.add(page.content, ui.tile("file", path, change == null ? "" : change.optString("status"),
                        "", BLUE, () -> owner.request("workspace.git.diff", json("workspace", id, "path", path),
                                diff -> ui.detail("Diff · " + path, diff.optString("diff", localized(R.string.no_changes_to_the_file))))), MATCH, WRAP);
                ui.gap(page.content, 6);
            }
            if (changes.length() == 0) page.empty(localized(R.string.no_changes_pending));
            JSONArray commits = array(result, "commits");
            page.section(localized(R.string.ui_recent_commits));
            for (int i = 0; i < Math.min(8, commits.length()); i++) {
                JSONObject commit = commits.optJSONObject(i);
                if (commit == null) page.paragraph(commits.optString(i));
                else {
                    String hash = optText(commit, "id");
                    if (hash.isEmpty()) hash = optText(commit, "hash");
                    page.paragraph(hash + "  " + commit.optString("message", commit.optString("subject")));
                }
            }
            page.button(localized(R.string.new_branch_2), () -> ui.ask(localized(R.string.new_branch_2), localized(R.string.branch_name), "", false, name ->
                    ui.confirm(localized(R.string.create_branch), localized(R.string.create_and_open_the_branch) + name + "?", localized(R.string.create),
                            () -> owner.request("workspace.git.branch", json("workspace", id, "name", name, "checkout", true, "confirm", true),
                                    answer -> git(page, workspace, false)))));
            page.button(localized(R.string.ui_prepare_commit), () -> gitCommit(page, workspace, changes));
            page.button(localized(R.string.ui_sync_git), () -> syncWorktree(workspace, () -> git(page, workspace, false)));
        });
    }

    private void gitCommit(Page page, JSONObject workspace, JSONArray changes) {
        ArrayList<String> names = new ArrayList<>();
        for (int i = 0; i < changes.length(); i++) {
            JSONObject change = changes.optJSONObject(i);
            String path = change == null ? changes.optString(i) : change.optString("path");
            if (!path.isEmpty()) names.add(path);
        }
        if (names.isEmpty()) {
            owner.toast(localized(R.string.no_files_available_for_commit));
            return;
        }
        boolean[] selected = new boolean[names.size()];
        new OrbitAssistantSheet.Builder(ui).setTitle(localized(R.string.commit_files))
                .setMultiChoiceItems(names.toArray(new String[0]), selected, (dialog, index, checked) -> selected[index] = checked)
                .setNegativeButton(localized(R.string.cancel), null).setPositiveButton(localized(R.string.continue_action), (dialog, button) -> {
                    JSONArray paths = new JSONArray();
                    for (int i = 0; i < selected.length; i++) if (selected[i]) paths.put(names.get(i));
                    if (paths.length() == 0) {
                        owner.toast(localized(R.string.select_at_least_one_file));
                        return;
                    }
                    ui.ask(localized(R.string.commit_message), localized(R.string.description_of_changes), "", false, message ->
                            owner.request("workspace.git.commit", json("workspace", workspace.optString("id"), "message", message,
                                    "paths", paths, "confirm", true), result -> git(page, workspace, false)));
                }).show();
    }

    private void syncWorktree(JSONObject workspace, Runnable done) {
        ui.confirm(localized(R.string.ui_sync_git), localized(R.string.query_and_synchronize_the_remote_repository_of), localized(R.string.ui_sync),
                () -> owner.request("workspace.git.sync", json("workspace", workspace.optString("id"), "confirm", true), result -> {
                    owner.toast(localized(R.string.sync_completed));
                    done.run();
                }));
    }

    private void metrics(JSONObject workspace) {
        owner.request("workspace.metrics", json("workspace", workspace.optString("id")), result -> {
            JSONObject metrics = object(result, "metrics");
            JSONObject storage = object(metrics, "storage");
            JSONObject memory = object(metrics, "ram");
            StringBuilder summary = new StringBuilder(localized(R.string.free_storage)).append(size(storage.optLong("free")))
                    .append(" de ").append(size(storage.optLong("total")));
            if (memory.optLong("total") > 0) summary.append(localized(R.string.navailable_memory))
                    .append(size(memory.optLong("available", memory.optLong("free")))).append(" de ").append(size(memory.optLong("total")));
            if (metrics.optJSONArray("load") != null) summary.append(localized(R.string.nsystem_load)).append(metrics.optJSONArray("load"));
            JSONObject battery = metrics.optJSONObject("battery");
            if (battery != null && !battery.isNull("percent")) summary.append("\nBateria · ").append(battery.optString("percent")).append("%");
            if (battery != null && !battery.isNull("temperature")) summary.append("\nTemperatura · ").append(battery.optString("temperature")).append(" °C");
            ui.detail(localized(R.string.resource_monitor), summary);
        });
    }

    private void audit(Page page, String workspace, Runnable refresh) {
        page.heading(localized(R.string.history_and_audit), localized(R.string.changes_recorded_in_this_environment));
        page.noFooter();
        page.load("workspace.audit", json("workspace", workspace), result -> {
            JSONArray entries = result.optJSONArray("activity");
            if (entries == null) entries = result.optJSONArray("entries");
            if (entries == null) entries = array(result, "items");
            for (int i = 0; i < entries.length(); i++) {
                JSONObject item = entries.optJSONObject(i);
                if (item != null) auditTile(page, item);
            }
            if (entries.length() == 0) page.empty(localized(R.string.no_changes_audited));
            page.button(localized(R.string.refresh), () -> audit(page, workspace, refresh));
        });
    }

    private void auditTile(Page page, JSONObject item) {
        String title = item.optString("title", item.optString("action", localized(R.string.change)));
        JSONObject body = item.optJSONObject("details");
        String details = item.optString("detail", item.optString("path"));
        if (details.isEmpty() && body != null) details = body.optString("path", body.toString());
        String actor = item.optString("actor");
        String subtitle = actor.isEmpty() ? details : (actor.equals("user") ? localized(R.string.you) : "Órbita") + " · " + details;
        ui.add(page.content, ui.tile("clock", title, subtitle, ui.ago(item.optLong("created_at", item.optLong("created"))), LILAC,
                () -> ui.detail(title, subtitle)), MATCH, WRAP);
        ui.gap(page.content, 6);
    }

    private void preview(Page page, JSONObject workspace) {
        ui.ask(localized(R.string.application_preview), localized(R.string.application_local_port), "", false, value -> {
            int port = parseInt(value, 0);
            if (port < 1 || port > 65535) {
                owner.toast(localized(R.string.enter_a_valid_port));
                return;
            }
            owner.request("workspace.preview", json("workspace", workspace.optString("id"), "port", port), result -> {
                String url = result.optString("url");
                android.net.Uri address = android.net.Uri.parse(url);
                if (!("http".equals(address.getScheme()) || "https".equals(address.getScheme()))
                        || !("localhost".equals(address.getHost()) || "127.0.0.1".equals(address.getHost()))) {
                    owner.toast(localized(R.string.the_preview_needs_to_point_to_a));
                    return;
                }
                page.push(() -> workspaceOverview(page));
                page.heading(localized(R.string.application_preview), url);
                page.noFooter();
                android.webkit.WebView web = new android.webkit.WebView(owner.activity);
                page.preview = web;
                web.getSettings().setAllowFileAccess(false);
                web.getSettings().setAllowContentAccess(false);
                web.getSettings().setJavaScriptEnabled(true);
                web.setWebViewClient(new android.webkit.WebViewClient() {
                    @Override public boolean shouldOverrideUrlLoading(android.webkit.WebView view, android.webkit.WebResourceRequest request) {
                        android.net.Uri target = request.getUrl();
                        return !address.getScheme().equals(target.getScheme()) || !address.getHost().equals(target.getHost()) || address.getPort() != target.getPort();
                    }
                });
                ArrayList<String> console = new ArrayList<>();
                web.setWebChromeClient(new android.webkit.WebChromeClient() {
                    @Override public boolean onConsoleMessage(android.webkit.ConsoleMessage message) {
                        if (console.size() == 200) console.remove(0);
                        console.add(message.messageLevel() + " · " + message.message());
                        return true;
                    }
                });
                page.button(localized(R.string.update_preview), web::reload);
                page.button("Console", () -> ui.detail("Console", console.isEmpty() ? localized(R.string.no_messages) : android.text.TextUtils.join("\n", console)));
                ui.add(page.content, web, MATCH, 470);
                web.loadUrl(url);
            });
        });
    }

    private void browse(Page page, String path) {
        filePath = path;
        page.heading(localized(R.string.files_2), path.isEmpty() ? localized(R.string.your_files_organized_by_orbita) : path);
        page.footer(localized(R.string.folder_options), () -> directoryActions(page, path));
        if (path.isEmpty()) {
            page.load("workspace.overview", selectionPayload(), data -> {
                JSONObject selected = select(array(data, "workspaces"));
                JSONObject metrics = data.optJSONObject("metrics");
                renderFileFilters(page, path);
                if (selected == null) {
                    page.empty(localized(R.string.link_an_authorized_folder_in_workspace));
                    page.button(localized(R.string.open_workspace), () -> owner.host.navigate("workspace"));
                    return;
                }
                if (fileFilter == 0) {
                    JSONArray workspaces = array(data, "workspaces");
                    fileCategory(page, localized(R.string.projects), localized(R.string.folders_linked_to_projects), "folder", LILAC,
                            () -> owner.host.navigate("projects"));
                    fileCategory(page, "Workspace", selected.optString("name"), "layers", LILAC,
                            () -> chooseWorkspace(localized(R.string.ui_workspaces), true, item -> browse(page, "")));
                    categoryFor(page, workspaces, "Downloads", "download", BLUE, "download");
                    categoryFor(page, workspaces, localized(R.string.ui_documents), "file", LILAC, "document");
                    categoryFor(page, workspaces, localized(R.string.media), "photos", BLUE, "media", "picture", "dcim", "music", "movie", "foto");
                    fileCategory(page, "Backups", localized(R.string.preserved_versions), "box", LILAC,
                            () -> openVersions(page, "", false));
                    fileCategory(page, localized(R.string.ui_trash), localized(R.string.items_that_can_be_restored), "trash", ROSE,
                            () -> openVersions(page, "", true));
                    ui.add(page.content, storageCard(localized(R.string.storage), "", metrics, () -> metrics(selected)), MATCH, WRAP);
                    ui.gap(page.content, 16);
                    page.section(selected.optString("name", localized(R.string.environment_files)));
                }
                loadFileEntries(page, path, selected.optString("id"), false);
            });
        } else {
            renderFileFilters(page, path);
            loadFileEntries(page, path, workspaceId, true);
        }
    }

    private void renderFileFilters(Page page, String path) {
        ui.add(page.content, filters(new String[]{localized(R.string.ui_all), localized(R.string.ui_recent), "☆ Favoritos"}, fileFilter, choice -> {
            fileFilter = choice;
            browse(page, path);
        }), MATCH, 44);
        ui.gap(page.content, 7);
    }

    private void categoryFor(Page page, JSONArray choices, String label, String icon, int color, String... terms) {
        ArrayList<JSONObject> matching = new ArrayList<>();
        for (int i = 0; i < choices.length(); i++) {
            JSONObject item = choices.optJSONObject(i);
            if (item == null) continue;
            String check = (item.optString("name") + " " + item.optString("absolutePath")).toLowerCase(Locale.ROOT);
            for (String term : terms) {
                if (check.contains(term)) {
                    matching.add(item);
                    break;
                }
            }
        }
        fileCategory(page, label, matching.isEmpty() ? localized(R.string.link_authorized_folder) : matching.get(0).optString("name"), icon, color, () -> {
            if (matching.isEmpty()) {
                chooseWorkspace(localized(R.string.choose_environment_for) + label, true, item -> browse(page, ""));
            } else {
                selectWorkspace(matching.get(0).optString("id"));
                browse(page, "");
                if (label.equals("Downloads")) listDownloads(page);
            }
        });
    }

    private void fileCategory(Page page, String title, String caption, String glyph, int color, Runnable action) {
        ui.add(page.content, ui.tile(glyph, title, caption, "", color, action), MATCH, WRAP);
        ui.gap(page.content, 6);
    }

    private void loadFileEntries(Page page, String path, String workspace, boolean showLoading) {
        String filter = fileFilter == 1 ? "recent" : (fileFilter == 2 ? "favorites" : "");
        JSONObject input = json("path", path, "limit", 300);
        if (!workspace.isEmpty()) put(input, "workspace", workspace);
        if (!filter.isEmpty()) put(input, "filter", filter);
        Consumer<JSONObject> render = data -> {
            JSONArray entries = array(data, "entries");
            if (entries.length() == 0) page.empty(fileFilter == 2 ? localized(R.string.no_favorite_files) : localized(R.string.no_files_found));
            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.optJSONObject(i);
                if (entry != null) fileTile(page, entry, path);
            }
            if (data.optBoolean("truncated")) page.paragraph(localized(R.string.the_list_was_limited_use_search_to));
        };
        if (showLoading) {
            long revision = page.revision;
            TextView loading = ui.text(localized(R.string.loading_files), 12, MUTED);
            ui.add(page.content, loading, MATCH, 48);
            owner.request("files.list", input, data -> {
                if (page.revision != revision || active != page) return;
                page.content.removeView(loading);
                render.accept(data);
            }, error -> {
                if (page.revision == revision && active == page) loading.setText(error);
            });
        } else {
            long revision = page.revision;
            owner.request("files.list", input, data -> {
                if (active == page && page.revision == revision) render.accept(data);
            }, error -> {
                if (active == page && page.revision == revision) page.empty(error);
            });
        }
    }

    private void fileTile(Page page, JSONObject entry, String currentPath) {
        String name = entry.optString("name");
        String path = entry.optString("path");
        boolean directory = entry.optString("kind").equals("directory");
        String detail = directory ? localized(R.string.folder_2) : size(entry.optLong("size"));
        if (entry.optLong("modified") > 0) detail += "  ·  " + ui.ago(entry.optLong("modified"));
        String star = entry.optBoolean("favorite") ? "★" : "";
        LinearLayout row = ui.row();
        ui.flex(row, ui.tile(directory ? "folder" : fileGlyph(name), name, detail, star, directory ? LILAC : BLUE, () -> {
            if (directory) {
                page.push(() -> browse(page, currentPath));
                fileFilter = 0;
                browse(page, path);
            } else {
                openFile(page, entry, currentPath);
            }
        }));
        ui.add(row, ui.iconButton("dots", localized(R.string.options) + name, 15, () -> fileActions(page, entry, currentPath)), 32, 46);
        ui.add(page.content, row, MATCH, WRAP);
        ui.gap(page.content, 6);
    }

    private String fileGlyph(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.matches(".*\\.(png|webp|jpe?g|gif|heic)$")) return "photos";
        if (lower.matches(".*\\.(mp4|mkv|webm)$")) return "camera";
        if (lower.matches(".*\\.(mp3|wav|ogg|flac|m4a)$")) return "music";
        if (archiveName(lower) || lower.endsWith(".apk")) return "box";
        return "file";
    }

    private boolean archiveName(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".zip") || lower.endsWith(".tar") || lower.endsWith(".tar.gz") || lower.endsWith(".tgz");
    }

    private JSONObject selectionPayload() {
        return workspaceId.isEmpty() ? json() : json("workspace", workspaceId);
    }

    private JSONObject fileInput(String path) {
        return put(selectionPayload(), "path", path);
    }

    private void searchFiles() {
        Page page = active;
        if (page == null) return;
        String path = filePath;
        ui.ask(localized(R.string.search_files), localized(R.string.name_subject_or_excerpt_of_the_document), "", false, query -> {
            page.push(() -> browse(page, path));
            page.heading(localized(R.string.search_2), query);
            page.noFooter();
            JSONObject input = put(fileInput(path), "query", query);
            put(input, "content", true);
            page.load("files.search", input, result -> {
                JSONArray entries = array(result, "entries");
                if (entries.length() == 0) page.empty(localized(R.string.no_files_found));
                for (int i = 0; i < entries.length(); i++) {
                    JSONObject entry = entries.optJSONObject(i);
                    if (entry != null) fileTile(page, entry, path);
                }
            });
        });
    }

    private void openFile(Page page, JSONObject entry, String currentPath) {
        String path = entry.optString("path");
        if (archiveName(path)) {
            showArchive(page, entry, currentPath);
            return;
        }
        page.push(() -> browse(page, currentPath));
        page.heading(entry.optString("name"), path);
        page.noFooter();
        page.load("files.read", fileInput(path), result -> {
            String text = result.isNull("text") ? null : result.optString("text", null);
            if (text == null) {
                page.paragraph(localized(R.string.external_preview_available_for_supported_files));
                page.button(localized(R.string.open_on_android), () -> attachment(path, false));
                page.button(localized(R.string.share), () -> attachment(path, true));
                page.button(localized(R.string.ui_details), () -> fileDetails(object(result, "entry")));
            } else {
                TextView preview = ui.text(text.isEmpty() ? localized(R.string.empty_file) : text, 13, TEXT);
                preview.setTextIsSelectable(true);
                preview.setTypeface(Typeface.MONOSPACE);
                preview.setLineSpacing(ui.dp(2), 1);
                ui.padding(preview, 12, 12);
                preview.setBackground(ui.background(SURFACE, 15, 0x12ffffff));
                ui.add(page.content, preview, MATCH, WRAP);
                ui.gap(page.content, 12);
                if (result.optBoolean("editable")) {
                    page.footer(localized(R.string.edit_file), () -> editFile(page, path, text, result.optString("version"), () -> {
                        page.pop();
                        openFile(page, entry, currentPath);
                    }));
                }
                page.button(localized(R.string.chat_about_this_file), () -> discussFile(path, text));
                page.button(localized(R.string.share), () -> attachment(path, true));
                page.button(localized(R.string.version_history), () -> {
                    page.push(() -> {
                        page.pop();
                        openFile(page, entry, currentPath);
                    });
                    versions(page, path, false);
                });
            }
        });
    }

    private void discussFile(String path, String text) {
        if (text == null || text.isEmpty()) {
            owner.toast(localized(R.string.no_text_content_available));
            return;
        }
        String excerpt = text.length() > 12000 ? text.substring(0, 12000) : text;
        ui.confirm(localized(R.string.chat_about_the_file), localized(R.string.add_a_preview_of_up_to_12), localized(R.string.open_conversation), () -> {
            owner.prepareChat(localized(R.string.about_the_file) + path + ":\n\n" + excerpt + "\n\n");
        });
    }

    private void fileDetails(JSONObject entry) {
        String details = entry.optString("path") + "\n\n" + size(entry.optLong("size"));
        if (entry.optLong("modified") > 0) details += "\nModificado " + ui.ago(entry.optLong("modified"));
        ui.detail(entry.optString("name", localized(R.string.ui_details)), details);
    }

    private void editFile(Page page, String path, String initial, String version, Runnable onDone) {
        EditText field = ui.field(localized(R.string.file_contents), initial, true);
        field.setTypeface(Typeface.MONOSPACE);
        ScrollView scroller = ui.scroll();
        scroller.addView(form(field));
        OrbitAssistantSheet dialog = new OrbitAssistantSheet.Builder(ui).setTitle(path).setView(scroller)
                .setNegativeButton(localized(R.string.cancel), null).setNeutralButton(localized(R.string.ask_the_ai), null)
                .setPositiveButton(localized(R.string.ui_review), null).create();
        dialog.setOnShowListener(dial -> {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(view -> {
                int start = Math.max(0, field.getSelectionStart());
                int end = Math.max(0, field.getSelectionEnd());
                String text = field.getText().toString();
                String selected = start != end ? text.substring(Math.min(start, end), Math.max(start, end)) : text;
                dialog.dismiss();
                discussFile(path, selected);
            });
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
                String proposed = field.getText().toString();
                JSONObject payload = fileInput(path);
                put(payload, "text", proposed);
                put(payload, "expected_version", version);
                view.setEnabled(false);
                owner.request("files.review", payload, answer -> {
                    view.setEnabled(true);
                    if (!dialog.isShowing()) return;
                    String diff = answer.optString("diff");
                    if (!answer.optBoolean("changed") && !version.isEmpty()) {
                        owner.toast(localized(R.string.the_content_is_the_same_as_the));
                        return;
                    }
                    String message = diff.isEmpty()
                            ? (answer.optBoolean("truncated") ? localized(R.string.diff_preview_unavailable_for_this_size) : localized(R.string.new_empty_file))
                            : diff;
                    if (answer.optBoolean("truncated") && !diff.isEmpty()) message += localized(R.string.n_npartial_preview);
                    LinearLayout review = ui.column();
                    ui.padding(review, 20, 13);
                    ScrollView preview = ui.scroll();
                    TextView patch = ui.text(message, 13, TEXT);
                    patch.setTypeface(Typeface.MONOSPACE);
                    patch.setTextIsSelectable(true);
                    preview.addView(patch);
                    ui.add(review, preview, MATCH, 280);
                    new OrbitAssistantSheet.Builder(ui).setTitle(localized(R.string.review_changes)).setView(review)
                            .setNegativeButton(localized(R.string.back), null).setPositiveButton(localized(R.string.save), (question, which) -> {
                                put(payload, "confirm", true);
                                owner.request("files.write", payload, saved -> {
                                    dialog.dismiss();
                                    if (active == page) onDone.run();
                                });
                            }).show();
                }, error -> {
                    view.setEnabled(true);
                    owner.toast(error);
                });
            });
        });
        dialog.show();
    }

    private void fileActions(Page page, JSONObject entry, String currentPath) {
        String path = entry.optString("path");
        String name = entry.optString("name");
        boolean directory = entry.optString("kind").equals("directory");
        ArrayList<String> options = new ArrayList<>();
        ArrayList<Runnable> actions = new ArrayList<>();
        addChoice(options, actions, localized(R.string.ui_details), () -> fileDetails(entry));
        if (!directory) {
            addChoice(options, actions, localized(R.string.open_on_android), () -> attachment(path, false));
            addChoice(options, actions, localized(R.string.share), () -> attachment(path, true));
            addChoice(options, actions, localized(R.string.chat_about_the_file), () -> owner.request("files.read", fileInput(path),
                    data -> discussFile(path, data.isNull("text") ? null : data.optString("text"))));
        }
        addChoice(options, actions, entry.optBoolean("favorite") ? localized(R.string.ui_remove_from_favorites) : localized(R.string.ui_add_to_favorites), () ->
                owner.request("files.favorite", put(fileInput(path), "favorite", !entry.optBoolean("favorite")),
                        answer -> browse(page, currentPath)));
        addChoice(options, actions, localized(R.string.rename), () -> ui.ask(localized(R.string.rename), localized(R.string.new_name), name, false, replacement ->
                changeFile(page, currentPath, "files.rename", put(fileInput(path), "name", replacement), localized(R.string.rename), path + " → " + replacement)));
        addChoice(options, actions, localized(R.string.ui_move), () -> ui.ask(localized(R.string.ui_move), localized(R.string.new_relative_path_including_name), path, false, destination ->
                changeFile(page, currentPath, "files.move", put(fileInput(path), "destination", destination), localized(R.string.ui_move), path + " → " + destination)));
        addChoice(options, actions, localized(R.string.copy), () -> ui.ask(localized(R.string.copy), localized(R.string.new_relative_path_including_name), path, false, destination ->
                changeFile(page, currentPath, "files.copy", put(fileInput(path), "destination", destination), localized(R.string.copy), path + " → " + destination)));
        addChoice(options, actions, localized(R.string.compress_in_zip), () -> archiveSelection(page, currentPath, path));
        if (archiveName(name)) addChoice(options, actions, localized(R.string.ui_extract), () -> extract(page, path, currentPath));
        addChoice(options, actions, localized(R.string.version_history), () -> openVersions(page, path, false));
        addChoice(options, actions, localized(R.string.send_to_trash), () -> changeFile(page, currentPath, "files.trash", fileInput(path),
                localized(R.string.send_to_trash_2), localized(R.string.ui_move_2) + name + localized(R.string.to_the_trash_you_can_restore_later)));
        ui.choose(name, options.toArray(new String[0]), position -> actions.get(position).run());
    }

    private void changeFile(Page page, String currentPath, String action, JSONObject input, String title, String detail) {
        ui.confirm(title, detail, title, () -> owner.request(action, put(input, "confirm", true), data -> {
            owner.refreshHome();
            if (active == page) browse(page, currentPath);
        }));
    }

    private void directoryActions(Page page, String path) {
        String[] labels = {localized(R.string.new_folder), localized(R.string.new_file), localized(R.string.organize_folder), localized(R.string.ui_find_duplicates), localized(R.string.ui_archive_items),
                localized(R.string.versions_and_backups), localized(R.string.ui_trash), "Downloads", localized(R.string.automatic_rules), localized(R.string.permissions_for_this_folder), localized(R.string.ui_switch_workspace)};
        ui.choose(localized(R.string.files_2), labels, index -> {
            switch (index) {
                case 0: ui.ask(localized(R.string.new_folder), localized(R.string.name), "", false, name -> owner.request("files.mkdir",
                        fileInput(join(path, name)), result -> browse(page, path))); break;
                case 1: ui.ask(localized(R.string.new_file), localized(R.string.name_with_extension), "", false, name ->
                        editFile(page, join(path, name), "", "", () -> browse(page, path))); break;
                case 2: organize(page, path); break;
                case 3: cleanup(page, path); break;
                case 4: archiveSelection(page, path, ""); break;
                case 5: openVersions(page, "", false); break;
                case 6: openVersions(page, "", true); break;
                case 7: listDownloads(page); break;
                case 8: rules(page, path, true); break;
                case 9: permissions(page, path, true); break;
                default: chooseWorkspace(localized(R.string.choose_environment), true, item -> browse(page, ""));
            }
        });
    }

    private void organize(Page page, String path) {
        owner.request("files.plan", fileInput(path), result -> {
            JSONArray moves = array(result, "moves");
            ArrayList<String> labels = new ArrayList<>();
            ArrayList<String> paths = new ArrayList<>();
            int conflicts = 0;
            for (int i = 0; i < moves.length(); i++) {
                JSONObject move = moves.optJSONObject(i);
                if (move == null) continue;
                if (move.optBoolean("conflict")) {
                    conflicts++;
                    continue;
                }
                paths.add(move.optString("path"));
                labels.add(move.optString("path") + " → " + move.optString("destination"));
            }
            chooseMultiple(conflicts == 0 ? localized(R.string.review_organization) : localized(R.string.review_organization_2) + conflicts + " conflito(s)",
                    labels, paths, selected -> changeFile(page, path, "files.organize", put(fileInput(path), "paths", selected),
                            localized(R.string.ui_organize), localized(R.string.ui_move_2) + selected.length() + localized(R.string.file_s_for_the_selected_destinations)));
        });
    }

    private void cleanup(Page page, String path) {
        page.push(() -> browse(page, path));
        page.heading(localized(R.string.ui_smart_cleanup), localized(R.string.individually_select_what_can_go_in_the));
        page.noFooter();
        page.load("files.cleanup", fileInput(path), result -> {
            JSONArray groups = array(result, "duplicates");
            for (int i = 0; i < groups.length(); i++) {
                JSONArray group = groups.optJSONArray(i);
                if (group == null) continue;
                page.section(localized(R.string.identical_files));
                for (int j = 0; j < group.length(); j++) {
                    JSONObject entry = group.optJSONObject(j);
                    if (entry != null) cleanupEntry(page, entry, path);
                }
            }
            JSONArray incomplete = array(result, "suggestions");
            if (incomplete.length() > 0) page.section(localized(R.string.ui_possibly_incomplete_downloads));
            for (int i = 0; i < incomplete.length(); i++) {
                JSONObject entry = incomplete.optJSONObject(i);
                if (entry != null) cleanupEntry(page, entry, path);
            }
            if (groups.length() == 0 && incomplete.length() == 0) page.empty(localized(R.string.no_suggestions_found));
        });
    }

    private void cleanupEntry(Page page, JSONObject entry, String path) {
        String name = entry.optString("name");
        String relative = entry.optString("path");
        ui.add(page.content, ui.tile("file", name, relative, size(entry.optLong("size")), BLUE,
                () -> ui.choose(name, new String[]{localized(R.string.ui_view_details), localized(R.string.send_to_trash_2)}, index -> {
                    if (index == 0) fileDetails(entry);
                    else ui.confirm(localized(R.string.send_to_trash_2), localized(R.string.ui_move_2) + relative + "?", localized(R.string.ui_move), () ->
                            owner.request("files.trash", put(fileInput(relative), "confirm", true), result -> {
                                page.pop();
                                cleanup(page, path);
                            }));
                })), MATCH, WRAP);
        ui.gap(page.content, 6);
    }

    private void archiveSelection(Page page, String currentPath, String itemPath) {
        if (!itemPath.isEmpty()) {
            archiveDestination(page, currentPath, new JSONArray().put(itemPath));
            return;
        }
        owner.request("files.list", fileInput(currentPath), data -> {
            JSONArray entries = array(data, "entries");
            ArrayList<String> labels = new ArrayList<>();
            ArrayList<String> ids = new ArrayList<>();
            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.optJSONObject(i);
                if (entry != null) {
                    labels.add(entry.optString("name"));
                    ids.add(entry.optString("path"));
                }
            }
            chooseMultiple(localized(R.string.items_to_zip), labels, ids, chosen -> archiveDestination(page, currentPath, chosen));
        });
    }

    private void archiveDestination(Page page, String path, JSONArray ids) {
        ui.ask(localized(R.string.ui_archive_2), localized(R.string.zip_destination), join(path, localized(R.string.ui_files_zip)), false, destination ->
                ui.ask(localized(R.string.delete_from_zip), localized(R.string.comma_separated_patterns), "node_modules/**,build/**,__pycache__/**", false, exclude -> {
                    JSONObject input = put(selectionPayload(), "paths", ids);
                    put(input, "destination", destination);
                    JSONArray exclusions = new JSONArray();
                    for (String pattern : exclude.split(",")) {
                        if (!pattern.trim().isEmpty()) exclusions.put(pattern.trim());
                    }
                    put(input, "exclude", exclusions);
                    changeFile(page, path, "files.archive", input, localized(R.string.ui_archive_2), localized(R.string.create_2) + destination + "?");
                }));
    }

    private void showArchive(Page page, JSONObject entry, String currentPath) {
        String path = entry.optString("path");
        page.push(() -> browse(page, currentPath));
        page.heading(entry.optString("name"), localized(R.string.compressed_file_content));
        page.footer(localized(R.string.ui_extract), () -> extract(page, path, currentPath));
        page.load("files.archive.list", fileInput(path), result -> {
            JSONArray entries = array(result, "entries");
            if (entries.length() == 0) page.empty(localized(R.string.empty_compressed_file));
            for (int i = 0; i < entries.length(); i++) {
                JSONObject item = entries.optJSONObject(i);
                if (item == null) continue;
                ui.add(page.content, ui.tile(item.optString("kind").equals("directory") ? "folder" : "file",
                        item.optString("name"), item.optString("path"), size(item.optLong("size")), BLUE, null), MATCH, WRAP);
                ui.gap(page.content, 5);
            }
        });
    }

    private void extract(Page page, String archive, String currentPath) {
        ui.ask(localized(R.string.ui_extract), localized(R.string.destination_folder), join(currentPath, localized(R.string.ui_extracted)), false, destination ->
                changeFile(page, currentPath, "files.extract", put(fileInput(archive), "destination", destination),
                        localized(R.string.ui_extract), localized(R.string.ui_extract_2) + archive + " para " + destination + "?"));
    }

    private void openVersions(Page page, String path, boolean trash) {
        String current = filePath;
        page.push(() -> browse(page, current));
        versions(page, path, trash);
    }

    private void versions(Page page, String path, boolean trash) {
        page.heading(trash ? localized(R.string.ui_trash) : localized(R.string.versions_and_backups), path.isEmpty() ? localized(R.string.files_preserved_in_this_environment) : path);
        page.noFooter();
        page.load(trash ? "files.trash.list" : "files.history", fileInput(path), result -> {
            JSONArray revisions = array(result, "revisions");
            int count = 0;
            for (int i = 0; i < revisions.length(); i++) {
                JSONObject revision = revisions.optJSONObject(i);
                if (revision == null) continue;
                String action = revision.optString("action");
                if (trash != action.equals("trash")) continue;
                String id = revision.optString("id");
                String item = revision.optString("path");
                count++;
                ui.add(page.content, ui.tile(trash ? "trash" : "clock", basename(item), item, ui.ago(revision.optLong("created")), LILAC,
                        () -> ui.choose(basename(item), trash
                                ? new String[]{localized(R.string.ui_restore), localized(R.string.permanently_delete)}
                                : new String[]{localized(R.string.compare_with_current_version), localized(R.string.ui_restore)}, index -> {
                            if (index == 0 && !trash) {
                                owner.request("files.diff", put(selectionPayload(), "id", id),
                                        diff -> ui.detail(localized(R.string.changes_2), diff.optString("diff", localized(R.string.no_differences))));
                            } else if (index == 1 && trash) {
                                ui.confirm(localized(R.string.permanently_delete), localized(R.string.delete_copy_of) + item + localized(R.string.from_the_trash_can),
                                        localized(R.string.delete_2), () -> owner.request("files.purge", jsonWithId(id), data -> versions(page, path, true)));
                            } else {
                                ui.confirm(localized(R.string.restore_version), localized(R.string.ui_restore_2) + item + "?", localized(R.string.ui_restore),
                                        () -> owner.request("files.restore", jsonWithId(id), data -> versions(page, path, trash)));
                            }
                        })), MATCH, WRAP);
                ui.gap(page.content, 6);
            }
            if (count == 0) page.empty(trash ? localized(R.string.the_recycle_bin_is_empty) : localized(R.string.no_previous_version_available));
        });
    }

    private JSONObject jsonWithId(String id) {
        JSONObject input = put(selectionPayload(), "id", id);
        put(input, "confirm", true);
        return input;
    }

    private void listDownloads(Page page) {
        final String path = filePath;
        page.push(() -> browse(page, path));
        downloadOverview(page, path);
    }

    private void downloadOverview(Page page, String path) {
        page.heading("Downloads", localized(R.string.track_files_downloaded_through_workspace));
        page.footer(localized(R.string.new_download), () -> ui.ask(localized(R.string.new_download), localized(R.string.https_address), "", false, url ->
                ui.ask(localized(R.string.destination), localized(R.string.file_name_or_relative_path), join(path, "download"), false, destination ->
                        ui.confirm(localized(R.string.download_file), url + "\n→ " + destination, localized(R.string.ui_download), () ->
                                owner.request("files.download", put(put(put(selectionPayload(), "url", url), "destination", destination), "confirm", true),
                                        result -> downloadOverview(page, path))))));
        page.load("workspace.download.list", selectionPayload(), result -> {
            JSONArray downloads = result.has("downloads") ? array(result, "downloads") : array(result, "processes");
            if (downloads.length() == 0) page.empty(localized(R.string.no_downloads_registered));
            for (int i = 0; i < downloads.length(); i++) {
                JSONObject item = downloads.optJSONObject(i);
                if (item == null) continue;
                String status = item.optString("status");
                String metric = item.has("bytes") ? "  ·  " + size(item.optLong("bytes")) : "";
                if (item.optLong("bytesPerSecond") > 0 && status.equals("running")) metric += "  ·  " + size(item.optLong("bytesPerSecond")) + "/s";
                String name = item.optString("name", "Download");
                String id = item.optString("id");
                ui.add(page.content, ui.tile("download", name, state(status) + metric, "", BLUE,
                        () -> {
                            if (status.equals("running") || status.equals("paused")) {
                                String verb = status.equals("running") ? localized(R.string.ui_pause) : localized(R.string.resume);
                                ui.choose(name, new String[]{verb, "Interromper", localized(R.string.ui_view_log)}, index -> {
                                    if (index == 2) {
                                        page.push(() -> downloadOverview(page, path));
                                        terminal(page, item, json("name", "Downloads"));
                                        return;
                                    }
                                    String action = index == 1 ? "stop" : status.equals("running") ? "pause" : "resume";
                                    owner.request("workspace.download." + action, json("id", id), data -> downloadOverview(page, path));
                                });
                            } else {
                                page.push(() -> downloadOverview(page, path));
                                terminal(page, item, json("name", "Downloads"));
                            }
                        }), MATCH, WRAP);
                ui.gap(page.content, 6);
            }
            page.button(localized(R.string.refresh), () -> downloadOverview(page, path));
        });
    }

    private void rules(Page page, String path, boolean deeper) {
        if (deeper) page.push(() -> browse(page, path));
        page.heading(localized(R.string.automatic_rules), localized(R.string.organize_new_files_by_extension_in_standalone));
        page.footer(localized(R.string.new_rule), () -> ui.ask(localized(R.string.automatic_organization), localized(R.string.extension_e_g_apk), "", false, extension ->
                ui.ask(localized(R.string.destination_folder), localized(R.string.relative_path), join(path, localized(R.string.ui_organized)), false, destination ->
                        ui.confirm(localized(R.string.activate_rule), localized(R.string.move_files_2) + extension + " para " + destination + "?", localized(R.string.enable), () ->
                                owner.request("files.rules.save", put(put(put(fileInput(path), "extension", extension), "destination", destination), "confirm", true),
                                        result -> rules(page, path, false))))));
        page.load("files.rules.list", selectionPayload(), result -> {
            JSONArray entries = array(result, "rules");
            if (entries.length() == 0) page.empty(localized(R.string.no_rules_configured));
            for (int i = 0; i < entries.length(); i++) {
                JSONObject rule = entries.optJSONObject(i);
                if (rule == null) continue;
                String extension = rule.optString("extension");
                String target = rule.optString("destination");
                ui.add(page.content, ui.tile("folder", "*." + extension, rule.optString("source") + " → " + target,
                        rule.optInt("enabled") != 0 ? localized(R.string.active_2) : localized(R.string.ui_disabled), GREEN,
                        () -> ui.confirm(localized(R.string.remove_rule), localized(R.string.cancel_automatic_organization_of) + extension + "?", localized(R.string.remove_2),
                                () -> owner.request("files.rules.delete", jsonWithId(rule.optString("id")), ans -> rules(page, path, false)))), MATCH, WRAP);
                ui.gap(page.content, 6);
            }
        });
    }

    private void permissions(Page page, String path, boolean deeper) {
        if (deeper) page.push(() -> browse(page, path));
        page.heading(localized(R.string.ai_access), path.isEmpty() ? localized(R.string.permissions_for_the_environment_and_its_folders) : path);
        page.footer(localized(R.string.set_permission), () -> editPermission(page, path, null));
        page.load("files.permissions.list", selectionPayload(), result -> {
            JSONArray rules = array(result, "permissions");
            if (rules.length() == 0) page.empty(localized(R.string.no_folder_permissions_set));
            for (int i = 0; i < rules.length(); i++) {
                JSONObject rule = rules.optJSONObject(i);
                if (rule == null) continue;
                String rulePath = rule.optString("path");
                String type = permissionLabel(rule.optString("access"));
                if (rule.optBoolean("localOnly")) type += " · Somente local";
                ui.add(page.content, ui.tile("folder", rulePath.isEmpty() ? localized(R.string.root_of_the_environment) : rulePath, type, "", ACCENT,
                        () -> ui.choose(localized(R.string.ai_access), new String[]{localized(R.string.edit_permission), localized(R.string.remove_permission)}, index -> {
                            if (index == 0) editPermission(page, path, rule);
                            else ui.confirm(localized(R.string.remove_permission), localized(R.string.go_back_to_using_inherited_permission), localized(R.string.remove_2), () ->
                                    owner.request("files.permissions.delete", put(fileInput(rulePath), "confirm", true),
                                            response -> permissions(page, path, false)));
                        })), MATCH, WRAP);
                ui.gap(page.content, 6);
            }
        });
    }

    private String permissionLabel(String mode) {
        switch (mode) {
            case "private": return localized(R.string.ui_private);
            case "read": return localized(R.string.ui_read_2);
            case "edit": return localized(R.string.edition);
            case "manage": return localized(R.string.ui_management);
            case "delete": return localized(R.string.exclusion);
            default: return mode;
        }
    }

    private void editPermission(Page page, String here, JSONObject existing) {
        String[] modes = {"private", "read", "edit", "manage", "delete"};
        String[] labels = {localized(R.string.ui_private), localized(R.string.ui_read_2), localized(R.string.edition), localized(R.string.ui_management), localized(R.string.exclusion)};
        String initial = existing == null ? "private" : existing.optString("access", "private");
        String path = existing == null ? here : existing.optString("path");
        EditText field = ui.field(localized(R.string.relative_path_empty_for_root), path, false);
        android.widget.CheckBox protect = new android.widget.CheckBox(owner.activity);
        protect.setText(localized(R.string.ui_local_processing_only));
        protect.setChecked(existing == null || existing.optBoolean("localOnly"));
        String[] selected = {initial};
        EditText access = ui.field(localized(R.string.permission), permissionLabel(initial), false);
        access.setFocusable(false);
        access.setOnClickListener(view -> ui.choose(localized(R.string.ai_access), labels, position -> {
            selected[0] = modes[position];
            access.setText(labels[position]);
        }));
        OrbitAssistantSheet dialog = editorDialog(localized(R.string.folder_permission), form(field, access, protect), localized(R.string.save));
        dialog.setOnShowListener(dial -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            JSONObject input = put(fileInput(string(field)), "access", selected[0]);
            put(input, "localOnly", protect.isChecked());
            put(input, "confirm", true);
            ui.confirm(localized(R.string.apply_ai_access), localized(R.string.permission_2) + permissionLabel(selected[0]) + ".", localized(R.string.apply), () ->
                    owner.request("files.permissions.set", input, result -> {
                        dialog.dismiss();
                        permissions(page, here, false);
                    }));
        }));
        dialog.show();
    }

    private void addChoice(ArrayList<String> labels, ArrayList<Runnable> actions, String label, Runnable action) {
        labels.add(label);
        actions.add(action);
    }

    private void chooseMultiple(String title, ArrayList<String> labels, ArrayList<String> ids, Consumer<JSONArray> action) {
        if (labels.isEmpty()) {
            owner.toast(localized(R.string.no_items_available));
            return;
        }
        boolean[] checked = new boolean[labels.size()];
        new OrbitAssistantSheet.Builder(ui).setTitle(title)
                .setMultiChoiceItems(labels.toArray(new String[0]), checked, (dial, index, selected) -> checked[index] = selected)
                .setNegativeButton(localized(R.string.cancel), null).setPositiveButton(localized(R.string.continue_action), (dial, button) -> {
                    JSONArray selected = new JSONArray();
                    for (int i = 0; i < checked.length; i++) if (checked[i]) selected.put(ids.get(i));
                    if (selected.length() == 0) owner.toast(localized(R.string.select_at_least_one_item));
                    else action.accept(selected);
                }).show();
    }

    private void attachment(String path, boolean share) {
        attachmentInWorkspace(workspaceId, path, share);
    }

    private void openArtifact(String workspace, String artifactId, String path) {
        if (!artifactId.isEmpty()) {
            owner.request("workspace.build.artifact", json("id", artifactId), result -> deliverAttachment(result, basename(path), false),
                    error -> {
                        if (!path.isEmpty()) attachmentInWorkspace(workspace, path, false);
                        else owner.toast(error);
                    });
            return;
        }
        attachmentInWorkspace(workspace, path, false);
    }

    void attachmentInWorkspace(String workspace, String path, boolean share) {
        JSONObject payload = json("path", path);
        if (!workspace.isEmpty()) put(payload, "workspace", workspace);
        if (share) {
            owner.request("files.attachment", payload, result -> deliverAttachment(result, basename(path), true));
        } else {
            owner.host.openFile(payload, new OrbitAssistantView.Result() {
                @Override public void success(JSONObject result) {
                    launchAttachment(android.net.Uri.parse(result.optString("uri")), result.optString("name"),
                            result.optString("mime"), false);
                }
                @Override public void failure(String message) { owner.toast(message); }
            });
        }
    }

    private void deliverAttachment(JSONObject result, String fallbackName, boolean share) {
            JSONObject entry = object(result, "entry");
            String displayName = entry.optString("name", fallbackName);
            String mime = result.optString("mime", "application/octet-stream");
            String encoded = result.optString("data");
            new Thread(() -> {
                try {
                    android.net.Uri uri = SharedAttachment.create(owner.activity, displayName, encoded);
                    owner.activity.runOnUiThread(() -> launchAttachment(uri, displayName, mime, share));
                } catch (IllegalArgumentException | java.io.IOException e) {
                    owner.activity.runOnUiThread(() -> owner.toast(localized(R.string.this_file_could_not_be_prepared)));
                }
            }, "orbita-share").start();
    }

    private void launchAttachment(android.net.Uri uri, String name, String mime, boolean share) {
        android.content.Intent intent = new android.content.Intent(share
                ? android.content.Intent.ACTION_SEND : android.content.Intent.ACTION_VIEW);
        if (share) intent.setType(mime).putExtra(android.content.Intent.EXTRA_STREAM, uri);
        else intent.setDataAndType(uri, mime);
        intent.setClipData(android.content.ClipData.newRawUri(name, uri));
        intent.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            int title = share ? R.string.share : R.string.open_with;
            owner.activity.startActivity(android.content.Intent.createChooser(intent, localized(title)));
        } catch (android.content.ActivityNotFoundException e) {
            owner.toast(localized(R.string.no_compatible_applications_installed));
        }
    }

    private void chooseWorkspace(String title, boolean select, Consumer<JSONObject> continuation) {
        owner.request("workspace.list", json(), response -> {
            JSONArray entries = array(response, "workspaces");
            ArrayList<JSONObject> workspaces = new ArrayList<>();
            ArrayList<String> names = new ArrayList<>();
            for (int i = 0; i < entries.length(); i++) {
                JSONObject item = entries.optJSONObject(i);
                if (item != null) {
                    workspaces.add(item);
                    names.add(item.optString("name") + "  ·  " + kind(item.optString("kind")));
                }
            }
            if (names.isEmpty()) {
                owner.toast(localized(R.string.no_environments_are_available));
                return;
            }
            ui.choose(title, names.toArray(new String[0]), position -> {
                JSONObject item = workspaces.get(position);
                if (select) {
                    selectWorkspace(item.optString("id"));
                    filePath = "";
                    fileFilter = 0;
                }
                continuation.accept(item);
            });
        });
    }

    private JSONObject select(JSONArray workspaces) {
        for (int i = 0; i < workspaces.length(); i++) {
            JSONObject item = workspaces.optJSONObject(i);
            if (item != null && item.optString("id").equals(workspaceId)) return item;
        }
        JSONObject first = workspaces.optJSONObject(0);
        if (first != null) selectWorkspace(first.optString("id"));
        return first;
    }

    private void selectWorkspace(String id) {
        workspaceId = id;
        owner.prefs.edit().putString("workspace", id).apply();
    }

    private View storageCard(String name, String path, JSONObject metrics, Runnable action) {
        LinearLayout card = ui.boxed(12);
        if (action != null) ui.clickable(card, SURFACE, 16, 0x12ffffff, action);
        LinearLayout head = ui.row();
        android.widget.ImageView icon = ui.icon("layers", 18, LILAC);
        icon.setBackground(ui.background(ITEM, 10, BORDER));
        ui.add(head, icon, 38, 38);
        ui.gap(head, 10);
        LinearLayout copy = ui.column();
        TextView title = ui.title(name, 13);
        ui.single(title);
        ui.add(copy, title, MATCH, WRAP);
        if (path != null && !path.isEmpty()) {
            ui.gap(copy, 2);
            TextView sub = ui.text(path, 10, MUTED);
            ui.single(sub);
            ui.add(copy, sub, MATCH, WRAP);
        }
        ui.flex(head, copy);
        if (action != null) ui.add(head, ui.icon("chevron", 14, MUTED), 17, 27);
        ui.add(card, head, MATCH, WRAP);
        JSONObject storage = metrics == null ? json() : object(metrics, "storage");
        long total = storage.optLong("total");
        long used = storage.optLong("used");
        if (total > 0) {
            int percent = percent(used * 100.0 / total);
            ui.gap(card, 9);
            ui.add(card, progress(percent), MATCH, 5);
            ui.gap(card, 7);
            LinearLayout line = ui.row();
            ui.flex(line, ui.text(size(used) + " de " + size(total), 11, MUTED));
            ui.add(line, ui.text(percent + "%", 10, MUTED), WRAP, WRAP);
            ui.add(card, line, MATCH, WRAP);
        }
        return card;
    }

    private View progress(int percent) {
        FrameLayout rail = new FrameLayout(owner.activity);
        rail.setBackground(ui.background(BORDER, 7, 0));
        ClipDrawable fill = new ClipDrawable(ui.background(TEXT, 7, 0),
                Gravity.START, ClipDrawable.HORIZONTAL);
        fill.setLevel(percent * 100);
        View tint = new View(owner.activity);
        tint.setBackground(fill);
        rail.addView(tint, new FrameLayout.LayoutParams(MATCH, MATCH));
        return rail;
    }

    private View filters(String[] labels, int selected, java.util.function.IntConsumer action) {
        HorizontalScrollView horizontal = new HorizontalScrollView(owner.activity);
        horizontal.setHorizontalScrollBarEnabled(false);
        LinearLayout row = ui.row();
        horizontal.addView(row, new HorizontalScrollView.LayoutParams(WRAP, MATCH));
        for (int i = 0; i < labels.length; i++) {
            final int choice = i;
            TextView text = ui.text(labels[i], 12, i == selected ? TEXT : MUTED);
            text.setGravity(Gravity.CENTER);
            ui.padding(text, 15, 4);
            text.setTextColor(i == selected ? BG : MUTED);
            ui.clickable(text, i == selected ? TEXT : ITEM, 8, i == selected ? 0 : BORDER, () -> action.accept(choice));
            text.setSelected(i == selected);
            ui.add(row, text, WRAP, 36);
            if (i < labels.length - 1) ui.gap(row, 6);
        }
        return horizontal;
    }

    private void addGrid(LinearLayout content, String[] labels, String[] icons, java.util.function.IntConsumer action) {
        for (int start = 0; start < labels.length; start += 3) {
            LinearLayout row = ui.row();
            for (int i = start; i < Math.min(start + 3, labels.length); i++) {
                final int choice = i;
                LinearLayout button = ui.column();
                button.setGravity(Gravity.CENTER);
                ui.materialAction(button, 15, () -> action.accept(choice));
                ui.add(button, ui.icon(icons[i], 21, TEXT), 27, 28);
                TextView label = ui.text(labels[i], 11, TEXT);
                label.setGravity(Gravity.CENTER);
                ui.add(button, label, MATCH, 19);
                row.addView(button, new LinearLayout.LayoutParams(0, ui.dp(68), 1));
                if (i < Math.min(start + 3, labels.length) - 1) ui.gap(row, 6);
            }
            ui.add(content, row, MATCH, WRAP);
            if (start + 3 < labels.length) ui.gap(content, 6);
        }
    }

    private LinearLayout form(View... fields) {
        LinearLayout body = ui.column();
        ui.padding(body, 0, 5);
        for (View field : fields) {
            ui.add(body, field, MATCH, WRAP);
            ui.gap(body, 8);
        }
        return body;
    }

    private OrbitAssistantSheet editorDialog(String title, LinearLayout form, String action) {
        ScrollView scroll = ui.scroll();
        scroll.addView(form);
        return new OrbitAssistantSheet.Builder(ui).setTitle(title).setView(scroll)
                .setNegativeButton(localized(R.string.cancel), null).setPositiveButton(action, null).create();
    }

    private boolean fieldEmpty(EditText view) {
        if (!string(view).isEmpty()) return false;
        view.setError(localized(R.string.fill_in_this_field));
        return true;
    }

    private String string(EditText view) { return view.getText().toString().trim(); }

    private static String optText(JSONObject source, String key) {
        return source == null || source.isNull(key) ? "" : source.optString(key, "");
    }

    private static JSONObject object(JSONObject source, String key) {
        JSONObject value = source.optJSONObject(key);
        return value == null ? source : value;
    }

    private static int parseInt(String raw, int fallback) {
        try { return Integer.parseInt(raw.trim()); } catch (NumberFormatException e) { return fallback; }
    }

    private static int percent(double value) { return Math.max(0, Math.min(100, (int) Math.round(value))); }

    private static String parent(String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? "" : path.substring(0, slash);
    }

    private static String basename(String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? path : path.substring(slash + 1);
    }

    private static String join(String dir, String name) { return dir.isEmpty() ? name : dir + "/" + name; }

    private static String caption(String value, int max) {
        String single = value.replace('\n', ' ').trim();
        return single.length() > max ? single.substring(0, max - 1) + "…" : single;
    }

    private static String kind(String value) {
        switch (value) {
            case "build": return "Build";
            case "test": return localized(R.string.ui_test);
            case "terminal": return "Terminal";
            case "run": return localized(R.string.application);
            case "download": return "Download";
            case "Escrita":
            case "Writing": return localized(R.string.writing);
            case "Audiovisual": return localized(R.string.ui_media);
            case "Remoto": return localized(R.string.ui_remote);
            case "Geral": return localized(R.string.ui_general);
            default: return value.isEmpty() ? localized(R.string.ui_general) : value;
        }
    }

    private static String state(String value) {
        switch (value) {
            case "observer": return localized(R.string.ui_observer);
            case "collaborative": return localized(R.string.ui_collaborative);
            case "autonomous": return localized(R.string.autonomous);
            case "running": return localized(R.string.running);
            case "queued": case "pending": case "dispatching": return localized(R.string.on_hold);
            case "stopping": return localized(R.string.ui_stopping_2);
            case "paused": return localized(R.string.ui_paused);
            case "manual_required": case "approval": case "awaiting_approval":
            case "pending_approval": case "waiting_for_approval": return localized(R.string.waiting_for_authorization);
            case "succeeded": case "completed": case "finished": return localized(R.string.completed_4);
            case "failed": return localized(R.string.ui_failed);
            case "stopped": case "interrupted": return localized(R.string.interrupted);
            case "canceled": case "cancelled": return localized(R.string.ui_cancelled);
            case "rejected": return localized(R.string.ui_declined);
            case "unknown": return localized(R.string.uncertain_outcome);
            default: return value.isEmpty() ? localized(R.string.unavailable) : value;
        }
    }

    private final class Page {
        final OrbitAssistantViewVisual.Backdrop shell = owner.backdrop();
        final LinearLayout layout = owner.columnOver(shell);
        final TextView title = ui.title("", 26);
        final TextView subtitle = ui.text("", 12, MUTED);
        final FrameLayout footer = new FrameLayout(owner.activity);
        final ScrollView scroll = ui.scroll();
        final LinearLayout content = ui.column();
        final ArrayDeque<Runnable> previous = new ArrayDeque<>();
        long revision;
        android.webkit.WebView preview;

        Page(String heading, String meta, Runnable search) {
            active = this;
            String status = "● " + owner.status();
            ui.add(layout, owner.top("Órbita IA", status, true, () -> {
                if (!back()) owner.host.navigate("assistant");
            }, search, () -> ui.choose("Órbita IA", new String[]{localized(R.string.update_screen), localized(R.string.settings)}, index -> {
                if (index == 1) owner.host.navigate("assistant.settings");
                else if (heading.equals(localized(R.string.projects))) owner.host.navigate("projects");
                else if (heading.equals("Workspace")) owner.host.navigate("workspace");
                else owner.host.navigate("files");
            })), MATCH, 50);
            LinearLayout area = ui.column();
            area.setPadding(ui.dp(15), ui.dp(32), ui.dp(15), ui.dp(8));
            title.setLetterSpacing(-.028f);
            ui.add(area, title, MATCH, WRAP);
            ui.gap(area, 5);
            ui.add(area, subtitle, MATCH, WRAP);
            ui.gap(area, 10);
            ui.add(area, content, MATCH, WRAP);
            scroll.addView(area, new ScrollView.LayoutParams(MATCH, WRAP));
            ui.flex(layout, scroll);
            footer.setPadding(ui.dp(14), ui.dp(8), ui.dp(14), ui.dp(10));
            ui.add(layout, footer, MATCH, WRAP);
            heading(heading, meta);
            ui.reveal(area, 14, 0);
            ui.reveal(footer, 12, 55);
            shell.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View view) { }
                @Override public void onViewDetachedFromWindow(View view) { destroyPreview(); }
            });
        }

        void heading(String name, String detail) {
            revision++;
            destroyPreview();
            title.setText(name);
            subtitle.setText(detail);
            subtitle.setVisibility(detail.isEmpty() ? View.GONE : View.VISIBLE);
            content.removeAllViews();
            scroll.scrollTo(0, 0);
        }

        void destroyPreview() {
            if (preview == null) return;
            preview.stopLoading();
            android.view.ViewParent parent = preview.getParent();
            if (parent instanceof android.view.ViewGroup) ((android.view.ViewGroup) parent).removeView(preview);
            preview.destroy();
            preview = null;
        }

        void push(Runnable goBack) { previous.push(goBack); }

        void pop() { if (!previous.isEmpty()) previous.pop(); }

        boolean back() {
            if (previous.isEmpty()) return false;
            previous.pop().run();
            return true;
        }

        void load(String endpoint, JSONObject request, Consumer<JSONObject> draw) {
            long current = revision;
            content.removeAllViews();
            empty(localized(R.string.loading));
            owner.request(endpoint, request, result -> {
                if (active != this || current != revision) return;
                content.removeAllViews();
                draw.accept(result);
            }, error -> {
                if (active != this || current != revision) return;
                content.removeAllViews();
                empty(error);
                button(localized(R.string.try_again), () -> load(endpoint, request, draw));
            });
        }

        void footer(String title, Runnable action) {
            footer.setVisibility(View.VISIBLE);
            footer.removeAllViews();
            LinearLayout control = ui.row();
            control.setGravity(Gravity.CENTER);
            ui.add(control, ui.icon("plus", 17, TEXT), 24, 24);
            ui.gap(control, 7);
            TextView caption = ui.title(title, 14);
            ui.add(control, caption, WRAP, WRAP);
            ui.materialAction(control, 26, action);
            footer.addView(control, new FrameLayout.LayoutParams(MATCH, ui.dp(48)));
        }

        void noFooter() { footer.setVisibility(View.GONE); }

        void empty(String label) {
            LinearLayout notice = ui.row();
            ui.padding(notice, 12, 12);
            notice.setBackground(ui.background(ITEM, 18, BORDER));
            ui.add(notice, ui.icon("ai", 16, ACCENT), 27, 28);
            ui.gap(notice, 8);
            TextView text = ui.text(label, 13, MUTED);
            text.setLineSpacing(ui.dp(3), 1);
            ui.flex(notice, text);
            ui.add(content, notice, MATCH, WRAP);
            ui.gap(content, 8);
        }

        void section(String label) {
            ui.add(content, ui.title(label, 14), MATCH, 35);
        }

        void paragraph(CharSequence value) {
            TextView text = ui.text(value, 12, MUTED);
            text.setLineSpacing(ui.dp(3), 1);
            ui.padding(text, 11, 8);
            text.setBackground(ui.background(SURFACE, 12, 0x0bffffff));
            ui.add(content, text, MATCH, WRAP);
            ui.gap(content, 7);
        }

        void button(String label, Runnable action) {
            ui.add(content, ui.button(label, action), MATCH, 42);
            ui.gap(content, 7);
        }
    }

    public static final class SharedAttachment extends android.content.ContentProvider {
        private static final String CACHE = "orbita-shared";
        private static final long MAX_BYTES = 16 * 1024 * 1024;

        @Override public boolean onCreate() { return true; }

        static android.net.Uri create(android.content.Context context, String name, String encoded) throws java.io.IOException {
            byte[] bytes = android.util.Base64.decode(encoded, android.util.Base64.DEFAULT);
            if (bytes.length > MAX_BYTES) throw new java.io.IOException(localized(R.string.invalid_attachment));
            return create(context, name, new java.io.ByteArrayInputStream(bytes), bytes.length);
        }

        static android.net.Uri create(android.content.Context context, String name, java.io.InputStream source,
                                      long size) throws java.io.IOException {
            if (name.indexOf('/') >= 0 || name.indexOf('\\') >= 0
                    || name.length() > 255 || name.equals(".") || name.equals("..") || name.trim().isEmpty()) {
                throw new java.io.IOException(localized(R.string.invalid_attachment));
            }
            String id = java.util.UUID.randomUUID().toString();
            java.io.File cache = new java.io.File(context.getCacheDir(), CACHE);
            java.io.File[] prior = cache.listFiles();
            long retention = System.currentTimeMillis() - 24 * 3600 * 1000L;
            if (prior != null) for (java.io.File folder : prior) {
                if (folder.isDirectory() && folder.lastModified() < retention) {
                    java.io.File[] files = folder.listFiles();
                    if (files != null) for (java.io.File file : files) file.delete();
                    folder.delete();
                }
            }
            java.io.File folder = new java.io.File(cache, id);
            if (!folder.mkdirs()) throw new java.io.IOException(localized(R.string.cache_unavailable));
            java.io.File file = new java.io.File(folder, name);
            try (java.io.FileOutputStream handle = new java.io.FileOutputStream(file)) {
                byte[] buffer = new byte[64 * 1024];
                long remaining = size;
                while (remaining > 0) {
                    int received = source.read(buffer, 0, (int) Math.min(remaining, buffer.length));
                    if (received < 0) throw new java.io.IOException(localized(R.string.this_file_could_not_be_prepared));
                    handle.write(buffer, 0, received);
                    remaining -= received;
                }
            } catch (java.io.IOException failure) {
                file.delete();
                folder.delete();
                throw failure;
            }
            return new android.net.Uri.Builder().scheme("content").authority(context.getPackageName() + ".orbita.attachments")
                    .appendPath(id).appendPath(name).build();
        }

        private java.io.File resolve(android.net.Uri uri) throws java.io.FileNotFoundException {
            java.util.List<String> segments = uri.getPathSegments();
            if (segments.size() != 2 || !segments.get(0).matches("[a-f0-9-]{36}")) throw new java.io.FileNotFoundException();
            String name = segments.get(1);
            if (name.isEmpty() || name.equals(".") || name.equals("..") || name.contains("/") || name.contains("\\")) throw new java.io.FileNotFoundException();
            java.io.File folder = new java.io.File(new java.io.File(getContext().getCacheDir(), CACHE), segments.get(0));
            java.io.File target = new java.io.File(folder, name);
            if (!target.isFile()) throw new java.io.FileNotFoundException();
            return target;
        }

        @Override public android.os.ParcelFileDescriptor openFile(android.net.Uri uri, String mode) throws java.io.FileNotFoundException {
            if (!"r".equals(mode)) throw new java.io.FileNotFoundException();
            return android.os.ParcelFileDescriptor.open(resolve(uri), android.os.ParcelFileDescriptor.MODE_READ_ONLY);
        }

        @Override public String getType(android.net.Uri uri) {
            String name = uri.getLastPathSegment();
            if (name != null && name.toLowerCase(java.util.Locale.ROOT).endsWith(".apk")) {
                return "application/vnd.android.package-archive";
            }
            String value = name == null ? null : java.net.URLConnection.guessContentTypeFromName(name);
            return value == null ? "application/octet-stream" : value;
        }

        @Override public android.database.Cursor query(android.net.Uri uri, String[] projection, String selection, String[] args, String order) {
            try {
                java.io.File file = resolve(uri);
                String[] columns = projection == null ? new String[]{"_display_name", "_size"} : projection;
                Object[] info = new Object[columns.length];
                for (int i = 0; i < columns.length; i++) {
                    if ("_display_name".equals(columns[i])) info[i] = file.getName();
                    if ("_size".equals(columns[i])) info[i] = file.length();
                }
                android.database.MatrixCursor cursor = new android.database.MatrixCursor(columns, 1);
                cursor.addRow(info);
                return cursor;
            } catch (java.io.FileNotFoundException failure) {
                return null;
            }
        }

        @Override public android.net.Uri insert(android.net.Uri uri, android.content.ContentValues values) { throw new UnsupportedOperationException(); }
        @Override public int update(android.net.Uri uri, android.content.ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException(); }
        @Override public int delete(android.net.Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
    }
}
