// ============================================================
// YuiTag Device State Machine and Protocol Logic (Unified)
// ============================================================

#include "yuitag_config.h"
#include "yuitag_device.h"
#include "yuitag_crypto.h"
#include "yuitag_buzzer_types.h"
#include "yuitag_platform_api.h"

#include "yuitag_findmy.h"

#include <string.h>
#include <stdio.h>

static void pwr_cycle_clear_callback(void *arg)
{
    YuiTagDevice *dev = (YuiTagDevice *)arg;
    if (dev) {
        dev->pendingPwrCycleClear = true;
    }
    platform_schedule_process();
}

void yuitag_device_init(YuiTagDevice *dev, const uint8_t mac[6])
{
    memset(dev, 0, sizeof(YuiTagDevice));

    yuitag_crypto_compute_uid(mac, dev->uid);
    yuitag_crypto_get_short_uid(dev->uid, dev->shortUid);
    yuitag_crypto_uid_to_hex_str(dev->uid, dev->serial, sizeof(dev->serial));

    yuitag_crypto_make_device_name(dev->shortUid, dev->deviceName, sizeof(dev->deviceName));

    platform_log("[INIT] Serial: %s", dev->serial);
    platform_log("[INIT] ShortUID: %02X %02X", dev->shortUid[0], dev->shortUid[1]);

    char savedName[DEVICE_NAME_MAX_LEN + 1];
    bool hasConfig = platform_storage_load_string(NVM3_KEY_DEV_NAME, savedName, sizeof(savedName));
    if (hasConfig) {
        strncpy(dev->deviceName, savedName, DEVICE_NAME_MAX_LEN);
        dev->deviceName[DEVICE_NAME_MAX_LEN] = '\0';
    }

    dev->isBound = platform_storage_load_bool(NVM3_KEY_IS_BOUND, false);
    {
        uint16_t defaultAdv = dev->isBound ? ADV_INTERVAL_NORMAL_MS : ADV_INTERVAL_UNBOUND_MS;
        dev->advInterval = platform_storage_load_u16(NVM3_KEY_ADV_INTERVAL, defaultAdv);
    }
    dev->findModeInterval = platform_storage_load_u16(NVM3_KEY_FIND_INTERVAL, ADV_INTERVAL_FIND_MS);

    // 广播间隔越界纠偏
    if (dev->advInterval < ADV_INTERVAL_MIN_MS || dev->advInterval > ADV_INTERVAL_MAX_MS) {
        platform_log("[INIT] Adv interval (%dms) out of bounds, healing to default", dev->advInterval);
        dev->advInterval = dev->isBound ? ADV_INTERVAL_NORMAL_MS : ADV_INTERVAL_UNBOUND_MS;
        platform_storage_save_u16(NVM3_KEY_ADV_INTERVAL, dev->advInterval);
    }
    // 寻物广播间隔越界纠偏
    if (dev->findModeInterval < ADV_INTERVAL_MIN_MS || dev->findModeInterval > ADV_INTERVAL_MAX_MS) {
        platform_log("[INIT] Find interval (%dms) out of bounds, healing to default", dev->findModeInterval);
        dev->findModeInterval = ADV_INTERVAL_FIND_MS;
        platform_storage_save_u16(NVM3_KEY_FIND_INTERVAL, dev->findModeInterval);
    }

    uint16_t rawPower = platform_storage_load_u16(NVM3_KEY_TX_POWER, 0x7FFF);
    if (rawPower == 0x7FFF) {
        dev->txPower = (int8_t)DEFAULT_BLE_TX_POWER;
    } else {
        dev->txPower = (int8_t)(uint8_t)rawPower;
    }
    if (dev->txPower < HW_TX_POWER_MIN || dev->txPower > HW_TX_POWER_MAX) {
        platform_log("[INIT] TxPower (%d dBm) out of bounds, healing to default", dev->txPower);
        dev->txPower = (int8_t)DEFAULT_BLE_TX_POWER;
        platform_storage_save_u16(NVM3_KEY_TX_POWER, (uint16_t)(uint8_t)dev->txPower);
    }

    uint16_t rawFmPower = platform_storage_load_u16(NVM3_KEY_FINDMY_TX_POWER, 0x7FFF);
    if (rawFmPower == 0x7FFF) {
        dev->findmyTxPower = (int8_t)DEFAULT_FINDMY_TX_POWER;
    } else {
        dev->findmyTxPower = (int8_t)(uint8_t)rawFmPower;
    }
    if (dev->findmyTxPower < HW_TX_POWER_MIN || dev->findmyTxPower > HW_TX_POWER_MAX) {
        platform_log("[INIT] FindMy TxPower (%d dBm) out of bounds, healing to default", dev->findmyTxPower);
        dev->findmyTxPower = (int8_t)DEFAULT_FINDMY_TX_POWER;
        platform_storage_save_u16(NVM3_KEY_FINDMY_TX_POWER, (uint16_t)(uint8_t)dev->findmyTxPower);
    }
    platform_findmy_adv_set_tx_power(dev->findmyTxPower);

    uint16_t rawFmInterval = platform_storage_load_u16(NVM3_KEY_FINDMY_ADV_INTERVAL, 0xFFFF);
    if (rawFmInterval == 0xFFFF || rawFmInterval < FINDMY_ADV_INTERVAL_MIN_MS || rawFmInterval > FINDMY_ADV_INTERVAL_MAX_MS) {
        if (rawFmInterval != 0xFFFF) {
            platform_log("[INIT] FindMy AdvInterval (%dms) out of bounds, healing to default", rawFmInterval);
        }
        dev->findmyAdvInterval = FINDMY_ADV_INTERVAL_DEFAULT_MS;
        platform_storage_save_u16(NVM3_KEY_FINDMY_ADV_INTERVAL, dev->findmyAdvInterval);
    } else {
        dev->findmyAdvInterval = rawFmInterval;
    }
    platform_findmy_adv_set_interval(dev->findmyAdvInterval);

#ifndef IS_SPARKS
    dev->findmyEnabled = dev->isBound
        ? platform_storage_load_bool(NVM3_KEY_FINDMY_ENABLED, true)
        : false;
#else
    uint16_t savedKeyCount = platform_storage_load_u16(NVM3_KEY_FINDMY_KEY_COUNT, 0);
    dev->findmyEnabled = dev->isBound
        ? platform_storage_load_bool(NVM3_KEY_FINDMY_ENABLED, (savedKeyCount >= FINDMY_MIN_KEYS))
        : false;
#endif

    if (dev->isBound) {
        uint8_t keyBuf[AES_KEY_LEN];
        size_t keyLen = platform_storage_load_bytes(NVM3_KEY_AES_KEY, keyBuf, sizeof(keyBuf));
        if (keyLen == AES_KEY_LEN) {
            yuitag_crypto_set_aes_key(keyBuf);
        } else {
            dev->isBound = false;
            dev->findmyEnabled = false;
            dev->advInterval = ADV_INTERVAL_UNBOUND_MS;
            yuitag_crypto_clear_aes_key();
            platform_storage_save_bool(NVM3_KEY_IS_BOUND, false);
            platform_storage_save_u16(NVM3_KEY_ADV_INTERVAL, dev->advInterval);
            platform_log("[INIT] AES key corrupt, reverting to UNBOUND");
        }
    }

    if (!hasConfig) {
        platform_log("[INIT] First boot: saving defaults to storage");
        platform_storage_save_string(NVM3_KEY_DEV_NAME, dev->deviceName);
        platform_storage_save_u16(NVM3_KEY_ADV_INTERVAL, dev->advInterval);
        platform_storage_save_u16(NVM3_KEY_FIND_INTERVAL, dev->findModeInterval);
        platform_storage_save_u16(NVM3_KEY_TX_POWER, (uint16_t)(uint8_t)dev->txPower);
        platform_storage_save_u16(NVM3_KEY_FINDMY_TX_POWER, (uint16_t)(uint8_t)dev->findmyTxPower);
        platform_storage_save_u16(NVM3_KEY_FINDMY_ADV_INTERVAL, dev->findmyAdvInterval);
        platform_storage_save_bool(NVM3_KEY_IS_BOUND, dev->isBound);
        platform_storage_save_bool(NVM3_KEY_FINDMY_ENABLED, dev->findmyEnabled);
    } else {
        platform_log("[INIT] Config loaded from storage (isBound=%d)", dev->isBound);
    }

    dev->batteryLevel       = platform_read_battery();
    dev->lastBatteryCheckMs = platform_millis();

    platform_log("[INIT] Name:         %s", dev->deviceName);
    platform_log("[INIT] Interval:     %dms", dev->advInterval);
    platform_log("[INIT] FindInterval: %dms", dev->findModeInterval);
    platform_log("[INIT] TxPower:      %d dBm", dev->txPower);
#ifndef IS_SPARKS
    platform_log("[INIT] FindMyTxPower:%d dBm", dev->findmyTxPower);
    platform_log("[INIT] FindMyInterval:%dms", dev->findmyAdvInterval);
#endif
    platform_log("[INIT] State:        %s", dev->isBound ? "BOUND" : "UNBOUND");
#ifndef IS_SPARKS
    platform_log("[INIT] FindMy:       %s", dev->findmyEnabled ? "enabled" : "disabled");
#endif
    platform_log("[INIT] Battery:      %d%%", dev->batteryLevel);
}

