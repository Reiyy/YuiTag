// ============================================================
// YuiTag BLE 协议栈实现 - Zephyr Bluetooth Host
// ============================================================

#include "yuitag_ble.h"
#include "yuitag_crypto.h"
#include "yuitag_platform.h"
#include "yuitag_adv.h"
#include "app.h"

#include <zephyr/bluetooth/bluetooth.h>
#include <zephyr/bluetooth/gatt.h>
#include <zephyr/bluetooth/uuid.h>
#include <zephyr/bluetooth/conn.h>
#include <zephyr/sys/atomic.h>
#include <zephyr/sys/byteorder.h>
#include <zephyr/sys/util.h>
#include <zephyr/kernel.h>

#include <string.h>

#ifndef IS_SPARKS
#include "yuitag_findmy.h"
#endif

// ============================================================
// 自定义 128 位 UUID (基准: 722Axxxx-8a74-432f-9055-7ed8a5584a11)
// ============================================================
#define YUITAG_UUID_SVC   BT_UUID_DECLARE_128(BT_UUID_128_ENCODE(0x722aaa00, 0x8a74, 0x432f, 0x9055, 0x7ed8a5584a11))
#define YUITAG_UUID_BIND  BT_UUID_DECLARE_128(BT_UUID_128_ENCODE(0x722aaa42, 0x8a74, 0x432f, 0x9055, 0x7ed8a5584a11))
#define YUITAG_UUID_CMD   BT_UUID_DECLARE_128(BT_UUID_128_ENCODE(0x722aaa43, 0x8a74, 0x432f, 0x9055, 0x7ed8a5584a11))
#define YUITAG_UUID_PARAM BT_UUID_DECLARE_128(BT_UUID_128_ENCODE(0x722aaa46, 0x8a74, 0x432f, 0x9055, 0x7ed8a5584a11))

// ============================================================
// 模块内部状态
// ============================================================
static YuiTagDevice *g_dev;
static struct bt_conn *g_conn;
static struct bt_le_ext_adv *s_normal_adv = NULL;
static bool g_connected = false;
static bool g_cccd_bind = false;
static bool g_cccd_cmd  = false;
static bool g_cccd_param = false;
static bool g_adv_failed = false;

static uint32_t g_conn_start_ms = 0;
static bool g_conn_param_updated = false;
static struct k_work_delayable s_conn_param_work;
static void conn_param_work_handler(struct k_work *work);

static struct k_work_delayable s_adv_refresh_work;
static void adv_refresh_work_handler(struct k_work *work)
{
    (void)work;
    if (g_dev) {
        yuitag_ble_update_advertising(g_dev, true);
        app_proceed();
    }
}

// 专用绑定加密工作队列 (4096 字节栈空间)
// ECDH 软件计算栈开销较大，移至独立线程处理，避免在 BLE RX 线程触发栈溢出
#define BIND_CRYPTO_STACK_SIZE 4096
static K_THREAD_STACK_DEFINE(s_bind_crypto_stack, BIND_CRYPTO_STACK_SIZE);
static struct k_work_q s_bind_crypto_wq;
static struct k_work s_bind_crypto_work;
static uint8_t s_peer_pubkey[ECDH_PUBKEY_LEN];
static atomic_t s_conn_gen = ATOMIC_INIT(0);
static atomic_val_t s_bind_req_gen = 0;

// ============================================================
// CCCD 特征通知使能状态变更回调
// ============================================================
static void ccc_bind_changed(const struct bt_gatt_attr *attr, uint16_t value)
{
    (void)attr;
    g_cccd_bind = (value == BT_GATT_CCC_NOTIFY);
    platform_log("[GATT] CCC bind notif=%d", g_cccd_bind);
}

static void ccc_cmd_changed(const struct bt_gatt_attr *attr, uint16_t value)
{
    (void)attr;
    g_cccd_cmd = (value == BT_GATT_CCC_NOTIFY);
    platform_log("[GATT] CCC cmd notif=%d", g_cccd_cmd);
}

