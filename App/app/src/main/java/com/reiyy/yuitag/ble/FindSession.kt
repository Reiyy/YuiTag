package com.reiyy.yuitag.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * YuiTag 单设备 GATT 长连接会话。
 *
 * 职责：
 *  1. 持有 gatt / cmdChar / paramChar / aesKey；
 *  2. 通过 opMutex 串行化 GATT 读写，维护连接级 ConnNonce 与单调递增 Seq 防重放；
 *  3. 统一承载 DIS、PARAM 读写与控制指令，支持空闲心跳保活与物理断开等待。
 */
class FindSession(
    val gatt: BluetoothGatt,
    private val cmdChar: BluetoothGattCharacteristic?,
    private val paramChar: BluetoothGattCharacteristic?,
    private val aesKey: ByteArray?,
    val negotiatedMtu: Int = 23
) : BleConnectionManager.ManagedSession {
    companion object {
        private const val TAG = "FindSession"
        private const val HEARTBEAT_CHECK_INTERVAL_MS = 15_000L
        private const val HEARTBEAT_IDLE_THRESHOLD_MS = 45_000L
    }

    private val opMutex = Mutex()
    private val opTokenGen = AtomicInteger(0)
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // 单连接防重放状态：仅在 opMutex 持锁期间读取与递进，断连后清零
    private var connNonce: ByteArray? = null
    private var nextSeqVal: Int = 1

    private var heartbeatJob: Job? = null
    private var heartbeatScope: CoroutineScope? = null
    @Volatile
    private var disconnectRequested = false
    @Volatile
    private var physicallyDisconnected = false

    // 最近一次向设备发送任何指令/参数帧的时间戳，用于空闲保活判定
    @Volatile
    private var lastTxTimeMs: Long = System.currentTimeMillis()

    /** 会话是否已请求断开或已物理断开（供会话复用方判定可用性） */
    override val isDisconnected: Boolean get() = disconnectRequested || physicallyDisconnected

    var onRssiRead: ((Int) -> Unit)? = null
    var onCommandNotify: ((Int) -> Unit)? = null

    // 断线监听（可注册多个，由连接管理方在断线时统一通知）
    private val disconnectLock = Any()
    private val disconnectListeners = mutableListOf<() -> Unit>()

    // await 写入的挂起等待器（同一通道同一时刻仅允许一个挂起）
    private var pendingCmdAwait: CompletableDeferred<ByteArray?>? = null
    private var pendingCmdWriteAwait: Pair<Int, CompletableDeferred<Int>>? = null
    @Volatile
    private var expectedCmdSeq: Int? = null

    private var pendingParamAwait: CompletableDeferred<ByteArray?>? = null
    private var pendingParamWriteAwait: Pair<Int, CompletableDeferred<Int>>? = null
    @Volatile
    private var expectedParamSeq: Int? = null

    // 读特征值等待器（串行队列保证同时仅一个读，按预期特征 UUID 校验防串包）
    private var readAwait: CompletableDeferred<ByteArray?>? = null
    @Volatile
    private var expectedReadUuid: UUID? = null
    // 物理断开信号（单次完成，供并发等待方唤醒）
    private val disconnectDeferred = CompletableDeferred<Unit>()

    init {
        if (aesKey != null) {
            ensureHeartbeatRunning()
        }
    }

    override fun addDisconnectListener(listener: () -> Unit) {
        val alreadyDisconnected = synchronized(disconnectLock) {
            if (physicallyDisconnected) {
                true
            } else {
                disconnectListeners.add(listener)
                false
            }
        }
        if (alreadyDisconnected) {
            listener()
        }
    }

    fun removeDisconnectListener(listener: () -> Unit) {
        synchronized(disconnectLock) {
            disconnectListeners.remove(listener)
        }
    }

    /** BLE 协议栈报告断开（外部断开或主动断开后的回调）时调用 */
    fun notifyDisconnected() {
        val listeners = synchronized(disconnectLock) {
            if (physicallyDisconnected) return
            physicallyDisconnected = true
            val copy = disconnectListeners.toList()
            disconnectListeners.clear()
            copy
        }
        heartbeatJob?.cancel()
        heartbeatJob = null
        connNonce = null
        nextSeqVal = 1
        sessionScope.cancel()
        listeners.forEach { it() }
        completePendingAwaits()
        disconnectDeferred.complete(Unit)
    }

    private fun completePendingAwaits() {
        pendingCmdAwait?.let { if (it.isActive) it.complete(null) }
        pendingCmdAwait = null
        pendingCmdWriteAwait?.second?.let { if (it.isActive) it.complete(BluetoothGatt.GATT_FAILURE) }
        pendingCmdWriteAwait = null
        expectedCmdSeq = null
        pendingParamAwait?.let { if (it.isActive) it.complete(null) }
        pendingParamAwait = null
        pendingParamWriteAwait?.second?.let { if (it.isActive) it.complete(BluetoothGatt.GATT_FAILURE) }
        pendingParamWriteAwait = null
        expectedParamSeq = null
        readAwait?.let { if (it.isActive) it.complete(null) }
        readAwait = null
        expectedReadUuid = null
    }

    private fun ensureHeartbeatRunning() {
        if (disconnectRequested || physicallyDisconnected) return
        if (heartbeatJob?.isActive == true) return
        heartbeatJob = sessionScope.launch {
            while (isActive && !disconnectRequested && !physicallyDisconnected) {
                delay(HEARTBEAT_CHECK_INTERVAL_MS)
                // 仅当距最近一次业务写操作超过 45s 时才补发保活包，减少空口唤醒与功耗
                if (System.currentTimeMillis() - lastTxTimeMs >= HEARTBEAT_IDLE_THRESHOLD_MS) {
                    sendHeartbeat()
                }
            }
        }
    }

    fun startHeartbeat(scope: CoroutineScope, immediateFirst: Boolean = false) {
        heartbeatScope = scope
        ensureHeartbeatRunning()
        // 复用会话场景：会话可能已接近固件心跳超时，首包立即发出
        if (immediateFirst) {
            sessionScope.launch { sendHeartbeat() }
        }
    }

    fun stopHeartbeat() {
        // 心跳随会话断开统一停止
    }

    private suspend fun sendHeartbeat() {
        val key = aesKey ?: return
        if (disconnectRequested || physicallyDisconnected) return
        // 当前正有 GATT 读写占用通道时跳过本次心跳（活跃写操作同样刷新固件心跳与 lastTxTimeMs）
        if (!opMutex.tryLock()) return
        try {
            val nonce = ensureConnNonceLocked() ?: return
            val seq = nextSeqVal
            nextSeqVal++
            val frame = CryptoUtils.buildHeartbeatFrame(key, seq.toByte(), nonce)
            if (!writeCmdNoReplyAwaitLocked(frame)) {
                FileLog.w(TAG, "空闲心跳发送未确认")
            }
        } finally {
            opMutex.unlock()
        }
    }

    @SuppressLint("MissingPermission")
    fun readRssi() {
        try { gatt.readRemoteRssi() } catch (_: Exception) {}
    }

    /** 挂起发送响铃指令并等待固件通知确认 */
    suspend fun sendRingAwait(enable: Boolean, timeoutMs: Long = 2500L): Boolean {
        val key = aesKey ?: return false
        return sendEncryptedCmdAwait(timeoutMs) { seq, nonce ->
            CryptoUtils.buildCommandFrame(
                YuiTagProtocol.CMD_ID_RING,
                if (enable) YuiTagProtocol.CMD_ACTION_ON else YuiTagProtocol.CMD_ACTION_OFF,
                key,
                seq,
                nonce
            )
        }
    }

    /** 挂起发送查找模式开关指令并等待固件通知确认 */
    suspend fun sendFindModeAwait(enable: Boolean, timeoutMs: Long = 2500L): Boolean {
        val key = aesKey ?: return false
        return sendEncryptedCmdAwait(timeoutMs) { seq, nonce ->
            CryptoUtils.buildCommandFrame(
                YuiTagProtocol.CMD_ID_FIND_MODE,
                if (enable) YuiTagProtocol.CMD_ACTION_ON else YuiTagProtocol.CMD_ACTION_OFF,
                key,
                seq,
                nonce
            )
        }
    }

    /** CMD 通知：校验统一信封 (Seq, Status, OptionalPayload...) 并完成挂起请求 */
    fun handleCommandNotify(value: ByteArray) {
        val status = YuiTagProtocol.extractStatus(value)
        val respSeq = YuiTagProtocol.extractSeq(value)
        val expSeq = expectedCmdSeq
        if (expSeq != null) {
            if (value.size < 2 || respSeq != expSeq) {
                FileLog.w(TAG, "忽略不匹配 CMD 通知: 期望Seq=$expSeq actualLen=${value.size} 实际Seq=$respSeq status=0x${status.toString(16)}")
                return
            }
            onCommandNotify?.invoke(status)
            pendingCmdAwait?.let { d ->
                pendingCmdAwait = null
                expectedCmdSeq = null
                if (d.isActive) d.complete(value)
            }
            return
        }
        if (value.size >= 2) {
            onCommandNotify?.invoke(status)
        }
    }

    /** PARAM 通知：校验 (Seq, Status, OptionalPayload...) 完成挂起写入 */
    fun handleParamNotify(value: ByteArray) {
        val status = YuiTagProtocol.extractStatus(value)
        val respSeq = YuiTagProtocol.extractSeq(value)
        val expSeq = expectedParamSeq
        if (expSeq != null) {
            if (value.size < 2 || respSeq != expSeq) {
                FileLog.w(TAG, "忽略不匹配 PARAM 通知: 期望Seq=$expSeq actualLen=${value.size} 实际Seq=$respSeq status=0x${status.toString(16)}")
                return
            }
            pendingParamAwait?.let { d ->
                pendingParamAwait = null
                expectedParamSeq = null
                if (d.isActive) d.complete(value)
            }
        }
    }

    /** CMD / PARAM 特征值写入回调路由（由 gatt 回调转发，用于确认底层 ATT 事务完成以释放 mDeviceBusy） */
    fun handleCharacteristicWrite(ch: BluetoothGattCharacteristic, status: Int) {
        when (ch.uuid) {
            cmdChar?.uuid -> {
                pendingCmdWriteAwait?.let { pair ->
                    pendingCmdWriteAwait = null
                    if (pair.second.isActive) pair.second.complete(status)
                }
            }
            paramChar?.uuid -> {
                pendingParamWriteAwait?.let { pair ->
                    pendingParamWriteAwait = null
                    if (pair.second.isActive) pair.second.complete(status)
                }
            }
        }
    }

    /** 读特征值响应路由（由 gatt 回调转发，校验 UUID 防止取消残留回调串包） */
    fun handleRead(uuid: UUID, value: ByteArray?, status: Int) {
        val expected = expectedReadUuid
        if (expected == null || expected != uuid) {
            FileLog.w(TAG, "忽略不匹配的读特征回调: expected=$expected actual=$uuid status=$status")
            return
        }
        val d = readAwait
        readAwait = null
        expectedReadUuid = null
        if (d != null && d.isActive) {
            d.complete(if (status == BluetoothGatt.GATT_SUCCESS) value else null)
        }
    }

    /** 无应答 CMD 写入（仅 opMutex 持锁期间调用，用于空闲保活） */
    @SuppressLint("MissingPermission")
    private suspend fun writeCmdNoReplyAwaitLocked(data: ByteArray, timeoutMs: Long = 2000L): Boolean {
        val ch = cmdChar ?: return false
        if (disconnectRequested || physicallyDisconnected) return false
        if (pendingCmdAwait != null || pendingCmdWriteAwait != null) return false
        val token = opTokenGen.incrementAndGet()
        val writeDeferred = CompletableDeferred<Int>()
        pendingCmdWriteAwait = token to writeDeferred
        expectedCmdSeq = null
        return try {
            ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            ch.value = data
            if (!gatt.writeCharacteristic(ch)) {
                return false
            }
            val writeStatus = withTimeout(timeoutMs) { writeDeferred.await() }
            val ok = writeStatus == BluetoothGatt.GATT_SUCCESS
            if (ok) lastTxTimeMs = System.currentTimeMillis()
            ok
        } catch (_: TimeoutCancellationException) {
            false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        } finally {
            if (pendingCmdWriteAwait?.first == token) {
                pendingCmdWriteAwait = null
            }
        }
    }

    /** 发起一次 CMD_GET_NONCE 握手并重置本周期序号为 1（必须在 opMutex 内调用） */
    private suspend fun requestConnNonceLocked(timeoutMs: Long = 4000L): ByteArray? {
        if (disconnectRequested || physicallyDisconnected) return null
        connNonce = null
        nextSeqVal = 1
        val req = CryptoUtils.buildGetNonceFrame()
        for (attempt in 0..1) {
            if (disconnectRequested || physicallyDisconnected) return null
            val resp = writeCmdRawAwaitLocked(req, expectedSeq = 0, timeoutMs = timeoutMs)
            val parsed = CryptoUtils.parseGetNonceResponse(resp)
            if (parsed != null) {
                connNonce = parsed
                nextSeqVal = 1
                FileLog.d(TAG, "获取连接级 ConnNonce 成功")
                return parsed
            }
            if (attempt == 0) delay(50L)
        }
        FileLog.w(TAG, "获取连接级 ConnNonce 失败")
        return null
    }

    /** 确保当前连接存在有效的 ConnNonce 且序号未耗尽（1..255）；耗尽时自动轮换 ConnNonce */
    private suspend fun ensureConnNonceLocked(): ByteArray? {
        val current = connNonce
        if (current != null && nextSeqVal in 1..255) {
            return current
        }
        return requestConnNonceLocked()
    }

    /** 在 opMutex 内确保 ConnNonce、分配严格递增 Seq、构建并发送 CMD 加密帧 */
    private suspend fun sendEncryptedCmdAwaitResponse(
        timeoutMs: Long = 8000L,
        build: (seq: Byte, nonce: ByteArray) -> ByteArray
    ): ByteArray? = opMutex.withLock {
        if (disconnectRequested || physicallyDisconnected) return@withLock null
        val nonce = ensureConnNonceLocked() ?: return@withLock null
        val seq = nextSeqVal
        nextSeqVal++
        val frame = build(seq.toByte(), nonce)
        val minLen = YuiTagProtocol.V2_OVERHEAD_LEN + YuiTagProtocol.FRAME_PLAIN_MIN_LEN
        val maxLen = YuiTagProtocol.V2_OVERHEAD_LEN + YuiTagProtocol.CMD_DECRYPT_BUF_MAX_LEN
        if (frame.size < minLen || frame.size > maxLen) {
            nextSeqVal = seq
            FileLog.w(TAG, "sendEncryptedCmdAwait rejected: invalid V2 len=${frame.size} (expected $minLen..$maxLen)")
            return@withLock null
        }
        val resp = writeCmdRawAwaitLocked(frame, expectedSeq = seq, timeoutMs = timeoutMs)
        if (resp != null && YuiTagProtocol.extractStatus(resp) == YuiTagProtocol.STATUS_AUTH_ERROR) {
            FileLog.w(TAG, "CMD 认证校验错误 (status=0x0D)，清理 ConnNonce 以备下次自动重新握手")
            connNonce = null
            nextSeqVal = 1
        }
        resp
    }

    private suspend fun sendEncryptedCmdAwait(
        timeoutMs: Long = 8000L,
        build: (seq: Byte, nonce: ByteArray) -> ByteArray
    ): Boolean = sendEncryptedCmdAwaitResponse(timeoutMs, build)?.let { YuiTagProtocol.isNotificationSuccess(it) } == true

    /** 在 opMutex 内确保 ConnNonce、分配严格递增 Seq、构建并发送 PARAM 加密帧 */
    private suspend fun sendEncryptedParamAwait(
        timeoutMs: Long = 8000L,
        build: (seq: Byte, nonce: ByteArray) -> ByteArray
    ): Boolean = opMutex.withLock {
        if (disconnectRequested || physicallyDisconnected) return@withLock false
        val nonce = ensureConnNonceLocked() ?: return@withLock false
        val seq = nextSeqVal
        nextSeqVal++
        val frame = build(seq.toByte(), nonce)
        val minLen = YuiTagProtocol.V2_OVERHEAD_LEN + YuiTagProtocol.FRAME_PLAIN_MIN_LEN
        val maxLen = YuiTagProtocol.V2_OVERHEAD_LEN + YuiTagProtocol.PARAM_DECRYPT_BUF_MAX_LEN
        if (frame.size < minLen || frame.size > maxLen) {
            nextSeqVal = seq
            FileLog.w(TAG, "sendEncryptedParamAwait rejected: invalid V2 len=${frame.size} (expected $minLen..$maxLen)")
            return@withLock false
        }
        val resp = writeParamRawAwaitLocked(frame, expectedSeq = seq, timeoutMs = timeoutMs)
        if (resp != null && YuiTagProtocol.extractStatus(resp) == YuiTagProtocol.STATUS_AUTH_ERROR) {
            FileLog.w(TAG, "PARAM 认证校验错误 (status=0x0D)，清理 ConnNonce 以备下次自动重新握手")
            connNonce = null
            nextSeqVal = 1
        }
        resp != null && YuiTagProtocol.isNotificationSuccess(resp)
    }

    @SuppressLint("MissingPermission")
    private suspend fun writeCharWithNotifyAwaitLocked(
        ch: BluetoothGattCharacteristic?,
        data: ByteArray,
        expectedSeq: Int,
        timeoutMs: Long,
        isCmd: Boolean
    ): ByteArray? {
        if (ch == null || disconnectRequested || physicallyDisconnected) return null
        val activeAwait = if (isCmd) (pendingCmdAwait != null || pendingCmdWriteAwait != null)
                          else (pendingParamAwait != null || pendingParamWriteAwait != null)
        if (activeAwait) return null

        val token = opTokenGen.incrementAndGet()
        val notifyDeferred = CompletableDeferred<ByteArray?>()
        val writeDeferred = CompletableDeferred<Int>()
        if (isCmd) {
            pendingCmdAwait = notifyDeferred
            pendingCmdWriteAwait = token to writeDeferred
            expectedCmdSeq = expectedSeq
        } else {
            pendingParamAwait = notifyDeferred
            pendingParamWriteAwait = token to writeDeferred
            expectedParamSeq = expectedSeq
        }
        return try {
            ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            ch.value = data
            var started = false
            for (attempt in 0..2) {
                if (disconnectRequested || physicallyDisconnected) return null
                if (gatt.writeCharacteristic(ch)) {
                    started = true
                    break
                }
                if (attempt < 2) delay(30L)
            }
            if (!started) {
                return null
            }
            withTimeout(timeoutMs) {
                val writeStatus = writeDeferred.await()
                if (writeStatus != BluetoothGatt.GATT_SUCCESS) {
                    return@withTimeout null
                }
                lastTxTimeMs = System.currentTimeMillis()
                notifyDeferred.await()
            }
        } catch (_: TimeoutCancellationException) {
            null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            if (isCmd) {
                if (pendingCmdWriteAwait?.first == token) pendingCmdWriteAwait = null
                if (pendingCmdAwait === notifyDeferred) {
                    pendingCmdAwait = null
                    expectedCmdSeq = null
                }
            } else {
                if (pendingParamWriteAwait?.first == token) pendingParamWriteAwait = null
                if (pendingParamAwait === notifyDeferred) {
                    pendingParamAwait = null
                    expectedParamSeq = null
                }
            }
        }
    }

    private suspend fun writeCmdRawAwaitLocked(data: ByteArray, expectedSeq: Int, timeoutMs: Long): ByteArray? =
        writeCharWithNotifyAwaitLocked(cmdChar, data, expectedSeq, timeoutMs, isCmd = true)

    private suspend fun writeParamRawAwaitLocked(data: ByteArray, expectedSeq: Int, timeoutMs: Long): ByteArray? =
        writeCharWithNotifyAwaitLocked(paramChar, data, expectedSeq, timeoutMs, isCmd = false)

    // --- 读取操作（复用既有连接） ---

    /** 读取单特征值（串行队列保护，失败/超时返回 null；瞬态 mDeviceBusy 短重试） */
    @SuppressLint("MissingPermission")
    private suspend fun readCharLocked(ch: BluetoothGattCharacteristic): ByteArray? {
        if (disconnectRequested || physicallyDisconnected) return null
        val deferred = CompletableDeferred<ByteArray?>()
        readAwait = deferred
        expectedReadUuid = ch.uuid
        return try {
            var started = false
            for (attempt in 0..3) {
                if (disconnectRequested || physicallyDisconnected) return null
                if (gatt.readCharacteristic(ch)) {
                    started = true
                    break
                }
                if (attempt < 3) delay(40L)
            }
            if (!started) {
                return null
            }
            withTimeout(8000L) { deferred.await() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            if (readAwait === deferred) {
                readAwait = null
                expectedReadUuid = null
            }
        }
    }

    /** 读取设备信息（DIS 0x180A + GAS 0x1800），复用既有连接，整体 10s 超时 */
    suspend fun readDisInfo(deviceNameFallback: String = ""): Result<YuiTagProtocol.DeviceDisInfo> =
        opMutex.withLock {
            val values = mutableMapOf<UUID, String>()
            val disChars = mutableListOf<BluetoothGattCharacteristic>()
            gatt.getService(YuiTagProtocol.GAS_SERVICE_UUID.uuid)?.getCharacteristic(YuiTagProtocol.DEVICE_NAME_UUID)?.let { disChars.add(it) }
            gatt.getService(YuiTagProtocol.DIS_SERVICE_UUID.uuid)?.let { dis ->
                dis.getCharacteristic(YuiTagProtocol.MODEL_UUID)?.let { disChars.add(it) }
                dis.getCharacteristic(YuiTagProtocol.SERIAL_UUID)?.let { disChars.add(it) }
                dis.getCharacteristic(YuiTagProtocol.FW_REV_UUID)?.let { disChars.add(it) }
                dis.getCharacteristic(YuiTagProtocol.HW_REV_UUID)?.let { disChars.add(it) }
                dis.getCharacteristic(YuiTagProtocol.SW_REV_UUID)?.let { disChars.add(it) }
                dis.getCharacteristic(YuiTagProtocol.MANUF_UUID)?.let { disChars.add(it) }
            }
            try {
                withTimeout(10_000L) {
                    for (ch in disChars) {
                        readCharLocked(ch)?.let { values[ch.uuid] = String(it).trim() }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 整体超时则返回已读取的部分数据
            }
            Result.success(YuiTagProtocol.DeviceDisInfo(
                deviceName = values[YuiTagProtocol.DEVICE_NAME_UUID] ?: deviceNameFallback,
                modelNumber = values[YuiTagProtocol.MODEL_UUID] ?: "",
                serialNumber = values[YuiTagProtocol.SERIAL_UUID] ?: "",
                firmwareVersion = values[YuiTagProtocol.FW_REV_UUID] ?: "",
                hardwareVersion = values[YuiTagProtocol.HW_REV_UUID] ?: "",
                manufacturer = values[YuiTagProtocol.MANUF_UUID] ?: "",
                coreVersion = values[YuiTagProtocol.SW_REV_UUID] ?: ""
            ))
        }

    /** 读取参数配置（PARAM 0xAA46，仅当设备名为空时回退读取 GAS 0x2A00），复用既有连接，整体 8s 超时 */
    suspend fun readParamConfig(): Result<YuiTagProtocol.DeviceParamInfo> = opMutex.withLock {
        try {
            withTimeout(8000L) {
                suspend fun readGasDeviceName(): String {
                    val gas = gatt.getService(YuiTagProtocol.GAS_SERVICE_UUID.uuid)
                        ?.getCharacteristic(YuiTagProtocol.DEVICE_NAME_UUID)
                        ?: return ""
                    return readCharLocked(gas)?.let { String(it).trim() } ?: ""
                }

                val ch = paramChar
                if (ch == null) {
                    Result.success(YuiTagProtocol.DeviceParamInfo(broadcastName = readGasDeviceName()))
                } else {
                    val raw = readCharLocked(ch)
                    if (raw == null) {
                        Result.failure(Exception("PARAM 读取失败"))
                    } else {
                        val parsed = YuiTagProtocol.parseParamConfig(raw)
                        if (parsed.broadcastName.isNotEmpty()) {
                            Result.success(parsed)
                        } else {
                            Result.success(parsed.copy(broadcastName = readGasDeviceName()))
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Result.failure(Exception("PARAM 读取超时"))
        }
    }

    // --- 命令写入操作（复用既有连接） ---

    suspend fun sendUnbind(): Boolean {
        val key = aesKey ?: return false
        return sendEncryptedCmdAwait { seq, nonce -> CryptoUtils.buildUnbindFrame(key, seq, nonce) }
    }

    suspend fun writeName(name: String): Boolean {
        val key = aesKey ?: return false
        return sendEncryptedParamAwait { seq, nonce -> CryptoUtils.buildNameWriteFrame(name, key, seq, nonce) }
    }

    suspend fun writeAdvInterval(intervalMs: Int, isFindMode: Boolean): Boolean {
        val key = aesKey ?: return false
        return sendEncryptedParamAwait { seq, nonce ->
            if (isFindMode) {
                CryptoUtils.buildFindIntervalWriteFrame(intervalMs, key, seq, nonce)
            } else {
                CryptoUtils.buildIntervalWriteFrame(intervalMs, key, seq, nonce)
            }
        }
    }

    suspend fun writeFindMyEnable(enabled: Boolean): Boolean {
        val key = aesKey ?: return false
        return sendEncryptedParamAwait { seq, nonce -> CryptoUtils.buildFindMyEnableFrame(enabled, key, seq, nonce) }
    }

    suspend fun timeSync(unixTime: Long): Boolean {
        val key = aesKey ?: return false
        return sendEncryptedCmdAwait { seq, nonce -> CryptoUtils.buildFindMyTimeSyncFrame(unixTime, key, seq, nonce) }
    }

    /** 查询 Find My 状态：写 CMD 帧，在同一 CMD 通道接收带 Seq 的统一响应 */
    suspend fun getFindMyStatus(): YuiTagProtocol.FindMyStatus? {
        val key = aesKey ?: return null
        if (disconnectRequested || physicallyDisconnected) return null
        val resp = sendEncryptedCmdAwaitResponse { seq, nonce ->
            CryptoUtils.buildFindMyStatusFrame(key, seq, nonce)
        } ?: return null
        return CryptoUtils.parseFindMyStatusResponse(resp)
    }

    /** 触发实时电量检测并在 CMD 统一响应中获取百分比（0..100，失败返回 null） */
    suspend fun queryBattery(): Int? {
        val key = aesKey ?: return null
        if (disconnectRequested || physicallyDisconnected) return null
        val resp = sendEncryptedCmdAwaitResponse { seq, nonce ->
            CryptoUtils.buildBatteryRequestFrame(key, seq, nonce)
        } ?: return null
        if (resp.size < 3 || !YuiTagProtocol.isNotificationSuccess(resp)) return null
        return resp[2].toInt() and 0xFF
    }

    suspend fun writePeriodConfig(periodIndex: Int): Boolean {
        val key = aesKey ?: return false
        return sendEncryptedParamAwait { seq, nonce ->
            CryptoUtils.buildFindMyPeriodConfigFrame(periodIndex, key, seq, nonce)
        }
    }

    suspend fun writeTxPower(txPowerDbm: Int): Boolean {
        val key = aesKey ?: return false
        return sendEncryptedParamAwait { seq, nonce ->
            CryptoUtils.buildTxPowerConfigFrame(txPowerDbm, key, seq, nonce)
        }
    }

    suspend fun writeFindMyTxPower(txPowerDbm: Int): Boolean {
        val key = aesKey ?: return false
        return sendEncryptedParamAwait { seq, nonce ->
            CryptoUtils.buildFindMyTxPowerConfigFrame(txPowerDbm, key, seq, nonce)
        }
    }

    suspend fun writeFindMyAdvInterval(intervalMs: Int): Boolean {
        val key = aesKey ?: return false
        return sendEncryptedParamAwait { seq, nonce ->
            CryptoUtils.buildFindMyIntervalConfigFrame(intervalMs, key, seq, nonce)
        }
    }

    /** 批量写入 PARAM (0x70 TLV)，超出 MTU/缓冲上限时自动分片串行下发。 */
    suspend fun writeBatchParams(items: List<Pair<Byte, ByteArray>>): Boolean {
        if (items.isEmpty()) return true
        val key = aesKey ?: return false
        val maxFrameBytes = minOf(
            (negotiatedMtu - 3).coerceAtLeast(20),
            YuiTagProtocol.V2_OVERHEAD_LEN + YuiTagProtocol.PARAM_DECRYPT_BUF_MAX_LEN
        )
        // V2 固定开销 9B (Header 4B + CMD 1B + HMAC 4B)，单条 TLV 需 2 + valLen
        val maxBodyBytes = maxFrameBytes - (YuiTagProtocol.V2_OVERHEAD_LEN + 1)
        if (items.any { 2 + it.second.size > maxBodyBytes }) {
            FileLog.w(TAG, "writeBatchParams rejected: single item exceeds MTU/buffer limit (maxFrame=$maxFrameBytes)")
            return false
        }
        val chunks = mutableListOf<List<Pair<Byte, ByteArray>>>()
        val currentChunk = mutableListOf<Pair<Byte, ByteArray>>()
        var currentBodyLen = 0
        for (item in items) {
            val itemLen = 2 + item.second.size
            if (currentChunk.isNotEmpty() && currentBodyLen + itemLen > maxBodyBytes) {
                chunks.add(currentChunk.toList())
                currentChunk.clear()
                currentBodyLen = 0
            }
            currentChunk.add(item)
            currentBodyLen += itemLen
        }
        if (currentChunk.isNotEmpty()) {
            chunks.add(currentChunk)
        }
        for (chunk in chunks) {
            if (!sendEncryptedParamAwait { seq, nonce ->
                    CryptoUtils.buildBatchParamWriteFrame(chunk, key, seq, nonce)
                }) {
                return false
            }
        }
        return true
    }

    /** 同步固定密钥池至 Sparks (START -> 批量 DATA 1..4 把 -> FINISH)。 */
    suspend fun syncFixedKeys(
        keys: List<CryptoUtils.FixedFindMyKey>,
        onProgress: ((current: Int, total: Int) -> Unit)? = null
    ): Boolean {
        val key = aesKey ?: return false
        val total = keys.size
        if (total !in YuiTagProtocol.FINDMY_MIN_KEYS..YuiTagProtocol.FINDMY_MAX_KEYS) {
            FileLog.w(TAG, "syncFixedKeys rejected: total $total out of [${YuiTagProtocol.FINDMY_MIN_KEYS}, ${YuiTagProtocol.FINDMY_MAX_KEYS}]")
            return false
        }

        val maxAttPayload = minOf(
            negotiatedMtu - 3,
            YuiTagProtocol.V2_OVERHEAD_LEN + YuiTagProtocol.PARAM_DECRYPT_BUF_MAX_LEN
        ).coerceAtMost(200)
        // 批量 DATA 帧长 = Header(4B) + SubCmd(4B) + Count*28B + HMAC(4B) = 12 + Count*28
        if (maxAttPayload < 40) {
            FileLog.w(TAG, "syncFixedKeys rejected: MTU 过小 (mtu=$negotiatedMtu, maxAttPayload=$maxAttPayload < 40)")
            return false
        }
        val keysPerBatch = ((maxAttPayload - 12) / 28).coerceIn(1, 4)

        FileLog.i(TAG, "开始同步固定密钥池: 共 $total 个密钥 (mtu=$negotiatedMtu, batchSize=$keysPerBatch)")
        try { gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) } catch (_: Exception) {}

        try {
            if (!sendEncryptedParamAwait(timeoutMs = 5000L) { seq, nonce ->
                    CryptoUtils.buildKeysSyncStartFrame(total, key, seq, nonce)
                }) {
                FileLog.w(TAG, "FixedKeys sync START 失败")
                return false
            }

            var idx = 0
            while (idx < total) {
                val end = minOf(idx + keysPerBatch, total)
                val batch = keys.subList(idx, end)
                onProgress?.invoke(end, total)
                val startIdx = idx
                val batchPubKeys = batch.map { it.publicKeyX }
                if (!sendEncryptedParamAwait(timeoutMs = 5000L) { seq, nonce ->
                        CryptoUtils.buildKeysSyncBatchDataFrame(
                            startIndex = startIdx,
                            pubKeysX = batchPubKeys,
                            aesKey = key,
                            seq = seq,
                            connNonce = nonce
                        )
                    }) {
                    FileLog.w(TAG, "FixedKeys sync 批量 DATA 失败: startIndex=$idx count=${batch.size}")
                    return false
                }
                idx = end
            }

            if (!sendEncryptedParamAwait(timeoutMs = 8000L) { seq, nonce ->
                    CryptoUtils.buildKeysSyncFinishFrame(total, key, seq, nonce)
                }) {
                FileLog.w(TAG, "FixedKeys sync FINISH 失败")
                return false
            }

            FileLog.i(TAG, "固定密钥池同步成功: 共 $total 个密钥")
            return true
        } finally {
            try { gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED) } catch (_: Exception) {}
        }
    }

    // --- 断开与资源清理 ---

    /**
     * 等待 BLE 协议栈确认物理断开。
     * 由连接管理器在“断开旧会话后建新连接”前调用，替代固定 delay。
     * 返回 true 表示回调已到达；超时返回 false（由调用方决定是否 forceClose 兜底）。
     */
    override suspend fun awaitDisconnected(timeoutMs: Long): Boolean {
        if (physicallyDisconnected) return true
        return try {
            withTimeout(timeoutMs) { disconnectDeferred.await() }
            true
        } catch (_: Exception) {
            physicallyDisconnected
        }
    }

    /** 强制关闭底层 gatt（断开确认超时后的兜底） */
    @SuppressLint("MissingPermission")
    override fun forceClose() {
        disconnectRequested = true
        heartbeatJob?.cancel()
        heartbeatJob = null
        connNonce = null
        nextSeqVal = 1
        sessionScope.cancel()
        try { gatt.disconnect() } catch (_: Exception) {}
        try { gatt.close() } catch (_: Exception) {}
        notifyDisconnected()
    }

    /**
     * 主动断开：仅发起 gatt.disconnect()，不立即 close。
     * 物理断开回调到达后由 BleGattClient 回调执行 close 并触发 notifyDisconnected；
     * 若回调超时未达，由连接管理器的 forceClose() 兜底关闭。
     */
    override fun disconnect() {
        disconnectRequested = true
        heartbeatJob?.cancel()
        heartbeatJob = null
        connNonce = null
        nextSeqVal = 1
        sessionScope.cancel()
        completePendingAwaits()
        try { gatt.disconnect() } catch (_: Exception) {}
    }
}
