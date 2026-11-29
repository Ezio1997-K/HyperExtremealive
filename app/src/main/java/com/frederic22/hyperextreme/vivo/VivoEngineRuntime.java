package com.frederic22.hyperextreme.vivo;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.AssetManager;
import android.content.res.Resources;
import dalvik.system.DexClassLoader;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;

/**
 * 独立隔离的 Vivo 原版渲染运行时（仅运行于独立 `:vivo_wallpaper` 或 App 进程，绝不注入 SystemUI）。
 *
 * 校验 SHA-256 后将 `engine.apk`、`textures.zip`、`libpag.so`、`libffavc.so` 解包到只读
 * `codeCacheDir`，以独立 `DexClassLoader` 与独立 `AssetManager` 加载，零污染宿主类加载器。
 */
public final class VivoEngineRuntime extends ContextWrapper {
    private static final String PREFIX = "vivo/runtime/";
    private static ClassLoader sharedLoader;
    private static String sharedCodePath;
    private static Future<VivoEngineRuntime> prepared;

    private final ClassLoader loader;
    private final Resources resources;

    public static synchronized Future<VivoEngineRuntime> prepare(Context host) {
        if (prepared != null && prepared.isDone()) {
            try {
                prepared.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException | CancellationException e) {
                prepared = null;
            }
        }
        if (prepared == null) {
            final Context app = host.getApplicationContext();
            FutureTask<VivoEngineRuntime> task = new FutureTask<>(() -> open(app));
            prepared = task;
            Thread t = new Thread(task, "he-vivo-runtime");
            t.setDaemon(true);
            t.start();
        }
        return prepared;
    }

    public static VivoEngineRuntime open(Context host) throws Exception {
        File cacheDir = ensureDir(new File(host.getCodeCacheDir(), "vivo-runtime"), "Vivo runtime cache unavailable");
        File lockFile = new File(cacheDir, ".unpack.lock");
        File code;
        File textures;
        File nativeDir;
        synchronized (VivoEngineRuntime.class) {
            try (RandomAccessFile raf = new RandomAccessFile(lockFile, "rw");
                 FileChannel ch = raf.getChannel();
                 FileLock ignored = ch.lock()) {
                code = unpackLocked(host, cacheDir, "engine.apk");
                textures = unpackLocked(host, cacheDir, "textures.zip");
                File pag = unpackLocked(host, cacheDir, "libpag.so.bin");
                File avc = unpackLocked(host, cacheDir, "libffavc.so.bin");
                nativeDir = ensureDir(
                    new File(host.getCodeCacheDir(), "vivo-native-" + pag.getName() + "-" + avc.getName()),
                    "Cannot prepare Vivo native library directory"
                );
                installNativeLocked(pag, nativeDir, "libpag.so");
                installNativeLocked(avc, nativeDir, "libffavc.so");
            }
        }
        return new VivoEngineRuntime(host, code, textures, nativeDir);
    }