static void ccc_param_changed(const struct bt_gatt_attr *attr, uint16_t value)
{
    (void)attr;
    g_cccd_param = (value == BT_GATT_CCC_NOTIFY);
    platform_log("[GATT] CCC param notif=%d", g_cccd_param);
}

// ============================================================
// 特征通知发送辅助函数
// ============================================================
static void notify_by_uuid(const struct bt_uuid *uuid,
                           const uint8_t *data, size_t len)
{
    unsigned int key = irq_lock();
    struct bt_conn *conn = (g_connected && g_conn) ? bt_conn_ref(g_conn) : NULL;
    irq_unlock(key);
    if (!conn) {
        return;
    }

    bool ccc_enabled;
    if (!bt_uuid_cmp(uuid, YUITAG_UUID_BIND)) {
        ccc_enabled = g_cccd_bind;
    } else if (!bt_uuid_cmp(uuid, YUITAG_UUID_CMD)) {
        ccc_enabled = g_cccd_cmd;
    } else if (!bt_uuid_cmp(uuid, YUITAG_UUID_PARAM)) {
        ccc_enabled = g_cccd_param;
    } else {
        bt_conn_unref(conn);
        return;
    }

    if (!ccc_enabled) {
        bt_conn_unref(conn);
        return;
    }

    uint16_t mtu = bt_gatt_get_mtu(conn);
    if ((size_t)mtu < 3U + len) {
        bt_conn_unref(conn);
        return;
    }

    struct bt_gatt_notify_params params = {
        .uuid = uuid,
        .attr = NULL,
        .data = data,
        .len = (uint16_t)len,
        .func = NULL,
        .user_data = NULL,
    };
    bt_gatt_notify_cb(conn, &params);
    bt_conn_unref(conn);
}

static void send_notify_by_ch(yuitag_notify_ch_t ch, const uint8_t *data, size_t len)
{
    switch (ch) {
    case YUITAG_NOTIFY_BIND:
        notify_by_uuid(YUITAG_UUID_BIND, data, len);
        break;
    case YUITAG_NOTIFY_CMD:
        notify_by_uuid(YUITAG_UUID_CMD, data, len);
        break;
    case YUITAG_NOTIFY_PARAM:
        notify_by_uuid(YUITAG_UUID_PARAM, data, len);
        break;
    default:
        break;
    }
}

// ============================================================
// 绑定协商加密任务处理 (独立大栈工作队列线程)
// ============================================================
static void bind_crypto_work_handler(struct k_work *work)
{
    (void)work;

    unsigned int key = irq_lock();
    atomic_val_t req_gen = s_bind_req_gen;
    struct bt_conn *conn = (g_connected && g_conn && atomic_get(&s_conn_gen) == req_gen)
                           ? bt_conn_ref(g_conn) : NULL;
    bool now_connected = g_connected;
    irq_unlock(key);

    if (!conn) {
        if (!now_connected && g_dev && !g_dev->isBound) {
            g_dev->pendingBindAbort = true;
            app_proceed();
        }
        return;
    }

    uint8_t tagPubKey[ECDH_PUBKEY_LEN];
    size_t pubKeyLen = 0;

    bool ok = yuitag_device_bind_process_peer_key(g_dev, s_peer_pubkey, ECDH_PUBKEY_LEN,
                                                  tagPubKey, &pubKeyLen);

    key = irq_lock();
    bool same_conn = g_connected && (g_conn == conn) && (atomic_get(&s_conn_gen) == req_gen);
    now_connected = g_connected;
    irq_unlock(key);

    if (!same_conn) {
        bt_conn_unref(conn);
        if (g_dev && !g_dev->isBound) {
            if (!now_connected) {
                g_dev->pendingBindAbort = true;
                app_proceed();
            } else {
                // 已快速建立新连接：仅清除旧会话遗留的 waitingVerify 与临时 AESKey，保留新连接的 ECDH 密钥对
                g_dev->waitingVerify = false;
                yuitag_crypto_clear_aes_key();
            }
        }
        return;
    }

    if (!ok) {
        uint8_t fail = STATUS_FAILED;
        notify_by_uuid(YUITAG_UUID_BIND, &fail, 1);
        g_dev->pendingBindAbort = true;
        app_proceed();
        bt_conn_unref(conn);
        return;
    }

    uint16_t mtu = bt_gatt_get_mtu(conn);
    if ((size_t)mtu < 3U + pubKeyLen) {
        platform_log("[BIND] MTU too small for pubkey (%d bytes, MTU=%u)",
                     pubKeyLen, mtu);
        uint8_t fail = STATUS_FAILED;
        notify_by_uuid(YUITAG_UUID_BIND, &fail, 1);
        g_dev->pendingBindAbort = true;
        app_proceed();
        bt_conn_unref(conn);
        return;
    }

    notify_by_uuid(YUITAG_UUID_BIND, tagPubKey, pubKeyLen);
    bt_conn_unref(conn);
    platform_log("[BIND] Sent Tag pubkey (%d bytes)", pubKeyLen);
}