bool yuitag_device_power_cycle_check(YuiTagDevice *dev)
{
    uint32_t pwrCnt = 0;
    platform_storage_load_bytes(NVM3_KEY_PWR_CYCLE_CNT, (uint8_t *)&pwrCnt, sizeof(pwrCnt));
    pwrCnt++;
    platform_storage_save_bytes(NVM3_KEY_PWR_CYCLE_CNT, (uint8_t *)&pwrCnt, sizeof(pwrCnt));

    if (pwrCnt >= POWER_CYCLE_RESET_COUNT) {
        platform_log("[RESET] count=%d -> FACTORY RESET", pwrCnt);
        yuitag_device_clear_binding(dev);
        yuitag_beep_factory_reset();
        pwrCnt = 0;
        platform_storage_save_bytes(NVM3_KEY_PWR_CYCLE_CNT, (uint8_t *)&pwrCnt, sizeof(pwrCnt));
        dev->powerCycleStartMs = 0;
        return true;
    } else {
        platform_log("[RESET] count=%d/%d, %ds window",
                     pwrCnt, POWER_CYCLE_RESET_COUNT,
                     POWER_CYCLE_WINDOW_MS / 1000);
        dev->powerCycleStartMs = 1;
        platform_timer_oneshot_start(POWER_CYCLE_WINDOW_MS, pwr_cycle_clear_callback, dev);
        return false;
    }
}

bool yuitag_device_tick(YuiTagDevice *dev)
{
    uint32_t now = platform_millis();

    if (dev->pendingPwrCycleClear) {
        dev->pendingPwrCycleClear = false;
        uint32_t zero = 0;
        platform_storage_save_bytes(NVM3_KEY_PWR_CYCLE_CNT, (uint8_t *)&zero, sizeof(zero));
        dev->powerCycleStartMs = 0;
        platform_log("[RESET] Window expired, counter cleared");
    }

    if ((now - dev->lastBatteryCheckMs) >= BATTERY_CHECK_INTERVAL_MS) {
        if (dev->ringActive) {
            return false;
        }
        uint8_t oldBatt = dev->batteryLevel;
        dev->batteryLevel = platform_read_battery();
        dev->lastBatteryCheckMs = now;
        platform_log("[BATT] Periodic: %d%%", dev->batteryLevel);
        if (dev->isBound) {
            return (oldBatt != dev->batteryLevel);
        }
    }

    return false;
}

bool yuitag_device_check_heartbeat_timeout(YuiTagDevice *dev)
{
    if (!dev->connected) {
        return false;
    }
    uint32_t now = platform_millis();
    if ((now - dev->lastHeartbeatMs) >= HEARTBEAT_TIMEOUT_MS) {
        platform_log("[HEARTBEAT] Timeout (%ds)", HEARTBEAT_TIMEOUT_MS / 1000);
        return true;
    }
    return false;
}

static void reset_conn_nonce_state(YuiTagDevice *dev)
{
    if (!dev) {
        return;
    }
    memset(dev->connNonce, 0, sizeof(dev->connNonce));
    dev->lastRxSeq = 0;
    dev->nonceReady = false;
}

void yuitag_device_on_connected(YuiTagDevice *dev)
{
    dev->connected = true;
    dev->lastHeartbeatMs = platform_millis();
    reset_conn_nonce_state(dev);
    platform_log("[GATT] Connected");

#ifndef IS_SPARKS
    if (!dev->isBound) {
        if (!yuitag_crypto_ecdh_generate_keypair()) {
            platform_log("[GATT] ECDH keygen FAILED");
        }
    }
#endif
}

void yuitag_device_on_disconnected(YuiTagDevice *dev)
{
    dev->connected = false;
    reset_conn_nonce_state(dev);

    if (dev->ringActive) {
        dev->ringActive = false;
        buzzer_stop_melody();
        platform_log("[GATT] Disconnected: ring stopped");
    }

    if (dev->findModeActive) {
        dev->findModeActive = false;
        platform_log("[FIND] Disconnected: restored interval=%dms", dev->advInterval);
    }

#ifndef IS_SPARKS
    if (dev->otaAuthorized) {
        dev->otaAuthorized = false;
        platform_ota_deauthorize();
    }
#endif

    if (!dev->isBound) {
#ifndef IS_SPARKS
        if (yuitag_crypto_ecdh_ready()) {
            yuitag_crypto_ecdh_cleanup();
        }
#endif
        if (dev->waitingVerify || yuitag_crypto_has_aes_key()) {
            yuitag_crypto_clear_aes_key();
            dev->waitingVerify = false;
            platform_log("[BIND] Disconnected unverified -> cleared AES key");
        }
    }

    platform_log("[GATT] Disconnected");
}

// V2 帧认证与解密: [Seq(1B), Salt(3B), AES_CTR(IV=[Seq,Salt,ConnNonce(8B),0..0(4B)], [CmdID, Payload...]), HMAC_Tag(4B)]
static uint8_t decrypt_frame_v2(YuiTagDevice *dev,
                                const uint8_t *cipherData, size_t len,
                                uint8_t *plainOut, size_t maxPlainLen,
                                size_t *outPlainLen, uint8_t *outSeq)
{
    uint8_t reqSeq = (cipherData && len >= 1) ? cipherData[0] : 0x00;
    if (outPlainLen) *outPlainLen = 0;
    if (outSeq) *outSeq = reqSeq;

    if (!dev || !cipherData || !plainOut || len < (V2_HEADER_LEN + FRAME_PLAIN_MIN_LEN + V2_TAG_LEN)) {
        return STATUS_FAILED;
    }

    size_t plainLen = len - V2_HEADER_LEN - V2_TAG_LEN;
    if (plainLen > maxPlainLen) {
        return STATUS_FAILED;
    }

    if (!yuitag_crypto_has_aes_key()) {
        return STATUS_AES_DECRYPT_ERROR;
    }

    if (!dev->nonceReady) {
        platform_log("[VALIDATE] Rejected: nonce not ready");
        return STATUS_AUTH_ERROR;
    }

    if (reqSeq == 0 || reqSeq <= dev->lastRxSeq) {
        platform_log("[VALIDATE] Replay/seq rejected: req=%u last=%u", reqSeq, dev->lastRxSeq);
        return STATUS_AUTH_ERROR;
    }

    size_t authDataLen = V2_HEADER_LEN + plainLen;
    if (!yuitag_crypto_verify_hmac_tag4(dev->connNonce, V2_CONN_NONCE_LEN,
                                        cipherData, authDataLen, cipherData + authDataLen)) {
        return STATUS_AUTH_ERROR;
    }

    uint8_t iv[16] = { 0 };
    memcpy(iv, cipherData, V2_HEADER_LEN);
    memcpy(iv + V2_HEADER_LEN, dev->connNonce, V2_CONN_NONCE_LEN);
    if (!yuitag_crypto_aes_ctr_iv(iv, cipherData + V2_HEADER_LEN, plainLen, plainOut)) {
        return STATUS_AES_DECRYPT_ERROR;
    }

    dev->lastRxSeq = reqSeq;
    if (outPlainLen) *outPlainLen = plainLen;
    return STATUS_SUCCESS;
}

