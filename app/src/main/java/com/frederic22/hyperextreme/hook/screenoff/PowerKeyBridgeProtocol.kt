package com.frederic22.hyperextreme.hook.screenoff

import com.frederic22.hyperextreme.BuildConfig

/**
 * `system_server` ↔ `com.android.systemui` 物理电源键短按灭屏移交协议常量。
 *
 * 严格零 UI / GL / Renderer / SharedPreferences 依赖，保证 `system_server` 加载零开销。
 */
internal object PowerKeyBridgeProtocol {
    const val SYSTEM_SERVER_PACKAGE = "android"
    const val SYSTEM_UI_PACKAGE = "com.android.systemui"
    const val SYSTEM_UID = 1000

    /**
     * `system_server` 侧零开销门控系统属性：
     * - `"1"`：熄屏特效已启用且当前允许生效；
     * - `"0"`（默认）：熄屏特效关闭或被互斥，物理电源键 100% 零拦截放行。
     */
    const val PROP_POWER_KEY_ENABLED = "debug.hyperextreme.screenoff_power"

    /**
     * `system_server` 与 `com.android.systemui` 双向均持有的系统签名/特权权限，
     * 即使 SystemUI 跑在非 `UID 1000`（如独立 `UID 10231`）上也必然持有该权限，
     * 严禁在此链路混用模块自定义签名权限 `PERM_VIVO_BRIDGE`。
     */
    const val PERM_SYSTEM_UI_BRIDGE = "android.permission.STATUS_BAR_SERVICE"

    fun isTrustedSystemServerSender(sentFromUid: Int, sentFromPackage: String?): Boolean =
        sentFromUid == SYSTEM_UID || sentFromPackage == SYSTEM_SERVER_PACKAGE

    fun isTrustedSystemUiSender(sentFromPackage: String?): Boolean =
        sentFromPackage == SYSTEM_UI_PACKAGE

    const val ACTION_POWER_KEY_SLEEP = BuildConfig.APPLICATION_ID + ".ACTION_POWER_KEY_SLEEP"
    const val ACTION_POWER_KEY_ACK = BuildConfig.APPLICATION_ID + ".ACTION_POWER_KEY_ACK"
    const val ACTION_POWER_KEY_CANCEL = BuildConfig.APPLICATION_ID + ".ACTION_POWER_KEY_CANCEL"

    const val EXTRA_REQ_ID = "req_id"
    const val EXTRA_EVENT_TIME = "event_time"
    const val EXTRA_FLAGS = "flags"
    const val EXTRA_ACCEPTED = "accepted"
    const val EXTRA_ANIM_DURATION_MS = "anim_duration_ms"

    const val GO_TO_SLEEP_REASON_POWER_BUTTON = 4
    /** 接单看门狗：等待 SystemUI 回发 ACK/NACK 的超时上限。 */
    const val WATCHDOG_TIMEOUT_MS = 300L
    /** 最终灭屏看门狗缓冲：SystemUI 确认接单后，覆盖 `dur + 800ms` 仍未入睡则自动兜底补发灭屏。 */
    const val FINAL_WATCHDOG_BUFFER_MS = 800L
    const val DEFAULT_FINAL_WATCHDOG_MS = 2300L
    const val MIN_FINAL_WATCHDOG_MS = 1200L
    const val MAX_FINAL_WATCHDOG_MS = 5000L
    const val MAX_CANCEL_WINDOW_MS = 5000L
}