// ============================================================
// GATT 读特征回调 (DIS 设备信息与参数通道)
// ============================================================
static ssize_t read_dis_string(struct bt_conn *conn,
                               const struct bt_gatt_attr *attr,
                               void *buf, uint16_t len, uint16_t offset)
{
    const char *str = (const char *)attr->user_data;
    return bt_gatt_attr_read(conn, attr, buf, len, offset, str, strlen(str));
}

static ssize_t read_param(struct bt_conn *conn,
                          const struct bt_gatt_attr *attr,
                          void *buf, uint16_t len, uint16_t offset)
{
    uint8_t paramBuf[PARAM_READ_BUF_MAX_LEN];
    size_t paramLen = yuitag_device_param_read(g_dev, paramBuf, sizeof(paramBuf));
    if (paramLen == 0) {
        return BT_GATT_ERR(BT_ATT_ERR_UNLIKELY);
    }
    return bt_gatt_attr_read(conn, attr, buf, len, offset, paramBuf, paramLen);
}

// ============================================================
// GATT 写特征回调
// ============================================================
static ssize_t write_bind(struct bt_conn *conn, const struct bt_gatt_attr *attr,
                          const void *buf, uint16_t len, uint16_t offset, uint8_t flags)
{
    (void)conn; (void)attr; (void)offset; (void)flags;

    if (g_dev->isBound) {
        platform_log("[BIND] Ignored: already bound");
        return len;
    }

    if (g_dev->waitingVerify) {
        platform_log("[BIND] Ignored: bind already in progress");
        return len;
    }

    if (len != ECDH_PUBKEY_LEN || ((const uint8_t *)buf)[0] != 0x04) {
        platform_log("[BIND] Invalid pubkey format (len=%d, fmt=0x%02X)",
                     len, len > 0 ? ((const uint8_t *)buf)[0] : 0x00);
        uint8_t fail = STATUS_FAILED;
        notify_by_uuid(YUITAG_UUID_BIND, &fail, 1);
        g_dev->pendingBindAbort = true;
        app_proceed();
        return len;
    }

    // 标记绑定中，记录当前连接代数并将 ECDH 计算提交至大栈独立工作队列执行
    g_dev->waitingVerify = true;
    memcpy(s_peer_pubkey, buf, ECDH_PUBKEY_LEN);
    s_bind_req_gen = atomic_get(&s_conn_gen);
    k_work_submit_to_queue(&s_bind_crypto_wq, &s_bind_crypto_work);
    return len;
}

