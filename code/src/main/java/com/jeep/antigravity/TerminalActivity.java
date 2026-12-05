package com.jeep.antigravity;

import androidx.appcompat.app.AppCompatActivity;
import android.app.ActivityManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MotionEvent;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;
import android.widget.Toast;

import com.termux.terminal.KeyHandler;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.view.TerminalView;
import com.termux.view.TerminalViewClient;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A terminal in the userland (bash as root in /root), supporting multiple independent document
 * windows in Android Recents. Each window owns its own {@link TerminalSession}: pressing Back
 * keeps the window in Recents for quick switching, `exit` or swiping the card away ends it.
 */
public final class TerminalActivity extends AppCompatActivity implements TerminalSessionClient, TerminalViewClient {
    private static final String ACTION_NEW_WINDOW = "com.jeep.antigravity.action.NEW_TERMINAL_WINDOW";
    private static final String ACTION_SHORTCUT_NEW = "com.jeep.antigravity.action.SHORTCUT_NEW_TERMINAL";
    private static final String ACTION_SHORTCUT_DEBIAN = "com.jeep.antigravity.action.SHORTCUT_NEW_DEBIAN";
    private static final String EXTRA_WINDOW_ID = "window_id";
    private static final String EXTRA_DEBIAN = "debian";
    private static final String STATE_WINDOW_ID = "terminal_window_id";
    private static final String STATE_DEBIAN = "terminal_debian";
    private static final String DEBIAN_SHELL_CMD =
            "if [ -x /usr/local/bin/deb ]; then exec /usr/local/bin/deb; else exec /bin/bash -l; fi";

    private static final class WindowSlot {
        final int id;
        final boolean debian;
        int taskId = -1;
        TerminalSession session;
        TerminalActivity shown;
        boolean starting;
        String shellTitle;

        WindowSlot(int id, boolean debian) {
            this.id = id;
            this.debian = debian;
        }

        boolean alive() {
            return starting || (session != null && session.isRunning());
        }

        String baseTitle() {
            return (debian ? "Debian #" : "Terminal #") + id;
        }

        String displayTitle() {
            String base = baseTitle();
            if (shellTitle == null) return base;
            String clean = shellTitle.trim();
            if (clean.isEmpty()) return base;
            if (clean.length() > 22) clean = clean.substring(0, 22) + "…";
            return base + " · " + clean;
        }
    }

    /** Active terminal windows keyed by window id (main thread only). */
    private static final LinkedHashMap<Integer, WindowSlot> SLOTS = new LinkedHashMap<>();
    private static int nextWindowId = 1;
    private static int lastActiveWindowId = -1;
    private static int textSizeDp = 12;

    private WindowSlot slot;
    private TerminalView view;
    private TerminalHost host;
    private LinearLayout jumpBottomPill;
    private TextView jumpBottomLabel;
    private boolean jumpVisible;
    private boolean ctrl, alt;
    private TextView ctrlKey, altKey;

    /** Publishes launcher long-press shortcuts onto the Terminal icon. */
    static void publishShortcuts(Context context) {
        try {
            ShortcutManager sm = context.getSystemService(ShortcutManager.class);
            if (sm == null) return;
            ComponentName terminalComponent = new ComponentName(context, TerminalActivity.class);

            Intent newIntent = new Intent(ACTION_SHORTCUT_NEW, null, context, TerminalActivity.class);
            newIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT
                    | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
            ShortcutInfo sNew = new ShortcutInfo.Builder(context, "terminal_new")
                    .setActivity(terminalComponent)
                    .setShortLabel("新建终端")
                    .setLongLabel("新建终端窗口")
                    .setIcon(Icon.createWithResource(context, R.drawable.ic_shortcut_terminal_new))
                    .setIntent(newIntent)
                    .setRank(0)
                    .build();

            Intent debIntent = new Intent(ACTION_SHORTCUT_DEBIAN, null, context, TerminalActivity.class);
            debIntent.putExtra(EXTRA_DEBIAN, true);
            debIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT
                    | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
            ShortcutInfo sDeb = new ShortcutInfo.Builder(context, "terminal_debian")
                    .setActivity(terminalComponent)
                    .setShortLabel("新建 Debian")
                    .setLongLabel("新建 Debian 容器终端")
                    .setIcon(Icon.createWithResource(context, R.drawable.ic_shortcut_terminal_debian))
                    .setIntent(debIntent)
                    .setRank(1)
                    .build();

            sm.setDynamicShortcuts(Arrays.asList(sNew, sDeb));
        } catch (Throwable ignored) {
            // Best-effort: some test/ROM environments may not support dynamic shortcuts.
        }
    }

    /** Opens the most recently used terminal window, or creates the first one. */
    static void open(Context context) {
        pruneDeadSlots();
        WindowSlot existing = findPreferredSlot(-1);
        if (existing != null && bringToFront(context, existing)) return;
        openNewWindow(context, false);
    }

