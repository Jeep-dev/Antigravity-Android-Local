package com.jeep.antigravity;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** What this app knows of agy: what the bridge reported of it, what is picked here (model, thinking level, permission mode, folder), and its settings.json. */
final class Agent extends Part {
    /** agy's version, as the bridge reported it. */
    String claudeVersion = "";
    /** From agy (its models and modes): thinking levels, permission modes, the level set. */
    final List<String> efforts = new ArrayList<>(), permissionModes = new ArrayList<>();
    /** The thinking level of agy's own model. */
    private String configEffort = "";
    /**
     * The userland's home and the folder agy starts in (from the bridge); what is picked here: the folder
     * for new conversations, the model, the thinking level and the permission mode (empty: agy's own);
     * its default model.
     */
    String home = "", defaultCwd = "", cwd, model, effort, mode, defaultModel = "";
    /** The models agy's settings name. */
    final List<String> models = new ArrayList<>();
    /** The / commands agy has (kept for the next start, when the box offers them before it has reported). */
    final List<String> commands = new ArrayList<>();
    /** agy's own model list (as its /model shows it): value, name. */
    JSONArray claudeModels = new JSONArray();
    /** agy is signed in (a Google account or a Gemini API key): false until the bridge says so. */
    boolean auth = true;
    /** settings.json is there but did not read as JSON: a change saved over it would lose it. */
    boolean settingsBroken;
    private static final int MAX_SESSION_MODELS = 300;
    private static final java.util.regex.Pattern MODEL_EFFORT =
            java.util.regex.Pattern.compile("^(.*)-(low|medium|high|xhigh|max)$", java.util.regex.Pattern.CASE_INSENSITIVE);
    /** Saved model and thinking level per conversation id: sessionId -> {m, e, t}. */
    private JSONObject sessionModels = new JSONObject();

    Agent(MainActivity app) {
        super(app);
        cwd = prefs.getString("cwd", "");
        model = prefs.getString("model", "");
        effort = prefs.getString("effort", "");
        // An int under "mode" is the dark mode of before (Themes moves it to its own key).
        Object m = prefs.getAll().get("mode");
        mode = m instanceof String ? (String) m : "";
        try { fill(efforts, new JSONArray(prefs.getString("efforts", "[]"))); } catch (JSONException ignored) {}
        try { fill(permissionModes, new JSONArray(prefs.getString("permissionModes", "[]"))); } catch (JSONException ignored) {}
        try { claudeModels = new JSONArray(prefs.getString("claudeModels", "[]")); } catch (JSONException ignored) {}
        try { sessionModels = new JSONObject(prefs.getString("sessionModels", "{}")); } catch (JSONException ignored) {}
        try {
            JSONArray saved = new JSONArray(prefs.getString("commands", "[]"));
            for (int i = 0; i < saved.length(); i++) commands.add(saved.optString(i));
        } catch (JSONException ignored) {
            // none saved
        }
    }

    /** Whether agy's default (no model chosen) is this model. */
    boolean defaultResolved(String resolved) {
        for (int i = 0; i < claudeModels.length(); i++) {
            JSONObject cm = claudeModels.optJSONObject(i);
            if (cm != null && cm.optString("value").equals("default")) return !resolved.isEmpty() && resolved.equals(cm.optString("resolvedModel"));
        }
        return false;
    }

    /** Takes what the bridge read from agy and its settings. */
    void applyConfig(JSONObject data) {
        if (data.optJSONObject("account") != null) prefs.edit().putString("account", data.optJSONObject("account").toString()).apply();
        fill(models, data.optJSONArray("models"));
        JSONArray cm = data.optJSONArray("claudeModels");
        if (cm != null && cm.length() > 0) {
            claudeModels = cm;
            prefs.edit().putString("claudeModels", cm.toString()).apply();
        }
        defaultModel = data.optString("defaultModel");
        auth = data.optBoolean("auth", true);
        claudeVersion = data.optString("claudeVersion");
        configEffort = data.optString("effort").toLowerCase(Locale.ROOT);
        // Found a moment after the bridge starts: until then, the last ones it gave.
        JSONArray ef = data.optJSONArray("efforts");
        if (ef != null && ef.length() > 0) {
            fill(efforts, ef);
            prefs.edit().putString("efforts", ef.toString()).apply();
        }
        JSONArray pm = data.optJSONArray("permissionModes");
        if (pm != null && pm.length() > 0) {
            fill(permissionModes, pm);
            prefs.edit().putString("permissionModes", pm.toString()).apply();
        }
        app.screen.updateChrome();
    }

    private static void fill(List<String> to, JSONArray from) {
        to.clear();
        for (int i = 0; from != null && i < from.length(); i++) to.add(from.optString(i));
    }

    /** The folder new conversations start in (Settings → 对话), agy's default until one is picked. */
    String workFolder() {
        return cwd.isEmpty() ? defaultCwd : cwd;
    }

    String tilde(String p) {
        if (p == null) return "";
        return !home.isEmpty() && (p.equals(home) || p.startsWith(home + "/")) ? "~" + p.substring(home.length()) : p;
    }

    /** The thinking level in use: picked here, else agy's own setting. */
    String effortInUse() {
        return !effort.isEmpty() ? effort : configEffort;
    }

    /** Effective base model for a conversation: its own choice, else the default for new conversations. */
    String chatModel(Chat chat) {
        return chat != null && chat.pickedModel != null ? chat.pickedModel : model;
    }

    /** Effective explicit thinking level for a conversation: its own choice, else the default for new conversations. */
    String chatEffort(Chat chat) {
        return chat != null && chat.pickedEffort != null ? chat.pickedEffort : effort;
    }

