package com.frederic22.hyperextreme.vivo;

import android.content.ComponentName;
import android.os.Process;
import android.os.SystemClock;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * 以 `uid=1000 (system)` 通过 `app_process` 直接调用 `IWallpaperManager#setWallpaperComponentChecked`
 * 将指定壁纸服务应用到桌面与锁屏，并校验 `getWallpaperInfoWithFlags` 生效结果。
 *
 * 纯 Java 零第三方依赖，直接从本应用 `base.apk` 加载，不依赖额外 `.dex` 资产或 `system_server` Hook。
 */
public final class VivoWallpaperSetter {

    private static final int FLAG_SYSTEM = 1;
    private static final int FLAG_LOCK = 2;

    private VivoWallpaperSetter() {
    }

    private static Object getWallpaperService() throws Exception {
        Object binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class)
                .invoke(null, "wallpaper");
        if (binder == null) {
            throw new IllegalStateException("ServiceManager.getService(\"wallpaper\") returned null");
        }
        return Class.forName("android.app.IWallpaperManager$Stub")
                .getMethod("asInterface", Class.forName("android.os.IBinder"))
                .invoke(null, binder);
    }

    private static String queryComponent(Object manager, int which, int userId) throws Exception {
        Object info = null;
        try {
            Method m = manager.getClass().getMethod("getWallpaperInfoWithFlags", int.class, int.class);
            m.setAccessible(true);
            info = m.invoke(manager, which, userId);
        } catch (NoSuchMethodException ignored) {
            Method m = manager.getClass().getMethod("getWallpaperInfo", int.class);
            m.setAccessible(true);
            info = m.invoke(manager, userId);
        }
        if (info == null) return "STATIC";
        ComponentName cn = (ComponentName) info.getClass().getMethod("getComponent").invoke(info);
        return cn != null ? cn.flattenToString() : "STATIC";
    }

    private static boolean setForWhich(Object manager, ComponentName component, int which, int userId)
            throws Exception {
        for (Method m : manager.getClass().getMethods()) {
            if (!"setWallpaperComponentChecked".equals(m.getName())) continue;
            Class<?>[] p = m.getParameterTypes();
            if (p.length != 4 || p[1] != String.class || p[2] != int.class || p[3] != int.class) {
                continue;
            }
            Object firstArg;
            if (p[0] == ComponentName.class) {
                firstArg = component;
            } else if ("android.app.wallpaper.WallpaperDescription".equals(p[0].getName())) {
                Class<?> builderClass = Class.forName(p[0].getName() + "$Builder");
                Object builder = builderClass.getConstructor().newInstance();
                builderClass.getMethod("setComponent", ComponentName.class).invoke(builder, component);
                firstArg = builderClass.getMethod("build").invoke(builder);
            } else {
                continue;
            }
            m.setAccessible(true);
            Object result = m.invoke(manager, firstArg, "android", which, userId);
            if (Boolean.FALSE.equals(result)) {
                throw new IllegalStateException("System rejected setWallpaperComponentChecked(which=" + which + ")");
            }
            verifyWhich(manager, component, which, userId);
            return true;
        }
        return false;
    }

    private static boolean setThreeArg(Object manager, ComponentName component, int userId) throws Exception {
        for (Method m : manager.getClass().getMethods()) {
            if (!"setWallpaperComponentChecked".equals(m.getName())) continue;
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 3 && p[0] == ComponentName.class && p[1] == String.class && p[2] == int.class) {
                m.setAccessible(true);
                m.invoke(manager, component, "android", userId);
                verifyWhich(manager, component, FLAG_SYSTEM, userId);
                return true;
            }
        }
        return false;
    }

    private static void verifyWhich(Object manager, ComponentName component, int which, int userId)
            throws Exception {
        String expected = component.flattenToString();
        String actual = queryComponent(manager, which, userId);
        long deadline = SystemClock.uptimeMillis() + 2500L;
        while (!expected.equals(actual) && SystemClock.uptimeMillis() < deadline) {
            Thread.sleep(100L);
            actual = queryComponent(manager, which, userId);
        }
        if (!expected.equals(actual)) {
            throw new IllegalStateException(
                    "Wallpaper verification mismatch which=" + which + " expected=" + expected + " actual=" + actual);
        }
        System.out.println("VERIFIED which=" + which + " component=" + actual);
    }

    public static void main(String[] args) {
        try {
            if (Process.myUid() != 1000) {
                throw new SecurityException("System UID (1000) required; actual=" + Process.myUid());
            }
            if (args == null || args.length != 3) {
                throw new IllegalArgumentException("Usage: <package> <serviceClass> <userId>");
            }
            String pkg = args[0];
            String serviceClass = args[1];
            int userId = Integer.parseInt(args[2]);
            if (userId < 0 || userId > 10000) {
                throw new IllegalArgumentException("Invalid userId=" + userId);
            }
            ComponentName component = new ComponentName(pkg, serviceClass);
            Object manager = getWallpaperService();

            boolean applied = setForWhich(manager, component, FLAG_SYSTEM, userId);
            if (applied) {
                setForWhich(manager, component, FLAG_LOCK, userId);
            } else if (!setThreeArg(manager, component, userId)) {
                throw new NoSuchMethodException("No supported setWallpaperComponentChecked overload found");
            }
            System.out.println("VIVO_WALLPAPER_VERIFIED");
        } catch (Throwable t) {
            Throwable cause = (t instanceof InvocationTargetException && t.getCause() != null)
                    ? t.getCause()
                    : t;
            System.err.println("ERROR " + cause.getClass().getSimpleName() + ": " + cause.getMessage());
            System.exit(2);
        }
    }
}