static ssize_t write_cmd(struct bt_conn *conn, const struct bt_gatt_attr *attr,
                         const void *buf, uint16_t len, uint16_t offset, uint8_t flags)
{
    (void)conn; (void)attr; (void)offset; (void)flags;

    yuitag_response_t resp = {0};
    yuitag_device_handle_cmd_write(g_dev, buf, len, &resp);

    if (resp.channel != YUITAG_NOTIFY_NONE) {
        send_notify_by_ch(resp.channel, resp.data, resp.len);
    }

    if (g_dev->pendingConnParamReset) {
        g_dev->pendingConnParamReset = false;
        yuitag_ble_update_dis_values(g_dev);
        g_conn_param_updated = false;
        k_work_reschedule(&s_conn_param_work, K_MSEC(CONN_PARAM_DELAY_MS));
    }

    if (g_dev->pendingUnbindClear || g_dev->pendingAdvRefresh || g_dev->pendingBindAbort ||
        g_dev->pendingBindSave || g_dev->pendingParamSave || g_dev->pendingFindmyChange) {
        app_proceed();
    }

    return len;
}

static ssize_t write_param(struct bt_conn *conn, const struct bt_gatt_attr *attr,
                           const void *buf, uint16_t len, uint16_t offset, uint8_t flags)
{
    (void)conn; (void)attr; (void)offset; (void)flags;

    yuitag_response_t resp = {0};
    yuitag_device_handle_param_write(g_dev, buf, len, &resp);

    if (resp.channel != YUITAG_NOTIFY_NONE) {
        send_notify_by_ch(resp.channel, resp.data, resp.len);
    }

    if (g_dev->pendingParamSave || g_dev->pendingAdvRefresh || g_dev->pendingFindmyChange ||
        g_dev->pendingFindmyTxPower || g_dev->pendingFindmyInterval) {
        app_proceed();
    }
    yuitag_ble_update_param_value(g_dev);

    return len;
}

// ============================================================
// GATT Service Definition
// ============================================================

static ssize_t read_serial(struct bt_conn *conn,
                           const struct bt_gatt_attr *attr,
                           void *buf, uint16_t len, uint16_t offset);

static ssize_t read_system_id(struct bt_conn *conn,
                              const struct bt_gatt_attr *attr,
                              void *buf, uint16_t len, uint16_t offset);

/* 设备信息服务 (DIS, 0x180A) */
BT_GATT_SERVICE_DEFINE(dis_svc,
    BT_GATT_PRIMARY_SERVICE(BT_UUID_DIS),
    BT_GATT_CHARACTERISTIC(BT_UUID_DECLARE_16(0x2A29),
        BT_GATT_CHRC_READ, BT_GATT_PERM_READ, read_dis_string, NULL, (void *)MANUFACTURER),
    BT_GATT_CHARACTERISTIC(BT_UUID_DECLARE_16(0x2A24),
        BT_GATT_CHRC_READ, BT_GATT_PERM_READ, read_dis_string, NULL, (void *)MODEL_NUMBER),
    BT_GATT_CHARACTERISTIC(BT_UUID_DECLARE_16(0x2A25),
        BT_GATT_CHRC_READ, BT_GATT_PERM_READ, read_serial, NULL, NULL),
    BT_GATT_CHARACTERISTIC(BT_UUID_DECLARE_16(0x2A23),
        BT_GATT_CHRC_READ, BT_GATT_PERM_READ, read_system_id, NULL, NULL),
    BT_GATT_CHARACTERISTIC(BT_UUID_DECLARE_16(0x2A27),
        BT_GATT_CHRC_READ, BT_GATT_PERM_READ, read_dis_string, NULL, (void *)HW_VERSION),
    BT_GATT_CHARACTERISTIC(BT_UUID_DECLARE_16(0x2A26),
        BT_GATT_CHRC_READ, BT_GATT_PERM_READ, read_dis_string, NULL, (void *)FW_VERSION),
    BT_GATT_CHARACTERISTIC(BT_UUID_DECLARE_16(0x2A28),
        BT_GATT_CHRC_READ, BT_GATT_PERM_READ, read_dis_string, NULL, (void *)YUITAG_CORE_VERSION),
);

