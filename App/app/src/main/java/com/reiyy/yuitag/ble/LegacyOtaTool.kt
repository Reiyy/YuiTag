package com.reiyy.yuitag.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.reiyy.yuitag.data.DeviceRepository
import com.reiyy.yuitag.data.FirmwareFileParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume

/**
 * [临时迁移工具 - 后续版本可整体移除]
 * 旧版固件（V1 / 初版 V2 / 无 ConnNonce 的 V2 正式版）兼容 OTA 引擎：
 * - 不改动主扫描器/连接器，独立提供无版本过滤的广播识别扫描；
 * - 支持 V1（固定全零 IV + CRC-8）、初版 V2（随机盐 + CRC-8）与
 *   V2 正式版（随机盐 + HMAC-SHA256 截断标签，未绑定 ConnNonce）三种 OTA 授权协议；
 * - 授权通过后复用现有 BG22 AppLoader 与 nRF NCS MCUmgr SMP 固件传输流程。
 */
object LegacyOtaTool {

    private const val TAG = "LegacyOtaTool"
    private const val AUTH_TIMEOUT_MS = 12000L
    private const val NCS_AUTH_TIMEOUT_MS = 30000L
    private const val SCAN_TIMEOUT_MS = 4000L

    private val secureRandom = SecureRandom()

    enum class LegacyOtaProtocol(val label: String, val desc: String) {
        V1("V1 协议", "固定全零 IV + CRC-8（v1.0.0-beta.3 及更早固件）"),
        V2_INITIAL("初版 V2 协议", "随机盐 + CRC-8（初版 V2 固件）"),
        V2_HMAC("V2 正式版协议（无连接防重放）", "随机盐 + HMAC 认证（加入 ConnNonce 防重放之前的 V2 固件）")
    }

    enum class DetectedAdvProtocol(val label: String) {
        V1("V1 固件"),
        V2_INITIAL("初版 V2 固件"),
        V2_LATEST("V2 正式版 / 最新固件"),
        BOOTLOADER_OTA("Bootloader 模式")
    }

    data class LegacyAdvDetection(
        val protocol: DetectedAdvProtocol,
        val uidPrefix: String,
        val isBound: Boolean?
    )

    data class LegacyScanHit(
        val device: BluetoothDevice,
        val macAddress: String,
        val rssi: Int,
        val detection: LegacyAdvDetection
    )

    data class LegacyOtaProgress(
        val status: String,
        val progress: Float = 0f,
        val transferredBytes: Int = 0,
        val totalBytes: Int = 0,
        val isInOtaMode: Boolean = false
    )

    private enum class DeviceState { OTA, APP, UNKNOWN }

    private data class ScanProbeResult(
        val state: DeviceState,
        val detectedProtocol: DetectedAdvProtocol? = null
    )

    // --- 纯协议帧构建与广播识别（可直接在 JVM 单元测试验证） ---

    /** CRC-8 (多项式 0x07, 初值 0x00)，与固件 yuitag_crypto_crc8 一致 */
    fun crc8(data: ByteArray, offset: Int = 0, len: Int = data.size - offset): Byte {
        var crc = 0x00
        for (i in offset until offset + len) {
            crc = crc xor (data[i].toInt() and 0xFF)
            for (j in 0 until 8) {
                crc = if ((crc and 0x80) != 0) ((crc shl 1) xor 0x07) and 0xFF else (crc shl 1) and 0xFF
            }
        }
        return crc.toByte()
    }

    /** V1 协议 OTA 授权帧（3B）：AES-128-CTR(固定全零 IV, [0x6F, 0xFF, CRC8]) */
    fun buildV1OtaAuthFrame(aesKey: ByteArray): ByteArray {
        val plaintext = byteArrayOf(YuiTagProtocol.CMD_OTA_AUTH, YuiTagProtocol.CMD_ACTION_EXEC, 0x00)
        plaintext[2] = crc8(plaintext, 0, 2)
        return aesCtrWithIv(aesKey, ByteArray(16), plaintext)
    }

    /** 初版 V2 协议 OTA 授权帧（7B）：[Seq(1B), Salt(3B)] + AES-128-CTR(IV=[Seq,Salt,0..0], [0x6F, 0xFF, CRC8]) */
    fun buildInitialV2OtaAuthFrame(
        aesKey: ByteArray,
        seq: Byte,
        salt: ByteArray = randomSalt3()
    ): ByteArray {
        require(salt.size == 3) { "salt must be 3 bytes" }
        val plaintext = byteArrayOf(YuiTagProtocol.CMD_OTA_AUTH, YuiTagProtocol.CMD_ACTION_EXEC, 0x00)
        plaintext[2] = crc8(plaintext, 0, 2)
        val iv = ByteArray(16)
        iv[0] = seq
        iv[1] = salt[0]
        iv[2] = salt[1]
        iv[3] = salt[2]
        val cipher = aesCtrWithIv(aesKey, iv, plaintext)
        val out = ByteArray(4 + cipher.size)
        out[0] = seq
        out[1] = salt[0]
        out[2] = salt[1]
        out[3] = salt[2]
        System.arraycopy(cipher, 0, out, 4, cipher.size)
        return out
    }

