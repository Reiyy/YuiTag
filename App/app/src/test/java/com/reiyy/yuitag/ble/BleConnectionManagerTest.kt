package com.reiyy.yuitag.ble

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * BleConnectionManager.SessionCoordinator 并发租约、临时会话与断线清理单元测试
 */
class BleConnectionManagerTest {

    private class FakeManagedSession(
        private val autoCompleteDisconnect: Boolean = true
    ) : BleConnectionManager.ManagedSession {
        @Volatile
        private var disconnectReq = false
        @Volatile
        private var physicalDisc = false
        private val lock = Any()
        private val listeners = CopyOnWriteArrayList<() -> Unit>()
        private val disconnectedDeferred = CompletableDeferred<Unit>()

        @Volatile
        var disconnectCallCount = 0
        @Volatile
        var forceCloseCallCount = 0

        override val isDisconnected: Boolean
            get() = disconnectReq || physicalDisc

        override fun addDisconnectListener(listener: () -> Unit) {
            val fireNow = synchronized(lock) {
                if (physicalDisc) {
                    true
                } else {
                    listeners.add(listener)
                    false
                }
            }
            if (fireNow) listener()
        }

        override fun disconnect() {
            disconnectCallCount++
            disconnectReq = true
            if (autoCompleteDisconnect) {
                simulatePhysicalDisconnect()
            }
        }

        override suspend fun awaitDisconnected(timeoutMs: Long): Boolean {
            if (physicalDisc) return true
            return try {
                kotlinx.coroutines.withTimeout(timeoutMs) { disconnectedDeferred.await() }
                true
            } catch (_: Exception) {
                physicalDisc
            }
        }

        override fun forceClose() {
            forceCloseCallCount++
            simulatePhysicalDisconnect()
        }

        fun simulatePhysicalDisconnect() {
            val snapshot = synchronized(lock) {
                if (physicalDisc) return@synchronized emptyList()
                physicalDisc = true
                val copy = listeners.toList()
                listeners.clear()
                copy
            }
            snapshot.forEach { it() }
            disconnectedDeferred.complete(Unit)
        }
    }

    @Test
    fun overlappingWithSession_caller1FinishesFirst_closesWhenCaller2Exits() = runBlocking {
        val uid = "A1B2C3D4E5F6"
        val sessionsCreated = mutableListOf<FakeManagedSession>()
        val closedEvents = mutableListOf<String>()
        val coordinator = BleConnectionManager.SessionCoordinator<FakeManagedSession>(
            connector = { _, _, _ ->
                FakeManagedSession().also { sessionsCreated.add(it) }.let { Result.success(it) }
            },
            onSessionClosed = { closedEvents.add(it) }
        )

        val caller1Started = CompletableDeferred<Unit>()
        val caller1Release = CompletableDeferred<Unit>()
        val caller2Started = CompletableDeferred<Unit>()
        val caller2Release = CompletableDeferred<Unit>()

        val job1 = async {
            coordinator.withSession(uid, null, null) {
                caller1Started.complete(Unit)
                caller1Release.await()
                "one"
            }
        }
        caller1Started.await()

        val job2 = async {
            coordinator.withSession(uid, null, null) {
                caller2Started.complete(Unit)
                caller2Release.await()
                "two"
            }
        }
        caller2Started.await()

        assertEquals(1, sessionsCreated.size)
        val session = sessionsCreated.single()

        // 发起方（Caller 1）先退出：Caller 2 仍在使用，会话不能断开
        caller1Release.complete(Unit)
        assertEquals("one", job1.await().getOrThrow())
        assertEquals(0, session.disconnectCallCount)
        assertTrue(coordinator.isConnected(uid))
        assertNotNull(coordinator.getSession(uid))

        // 后进入方（Caller 2）最后退出：必须断开且无泄漏
        caller2Release.complete(Unit)
        assertEquals("two", job2.await().getOrThrow())
        assertEquals(1, session.disconnectCallCount)
        assertFalse(coordinator.isConnected(uid))
        assertNull(coordinator.getSession(uid))
        assertEquals(0, coordinator.activeClosingCount())
        assertEquals(listOf(uid), closedEvents)
    }

