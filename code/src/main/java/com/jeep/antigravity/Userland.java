package com.jeep.antigravity;

import android.content.Context;
import android.content.res.AssetManager;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.os.Environment;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import org.tukaani.xz.XZInputStream;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * The Linux userland agy runs in, inside this app: Debian (with Python, git and the tools agy's
 * commands use) run directly in the phone's Linux kernel via root chroot (no proot / ptrace);
 * agy itself is downloaded into it by agy-update. Built by code/runtime/*.sh in CI; the userland
 * (rootfs.tar.xz) is downloaded from where CI published it (assets/runtime/rootfs.url), once per
 * userland, unless the APK carries it (a build of its own).
 */
final class Userland {
    static final String HOME = "/root";
    private static final String CHROOT_EXEC = "chroot-exec.sh";
    private static final String CHROOT_SCRIPT_VER = "2";
    private static final String HOST_PATH = "/system/bin:/system/xbin:/vendor/bin:/sbin:/debug_ramdisk:/data/adb/ksu/bin:/data/adb/ap/bin";

    final File base, rootfs, tmp, log, chrootExec;
    private final Context context;

    Userland(Context context) {
        this.context = context.getApplicationContext();
        base = this.context.getFilesDir();
        rootfs = new File(base, "rootfs");
        tmp = new File(base, "tmp");
        log = new File(base, "runtime.log");
        chrootExec = new File(base, CHROOT_EXEC);
    }

    /** The id of the userland in this APK; null when the APK carries none (a local build). */
    String bundled() {
        try {
            return read(context.getAssets().open("runtime/id")).trim();
        } catch (IOException e) {
            return null;
        }
    }

    private File marker() { return new File(rootfs, ".agyapp-runtime"); }

    /** The userland in this APK is unpacked, and agy is in it. */
    boolean ready() {
        return unpacked() && hasAgy();
    }

    private boolean unpacked() {
        String id = bundled();
        if (id == null) return false;
        try {
            return id.equals(read(new FileInputStream(marker())).trim());
        } catch (IOException e) {
            return false;
        }
    }

    /** /usr/local/bin/agy is there (agy updates itself in place). */
    private boolean hasAgy() {
        return new File(rootfs, "usr/local/bin/agy").isFile();
    }

    /**
     * Installs agy (Google's own build for Linux, checked against the checksum Google publishes
     * with it) with the userland's agy-update, telling how far the download is.
     */
    private void installAgy(Consumer<String> status) throws IOException {
        status.accept("下载 Antigravity CLI");
        ProcessBuilder pb = new ProcessBuilder(command("/usr/local/bin/agy-update"));
        env(pb);
        pb.directory(base);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        StringBuilder line = new StringBuilder(), tail = new StringBuilder();
        try {
            try (java.io.Reader in = new java.io.InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8)) {
                for (int c; (c = in.read()) >= 0; ) {
                    if (c != '\r' && c != '\n') { line.append((char) c); continue; }
                    String l = line.toString();
                    line.setLength(0);
                    if (l.isEmpty()) continue;
                    // "progress 37 86" (percent, size in MB): the download as it goes.
                    if (l.startsWith("progress ")) {
                        String[] f = l.split(" ");
                        if (f.length >= 3) status.accept("下载 Antigravity CLI " + f[1] + "%（共 " + f[2] + " MB）");
                        continue;
                    }
                    if (l.startsWith("verify")) status.accept("校验 Antigravity CLI");
                    else if (l.startsWith("unpack")) status.accept("解压 Antigravity CLI");
                    tail.append(l).append('\n');
                }
            }
            try {
                if (p.waitFor() != 0 || !hasAgy()) {
                    String t = tail.toString().trim();
                    throw new IOException("没能装上 Antigravity CLI" + (t.isEmpty() ? "" : "：" + t.substring(Math.max(0, t.length() - 300))));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("被打断了");
            }
        } finally {
            if (p.isAlive()) p.destroyForcibly();
        }
    }

    /**
     * Unpacks proot and the userland over what is there (files in /root and installed packages
     * stay), downloading the userland first when the APK does not carry it. Tells how far it is.
     */
    void install(Consumer<String> status) throws IOException {
        String id = bundled();
        if (id == null) throw new IOException("这个安装包里没有运行环境");
        if (!unpacked()) unpack(id, status);
        if (!hasAgy()) installAgy(status);
    }

    private void unpack(String id, Consumer<String> status) throws IOException {
        AssetManager assets = context.getAssets();
        boolean inApk;
        try (InputStream ignored = assets.open("runtime/rootfs.tar.xz")) {
            inApk = true;
        } catch (IOException e) {
            inApk = false;
        }
        File download = new File(base, "rootfs-" + id + ".tar.xz");
        if (!inApk) fetch(read(assets.open("runtime/rootfs.url")).trim(), read(assets.open("runtime/rootfs.sha256")).trim(), download, status);
        mkdirs(tmp);
        marker().delete();
        if (rootfs.isDirectory()) {
            // Existing rootfs OS directories can contain uid=0 files created inside chroot
            // (apt/agy/etc.) that the app UID cannot overwrite directly; clean OS directories
            // first while preserving user data (/root, /home, /tmp).
            status.accept("清理旧运行环境…");
            cleanOsDirs();
        }
        long total = inApk ? assetLength(assets, "runtime/rootfs.tar.xz") : download.length();
        long[] done = {0};
        int[] shown = {-1};
        try (InputStream source = inApk ? assets.open("runtime/rootfs.tar.xz", AssetManager.ACCESS_STREAMING) : new FileInputStream(download);
             InputStream raw = new FilterInputStream(source) {
                 @Override public int read(byte[] b, int off, int len) throws IOException {
                     int n = super.read(b, off, len);
                     if (n > 0) {
                         done[0] += n;
                         int p = (int) (done[0] * 100 / Math.max(1, total));
                         if (p != shown[0]) { shown[0] = p; status.accept("解压 " + p + "%"); }
                     }
                     return n;
                 }
             };
             InputStream in = new BufferedInputStream(new XZInputStream(new BufferedInputStream(raw, 1 << 16)), 1 << 16)) {
            untar(in, rootfs);
        }
        download.delete();
        mkdirs(new File(rootfs, "root/work"));
        mkdirs(new File(rootfs, "opt/agyapp"));
        try (OutputStream out = new FileOutputStream(marker())) {
            out.write(id.getBytes(StandardCharsets.UTF_8));
        }
    }

