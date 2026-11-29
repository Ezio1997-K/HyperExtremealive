package com.frederic22.hyperextreme.vivo;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;

/**
 * 液态壁纸去重力后的运动灵敏度缩放代理（`-50..+50`）。
 */
public final class VivoLiquidSensitivity implements AutoCloseable {
    private final VivoCalls api;
    private final Object sensor;
    private final Object original;
    private volatile float gain;

    public VivoLiquidSensitivity(VivoCalls api, Object sensor, int relative) throws Exception {
        this.api = api;
        this.sensor = sensor;
        this.original = api.get(sensor, "b");
        relative(relative);
        Class<?> callback = api.type("e4.a");
        Object scaled = Proxy.newProxyInstance(
                callback.getClassLoader(),
                new Class<?>[]{callback},
                (proxy, method, args) -> {
                    float factor = gain;
                    if ("p".equals(method.getName()) && factor != 1f && args != null && args.length >= 3) {
                        args = new Object[]{
                            ((Float) args[0]) * factor,
                            ((Float) args[1]) * factor,
                            ((Float) args[2]) * factor
                        };
                    }
                    try {
                        return method.invoke(original, args);
                    } catch (InvocationTargetException error) {
                        throw error.getCause() != null ? error.getCause() : error;
                    }
                }
        );
        api.set(sensor, "b", scaled);
    }

    public void relative(int value) {
        gain = VivoSensorGain.multiplier(value);
    }

    @Override
    public void close() throws Exception {
        api.set(sensor, "b", original);
    }
}