    @Test
    fun overlappingWithSession_concurrentBeforeConnect_sharesOneSessionAndClosesOnce() = runBlocking {
        val uid = "112233445566"
        val connectCalls = AtomicInteger(0)
        val connectEntered = CompletableDeferred<Unit>()
        val connectAllowFinish = CompletableDeferred<Unit>()
        val created = mutableListOf<FakeManagedSession>()

        val coordinator = BleConnectionManager.SessionCoordinator<FakeManagedSession>(
            connector = { _, _, _ ->
                if (connectCalls.incrementAndGet() == 1) {
                    connectEntered.complete(Unit)
                    connectAllowFinish.await()
                }
                FakeManagedSession().also { created.add(it) }.let { Result.success(it) }
            },
            onSessionClosed = {}
        )

        val c1Release = CompletableDeferred<Unit>()
        val c2Entered = CompletableDeferred<Unit>()
        val c2Release = CompletableDeferred<Unit>()

        val job1 = async {
            coordinator.withSession(uid, null, null) {
                c1Release.await()
                1
            }
        }
        connectEntered.await()

        // Caller 2 在 Caller 1 尚未建连完成时进入，应排队复用同一会话
        val job2 = async {
            coordinator.withSession(uid, null, null) {
                c2Entered.complete(Unit)
                c2Release.await()
                2
            }
        }
        connectAllowFinish.complete(Unit)
        c2Entered.await()

        assertEquals(1, connectCalls.get())
        val session = created.single()

        c1Release.complete(Unit)
        assertEquals(1, job1.await().getOrThrow())
        assertEquals(0, session.disconnectCallCount)

        c2Release.complete(Unit)
        assertEquals(2, job2.await().getOrThrow())
        assertEquals(1, session.disconnectCallCount)
        assertFalse(coordinator.isConnected(uid))
        assertEquals(0, coordinator.activeClosingCount())
    }

    @Test
    fun overlappingWithSession_caller2FinishesFirst_closesWhenCaller1Exits() = runBlocking {
        val uid = "AABBCCDDEEFF"
        val created = mutableListOf<FakeManagedSession>()
        val coordinator = BleConnectionManager.SessionCoordinator<FakeManagedSession>(
            connector = { _, _, _ ->
                FakeManagedSession().also { created.add(it) }.let { Result.success(it) }
            },
            onSessionClosed = {}
        )

        val c1Started = CompletableDeferred<Unit>()
        val c1Release = CompletableDeferred<Unit>()
        val c2Started = CompletableDeferred<Unit>()
        val c2Release = CompletableDeferred<Unit>()

        val job1 = async {
            coordinator.withSession(uid, null, null) {
                c1Started.complete(Unit)
                c1Release.await()
            }
        }
        c1Started.await()

        val job2 = async {
            coordinator.withSession(uid, null, null) {
                c2Started.complete(Unit)
                c2Release.await()
            }
        }
        c2Started.await()

        val session = created.single()
        c2Release.complete(Unit)
        job2.await().getOrThrow()
        assertEquals(0, session.disconnectCallCount)
        assertTrue(coordinator.isConnected(uid))

        c1Release.complete(Unit)
        job1.await().getOrThrow()
        assertEquals(1, session.disconnectCallCount)
        assertFalse(coordinator.isConnected(uid))
    }

    @Test
    fun ephemeralSession_promotedBySetHeldOrConnectForFind_staysConnectedAfterWithSession() = runBlocking {
        val uid1 = "010203040506"
        val sessions = mutableListOf<FakeManagedSession>()
        val coordinator = BleConnectionManager.SessionCoordinator<FakeManagedSession>(
            connector = { _, _, _ ->
                FakeManagedSession().also { sessions.add(it) }.let { Result.success(it) }
            },
            onSessionClosed = {}
        )

        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val job = async {
            coordinator.withSession(uid1, null, null) {
                started.complete(Unit)
                release.await()
            }
        }
        started.await()

        // 临时会话期间 UI 变为常驻持有并调用 connectForFind 升级
        coordinator.setHeld(uid1, true)
        coordinator.connectForFind(uid1, null, null).getOrThrow()

        release.complete(Unit)
        job.await().getOrThrow()

        val session = sessions.single()
        assertEquals(0, session.disconnectCallCount)
        assertTrue(coordinator.isConnected(uid1))

        coordinator.disconnectAndAwait(uid1)
        assertEquals(1, session.disconnectCallCount)
        assertFalse(coordinator.isConnected(uid1))
        assertEquals(0, coordinator.activeClosingCount())
    }

    @Test
    fun disconnect_whenAlreadyPhysicallyDisconnected_cleansClosingSessionsImmediately() = runBlocking {
        val uid = "F1E2D3C4B5A6"
        val session = FakeManagedSession(autoCompleteDisconnect = false)
        val coordinator = BleConnectionManager.SessionCoordinator<FakeManagedSession>(
            connector = { _, _, _ -> Result.success(session) },
            onSessionClosed = {}
        )

        coordinator.connectForFind(uid, null, null).getOrThrow()
        assertTrue(coordinator.isConnected(uid))

        // 模拟协议栈已先物理断开，随后上层仍调用 disconnect(uid)
        session.simulatePhysicalDisconnect()
        coordinator.disconnect(uid)

        assertEquals(0, coordinator.activeClosingCount())
        assertFalse(coordinator.isConnected(uid))
    }

