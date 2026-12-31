// ============================================================
// YuiTag 固件程序入口与启动时序
// 硬件平台: Nordic nRF52810 / nRF Connect SDK (Zephyr)
// ============================================================

#include <zephyr/kernel.h>
#include <zephyr/bluetooth/bluetooth.h>

#include "yuitag_config.h"
#include "yuitag_platform.h"
#include "yuitag_crypto.h"
#include "yuitag_device.h"
#include "yuitag_buzzer_types.h"
#include "yuitag_ble.h"
#include "yuitag_findmy.h"
#include "app.h"

static YuiTagDevice g_dev;

static void bt_ready(int err)
{
    if (err) {
        platform_log("[BT] enable failed: %d", err);
        return;
    }

    platform_log("[BT] Ready");

    uint8_t mac[6];
    platform_get_mac(mac);
    yuitag_device_init(&g_dev, mac);

    bool resetTriggered = yuitag_device_power_cycle_check(&g_dev);
    // 出厂复位时跳过开机音，避免覆盖复位提示音
    if (!resetTriggered) {
        yuitag_beep_startup();
    }

    yuitag_ble_set_device_name(g_dev.deviceName);
    yuitag_ble_update_dis_values(&g_dev);

    // 置于广播构建前以同步 FindMy 状态位
    yuitag_findmy_init();
    if (g_dev.findmyEnabled) {
        if (!yuitag_findmy_enable()) {
            g_dev.findmyEnabled = false;
            platform_log("[FINDMY] Enable failed at boot, reverting flag");
        } else {
            yuitag_findmy_update_battery(g_dev.batteryLevel);
        }
    }
    yuitag_ble_update_param_value(&g_dev);

    yuitag_ble_update_advertising(&g_dev, true);

    app_mark_initialized();
    platform_log("[BOOT] YuiTag initialized");
}

int main(void)
{
    platform_init();
    yuitag_crypto_init();
    app_init(&g_dev);
    yuitag_ble_init(&g_dev);

    int err = bt_enable(bt_ready);
    if (err) {
        platform_log("[BT] bt_enable failed: %d", err);
    }

    // 永久休眠，由中断与系统工作队列驱动低功耗调度
    while (1) {
        k_sleep(K_FOREVER);
    }
    return 0;
}