    private static File ensureDir(File dir, String errMsg) throws IOException {
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException(errMsg);
        }
        return dir;
    }

    private static void installNativeLocked(File source, File nativeDir, String libName) throws Exception {
        File target = new File(nativeDir, libName);
        String expectedHash;
        try (InputStream expected = new FileInputStream(source)) {
            expectedHash = hash(expected);
        }
        if (target.isFile()) {
            try (InputStream current = new FileInputStream(target)) {
                if (expectedHash.equals(hash(current))) {
                    target.setReadOnly();
                    return;
                }
            }
        }
        File temp = File.createTempFile("vivo-so-", ".tmp", nativeDir);
        try {
            try (InputStream input = new FileInputStream(source);
                 FileOutputStream output = new FileOutputStream(temp)) {
                byte[] buffer = new byte[65536];
                for (int n; (n = input.read(buffer)) != -1; ) {
                    output.write(buffer, 0, n);
                }
                output.getFD().sync();
            }
            if (!temp.setReadOnly()) {
                throw new IOException("Cannot protect Vivo native library: " + libName);
            }
            if (target.exists() && !target.delete()) {
                // 另一进程可能已原子发布有效文件，复核哈希即可复用
                if (target.isFile()) {
                    try (InputStream current = new FileInputStream(target)) {
                        if (expectedHash.equals(hash(current))) return;
                    }
                }
                throw new IOException("Cannot replace Vivo native library: " + libName);
            }
            if (!temp.renameTo(target)) {
                if (target.isFile()) {
                    try (InputStream current = new FileInputStream(target)) {
                        if (expectedHash.equals(hash(current))) return;
                    }
                }
                throw new IOException("Cannot publish Vivo native library: " + libName);
            }
        } finally {
            if (temp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                temp.delete();
            }
        }
    }

    private VivoEngineRuntime(Context host, File code, File textures, File nativeDir) throws Exception {
        super(host);
        synchronized (VivoEngineRuntime.class) {
            if (sharedLoader == null || !code.getPath().equals(sharedCodePath)) {
                sharedLoader = new DexClassLoader(
                    code.getPath(),
                    host.getCodeCacheDir().getPath(),
                    nativeDir.getPath(),
                    Context.class.getClassLoader()
                );
                sharedCodePath = code.getPath();
            }
            loader = sharedLoader;
        }
        AssetManager assets = AssetManager.class.getConstructor().newInstance();
        try {
            java.lang.reflect.Method add = AssetManager.class.getMethod("addAssetPath", String.class);
            if ((Integer) add.invoke(assets, code.getPath()) == 0
                || (Integer) add.invoke(assets, textures.getPath()) == 0) {
                throw new IOException("Vivo renderer resources unavailable");
            }
            resources = new Resources(
                assets,
                host.getResources().getDisplayMetrics(),
                host.getResources().getConfiguration()
            );
        } catch (Exception error) {
            assets.close();
            throw error;
        }
    }

    private static File unpackLocked(Context host, File directory, String name) throws Exception {
        String expected = readAssetText(host.getAssets(), PREFIX + name + ".sha256").trim();
        if (!expected.matches("[a-f0-9]{64}")) {
            throw new IOException("Invalid Vivo runtime digest for " + name);
        }
        ensureDir(directory, "Vivo runtime cache unavailable");
        File ready = new File(directory, expected + (name.endsWith(".apk") ? ".apk" : ".zip"));
        if (ready.isFile()) {
            try (InputStream input = new FileInputStream(ready)) {
                if (expected.equals(hash(input))) {
                    ready.setReadOnly();
                    return ready;
                }
            }
            if (!ready.delete() && ready.isFile()) {
                throw new IOException("Cannot replace damaged Vivo runtime cache");
            }
        }
        File temporary = File.createTempFile("vivo-", ".tmp", directory);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream input = host.getAssets().open(PREFIX + name);
                 FileOutputStream output = new FileOutputStream(temporary)) {
                byte[] buffer = new byte[65536];
                for (int n; (n = input.read(buffer)) != -1; ) {
                    output.write(buffer, 0, n);
                    digest.update(buffer, 0, n);
                }
                output.getFD().sync();
            }
            if (!expected.equals(hex(digest.digest()))) {
                throw new IOException("Vivo runtime checksum mismatch for " + name);
            }
            if (!temporary.setReadOnly()) {
                throw new IOException("Cannot protect Vivo renderer code");
            }
            if (!temporary.renameTo(ready)) {
                if (ready.isFile()) {
                    try (InputStream checkIn = new FileInputStream(ready)) {
                        if (expected.equals(hash(checkIn))) return ready;
                    }
                }
                throw new IOException("Cannot store Vivo renderer code");
            }
            return ready;
        } finally {
            if (temporary.exists()) {
                //noinspection ResultOfMethodCallIgnored
                temporary.delete();
            }
        }
    }

    private static String readAssetText(AssetManager assets, String path) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (InputStream in = assets.open(path);
             BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(line);
            }
        }
        return sb.toString();
    }

    private static String hash(InputStream input) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[65536];
        for (int n; (n = input.read(buffer)) != -1; ) {
            digest.update(buffer, 0, n);
        }
        return hex(digest.digest());
    }

    private static String hex(byte[] digest) {
        StringBuilder result = new StringBuilder(64);
        for (byte value : digest) {
            result.append(String.format(Locale.ROOT, "%02x", value & 255));
        }
        return result.toString();
    }

    Class<?> originalClass(String name) throws ClassNotFoundException {
        return loader.loadClass(name);
    }

    @Override
    public ClassLoader getClassLoader() {
        return loader;
    }

    @Override
    public Resources getResources() {
        return resources;
    }

    @Override
    public AssetManager getAssets() {
        return resources.getAssets();
    }

    @Override
    public Context getApplicationContext() {
        return this;
    }
}