uint8_t yuitag_device_decrypt_validate(YuiTagDevice *dev,
                                       const uint8_t *cipherData, size_t len,
                                       uint8_t *outCmdId, uint8_t *outAction,
                                       uint8_t *outPlain)
{
    uint8_t plain[CMD_DECRYPT_BUF_MAX_LEN];
    size_t plainLen = 0;
    uint8_t reqSeq = 0;

    uint8_t status = decrypt_frame_v2(dev, cipherData, len, plain, sizeof(plain), &plainLen, &reqSeq);
    if (status != STATUS_SUCCESS) {
        memset(plain, 0, sizeof(plain));
        return status;
    }
    if (plainLen < FRAME_PLAIN_MIN_LEN) {
        platform_log("[VALIDATE] Too short: %d bytes", plainLen);
        memset(plain, 0, sizeof(plain));
        return STATUS_FAILED;
    }

    if (dev) {
        dev->lastHeartbeatMs = platform_millis();
    }

    if (outCmdId)  *outCmdId  = plain[0];
    if (outAction) *outAction = plain[1];
    if (outPlain)  memcpy(outPlain, plain, plainLen);

    memset(plain, 0, sizeof(plain));
    return STATUS_SUCCESS;
}

static const buzzer_note_t s_ring_melody[] = {
    BUZZER_NOTE_BEEP(250),
    BUZZER_NOTE_REST(80),
    BUZZER_NOTE_BEEP(100),
    BUZZER_NOTE_REST(80),
    BUZZER_NOTE_BEEP(100),
    BUZZER_NOTE_REST(80),
    BUZZER_NOTE_BEEP(400),
    BUZZER_NOTE_REST(200),
};
#define RING_MELODY_LEN (sizeof(s_ring_melody) / sizeof(s_ring_melody[0]))

uint8_t yuitag_device_dispatch_cmd(YuiTagDevice *dev, uint8_t cmdId, uint8_t action)
{
    if (!dev->isBound && cmdId != CMD_BIND_VERIFY) {
        platform_log("[CMD] Rejected: device unbound");
        return STATUS_FAILED;
    }

    switch (cmdId) {
    case CMD_BIND_VERIFY:
        return STATUS_FAILED;

    case CMD_RING:
        if (action == ACTION_ON) {
            dev->ringActive = true;
            buzzer_play_melody(s_ring_melody, RING_MELODY_LEN, true, NULL);
            platform_log("[RING] ON");
            return STATUS_SUCCESS;
        } else if (action == ACTION_OFF) {
            dev->ringActive = false;
            buzzer_stop_melody();
            platform_log("[RING] OFF");
            return STATUS_SUCCESS;
        }
        return STATUS_FAILED;

    case CMD_UNBIND:
        if (action == ACTION_CONFIRM) {
            platform_log("[UNBIND] Confirmed");
            dev->pendingUnbindClear = true;
            return STATUS_SUCCESS;
        }
        return STATUS_FAILED;

    case CMD_HEARTBEAT:
        if (action == ACTION_CONFIRM) {
            dev->lastHeartbeatMs = platform_millis();
            return STATUS_NO_REPLY;
        }
        return STATUS_FAILED;

    case CMD_BATTERY:
        if (action == ACTION_ON) {
            dev->batteryLevel = platform_read_battery();
            dev->lastBatteryCheckMs = platform_millis();
            platform_log("[BATT] Triggered: %d%%", dev->batteryLevel);
            dev->pendingAdvRefresh = true;
            return STATUS_SUCCESS;
        }
        return STATUS_FAILED;

    case CMD_FIND_MODE:
        if (action == ACTION_ON) {
            if (!dev->findModeActive) {
                dev->findModeActive = true;
                dev->pendingAdvRefresh = true;
            }
            platform_log("[FIND] ON: interval=%dms (normal=%dms)", dev->findModeInterval, dev->advInterval);
            return STATUS_SUCCESS;
        } else if (action == ACTION_OFF) {
            if (dev->findModeActive) {
                dev->findModeActive = false;
                dev->pendingAdvRefresh = true;
                platform_log("[FIND] OFF: restored interval=%dms", dev->advInterval);
            }
            return STATUS_SUCCESS;
        }
        return STATUS_FAILED;

#ifndef IS_SPARKS
    case CMD_OTA_AUTHORIZE:
        if (action == ACTION_CONFIRM) {
            dev->otaAuthorized = true;
            platform_ota_authorize();
            return STATUS_SUCCESS;
        }
        return STATUS_FAILED;

    case CMD_FINDMY_STATUS:
        return STATUS_SUCCESS;
#endif

    default:
        platform_log("[CMD] Unknown: 0x%02X", cmdId);
        return STATUS_UNKNOWN_CMD;
    }
}

#ifdef IS_SPARKS
bool yuitag_device_bind_generate_key(YuiTagDevice *dev, uint8_t *aesKeyOut)
{
    if (dev->isBound) {
        platform_log("[BIND] Already bound, ignore");
        return false;
    }

    yuitag_crypto_generate_aes_key(aesKeyOut);
    dev->waitingVerify = true;
    platform_log("[BIND] Key generated, waiting for APP verify (cmd 0x56)");
    return true;
}
#else
bool yuitag_device_bind_process_peer_key(YuiTagDevice *dev,
                                         const uint8_t *peerPubKey, size_t peerKeyLen,
                                         uint8_t *tagPubKeyOut, size_t *pubKeyLenOut)
{
    if (dev->isBound) {
        platform_log("[BIND] Already bound, ignore");
        return false;
    }

    if (peerKeyLen != ECDH_PUBKEY_LEN || peerPubKey[0] != 0x04) {
        platform_log("[BIND] Invalid pubkey format (len=%d, fmt=0x%02X)",
                     peerKeyLen, peerPubKey[0]);
        return false;
    }

    platform_log("[BIND] Received APP pubkey (%d bytes)", peerKeyLen);

    uint8_t aesKey[AES_KEY_LEN];
    if (!yuitag_crypto_ecdh_compute_shared(peerPubKey, peerKeyLen, aesKey)) {
        platform_log("[BIND] ECDH compute failed");
        memset(aesKey, 0, sizeof(aesKey));
        return false;
    }
    yuitag_crypto_set_aes_key(aesKey);
    memset(aesKey, 0, sizeof(aesKey));

    if (!yuitag_crypto_ecdh_export_pubkey(tagPubKeyOut, pubKeyLenOut)) {
        platform_log("[BIND] Export Tag pubkey failed");
        return false;
    }

    dev->waitingVerify = true;
    platform_log("[BIND] Waiting for APP verify (cmd 0x56)");
    return true;
}
#endif