    /** Launches a brand-new independent terminal card in Recents. */
    static void openNewWindow(Context context, boolean debian) {
        pruneDeadSlots();
        WindowSlot created = createSlot(debian);
        Intent intent = new Intent(ACTION_NEW_WINDOW, windowUri(created.id), context, TerminalActivity.class);
        intent.putExtra(EXTRA_WINDOW_ID, created.id);
        intent.putExtra(EXTRA_DEBIAN, debian);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT
                | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                | Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(intent);
    }

    private static Uri windowUri(int id) {
        return Uri.parse("agy-terminal://window/" + id);
    }

    private static WindowSlot createSlot(boolean debian) {
        int id = nextWindowId++;
        WindowSlot s = new WindowSlot(id, debian);
        SLOTS.put(id, s);
        return s;
    }

    private static void pruneDeadSlots() {
        Iterator<Map.Entry<Integer, WindowSlot>> it = SLOTS.entrySet().iterator();
        while (it.hasNext()) {
            WindowSlot s = it.next().getValue();
            if (!s.alive() && s.shown == null) {
                if (lastActiveWindowId == s.id) lastActiveWindowId = -1;
                it.remove();
            }
        }
    }

    private static WindowSlot findPreferredSlot(int excludeId) {
        WindowSlot last = SLOTS.get(lastActiveWindowId);
        if (last != null && last.id != excludeId && (last.alive() || last.shown != null)) {
            return last;
        }
        WindowSlot fallback = null;
        for (WindowSlot s : SLOTS.values()) {
            if (s.id != excludeId && (s.alive() || s.shown != null)) fallback = s;
        }
        return fallback;
    }

