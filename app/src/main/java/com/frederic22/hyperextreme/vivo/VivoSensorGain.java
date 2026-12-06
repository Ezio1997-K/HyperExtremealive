package com.frederic22.hyperextreme.vivo;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;

/** 仅按相对档位（-50..+50）缩放陀螺仪角速度输入，保留 Vivo 原版阻尼与角度积分。 */
final class VivoSensorGain implements SensorEventListener, AutoCloseable {
    private final SensorManager manager;
    private final SensorEventListener original;
    private final Sensor gyro;
    private final int sampling;
    private float gain;
    private boolean registered;
    private boolean active;

    VivoSensorGain(Context context, VivoCalls api, Object sensor, int relative) throws Exception {
        this.manager = context.getSystemService(SensorManager.class);
        this.original = (SensorEventListener) sensor;
        this.gyro = (Sensor) api.get(sensor, "d");
        this.sampling = (Integer) api.get(sensor, "j");
        this.gain = multiplier(relative);
    }

    static float multiplier(int relative) {
        int value = Math.max(-50, Math.min(50, relative));
        return (float) Math.pow(value < 0 ? 10 : 2, value / 50.0);
    }

    /** 灭屏瞬间摘掉陀螺监听，不等 Engine 可见性回调。之后可由 {@link #start()} 重新注册。 */
    void stop() {
        active = false;
        if (manager == null) return;
        if (registered) {
            manager.unregisterListener(this);
            registered = false;
        }
        if (gyro != null) manager.unregisterListener(original, gyro);
    }

    void start() {
        active = true;
        if (gyro == null || manager == null) return;
        if (gain == 1f) {
            if (registered) {
                manager.unregisterListener(this);
                registered = false;
            }
            manager.registerListener(original, gyro, sampling);
            return;
        }
        manager.unregisterListener(original, gyro);
        if (registered) {
            manager.registerListener(this, gyro, sampling);
            return;
        }
        registered = manager.registerListener(this, gyro, sampling);
        if (!registered) {
            manager.registerListener(original, gyro, sampling);
        }
    }

    void relative(int value) {
        gain = multiplier(value);
        if (!active || gyro == null || manager == null) return;
        if (gain == 1f && registered) {
            manager.unregisterListener(this);
            registered = false;
            manager.registerListener(original, gyro, sampling);
        } else if (gain != 1f) {
            start();
        }
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        float x = event.values[0];
        float y = event.values[1];
        float z = event.values[2];
        try {
            event.values[0] = x * gain;
            event.values[1] = y * gain;
            event.values[2] = z * gain;
            original.onSensorChanged(event);
        } finally {
            event.values[0] = x;
            event.values[1] = y;
            event.values[2] = z;
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
        original.onAccuracyChanged(sensor, accuracy);
    }

    @Override
    public void close() {
        active = false;
        if (manager == null) return;
        if (registered) {
            manager.unregisterListener(this);
            registered = false;
        }
        manager.unregisterListener(original);
    }
}