    /**
     * V2 正式版（无 ConnNonce）OTA 授权帧（10B）：
     * [Seq(1B), Salt(3B)] + AES-128-CTR(IV=[Seq,Salt,0..0], [0x6F, 0xFF]) + HMAC-SHA256(AESKey, Header||Cipher)[0..3]
     */
    fun buildV2HmacOtaAuthFrame(
        aesKey: ByteArray,
        seq: Byte,
        salt: ByteArray = randomSalt3()
    ): ByteArray {
        require(salt.size == 3) { "salt must be 3 bytes" }
        val plaintext = byteArrayOf(YuiTagProtocol.CMD_OTA_AUTH, YuiTagProtocol.CMD_ACTION_EXEC)
        val iv = ByteArray(16)
        iv[0] = seq
        iv[1] = salt[0]
        iv[2] = salt[1]
        iv[3] = salt[2]
        val cipher = aesCtrWithIv(aesKey, iv, plaintext)
        val authLen = 4 + cipher.size
        val out = ByteArray(authLen + 4)
        out[0] = seq
        out[1] = salt[0]
        out[2] = salt[1]
        out[3] = salt[2]
        System.arraycopy(cipher, 0, out, 4, cipher.size)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(aesKey, "HmacSHA256"))
        mac.update(out, 0, authLen)
        System.arraycopy(mac.doFinal(), 0, out, authLen, 4)
        return out
    }

    fun buildLegacyOtaAuthFrame(
        protocol: LegacyOtaProtocol,
        aesKey: ByteArray,
        seq: Byte
    ): ByteArray = when (protocol) {
        LegacyOtaProtocol.V1 -> buildV1OtaAuthFrame(aesKey)
        LegacyOtaProtocol.V2_INITIAL -> buildInitialV2OtaAuthFrame(aesKey, seq)
        LegacyOtaProtocol.V2_HMAC -> buildV2HmacOtaAuthFrame(aesKey, seq)
    }

    /**
     * 解析 OTA 授权通知返回状态字节：
     * - V1 固件恒返回 [0x00, status]
     * - 初版 V2 / V2 正式版固件返回 [reqSeq, status]，需校验序号一致
     */
    fun parseLegacyAuthResponse(
        protocol: LegacyOtaProtocol,
        expectedSeq: Int,
        value: ByteArray
    ): Int? {
        if (value.size < 2) return null
        return when (protocol) {
            LegacyOtaProtocol.V1 -> value[1].toInt() and 0xFF
            LegacyOtaProtocol.V2_INITIAL, LegacyOtaProtocol.V2_HMAC -> {
                if ((value[0].toInt() and 0xFF) != expectedSeq) null
                else value[1].toInt() and 0xFF
            }
        }
    }

    /**
     * 根据 0x7722 厂商自定义数据（协议栈剥离 Company ID 后的载荷）识别固件协议版本：
     * - V1:        [0x01][ShortUID(2B)][OptionalFlag(1B)] (3B 或 4B)
     * - 初版 V2:   [0x02][ShortUID(2B)][StateFlags(1B)]   (4B)
     * - 最新 V2:   [0x02][FullUID(6B)][StateFlags(1B)][Batt(1B)] (9B)
     */
    fun detectProtocolFromManufacturerData(data: ByteArray): LegacyAdvDetection? {
        if (data.isEmpty()) return null
        val version = data[0].toInt() and 0xFF
        return when {
            version == 0x01 && data.size >= 3 -> {
                val shortUid = "%02X%02X".format(
                    Locale.US,
                    data[1].toInt() and 0xFF,
                    data[2].toInt() and 0xFF
                )
                val isBound = !(data.size >= 4 && data[3].toInt() == 0x00)
                LegacyAdvDetection(DetectedAdvProtocol.V1, shortUid, isBound)
            }
            version == 0x02 && data.size >= 9 -> {
                val fullUid = buildString(12) {
                    for (i in 1..6) append("%02X".format(Locale.US, data[i].toInt() and 0xFF))
                }
                val isBound = ((data[7].toInt() and 0xFF) and YuiTagProtocol.ADV_FLAG_BOUND) != 0
                LegacyAdvDetection(DetectedAdvProtocol.V2_LATEST, fullUid, isBound)
            }
            version == 0x02 && data.size in 4..8 -> {
                val shortUid = "%02X%02X".format(
                    Locale.US,
                    data[1].toInt() and 0xFF,
                    data[2].toInt() and 0xFF
                )
                val isBound = ((data[3].toInt() and 0xFF) and YuiTagProtocol.ADV_FLAG_BOUND) != 0
                LegacyAdvDetection(DetectedAdvProtocol.V2_INITIAL, shortUid, isBound)
            }
            else -> null
        }
    }

    private fun randomSalt3(): ByteArray = ByteArray(3).also { secureRandom.nextBytes(it) }

    private fun aesCtrWithIv(key: ByteArray, iv: ByteArray, plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(plaintext)
    }

    // --- 兼容扫描（无 0x02 硬件过滤器限制，同时捕获 V1 / 初版 V2 / 最新 V2 / YuiTag-OTA） ---

    @SuppressLint("MissingPermission")
    fun scanLegacyDevices(context: Context): Flow<LegacyScanHit> = callbackFlow {
        val adapter = bluetoothAdapter(context)
        val scanner = adapter?.bluetoothLeScanner
            ?: run {
                close(IllegalStateException("蓝牙未开启或设备不支持 BLE 扫描"))
                return@callbackFlow
            }

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val mac = result.device.address?.trim()?.uppercase(Locale.US).orEmpty()
                val record = result.scanRecord ?: return
                if (record.deviceName == "YuiTag-OTA") {
                    trySend(
                        LegacyScanHit(
                            device = result.device,
                            macAddress = mac,
                            rssi = result.rssi,
                            detection = LegacyAdvDetection(DetectedAdvProtocol.BOOTLOADER_OTA, "", null)
                        )
                    )
                    return
                }
                val mfrData = record.getManufacturerSpecificData(YuiTagProtocol.COMPANY_ID) ?: return
                val detected = detectProtocolFromManufacturerData(mfrData) ?: return
                trySend(
                    LegacyScanHit(
                        device = result.device,
                        macAddress = mac,
                        rssi = result.rssi,
                        detection = detected
                    )
                )
            }

            override fun onScanFailed(errorCode: Int) {
                close(IllegalStateException("兼容蓝牙扫描失败 (errorCode=$errorCode)"))
            }
        }

        try {
            scanner.startScan(null, settings, callback)
        } catch (e: Exception) {
            close(IllegalStateException("无法启动蓝牙扫描: ${e.message}", e))
            return@callbackFlow
        }

        awaitClose {
            try {
                scanner.stopScan(callback)
            } catch (_: Exception) {
            }
        }
    }

    // --- BG22 (SSv5) 兼容 OTA 流程 ---

    @SuppressLint("MissingPermission")
    suspend fun runBg22LegacyOta(
        context: Context,
        repository: DeviceRepository,
        uid: String,
        bleDevice: BluetoothDevice,
        aesKey: ByteArray?,
        protocol: LegacyOtaProtocol,
        uri: Uri,
        onProgress: (LegacyOtaProgress) -> Unit
    ): Result<String> {
        var bootSession: OtaSession? = null
        try {
            onProgress(LegacyOtaProgress(status = "正在检测设备状态..."))
            var inOtaMode = detectDeviceState(context, bleDevice).state == DeviceState.OTA
            onProgress(LegacyOtaProgress(status = "正在准备升级...", isInOtaMode = inOtaMode))

            if (!inOtaMode) {
                val key = aesKey ?: return Result.failure(Exception("设备未绑定，缺少加密密钥"))

                repository.bleConnectionManager.disconnectAllAndAwait()
                onProgress(LegacyOtaProgress(status = "正在使用 ${protocol.label} 进行 OTA 授权..."))

                val appSessionResult = connectBg22ForLegacyAuth(context, bleDevice, key, protocol)
                if (appSessionResult.isFailure) {
                    return Result.failure(
                        Exception("OTA 授权失败: ${appSessionResult.exceptionOrNull()?.message}")
                    )
                }

                val appSession = appSessionResult.getOrThrow()
                if (!appSession.needAuth) {
                    val confirmedOta = detectDeviceState(context, bleDevice).state == DeviceState.OTA
                    appSession.disconnect()
                    if (!confirmedOta) {
                        return Result.failure(
                            Exception("设备状态异常（检测到旧服务缓存），请返回后重试")
                        )
                    }
                    inOtaMode = true
                    onProgress(
                        LegacyOtaProgress(
                            status = "设备已处于 OTA 模式，跳过授权...",
                            isInOtaMode = true
                        )
                    )
                } else {
                    try {
                        appSession.gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                        delay(200)

                        val phase1Disconnected = CompletableDeferred<Unit>()
                        appSession.onDisconnected = { phase1Disconnected.complete(Unit) }

                        onProgress(LegacyOtaProgress(status = "正在触发设备进入升级模式..."))
                        val triggerOk = appSession.writeControl(YuiTagProtocol.OTA_OPCODE_BEGIN)
                        if (!triggerOk) {
                            return Result.failure(Exception("触发升级模式失败"))
                        }

                        onProgress(LegacyOtaProgress(status = "等待设备重启进入升级模式..."))
                        try {
                            withTimeout(15000L) { phase1Disconnected.await() }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            return Result.failure(Exception("设备未响应进入升级模式，请靠近后重试"))
                        }
                    } finally {
                        appSession.disconnect()
                    }

                    delay(1500)
                    onProgress(LegacyOtaProgress(status = "正在搜索设备升级模式..."))
                    var bootloaderFound = false
                    for (attempt in 1..3) {
                        if (attempt > 1) {
                            onProgress(
                                LegacyOtaProgress(status = "未发现升级模式，正在重试扫描... ($attempt/3)")
                            )
                            delay(2000)
                        }
                        if (detectDeviceState(context, bleDevice, timeoutMs = 10000L).state == DeviceState.OTA) {
                            bootloaderFound = true
                            break
                        }
                    }
                    if (!bootloaderFound) {
                        return Result.failure(Exception("设备升级模式未响应，请靠近后重试"))
                    }
                    delay(3000)
                }
            }

            onProgress(LegacyOtaProgress(status = "正在连接升级模式...", isInOtaMode = inOtaMode))
            val adapter = bluetoothAdapter(context)
                ?: return Result.failure(Exception("蓝牙适配器不可用"))
            val bootloaderDevice = adapter.getRemoteDevice(bleDevice.address)

            val transferClient = BleGattClient()
            var bootSessionResult: Result<OtaSession> = Result.failure(Exception("未尝试"))
            var retries = 0
            while (retries < 3) {
                bootSessionResult = transferClient.connectForFirmwareTransfer(bootloaderDevice)
                if (bootSessionResult.isSuccess) break
                retries++
                if (retries < 3) {
                    onProgress(LegacyOtaProgress(status = "正在重试连接升级模式... ($retries/3)"))
                    delay(1500L * retries)
                }
            }
            if (bootSessionResult.isFailure) {
                return Result.failure(
                    Exception("连接升级模式失败: ${bootSessionResult.exceptionOrNull()?.message}")
                )
            }

            bootSession = bootSessionResult.getOrThrow()
            bootSession.gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)

            val transferResult = transferBg22Firmware(context, bootSession, uri, onProgress)
            if (transferResult.isFailure) {
                return Result.failure(transferResult.exceptionOrNull() ?: Exception("固件传输失败"))
            }

            val rebootMsg = verifyRebootAndSync(context, repository, uid, bleDevice, onProgress)
            return Result.success(rebootMsg)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Result.failure(e)
        } finally {
            bootSession?.disconnect()
        }
    }

    // --- nRF52832 (NCS) 兼容 OTA 流程 ---

    @SuppressLint("MissingPermission")
    suspend fun runNcsLegacyOta(
        context: Context,
        repository: DeviceRepository,
        uid: String,
        bleDevice: BluetoothDevice,
        aesKey: ByteArray?,
        protocol: LegacyOtaProtocol,
        uri: Uri,
        onProgress: (LegacyOtaProgress) -> Unit
    ): Result<String> {
        var session: NcsOtaSession? = null
        try {
            val key = aesKey ?: return Result.failure(Exception("设备未绑定，缺少加密密钥"))

            repository.bleConnectionManager.disconnectAllAndAwait()
            onProgress(LegacyOtaProgress(status = "正在使用 ${protocol.label} 连接并授权..."))

            val sessionResult = connectNcsForLegacyAuth(context, bleDevice, key, protocol) { statusText ->
                onProgress(LegacyOtaProgress(status = statusText))
            }
            if (sessionResult.isFailure) {
                return Result.failure(
                    Exception("OTA 授权失败: ${sessionResult.exceptionOrNull()?.message}")
                )
            }
            session = sessionResult.getOrThrow()
            session.gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)

            onProgress(LegacyOtaProgress(status = "正在读取固件文件..."))
            val firmwareResult = FirmwareFileParser.readFirmware(
                uri,
                context.applicationContext.contentResolver
            )
            if (firmwareResult.isFailure) {
                return Result.failure(
                    Exception("读取固件文件失败: ${firmwareResult.exceptionOrNull()?.message}")
                )
            }
            val firmware = firmwareResult.getOrThrow()
            val image = firmware.data
            onProgress(LegacyOtaProgress(status = "正在传输固件...", totalBytes = image.size))

            val uploadOk = session.upload(image) { progress ->
                val transferred = (progress * image.size).toInt()
                onProgress(
                    LegacyOtaProgress(
                        status = "传输中... $transferred/${image.size} 字节",
                        progress = progress,
                        transferredBytes = transferred,
                        totalBytes = image.size
                    )
                )
            }
            if (!uploadOk) {
                return Result.failure(Exception("固件传输失败，请重试"))
            }

            onProgress(
                LegacyOtaProgress(
                    status = "正在校验并确认固件...",
                    progress = 1f,
                    transferredBytes = image.size,
                    totalBytes = image.size
                )
            )
            val deviceImages = session.getImages()
            val targetHash = deviceImages.firstOrNull { it.slot == 1 }?.hash
                ?: firmware.sha256
                ?: return Result.failure(Exception("未获取到固件校验哈希，升级取消"))

            if (!session.testAndConfirm(targetHash, confirm = true)) {
                return Result.failure(Exception("固件确认失败（MCUboot 未就绪），请重试"))
            }

            onProgress(
                LegacyOtaProgress(
                    status = "正在触发设备重启...",
                    progress = 1f,
                    transferredBytes = image.size,
                    totalBytes = image.size
                )
            )
            val resetOk = session.reset()
            delay(500)
            session.disconnect()
            session = null
            if (!resetOk) {
                return Result.failure(Exception("重启指令未确认，请重试或断电重启"))
            }

            onProgress(
                LegacyOtaProgress(
                    status = "固件传输完成，等待设备重启...",
                    progress = 1f,
                    transferredBytes = image.size,
                    totalBytes = image.size
                )
            )
            val rebootMsg = verifyRebootAndSync(context, repository, uid, bleDevice, onProgress)
            return Result.success(rebootMsg)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Result.failure(e)
        } finally {
            session?.disconnect()
        }
    }

    // --- 内部 GATT 授权与固件传输辅助 ---

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private suspend fun connectBg22ForLegacyAuth(
        context: Context,
        device: BluetoothDevice,
        aesKey: ByteArray,
        protocol: LegacyOtaProtocol
    ): Result<OtaSession> {
        FileLog.d(TAG, "══════ BG22 兼容 OTA 授权 (${protocol.label}) ${device.address} ══════")
        return try {
            withTimeout(AUTH_TIMEOUT_MS) {
                suspendCancellableCoroutine { cont ->
                    var gatt: BluetoothGatt? = null
                    var cmdChar: BluetoothGattCharacteristic? = null
                    var otaControlChar: BluetoothGattCharacteristic? = null
                    var cmdCccdDone = false
                    var authSent = false
                    val expectedSeq = 1
                    var mtuValue = 23
                    var createdSession: OtaSession? = null

                    val coreSvcUuid = UUID.fromString(YuiTagProtocol.CORE_SERVICE_UUID)
                    val cmdUuid = UUID.fromString(YuiTagProtocol.CMD_CHAR_UUID)
                    val otaSvcUuid = UUID.fromString(YuiTagProtocol.OTA_SERVICE_UUID)
                    val otaControlUuid = UUID.fromString(YuiTagProtocol.OTA_CONTROL_CHAR_UUID)

                    fun fail(reason: String) {
                        FileLog.e(TAG, "BG22 兼容 OTA 授权失败: $reason")
                        try { gatt?.disconnect() } catch (_: Exception) {}
                        if (cont.isActive) cont.resume(Result.failure(Exception(reason)))
                    }

                    fun doSendAuth() {
                        if (!cmdCccdDone || authSent) return
                        authSent = true
                        val frame = buildLegacyOtaAuthFrame(protocol, aesKey, expectedSeq.toByte())
                        FileLog.i(TAG, ">>> 发送 ${protocol.label} OTA 授权帧 (${frame.size}B) >>>")
                        val ch = cmdChar ?: run { fail("CMD characteristic lost"); return }
                        ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                        ch.value = frame
                        if (gatt?.writeCharacteristic(ch) != true) {
                            fail("CMD characteristic write rejected")
                        }
                    }

                    val callback = object : BluetoothGattCallback() {
                        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                            if (status != BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_DISCONNECTED) {
                                g.close()
                                if (cont.isActive) {
                                    cont.resume(Result.failure(Exception("GATT error: status=$status")))
                                } else {
                                    createdSession?.onDisconnected?.invoke()
                                }
                                return
                            }
                            when (newState) {
                                BluetoothProfile.STATE_CONNECTED -> {
                                    if (!g.requestMtu(512)) {
                                        g.discoverServices()
                                    }
                                }
                                BluetoothProfile.STATE_DISCONNECTED -> {
                                    g.close()
                                    if (cont.isActive) {
                                        cont.resume(Result.failure(Exception("Device disconnected")))
                                    } else {
                                        createdSession?.onDisconnected?.invoke()
                                    }
                                }
                            }
                        }

                        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
                            if (status == BluetoothGatt.GATT_SUCCESS && mtu > 23) mtuValue = mtu
                            g.discoverServices()
                        }

                        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                            if (status != BluetoothGatt.GATT_SUCCESS) {
                                fail("Service discovery failed ($status)")
                                return
                            }
                            cmdChar = g.getService(coreSvcUuid)?.getCharacteristic(cmdUuid)
                            otaControlChar = g.getService(otaSvcUuid)?.getCharacteristic(otaControlUuid)

                            if (cmdChar == null) {
                                if (otaControlChar != null) {
                                    val session = OtaSession(g, otaControlChar, null, mtuValue, needAuth = false)
                                    createdSession = session
                                    if (cont.isActive) cont.resume(Result.success(session))
                                    return
                                }
                                fail("CMD characteristic not found")
                                return
                            }
                            if (otaControlChar == null) {
                                fail("OTA Control characteristic not found")
                                return
                            }

                            g.setCharacteristicNotification(cmdChar, true)
                            val cccd = cmdChar!!.getDescriptor(YuiTagProtocol.CCCD_UUID)
                                ?: cmdChar!!.descriptors.firstOrNull { it.uuid.toString().contains("2902", true) }
                            if (cccd != null) {
                                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                                if (!g.writeDescriptor(cccd)) {
                                    fail("CMD CCCD write rejected")
                                }
                            } else {
                                cmdCccdDone = true
                                doSendAuth()
                            }
                        }

                        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
                            if (d.characteristic.uuid == cmdUuid) {
                                if (status != BluetoothGatt.GATT_SUCCESS) {
                                    fail("CMD CCCD write failed: status=$status")
                                    return
                                }
                                cmdCccdDone = true
                                doSendAuth()
                            }
                        }

                        override fun onCharacteristicWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
                            if (ch.uuid == otaControlUuid) {
                                createdSession?.handleWriteComplete(status)
                            }
                        }

                        override fun onCharacteristicChanged(
                            g: BluetoothGatt,
                            ch: BluetoothGattCharacteristic,
                            value: ByteArray
                        ) {
                            if (ch.uuid != cmdUuid) return
                            val statusByte = parseLegacyAuthResponse(protocol, expectedSeq, value) ?: run {
                                FileLog.w(TAG, "忽略不匹配兼容 OTA 授权响应 len=${value.size}")
                                return
                            }
                            FileLog.i(TAG, "<<< 兼容 OTA 授权响应: 0x${statusByte.toString(16)}")
                            if (statusByte == YuiTagProtocol.STATUS_SUCCESS) {
                                val session = OtaSession(g, otaControlChar, null, mtuValue)
                                createdSession = session
                                if (cont.isActive) cont.resume(Result.success(session))
                            } else {
                                val hint = if (statusByte == YuiTagProtocol.STATUS_AUTH_ERROR) {
                                    "，请确认所选兼容协议是否与设备固件匹配"
                                } else ""
                                fail("${YuiTagProtocol.statusDescription(statusByte)}$hint")
                            }
                        }

                        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
                            val value = ch.value ?: return
                            onCharacteristicChanged(g, ch, value)
                        }
                    }

                    gatt = device.connectGatt(
                        context.applicationContext,
                        false,
                        callback,
                        BluetoothDevice.TRANSPORT_LE
                    ) ?: run {
                        if (cont.isActive) cont.resume(Result.failure(Exception("connectGatt returned null")))
                        return@suspendCancellableCoroutine
                    }

                    cont.invokeOnCancellation {
                        try { gatt?.disconnect(); gatt?.close() } catch (_: Exception) {}
                    }
                }
            }
        } catch (e: TimeoutCancellationException) {
            Result.failure(Exception("OTA 授权超时 (${AUTH_TIMEOUT_MS / 1000}s)"))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private suspend fun connectNcsForLegacyAuth(
        context: Context,
        device: BluetoothDevice,
        aesKey: ByteArray,
        protocol: LegacyOtaProtocol,
        onStatusUpdate: ((String) -> Unit)? = null
    ): Result<NcsOtaSession> {
        FileLog.d(TAG, "══════ NCS 兼容 OTA 授权 (${protocol.label}) ${device.address} ══════")
        onStatusUpdate?.invoke("正在连接设备...")
        return try {
            withTimeout(NCS_AUTH_TIMEOUT_MS) {
                suspendCancellableCoroutine { cont ->
                    var gatt: BluetoothGatt? = null
                    var cmdChar: BluetoothGattCharacteristic? = null
                    var smpChar: BluetoothGattCharacteristic? = null
                    var cmdCccdDone = false
                    var authSent = false
                    var authDone = false
                    var otaSeqCounter = 1
                    var expectedOtaSeq = 1
                    var mtuValue = 23
                    var createdSession: NcsOtaSession? = null

                    val coreSvcUuid = UUID.fromString(YuiTagProtocol.CORE_SERVICE_UUID)
                    val cmdUuid = UUID.fromString(YuiTagProtocol.CMD_CHAR_UUID)
                    val smpSvcUuid = UUID.fromString(McumgrProtocol.SMP_SERVICE_UUID)
                    val smpChrUuid = UUID.fromString(McumgrProtocol.SMP_CHAR_UUID)
                    val mainHandler = Handler(Looper.getMainLooper())

                    fun fail(reason: String) {
                        FileLog.e(TAG, "NCS 兼容 OTA 失败: $reason")
                        mainHandler.removeCallbacksAndMessages(null)
                        try { gatt?.disconnect() } catch (_: Exception) {}
                        if (cont.isActive) cont.resume(Result.failure(Exception(reason)))
                    }

                    var authWriteRetries = 0
                    fun doSendAuth() {
                        if (!cmdCccdDone || authDone) return
                        if (authSent && authWriteRetries >= 3) return
                        authSent = true
                        val seq = otaSeqCounter.toByte()
                        otaSeqCounter = if (otaSeqCounter >= 255) 1 else otaSeqCounter + 1
                        expectedOtaSeq = seq.toInt() and 0xFF
                        val frame = buildLegacyOtaAuthFrame(protocol, aesKey, seq)
                        FileLog.i(TAG, ">>> 发送 NCS ${protocol.label} 授权帧 (${frame.size}B, seq=$expectedOtaSeq) >>>")
                        val ch = cmdChar ?: run { fail("CMD characteristic lost"); return }
                        ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                        ch.value = frame
                        val ok = gatt?.writeCharacteristic(ch) ?: false
                        if (!ok) {
                            authWriteRetries++
                            if (authWriteRetries < 4) {
                                authSent = false
                                mainHandler.postDelayed({ doSendAuth() }, 50L)
                            } else {
                                fail("CMD characteristic write rejected")
                            }
                        }
                    }

                    fun createSession(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
                        if (createdSession != null) return
                        mainHandler.removeCallbacksAndMessages(null)
                        val session = NcsOtaSession(g, ch, mtuValue)
                        createdSession = session
                        if (cont.isActive) cont.resume(Result.success(session))
                    }

                    fun subscribeSmpAndCreateSession(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
                        smpChar = ch
                        g.setCharacteristicNotification(ch, true)
                        val cccd = ch.getDescriptor(YuiTagProtocol.CCCD_UUID)
                            ?: ch.descriptors.firstOrNull { it.uuid.toString().contains("2902", true) }
                        if (cccd != null) {
                            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                            if (!g.writeDescriptor(cccd)) {
                                mainHandler.postDelayed({
                                    if (cont.isActive && createdSession == null) {
                                        g.writeDescriptor(cccd)
                                    }
                                }, 50L)
                            }
                        } else {
                            createSession(g, ch)
                        }
                    }

                    var smpRetryCount = 0
                    fun findSmpService(g: BluetoothGatt) {
                        val ch = g.getService(smpSvcUuid)?.getCharacteristic(smpChrUuid)
                        if (ch != null) {
                            subscribeSmpAndCreateSession(g, ch)
                            return
                        }
                        smpRetryCount++
                        if (smpRetryCount < 4) {
                            mainHandler.postDelayed({
                                try {
                                    g.javaClass.getMethod("refresh")?.invoke(g)
                                } catch (_: Exception) {}
                                mainHandler.postDelayed({
                                    val started = g.discoverServices()
                                    if (!started) {
                                        findSmpService(g)
                                    }
                                }, 150L)
                            }, 500L)
                            return
                        }
                        fail("SMP 服务未发现（设备可能未进入 OTA 授权状态）")
                    }

                    val callback = object : BluetoothGattCallback() {
                        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                            if (status != BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_DISCONNECTED) {
                                mainHandler.removeCallbacksAndMessages(null)
                                g.close()
                                if (cont.isActive) {
                                    cont.resume(Result.failure(Exception("GATT error: status=$status")))
                                } else {
                                    createdSession?.onDisconnected?.invoke()
                                }
                                return
                            }
                            when (newState) {
                                BluetoothProfile.STATE_CONNECTED -> {
                                    onStatusUpdate?.invoke("正在发现设备服务...")
                                    try {
                                        g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                                    } catch (_: Exception) {}
                                    if (!g.requestMtu(512)) {
                                        g.discoverServices()
                                    }
                                }
                                BluetoothProfile.STATE_DISCONNECTED -> {
                                    mainHandler.removeCallbacksAndMessages(null)
                                    g.close()
                                    if (cont.isActive) {
                                        cont.resume(Result.failure(Exception("Device disconnected")))
                                    } else {
                                        createdSession?.onDisconnected?.invoke()
                                    }
                                }
                            }
                        }

                        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
                            if (status == BluetoothGatt.GATT_SUCCESS && mtu > 23) mtuValue = mtu
                            g.discoverServices()
                        }

                        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                            if (status != BluetoothGatt.GATT_SUCCESS) {
                                fail("Service discovery failed ($status)")
                                return
                            }
                            val preSmp = g.getService(smpSvcUuid)?.getCharacteristic(smpChrUuid)
                            if (preSmp != null) {
                                smpChar = preSmp
                            }

                            if (!authDone) {
                                onStatusUpdate?.invoke("正在进行 ${protocol.label} OTA 授权...")
                                cmdChar = g.getService(coreSvcUuid)?.getCharacteristic(cmdUuid)
                                if (cmdChar == null) {
                                    fail("CMD characteristic not found")
                                    return
                                }
                                g.setCharacteristicNotification(cmdChar, true)
                                val cccd = cmdChar!!.getDescriptor(YuiTagProtocol.CCCD_UUID)
                                    ?: cmdChar!!.descriptors.firstOrNull { it.uuid.toString().contains("2902", true) }
                                if (cccd != null) {
                                    cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                                    if (!g.writeDescriptor(cccd)) {
                                        fail("CMD CCCD write rejected")
                                    }
                                } else {
                                    cmdCccdDone = true
                                    mainHandler.post { doSendAuth() }
                                }
                            } else {
                                findSmpService(g)
                            }
                        }

                        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
                            if (status != BluetoothGatt.GATT_SUCCESS) {
                                fail("CCCD write failed: char=${d.characteristic.uuid} status=$status")
                                return
                            }
                            when (d.characteristic.uuid) {
                                cmdUuid -> {
                                    cmdCccdDone = true
                                    mainHandler.post { doSendAuth() }
                                }
                                smpChrUuid -> {
                                    smpChar?.let { createSession(g, it) }
                                }
                            }
                        }

                        override fun onCharacteristicWrite(
                            g: BluetoothGatt,
                            ch: BluetoothGattCharacteristic,
                            status: Int
                        ) {
                            if (ch.uuid == smpChrUuid) {
                                createdSession?.handleWriteComplete(status)
                            }
                        }

                        override fun onCharacteristicChanged(
                            g: BluetoothGatt,
                            ch: BluetoothGattCharacteristic,
                            value: ByteArray
                        ) {
                            when (ch.uuid) {
                                cmdUuid -> {
                                    val statusByte = parseLegacyAuthResponse(protocol, expectedOtaSeq, value) ?: run {
                                        FileLog.w(TAG, "忽略不匹配 NCS 兼容 OTA 响应 len=${value.size}")
                                        return
                                    }
                                    if (statusByte == YuiTagProtocol.STATUS_SUCCESS) {
                                        authDone = true
                                        onStatusUpdate?.invoke("OTA 授权成功，正在准备传输通道...")
                                        try {
                                            g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                                        } catch (_: Exception) {}

                                        if (smpChar != null) {
                                            subscribeSmpAndCreateSession(g, smpChar!!)
                                        } else {
                                            mainHandler.postDelayed({
                                                try {
                                                    gatt?.javaClass?.getMethod("refresh")?.invoke(gatt)
                                                } catch (_: Exception) {}
                                                mainHandler.postDelayed({
                                                    val started = gatt?.discoverServices() ?: false
                                                    if (!started) {
                                                        findSmpService(g)
                                                    }
                                                }, 150L)
                                            }, 200L)
                                        }
                                    } else {
                                        val hint = if (statusByte == YuiTagProtocol.STATUS_AUTH_ERROR) {
                                            "，请确认所选兼容协议是否与设备固件匹配"
                                        } else ""
                                        fail("${YuiTagProtocol.statusDescription(statusByte)}$hint")
                                    }
                                }
                                smpChrUuid -> {
                                    createdSession?.handleNotify(value)
                                }
                            }
                        }

                        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
                            val value = ch.value ?: return
                            onCharacteristicChanged(g, ch, value)
                        }
                    }

                    gatt = device.connectGatt(
                        context.applicationContext,
                        false,
                        callback,
                        BluetoothDevice.TRANSPORT_LE
                    ) ?: run {
                        if (cont.isActive) cont.resume(Result.failure(Exception("connectGatt returned null")))
                        return@suspendCancellableCoroutine
                    }

                    cont.invokeOnCancellation {
                        mainHandler.removeCallbacksAndMessages(null)
                        try { gatt?.disconnect(); gatt?.close() } catch (_: Exception) {}
                    }
                }
            }
        } catch (e: TimeoutCancellationException) {
            Result.failure(Exception("NCS OTA 授权超时"))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private suspend fun transferBg22Firmware(
        context: Context,
        bootSession: OtaSession,
        uri: Uri,
        onProgress: (LegacyOtaProgress) -> Unit
    ): Result<Unit> {
        onProgress(LegacyOtaProgress(status = "正在读取固件文件...", isInOtaMode = true))

        val firmwareData = try {
            withContext(Dispatchers.IO) {
                context.applicationContext.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            }
        } catch (e: Exception) {
            return Result.failure(Exception("读取固件文件失败: ${e.message}"))
        }

        if (firmwareData == null || firmwareData.isEmpty()) {
            return Result.failure(Exception("固件文件为空"))
        }

        val totalBytes = firmwareData.size
        onProgress(LegacyOtaProgress(status = "DFU Begin (0x00)...", totalBytes = totalBytes, isInOtaMode = true))
        if (!bootSession.writeControl(YuiTagProtocol.OTA_OPCODE_BEGIN)) {
            return Result.failure(Exception("DFU Begin 失败"))
        }
        delay(200)

        val chunkSize = (bootSession.mtu - 3).coerceAtLeast(20)
        var offset = 0
        var retries = 0

        while (offset < totalBytes) {
            val end = minOf(offset + chunkSize, totalBytes)
            val chunk = firmwareData.copyOfRange(offset, end)
            val writeStartMs = System.nanoTime() / 1_000_000L
            val success = bootSession.writeFirmware(chunk, useWriteNoResponse = true)
            if (!success) {
                retries++
                if (retries > 5) {
                    return Result.failure(Exception("固件写入失败 ($offset/$totalBytes)"))
                }
                delay(50L * retries)
                continue
            }
            retries = 0
            offset = end
            val elapsedMs = (System.nanoTime() / 1_000_000L) - writeStartMs
            if (elapsedMs < 27L) {
                delay(27L - elapsedMs)
            }
            val progress = offset.toFloat() / totalBytes.toFloat()
            onProgress(
                LegacyOtaProgress(
                    status = "传输中... $offset/$totalBytes 字节",
                    progress = progress,
                    transferredBytes = offset,
                    totalBytes = totalBytes,
                    isInOtaMode = true
                )
            )
        }

        onProgress(
            LegacyOtaProgress(
                status = "等待设备处理数据...",
                progress = 1f,
                transferredBytes = totalBytes,
                totalBytes = totalBytes,
                isInOtaMode = true
            )
        )
        delay(3000)

        var endOk = false
        try {
            withTimeout(120000L) {
                var attempt = 0
                while (true) {
                    attempt++
                    onProgress(
                        LegacyOtaProgress(
                            status = "DFU End 尝试 ($attempt)...",
                            progress = 1f,
                            transferredBytes = totalBytes,
                            totalBytes = totalBytes,
                            isInOtaMode = true
                        )
                    )
                    if (bootSession.writeControl(YuiTagProtocol.OTA_OPCODE_END, timeoutMs = 10000L)) {
                        endOk = true
                        return@withTimeout
                    }
                    delay(3000)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }

        if (!endOk) {
            return Result.failure(Exception("DFU End 超时（2分钟未响应），请返回重试或重新上电"))
        }

        delay(500)
        bootSession.disconnect()
        onProgress(
            LegacyOtaProgress(
                status = "固件传输完成，等待设备重启...",
                progress = 1f,
                transferredBytes = totalBytes,
                totalBytes = totalBytes
            )
        )
        return Result.success(Unit)
    }

    private suspend fun verifyRebootAndSync(
        context: Context,
        repository: DeviceRepository,
        uid: String,
        bleDevice: BluetoothDevice,
        onProgress: (LegacyOtaProgress) -> Unit
    ): String {
        onProgress(LegacyOtaProgress(status = "正在确认设备重启结果...", progress = 1f))
        val probe = awaitRebootToApp(context, bleDevice, timeoutMs = 12000L)
        return when (probe.state) {
            DeviceState.APP -> {
                repository.clearDeviceVersionInfo(uid)
                if (probe.detectedProtocol == DetectedAdvProtocol.V2_LATEST) {
                    repository.updateProtocolVersion(uid, YuiTagProtocol.PROTOCOL_VERSION_V2)
                }
                "固件升级成功，设备已重启进入正常模式"
            }
            DeviceState.OTA -> {
                throw IllegalStateException("固件已传输，但设备仍停留在升级模式，请重试或断电重启")
            }
            DeviceState.UNKNOWN -> {
                repository.clearDeviceVersionInfo(uid)
                "固件传输完成，设备正在重启，请稍后返回主页确认"
            }
        }
    }

    private fun bluetoothAdapter(context: Context): BluetoothAdapter? =
        (context.applicationContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    @SuppressLint("MissingPermission")
    private suspend fun detectDeviceState(
        context: Context,
        device: BluetoothDevice,
        timeoutMs: Long = SCAN_TIMEOUT_MS
    ): ScanProbeResult {
        val scanner = bluetoothAdapter(context)?.bluetoothLeScanner ?: return ScanProbeResult(DeviceState.UNKNOWN)
        val deferred = CompletableDeferred<ScanProbeResult>()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (result.device.address != device.address) return
                val name = result.scanRecord?.deviceName
                val mfrData = result.scanRecord?.getManufacturerSpecificData(YuiTagProtocol.COMPANY_ID)
                val detectedProto = mfrData?.let { detectProtocolFromManufacturerData(it)?.protocol }
                val probe = when {
                    name == "YuiTag-OTA" -> ScanProbeResult(DeviceState.OTA, DetectedAdvProtocol.BOOTLOADER_OTA)
                    (name != null && name != "YuiTag-OTA") || mfrData != null ->
                        ScanProbeResult(DeviceState.APP, detectedProto)
                    else -> null
                }
                if (probe != null && !deferred.isCompleted) {
                    deferred.complete(probe)
                }
            }

            override fun onScanFailed(errorCode: Int) {
                if (!deferred.isCompleted) deferred.complete(ScanProbeResult(DeviceState.UNKNOWN))
            }
        }

        try {
            scanner.startScan(null, settings, callback)
            return withTimeout(timeoutMs) { deferred.await() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return ScanProbeResult(DeviceState.UNKNOWN)
        } finally {
            try { scanner.stopScan(callback) } catch (_: Exception) {}
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun awaitRebootToApp(
        context: Context,
        device: BluetoothDevice,
        timeoutMs: Long = 12000L
    ): ScanProbeResult {
        val scanner = bluetoothAdapter(context)?.bluetoothLeScanner ?: return ScanProbeResult(DeviceState.UNKNOWN)
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        val appSeen = CompletableDeferred<Unit>()
        val lastProbe = AtomicReference(ScanProbeResult(DeviceState.UNKNOWN))

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (result.device.address != device.address) return
                val name = result.scanRecord?.deviceName
                val mfrData = result.scanRecord?.getManufacturerSpecificData(YuiTagProtocol.COMPANY_ID)
                val detectedProto = mfrData?.let { detectProtocolFromManufacturerData(it)?.protocol }
                val probe = when {
                    name == "YuiTag-OTA" -> ScanProbeResult(DeviceState.OTA, DetectedAdvProtocol.BOOTLOADER_OTA)
                    (name != null && name != "YuiTag-OTA") || mfrData != null ->
                        ScanProbeResult(DeviceState.APP, detectedProto)
                    else -> null
                }
                if (probe != null) {
                    lastProbe.set(probe)
                    if (probe.state == DeviceState.APP && !appSeen.isCompleted) {
                        appSeen.complete(Unit)
                    }
                }
            }

            override fun onScanFailed(errorCode: Int) {
                if (!appSeen.isCompleted) appSeen.complete(Unit)
            }
        }

        try {
            scanner.startScan(null, settings, callback)
            try {
                withTimeout(timeoutMs) { appSeen.await() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        } finally {
            try { scanner.stopScan(callback) } catch (_: Exception) {}
        }
        return lastProbe.get()
    }
}