/* YuiTag 核心服务 (722aaa00-...) */
BT_GATT_SERVICE_DEFINE(yuitag_core_svc,
    BT_GATT_PRIMARY_SERVICE(YUITAG_UUID_SVC),

    BT_GATT_CHARACTERISTIC(YUITAG_UUID_BIND,
        BT_GATT_CHRC_WRITE | BT_GATT_CHRC_NOTIFY,
        BT_GATT_PERM_WRITE, NULL, write_bind, NULL),
    BT_GATT_CCC(ccc_bind_changed, BT_GATT_PERM_READ | BT_GATT_PERM_WRITE),

    BT_GATT_CHARACTERISTIC(YUITAG_UUID_CMD,
        BT_GATT_CHRC_WRITE | BT_GATT_CHRC_NOTIFY,
        BT_GATT_PERM_WRITE, NULL, write_cmd, NULL),
    BT_GATT_CCC(ccc_cmd_changed, BT_GATT_PERM_READ | BT_GATT_PERM_WRITE),

    BT_GATT_CHARACTERISTIC(YUITAG_UUID_PARAM,
        BT_GATT_CHRC_READ | BT_GATT_CHRC_WRITE | BT_GATT_CHRC_NOTIFY,
        BT_GATT_PERM_READ | BT_GATT_PERM_WRITE, read_param, write_param, NULL),
    BT_GATT_CCC(ccc_param_changed, BT_GATT_PERM_READ | BT_GATT_PERM_WRITE),
);

/* ------------------------------------------------------------
 * DIS 特征值动态读取
 * ------------------------------------------------------------ */
static ssize_t read_serial(struct bt_conn *conn,
                           const struct bt_gatt_attr *attr,
                           void *buf, uint16_t len, uint16_t offset)
{
    if (!g_dev) {
        return BT_GATT_ERR(BT_ATT_ERR_UNLIKELY);
    }
    return bt_gatt_attr_read(conn, attr, buf, len, offset,
                             g_dev->serial, strlen(g_dev->serial));
}

static ssize_t read_system_id(struct bt_conn *conn,
                              const struct bt_gatt_attr *attr,
                              void *buf, uint16_t len, uint16_t offset)
{
    /* 生成 8 字节 Bluetooth System ID (EUI-64, 构造逻辑在 YuiTagCore) */
    uint8_t mac[6];
    uint8_t sid[8];

    platform_get_mac(mac);
    yuitag_crypto_make_system_id(mac, sid);

    return bt_gatt_attr_read(conn, attr, buf, len, offset, sid, sizeof(sid));
}

/* ------------------------------------------------------------
 * 广播控制与发射功率调节
 * ------------------------------------------------------------ */
#include <zephyr/bluetooth/hci.h>
#if defined(CONFIG_BT_HCI_VS) || defined(CONFIG_BT_CTLR) || defined(CONFIG_BT_LL_SOFTDEVICE)
#include <zephyr/bluetooth/hci_vs.h>
#endif