    private void cleanOsDirs() throws IOException {
        // Old rootfs directories can contain uid=0 files created inside chroot (apk/apt/agy),
        // which the app UID cannot remove or write into directly.
        String root = rootfs.getCanonicalPath();
        StringBuilder sb = new StringBuilder();
        sb.append("ROOTFS=").append(shellQuote(root)).append('\n');
        sb.append("rm -f \"$ROOTFS/.agyapp-runtime\"\n");
        sb.append("for d in bin sbin lib lib64 usr etc var opt run boot media mnt srv; do\n");
        sb.append("  rm -rf \"$ROOTFS/$d\"\n");
        sb.append("done\n");
        sb.append("chown ").append(android.os.Process.myUid()).append(':').append(android.os.Process.myUid()).append(" \"$ROOTFS\"\n");
        if (suCapture(sb.toString(), 30) == null) {
            throw new IOException("清理旧运行环境失败：请授予 Root 权限");
        }
    }

    /**
     * Downloads the userland to the file, going on from what an earlier try left there, and checks
     * it against its SHA-256; a file that does not match is deleted, to start over next time.
     */
    private void fetch(String url, String sha256, File to, Consumer<String> status) throws IOException {
        // Another userland's download, left from before, is of no use now.
        File[] old = base.listFiles((d, n) -> n.startsWith("rootfs-") && n.endsWith(".tar.xz") && !n.equals(to.getName()));
        if (old != null) for (File f : old) f.delete();
        // A connection that drops is taken up again where it stopped, a few times before giving up.
        for (int attempt = 1; ; attempt++) {
            try {
                if (fetchRest(url, to, status)) break;
                throw new IOException("下载中断");
            } catch (IOException e) {
                if (attempt >= 5) throw new IOException("下载运行环境失败：" + e.getMessage(), e);
                status.accept("网络断了，正在重连…");
                try { Thread.sleep(2000L * attempt); } catch (InterruptedException i) { throw new IOException("已取消"); }
            }
        }
        status.accept("校验…");
        if (!sha256.equalsIgnoreCase(sha256(to))) {
            to.delete();
            throw new IOException("下载的运行环境不完整，请重试");
        }
    }

    /** Downloads what the file lacks; true when it is all there. */
    private static boolean fetchRest(String url, File to, Consumer<String> status) throws IOException {
        for (int redirects = 0; ; redirects++) {
            long have = to.length();
            java.net.HttpURLConnection http = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            http.setConnectTimeout(20_000);
            http.setReadTimeout(30_000);
            http.setInstanceFollowRedirects(false);
            if (have > 0) http.setRequestProperty("Range", "bytes=" + have + "-");
            try {
                int code = http.getResponseCode();
                if (code / 100 == 3 && redirects < 5) {
                    // GitHub sends release files from another host; followed here, keeping the range.
                    url = new java.net.URL(new java.net.URL(url), http.getHeaderField("Location")).toString();
                    continue;
                }
                if (code == 416) return true; // all of it is here already
                if (code != 200 && code != 206) throw new IOException("HTTP " + code);
                boolean resumed = code == 206;
                long length = http.getContentLengthLong();
                long total = length < 0 ? -1 : (resumed ? have : 0) + length;
                long done = resumed ? have : 0;
                int shown = -1;
                try (InputStream in = http.getInputStream(); OutputStream out = new FileOutputStream(to, resumed)) {
                    byte[] buf = new byte[1 << 16];
                    for (int n; (n = in.read(buf)) > 0; ) {
                        out.write(buf, 0, n);
                        done += n;
                        int p = total > 0 ? (int) (done * 100 / total) : 0;
                        if (p != shown) {
                            shown = p;
                            status.accept(String.format(java.util.Locale.ROOT, "下载 %d%% · %.0f / %.0f MB", p, done / 1048576.0, total / 1048576.0));
                        }
                    }
                }
                return total < 0 || done >= total;
            } finally {
                http.disconnect();
            }
        }
    }

    private static String sha256(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0; ) md.update(buf, 0, n);
            StringBuilder hex = new StringBuilder();
            for (byte b : md.digest()) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    // ---- tar ----

    private static void untar(InputStream in, File into) throws IOException {
        String root = into.getCanonicalPath();
        // Folders checked to be inside (a symbolic link made later may lead out: checked again).
        Set<String> inside = new java.util.HashSet<>();
        java.util.Map<File, Integer> restrictedDirs = new java.util.LinkedHashMap<>();
        byte[] header = new byte[512];
        String longName = null, longLink = null;
        while (true) {
            if (!readFully(in, header)) break;
            if (header[0] == 0) break; // end of archive
            String name = field(header, 0, 100);
            String prefix = field(header, 345, 155);
            if (!prefix.isEmpty()) name = prefix + "/" + name;
            int mode = (int) octal(header, 100, 8);
            long size = octal(header, 124, 12);
            char type = (char) header[156];
            String link = field(header, 157, 100);
            if (type == 'L' || type == 'K' || type == 'x') {
                byte[] data = readData(in, size);
                if (type == 'L') longName = cstring(data);
                else if (type == 'K') longLink = cstring(data);
                else {
                    String p = pax(data, "path"), l = pax(data, "linkpath");
                    if (p != null) longName = p;
                    if (l != null) longLink = l;
                }
                continue;
            }
            if (longName != null) { name = longName; longName = null; }
            if (longLink != null) { link = longLink; longLink = null; }
            while (name.startsWith("./")) name = name.substring(2);
            while (name.endsWith("/")) name = name.substring(0, name.length() - 1);
            File target = new File(into, name);
            // Only inside the userland: no "..", and no folder that a symbolic link leads elsewhere.
            if (!relative(name) || !within(target.getParentFile(), root, inside)) { skip(in, (size + 511) / 512 * 512); continue; }
            switch (type) {
                case '5': {
                    if (!target.isDirectory() || java.nio.file.Files.isSymbolicLink(target.toPath())) { remove(target); mkdirs(target); }
                    int exact = mode & 07777;
                    chmod(target, exact | 0700);
                    if ((exact & 0700) != 0700) restrictedDirs.put(target, exact);
                    else restrictedDirs.remove(target);
                    break;
                }
                case '2':
                    if (isRealDir(target)) { delete(target); inside.clear(); } else remove(target);
                    mkdirs(target.getParentFile());
                    try {
                        Os.symlink(link, target.getPath());
                    } catch (ErrnoException e) {
                        throw new IOException("symlink " + name + ": " + e.getMessage());
                    }
                    inside.clear();
                    break;
                case '1': {
                    // Hard links become copies (the archive is made without them anyway), of a file inside.
                    String from = link;
                    while (from.startsWith("./")) from = from.substring(2);
                    File source = new File(into, from);
                    if (!relative(from) || !within(source, root, inside)) break;
                    if (isRealDir(target)) { delete(target); inside.clear(); } else remove(target);
                    mkdirs(target.getParentFile());
                    try (InputStream src = new FileInputStream(source); OutputStream out = new FileOutputStream(target)) {
                        copy(src, out);
                    }
                    chmod(target, mode & 07777);
                    break;
                }
                case '0': case 0: case '7': {
                    // never write into a running binary, through an old symlink, or over an existing directory
                    if (isRealDir(target)) { delete(target); inside.clear(); } else remove(target);
                    mkdirs(target.getParentFile());
                    try (OutputStream out = new FileOutputStream(target)) {
                        byte[] buf = new byte[1 << 16];
                        long left = size;
                        while (left > 0) {
                            int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                            if (n < 0) throw new IOException("archive ends early");
                            out.write(buf, 0, n);
                            left -= n;
                        }
                    }
                    skip(in, (512 - size % 512) % 512);
                    chmod(target, mode & 07777);
                    continue;
                }
                default:
                    break; // devices and fifos: not needed
            }
            skip(in, (size + 511) / 512 * 512);
        }
        if (!restrictedDirs.isEmpty()) {
            List<java.util.Map.Entry<File, Integer>> dirs = new ArrayList<>(restrictedDirs.entrySet());
            dirs.sort((a, b) -> Integer.compare(b.getKey().getPath().length(), a.getKey().getPath().length()));
            for (java.util.Map.Entry<File, Integer> e : dirs) chmod(e.getKey(), e.getValue());
        }
    }