bool yuitag_device_bind_verify(YuiTagDevice *dev, const uint8_t *cipherData, size_t len, uint8_t *outStatus)
{
    if (outStatus) *outStatus = STATUS_FAILED;
    if (!dev || !dev->waitingVerify || dev->isBound) {
        return false;
    }

    platform_log("[VERIFY] Received verify data (%d bytes)", len);

    if (!cipherData || len != (V2_HEADER_LEN + 2 + V2_TAG_LEN)) {
        platform_log("[VERIFY] Invalid length: %d", len);
        dev->waitingVerify = false;
        reset_conn_nonce_state(dev);
#ifndef IS_SPARKS
        yuitag_crypto_ecdh_cleanup();
#endif
        yuitag_crypto_clear_aes_key();
        return false;
    }

    uint8_t plain[4];
    size_t plainLen = 0;
    uint8_t reqSeq = 0;
    uint8_t status = decrypt_frame_v2(dev, cipherData, len, plain, sizeof(plain), &plainLen, &reqSeq);

    if (status == STATUS_SUCCESS && plainLen == 2 && plain[0] == CMD_BIND_VERIFY && plain[1] == ACTION_CONFIRM) {
        dev->isBound = true;
        dev->waitingVerify = false;
        dev->lastHeartbeatMs = platform_millis();

        dev->advInterval = ADV_INTERVAL_NORMAL_MS;
        dev->pendingBindSave = true;

#ifndef IS_SPARKS
        yuitag_crypto_ecdh_cleanup();
#endif

        platform_log("[BIND] Verify OK -> BOUND");
        memset(plain, 0, sizeof(plain));
        if (outStatus) *outStatus = STATUS_SUCCESS;
        return true;
    }

    platform_log("[BIND] Verify failed: status=0x%02X", status);
    if (outStatus) *outStatus = (status != STATUS_SUCCESS) ? status : STATUS_FAILED;
    memset(plain, 0, sizeof(plain));
    dev->waitingVerify = false;
    reset_conn_nonce_state(dev);
#ifndef IS_SPARKS
    yuitag_crypto_ecdh_cleanup();
#endif
    yuitag_crypto_clear_aes_key();
    return false;
}

void yuitag_device_clear_binding(YuiTagDevice *dev)
{
    dev->isBound = false;
    dev->waitingVerify = false;
    reset_conn_nonce_state(dev);

    yuitag_crypto_clear_aes_key();
#ifndef IS_SPARKS
    yuitag_crypto_ecdh_cleanup();
#endif

    platform_storage_clear_all();

    yuitag_findmy_clear_seed();

    if (dev->shortUid[0] == 0 && dev->shortUid[1] == 0) {
        uint8_t mac[6];
        platform_get_mac(mac);
        yuitag_crypto_compute_uid(mac, dev->uid);
        yuitag_crypto_get_short_uid(dev->uid, dev->shortUid);
    }
    yuitag_crypto_make_device_name(dev->shortUid, dev->deviceName, sizeof(dev->deviceName));
    dev->advInterval = ADV_INTERVAL_UNBOUND_MS;
    dev->findModeInterval = ADV_INTERVAL_FIND_MS;
    dev->findmyEnabled = false;
    dev->pendingFindmyChange = true;
    dev->pendingFindmyTxPower = false;
    dev->pendingFindmyInterval = false;

    platform_storage_save_string(NVM3_KEY_DEV_NAME, dev->deviceName);
    platform_storage_save_u16(NVM3_KEY_ADV_INTERVAL, dev->advInterval);
    platform_storage_save_u16(NVM3_KEY_FIND_INTERVAL, dev->findModeInterval);
    dev->txPower = (int8_t)DEFAULT_BLE_TX_POWER;
    platform_storage_save_u16(NVM3_KEY_TX_POWER, (uint16_t)(uint8_t)dev->txPower);
    dev->findmyTxPower = (int8_t)DEFAULT_FINDMY_TX_POWER;
    platform_storage_save_u16(NVM3_KEY_FINDMY_TX_POWER, (uint16_t)(uint8_t)dev->findmyTxPower);
    platform_findmy_adv_set_tx_power(dev->findmyTxPower);
    dev->findmyAdvInterval = FINDMY_ADV_INTERVAL_DEFAULT_MS;
    platform_storage_save_u16(NVM3_KEY_FINDMY_ADV_INTERVAL, dev->findmyAdvInterval);
    platform_findmy_adv_set_interval(dev->findmyAdvInterval);
    platform_storage_save_bool(NVM3_KEY_IS_BOUND, false);
    platform_storage_save_bool(NVM3_KEY_FINDMY_ENABLED, false);

#ifndef IS_SPARKS
    dev->otaAuthorized = false;
    platform_ota_deauthorize();
#endif

    platform_log("[BIND] Cleared -> UNBOUND (factory reset)");
}

void yuitag_device_abort_bind(YuiTagDevice *dev)
{
    dev->isBound = false;
    dev->waitingVerify = false;
    reset_conn_nonce_state(dev);

    yuitag_crypto_clear_aes_key();
#ifndef IS_SPARKS
    dev->otaAuthorized = false;
    yuitag_crypto_ecdh_cleanup();
    platform_ota_deauthorize();
#endif

    platform_log("[BIND] Aborted (no storage erase)");
}

void yuitag_device_persist_bind(YuiTagDevice *dev)
{
    uint8_t aesKey[AES_KEY_LEN];
    if (yuitag_crypto_get_aes_key(aesKey)) {
        platform_storage_save_bytes(NVM3_KEY_AES_KEY, aesKey, AES_KEY_LEN);
        memset(aesKey, 0, sizeof(aesKey));
    }
    platform_storage_save_u16(NVM3_KEY_ADV_INTERVAL, dev->advInterval);
    platform_storage_save_bool(NVM3_KEY_IS_BOUND, true);
    platform_log("[PERSIST] Bind data saved to storage");
}

void yuitag_device_persist_params(YuiTagDevice *dev)
{
    platform_storage_save_string(NVM3_KEY_DEV_NAME, dev->deviceName);
    uint16_t normalInterval = dev->advInterval;
    if (normalInterval < ADV_INTERVAL_MIN_MS || normalInterval > ADV_INTERVAL_MAX_MS) {
        normalInterval = dev->isBound ? ADV_INTERVAL_NORMAL_MS : ADV_INTERVAL_UNBOUND_MS;
    }
    platform_storage_save_u16(NVM3_KEY_ADV_INTERVAL, normalInterval);
    platform_storage_save_u16(NVM3_KEY_FIND_INTERVAL, dev->findModeInterval);
    platform_storage_save_u16(NVM3_KEY_TX_POWER, (uint16_t)(uint8_t)dev->txPower);
    platform_storage_save_u16(NVM3_KEY_FINDMY_TX_POWER, (uint16_t)(uint8_t)dev->findmyTxPower);
    platform_storage_save_u16(NVM3_KEY_FINDMY_ADV_INTERVAL, dev->findmyAdvInterval);
    platform_storage_save_bool(NVM3_KEY_FINDMY_ENABLED, dev->findmyEnabled);
    yuitag_findmy_persist_period();
    platform_log("[PERSIST] Device params saved to storage (normalAdv=%dms txPower=%d)", normalInterval, dev->txPower);
}

