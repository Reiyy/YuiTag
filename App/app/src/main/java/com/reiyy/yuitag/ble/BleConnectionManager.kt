package com.reiyy.yuitag.ble

import android.bluetooth.BluetoothDevice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 蓝牙连接管理器 — 统一管理 FindSession 生命周期。
 *
 * Tag 固件仅支持单条 BLE 连接，因此：
 *  - 任何新连接建立前会先断开既有会话，并等待 BLE 协议栈确认物理断开；
 *  - 提供两类访问方式：
 *      · withSession  —— 临时操作（读配置/写配置/解绑/响铃兜底等），仅当无常驻持有且无其他并发临时操作时自动释放；
 *      · acquire/release —— 常驻持有（查找页、主页详情），支持引用计数。
 *  - 断线（外部断开或主动断开）通过 [sessionClosed] 统一广播，供各页面同步 UI 状态。
 */
class BleConnectionManager(private val gattClient: BleGattClient) {

    internal interface ManagedSession {
        val isDisconnected: Boolean
        fun addDisconnectListener(listener: () -> Unit)
        fun disconnect()
        suspend fun awaitDisconnected(timeoutMs: Long = 1500): Boolean
        fun forceClose()
    }

    /** 协调单连接槽位、常驻引用、并发临时租约与关闭等待队列。 */
    internal class SessionCoordinator<S : ManagedSession>(
        private val connector: suspend (uid: String, device: BluetoothDevice?, aesKey: ByteArray?) -> Result<S>,
        private val onSessionClosed: (String) -> Unit
    ) {
        private val leaseLock = Any()
        private val sessions = HashMap<String, S>()
        private val heldCounts = HashMap<String, Int>()
        private val activeUseCounts = HashMap<String, Int>()
        private val ephemeralSessions = HashSet<S>()
        private val closingSessions = HashMap<S, String>()
        private val findPageActiveUids = HashSet<String>()
        private val heldUids = HashSet<String>()
        private val connectMutex = Mutex()

        private fun isHeldUnlocked(uid: String): Boolean =
            heldUids.contains(uid) || (heldCounts[uid] ?: 0) > 0

        private fun liveSessionUnlocked(uid: String): S? =
            sessions[uid]?.takeIf { !it.isDisconnected }

        fun setFindPageActive(uid: String, active: Boolean) {
            synchronized(leaseLock) {
                if (active) {
                    findPageActiveUids.add(uid)
                    sessions[uid]?.let { ephemeralSessions.remove(it) }
                } else {
                    findPageActiveUids.remove(uid)
                }
            }
        }

        fun isFindPageActive(uid: String): Boolean =
            synchronized(leaseLock) { findPageActiveUids.contains(uid) }

        fun setHeld(uid: String, held: Boolean) {
            synchronized(leaseLock) {
                if (held) {
                    heldUids.add(uid)
                    sessions[uid]?.let { ephemeralSessions.remove(it) }
                } else {
                    heldUids.remove(uid)
                }
            }
        }

        fun isHeld(uid: String): Boolean =
            synchronized(leaseLock) { isHeldUnlocked(uid) }

        fun getSession(uid: String): S? =
            synchronized(leaseLock) { liveSessionUnlocked(uid) }

        fun isConnected(uid: String): Boolean = getSession(uid) != null

        internal fun activeClosingCount(): Int =
            synchronized(leaseLock) { closingSessions.size }

        suspend fun connectForFind(
            uid: String,
            device: BluetoothDevice?,
            aesKey: ByteArray?
        ): Result<S> = connectInternal(
            uid = uid,
            device = device,
            aesKey = aesKey,
            ephemeral = false,
            acquireUseLease = false,
            incrementHeld = false
        )

        suspend fun acquire(
            uid: String,
            device: BluetoothDevice?,
            aesKey: ByteArray?
        ): Result<S> = connectInternal(
            uid = uid,
            device = device,
            aesKey = aesKey,
            ephemeral = false,
            acquireUseLease = false,
            incrementHeld = true
        )

        fun release(uid: String) {
            val shouldDisconnect = synchronized(leaseLock) {
                val cur = heldCounts[uid]
                if (cur == null || cur <= 1) {
                    heldCounts.remove(uid)
                    heldUids.remove(uid)
                    true
                } else {
                    heldCounts[uid] = cur - 1
                    false
                }
            }
            if (shouldDisconnect) {
                disconnect(uid)
            }
        }

        suspend fun <T> withSession(
            uid: String,
            device: BluetoothDevice?,
            aesKey: ByteArray?,
            block: suspend (S) -> T
        ): Result<T> {
            val existing = synchronized(leaseLock) {
                liveSessionUnlocked(uid)?.also {
                    activeUseCounts[uid] = (activeUseCounts[uid] ?: 0) + 1
                }
            }
            val session = existing ?: run {
                val r = connectInternal(
                    uid = uid,
                    device = device,
                    aesKey = aesKey,
                    ephemeral = true,
                    acquireUseLease = true,
                    incrementHeld = false
                )
                if (r.isFailure) return Result.failure(r.exceptionOrNull() ?: Exception("连接失败"))
                r.getOrThrow()
            }

            return try {
                Result.success(block(session))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                val toClose: S? = synchronized(leaseLock) {
                    val remaining = (activeUseCounts[uid] ?: 1) - 1
                    if (remaining <= 0) {
                        activeUseCounts.remove(uid)
                    } else {
                        activeUseCounts[uid] = remaining
                    }
                    // 仅当会话确属临时建连、所有并发使用者都退出且未被提升为常驻持有时才释放断开
                    val shouldCloseEphemeral = remaining <= 0 &&
                        !isHeldUnlocked(uid) &&
                        !findPageActiveUids.contains(uid) &&
                        ephemeralSessions.remove(session)
                    if (shouldCloseEphemeral) {
                        if (sessions[uid] === session) {
                            sessions.remove(uid)
                        }
                        closingSessions[session] = uid
                        session
                    } else {
                        null
                    }
                }
                if (toClose != null) {
                    withContext(NonCancellable) {
                        closeDetachedSessionAndAwait(uid, toClose)
                    }
                }
            }
        }

        fun disconnect(uid: String) {
            val session = synchronized(leaseLock) {
                val removed = sessions.remove(uid)
                heldCounts.remove(uid)
                heldUids.remove(uid)
                if (removed != null) {
                    ephemeralSessions.remove(removed)
                    closingSessions[removed] = uid
                }
                removed
            } ?: return

            session.addDisconnectListener {
                synchronized(leaseLock) {
                    closingSessions.remove(session)
                }
            }
            try { session.disconnect() } catch (_: Exception) {}
            onSessionClosed(uid)
        }

        /**
         * 温和释放指定设备：清除常驻持有标记；
         * 若查找页活跃或正有 withSession 在途，则降级为临时会话待所有使用者退出后自动断开；
         * 仅在空闲无租约时立即断开，避免后台超时或切列表时掐断正在执行的读写请求。
         */
        fun disconnectIfIdle(uid: String) {
            val session = synchronized(leaseLock) {
                heldCounts.remove(uid)
                heldUids.remove(uid)
                if (findPageActiveUids.contains(uid)) {
                    return
                }
                val live = sessions[uid] ?: return
                if ((activeUseCounts[uid] ?: 0) > 0) {
                    ephemeralSessions.add(live)
                    return
                }
                sessions.remove(uid)
                ephemeralSessions.remove(live)
                closingSessions[live] = uid
                live
            }

            session.addDisconnectListener {
                synchronized(leaseLock) {
                    closingSessions.remove(session)
                }
            }
            try { session.disconnect() } catch (_: Exception) {}
            onSessionClosed(uid)
        }

        fun disconnectAll() {
            val keys = synchronized(leaseLock) { sessions.keys.toList() }
            keys.forEach { disconnect(it) }
        }

        suspend fun disconnectAndAwait(uid: String) {
            val session = synchronized(leaseLock) {
                val removed = sessions.remove(uid)
                heldCounts.remove(uid)
                heldUids.remove(uid)
                if (removed != null) {
                    ephemeralSessions.remove(removed)
                    closingSessions[removed] = uid
                }
                removed
            }
            if (session != null) {
                closeDetachedSessionAndAwait(uid, session)
            }
            val inFlightForUid = synchronized(leaseLock) {
                closingSessions.entries.filter { it.value == uid }.map { it.key }
            }
            for (s in inFlightForUid) {
                awaitClosingSession(s)
            }
        }

        suspend fun disconnectAllAndAwait() = connectMutex.withLock {
            disconnectAllAndAwaitUnlocked()
        }

        private suspend fun connectInternal(
            uid: String,
            device: BluetoothDevice?,
            aesKey: ByteArray?,
            ephemeral: Boolean,
            acquireUseLease: Boolean,
            incrementHeld: Boolean
        ): Result<S> = connectMutex.withLock {
            synchronized(leaseLock) {
                liveSessionUnlocked(uid)?.let { existing ->
                    if (!ephemeral) {
                        ephemeralSessions.remove(existing)
                    }
                    if (incrementHeld) {
                        heldCounts[uid] = (heldCounts[uid] ?: 0) + 1
                    }
                    if (acquireUseLease) {
                        activeUseCounts[uid] = (activeUseCounts[uid] ?: 0) + 1
                    }
                    return@withLock Result.success(existing)
                }
            }

            disconnectAllAndAwaitUnlocked()

            val result = connector(uid, device, aesKey)
            result.onSuccess { session ->
                synchronized(leaseLock) {
                    if (ephemeral && !isHeldUnlocked(uid) && !findPageActiveUids.contains(uid)) {
                        ephemeralSessions.add(session)
                    } else {
                        ephemeralSessions.remove(session)
                    }
                    if (incrementHeld) {
                        heldCounts[uid] = (heldCounts[uid] ?: 0) + 1
                    }
                    if (acquireUseLease) {
                        activeUseCounts[uid] = (activeUseCounts[uid] ?: 0) + 1
                    }
                    sessions[uid] = session
                }
                session.addDisconnectListener {
                    val removedActive = synchronized(leaseLock) {
                        ephemeralSessions.remove(session)
                        closingSessions.remove(session)
                        if (sessions[uid] === session) {
                            sessions.remove(uid)
                            true
                        } else {
                            false
                        }
                    }
                    if (removedActive) {
                        onSessionClosed(uid)
                    }
                }
            }
            result
        }

        private suspend fun awaitClosingSession(session: S) {
            try {
                if (!session.awaitDisconnected(1500)) {
                    session.forceClose()
                }
            } finally {
                synchronized(leaseLock) {
                    closingSessions.remove(session)
                }
            }
        }

        private suspend fun closeDetachedSessionAndAwait(uid: String, session: S) {
            try { session.disconnect() } catch (_: Exception) {}
            awaitClosingSession(session)
            onSessionClosed(uid)
        }

        private suspend fun disconnectAllAndAwaitUnlocked() {
            val targets = synchronized(leaseLock) { sessions.keys.toList() }
            for (targetUid in targets) {
                disconnectAndAwait(targetUid)
            }
            val inFlight = synchronized(leaseLock) { closingSessions.keys.toList() }
            for (s in inFlight) {
                awaitClosingSession(s)
            }
        }
    }

