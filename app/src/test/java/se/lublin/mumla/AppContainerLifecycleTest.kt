/*
 * Copyright (C) 2026 Brian Zhu
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package se.lublin.mumla

import android.content.Context
import android.content.Intent
import android.os.Looper
import java.time.Duration
import kotlin.reflect.KClass
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager
import se.lublin.humla.Constants
import se.lublin.humla.client.ClientError
import se.lublin.humla.client.ClientState
import se.lublin.humla.client.FakeConnector
import se.lublin.humla.client.FakeWire
import se.lublin.humla.client.reject
import se.lublin.humla.client.syncSequence
import se.lublin.humla.client.testTarget
import se.lublin.humla.client.userState
import se.lublin.humla.net.HumlaTCPMessageType
import se.lublin.humla.route.RouteState
import se.lublin.humla.voice.EngineNative
import se.lublin.mumla.app.MumlaApplication
import se.lublin.mumla.db.MumlaRoomDatabase
import se.lublin.mumla.service.ConnectionService
import se.lublin.mumla.service.NotificationActionReceiver

/**
 * Executable check of the step-7 service rule: the container and its runtime
 * are built once per process, the UI's connect path starts ConnectionService
 * at the first visible attempt, and the service lives exactly while the
 * connection does. Nothing binds to it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = AppContainerLifecycleTest.TestApplication::class, sdk = [34])
class AppContainerLifecycleTest {

    /**
     * Real-time budget for every wait below. The client and the app scope run
     * on real dispatchers beside Robolectric's looper, so the loops are
     * wall-clock bounded, and 5 s expires on a loaded machine: the R8 release
     * build running alongside once failed
     * `aConnectThatFailsBeforeConnectingLeavesNoRunningService` under it. The
     * bound only has to catch a hang, so it is generous.
     */
    private val WAIT_BUDGET_MS = 30_000L

    class TestApplication : MumlaApplication() {
        /** Paused: the connect-path waiter runs only when the test runs it. */
        val waiterDispatcher = StandardTestDispatcher()

        override fun createContainer(): AppContainer =
            AppContainer(
                this,
                engineFactory = { FakeEngineNative() },
                connector = FakeConnector(),
                appScopeDispatcher = waiterDispatcher,
            )
    }

    /** No native library under Robolectric; every entry is a no-op. */
    private class FakeEngineNative : EngineNative {
        override fun setFormat(udpFormat: Int) = Unit
        override fun setPolicy(
            muted: IntArray?, known: IntArray?, gains: FloatArray?, transmitAllowed: Boolean,
            pttPressed: Boolean, voiceTarget: Int, bitrate: Int, framesPerPacket: Int,
        ) = Unit
        override fun setSettings(
            inputMode: Int, vadMax: Float, vadMin: Float, amplitudeBoost: Float,
            adaptiveLeveler: Boolean, halfDuplex: Boolean,
        ) = Unit
        override fun setVoiceRoute(udp: Boolean) = Unit
        override fun setRnnoiseModel(model: ByteArray?): Boolean = true
        override fun setKeys(key: ByteArray?, eiv: ByteArray?, div: ByteArray?): Boolean = true
        override fun setDecryptIv(div: ByteArray?): Boolean = true
        override fun getEncryptIv(): ByteArray? = null
        override fun start(host: String, port: Int): Boolean = true
        override fun stop() = Unit
        override fun reset() = Unit
        override fun sendPing(timestampMicros: Long): Boolean = true
        override fun captureFrame(pcm: ShortArray?, offset: Int, length: Int) = Unit
        override fun queueTunnelled(packet: ByteArray?): Boolean = true
        override fun removeUser(session: Int) = Unit
        override fun render(out: ShortArray?, offset: Int, length: Int): Int = 0
        override fun openStreams(inputPreset: Int, usage: Int): LongArray? = longArrayOf(1L, 1L)
        override fun startStreams(): Boolean = true
        override fun stopStreams() = Unit
        override fun closeStreams() = Unit
        override fun getStats(): IntArray? = null
        override fun destroy() = Unit
    }

    private fun app(): TestApplication = RuntimeEnvironment.getApplication() as TestApplication

    private fun container(): AppContainer = app().container

    private fun idle() = Shadows.shadowOf(Looper.getMainLooper()).idle()

    private fun factory(): FakeConnector = container().connector as FakeConnector

    private fun newTransport(): FakeWire = FakeWire().also {
        synchronized(factory().wires) { factory().wires.addLast(it) }
    }

    /** Lets the paused app scope run (the connect-path waiter). */
    private fun runWaiter() = app().waiterDispatcher.scheduler.runCurrent()

    /** Waits for the connect path's started-service intent without consuming it. */
    private fun awaitServiceIntent(): Intent = runBlocking {
        withTimeout(WAIT_BUDGET_MS) {
            while (Shadows.shadowOf(app()).peekNextStartedService() == null) {
                runWaiter()
                idle()
                delay(10)
            }
            Shadows.shadowOf(app()).nextStartedService
                ?: throw AssertionError("no started service")
        }
    }

    private fun <T : ClientState> awaitState(kind: KClass<T>): T = runBlocking {
        withTimeout(WAIT_BUDGET_MS) {
            var value = container().runtime.call.state.value
            while (!kind.isInstance(value)) {
                idle()
                delay(10)
                value = container().runtime.call.state.value
            }
            @Suppress("UNCHECKED_CAST")
            value as T
        }
    }

    /** Starts ConnectionService the way the foreground start would. */
    private fun startService(intent: Intent): ServiceController<ConnectionService> =
        Robolectric.buildService(ConnectionService::class.java, intent).create().startCommand(0, 0)

    /** Connect through the container path and start the service it asked for. */
    private fun connectAndStartService(transport: FakeWire): ServiceController<ConnectionService> {
        idle()
        container().connect(testTarget())
        awaitState(ClientState.Connecting::class)
        runWaiter()
        val intent = awaitServiceIntent()
        assertEquals(ConnectionService::class.java.name, intent.component?.className)
        val controller = startService(intent)
        idle()
        return controller
    }

    @After fun closeRuntime() {
        // Every Robolectric container registers one process network callback;
        // release it so tests do not accumulate callbacks.
        container().runtime.close()
    }

    @Test fun runtimeKeepsAndReleasesItsNetworkCallback() {
        val runtime = container().runtime
        assertTrue(runtime.networkCallbackRegistered)
        runtime.close()
        assertFalse(runtime.networkCallbackRegistered)
        runtime.close()
        assertFalse(runtime.networkCallbackRegistered)
    }

    @Test fun processSingletonsAreShared() {
        val app = app()
        val companion = AppContainer.Companion
        val create = AppContainer.Companion::class.java.getDeclaredMethod(
            "createSettingsStore", Context::class.java,
        )
        create.isAccessible = true
        val first = create.invoke(companion, app)
        assertSame(first, create.invoke(companion, app))
        assertSame(first, app.container.settingsStore)
        assertSame(MumlaRoomDatabase.create(app), MumlaRoomDatabase.create(app))
    }

    @Test fun rejectedVoiceSettingsKeepThePreviousValueAndTheFlowAlive(): Unit = runBlocking {
        val container = container()
        val before = container.voiceSettings.value
        container.settingsRepository.edit { it.copy(inputBitrate = 0) }
        withTimeout(WAIT_BUDGET_MS) {
            while (container.settingsRepository.state.value.snapshot.inputBitrate != 0) {
                runWaiter()
                delay(10)
            }
        }
        repeat(5) {
            runWaiter()
            delay(10)
        }
        assertEquals(before, container.voiceSettings.value)
        // A rejected snapshot must not kill the flow: a later valid write
        // still reaches voiceSettings without another container rebuild.
        container.settingsRepository.edit { it.copy(inputBitrate = 48000) }
        withTimeout(WAIT_BUDGET_MS) {
            while (container.voiceSettings.value.targetBitrate != 48000) {
                runWaiter()
                delay(10)
            }
        }
        assertEquals(48000, container.voiceSettings.value.targetBitrate)
    }

    @Test
    fun voiceSettingsScalePreferencesAndFallBackOnCorruptFrames(): Unit = runBlocking {
        val container = container()
        container.settingsRepository.edit {
            it.copy(vadThreshold = 50, inputVolume = 80, audioPerPacket = "fast")
        }
        withTimeout(WAIT_BUDGET_MS) {
            while (container.voiceSettings.value.vadMax != 0.50f) {
                runWaiter()
                delay(10)
            }
        }
        assertEquals(0.50f, container.voiceSettings.value.vadMax, 0.0001f)
        assertEquals(0.80f, container.voiceSettings.value.amplitudeBoost, 0.0001f)
        assertEquals(
            Constants.DEFAULT_FRAMES_PER_PACKET,
            container.voiceSettings.value.targetFramesPerPacket,
        )
    }

    @Test
    fun connectStartsTheServiceAndTheSessionConnectsWithoutABinding(): Unit = runBlocking {
        val transport = newTransport()
        val controller = connectAndStartService(transport)
        val shadow = Shadows.shadowOf(controller.get())
        assertTrue(
            "the service must post the connection notification at once",
            shadow.isLastForegroundNotificationAttached(),
        )

        for (message in syncSequence()) {
            transport.deliver(message)
        }
        awaitState(ClientState.Connected::class)
        idle()
        assertTrue("the service stays in the foreground", shadow.isLastForegroundNotificationAttached())
        assertTrue(
            "nothing binds a service",
            Shadows.shadowOf(app()).boundServiceConnections.isEmpty(),
        )

        // A semantic event reaches the process-lifetime features without any
        // service instance being bound.
        transport.deliver(
            HumlaTCPMessageType.UserState, userState(3, "carol", 0),
        )
        withTimeout(WAIT_BUDGET_MS) {
            while (container().chatLog.messages.value.isEmpty()) {
                idle()
                delay(10)
            }
        }
        assertTrue(
            container().chatLog.messages.value.any { "carol" in it.body },
        )

        container().runtime.call.disconnect()
        awaitState(ClientState.Idle::class)
        idle()
        controller.destroy()
    }

    @Test
    fun idleStopsTheServiceAndRemovesTheNotification(): Unit = runBlocking {
        val transport = newTransport()
        val controller = connectAndStartService(transport)
        for (message in syncSequence()) {
            transport.deliver(message)
        }
        awaitState(ClientState.Connected::class)
        idle()

        container().runtime.call.disconnect()
        awaitState(ClientState.Idle::class)
        idle()
        val shadow = Shadows.shadowOf(controller.get())
        assertTrue("the notification goes", shadow.isForegroundStopped())
        assertTrue("the service stops itself", shadow.isStoppedBySelf())
        controller.destroy()
    }

    @Test
    fun aRepeatedStartStillStopsCleanly(): Unit = runBlocking {
        val transport = newTransport()
        val controller = connectAndStartService(transport)
        // A later connect asks the already-running service to start again.
        val scopeField = ConnectionService::class.java.getDeclaredField("scope").apply { isAccessible = true }
        val firstScope = scopeField.get(controller.get())
        controller.startCommand(0, 0)
        idle()
        val shadow = Shadows.shadowOf(controller.get())
        assertTrue(shadow.isLastForegroundNotificationAttached())
        // One collector per instance: the scope and its single child survive.
        assertSame(firstScope, scopeField.get(controller.get()))
        val job = (firstScope as kotlinx.coroutines.CoroutineScope).coroutineContext[kotlinx.coroutines.Job]!!
        assertEquals(1, job.children.count())

        for (message in syncSequence()) {
            transport.deliver(message)
        }
        awaitState(ClientState.Connected::class)
        container().runtime.call.disconnect()
        awaitState(ClientState.Idle::class)
        idle()
        assertTrue(shadow.isForegroundStopped())
        assertTrue(shadow.isStoppedBySelf())
        controller.destroy()
    }

    @Test
    fun failedStopsTheServiceAndRemovesTheNotification(): Unit = runBlocking {
        val transport = newTransport()
        val controller = connectAndStartService(transport)
        transport.deliver(HumlaTCPMessageType.Reject, reject())
        awaitState(ClientState.Failed::class)
        idle()
        val shadow = Shadows.shadowOf(controller.get())
        assertTrue("the notification goes", shadow.isForegroundStopped())
        assertTrue("the service stops itself", shadow.isStoppedBySelf())
        controller.destroy()
    }

    @Test
    fun aConnectThatFailsBeforeConnectingLeavesNoRunningService(): Unit = runBlocking {
        // A trust failure arrives without a session. The waiter is still
        // paused, so it observes only the Failed state: it must start nothing.
        factory().throwOnConnect = se.lublin.humla.net.ConnectException(
            se.lublin.humla.client.trustError(),
        )
        idle()
        container().connect(testTarget())
        awaitState(ClientState.Failed::class)
        runWaiter()
        idle()
        assertEquals(
            "a waiter that only observed the failure must start no service",
            null,
            Shadows.shadowOf(app()).peekNextStartedService(),
        )
    }

    @Test
    fun aLaterConnectCancelsAnEarlierWaiter(): Unit = runBlocking {
        idle()
        container().connect(testTarget())
        container().connect(testTarget())
        awaitState(ClientState.Connecting::class)
        runWaiter()
        idle()
        // Exactly one start request: the first waiter was replaced.
        assertEquals(1, Shadows.shadowOf(app()).allStartedServices.size)
    }

    @Test
    fun theWaiterDecisionIsPinned() {
        val failed = ClientState.Failed(testTarget(), ClientError.Connection("boom", null))
        assertEquals(ServiceStart.START, serviceStartDecision(ClientState.Connecting(testTarget(), 0), null))
        assertEquals(ServiceStart.START, serviceStartDecision(ClientState.Reconnecting(
            testTarget(), 1, 0L, ClientError.Connection("boom", null), null,
        ), null))
        assertEquals(ServiceStart.START, serviceStartDecision(
            ClientState.Connected(testTarget()),
            null,
        ))
        assertEquals(ServiceStart.WAIT, serviceStartDecision(ClientState.Idle, null))
        // A Failed that predates the call is stale: keep waiting.
        assertEquals(ServiceStart.WAIT, serviceStartDecision(failed, failed))
        // Any other Failed: the attempt died before Connecting was seen.
        assertEquals(ServiceStart.SKIP, serviceStartDecision(failed, null))
    }

    @Test
    fun destroyingTheServiceWhileConnectedDisconnectsTheClient(): Unit = runBlocking {
        val transport = newTransport()
        val controller = connectAndStartService(transport)
        for (message in syncSequence()) {
            transport.deliver(message)
        }
        awaitState(ClientState.Connected::class)
        idle()

        controller.destroy()
        awaitState(ClientState.Idle::class)
    }

    @Test
    fun aSecondConnectSharesTheRuntimeAndTheRouteStillAnswers(): Unit = runBlocking {
        val first = newTransport()
        val firstController = connectAndStartService(first)
        for (message in syncSequence()) {
            first.deliver(message)
        }
        awaitState(ClientState.Connected::class)
        withTimeout(WAIT_BUDGET_MS) {
            while (container().runtime.routeState.value is RouteState.Idle) {
                idle()
                delay(10)
            }
        }
        container().runtime.call.disconnect()
        awaitState(ClientState.Idle::class)
        idle()
        firstController.destroy()

        // The process-lifetime route thread is still alive after the service
        // is gone: the process-lifetime answer is not a closed route.
        container().runtime.retrySco()
        idle()
        assertEquals(RouteState.Idle, container().runtime.routeState.value)

        val runtime = container().runtime
        val client = runtime.call
        val second = newTransport()
        val secondController = connectAndStartService(second)
        assertSame("a second connect gets the same runtime", runtime, container().runtime)
        assertSame("a second connect gets the same client", client, container().runtime.call)
        for (message in syncSequence()) {
            second.deliver(message)
        }
        awaitState(ClientState.Connected::class)
        withTimeout(WAIT_BUDGET_MS) {
            while (container().runtime.routeState.value is RouteState.Idle) {
                idle()
                delay(10)
            }
        }
        container().runtime.call.disconnect()
        awaitState(ClientState.Idle::class)
        withTimeout(WAIT_BUDGET_MS) {
            while (container().runtime.routeState.value !is RouteState.Idle) {
                idle()
                delay(10)
            }
        }
        idle()
        secondController.destroy()
    }

    @Test
    fun anIdleServiceStopsItself(): Unit = runBlocking {
        // The service posts first (Android's five-second rule) and the state
        // collector stops it at once when nothing is connecting.
        val intent = Intent(app(), ConnectionService::class.java)
        val controller = startService(intent)
        idle()
        val shadow = Shadows.shadowOf(controller.get())
        // The post happened before the stop: Android's five-second rule holds
        // even for a start that finds nothing to do.
        assertEquals(1, shadow.lastForegroundNotificationId)
        assertTrue(shadow.isStoppedBySelf())
        assertTrue(shadow.isForegroundStopped())
        controller.destroy()
    }

    @Test
    fun aNotificationRebuildKeepsTheConnectingGraceWindow(): Unit = runBlocking {
        // A settings change rebuilds the notification; that must not restart
        // the 15 s wake-lock window, which only a client.state move sets.
        val transport = newTransport()
        val controller = connectAndStartService(transport)
        val lock = ShadowPowerManager.getLatestWakeLock()
        assertTrue("connecting holds the lock", lock.isHeld)

        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
        val before = container().connectionNotification.notification.value
        val showUserCount = container().settingsRepository.state.value.snapshot.showUserCount
        container().settingsRepository.edit { it.copy(showUserCount = !showUserCount) }
        withTimeout(WAIT_BUDGET_MS) {
            while (container().connectionNotification.notification.value === before) {
                runWaiter()
                idle()
                delay(10)
            }
        }
        idle()
        assertTrue(container().runtime.call.state.value is ClientState.Connecting)
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(6))

        assertFalse("the window ran from the Connecting transition", lock.isHeld)
        controller.destroy()
    }

    @Test
    fun theDisconnectActionEndsTheAttempt(): Unit = runBlocking {
        val controller = connectAndStartService(newTransport())
        container().onNotificationAction(NotificationActionReceiver.ACTION_DISCONNECT)
        awaitState(ClientState.Idle::class)
        idle()
        controller.destroy()
    }
}
