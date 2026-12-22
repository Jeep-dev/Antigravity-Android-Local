package com.jeep.antigravity;

import android.app.ActivityManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Keeps the bridge (and so agy) running in this app's own process tree: a foreground
 * service that holds a partial wake lock only while the bridge is starting or actively
 * running a turn/RPC/dictation, releasing it as soon as the bridge goes idle.
 */
public final class BridgeService extends Service {
    static final String START = "start";
    static final String ATTACH = "attach";
    static final String EXTRA_REASON = "reason";
    private static final String CHANNEL = "bridge";
    private static final long WAKE_START_TIMEOUT_MS = 35_000;

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private Userland userland;
    private final Object wakeLock = new Object();
    private PowerManager.WakeLock wake;
    private LocalSocket wakeSocket;
    private volatile long wakeStartAt;
    private final Object procLock = new Object();
    /** The bridge's process: set and cleared under procLock, read by the watcher and onDestroy. */
    private volatile Process proc;
    /** When attached to an already-running root bridge without replacing it: its PID (0 otherwise). */
    private volatile int attachedPid;
    private volatile boolean destroyed;
    /** True only when the user swiped the app away (never on system recreation/reclaim). */
    private volatile boolean closingByUser;
    private volatile boolean bridgeStoppedByUser;
    /** Restarts after the bridge died on its own, in the last minute: a crash loop stops at three. */
    private final long[] deaths = new long[3];
    private int deathCount;
    /** The phone's time zone changed: the next agy started gets the new one. */
    private final BroadcastReceiver zone = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            String id = intent.getStringExtra(Intent.EXTRA_TIMEZONE);
            try {
                worker.execute(() -> writeTimeZone(id));
            } catch (java.util.concurrent.RejectedExecutionException e) {
                // the service was stopped meanwhile
            }
        }
    };

    /** Asks the service to (re)start the bridge. */
    static void start(Context context, String reason) {
        Intent i = new Intent(context, BridgeService.class).setAction(START).putExtra(EXTRA_REASON, reason);
        context.startForegroundService(i);
    }

    /** Ensures the foreground service is running and tracking an already-live bridge without restarting it. */
    static void attach(Context context, String reason) {
        Intent i = new Intent(context, BridgeService.class).setAction(ATTACH).putExtra(EXTRA_REASON, reason);
        context.startForegroundService(i);
    }

    @Override public void onCreate() {
        super.onCreate();
        userland = new Userland(this);
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "后台运行", NotificationManager.IMPORTANCE_LOW));
        Intent open = new Intent(this, MainActivity.class).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Notification n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_terminal)
                .setContentTitle("Antigravity 正在运行")
                .setContentText("保持后台运行，切出去也不会断")
                .setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE))
                .setOngoing(true)
                .build();
        startForeground(1, n);
        wake = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "antigravity:bridge");
        wake.setReferenceCounted(false);
        registerReceiver(zone, new IntentFilter(Intent.ACTION_TIMEZONE_CHANGED));
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (closingByUser || destroyed) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        String action = intent == null ? ATTACH : intent.getAction();
        String reason = intent == null ? "service restarted by the system" : intent.getStringExtra(EXTRA_REASON);
        String why = reason == null ? "" : reason;
        try {
            if (ATTACH.equals(action)) {
                worker.execute(() -> attachRunning(why));
            } else {
                worker.execute(() -> run(why));
            }
        } catch (java.util.concurrent.RejectedExecutionException e) {
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onTaskRemoved(Intent rootIntent) {
        ComponentName removedComp = rootIntent != null ? rootIntent.getComponent() : null;
        boolean removedMain = removedComp == null
                || MainActivity.class.getName().equals(removedComp.getClassName());
        boolean hasOtherTask = false;
        if (!removedMain) {
            try {
                ActivityManager am = getSystemService(ActivityManager.class);
                if (am != null) {
                    for (ActivityManager.AppTask task : am.getAppTasks()) {
                        ActivityManager.RecentTaskInfo info = task.getTaskInfo();
                        if (info == null || info.baseIntent == null || info.baseIntent.getComponent() == null) continue;
                        if (MainActivity.class.getName().equals(info.baseIntent.getComponent().getClassName())) {
                            hasOtherTask = true;
                            break;
                        }
                    }
                }
            } catch (Throwable ignored) {
                // fall through and close
            }
        }
        if (hasOtherTask) return;
        shutdownForUserSwipe("task removed");
    }

    private void shutdownForUserSwipe(String reason) {
        Process p;
        synchronized (procLock) {
            if (closingByUser) return;
            closingByUser = true;
            destroyed = true;
            p = proc;
            proc = null;
            attachedPid = 0;
        }
        log("closing bridge (" + reason + ")");
        closeWakeSocket();
        worker.shutdownNow();
        setWake(false, reason);
        Userland u = userland;
        Thread stopper = new Thread(() -> {
            int pid = u.stopBridge(true);
            if (p != null) {
                if (pid > 0) p.destroy();
                else p.destroyForcibly();
            }
            bridgeStoppedByUser = true;
        }, "bridge-swipe-stop");
        stopper.start();
        try {
            // Wait long enough for su to send SIGTERM and bridge.py to stop agy before killing ourselves.
            stopper.join(5000);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        stopForeground(true);
        stopSelf();
        android.os.Process.killProcess(android.os.Process.myPid());
    }

    @Override public void onDestroy() {
        try {
            unregisterReceiver(zone);
        } catch (IllegalArgumentException ignored) {
            // already unregistered
        }
        Process p;
        boolean shouldStopBridge;
        synchronized (procLock) {
            destroyed = true;
            p = proc;
            proc = null; // its watcher must not start another on the stopped worker
            attachedPid = 0;
            shouldStopBridge = closingByUser && !bridgeStoppedByUser;
        }
        closeWakeSocket();
        worker.shutdownNow();
        setWake(false, "service destroyed");
        if (shouldStopBridge) {
            Userland u = userland;
            Thread stopper = new Thread(() -> {
                int pid = u.stopBridge(true);
                if (p != null) {
                    if (pid > 0) p.destroy();
                    else p.destroyForcibly();
                }
                bridgeStoppedByUser = true;
            }, "bridge-destroy");
            stopper.start();
            try {
                stopper.join(4000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        super.onDestroy();
    }

    private void setWake(boolean hold, String why) {
        synchronized (wakeLock) {
            if (wake == null) return;
            if (hold && destroyed) return;
            boolean held = wake.isHeld();
            if (hold && !held) {
                wake.acquire();
                log("wakelock acquired (" + why + ")");
            } else if (!hold && held) {
                wake.release();
                log("wakelock released (" + why + ")");
            }
        }
    }

    private void closeWakeSocket() {
        LocalSocket s;
        synchronized (procLock) {
            s = wakeSocket;
            wakeSocket = null;
        }
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
                // already closed
            }
        }
    }

    /** Keeps foreground service priority on an already-running bridge without restarting it. */
    private void attachRunning(String reason) {
        if (destroyed || closingByUser) return;
        synchronized (procLock) {
            if (proc != null || attachedPid > 0) return;
        }
        if (!userland.ready()) {
            log("attach skipped (" + reason + "): the userland is not unpacked");
            return;
        }
        int pid = userland.bridgePid();
        if (pid <= 0) {
            run(reason);
            return;
        }
        synchronized (procLock) {
            if (destroyed || closingByUser || proc != null || attachedPid > 0) return;
            attachedPid = pid;
        }
        log("attached to running bridge pid " + pid + " (" + reason + ")");
        Thread wakeWatch = new Thread(() -> watchAttachedWake(pid), "bridge-wake-attach");
        wakeWatch.setDaemon(true);
        wakeWatch.start();
    }

    /** Stops the running bridge, if any, and starts a new one. On the worker thread. */
    private void run(String reason) {
        if (destroyed || closingByUser) return;
        synchronized (procLock) {
            attachedPid = 0;
        }
        stopBridge();
        if (destroyed || closingByUser) return;
        if (!userland.ready()) {
            log("not started (" + reason + "): the userland is not unpacked");
            return;
        }
        try {
            userland.writeBridge();
            writeTimeZone(null);
            ProcessBuilder pb = new ProcessBuilder(userland.command("python3", "/opt/agyapp/bridge.py",
                    "--socket", Bridge.SOCKET, "--reason", "app: " + reason));
            userland.env(pb);
            pb.directory(userland.base);
            pb.redirectErrorStream(true);
            if (userland.log.length() > 300_000) userland.log.delete();
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(userland.log));
            log("starting the bridge (" + reason + ")");
            wakeStartAt = SystemClock.elapsedRealtime();
            setWake(true, "starting bridge");
            Process p = pb.start();
            boolean aborted = false;
            synchronized (procLock) {
                if (destroyed) {
                    aborted = true;
                } else {
                    proc = p;
                }
            }
            if (aborted) {
                userland.stopBridge(true);
                p.destroyForcibly();
                setWake(false, "service destroyed");
                return;
            }
            Thread watch = new Thread(() -> watch(p), "bridge-watch");
            watch.setDaemon(true);
            watch.start();
            Thread wakeWatch = new Thread(() -> watchWake(p), "bridge-wake");
            wakeWatch.setDaemon(true);
            wakeWatch.start();
        } catch (IOException e) {
            setWake(false, "bridge start failed");
            log("could not start the bridge: " + e);
        }
    }

    /**
     * Stops the running bridge. The bridge runs as real root in chroot, so signals are sent via su:
     * it ends its conversations and exits, and the isolated mount namespace tears down with it.
     */
    private void stopBridge() {
        Process p;
        synchronized (procLock) {
            p = proc;
            proc = null;
        }
        closeWakeSocket();
        if (p == null) {
            userland.stopBridge(true);
            return;
        }
        int pid = userland.stopBridge(false);
        if (pid <= 0) {
            p.destroyForcibly();
            try {
                if (!p.waitFor(500, TimeUnit.MILLISECONDS)) {
                    userland.stopBridge(true);
                    p.destroyForcibly();
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            return;
        }
        try {
            if (p.waitFor(6, TimeUnit.SECONDS)) return;
            userland.signalBridge(pid, 9);
            if (!p.waitFor(2, TimeUnit.SECONDS)) {
                userland.stopBridge(true);
                p.destroyForcibly();
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Writes the phone's time zone (id, or the default one) where the bridge reads it for each
     * agy it starts (TZ_FILE in bridge.py): the userland has no /etc/localtime. Written
     * aside and moved in. On the worker thread.
     */
    private void writeTimeZone(String id) {
        File f = userland.file(Userland.HOME + "/.agyapp/timezone");
        File aside = new File(f.getPath() + ".new");
        try {
            File dir = f.getParentFile();
            if (dir != null) dir.mkdirs();
            try (OutputStream out = new FileOutputStream(aside)) {
                out.write((id != null ? id : TimeZone.getDefault().getID()).getBytes(StandardCharsets.UTF_8));
            }
            if (!aside.renameTo(f)) throw new IOException("could not move " + aside + " in");
        } catch (IOException e) {
            log("could not write the time zone: " + e);
        }
    }

    /** Waits for a bridge to end; one that died on its own (not replaced) is started again. */
    private void watch(Process p) {
        int code;
        try {
            code = p.waitFor();
        } catch (InterruptedException e) {
            return;
        }
        log("the bridge exited with " + code);
        LocalSocket ws;
        synchronized (procLock) {
            if (proc != p) return; // replaced or stopped on purpose
            ws = wakeSocket;
            wakeSocket = null;
        }
        if (ws != null) {
            try { ws.close(); } catch (IOException ignored) { /* already closed */ }
        }
        setWake(false, "bridge exited (" + code + ")");
        if (code != 0 && !Userland.hasRoot()) {
            log("not restarting: root permission not granted");
            return;
        }
        long now = System.currentTimeMillis();
        int recent = 0;
        for (long t : deaths) if (now - t < 60_000) recent++;
        if (recent >= deaths.length) {
            log("not restarting: it died " + recent + " times in a minute");
            return;
        }
        deaths[deathCount++ % deaths.length] = now;
        try {
            Thread.sleep(1500);
        } catch (InterruptedException e) {
            return;
        }
        if (proc != p) return;
        try {
            worker.execute(() -> run("it exited with " + code));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // the service was stopped meanwhile
        }
    }

    /** Subscribes to bridge /wake so the WakeLock is held only while work is active. */
    private void watchWake(Process p) {
        String sockPath = userland.file(Bridge.SOCKET).getPath();
        boolean connectedOnce = false;
        while (!destroyed && proc == p && p.isAlive()) {
            LocalSocket s = new LocalSocket();
            try {
                s.connect(new LocalSocketAddress(sockPath, LocalSocketAddress.Namespace.FILESYSTEM));
                synchronized (procLock) {
                    if (destroyed || proc != p) break;
                    wakeSocket = s;
                }
                OutputStream out = s.getOutputStream();
                out.write("GET /wake HTTP/1.1\r\nHost: bridge\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
                BufferedReader reader = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                String status = reader.readLine();
                if (status == null || !status.contains(" 200 ")) {
                    throw new IOException("bad /wake status: " + status);
                }
                for (String h; (h = reader.readLine()) != null && !h.isEmpty(); ) {
                    // skip HTTP response headers
                }
                connectedOnce = true;
                for (String line; !destroyed && proc == p && (line = reader.readLine()) != null; ) {
                    if (line.isEmpty()) continue;
                    try {
                        boolean busy = new JSONObject(line).optBoolean("busy", false);
                        if (proc == p && !destroyed) {
                            setWake(busy, busy ? "bridge active" : "bridge idle");
                        }
                    } catch (JSONException ignored) {
                        // ignore malformed line
                    }
                }
            } catch (IOException ignored) {
                // socket not ready yet or closed
            } finally {
                synchronized (procLock) {
                    if (wakeSocket == s) wakeSocket = null;
                }
                try {
                    s.close();
                } catch (IOException ignored) {
                    // already closed
                }
            }
            if (destroyed || proc != p || !p.isAlive()) break;
            if (!connectedOnce && SystemClock.elapsedRealtime() - wakeStartAt > WAKE_START_TIMEOUT_MS) {
                setWake(false, "wake stream startup timeout");
                connectedOnce = true;
            }
            try {
                Thread.sleep(connectedOnce ? 500 : 100);
            } catch (InterruptedException e) {
                return;
            }
        }
        if (proc == p && !p.isAlive()) {
            setWake(false, "bridge process gone");
        }
    }

    /** Tracks /wake for an existing bridge we attached to without owning its Process handle. */
    private void watchAttachedWake(int pid) {
        String sockPath = userland.file(Bridge.SOCKET).getPath();
        while (!destroyed && !closingByUser && attachedPid == pid && proc == null) {
            LocalSocket s = new LocalSocket();
            try {
                s.connect(new LocalSocketAddress(sockPath, LocalSocketAddress.Namespace.FILESYSTEM));
                synchronized (procLock) {
                    if (destroyed || closingByUser || attachedPid != pid || proc != null) break;
                    wakeSocket = s;
                }
                OutputStream out = s.getOutputStream();
                out.write("GET /wake HTTP/1.1\r\nHost: bridge\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
                BufferedReader reader = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                String status = reader.readLine();
                if (status == null || !status.contains(" 200 ")) {
                    throw new IOException("bad /wake status: " + status);
                }
                for (String h; (h = reader.readLine()) != null && !h.isEmpty(); ) {
                    // skip HTTP response headers
                }
                for (String line; !destroyed && !closingByUser && attachedPid == pid && proc == null && (line = reader.readLine()) != null; ) {
                    if (line.isEmpty()) continue;
                    try {
                        boolean busy = new JSONObject(line).optBoolean("busy", false);
                        if (attachedPid == pid && proc == null && !destroyed && !closingByUser) {
                            setWake(busy, busy ? "bridge active" : "bridge idle");
                        }
                    } catch (JSONException ignored) {
                        // ignore malformed line
                    }
                }
            } catch (IOException ignored) {
                // socket closed or bridge exited
            } finally {
                synchronized (procLock) {
                    if (wakeSocket == s) wakeSocket = null;
                }
                try {
                    s.close();
                } catch (IOException ignored) {
                    // already closed
                }
            }
            if (destroyed || closingByUser || attachedPid != pid || proc != null) break;
            if (userland.bridgePid() != pid) {
                synchronized (procLock) {
                    if (attachedPid == pid) attachedPid = 0;
                }
                setWake(false, "attached bridge gone");
                break;
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private void log(String text) {
        synchronized (BridgeService.class) {
            File f = userland.log;
            try (OutputStream out = new FileOutputStream(f, true)) {
                String line = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss ", Locale.ROOT).format(new Date()) + "[app] " + text + "\n";
                out.write(line.getBytes(StandardCharsets.UTF_8));
            } catch (IOException ignored) {
                // no log
            }
        }
    }
}