size_t yuitag_device_param_read(YuiTagDevice *dev, uint8_t *buf, size_t maxLen)
{
    size_t nameLen = strlen(dev->deviceName);
    if (nameLen > DEVICE_NAME_MAX_LEN) {
        nameLen = DEVICE_NAME_MAX_LEN;
    }

    size_t total = 1 + nameLen + 10 + 2;
    if (total > maxLen) {
        return 0;
    }

    buf[0] = (uint8_t)nameLen;
    memcpy(buf + 1, dev->deviceName, nameLen);
    buf[1 + nameLen] = dev->advInterval & 0xFF;
    buf[2 + nameLen] = (dev->advInterval >> 8) & 0xFF;
    buf[3 + nameLen] = dev->findModeInterval & 0xFF;
    buf[4 + nameLen] = (dev->findModeInterval >> 8) & 0xFF;

    buf[5 + nameLen] = dev->findmyEnabled ? 1 : 0;
    buf[6 + nameLen] = yuitag_findmy_period_seconds_to_index(yuitag_findmy_get_period());

    buf[7 + nameLen] = (uint8_t)dev->txPower;
    buf[8 + nameLen] = (uint8_t)(int8_t)HW_TX_POWER_MIN;
    buf[9 + nameLen] = (uint8_t)(int8_t)HW_TX_POWER_MAX;
    buf[10 + nameLen] = (uint8_t)dev->findmyTxPower;
    buf[11 + nameLen] = (uint8_t)(dev->findmyAdvInterval & 0xFF);
    buf[12 + nameLen] = (uint8_t)((dev->findmyAdvInterval >> 8) & 0xFF);

    platform_log("[PARAM] Read: name=%s adv=%dms find=%dms findmy=%d period=%d txPower=%d findmyTxPower=%d fmAdvInt=%dms",
                 dev->deviceName, dev->advInterval, dev->findModeInterval,
                 dev->findmyEnabled, buf[6 + nameLen], dev->txPower, dev->findmyTxPower, dev->findmyAdvInterval);
    return total;
}

static uint8_t validate_single_param(const YuiTagDevice *dev, uint8_t cmdId, const uint8_t *val, size_t valLen)
{
    (void)dev;
    if (!val && valLen > 0) {
        return STATUS_FAILED;
    }

    switch (cmdId) {
    case CMD_NAME_WRITE:
        if (valLen == 0 || valLen > DEVICE_NAME_MAX_LEN || memchr(val, '\0', valLen) != NULL) {
            return STATUS_FAILED;
        }
        return STATUS_SUCCESS;

    case CMD_INTERVAL_CONFIG:
    case CMD_FIND_INTERVAL_CONFIG: {
        if (valLen < 2) {
            return STATUS_FAILED;
        }
        uint16_t newInterval = (uint16_t)val[0] | ((uint16_t)val[1] << 8);
        return (newInterval >= ADV_INTERVAL_MIN_MS && newInterval <= ADV_INTERVAL_MAX_MS)
               ? STATUS_SUCCESS : STATUS_FAILED;
    }

    case CMD_TX_POWER_CONFIG: {
        if (valLen < 1) {
            return STATUS_FAILED;
        }
        int8_t newPower = (int8_t)val[0];
        if (newPower < HW_TX_POWER_MIN || newPower > HW_TX_POWER_MAX) {
            platform_log("[PARAM] TX power rejected (%d dBm out of [%d, %d])",
                         newPower, HW_TX_POWER_MIN, HW_TX_POWER_MAX);
            return STATUS_FAILED;
        }
        return STATUS_SUCCESS;
    }

    case CMD_FINDMY_ENABLE: {
        if (valLen < 1) {
            return STATUS_FAILED;
        }
        uint8_t action = val[0];
        if (action == ACTION_ON) {
#ifndef IS_SPARKS
            if (!yuitag_findmy_is_time_synced()) {
                platform_log("[PARAM] FindMy enable rejected: time not synced");
                return STATUS_FAILED;
            }
#else
            uint16_t count = platform_storage_load_u16(NVM3_KEY_FINDMY_KEY_COUNT, 0);
            if (count < FINDMY_MIN_KEYS) {
                platform_log("[PARAM] FindMy enable rejected: no keys configured (%d)", count);
                return STATUS_FAILED;
            }
#endif
            return STATUS_SUCCESS;
        }
        return (action == ACTION_OFF) ? STATUS_SUCCESS : STATUS_FAILED;
    }

    case CMD_FINDMY_PERIOD_CONFIG:
        return (valLen == 1 && val[0] <= 3) ? STATUS_SUCCESS : STATUS_FAILED;

    case CMD_FINDMY_TX_POWER_CONFIG: {
        if (valLen < 1) {
            return STATUS_FAILED;
        }
        int8_t newPower = (int8_t)val[0];
        if (newPower < HW_TX_POWER_MIN || newPower > HW_TX_POWER_MAX) {
            platform_log("[PARAM] FindMy TX power rejected (%d dBm out of [%d, %d])",
                         newPower, HW_TX_POWER_MIN, HW_TX_POWER_MAX);
            return STATUS_FAILED;
        }
        return STATUS_SUCCESS;
    }

    case CMD_FINDMY_INTERVAL_CONFIG: {
        if (valLen < 2) {
            return STATUS_FAILED;
        }
        uint16_t newInterval = (uint16_t)val[0] | ((uint16_t)val[1] << 8);
        if (newInterval < FINDMY_ADV_INTERVAL_MIN_MS || newInterval > FINDMY_ADV_INTERVAL_MAX_MS) {
            platform_log("[PARAM] FindMy adv interval rejected (%dms out of [%d, %d])",
                         newInterval, FINDMY_ADV_INTERVAL_MIN_MS, FINDMY_ADV_INTERVAL_MAX_MS);
            return STATUS_FAILED;
        }
        return STATUS_SUCCESS;
    }

    default:
        return STATUS_UNKNOWN_CMD;
    }
}

static uint8_t apply_single_param(YuiTagDevice *dev, uint8_t cmdId, const uint8_t *val, size_t valLen)
{
    uint8_t status = validate_single_param(dev, cmdId, val, valLen);
    if (status != STATUS_SUCCESS) {
        return status;
    }

    switch (cmdId) {
    case CMD_NAME_WRITE: {
        memcpy(dev->deviceName, val, valLen);
        dev->deviceName[valLen] = '\0';
        dev->pendingParamSave = true;
        platform_ble_set_device_name(dev->deviceName);
        dev->pendingAdvRefresh = true;
        platform_log("[PARAM] Name: %s", dev->deviceName);
        return STATUS_SUCCESS;
    }
    case CMD_INTERVAL_CONFIG: {
        uint16_t newInterval = (uint16_t)val[0] | ((uint16_t)val[1] << 8);
        dev->advInterval = newInterval;
        dev->pendingParamSave = true;
        if (!dev->findModeActive) {
            dev->pendingAdvRefresh = true;
        }
        platform_log("[PARAM] Adv interval: %dms", dev->advInterval);
        return STATUS_SUCCESS;
    }
    case CMD_FIND_INTERVAL_CONFIG: {
        uint16_t newInterval = (uint16_t)val[0] | ((uint16_t)val[1] << 8);
        dev->findModeInterval = newInterval;
        dev->pendingParamSave = true;
        if (dev->findModeActive) {
            dev->pendingAdvRefresh = true;
        }
        platform_log("[PARAM] Find interval: %dms", dev->findModeInterval);
        return STATUS_SUCCESS;
    }
    case CMD_TX_POWER_CONFIG: {
        dev->txPower = (int8_t)val[0];
        dev->pendingParamSave = true;
        dev->pendingAdvRefresh = true;
        platform_log("[PARAM] TX power: %d dBm", dev->txPower);
        return STATUS_SUCCESS;
    }
    case CMD_FINDMY_ENABLE: {
        uint8_t action = val[0];
        dev->findmyEnabled = (action == ACTION_ON);
        dev->pendingFindmyChange = true;
        dev->pendingParamSave = true;
        platform_log("[PARAM] FindMy: %s", dev->findmyEnabled ? "enable" : "disable");
        return STATUS_SUCCESS;
    }
    case CMD_FINDMY_PERIOD_CONFIG: {
        uint8_t fakeFrame[2] = { CMD_FINDMY_PERIOD_CONFIG, val[0] };
        if (yuitag_device_findmy_period_config(fakeFrame, sizeof(fakeFrame))) {
            dev->pendingParamSave = true;
            dev->pendingFindmyChange = true;
            return STATUS_SUCCESS;
        }
        return STATUS_FAILED;
    }
    case CMD_FINDMY_TX_POWER_CONFIG: {
        dev->findmyTxPower = (int8_t)val[0];
        dev->pendingParamSave = true;
        dev->pendingFindmyTxPower = true;
        platform_log("[PARAM] FindMy TX power: %d dBm", dev->findmyTxPower);
        return STATUS_SUCCESS;
    }
    case CMD_FINDMY_INTERVAL_CONFIG: {
        dev->findmyAdvInterval = (uint16_t)val[0] | ((uint16_t)val[1] << 8);
        dev->pendingParamSave = true;
        dev->pendingFindmyInterval = true;
        platform_log("[PARAM] FindMy adv interval: %dms", dev->findmyAdvInterval);
        return STATUS_SUCCESS;
    }
    default:
        return STATUS_UNKNOWN_CMD;
    }
}