static int set_adv_tx_power(struct bt_le_ext_adv *adv, int8_t power_dbm)
{
    if (!adv) {
        return -EINVAL;
    }
    int8_t valid_powers[] = { 4, 3, 0, -4, -8, -12, -16, -20, -40 };
    int8_t selected = -40;
    for (size_t i = 0; i < ARRAY_SIZE(valid_powers); i++) {
        if (power_dbm >= valid_powers[i]) {
            selected = valid_powers[i];
            break;
        }
    }

#if defined(BT_HCI_OP_VS_WRITE_TX_POWER_LEVEL)
    struct bt_hci_cp_vs_write_tx_power_level *cp;
    struct net_buf *buf, *rsp = NULL;
    uint8_t handle = bt_le_ext_adv_get_index(adv);

    buf = bt_hci_cmd_alloc(K_FOREVER);
    if (!buf) {
        platform_log("[ADV] Set TX power alloc failed (handle=%u)", handle);
        return -ENOMEM;
    }

    cp = net_buf_add(buf, sizeof(*cp));
    cp->handle_type = BT_HCI_VS_LL_HANDLE_TYPE_ADV;
    cp->handle = sys_cpu_to_le16(handle);
    cp->tx_power_level = selected;

    int err = bt_hci_cmd_send_sync(BT_HCI_OP_VS_WRITE_TX_POWER_LEVEL, buf, &rsp);
    if (err) {
        platform_log("[ADV] Set TX power (%d dBm, handle=%u) failed: %d",
                     selected, handle, err);
    } else {
        int8_t actual = selected;
        if (rsp && rsp->len >= sizeof(struct bt_hci_rp_vs_write_tx_power_level)) {
            struct bt_hci_rp_vs_write_tx_power_level *rp = (void *)rsp->data;
            actual = rp->selected_tx_power;
        }
        platform_log("[ADV] Set TX power: %d dBm (actual: %d dBm, handle=%u)",
                     selected, actual, handle);
    }
    if (rsp) {
        net_buf_unref(rsp);
    }
    return err;
#else
    ARG_UNUSED(selected);
    return 0;
#endif
}

static void stop_normal_adv(void)
{
    if (s_normal_adv) {
        bt_le_ext_adv_stop(s_normal_adv);
        bt_le_ext_adv_delete(s_normal_adv);
        s_normal_adv = NULL;
    }
}

/* 字段布局由 YuiTagCore yuitag_adv 统一构造, 此处仅映射至 Zephyr bt_data */
static void start_advertising(YuiTagDevice *dev, bool connectable)
{
    uint8_t adStorage[32];
    yuitag_adv_seg_t adSegs[4];
    size_t adSegCount = yuitag_adv_build(dev, adSegs, ARRAY_SIZE(adSegs),
                                         adStorage, sizeof(adStorage));
    if (adSegCount == 0) {
        platform_log("[ADV] Failed to build adv data");
        g_adv_failed = true;
        return;
    }

    struct bt_data ad[4];
    size_t adLen = 0;
    for (size_t i = 0; i < adSegCount && adLen < ARRAY_SIZE(ad); i++) {
        ad[adLen].type = adSegs[i].type;
        ad[adLen].data_len = adSegs[i].len;
        ad[adLen].data = adSegs[i].data;
        adLen++;
    }

    uint8_t sdStorage[DEVICE_NAME_MAX_LEN + 1];
    yuitag_adv_seg_t sdSegs[1];
    size_t sdSegCount = yuitag_adv_build_scan_rsp(dev, sdSegs, ARRAY_SIZE(sdSegs),
                                                  sdStorage, sizeof(sdStorage));

    struct bt_data sd[1];
    size_t sdLen = 0;
    if (sdSegCount == 1) {
        sd[0].type = sdSegs[0].type;
        sd[0].data_len = sdSegs[0].len;
        sd[0].data = sdSegs[0].data;
        sdLen = 1;
    }

    uint16_t effInterval = yuitag_device_effective_adv_interval(dev);
    uint32_t units = ((uint32_t)effInterval * 8U) / 5U;
    uint32_t opt = BT_LE_ADV_OPT_USE_IDENTITY;
    opt |= connectable ? BT_LE_ADV_OPT_CONN : BT_LE_ADV_OPT_SCANNABLE;
    struct bt_le_adv_param param = BT_LE_ADV_PARAM_INIT(opt, units, units, NULL);

    int err = bt_le_ext_adv_create(&param, NULL, &s_normal_adv);
    if (err) {
        platform_log("[ADV] Create failed: %d", err);
        s_normal_adv = NULL;
        g_adv_failed = true;
        return;
    }

    err = bt_le_ext_adv_set_data(s_normal_adv, ad, adLen, sd, sdLen);
    if (err) {
        platform_log("[ADV] Set data failed: %d", err);
        stop_normal_adv();
        g_adv_failed = true;
        return;
    }

    err = set_adv_tx_power(s_normal_adv, dev->txPower);
    if (err) {
        stop_normal_adv();
        g_adv_failed = true;
        return;
    }

    err = bt_le_ext_adv_start(s_normal_adv, BT_LE_EXT_ADV_START_DEFAULT);
    if (err) {
        platform_log("[ADV] Start failed: %d", err);
        stop_normal_adv();
        g_adv_failed = true;
        return;
    }

    g_adv_failed = false;
    platform_log("[ADV] Mode=%s connectable=%d interval=%dms txPower=%d",
                 dev->isBound ? "Normal" : "Initial", connectable, effInterval, dev->txPower);
}