    private val _sessionClosed = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val sessionClosed: SharedFlow<String> = _sessionClosed.asSharedFlow()

    private val coordinator = SessionCoordinator<FindSession>(
        connector = { _, device, aesKey ->
            val target = device ?: return@SessionCoordinator Result.failure(Exception("缺少蓝牙设备实例"))
            gattClient.connectForFind(target, aesKey)
        },
        onSessionClosed = { uid -> _sessionClosed.tryEmit(uid) }
    )

    /** 标记查找页是否正在使用该设备会话（进入查找页置位，退出查找页清除） */
    fun setFindPageActive(uid: String, active: Boolean) = coordinator.setFindPageActive(uid, active)

    fun isFindPageActive(uid: String): Boolean = coordinator.isFindPageActive(uid)

    /** 标记该设备会话是否处于常驻持有状态（如进入主页详情时置位，彻底关闭详情时清除） */
    fun setHeld(uid: String, held: Boolean) = coordinator.setHeld(uid, held)

    fun isHeld(uid: String): Boolean = coordinator.isHeld(uid)

    fun getSession(uid: String): FindSession? = coordinator.getSession(uid)

    fun isConnected(uid: String): Boolean = coordinator.isConnected(uid)

    // --- 建连与会话持有 ---

    /**
     * 建立查找连接（单连接约束：互斥建连，先断开既有会话并等待物理断开确认）。
     * 已存在同 uid 活跃会话时不会重复建连。
     */
    suspend fun connectForFind(
        uid: String,
        device: BluetoothDevice,
        aesKey: ByteArray?
    ): Result<FindSession> = coordinator.connectForFind(uid, device, aesKey)