static uint8_t param_write_internal(YuiTagDevice *dev, const uint8_t *cipherData, size_t len, uint8_t *outSeq)
{
    if (outSeq) *outSeq = 0x00;

    if (!dev->isBound) {
        platform_log("[PARAM] Rejected: unbound");
        return STATUS_FAILED;
    }

    // 静态缓冲区：避免在 BT_RX 栈上分配大数组
    static uint8_t decBuf[PARAM_DECRYPT_BUF_MAX_LEN];
    size_t plainLen = 0;
    uint8_t reqSeq = 0;
    uint8_t decStatus = decrypt_frame_v2(dev, cipherData, len, decBuf, sizeof(decBuf), &plainLen, &reqSeq);
    if (outSeq) *outSeq = reqSeq;

    uint8_t status = STATUS_FAILED;
    if (decStatus != STATUS_SUCCESS) {
        status = decStatus;
        goto cleanup;
    }
    if (plainLen < FRAME_PLAIN_MIN_LEN) {
        goto cleanup;
    }

    dev->lastHeartbeatMs = platform_millis();

    uint8_t cmdId = decBuf[0];

    if (cmdId == CMD_FINDMY_KEYS_SYNC) {
        status = yuitag_device_handle_keys_sync(dev, decBuf, plainLen);
    } else if (cmdId == CMD_PARAM_BATCH_WRITE) {
        // 批量参数写: [0x70, SubOp, Len, Val...]
        size_t offset = 1;
        size_t endOffset = plainLen;
        size_t itemCount = 0;
        uint8_t preStatus = STATUS_SUCCESS;

        // 第一遍：全量校验 TLV 与子参数，保证原子性
        while (offset + 2 <= endOffset) {
            uint8_t subOp = decBuf[offset];
            uint8_t itemLen = decBuf[offset + 1];
            offset += 2;
            if (offset + itemLen > endOffset) {
                preStatus = STATUS_FAILED;
                break;
            }
            uint8_t itemValid = validate_single_param(dev, subOp, &decBuf[offset], itemLen);
            if (itemValid != STATUS_SUCCESS) {
                preStatus = itemValid;
                break;
            }
            offset += itemLen;
            itemCount++;
        }

        if (preStatus != STATUS_SUCCESS || itemCount == 0 || offset != endOffset) {
            status = (preStatus != STATUS_SUCCESS) ? preStatus : STATUS_FAILED;
        } else {
            // 第二遍：依次应用参数
            offset = 1;
            status = STATUS_SUCCESS;
            while (offset + 2 <= endOffset) {
                uint8_t subOp = decBuf[offset];
                uint8_t itemLen = decBuf[offset + 1];
                offset += 2;
                uint8_t itemStatus = apply_single_param(dev, subOp, &decBuf[offset], itemLen);
                if (itemStatus != STATUS_SUCCESS) {
                    status = itemStatus;
                    break;
                }
                offset += itemLen;
            }
        }
        platform_log("[PARAM] Batch write (%d items) -> status=0x%02X", itemCount, status);
    } else {
        status = apply_single_param(dev, cmdId, decBuf + 1, plainLen - 1);
    }

    platform_log("[PARAM] cmdId=0x%02X -> status=0x%02X", cmdId, status);

cleanup:
    memset(decBuf, 0, sizeof(decBuf));
    return status;
}

uint8_t yuitag_device_param_write(YuiTagDevice *dev, const uint8_t *cipherData, size_t len)
{
    uint8_t reqSeq = 0;
    return param_write_internal(dev, cipherData, len, &reqSeq);
}

static uint64_t s_keys_rx_mask = 0;
static uint8_t  s_keys_expected_total = 0;
static uint32_t s_keys_session_last_rx_ms = 0;

bool yuitag_device_is_keys_sync_active(void)
{
    if (s_keys_expected_total > 0) {
        if ((platform_millis() - s_keys_session_last_rx_ms) > 10000UL) {
            s_keys_expected_total = 0;
            s_keys_rx_mask = 0;
            return false;
        }
        return true;
    }
    return false;
}

uint8_t yuitag_device_handle_keys_sync(YuiTagDevice *dev, const uint8_t *decBuf, size_t len)
{
    if (!dev || !decBuf || len < 2) {
        return STATUS_FAILED;
    }

    uint8_t subOp = decBuf[1];

    switch (subOp) {
    case SUB_OP_KEYS_START: {
        if (len < 4) {
            return STATUS_FAILED;
        }
        uint8_t total = decBuf[2];
        if (total < FINDMY_MIN_KEYS || total > FINDMY_MAX_KEYS) {
            platform_log("[KEYS_SYNC] START rejected: total=%d out of [%d, %d]",
                         total, FINDMY_MIN_KEYS, FINDMY_MAX_KEYS);
            return STATUS_FAILED;
        }

        s_keys_expected_total = total;
        s_keys_rx_mask = 0;
        s_keys_session_last_rx_ms = platform_millis();

        platform_log("[KEYS_SYNC] START session: expecting %d keys", total);
        return STATUS_SUCCESS;
    }

    case SUB_OP_KEYS_DATA: {
        if (s_keys_expected_total < FINDMY_MIN_KEYS) {
            platform_log("[KEYS_SYNC] DATA rejected: no session");
            return STATUS_FAILED;
        }
        if ((platform_millis() - s_keys_session_last_rx_ms) > 10000UL) {
            platform_log("[KEYS_SYNC] DATA rejected: sliding timeout");
            s_keys_expected_total = 0;
            s_keys_rx_mask = 0;
            return STATUS_FAILED;
        }

        if (len < (4 + FINDMY_KEY_LEN)) {
            platform_log("[KEYS_SYNC] DATA rejected: len=%d", len);
            return STATUS_FAILED;
        }

        // 批量公钥: [0x66, 0x02, startIndex, keyCount, keys(N*28B)]
        uint8_t startIndex = decBuf[2];
        uint8_t keyCount = decBuf[3];
        size_t keyDataOffset = 4;
        if (keyCount == 0 || len != (4 + (size_t)keyCount * FINDMY_KEY_LEN)) {
            platform_log("[KEYS_SYNC] DATA rejected: invalid batch len=%d count=%d", len, keyCount);
            return STATUS_FAILED;
        }

        if ((uint16_t)startIndex + keyCount > s_keys_expected_total) {
            platform_log("[KEYS_SYNC] DATA rejected: range [%d..%d) >= %d",
                         startIndex, startIndex + keyCount, s_keys_expected_total);
            return STATUS_FAILED;
        }

        s_keys_session_last_rx_ms = platform_millis();
        for (uint8_t k = 0; k < keyCount; k++) {
            uint8_t idx = startIndex + k;
            platform_storage_save_bytes(NVM3_KEY_FINDMY_KEY_BASE + idx,
                                        &decBuf[keyDataOffset + (size_t)k * FINDMY_KEY_LEN],
                                        FINDMY_KEY_LEN);
            s_keys_rx_mask |= ((uint64_t)1 << idx);
        }
        platform_log("[KEYS_SYNC] DATA: slots [%d..%d)/%d saved",
                     startIndex, startIndex + keyCount, s_keys_expected_total);
        return STATUS_SUCCESS;
    }

    case SUB_OP_KEYS_FINISH: {
        if (len < 4) {
            return STATUS_FAILED;
        }
        uint8_t total = decBuf[2];
        if (total != s_keys_expected_total || s_keys_expected_total < FINDMY_MIN_KEYS) {
            platform_log("[KEYS_SYNC] FINISH rejected: total %d != expected %d",
                         total, s_keys_expected_total);
            return STATUS_FAILED;
        }

        uint64_t expectedMask = (total == 64) ? 0xFFFFFFFFFFFFFFFFULL : (((uint64_t)1 << total) - 1);
        if (s_keys_rx_mask != expectedMask) {
            platform_log("[KEYS_SYNC] FINISH rejected: missing packets (mask=0x%llX)",
                         (unsigned long long)s_keys_rx_mask);
            return STATUS_FAILED;
        }

        uint16_t oldCount = platform_storage_load_u16(NVM3_KEY_FINDMY_KEY_COUNT, 0);
        for (uint16_t i = total; i < oldCount && i <= FINDMY_MAX_KEYS; i++) {
            platform_storage_remove(NVM3_KEY_FINDMY_KEY_BASE + i);
        }

        platform_storage_save_u16(NVM3_KEY_FINDMY_KEY_COUNT, (uint16_t)total);
        platform_storage_save_u16(NVM3_KEY_FINDMY_CURRENT_IDX, 0);

        dev->findmyEnabled = true;
        dev->pendingFindmyChange = true;
        dev->pendingParamSave = true;
        dev->pendingAdvRefresh = true;

#ifdef IS_SPARKS
        yuitag_findmy_reload_keys();
#endif

        platform_log("[KEYS_SYNC] FINISH OK: %d keys verified", total);
        s_keys_expected_total = 0;
        s_keys_rx_mask = 0;
        return STATUS_SUCCESS;
    }

    default:
        platform_log("[KEYS_SYNC] Unknown subOp: 0x%02X", subOp);
        return STATUS_FAILED;
    }
}