void yuitag_ble_update_advertising(YuiTagDevice *dev, bool rebuild_data)
{
    (void)rebuild_data;
    stop_normal_adv();
    start_advertising(dev, !g_connected);
}

bool yuitag_ble_adv_failed(void)
{
    return g_adv_failed;
}

void yuitag_ble_disconnect(void)
{
    if (g_conn) {
        bt_conn_disconnect(g_conn, BT_HCI_ERR_REMOTE_USER_TERM_CONN);
    }
}

bool yuitag_ble_is_connected(void)
{
    return g_connected;
}

/* ------------------------------------------------------------
 * GATT 属性更新
 * ------------------------------------------------------------ */
void yuitag_ble_update_param_value(YuiTagDevice *dev)
{
    /* 参数通道在 read_param 回调中动态生成，无需主动更新缓存 */
    (void)dev;
}

void yuitag_ble_update_dis_values(YuiTagDevice *dev)
{
    /* 解绑或重置设备名称后，同步更新 Zephyr GAP 设备名 */
    bt_set_name(dev->deviceName);
}

void yuitag_ble_set_device_name(const char *name)
{
    bt_set_name(name);
}

/* ------------------------------------------------------------
 * 连接状态回调
 * ------------------------------------------------------------ */
static void connected(struct bt_conn *conn, uint8_t err)
{
    if (err) {
        platform_log("[CONN] Connect failed: %u", err);
        return;
    }

    unsigned int key = irq_lock();
    struct bt_conn *stale_conn = g_conn;
    atomic_inc(&s_conn_gen);
    g_conn = bt_conn_ref(conn);
    g_connected = true;
    irq_unlock(key);
    if (stale_conn) {
        bt_conn_unref(stale_conn);
    }
    g_conn_start_ms = platform_millis();
    g_conn_param_updated = false;
    g_cccd_bind = g_cccd_cmd = g_cccd_param = false;

    yuitag_device_on_connected(g_dev);

    /* 已绑定状态下，延时 15.0 秒申请温和降速连接参数 (预留充裕窗口给服务发现与 OTA 授权，授权后不降速) */
    if (g_dev && g_dev->isBound) {
        k_work_reschedule(&s_conn_param_work, K_MSEC(CONN_PARAM_DELAY_MS));
    }

    /* 延迟 30ms 重配为仅可扫描广播，避开 BT_RX 清理竞态 */
    k_work_reschedule(&s_adv_refresh_work, K_MSEC(30));

    platform_log("[CONN] Connected");
}

