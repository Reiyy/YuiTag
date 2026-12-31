/* ============================================================
 * YuiTag 主应用逻辑与事件调度 (EFR32BG22)
 * ============================================================ */

#include "sl_bt_api.h"
#include "sl_bt_in_place_ota_dfu.h"
#include "gatt_db.h"
#include "sl_main_init.h"
#include "app_assert.h"
#include "app_timer.h"
#include "app.h"

// YuiTag 业务模块
#include "yuitag_config.h"
#include "yuitag_crypto.h"
#include "yuitag_platform.h"
#include "yuitag_device.h"
#include "yuitag_ble.h"

#ifndef IS_SPARKS
#include "yuitag_findmy.h"
#endif

/* --- 全局状态 --- */
static YuiTagDevice g_dev;
static bool         g_initialized = false;

// 预留出厂复位触发标记
static bool         s_pending_factory_reset = false;

bool app_is_factory_reset_triggered(void)
{
    return s_pending_factory_reset;
}

// 心跳超时与电量采样周期定时器 (运行于 EM2 深度休眠模式)
static app_timer_t  s_periodic_timer;

/* --- 周期定时器回调 (唤醒主循环) --- */
static void periodic_timer_callback(app_timer_t *timer, void *data)
{
    (void)timer;
    (void)data;
    app_proceed();
}

/* --- 应用程序初始化 --- */
void app_init(void)
{
    platform_init();

#if defined(DEBUG) || (defined(YUITAG_LOG_ENABLE) && YUITAG_LOG_ENABLE)
    // 开机延时 3s：仅在调试/使能日志模式下启用，供 SWD 调试器在进入深度休眠前连接
    sl_sleeptimer_delay_millisecond(3000);
#endif

    yuitag_crypto_init();

    // 启动周期性心跳与电量检测定时器 (SDK自动处理EM2低功耗休眠)
    app_timer_start(&s_periodic_timer,
                    PERIODIC_CHECK_INTERVAL_MS,
                    periodic_timer_callback,
                    NULL,
                    true);
}

/* --- 主循环处理流程 (由 app_proceed 唤醒执行) --- */
void app_process_action(void)
{
    if (!app_is_process_required()) {
        return;
    }

    if (!g_initialized) {
        return;
    }

    yuitag_device_process_events(&g_dev);
}

/* --- 蓝牙栈底层事件总入口 (重写 SDK 弱符号实现) --- */
void sl_bt_on_event(sl_bt_msg_t *evt)
{
    if (SL_BT_MSG_ID(evt->header) == sl_bt_evt_system_boot_id) {
        g_initialized = false;
    }

    yuitag_ble_on_event(evt, &g_dev);

    // Boot 事件完成后在应用层执行闭环业务处理
    if (SL_BT_MSG_ID(evt->header) == sl_bt_evt_system_boot_id) {
        g_initialized = true;
        s_pending_factory_reset = false;

#ifndef IS_SPARKS
        yuitag_findmy_init();
        if (g_dev.findmyEnabled) {
            if (yuitag_findmy_enable()) {
                yuitag_findmy_update_battery(g_dev.batteryLevel);
            } else if (!g_dev.isBound || !yuitag_findmy_has_seed()) {
                g_dev.findmyEnabled = false;
                platform_log("[FINDMY] Enable failed at boot, reverting flag");
            } else {
                platform_log("[FINDMY] Deferred at boot until time sync");
            }
        }
#endif
        yuitag_ble_update_param_value(&g_dev);
        yuitag_ble_update_advertising(&g_dev, true);
    }
}

/* --- OTA DFU 安全鉴权回调 (仅允许协议握手成功的已绑定设备升级) --- */
sl_bt_in_place_ota_dfu_security_sts_t sl_bt_in_place_ota_dfu_security_status(
    bd_addr address, uint8_t connection, uint8_t bonding)
{
    (void)address;
    (void)connection;
    (void)bonding;

    platform_log("[OTA-SEC] isBound=%d auth=%d bonding=%d",
                 g_dev.isBound, g_dev.otaAuthorized, bonding);

    if (g_dev.isBound && g_dev.otaAuthorized) {
        platform_log("[OTA-SEC] ACCEPT");
        return SL_BT_IN_PLACE_OTA_DFU_SECURITY_ACCEPT;
    }

    platform_log("[OTA-SEC] DENY");
    return SL_BT_IN_PLACE_OTA_DFU_SECURITY_DENY;
}

bool app_is_ota_authorized(void)
{
    return g_dev.otaAuthorized;
}

void app_ota_authorize(void)
{
    g_dev.otaAuthorized = true;
    platform_log("[OTA] Authorized");
}

void app_ota_deauthorize(void)
{
    g_dev.otaAuthorized = false;
}