    /** A path in the archive that stays where it is put: not absolute, no ".", "..", or empty segments. */
    private static boolean relative(String name) {
        if (name.isEmpty() || name.startsWith("/")) return false;
        for (String part : name.split("/", -1)) if (part.isEmpty() || part.equals(".") || part.equals("..")) return false;
        return true;
    }

    /** f, with every link on its way followed, is in root; real folders found inside are remembered. */
    private static boolean within(File f, String root, Set<String> inside) throws IOException {
        if (inside.contains(f.getPath())) return true;
        String real = f.getCanonicalPath();
        boolean in = real.equals(root) || real.startsWith(root + "/");
        if (in && f.isDirectory() && !java.nio.file.Files.isSymbolicLink(f.toPath())) inside.add(f.getPath());
        return in;
    }

    private static boolean readFully(InputStream in, byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) { if (off == 0) return false; throw new IOException("archive ends early"); }
            off += n;
        }
        return true;
    }

    private static byte[] readData(InputStream in, long size) throws IOException {
        byte[] data = new byte[(int) size];
        if (size > 0 && !readFully(in, data)) throw new IOException("archive ends early");
        skip(in, (512 - size % 512) % 512);
        return data;
    }

    private static void skip(InputStream in, long n) throws IOException {
        byte[] buf = new byte[8192];
        while (n > 0) {
            int r = in.read(buf, 0, (int) Math.min(buf.length, n));
            if (r < 0) throw new IOException("archive ends early");
            n -= r;
        }
    }

    private static String field(byte[] h, int off, int len) {
        int end = off;
        while (end < off + len && h[end] != 0) end++;
        return new String(h, off, end - off, StandardCharsets.UTF_8);
    }

    private static String cstring(byte[] data) {
        int end = 0;
        while (end < data.length && data[end] != 0) end++;
        return new String(data, 0, end, StandardCharsets.UTF_8);
    }

    private static long octal(byte[] h, int off, int len) {
        long v = 0;
        for (int i = off; i < off + len; i++) {
            byte b = h[i];
            if (b == 0 || b == ' ') { if (v != 0) break; else continue; }
            if (b < '0' || b > '7') break;
            v = v * 8 + (b - '0');
        }
        return v;
    }

    /** A key from pax extended header records ("<len> key=value\n"). */
    private static String pax(byte[] data, String key) {
        int i = 0;
        while (i < data.length) {
            int sp = i;
            while (sp < data.length && data[sp] != ' ') sp++;
            int len;
            try {
                len = Integer.parseInt(new String(data, i, sp - i, StandardCharsets.US_ASCII));
            } catch (NumberFormatException e) {
                return null;
            }
            if (sp >= data.length || len <= sp - i + 1 || i + len > data.length) return null;
            String rec = new String(data, sp + 1, i + len - sp - 2, StandardCharsets.UTF_8);
            if (rec.startsWith(key + "=")) return rec.substring(key.length() + 1);
            i += len;
        }
        return null;
    }

    /** Removes what is there unless it is a real folder: a file, or a symbolic link (to a folder too). */
    private static void remove(File f) {
        try {
            int mode = Os.lstat(f.getPath()).st_mode;
            if (OsConstants.S_ISLNK(mode) || !OsConstants.S_ISDIR(mode)) Os.remove(f.getPath());
        } catch (ErrnoException ignored) {
            // nothing there
        }
    }

    private static boolean isRealDir(File f) {
        try {
            int mode = Os.lstat(f.getPath()).st_mode;
            return OsConstants.S_ISDIR(mode) && !OsConstants.S_ISLNK(mode);
        } catch (ErrnoException e) {
            return false;
        }
    }

    private static boolean existsNoFollow(File f) {
        if (f == null) return false;
        try {
            Os.lstat(f.getPath());
            return true;
        } catch (ErrnoException e) {
            return false;
        }
    }

    private static boolean isSafeAppDataPath(File f) {
        if (f == null) return false;
        String abs = f.getAbsolutePath();
        if (!abs.startsWith("/data/")) return false;
        for (String seg : abs.split("/")) {
            if (seg.equals("..")) return false;
        }
        File parent = f.getParentFile();
        if (parent == null) return false;
        try {
            String cp = parent.getCanonicalPath();
            if (cp.startsWith("/data/user/")) return cp.split("/").length >= 5;
            if (cp.startsWith("/data/data/")) return cp.split("/").length >= 4;
            return false;
        } catch (IOException e) {
            return false;
        }
    }

    /** Bytes under a file or folder, links not followed. */
    static long size(File f) {
        long[] total = {0};
        try {
            java.nio.file.Files.walkFileTree(f.toPath(), new java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                @Override public java.nio.file.FileVisitResult visitFile(java.nio.file.Path p, java.nio.file.attribute.BasicFileAttributes a) {
                    total[0] += a.size();
                    return java.nio.file.FileVisitResult.CONTINUE;
                }

                @Override public java.nio.file.FileVisitResult visitFileFailed(java.nio.file.Path p, IOException e) {
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            // what was counted
        }
        return total[0];
    }

    /** Deletes a file, or a folder and all in it; a link, not what it points to. */
    static void delete(File f) {
        if (f == null) return;
        deleteLocal(f);
        if (existsNoFollow(f) && isSafeAppDataPath(f)) {
            suCapture("rm -rf -- " + shellQuote(f.getAbsolutePath()), 10);
        }
    }

    private static void deleteLocal(File f) {
        try {
            if (OsConstants.S_ISDIR(Os.lstat(f.getPath()).st_mode)) {
                File[] in = f.listFiles();
                if (in != null) for (File x : in) deleteLocal(x);
                Os.remove(f.getPath());
            } else {
                Os.remove(f.getPath());
            }
        } catch (ErrnoException ignored) {
            // gone already, or not ours to delete
        }
    }

    private static void mkdirs(File dir) throws IOException {
        if (dir != null && !dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) throw new IOException("mkdir " + dir);
    }

    private static void chmod(File f, int mode) {
        try {
            Os.chmod(f.getPath(), mode);
        } catch (ErrnoException ignored) {
            // keeps the default mode
        }
    }

    // ---- running ----

    /** Quotes a single argument for POSIX sh. */
    static String shellQuote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    /** Runs a short command as real root via su; returns stdout or null on error/timeout. */
    static String suCapture(String script, int timeoutSec) {
        Process p = null;
        int secs = Math.max(1, timeoutSec);
        String wrapped = "if command -v timeout >/dev/null 2>&1; then "
                + "exec timeout -k 2 " + secs + " /system/bin/sh -c " + shellQuote(script) + "; "
                + "else exec /system/bin/sh -c " + shellQuote(script) + "; fi";
        try {
            ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", "-c", "exec su -c " + shellQuote(wrapped));
            pb.environment().put("PATH", HOST_PATH);
            pb.redirectErrorStream(true);
            p = pb.start();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            Process proc = p;
            Thread reader = new Thread(() -> {
                try (InputStream in = proc.getInputStream()) {
                    copy(in, out);
                } catch (IOException ignored) {
                    // process ended
                }
            }, "su-capture");
            reader.setDaemon(true);
            reader.start();
            if (!p.waitFor(secs + 2L, java.util.concurrent.TimeUnit.SECONDS)) {
                closeQuietly(p);
                p.destroyForcibly();
                return null;
            }
            reader.join(1000);
            return p.exitValue() == 0 ? out.toString("UTF-8") : null;
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            if (p != null) {
                closeQuietly(p);
                if (p.isAlive()) p.destroyForcibly();
            }
        }
    }

    private static void closeQuietly(Process p) {
        try { p.getInputStream().close(); } catch (IOException ignored) {}
        try { p.getOutputStream().close(); } catch (IOException ignored) {}
        try { p.getErrorStream().close(); } catch (IOException ignored) {}
    }

    /** True when su grants real uid=0 root to this app. */
    static boolean hasRoot() {
        String out = suCapture("id -u", 5);
        return out != null && "0".equals(out.trim());
    }

    List<String> command(String... args) throws IOException {
        return command(false, args);
    }

    /**
     * The native root chroot command running args (inside the userland, as real uid=0 in /root,
     * with no proot/ptrace); the host environment for it is in {@link #env(ProcessBuilder)}.
     */
    List<String> command(boolean checkRoot, String... args) throws IOException {
        prepare();
        if (checkRoot && !hasRoot()) {
            throw new IOException("未获得 Root 权限：请在 KernelSU / SukiSU / Magisk 中授予本应用 Root 权限");
        }
        StringBuilder inner = new StringBuilder();
        inner.append("/system/bin/sh ")
                .append(shellQuote(chrootExec.getPath()))
                .append(' ')
                .append(shellQuote(rootfs.getPath()))
                .append(' ')
                .append(android.os.Process.myUid());
        for (String a : args) inner.append(' ').append(shellQuote(a));
        List<String> c = new ArrayList<>(3);
        c.add("/system/bin/sh");
        c.add("-c");
        c.add("exec su -c " + shellQuote(inner.toString()));
        return c;
    }

    void env(ProcessBuilder pb) {
        pb.environment().clear();
        for (String kv : env()) pb.environment().put(kv.substring(0, kv.indexOf('=')), kv.substring(kv.indexOf('=') + 1));
    }

    /** Host environment for launching su + chroot, as KEY=value. */
    String[] env() {
        return new String[]{"PATH=" + HOST_PATH, "HOME=" + base.getPath()};
    }

    /**
     * Writes the host helper script that enters an isolated mount namespace (unshare -m),
     * bind-mounts Linux virtual filesystems and Android host directories with real root
     * permissions, and execs into the Debian rootfs via kernel chroot.
     */
    private void writeChrootExec() throws IOException {
        File verFile = new File(base, ".chroot-ver");
        if (chrootExec.isFile() && chrootExec.canExecute() && sameContent(verFile, CHROOT_SCRIPT_VER)) {
            return;
        }
        String script = "#!/system/bin/sh\n"
                + "set -eu\n"
                + "ROOTFS=\"$1\"\n"
                + "APP_UID=\"$2\"\n"
                + "shift 2\n"
                + "\n"
                + "if [ \"${1:-}\" != \"--in-ns\" ]; then\n"
                + "  if command -v unshare >/dev/null 2>&1; then\n"
                + "    exec unshare -m /system/bin/sh \"$0\" \"$ROOTFS\" \"$APP_UID\" --in-ns \"$@\"\n"
                + "  elif command -v toybox >/dev/null 2>&1; then\n"
                + "    exec toybox unshare -m /system/bin/sh \"$0\" \"$ROOTFS\" \"$APP_UID\" --in-ns \"$@\"\n"
                + "  else\n"
                + "    echo 'chroot-exec: unshare -m not available; refusing to mount in shared host namespace' >&2\n"
                + "    exit 1\n"
                + "  fi\n"
                + "else\n"
                + "  shift\n"
                + "fi\n"
                + "\n"
                + "# Fail-closed mount namespace isolation using busybox (2.3x faster than toybox mount\n"
                + "# and recursively applies MS_REC|MS_SLAVE + MS_REC|MS_PRIVATE).\n"
                + "BB=\"\"\n"
                + "for cand in /data/adb/ksu/bin/busybox /data/adb/ap/bin/busybox /data/adb/magisk/busybox \"$ROOTFS/usr/bin/busybox\" \"$ROOTFS/bin/busybox\"; do\n"
                + "  if [ -x \"$cand\" ]; then\n"
                + "    BB=\"$cand\"\n"
                + "    break\n"
                + "  fi\n"
                + "done\n"
                + "if [ -n \"$BB\" ]; then\n"
                + "  M=\"$BB mount\"\n"
                + "  $M --make-rslave /\n"
                + "  $M --make-rprivate /\n"
                + "else\n"
                + "  LD=\"$ROOTFS/lib/ld-musl-aarch64.so.1\"\n"
                + "  [ -x \"$LD\" ] || LD=\"$ROOTFS/lib/ld-musl-x86_64.so.1\"\n"
                + "  if [ -x \"$LD\" ] && [ -x \"$ROOTFS/bin/busybox\" ]; then\n"
                + "    M=\"$LD $ROOTFS/bin/busybox mount\"\n"
                + "    $M --make-rslave /\n"
                + "    $M --make-rprivate /\n"
                + "  else\n"
                + "    echo 'chroot-exec: no busybox available for recursive mount isolation' >&2\n"
                + "    exit 1\n"
                + "  fi\n"
                + "fi\n"
                + "\n"
                + "for d in /dev /dev/pts /dev/binderfs /proc /sys /system /linkerconfig /vendor /product /system_ext /odm /data; do\n"
                + "  if [ -d \"$d\" ]; then\n"
                + "    dst=\"$ROOTFS$d\"\n"
                + "    [ -d \"$dst\" ] || mkdir -p \"$dst\" 2>/dev/null || true\n"
                + "    $M --bind \"$d\" \"$dst\" 2>/dev/null || true\n"
                + "  fi\n"
                + "done\n"
                + "for d in /apex /storage; do\n"
                + "  if [ -d \"$d\" ]; then\n"
                + "    dst=\"$ROOTFS$d\"\n"
                + "    [ -d \"$dst\" ] || mkdir -p \"$dst\" 2>/dev/null || true\n"
                + "    $M --rbind \"$d\" \"$dst\" 2>/dev/null || true\n"
                + "  fi\n"
                + "done\n"
                + "[ -d \"$ROOTFS/dev/shm\" ] || mkdir -p \"$ROOTFS/dev/shm\" 2>/dev/null || true\n"
                + "$M -t tmpfs tmpfs \"$ROOTFS/dev/shm\" 2>/dev/null || $M --bind \"$ROOTFS/tmp\" \"$ROOTFS/dev/shm\" 2>/dev/null || true\n"
                + "if [ -d /storage/emulated/0 ]; then\n"
                + "  [ -d \"$ROOTFS/sdcard\" ] || mkdir -p \"$ROOTFS/sdcard\" 2>/dev/null || true\n"
                + "  $M --bind /storage/emulated/0 \"$ROOTFS/sdcard\" 2>/dev/null || true\n"
                + "elif [ -d /sdcard ]; then\n"
                + "  [ -d \"$ROOTFS/sdcard\" ] || mkdir -p \"$ROOTFS/sdcard\" 2>/dev/null || true\n"
                + "  $M --bind /sdcard \"$ROOTFS/sdcard\" 2>/dev/null || true\n"
                + "fi\n"
                + "\n"
                + "# One-time ownership and directory setup per app UID (skipped on warm/cold restarts).\n"
                + "INIT_MARK=\"$ROOTFS/root/.agyapp/.init-$APP_UID\"\n"
                + "if [ ! -e \"$INIT_MARK\" ] || [ ! -d \"$ROOTFS/root/.agyapp\" ] || [ ! -d \"$ROOTFS/tmp\" ]; then\n"
                + "  mkdir -p \"$ROOTFS/root/.agyapp\" \"$ROOTFS/root/.gemini/antigravity-cli\" \"$ROOTFS/root/work\" \"$ROOTFS/tmp\" 2>/dev/null || true\n"
                + "  chmod 1777 \"$ROOTFS/tmp\" 2>/dev/null || true\n"
                + "  if [ -n \"$APP_UID\" ] && [ \"$APP_UID\" != \"0\" ]; then\n"
                + "    chown \"$APP_UID:$APP_UID\" \"$ROOTFS/root\" \"$ROOTFS/root/.agyapp\" \"$ROOTFS/root/.gemini\" \"$ROOTFS/root/.gemini/antigravity-cli\" 2>/dev/null || true\n"
                + "    for p in \"$ROOTFS/etc\" \"$ROOTFS/etc/resolv.conf\" \"$ROOTFS/etc/hosts\" \"$ROOTFS/opt/agyapp\" \"$ROOTFS/usr/local/bin\"; do\n"
                + "      [ -e \"$p\" ] && chown \"$APP_UID:$APP_UID\" \"$p\" 2>/dev/null || true\n"
                + "    done\n"
                + "  fi\n"
                + "  if [ ! -e \"$ROOTFS/etc/tmpfiles.d/provision.conf\" ] && [ ! -L \"$ROOTFS/etc/tmpfiles.d/provision.conf\" ]; then\n"
                + "    mkdir -p \"$ROOTFS/etc/tmpfiles.d\" 2>/dev/null || true\n"
                + "    ln -sf /dev/null \"$ROOTFS/etc/tmpfiles.d/provision.conf\" 2>/dev/null || true\n"
                + "  fi\n"
                + "  : > \"$INIT_MARK\" 2>/dev/null || true\n"
                + "fi\n"
                + "\n"
                + "CHROOT_BIN=\"/system/bin/chroot\"\n"
                + "if [ ! -x \"$CHROOT_BIN\" ]; then\n"
                + "  CHROOT_BIN=\"$(command -v chroot 2>/dev/null || echo toybox)\"\n"
                + "fi\n"
                + "ENV_PATH=\"/usr/local/bin:/usr/bin:/bin:/usr/local/sbin:/usr/sbin:/sbin:/system/bin:/system/xbin:/data/adb/ksu/bin:/data/adb/ap/bin\"\n"
                + "if [ \"$CHROOT_BIN\" = \"toybox\" ]; then\n"
                + "  exec toybox chroot \"$ROOTFS\" /usr/bin/env -i \\\n"
                + "    HOME=/root USER=root LOGNAME=root PATH=\"$ENV_PATH\" \\\n"
                + "    SHELL=/bin/bash LANG=C.UTF-8 TERM=xterm-256color TMPDIR=/tmp \\\n"
                + "    AGY_APP_UID=\"$APP_UID\" AGY_RUNTIME=chroot \\\n"
                + "    MALLOC_ARENA_MAX=2 MALLOC_MMAP_THRESHOLD_=131072 MALLOC_TRIM_THRESHOLD_=65536 \\\n"
                + "    /bin/sh -c 'cd /root && exec \"$@\"' -- \"$@\"\n"
                + "else\n"
                + "  exec \"$CHROOT_BIN\" \"$ROOTFS\" /usr/bin/env -i \\\n"
                + "    HOME=/root USER=root LOGNAME=root PATH=\"$ENV_PATH\" \\\n"
                + "    SHELL=/bin/bash LANG=C.UTF-8 TERM=xterm-256color TMPDIR=/tmp \\\n"
                + "    AGY_APP_UID=\"$APP_UID\" AGY_RUNTIME=chroot \\\n"
                + "    MALLOC_ARENA_MAX=2 MALLOC_MMAP_THRESHOLD_=131072 MALLOC_TRIM_THRESHOLD_=65536 \\\n"
                + "    /bin/sh -c 'cd /root && exec \"$@\"' -- \"$@\"\n"
                + "fi\n";
        if (replace(chrootExec, script)) chmod(chrootExec, 0755);
        replace(verFile, CHROOT_SCRIPT_VER);
    }

    /**
     * Convenience wrapper for scripts expecting `rish`: inside root chroot we already have real
     * uid=0 and direct access to /system, /apex and /linkerconfig, so run via /system/bin/sh.
     */
    private void writeRish() throws IOException {
        File dir = new File(rootfs, "opt/agyapp");
        ensureDir(dir);
        StringBuilder env = new StringBuilder();
        for (java.util.Map.Entry<String, String> e : System.getenv().entrySet()) {
            String k = e.getKey();
            if (k.startsWith("ANDROID_") || k.endsWith("CLASSPATH") || k.equals("EXTERNAL_STORAGE")) {
                env.append("export ").append(k).append("='").append(e.getValue().replace("'", "'\\''")).append("'\n");
            }
        }
        replace(new File(dir, "android.env"), env.toString());
        installExecutable(new File(rootfs, "usr/local/bin/rish"), "#!/bin/sh\n"
                + ". /opt/agyapp/android.env\n"
                + "export PATH=\"/system/bin:/system/xbin:/vendor/bin:/data/adb/ksu/bin:/data/adb/ap/bin:$PATH\"\n"
                + "exec /system/bin/sh \"$@\"\n");
    }

    /** One at a time: the bridge's start and the terminal's may run together. */
    private static final Object PREPARING = new Object();

    /**
     * Per-start files: chroot launcher, DNS servers of the current network, hosts, and helper tools.
     * Each is replaced whole: programs running meanwhile read them.
     */
    private void prepare() throws IOException {
        synchronized (PREPARING) {
            prepareFiles();
        }
    }

    private void prepareFiles() throws IOException {
        mkdirs(tmp);
        writeChrootExec();
        writeRish();
        Set<String> dns = new LinkedHashSet<>();
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            Network n = cm.getActiveNetwork();
            LinkProperties lp = n == null ? null : cm.getLinkProperties(n);
            if (lp != null) for (InetAddress a : lp.getDnsServers()) dns.add(a.getHostAddress());
        } catch (RuntimeException ignored) {
            // fallbacks below
        }
        dns.add("8.8.8.8");
        StringBuilder resolv = new StringBuilder();
        for (String d : dns) if (!d.contains("%")) resolv.append("nameserver ").append(d).append('\n');
        replace(new File(rootfs, "etc/resolv.conf"), resolv.toString());
        replace(new File(rootfs, "etc/hosts"), "127.0.0.1 localhost\n::1 localhost ip6-localhost ip6-loopback\n");
    }

    void writeBridge() throws IOException {
        File dest = new File(rootfs, "opt/agyapp/bridge.py");
        File stamp = new File(rootfs, "opt/agyapp/.bridge-ver");
        String apkStamp = appStamp();
        if (dest.isFile() && sameContent(stamp, apkStamp)) {
            return;
        }
        replace(dest, read(context.getAssets().open("bridge.py")));
        replace(stamp, apkStamp);
    }

    private String appStamp() {
        try {
            android.content.pm.PackageInfo pi = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            return pi.versionCode + ":" + pi.lastUpdateTime;
        } catch (Exception e) {
            return "unknown";
        }
    }

    /** Atomically installs an executable script, skipping disk writes when already identical. */
    private static void installExecutable(File dest, String text) throws IOException {
        try {
            installExecutableOnce(dest, text);
        } catch (IOException e) {
            if (!reclaimOwnership(dest)) throw e;
            installExecutableOnce(dest, text);
        }
    }

    private static void installExecutableOnce(File dest, String text) throws IOException {
        if (!java.nio.file.Files.isSymbolicLink(dest.toPath()) && dest.isFile() && dest.canExecute() && sameContent(dest, text)) {
            return;
        }
        File part = new File(dest.getPath() + ".part");
        write(part, text);
        try {
            Os.chmod(part.getPath(), 0755);
        } catch (ErrnoException e) {
            part.delete();
            throw new IOException(e);
        }
        if (!part.renameTo(dest)) {
            part.delete();
            throw new IOException("could not move " + part + " in");
        }
    }

    private static void ensureDir(File dir) throws IOException {
        try {
            mkdirs(dir);
        } catch (IOException e) {
            if (!reclaimDirOwnership(dir)) throw e;
            mkdirs(dir);
        }
    }

    private static boolean reclaimDirOwnership(File dir) {
        if (dir == null || !isSafeAppDataPath(dir)) return false;
        int uid = android.os.Process.myUid();
        if (uid == 0) return false;
        String q = shellQuote(dir.getAbsolutePath());
        String script = "mkdir -p " + q + " 2>/dev/null || true\n"
                + "chown " + uid + ":" + uid + " " + q + " 2>/dev/null || true\n";
        return suCapture(script, 5) != null;
    }

    private static boolean reclaimOwnership(File f) {
        if (f == null || !isSafeAppDataPath(f)) return false;
        int uid = android.os.Process.myUid();
        if (uid == 0) return false;
        File parent = f.getParentFile();
        StringBuilder sb = new StringBuilder();
        if (parent != null && isSafeAppDataPath(parent)) {
            String pq = shellQuote(parent.getAbsolutePath());
            sb.append("mkdir -p ").append(pq).append(" 2>/dev/null || true\n");
            sb.append("chown ").append(uid).append(':').append(uid).append(' ').append(pq).append(" 2>/dev/null || true\n");
        }
        String fq = shellQuote(f.getAbsolutePath());
        sb.append("[ -e ").append(fq).append(" ] && chown ").append(uid).append(':').append(uid).append(' ').append(fq).append(" 2>/dev/null || true\n");
        sb.append("rm -f ").append(shellQuote(f.getAbsolutePath() + ".part")).append(" 2>/dev/null || true\n");
        return suCapture(sb.toString(), 5) != null;
    }

    // ---- files ----

    private static boolean sameContent(File f, String text) {
        byte[] want = text.getBytes(StandardCharsets.UTF_8);
        if (f.length() != want.length) return false;
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[want.length];
            int off = 0;
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n < 0) return false;
                off += n;
            }
            return in.read() < 0 && java.util.Arrays.equals(buf, want);
        } catch (IOException e) {
            return false;
        }
    }

    static void write(File f, String text) throws IOException {
        mkdirs(f.getParentFile());
        try (OutputStream out = new FileOutputStream(f)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static long assetLength(AssetManager assets, String name) throws IOException {
        try (android.content.res.AssetFileDescriptor fd = assets.openFd(name)) {
            return fd.getLength();
        }
    }

    /**
     * Writes a file others read meanwhile (agy's settings): aside, then moved in, so it is
     * never seen half written. A symbolic link is written through, as it was.
     * Returns true when the file was written, false when identical content was already present.
     */
    static boolean replace(File f, String text) throws IOException {
        try {
            return replaceOnce(f, text);
        } catch (IOException e) {
            if (!reclaimOwnership(f)) throw e;
            return replaceOnce(f, text);
        }
    }

    private static boolean replaceOnce(File f, String text) throws IOException {
        if (java.nio.file.Files.isSymbolicLink(f.toPath())) { write(f, text); return true; }
        if (f.isFile() && sameContent(f, text)) return false;
        File part = new File(f.getPath() + ".part");
        write(part, text);
        if (!part.renameTo(f)) {
            part.delete();
            throw new IOException("could not replace " + f);
        }
        return true;
    }

    static String read(InputStream in) throws IOException {
        try (InputStream i = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            copy(i, out);
            return out.toString("UTF-8");
        }
    }

    static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[1 << 16];
        for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
    }

    /** A file inside the userland, by its path there (including bind-mounted /sdcard and /storage). */
    File file(String path) {
        if (path == null) return rootfs;
        if (path.equals("/sdcard") || path.startsWith("/sdcard/")) {
            File ext = android.os.Environment.getExternalStorageDirectory();
            if (ext != null) {
                String rel = path.length() > 8 ? path.substring(8) : "";
                File f = rel.isEmpty() ? ext : new File(ext, rel);
                try {
                    String extBase = ext.getCanonicalPath();
                    String resolved = f.getCanonicalPath();
                    if (!resolved.equals(extBase) && !resolved.startsWith(extBase + File.separator)) return rootfs;
                } catch (IOException ignored) {
                    if (path.contains("..")) return rootfs;
                }
                return f;
            }
        }
        if (path.equals("/storage") || path.startsWith("/storage/")) {
            File storageRoot = new File("/storage");
            File f = new File(path);
            try {
                String storageBase = storageRoot.getCanonicalPath();
                String resolved = f.getCanonicalPath();
                if (!resolved.equals(storageBase) && !resolved.startsWith(storageBase + File.separator)) return rootfs;
            } catch (IOException ignored) {
                if (path.contains("..")) return rootfs;
            }
            return f;
        }
        File f = new File(rootfs, path.startsWith("/") ? path.substring(1) : path);
        try {
            String base = rootfs.getCanonicalPath();
            String resolved = f.getCanonicalPath();
            if (!resolved.equals(base) && !resolved.startsWith(base + File.separator)) return rootfs;
        } catch (IOException ignored) {
            if (path.contains("..")) return rootfs;
        }
        return f;
    }

    private int readBridgePid() {
        try {
            int pid = Integer.parseInt(read(new FileInputStream(file(HOME + "/.agyapp/bridge.pid"))).trim());
            return pid > 0 ? pid : 0;
        } catch (IOException | NumberFormatException e) {
            return 0;
        }
    }

    /** The running bridge's pid (it writes it), or 0: none, or a process that got its pid since. */
    int bridgePid() {
        int pid = readBridgePid();
        if (pid <= 0) return 0;
        // Under root chroot the bridge runs as uid=0, so app uid cannot read /proc/<pid>/cmdline directly.
        String out = suCapture("grep -a -q bridge.py /proc/" + pid + "/cmdline 2>/dev/null && echo ok", 3);
        if (out != null && out.contains("ok")) return pid;
        try {
            String cmd = read(new FileInputStream("/proc/" + pid + "/cmdline"));
            return cmd.contains("bridge.py") ? pid : 0;
        } catch (IOException e) {
            return 0;
        }
    }

    /**
     * Stops the running bridge process (if bridge.pid still belongs to bridge.py, or by matching
     * this app instance's bridge.py / chroot-exec.sh process when bridge.pid is absent or stale)
     * in one su call, returning its pid or 0 when none was running. When waitForExit is true,
     * waits up to 6 s for SIGTERM before escalating to SIGKILL and waiting up to 2 s.
     */
    int stopBridge(boolean waitForExit) {
        int pid = readBridgePid();
        String rootPath = rootfs.getPath();
        String rootCanon;
        try {
            rootCanon = rootfs.getCanonicalPath();
        } catch (IOException e) {
            rootCanon = rootPath;
        }
        String execPath = chrootExec.getPath();
        int uid = android.os.Process.myUid();
        StringBuilder sb = new StringBuilder();
        sb.append("ROOTFS=").append(shellQuote(rootPath)).append('\n');
        sb.append("ROOTFS_CANON=").append(shellQuote(rootCanon)).append('\n');
        sb.append("CHROOT_EXEC=").append(shellQuote(execPath)).append('\n');
        sb.append("APP_UID=").append(uid).append('\n');
        sb.append("PIDS=\"\"\n");
        if (pid > 0) {
            sb.append("if grep -a -q bridge.py /proc/").append(pid).append("/cmdline 2>/dev/null; then PIDS=\"").append(pid).append("\"; fi\n");
        }
        sb.append("if [ -z \"$PIDS\" ]; then\n");
        sb.append("  for f in $(grep -alF '/opt/agyapp/bridge.py' /proc/[0-9]*/cmdline 2>/dev/null || true); do\n");
        sb.append("    d=${f%/cmdline}\n");
        sb.append("    p=${d#/proc/}\n");
        sb.append("    [ \"$p\" = \"$$\" ] && continue\n");
        sb.append("    [ -r \"$f\" ] || continue\n");
        sb.append("    args=$({ tr '\\0' '\\n' < \"$f\"; } 2>/dev/null || true)\n");
        sb.append("    printf '%s\\n' \"$args\" | grep -Fxq '/opt/agyapp/bridge.py' || continue\n");
        sb.append("    match=0\n");
        sb.append("    if printf '%s\\n' \"$args\" | grep -Fxq -- \"$CHROOT_EXEC\"; then match=1; fi\n");
        sb.append("    if [ \"$match\" = 0 ]; then\n");
        sb.append("      r=$(readlink \"$d/root\" 2>/dev/null || true)\n");
        sb.append("      if [ \"$r\" = \"$ROOTFS\" ] || [ \"$r\" = \"$ROOTFS_CANON\" ]; then match=1; fi\n");
        sb.append("    fi\n");
        sb.append("    if [ \"$match\" = 0 ] && [ -r \"$d/environ\" ]; then\n");
        sb.append("      if { tr '\\0' '\\n' < \"$d/environ\"; } 2>/dev/null | grep -Fxq \"AGY_APP_UID=$APP_UID\"; then match=1; fi\n");
        sb.append("    fi\n");
        sb.append("    if [ \"$match\" = 1 ]; then PIDS=\"$PIDS $p\"; fi\n");
        sb.append("  done\n");
        sb.append("fi\n");
        sb.append("PIDS=$(echo $PIDS)\n");
        sb.append("[ -n \"$PIDS\" ] || exit 0\n");
        sb.append("HOST_NS=$(readlink /proc/1/ns/mnt 2>/dev/null || true)\n");
        sb.append("NS_LIST=\"\"\n");
        sb.append("for p in $PIDS; do\n");
        sb.append("  ns=$(readlink \"/proc/$p/ns/mnt\" 2>/dev/null || true)\n");
        sb.append("  if [ -n \"$ns\" ] && [ -n \"$HOST_NS\" ] && [ \"$ns\" != \"$HOST_NS\" ]; then\n");
        sb.append("    case \" $NS_LIST \" in *\" $ns \"*) ;; *) NS_LIST=\"${NS_LIST:+$NS_LIST }$ns\" ;; esac\n");
        sb.append("  fi\n");
        sb.append("done\n");
        sb.append("echo \"running:$PIDS\"\n");
        sb.append("for p in $PIDS; do\n");
        sb.append("  grep -a -q bridge.py \"/proc/$p/cmdline\" 2>/dev/null && kill -15 \"$p\" 2>/dev/null || true\n");
        sb.append("done\n");
        if (waitForExit) {
            sb.append("i=0; while [ $i -lt 60 ]; do\n");
            sb.append("  alive=0\n");
            sb.append("  for p in $PIDS; do grep -a -q bridge.py \"/proc/$p/cmdline\" 2>/dev/null && alive=1; done\n");
            sb.append("  [ \"$alive\" = 0 ] && break\n");
            sb.append("  sleep 0.1; i=$((i+1))\n");
            sb.append("done\n");
            sb.append("for p in $PIDS; do\n");
            sb.append("  grep -a -q bridge.py \"/proc/$p/cmdline\" 2>/dev/null && kill -9 \"$p\" 2>/dev/null || true\n");
            sb.append("done\n");
            sb.append("i=0; while [ $i -lt 20 ]; do\n");
            sb.append("  alive=0\n");
            sb.append("  for p in $PIDS; do grep -a -q bridge.py \"/proc/$p/cmdline\" 2>/dev/null && alive=1; done\n");
            sb.append("  [ \"$alive\" = 0 ] && break\n");
            sb.append("  sleep 0.1; i=$((i+1))\n");
            sb.append("done\n");
            sb.append("# Reap any detached daemons (e.g. GradleDaemon, setsid tasks) still in the bridge mount ns.\n");
            sb.append("if [ -n \"$NS_LIST\" ]; then\n");
            sb.append("  STRAG=\"\"\n");
            sb.append("  for d in /proc/[0-9]*; do\n");
            sb.append("    sp=${d#/proc/}\n");
            sb.append("    [ \"$sp\" = \"$$\" ] && continue\n");
            sb.append("    [ \"$sp\" -le 1 ] 2>/dev/null && continue\n");
            sb.append("    sns=$(readlink \"$d/ns/mnt\" 2>/dev/null || true)\n");
            sb.append("    [ -n \"$sns\" ] || continue\n");
            sb.append("    case \" $NS_LIST \" in *\" $sns \"*) STRAG=\"$STRAG $sp\" ;; esac\n");
            sb.append("  done\n");
            sb.append("  for sp in $STRAG; do kill -15 \"$sp\" 2>/dev/null || true; done\n");
            sb.append("  i=0; while [ $i -lt 15 ] && [ -n \"$STRAG\" ]; do\n");
            sb.append("    LEFT=\"\"\n");
            sb.append("    for sp in $STRAG; do\n");
            sb.append("      sns=$(readlink \"/proc/$sp/ns/mnt\" 2>/dev/null || true)\n");
            sb.append("      [ -n \"$sns\" ] || continue\n");
            sb.append("      case \" $NS_LIST \" in *\" $sns \"*) LEFT=\"$LEFT $sp\" ;; esac\n");
            sb.append("    done\n");
            sb.append("    STRAG=\"$LEFT\"\n");
            sb.append("    [ -z \"$STRAG\" ] && break\n");
            sb.append("    sleep 0.1; i=$((i+1))\n");
            sb.append("  done\n");
            sb.append("  for sp in $STRAG; do kill -9 \"$sp\" 2>/dev/null || true; done\n");
            sb.append("fi\n");
            sb.append("exit 0\n");
        }
        String out = suCapture(sb.toString(), waitForExit ? 12 : 4);
        if (out == null) return 0;
        for (String line : out.split("\n")) {
            if (line.startsWith("running:")) {
                String rest = line.substring(8).trim();
                if (!rest.isEmpty()) {
                    try {
                        return Integer.parseInt(rest.split("\\s+")[0]);
                    } catch (NumberFormatException ignored) {
                        return pid > 0 ? pid : 1;
                    }
                }
            }
        }
        return 0;
    }

    /** Sends a POSIX signal to the running root bridge process (verified against bridge.py cmdline). */
    void signalBridge(int pid, int sig) {
        if (pid <= 0) return;
        suCapture("grep -a -q bridge.py /proc/" + pid + "/cmdline 2>/dev/null && kill -" + sig + " " + pid + " 2>/dev/null || true", 3);
    }

    /** The last bytes of a file, whole lines. */
    static String tail(File f, int bytes) {
        try (java.io.RandomAccessFile r = new java.io.RandomAccessFile(f, "r")) {
            long start = Math.max(0, r.length() - bytes);
            r.seek(start);
            byte[] b = new byte[(int) (r.length() - start)];
            r.readFully(b);
            String s = new String(b, StandardCharsets.UTF_8);
            return start > 0 && s.indexOf('\n') >= 0 ? s.substring(s.indexOf('\n') + 1) : s;
        } catch (IOException e) {
            return "";
        }
    }
}