static void disconnected(struct bt_conn *conn, uint8_t reason)
{
    (void)reason;
    k_work_cancel_delayable(&s_conn_param_work);

    unsigned int key = irq_lock();
    atomic_inc(&s_conn_gen);
    struct bt_conn *old_conn = g_conn;
    g_conn = NULL;
    g_connected = false;
    irq_unlock(key);
    if (old_conn) {
        bt_conn_unref(old_conn);
    }
    g_cccd_bind = g_cccd_cmd = g_cccd_param = false;

    yuitag_device_on_disconnected(g_dev);
    app_proceed();

    /* 断开后延迟 30ms 恢复常态可连接广播，避开 BT_RX 协议栈清理竞态 */
    k_work_reschedule(&s_adv_refresh_work, K_MSEC(30));
    platform_log("[CONN] Disconnected (reason 0x%02x)", reason);
}

BT_CONN_CB_DEFINE(conn_callbacks) = {
    .connected = connected,
    .disconnected = disconnected,
};

/* ------------------------------------------------------------
 * 延时连接参数更新
 * ------------------------------------------------------------ */
static void conn_param_work_handler(struct k_work *work)
{
    (void)work;
    if (g_dev) {
        yuitag_ble_try_conn_param_update(g_dev);
    }
}

void yuitag_ble_try_conn_param_update(YuiTagDevice *dev)
{
    if (!g_connected || g_conn_param_updated || !g_conn) {
        return;
    }
    if (!dev || !dev->isBound) {
        return;
    }
    if (platform_millis() - g_conn_start_ms < CONN_PARAM_DELAY_MS) {
        return;
    }
    if (app_is_ota_authorized()) {
        return;
    }

    /* 平衡功耗与响应的温和降速参数:
     * 1. 间隔 60ms ~ 90ms (48 ~ 72 * 1.25ms)，保证双向低延迟与高响应度
     * 2. 从机延迟 0 (禁止跳过事件，彻底杜绝超时与交互卡顿)
     * 3. 监控超时 4000ms (400 * 10ms)
     */
    struct bt_le_conn_param param = {
        .interval_min = CONN_PARAM_INTERVAL_MIN_UNITS,
        .interval_max = CONN_PARAM_INTERVAL_MAX_UNITS,
        .latency = CONN_PARAM_LATENCY,
        .timeout = CONN_PARAM_TIMEOUT_UNITS,
    };
    int err = bt_conn_le_param_update(g_conn, &param);
    if (err == 0) {
        g_conn_param_updated = true;
        platform_log("[CONN] Balanced param update requested: 60-90ms, lat=0, to=4s");
    } else {
        platform_log("[CONN] Param update failed: %d", err);
    }
}

void yuitag_ble_set_fast_conn_params(void)
{
    if (!g_connected || !g_conn) {
        return;
    }
    /* OTA 高速传输参数: 15ms~30ms, 延迟 0, 超时 4s */
    struct bt_le_conn_param param = {
        .interval_min = CONN_PARAM_FAST_INTERVAL_MIN_UNITS,
        .interval_max = CONN_PARAM_FAST_INTERVAL_MAX_UNITS,
        .latency = CONN_PARAM_LATENCY,
        .timeout = CONN_PARAM_TIMEOUT_UNITS,
    };
    int err = bt_conn_le_param_update(g_conn, &param);
    if (err == 0) {
        g_conn_param_updated = true;
        platform_log("[CONN] Fast param update requested for OTA: 15-30ms, lat=0");
    } else {
        platform_log("[CONN] Fast param update failed: %d", err);
    }
}

/* ------------------------------------------------------------
 * 模块初始化
 * ------------------------------------------------------------ */
void yuitag_ble_init(YuiTagDevice *dev)
{
    g_dev = dev;

    k_work_init_delayable(&s_conn_param_work, conn_param_work_handler);
    k_work_init_delayable(&s_adv_refresh_work, adv_refresh_work_handler);

    k_work_queue_init(&s_bind_crypto_wq);
    k_work_queue_start(&s_bind_crypto_wq, s_bind_crypto_stack,
                       K_THREAD_STACK_SIZEOF(s_bind_crypto_stack),
                       K_PRIO_PREEMPT(10), NULL);
    k_work_init(&s_bind_crypto_work, bind_crypto_work_handler);
}
