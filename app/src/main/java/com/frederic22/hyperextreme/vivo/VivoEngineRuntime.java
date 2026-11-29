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
        File code = unpack(host, "engine.apk");
        File textures = unpack(host, "textures.zip");
        File pag = unpack(host, "libpag.so");
        File avc = unpack(host, "libffavc.so");
        File nativeDir = new File(host.getCodeCacheDir(), "vivo-native-" + pag.getName() + "-" + avc.getName());
        if (!nativeDir.isDirectory() && !nativeDir.mkdirs()) {
            throw new IOException("Cannot prepare Vivo native library directory");
        }
        for (File source : new File[]{pag, avc}) {
            File target = new File(nativeDir, source == pag ? "libpag.so" : "libffavc.so");
            boolean valid = false;
            if (target.isFile()) {
                try (InputStream expected = new FileInputStream(source);
                     InputStream current = new FileInputStream(target)) {
                    valid = hash(expected).equals(hash(current));
                }
            }
            if (!valid) {
                if (target.exists() && !target.delete()) {
                    throw new IOException("Cannot replace Vivo native library: " + target.getName());
                }
                try (InputStream input = new FileInputStream(source);
                     FileOutputStream output = new FileOutputStream(target)) {
                    if (!target.setReadOnly()) {
                        throw new IOException("Cannot protect Vivo native library: " + target.getName());
                    }
                    byte[] buffer = new byte[65536];
                    for (int n; (n = input.read(buffer)) != -1; ) {
                        output.write(buffer, 0, n);
                    }
                    output.getFD().sync();
                }
            }
        }
        return new VivoEngineRuntime(host, code, textures, nativeDir);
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

    private static synchronized File unpack(Context host, String name) throws Exception {
        String expected = readAssetText(host.getAssets(), PREFIX + name + ".sha256").trim();
        if (!expected.matches("[a-f0-9]{64}")) {
            throw new IOException("Invalid Vivo runtime digest for " + name);
        }
        File directory = new File(host.getCodeCacheDir(), "vivo-runtime");
        if (!directory.isDirectory() && !directory.mkdirs()) {
            throw new IOException("Vivo runtime cache unavailable");
        }
        File ready = new File(directory, expected + (name.endsWith(".apk") ? ".apk" : ".zip"));
        if (ready.isFile()) {
            try (InputStream input = new FileInputStream(ready)) {
                if (expected.equals(hash(input))) {
                    if (!ready.setReadOnly()) {
                        throw new IOException("Cannot protect Vivo runtime cache");
                    }
                    return ready;
                }
            }
            if (!ready.delete()) {
                throw new IOException("Cannot replace damaged Vivo runtime cache");
            }
        }
        File temporary = File.createTempFile("vivo-", ".tmp", directory);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream input = host.getAssets().open(PREFIX + name);
                 FileOutputStream output = new FileOutputStream(temporary)) {
                if (!temporary.setReadOnly()) {
                    throw new IOException("Cannot protect Vivo renderer code");
                }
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
            if (!temporary.renameTo(ready)) {
                throw new IOException("Cannot store Vivo renderer code");
            }
            return ready;
        } finally {
            if (temporary.exists()) {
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