    /** Thinking level shown/active for a conversation: its own choice, else agy's default level. */
    String chatEffortInUse(Chat chat) {
        String e = chatEffort(chat);
        return !e.isEmpty() ? e : configEffort;
    }

    /** Splits a reported agy modelId (e.g. "gemini-4-neon-xhigh") into {base, effort}. */
    String[] splitModel(String raw) {
        if (raw == null || raw.isEmpty()) return new String[]{"", ""};
        for (int i = 0; i < claudeModels.length(); i++) {
            JSONObject cm = claudeModels.optJSONObject(i);
            if (cm != null && raw.equals(cm.optString("value"))) return new String[]{raw, ""};
        }
        java.util.regex.Matcher m = MODEL_EFFORT.matcher(raw);
        if (m.matches() && !m.group(1).isEmpty()) {
            return new String[]{m.group(1), m.group(2).toLowerCase(Locale.ROOT)};
        }
        return new String[]{raw, ""};
    }

    void saveSessionModel(String sessionId, String m, String e) {
        if (sessionId == null || sessionId.isEmpty()) return;
        try {
            JSONObject entry = new JSONObject();
            entry.put("m", m == null ? "" : m);
            entry.put("e", e == null ? "" : e);
            entry.put("t", System.currentTimeMillis());
            sessionModels.put(sessionId, entry);
            while (sessionModels.length() > MAX_SESSION_MODELS) {
                String oldestKey = null;
                long oldestTime = Long.MAX_VALUE;
                java.util.Iterator<String> it = sessionModels.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    JSONObject v = sessionModels.optJSONObject(k);
                    long t = v == null ? 0L : v.optLong("t", 0L);
                    if (t < oldestTime) { oldestTime = t; oldestKey = k; }
                }
                if (oldestKey == null) break;
                sessionModels.remove(oldestKey);
            }
            prefs.edit().putString("sessionModels", sessionModels.toString()).apply();
        } catch (JSONException ignored) {
            // plain strings/long
        }
    }

    boolean restoreSessionModel(Chat chat) {
        if (chat == null || chat.sessionId == null || chat.sessionId.isEmpty()) return false;
        JSONObject entry = sessionModels.optJSONObject(chat.sessionId);
        if (entry == null) return false;
        chat.pickedModel = entry.optString("m", "");
        chat.pickedEffort = entry.optString("e", "");
        return true;
    }

    void dropSessionModel(String sessionId) {
        if (sessionId == null || sessionId.isEmpty() || !sessionModels.has(sessionId)) return;
        sessionModels.remove(sessionId);
        prefs.edit().putString("sessionModels", sessionModels.toString()).apply();
    }

    void clearSessionModels() {
        sessionModels = new JSONObject();
        prefs.edit().remove("sessionModels").apply();
    }

    String readFile(java.io.File f) {
        try {
            return Userland.read(new java.io.FileInputStream(f));
        } catch (java.io.IOException e) {
            return "";
        }
    }

    JSONObject readJson(java.io.File f) {
        try {
            return new JSONObject(readFile(f));
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    /** A change agy reads when it starts: new conversations start with it. */
    void relaunch() {
        if (app.link.linked) bridge.post("/launch", new JSONObject(), null);
    }

    String mcpFolder() {
        Chat cur = app.current;
        String f = cur != null && cur.cwd != null && !cur.cwd.isEmpty() ? cur.cwd : cwd;
        return f.isEmpty() ? defaultCwd : f;
    }

    // ---- settings.json, read and written here directly ----

    java.io.File settingsFile() { return userland.file(Userland.HOME + "/.gemini/antigravity-cli/settings.json"); }

    /** The thinking levels this model has (agy lists each model at its levels); all known when it is not listed. */
    List<String> effortsOf(String m) {
        String value = m == null || m.isEmpty() ? defaultModel : m;
        for (int i = 0; i < claudeModels.length(); i++) {
            JSONObject cm = claudeModels.optJSONObject(i);
            if (cm == null || !cm.optString("value").equals(value) || cm.optJSONArray("efforts") == null) continue;
            List<String> out = new ArrayList<>();
            fill(out, cm.optJSONArray("efforts"));
            return out;
        }
        return efforts;
    }

    JSONObject settingsJson() {
        settingsBroken = false;
        java.io.File f = settingsFile();
        if (!f.exists()) return new JSONObject();
        try {
            return new JSONObject(Userland.read(new java.io.FileInputStream(f)));
        } catch (Exception e) {
            settingsBroken = true;
            return new JSONObject();
        }
    }

    JSONObject settingsEnv() {
        JSONObject env = settingsJson().optJSONObject("env");
        return env != null ? env : new JSONObject();
    }

    /** Writes settings.json; new conversations start with it. */
    boolean saveSettings(JSONObject json) {
        if (settingsBroken) {
            toast("settings.json 格式有错，没有保存");
            return false;
        }
        try {
            Userland.replace(settingsFile(), json.toString(2) + "\n");
        } catch (Exception e) {
            toast("保存失败：" + e.getMessage());
            return false;
        }
        if (app.link.linked) {
            bridge.post("/launch", new JSONObject(), null); // the spare is started again with it
            bridge.get("/config", (status, data) -> {
                if (status != 200) return;
                applyConfig(data);
                app.renderNow();
            });
        }
        return true;
    }

    void saveLaunch(String key, String value, Runnable done) {
        bridge.post("/launch", obj(key, value), (status, data) -> {
            if (status == 200) {
                toast("已保存");
                done.run();
            } else {
                toast(status == 400 ? "参数有误：" + data.optString("error") : "保存失败");
            }
        });
    }
}