bool yuitag_device_findmy_period_config(const uint8_t *decryptedPayload, size_t len)
{
    if (len < 2) return false;
    uint8_t index = decryptedPayload[1];
    uint32_t seconds = yuitag_findmy_period_index_to_seconds(index);
    yuitag_findmy_set_period(seconds);
    platform_log("[PARAM] FindMy period: index=%d -> %lus", index, seconds);
    return true;
}

#ifndef IS_SPARKS
uint8_t yuitag_device_findmy_handle_time_sync(const uint8_t *plain, size_t len)
{
    if (len != 5) {
        return STATUS_FAILED;
    }

    uint32_t timestamp = (uint32_t)plain[1]
                       | ((uint32_t)plain[2] << 8)
                       | ((uint32_t)plain[3] << 16)
                       | ((uint32_t)plain[4] << 24);

    bool ok = yuitag_findmy_time_sync(timestamp);
    platform_log("[FINDMY] TIME_SYNC: unix=%lu ok=%d", timestamp, ok);
    return ok ? STATUS_SUCCESS : STATUS_FAILED;
}
#endif

void yuitag_device_process_events(YuiTagDevice *dev)
{
    if (!dev) {
        return;
    }

    if (yuitag_device_check_heartbeat_timeout(dev)) {
        platform_ble_disconnect();
    }

    platform_ble_try_conn_param_update(dev);

    if (yuitag_device_tick(dev)) {
        platform_ble_update_advertising(dev, true);
        if (dev->findmyEnabled) {
            yuitag_findmy_update_battery(dev->batteryLevel);
        }
    }

#ifndef IS_SPARKS
    if (dev->isBound && dev->findmyEnabled && !yuitag_findmy_is_enabled() && yuitag_findmy_is_time_synced()) {
        if (yuitag_findmy_enable()) {
            yuitag_findmy_update_battery(dev->batteryLevel);
            platform_log("[FINDMY] Auto-started after time sync");
        }
    }
#endif

    if (dev->findmyEnabled) {
        yuitag_findmy_tick();
    }
#ifndef IS_SPARKS
    if (yuitag_findmy_is_time_synced()) {
        yuitag_findmy_persist_time();
    }
#endif
    yuitag_findmy_persist_period();

    if (dev->pendingAdvRefresh) {
        dev->pendingAdvRefresh = false;
        platform_ble_update_advertising(dev, true);
    }

    if (platform_ble_adv_failed()) {
        platform_ble_update_advertising(dev, true);
    }

    if (dev->pendingUnbindClear) {
        dev->pendingUnbindClear = false;
        platform_log("[UNBIND] Async clear binding");
        yuitag_device_clear_binding(dev);
        platform_ble_update_advertising(dev, true);
        platform_ble_update_dis_values(dev);
        platform_ble_update_param_value(dev);
    }

    if (dev->pendingBindSave) {
        dev->pendingBindSave = false;
        yuitag_device_persist_bind(dev);
    }

    if (dev->pendingBindAbort) {
        dev->pendingBindAbort = false;
        yuitag_device_abort_bind(dev);
    }

    if (dev->pendingFindmyChange && !dev->findmyEnabled) {
        dev->pendingFindmyChange = false;
        dev->pendingParamSave = true;
        yuitag_findmy_disable();
        platform_ble_update_advertising(dev, true);
        platform_ble_update_param_value(dev);
    }
    if (dev->pendingFindmyTxPower) {
        dev->pendingFindmyTxPower = false;
        platform_findmy_adv_set_tx_power(dev->findmyTxPower);
    }
    if (dev->pendingFindmyInterval) {
        dev->pendingFindmyInterval = false;
        platform_findmy_adv_set_interval(dev->findmyAdvInterval);
    }
    if (dev->pendingFindmyChange) {
        dev->pendingFindmyChange = false;
        dev->pendingParamSave = true;
        if (!yuitag_findmy_enable()) {
            dev->findmyEnabled = false;
            platform_log("[FINDMY] Enable failed, reverting flag");
        }
        yuitag_findmy_update_battery(dev->batteryLevel);
        platform_ble_update_advertising(dev, true);
        platform_ble_update_param_value(dev);
    }

    if (dev->pendingParamSave) {
        dev->pendingParamSave = false;
        yuitag_device_persist_params(dev);
        platform_ble_update_param_value(dev);
    }
}