    @Test
    fun disconnect_thenDisconnectAndAwait_awaitsInFlightClosingSessionAndEmitsClosedOnce() = runBlocking {
        val uid = "1234567890AB"
        val session = FakeManagedSession(autoCompleteDisconnect = false)
        val closedEvents = mutableListOf<String>()
        val coordinator = BleConnectionManager.SessionCoordinator<FakeManagedSession>(
            connector = { _, _, _ -> Result.success(session) },
            onSessionClosed = { closedEvents.add(it) }
        )

        coordinator.connectForFind(uid, null, null).getOrThrow()
        coordinator.disconnect(uid)
        assertEquals(1, coordinator.activeClosingCount())
        assertEquals(listOf(uid), closedEvents)

        val awaitJob = async { coordinator.disconnectAndAwait(uid) }
        delay(50)
        assertFalse(awaitJob.isCompleted)

        session.simulatePhysicalDisconnect()
        awaitJob.await()

        assertEquals(0, coordinator.activeClosingCount())
        assertEquals(0, session.forceCloseCallCount)
        assertEquals(listOf(uid), closedEvents)
    }

    @Test
    fun disconnect_thenDisconnectAllAndAwait_forcesCloseOnTimeoutAndDrainsClosingQueue() = runBlocking {
        val uid = "ABCDEF012345"
        val session = FakeManagedSession(autoCompleteDisconnect = false)
        val closedEvents = mutableListOf<String>()
        val coordinator = BleConnectionManager.SessionCoordinator<FakeManagedSession>(
            connector = { _, _, _ -> Result.success(session) },
            onSessionClosed = { closedEvents.add(it) }
        )

        coordinator.connectForFind(uid, null, null).getOrThrow()
        coordinator.disconnect(uid)
        assertEquals(1, coordinator.activeClosingCount())

        coordinator.disconnectAllAndAwait()

        assertEquals(1, session.forceCloseCallCount)
        assertEquals(0, coordinator.activeClosingCount())
        assertEquals(listOf(uid), closedEvents)
    }

    @Test
    fun disconnectIfIdle_whileWithSessionInFlight_defersUntilWithSessionCompletes() = runBlocking {
        val uid = "223344556677"
        val sessions = mutableListOf<FakeManagedSession>()
        val closedEvents = mutableListOf<String>()
        val coordinator = BleConnectionManager.SessionCoordinator<FakeManagedSession>(
            connector = { _, _, _ ->
                FakeManagedSession().also { sessions.add(it) }.let { Result.success(it) }
            },
            onSessionClosed = { closedEvents.add(it) }
        )

        // 先建立常驻持有连接
        coordinator.setHeld(uid, true)
        coordinator.connectForFind(uid, null, null).getOrThrow()
        val session = sessions.single()

        val inFlightStarted = CompletableDeferred<Unit>()
        val allowFinish = CompletableDeferred<Unit>()
        val job = async {
            coordinator.withSession(uid, null, null) {
                inFlightStarted.complete(Unit)
                allowFinish.await()
                "done"
            }
        }
        inFlightStarted.await()

        // 操作在途时触发 disconnectIfIdle：不得立即断连
        coordinator.disconnectIfIdle(uid)
        assertEquals(0, session.disconnectCallCount)
        assertTrue(coordinator.isConnected(uid))
        assertFalse(coordinator.isHeld(uid))

        // 操作退出后自动断连
        allowFinish.complete(Unit)
        assertEquals("done", job.await().getOrThrow())
        assertEquals(1, session.disconnectCallCount)
        assertFalse(coordinator.isConnected(uid))
        assertEquals(0, coordinator.activeClosingCount())
        assertEquals(listOf(uid), closedEvents)
    }

    @Test
    fun disconnectIfIdle_whenIdle_disconnectsImmediately() = runBlocking {
        val uid = "334455667788"
        val session = FakeManagedSession()
        val closedEvents = mutableListOf<String>()
        val coordinator = BleConnectionManager.SessionCoordinator<FakeManagedSession>(
            connector = { _, _, _ -> Result.success(session) },
            onSessionClosed = { closedEvents.add(it) }
        )

        coordinator.setHeld(uid, true)
        coordinator.connectForFind(uid, null, null).getOrThrow()

        coordinator.disconnectIfIdle(uid)

        assertEquals(1, session.disconnectCallCount)
        assertFalse(coordinator.isConnected(uid))
        assertFalse(coordinator.isHeld(uid))
        assertEquals(0, coordinator.activeClosingCount())
        assertEquals(listOf(uid), closedEvents)
    }
}