    private static boolean bringToFront(Context context, WindowSlot target) {
        if (target == null) return false;
        try {
            ActivityManager am = context.getSystemService(ActivityManager.class);
            if (am != null && target.taskId != -1) {
                for (ActivityManager.AppTask task : am.getAppTasks()) {
                    ActivityManager.RecentTaskInfo info = task.getTaskInfo();
                    if (info != null && (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ? info.taskId : info.id) == target.taskId) {
                        task.moveToFront();
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
            // Fall through to intent launch.
        }
        if (target.alive()) {
            Intent intent = new Intent(ACTION_NEW_WINDOW, windowUri(target.id), context, TerminalActivity.class);
            intent.putExtra(EXTRA_WINDOW_ID, target.id);
            intent.putExtra(EXTRA_DEBIAN, target.debian);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT | Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            return true;
        }
        return false;
    }

    /** Back as Settings' pages go back (Motion.pop): away to the right, the conversation coming up from under. */
    @Override public void finish() {
        super.finish();
        if (slot != null) {
            overridePendingTransition(R.anim.page_under_in, R.anim.page_out);
        }
    }

    @Override protected void onCreate(Bundle state) {
        Themes.applyTheme(this);
        super.onCreate(state);
        publishShortcuts(this);

        Userland userland = new Userland(this);
        if (!userland.ready()) {
            Toast.makeText(this, "运行环境还没准备好", Toast.LENGTH_SHORT).show();
            finishAndRemoveTask();
            overridePendingTransition(0, 0);
            return;
        }

        pruneDeadSlots();
        slot = resolveSlot(state, getIntent());
        if (slot == null) {
            // Redirected to an already open terminal card.
            finishAndRemoveTask();
            overridePendingTransition(0, 0);
            return;
        }
        slot.taskId = getTaskId();
        lastActiveWindowId = slot.id;
        updateTaskDescription();

        textSizeDp = Math.max(7, Math.min(28,
                getSharedPreferences("app", MODE_PRIVATE).getInt("terminalTextSizeDp", textSizeDp)));
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.color(this, R.color.bg));
        Themes.window(getWindow(), this);
        applyColors();
        view = new TerminalView(this, null);
        view.setTerminalViewClient(this);
        view.setFocusable(true);
        view.setFocusableInTouchMode(true);

        FrameLayout stage = new FrameLayout(this);
        stage.setBackgroundColor(Ui.color(this, R.color.bg));
        stage.setPadding(Ui.dp(this, 8), Ui.dp(this, 4), Ui.dp(this, 8), 0);
        host = new TerminalHost(this, view, new TerminalHost.Listener() {
            @Override public void onTap() { showKeyboard(); }
            @Override public void onScaleStep(int delta) { stepTextSize(delta); }
            @Override public void onScrollStateChanged(boolean scrolledUp, int linesFromBottom) {
                updateJumpPill(scrolledUp, linesFromBottom);
            }
        });
        host.setTextSizePx(Ui.dp(this, textSizeDp)); // makes the renderer (monospace): before anything else on the view
        stage.addView(host, new FrameLayout.LayoutParams(-1, -1));
        stage.addView(buildJumpPill(), jumpPillParams());
        root.addView(stage, new LinearLayout.LayoutParams(-1, 0, 1));

        View divider = new View(this);
        divider.setBackgroundColor(Themes.alpha(Ui.color(this, R.color.border), 0.35f));
        root.addView(divider, new LinearLayout.LayoutParams(-1, Math.max(1, Ui.dp(this, 0.75f))));
        root.addView(keys(), new LinearLayout.LayoutParams(-1, Ui.dp(this, 48)));
        setContentView(root);

        slot.shown = this;
        if (slot.session != null && slot.session.isRunning()) {
            slot.session.updateTerminalSessionClient(this);
            attach();
            return;
        }
        if (slot.starting) return;
        startSession(userland, slot);
    }

    private WindowSlot resolveSlot(Bundle state, Intent intent) {
        if (state != null && state.containsKey(STATE_WINDOW_ID)) {
            int savedId = state.getInt(STATE_WINDOW_ID, -1);
            WindowSlot saved = SLOTS.get(savedId);
            if (saved != null) return saved;
            boolean savedDebian = state.getBoolean(STATE_DEBIAN,
                    intent != null && (intent.getBooleanExtra(EXTRA_DEBIAN, false)
                            || ACTION_SHORTCUT_DEBIAN.equals(intent.getAction())));
            WindowSlot recreated = new WindowSlot(savedId, savedDebian);
            SLOTS.put(savedId, recreated);
            if (nextWindowId <= savedId) nextWindowId = savedId + 1;
            return recreated;
        }

        String action = intent != null ? intent.getAction() : null;
        if (ACTION_SHORTCUT_NEW.equals(action)) {
            return createSlot(false);
        }
        if (ACTION_SHORTCUT_DEBIAN.equals(action)) {
            return createSlot(true);
        }
        if (intent != null && intent.hasExtra(EXTRA_WINDOW_ID)) {
            int requestedId = intent.getIntExtra(EXTRA_WINDOW_ID, -1);
            WindowSlot existing = SLOTS.get(requestedId);
            if (existing != null) return existing;
            WindowSlot created = new WindowSlot(requestedId, intent.getBooleanExtra(EXTRA_DEBIAN, false));
            SLOTS.put(requestedId, created);
            if (nextWindowId <= requestedId) nextWindowId = requestedId + 1;
            return created;
        }

        // Standard launcher tap: prefer returning to an already open terminal card instead of spawning duplicates.
        WindowSlot preferred = findPreferredSlot(-1);
        if (preferred != null && preferred.taskId != getTaskId() && bringToFront(this, preferred)) {
            return null;
        }
        return createSlot(false);
    }

    private void startSession(Userland userland, WindowSlot targetSlot) {
        targetSlot.starting = true;
        android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
        // Getting the userland ready writes files (and may copy Shizuku's dex): not on the main thread.
        new Thread(() -> {
            List<String> cmd;
            try {
                cmd = targetSlot.debian
                        ? userland.command(true, "/bin/bash", "-lc", DEBIAN_SHELL_CMD)
                        : userland.command(true, "/bin/bash", "-l");
            } catch (IOException e) {
                main.post(() -> {
                    targetSlot.starting = false;
                    SLOTS.remove(targetSlot.id);
                    TerminalActivity target = targetSlot.shown;
                    if (target == null || target.isFinishing() || target.isDestroyed()) return;
                    Toast.makeText(target, "启动终端失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
                    target.finishAndRemoveTask();
                });
                return;
            }
            main.post(() -> {
                targetSlot.starting = false;
                TerminalActivity target = targetSlot.shown;
                if (target == null || target.isFinishing() || target.isDestroyed()) {
                    SLOTS.remove(targetSlot.id);
                    return;
                }
                if (targetSlot.session != null && targetSlot.session.isRunning()) {
                    targetSlot.session.updateTerminalSessionClient(target);
                    target.attach();
                    return;
                }
                targetSlot.session = new TerminalSession(
                        cmd.get(0), userland.base.getPath(), cmd.toArray(new String[0]),
                        userland.env(), 3000, target);
                target.attach();
            });
        }, "terminal-start-" + targetSlot.id).start();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent == null) return;
        String action = intent.getAction();
        // If the launcher stripped FLAG_ACTIVITY_MULTIPLE_TASK and reused an existing card,
        // still spawn a genuine independent window card.
        if (ACTION_SHORTCUT_NEW.equals(action)) {
            openNewWindow(this, false);
        } else if (ACTION_SHORTCUT_DEBIAN.equals(action)) {
            openNewWindow(this, true);
        }
    }

    @Override protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (slot != null) {
            outState.putInt(STATE_WINDOW_ID, slot.id);
            outState.putBoolean(STATE_DEBIAN, slot.debian);
        }
    }

    @Override protected void onResume() {
        super.onResume();
        if (slot == null) return;
        slot.taskId = getTaskId();
        lastActiveWindowId = slot.id;
        updateTaskDescription();
        if (slot.session != null && slot.session.isRunning() && slot.shown != this && view != null) {
            slot.session.updateTerminalSessionClient(this);
            attach();
        }
    }

    private void attach() {
        if (slot == null || slot.session == null) return;
        slot.shown = this;
        view.attachSession(slot.session);
        if (slot.session.getEmulator() != null) slot.session.getEmulator().mColors.reset(); // a shell from before: new colours
        host.resetToBottom();
        view.requestFocus();
    }

    private void updateTaskDescription() {
        if (slot == null) return;
        String title = slot.displayTitle();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                setTaskDescription(new ActivityManager.TaskDescription(
                        title, R.mipmap.ic_terminal_launcher, Ui.color(this, R.color.bg)));
            } else {
                setTaskDescription(new ActivityManager.TaskDescription(title));
            }
        } catch (Throwable ignored) {
            // Keep default label if platform rejects task description.
        }
    }

    private static void terminateSession(TerminalSession s) {
        if (s == null) return;
        s.updateTerminalSessionClient(AWAY);
        int pid = s.getPid();
        s.finishIfRunning();
        if (pid > 0 && s.isRunning()) {
            Thread killer = new Thread(() -> {
                String p = String.valueOf(pid);
                Userland.suCapture(
                        "kill -1 -" + p + " " + p + " 2>/dev/null; "
                        + "kill -15 -" + p + " " + p + " 2>/dev/null; "
                        + "for i in 1 2 3 4 5 6 7 8 9 10; do "
                        + "  [ -d /proc/" + p + " ] || exit 0; "
                        + "  sleep 0.1 2>/dev/null || { sleep 1; break; }; "
                        + "done; "
                        + "[ -d /proc/" + p + " ] && kill -9 -" + p + " " + p + " 2>/dev/null; "
                        + "true", 5);
            }, "terminal-kill-" + pid);
            killer.setDaemon(true);
            killer.start();
        }
    }

    private void closeCurrentWindow() {
        if (slot != null) {
            TerminalSession s = slot.session;
            slot.session = null;
            slot.shown = null;
            SLOTS.remove(slot.id);
            if (lastActiveWindowId == slot.id) lastActiveWindowId = -1;
            terminateSession(s);
        }
        finishAndRemoveTask();
    }

    private void showWindowMenu(View anchor) {
        PopupMenu menu = new PopupMenu(this, anchor);
        Menu m = menu.getMenu();
        final int ID_NEW = 1;
        final int ID_DEBIAN = 2;
        final int ID_CLOSE = 3;
        final int ID_SWITCH_BASE = 1000;

        m.add(0, ID_NEW, 0, "新建终端窗口");
        m.add(0, ID_DEBIAN, 1, "新建 Debian 容器");

        List<WindowSlot> others = new ArrayList<>();
        pruneDeadSlots();
        int currentId = slot != null ? slot.id : -1;
        for (WindowSlot s : SLOTS.values()) {
            if (s.id != currentId && (s.alive() || s.shown != null)) others.add(s);
        }
        for (int i = 0; i < others.size(); i++) {
            m.add(1, ID_SWITCH_BASE + i, 10 + i, "切到 " + others.get(i).displayTitle());
        }
        m.add(2, ID_CLOSE, 99, "关闭当前窗口");

        menu.setOnMenuItemClickListener(item -> {
            int itemId = item.getItemId();
            if (itemId == ID_NEW) {
                openNewWindow(this, false);
                return true;
            }
            if (itemId == ID_DEBIAN) {
                openNewWindow(this, true);
                return true;
            }
            if (itemId == ID_CLOSE) {
                closeCurrentWindow();
                return true;
            }
            if (itemId >= ID_SWITCH_BASE) {
                int idx = itemId - ID_SWITCH_BASE;
                if (idx >= 0 && idx < others.size()) {
                    bringToFront(this, others.get(idx));
                }
                return true;
            }
            return false;
        });
        menu.show();
    }

    /** Detaches the UI; ends the shell only if the user explicitly closed/swiped this window away. */
    @Override protected void onDestroy() {
        if (slot != null) {
            boolean wasOwner = (slot.shown == this);
            if (wasOwner) {
                slot.shown = null;
                if (slot.session != null) slot.session.updateTerminalSessionClient(AWAY);
            }
            if (isFinishing() && !isChangingConfigurations() && (wasOwner || slot.shown == null)) {
                TerminalSession s = slot.session;
                slot.session = null;
                SLOTS.remove(slot.id);
                if (lastActiveWindowId == slot.id) lastActiveWindowId = -1;
                terminateSession(s);
            }
        }
        super.onDestroy();
    }

    /** The shell's reports while no screen shows it: only its end matters. */
    private static final TerminalSessionClient AWAY = new TerminalSessionClient() {
        @Override public void onTextChanged(TerminalSession s) {}
        @Override public void onTitleChanged(TerminalSession s) {}
        @Override public void onSessionFinished(TerminalSession s) {
            Iterator<Map.Entry<Integer, WindowSlot>> it = SLOTS.entrySet().iterator();
            while (it.hasNext()) {
                WindowSlot w = it.next().getValue();
                if (w.session == s) {
                    w.session = null;
                    if (lastActiveWindowId == w.id) lastActiveWindowId = -1;
                    it.remove();
                    break;
                }
            }
        }
        @Override public void onCopyTextToClipboard(TerminalSession s, String text) {}
        @Override public void onPasteTextFromClipboard(TerminalSession s) {}
        @Override public void onBell(TerminalSession s) {}
        @Override public void onColorsChanged(TerminalSession s) {}
        @Override public void onTerminalCursorStateChange(boolean state) {}
        @Override public Integer getTerminalCursorStyle() { return null; }
        @Override public void logError(String tag, String message) {}
        @Override public void logWarn(String tag, String message) {}
        @Override public void logInfo(String tag, String message) {}
        @Override public void logDebug(String tag, String message) {}
        @Override public void logVerbose(String tag, String message) {}
        @Override public void logStackTraceWithMessage(String tag, String message, Exception e) {}
        @Override public void logStackTrace(String tag, Exception e) {}
    };

    /**
     * The app's own colours: its background and text, and in the light theme ANSI colours dark
     * enough to read on it (the standard ones are made for a black screen).
     */
    private void applyColors() {
        java.util.Properties p = new java.util.Properties();
        p.put("background", hex(Ui.color(this, R.color.bg)));
        p.put("foreground", hex(Ui.color(this, R.color.text)));
        p.put("cursor", hex(Ui.color(this, R.color.accent)));
        boolean night = Themes.dark(this);
        String[] ansi = night
                ? new String[]{"#000000", "#cd3131", "#0dbc79", "#e5e510", "#2472c8", "#bc3fbc", "#11a8cd", "#e5e5e5",
                        "#666666", "#f14c4c", "#23d18b", "#f5f543", "#3b8eea", "#d670d6", "#29b8db", "#ffffff"}
                : new String[]{"#1f1e1d", "#c4261d", "#1e7a34", "#946200", "#1f56c7", "#a2349f", "#0e7584", "#6b6a66",
                        "#5c5b57", "#d93a2f", "#2a9145", "#a87400", "#3567d9", "#b842b4", "#148a9b", "#3d3c39"};
        for (int i = 0; i < ansi.length; i++) p.put("color" + i, ansi[i]);
        com.termux.terminal.TerminalColors.COLOR_SCHEME.updateWith(p);
    }

    private static String hex(int color) { return String.format("#%06x", color & 0xFFFFFF); }

    /**
     * Back (the button or the system's swipe) moves this terminal card to the background so the
     * user can switch between multiple windows in Recents; ending a text selection comes first.
     */
    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        if (e.getKeyCode() != KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(e);
        if (e.getAction() == KeyEvent.ACTION_UP && !e.isCanceled()) {
            if (view != null && view.isSelectingText()) view.stopTextSelectionMode();
            else moveTaskToBack(true);
        }
        return true;
    }

    /** ESC, TAB, CTRL, ALT, arrows on the first screen (8 keys), followed by + and extra keys when scrolled. */
    private View keys() {
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setBackgroundColor(Ui.color(this, R.color.surfaceLow));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, 0, Ui.dp(this, 6), 0);

        LinearLayout firstPage = new LinearLayout(this);
        firstPage.setOrientation(LinearLayout.HORIZONTAL);
        firstPage.setGravity(Gravity.CENTER_VERTICAL);
        firstPage.setPadding(Ui.dp(this, 6), Ui.dp(this, 6), Ui.dp(this, 6), Ui.dp(this, 6));
        fitFirstPageKey(key(firstPage, "ESC", () -> view.handleKeyCode(KeyEvent.KEYCODE_ESCAPE, 0)));
        fitFirstPageKey(key(firstPage, "TAB", () -> sendKey(KeyEvent.KEYCODE_TAB)));
        ctrlKey = fitFirstPageKey(key(firstPage, "CTRL", () -> { ctrl = !ctrl; paint(); }, false));
        altKey = fitFirstPageKey(key(firstPage, "ALT", () -> { alt = !alt; paint(); }, false));
        fitFirstPageKey(repeatableKey(firstPage, "←", () -> sendKey(KeyEvent.KEYCODE_DPAD_LEFT)));
        fitFirstPageKey(repeatableKey(firstPage, "↓", () -> sendKey(KeyEvent.KEYCODE_DPAD_DOWN)));
        fitFirstPageKey(repeatableKey(firstPage, "↑", () -> sendKey(KeyEvent.KEYCODE_DPAD_UP)));
        fitFirstPageKey(repeatableKey(firstPage, "→", () -> sendKey(KeyEvent.KEYCODE_DPAD_RIGHT)));

        int initW = getResources().getDisplayMetrics().widthPixels;
        LinearLayout.LayoutParams firstLp = new LinearLayout.LayoutParams(initW, -1);
        row.addView(firstPage, firstLp);
        scroll.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int w = r - l;
            if (w > 0 && firstLp.width != w) {
                firstLp.width = w;
                firstPage.post(() -> firstPage.setLayoutParams(firstLp));
            }
        });

        addNewWindowKey(row);
        key(row, "PGUP", () -> host.pageBy(-0.85f), false);
        key(row, "PGDN", () -> host.pageBy(0.85f), false);
        for (String c : new String[]{"/", "-", "|", "~", "*", "&", "$", ">"}) key(row, c, () -> type(c.codePointAt(0)));
        key(row, "粘贴", this::paste);
        scroll.addView(row, new FrameLayout.LayoutParams(-2, -1));
        paint();
        return scroll;
    }

    private TextView fitFirstPageKey(TextView k) {
        k.setMinWidth(0);
        k.setSingleLine(true);
        k.setPadding(Ui.dp(this, 2), 0, Ui.dp(this, 2), 0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, Ui.dp(this, 34), 1f);
        lp.setMargins(Ui.dp(this, 3f), 0, Ui.dp(this, 3f), 0);
        k.setLayoutParams(lp);
        return k;
    }

    private void addNewWindowKey(LinearLayout row) {
        TextView k = new TextView(this);
        k.setText("+");
        k.setTextColor(Ui.color(this, R.color.accent));
        k.setTextSize(17);
        k.setTypeface(Ui.MEDIUM);
        k.setGravity(Gravity.CENTER);
        k.setPadding(Ui.dp(this, 10), 0, Ui.dp(this, 10), 0);
        k.setMinWidth(Ui.dp(this, 36));
        k.setContentDescription("新建终端窗口（长按更多选项）");
        k.setBackground(Ui.press(this, Ui.round(Ui.color(this, R.color.surface2), Ui.dp(this, 10)), Ui.dp(this, 10)));
        k.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
            openNewWindow(this, false);
        });
        k.setOnLongClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            showWindowMenu(v);
            return true;
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, Ui.dp(this, 34));
        lp.setMargins(Ui.dp(this, 2.5f), 0, Ui.dp(this, 2.5f), 0);
        row.addView(k, lp);
    }

    private static final long KEY_REPEAT_INITIAL_MS = 380L;
    private static final long KEY_REPEAT_INTERVAL_MS = 65L;

    private TextView repeatableKey(LinearLayout row, String label, Runnable action) {
        TextView k = new TextView(this);
        k.setText(label);
        k.setTextColor(Ui.color(this, R.color.text));
        k.setTextSize(13);
        k.setTypeface(Ui.MEDIUM);
        k.setGravity(Gravity.CENTER);
        k.setPadding(Ui.dp(this, 9), 0, Ui.dp(this, 9), 0);
        k.setMinWidth(Ui.dp(this, 36));
        k.setBackground(Ui.press(this, Ui.round(Ui.color(this, R.color.surface2), Ui.dp(this, 10)), Ui.dp(this, 10)));
        final boolean[] repeated = {false};
        final Runnable repeatTick = new Runnable() {
            @Override public void run() {
                if (isFinishing() || isDestroyed() || !k.isAttachedToWindow() || !k.isPressed()) return;
                if (slot == null || slot.shown != TerminalActivity.this || slot.session == null) return;
                if (!repeated[0]) {
                    repeated[0] = true;
                    k.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                }
                action.run();
                if (host != null && host.isScrolledUp()) host.scrollToBottom(true);
                k.postDelayed(this, KEY_REPEAT_INTERVAL_MS);
            }
        };
        k.setOnTouchListener((v, e) -> {
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN) {
                repeated[0] = false;
                v.removeCallbacks(repeatTick);
                v.postDelayed(repeatTick, KEY_REPEAT_INITIAL_MS);
            } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                v.removeCallbacks(repeatTick);
            }
            return false;
        });
        k.setOnClickListener(v -> {
            v.removeCallbacks(repeatTick);
            if (repeated[0]) {
                repeated[0] = false;
                return;
            }
            if (slot == null || slot.shown != this || slot.session == null) return;
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
            action.run();
            if (host != null && host.isScrolledUp()) host.scrollToBottom(true);
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, Ui.dp(this, 34));
        lp.setMargins(Ui.dp(this, 2.5f), 0, Ui.dp(this, 2.5f), 0);
        row.addView(k, lp);
        return k;
    }

    private TextView key(LinearLayout row, String label, Runnable action) {
        return key(row, label, action, true);
    }

    private TextView key(LinearLayout row, String label, Runnable action, boolean followBottom) {
        TextView k = new TextView(this);
        k.setText(label);
        k.setTextColor(Ui.color(this, R.color.text));
        k.setTextSize(13);
        k.setTypeface(Ui.MEDIUM);
        k.setGravity(Gravity.CENTER);
        k.setPadding(Ui.dp(this, 9), 0, Ui.dp(this, 9), 0);
        k.setMinWidth(Ui.dp(this, 36));
        k.setBackground(Ui.press(this, Ui.round(Ui.color(this, R.color.surface2), Ui.dp(this, 10)), Ui.dp(this, 10)));
        k.setOnClickListener(v -> {
            if (slot == null || slot.shown != this || slot.session == null) return; // once the shell is up
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
            action.run();
            if (followBottom && host != null && host.isScrolledUp()) host.scrollToBottom(true);
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, Ui.dp(this, 34));
        lp.setMargins(Ui.dp(this, 2.5f), 0, Ui.dp(this, 2.5f), 0);
        row.addView(k, lp);
        return k;
    }

    private LinearLayout buildJumpPill() {
        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setPadding(Ui.dp(this, 12), Ui.dp(this, 7), Ui.dp(this, 14), Ui.dp(this, 7));
        pill.setBackground(Ui.press(this, Ui.round(Ui.color(this, R.color.surface2), Ui.dp(this, 18),
                Math.max(1, Ui.dp(this, 0.8f)), Themes.alpha(Ui.color(this, R.color.borderStrong), 0.45f)), Ui.dp(this, 18)));
        pill.setElevation(Ui.dp(this, 4));
        ImageView arrow = Ui.icon(this, R.drawable.ic_arrow_down, 15, R.color.accent);
        pill.addView(arrow);
        jumpBottomLabel = Ui.text(this, "回到底部", 12.5f, R.color.text);
        jumpBottomLabel.setTypeface(Ui.MEDIUM);
        jumpBottomLabel.setPadding(Ui.dp(this, 5), 0, 0, 0);
        pill.addView(jumpBottomLabel);
        pill.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
            host.scrollToBottom(true);
        });
        pill.setVisibility(View.GONE);
        pill.setAlpha(0f);
        jumpBottomPill = pill;
        return pill;
    }

    private FrameLayout.LayoutParams jumpPillParams() {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.END);
        lp.setMargins(0, 0, Ui.dp(this, 10), Ui.dp(this, 12));
        return lp;
    }

    private void updateJumpPill(boolean scrolledUp, int linesFromBottom) {
        if (jumpBottomPill == null) return;
        if (scrolledUp) {
            jumpBottomLabel.setText(linesFromBottom >= 10 ? "回到底部 · " + linesFromBottom + "行" : "回到底部");
        }
        if (scrolledUp == jumpVisible) return;
        jumpVisible = scrolledUp;
        jumpBottomPill.animate().cancel();
        if (scrolledUp) {
            jumpBottomPill.setVisibility(View.VISIBLE);
            jumpBottomPill.setTranslationY(Ui.dp(this, 8));
            jumpBottomPill.animate().alpha(1f).translationY(0f).setDuration(160).start();
        } else {
            jumpBottomPill.animate().alpha(0f).translationY(Ui.dp(this, 8)).setDuration(140)
                    .withEndAction(() -> {
                        if (!jumpVisible) jumpBottomPill.setVisibility(View.GONE);
                    }).start();
        }
    }

    private void stepTextSize(int delta) {
        int next = Math.max(7, Math.min(28, textSizeDp + delta));
        if (next == textSizeDp) return;
        textSizeDp = next;
        getSharedPreferences("app", MODE_PRIVATE).edit().putInt("terminalTextSizeDp", textSizeDp).apply();
        host.setTextSizePx(Ui.dp(this, textSizeDp));
    }

    private void paint() {
        if (ctrlKey == null || altKey == null) return;
        styleKey(ctrlKey, ctrl);
        styleKey(altKey, alt);
    }

    private void styleKey(TextView k, boolean active) {
        k.setTextColor(Ui.color(this, active ? R.color.onUser : R.color.text));
        k.setBackground(Ui.press(this, Ui.round(Ui.color(this, active ? R.color.user : R.color.surface2), Ui.dp(this, 10)), Ui.dp(this, 10)));
    }

    private void sendKey(int keyCode) {
        int mod = (readControlKey() ? KeyHandler.KEYMOD_CTRL : 0)
                | (readAltKey() ? KeyHandler.KEYMOD_ALT : 0);
        view.handleKeyCode(keyCode, mod);
    }

    private void type(int codePoint) {
        view.inputCodePoint(codePoint, readControlKey(), readAltKey());
    }

    private void paste() {
        ClipboardManager cm = getSystemService(ClipboardManager.class);
        ClipData clip = cm.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) return;
        CharSequence text = clip.getItemAt(0).coerceToText(this);
        if (text != null && slot != null && slot.session != null && slot.session.getEmulator() != null) {
            slot.session.getEmulator().paste(text.toString());
        }
    }

    private void showKeyboard() {
        view.requestFocus();
        getSystemService(InputMethodManager.class).showSoftInput(view, 0);
    }

    // ---- TerminalSessionClient ----

    @Override public void onTextChanged(TerminalSession s) {
        if (isFinishing() || isDestroyed()) return;
        if (host != null) host.onSessionTextChanged();
    }
    @Override public void onTitleChanged(TerminalSession s) {
        if (isFinishing() || isDestroyed()) return;
        if (slot != null && slot.session == s) {
            slot.shellTitle = s.getTitle();
            updateTaskDescription();
        }
    }
    @Override public void onSessionFinished(TerminalSession s) {
        if (isFinishing() || isDestroyed()) return;
        if (slot != null && slot.session == s) {
            slot.session = null;
            SLOTS.remove(slot.id);
            if (lastActiveWindowId == slot.id) lastActiveWindowId = -1;
        }
        finishAndRemoveTask();
    }
    @Override public void onCopyTextToClipboard(TerminalSession s, String text) {
        getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("终端", text));
        Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show();
    }
    @Override public void onPasteTextFromClipboard(TerminalSession s) {
        if (host != null && host.isScrolledUp()) host.resetToBottom();
        paste();
    }
    @Override public void onBell(TerminalSession s) {}
    @Override public void onColorsChanged(TerminalSession s) {}
    @Override public void onTerminalCursorStateChange(boolean state) {}
    @Override public Integer getTerminalCursorStyle() { return null; }

    // ---- TerminalViewClient ----

    @Override public float onScale(float scale) {
        if (scale < 0.9f || scale > 1.1f) {
            stepTextSize(scale > 1 ? 1 : -1);
            return 1f;
        }
        return scale;
    }
    @Override public void onSingleTapUp(MotionEvent e) { showKeyboard(); }
    @Override public boolean shouldBackButtonBeMappedToEscape() { return false; }
    @Override public boolean shouldEnforceCharBasedInput() { return false; }
    @Override public boolean shouldUseCtrlSpaceWorkaround() { return false; }
    @Override public boolean isTerminalViewSelected() { return true; }
    @Override public void copyModeChanged(boolean copyMode) {}
    @Override public boolean onKeyDown(int keyCode, KeyEvent e, TerminalSession s) {
        if (!KeyEvent.isModifierKey(keyCode)
                && (e == null || !e.isSystem())
                && keyCode != KeyEvent.KEYCODE_BACK
                && keyCode != KeyEvent.KEYCODE_HOME
                && keyCode != KeyEvent.KEYCODE_POWER
                && keyCode != KeyEvent.KEYCODE_VOLUME_UP
                && keyCode != KeyEvent.KEYCODE_VOLUME_DOWN
                && keyCode != KeyEvent.KEYCODE_VOLUME_MUTE) {
            if (host != null && host.isScrolledUp()) host.resetToBottom();
        }
        return false;
    }
    @Override public boolean onKeyUp(int keyCode, KeyEvent e) { return false; }
    @Override public boolean onLongPress(MotionEvent e) { return false; }
    @Override public boolean readControlKey() {
        boolean on = ctrl;
        if (on) { ctrl = false; paint(); }
        return on;
    }
    @Override public boolean readAltKey() {
        boolean on = alt;
        if (on) { alt = false; paint(); }
        return on;
    }
    @Override public boolean readShiftKey() { return false; }
    @Override public boolean readFnKey() { return false; }
    @Override public boolean onCodePoint(int codePoint, boolean ctrlDown, TerminalSession s) {
        if (host != null && host.isScrolledUp()) host.resetToBottom();
        return false;
    }
    @Override public void onEmulatorSet() {}

    // ---- logging (both interfaces) ----

    @Override public void logError(String tag, String message) {}
    @Override public void logWarn(String tag, String message) {}
    @Override public void logInfo(String tag, String message) {}
    @Override public void logDebug(String tag, String message) {}
    @Override public void logVerbose(String tag, String message) {}
    @Override public void logStackTraceWithMessage(String tag, String message, Exception e) {}
    @Override public void logStackTrace(String tag, Exception e) {}
}