void yuitag_device_handle_cmd_write(YuiTagDevice *dev, const uint8_t *inData, size_t inLen, yuitag_response_t *resp)
{
    if (resp) {
        memset(resp, 0, sizeof(yuitag_response_t));
    }
    if (!dev || !inData || inLen == 0 || !resp) {
        return;
    }

    // 阶段 0: 连接级挑战字握手 (2B 明文 [0x00, CMD_GET_NONCE])
    if (inLen == 2 && inData[0] == 0x00 && inData[1] == CMD_GET_NONCE) {
        if (!dev->isBound && !(dev->waitingVerify && yuitag_crypto_has_aes_key())) {
            platform_log("[NONCE] Rejected: not bound or waiting verify");
            resp->channel = YUITAG_NOTIFY_CMD;
            resp->data[0] = 0x00;
            resp->data[1] = STATUS_FAILED;
            resp->len = 2;
            return;
        }
        platform_crypto_random(dev->connNonce, V2_CONN_NONCE_LEN);
        dev->lastRxSeq = 0;
        dev->nonceReady = true;
        dev->lastHeartbeatMs = platform_millis();

        resp->channel = YUITAG_NOTIFY_CMD;
        resp->data[0] = 0x00;
        resp->data[1] = STATUS_SUCCESS;
        memcpy(&resp->data[2], dev->connNonce, V2_CONN_NONCE_LEN);
        resp->len = (uint8_t)(2 + V2_CONN_NONCE_LEN);
        platform_log("[NONCE] Issued connection nonce");
        return;
    }

    // 阶段 1: 绑定验证 (统一返回 2B [Seq, Status])
    if (dev->waitingVerify && yuitag_crypto_has_aes_key() && !dev->isBound) {
        uint8_t reqSeq = (inLen >= 1) ? inData[0] : 0x00;
        uint8_t verifyStatus = STATUS_FAILED;
        platform_log("[VERIFY] Received encrypted verify data (%d bytes)", inLen);
        if (yuitag_device_bind_verify(dev, inData, inLen, &verifyStatus)) {
            resp->channel = YUITAG_NOTIFY_CMD;
            resp->data[0] = reqSeq;
            resp->data[1] = STATUS_SUCCESS;
            resp->len = 2;
            dev->pendingAdvRefresh = true;
            dev->pendingConnParamReset = true;
        } else {
            resp->channel = YUITAG_NOTIFY_CMD;
            resp->data[0] = reqSeq;
            resp->data[1] = verifyStatus;
            resp->len = 2;
            dev->pendingBindAbort = true;
        }
        return;
    }

    if (!dev->isBound) {
        platform_log("[CMD] Rejected: unbound");
        resp->channel = YUITAG_NOTIFY_CMD;
        resp->data[0] = (inLen >= 1) ? inData[0] : 0x00;
        resp->data[1] = STATUS_FAILED;
        resp->len = 2;
        return;
    }

    // 阶段 2: 常规加密指令
    uint8_t plain[CMD_DECRYPT_BUF_MAX_LEN];
    size_t plainLen = 0;
    uint8_t reqSeq = 0;
    uint8_t cmdId = 0;
    uint8_t action = 0;
    uint8_t status = decrypt_frame_v2(dev, inData, inLen, plain, sizeof(plain), &plainLen, &reqSeq);
    if (status != STATUS_SUCCESS || plainLen < FRAME_PLAIN_MIN_LEN) {
        resp->channel = YUITAG_NOTIFY_CMD;
        resp->data[0] = reqSeq;
        resp->data[1] = (status != STATUS_SUCCESS) ? status : STATUS_FAILED;
        resp->len = 2;
        goto cleanup;
    }

    dev->lastHeartbeatMs = platform_millis();

    cmdId  = plain[0];
    action = plain[1];

#ifndef IS_SPARKS
    if (cmdId == CMD_FINDMY_TIME_SYNC) {
        uint8_t syncStatus = yuitag_device_findmy_handle_time_sync(plain, plainLen);
        if (syncStatus == STATUS_SUCCESS) {
            dev->pendingAdvRefresh = true;
        }
        resp->channel = YUITAG_NOTIFY_CMD;
        resp->data[0] = reqSeq;
        resp->data[1] = syncStatus;
        resp->len = 2;
        goto cleanup;
    }
#endif

    status = yuitag_device_dispatch_cmd(dev, cmdId, action);

    if (cmdId == CMD_BATTERY && status == STATUS_SUCCESS) {
        resp->channel = YUITAG_NOTIFY_CMD;
        resp->data[0] = reqSeq;
        resp->data[1] = STATUS_SUCCESS;
        resp->data[2] = dev->batteryLevel;
        resp->len = 3;
        goto cleanup;
    }

#ifndef IS_SPARKS
    if (cmdId == CMD_FINDMY_STATUS && status == STATUS_SUCCESS) {
        resp->channel = YUITAG_NOTIFY_CMD;
        resp->data[0] = reqSeq;
        resp->data[1] = STATUS_SUCCESS;
        resp->data[2] = yuitag_findmy_is_time_synced() ? 1 : 0;
        uint32_t curTime = yuitag_findmy_get_current_time();
        uint32_t curPeriod = yuitag_findmy_get_current_period();
        resp->data[3] = (uint8_t)(curTime & 0xFF);
        resp->data[4] = (uint8_t)((curTime >> 8) & 0xFF);
        resp->data[5] = (uint8_t)((curTime >> 16) & 0xFF);
        resp->data[6] = (uint8_t)((curTime >> 24) & 0xFF);
        resp->data[7] = (uint8_t)(curPeriod & 0xFF);
        resp->data[8] = (uint8_t)((curPeriod >> 8) & 0xFF);
        resp->data[9] = (uint8_t)((curPeriod >> 16) & 0xFF);
        resp->data[10] = (uint8_t)((curPeriod >> 24) & 0xFF);
        resp->len = 11;
        platform_log("[FINDMY] Status sent: seq=0x%02X synced=%d time=%lu period=%lu",
                     reqSeq, resp->data[2], curTime, curPeriod);
        goto cleanup;
    }
#endif

    if (cmdId == CMD_HEARTBEAT && status == STATUS_NO_REPLY) {
        resp->channel = YUITAG_NOTIFY_NONE;
        resp->len = 0;
        goto cleanup;
    }

    resp->channel = YUITAG_NOTIFY_CMD;
    resp->data[0] = reqSeq;
    resp->data[1] = status;
    resp->len = 2;

    platform_log("[CMD] seq=0x%02X cmdId=0x%02X action=0x%02X -> status=0x%02X",
                 reqSeq, cmdId, action, status);

cleanup:
    memset(plain, 0, sizeof(plain));
}

void yuitag_device_handle_param_write(YuiTagDevice *dev, const uint8_t *inData, size_t inLen, yuitag_response_t *resp)
{
    if (resp) {
        memset(resp, 0, sizeof(yuitag_response_t));
    }
    if (!dev || !inData || inLen == 0 || !resp) {
        return;
    }

    if (!dev->isBound) {
        platform_log("[PARAM] Rejected: unbound");
        resp->channel = YUITAG_NOTIFY_PARAM;
        resp->data[0] = (inLen >= 1) ? inData[0] : 0x00;
        resp->data[1] = STATUS_FAILED;
        resp->len = 2;
        return;
    }

    uint8_t reqSeq = 0;
    uint8_t status = param_write_internal(dev, inData, inLen, &reqSeq);
    resp->channel = YUITAG_NOTIFY_PARAM;
    resp->data[0] = reqSeq;
    resp->data[1] = status;
    resp->len = 2;
}

typedef struct {
    uint16_t mv;
    uint8_t  pct;
} batt_curve_point_t;

// 基于松下 CR2032 官方低功耗微安级放电特性的标准放电曲线 (以 1% 精度连续插值)
static const batt_curve_point_t BATT_CURVE[] = {
    { 3000, 100 },
    { 2880,  80 },
    { 2800,  60 },
    { 2720,  40 },
    { 2600,  20 },
    { 2450,  10 },
    { 2000,   0 }
};

#define BATT_CURVE_POINTS (sizeof(BATT_CURVE) / sizeof(BATT_CURVE[0]))

uint8_t yuitag_battery_mv_to_percent(uint32_t battery_mv)
{
    if (battery_mv >= BATT_CURVE[0].mv) {
        return 100;
    }
    if (battery_mv <= BATT_CURVE[BATT_CURVE_POINTS - 1].mv) {
        return 0;
    }

    for (size_t i = 0; i < BATT_CURVE_POINTS - 1; i++) {
        if (battery_mv >= BATT_CURVE[i + 1].mv) {
            uint32_t v_high = BATT_CURVE[i].mv;
            uint32_t v_low  = BATT_CURVE[i + 1].mv;
            uint32_t p_high = BATT_CURVE[i].pct;
            uint32_t p_low  = BATT_CURVE[i + 1].pct;

            uint8_t pct = (uint8_t)(p_low + ((battery_mv - v_low) * (p_high - p_low)) / (v_high - v_low));
            // 只要电压仍高于 2000mV 截止门限，至少保留 1% 电量显示
            if (pct == 0 && battery_mv > BATT_CURVE[BATT_CURVE_POINTS - 1].mv) {
                pct = 1;
            }
            return pct;
        }
    }

    return 0;
}