    /**
     * 临时操作：同 uid 有活会话则复用；否则独占建连。
     * 块结束后，若会话确为本次/并发临时建连且无常驻持有及其他并发使用者，则释放断开。
     */
    suspend fun <T> withSession(
        uid: String,
        device: BluetoothDevice,
        aesKey: ByteArray?,
        block: suspend (FindSession) -> T
    ): Result<T> = coordinator.withSession(uid, device, aesKey, block)

    /** 常驻持有：引用计数 +1。已存在同 uid 活跃会话则直接复用。 */
    suspend fun acquire(
        uid: String,
        device: BluetoothDevice,
        aesKey: ByteArray?
    ): Result<FindSession> = coordinator.acquire(uid, device, aesKey)

    /** 常驻释放：引用计数 -1，归零时断开。 */
    fun release(uid: String) = coordinator.release(uid)

    // --- 断开管理 ---

    /** 断开指定设备会话（立即移除映射避免残留复用，物理断开由回调清理）。 */
    fun disconnect(uid: String) = coordinator.disconnect(uid)

    /** 温和释放：空闲立即断开；若正在执行 withSession 则降级为临时租约并在操作完成后自动断开。 */
    fun disconnectIfIdle(uid: String) = coordinator.disconnectIfIdle(uid)

    fun disconnectAll() = coordinator.disconnectAll()

    /**
     * 断开指定会话并等待物理断开确认；超时未确认则强制关闭 gatt 兜底。
     */
    suspend fun disconnectAndAwait(uid: String) = coordinator.disconnectAndAwait(uid)

    /**
     * 互斥排空所有活跃会话与在途关闭连接并等待物理断开确认。
     */
    suspend fun disconnectAllAndAwait() = coordinator.disconnectAllAndAwait()
}
