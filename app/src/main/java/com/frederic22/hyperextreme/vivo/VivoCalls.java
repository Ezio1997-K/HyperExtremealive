package com.frederic22.hyperextreme.vivo;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;

/** 仅限隔离的 Vivo 运行时类加载器反射访问工具。 */
final class VivoCalls {
    private final ClassLoader loader;
    private final ConcurrentHashMap<String, Method> methods = new ConcurrentHashMap<>();

    VivoCalls(VivoEngineRuntime runtime) {
        this.loader = runtime.getClassLoader();
    }

    Class<?> type(String name) throws Exception {
        return loader.loadClass(name);
    }

    Object make(String name, Class<?>[] types, Object... args) throws Exception {
        Constructor<?> c = type(name).getDeclaredConstructor(types);
        c.setAccessible(true);
        try {
            return c.newInstance(args);
        } catch (InvocationTargetException e) {
            throw failure(e);
        }
    }

    Object call(Object target, String name, Class<?>[] types, Object... args) throws Exception {
        String key = target.getClass().getName() + "#" + name + Arrays.toString(types);
        Method method = methods.get(key);
        if (method == null) {
            for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
                try {
                    method = c.getDeclaredMethod(name, types);
                    break;
                } catch (NoSuchMethodException ignored) {
                }
            }
            if (method == null) throw new NoSuchMethodException(key);
            method.setAccessible(true);
            methods.put(key, method);
        }
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw failure(e);
        }
    }

    Object call(Object target, String name) throws Exception {
        return call(target, name, new Class<?>[0]);
    }

    Object get(Object target, String name) throws Exception {
        return field(target, name).get(target);
    }

    void set(Object target, String name, Object value) throws Exception {
        field(target, name).set(target, value);
    }

    private Field field(Object target, String name) throws Exception {
        for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
            }
        }
        throw new NoSuchFieldException(target.getClass().getName() + "#" + name);
    }

    private static Exception failure(InvocationTargetException e) {
        Throwable cause = e.getCause();
        return cause instanceof Exception ? (Exception) cause : new Exception(cause);
    }
}
