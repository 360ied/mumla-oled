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

package se.lublin.humla.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.util.Log
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import se.lublin.humla.route.RouteThread

/**
 * Owns the Bluetooth SCO (HFP) audio route for a voice session.
 *
 * SCO link bring-up is asynchronous and unreliable: the platform call
 * returns before the link exists, establishment takes seconds, and failure is
 * silent without a state callback. This manager hides that behind a small state
 * machine with a connect timeout, one retry, and automatic fallback reporting.
 *
 * Bring-up selects a `TYPE_BLUETOOTH_SCO` device from
 * `getAvailableCommunicationDevices()` with `setCommunicationDevice()` and
 * observes it via `OnCommunicationDeviceChangedListener`.
 *
 * Threading: confined to the route thread (docs/target-architecture/route.md,
 * Thread). Control calls arrive from the route controller on it, and the
 * manager's timers and device listener are delivered on it, so no two of them ever run at once. Nothing reads
 * the manager from another thread: off-thread callers use the controller's
 * published route state.
 * Confinement removes concurrency, not queued work: a platform event or
 * failure callback posted for one session can still run after `stop()` or
 * the next `start()`. The session generation drops those on delivery, so
 * `stop()` truly never callbacks; the timeout is cancelled by `stop()`
 * instead. Debug builds throw when an entry point runs off the thread.
 * Detectors: `RouteThreadConfinementTest` fails if the controller reaches
 * the link off the route thread; `BluetoothScoManagerTest` runs the
 * manager on production's thread shapes and fails if an entry point
 * accepts an off-thread call.
 *
 * AudioManager mode is deliberately NOT owned here. The route controller
 * (`RouteControl`, its `ModeHold`) is the single owner of
 * `MODE_IN_COMMUNICATION`: it holds the mode for the whole voice-route
 * duration, which covers confirmed SCO sessions. Setting it here as well
 * made the owner classify our own hold as externally owned and give up
 * its claim, stranding the mode on later media switches — so this manager
 * only selects and releases the SCO route, never the mode.
 */
class BluetoothScoManager : ScoLink {
    companion object {
        private val TAG = BluetoothScoManager::class.java.simpleName

        /** Per-attempt budget for the link to report connected before retry/fail. */
        private const val CONNECT_TIMEOUT_MS = 8000L

        /** Total bring-up attempts (initial + one retry) before reporting failure. */
        private const val MAX_ATTEMPTS = 2

        private enum class ScoState { IDLE, STARTING, ACTIVE }

        /** The grant is missing or was revoked mid-bring-up; surface a permission hint. */
        const val REASON_PERMISSION = "permission"

        /** No SCO communication device is available (none paired/connected). */
        const val REASON_NO_DEVICE = "no-device"

        /** The platform refused the device selection. */
        const val REASON_REFUSED = "refused"

        /** The link did not report connected within the attempt budget. */
        const val REASON_TIMEOUT = "timeout"

        /** Any other platform failure. */
        const val REASON_ERROR = "error"

        /**
         * Pure retry-budget decision for the connect-timeout path: another
         * bring-up attempt remains while fewer than `maxAttempts` attempts
         * have run. Refusal and no-device fail unconditionally in their
         * callers — no budget branch exists to drift. (Stack-error
         * failures go straight to `fail()` with no retry.)
         * Visible for the JVM truth-table test; not part of the production API.
         */
        @VisibleForTesting
        @JvmStatic
        fun shouldRetryBringUp(attempts: Int, maxAttempts: Int): Boolean {
            return attempts in 0 until maxAttempts
        }
    }

    private val context: Context
    private val audioManager: AudioManager
    private val listener: ScoLink.Listener

    // Thread the manager's timers and device listener run on.
    private val thread: RouteThread

    // Handler timeout becomes a cancellable child (withTimeout-style
    // delay); stop() cancels it, so cancellation is the epoch for the timer.
    private val scoScope: CoroutineScope
    // onConnectTimeout re-checks state, so a missed cancel only orphans a
    // harmless no-op timer.
    private var timeoutJob: Job? = null

    // Injected budgets (ODD-23): production uses the static defaults above;
    // a future device harness can narrow the timeout without touching the machine.
    private val connectTimeoutMs: Long
    private val maxAttempts: Int

    // Plain fields: confined to the route thread (see class note).
    private var state = ScoState.IDLE
    private var attempts = 0
    private var generation = 0
    private var routeHeld = false

    private var deviceListener: AudioManager.OnCommunicationDeviceChangedListener? = null

    // The route thread the manager is confined to; budgets default to
    // production and are narrowed by the JVM tests.
    internal constructor(
        context: Context?,
        listener: ScoLink.Listener?,
        thread: RouteThread,
        connectTimeoutMs: Long = CONNECT_TIMEOUT_MS,
        maxAttempts: Int = MAX_ATTEMPTS
    ) {
        // Nullability is explicit but the fail-fast contract is Java-identical:
        // Objects.requireNonNull returns its input type, so the Elvis throw
        // below is what actually narrows to non-null. Messages name the
        // contract (not just the value) for readable NPE reports.
        val ctx = context ?: throw NullPointerException("BluetoothScoManager context must not be null")
        val lis = listener ?: throw NullPointerException("BluetoothScoManager listener must not be null")
        require(connectTimeoutMs >= 0) { "connectTimeoutMs must be >= 0" }
        require(maxAttempts >= 1) { "maxAttempts must be >= 1" }
        this.context = ctx.applicationContext
        this.listener = lis
        this.thread = thread
        this.scoScope = CoroutineScope(SupervisorJob() + thread.dispatcher)
        this.connectTimeoutMs = connectTimeoutMs
        this.maxAttempts = maxAttempts
        val audioService = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager?
        this.audioManager = audioService ?: throw NullPointerException("AudioManager")
    }

    /**
     * Begins SCO bring-up. No-op while starting or active. Every failure —
     * including pre-flight checks — reports through a posted
     * {@link Listener#onScoFailed} (never throws), so
     * callers must not assume the link is up when this returns.
     */
    override fun start() {
        checkOnThread()
        if (state != ScoState.IDLE) {
            return
        }
        // Flip first: pre-flight failures below report through fail(), which
        // only notifies when leaving a non-IDLE state. Bump the generation
        // so callbacks posted by earlier sessions are dropped on delivery.
        // A new session never inherits a stale route hold.
        state = ScoState.STARTING
        attempts = 0
        routeHeld = false
        generation++
        if (!hasConnectPermission()) {
            fail(REASON_PERMISSION)
            return
        }
        // Bring-up IPC runs here on the route thread, never on main. (No
        // mode work here: the route controller owns MODE_IN_COMMUNICATION;
        // see class note.)
        attemptBringUp()
    }

    /**
     * Tears down the link. Idempotent and safe to call when idle; a failed
     * bring-up may still hold a requested route, so release is guarded by
     * the hold flag. Never fires listener callbacks: the generation bump
     * drops any already-posted failure on delivery. AudioManager mode is
     * owned by the route controller, never touched here (see class note).
     */
    override fun stop() {
        checkOnThread()
        cancelTimeout()
        state = ScoState.IDLE
        generation++
        teardownObservers()
        // Guarded release: a stale hold must never clear another app's
        // routing selection.
        releaseRouteIfHeld()
    }

    /** Cancels the manager scope; called once from the service teardown. */
    override fun destroy() {
        checkOnThread()
        stop()
        scoScope.cancel()
    }

    /** True when no bring-up is in progress and no link is up. */
    override fun isIdle(): Boolean {
        checkOnThread()
        return state == ScoState.IDLE
    }

    /** True only once the link has reported connected and not since dropped. */
    override fun isActive(): Boolean {
        checkOnThread()
        return state == ScoState.ACTIVE
    }

    // Debug builds throw so a wiring mistake fails fast in tests and daily
    // use; release builds log and carry on, like checkNotMainThread.
    private fun checkOnThread() {
        if (thread.isCurrent()) return
        if (se.lublin.humla.BuildConfig.DEBUG) {
            throw IllegalStateException("BluetoothScoManager used off the route thread")
        }
        Log.w(TAG, "BluetoothScoManager used off the route thread")
    }

    // Bring-up runs to completion on the route thread: nothing else runs
    // between its IPC steps (platform events and the controller's callbacks
    // are posted), so its session stays current throughout. The epoch keys
    // the work it leaves queued: listener events and the timeout.
    private fun attemptBringUp() {
        attempts++
        val failure = bringUp(generation)
        if (failure != null) {
            fail(failure)
        }
    }

    private fun isStartingEpoch(epoch: Int): Boolean {
        return state == ScoState.STARTING && epoch == generation
    }

    // Returns a REASON_* on failure, null on success.
    private fun bringUp(epoch: Int): String? {
        val sco: AudioDeviceInfo?
        try {
            sco = findScoDevice()
        } catch (e: SecurityException) {
            Log.w(TAG, "getAvailableCommunicationDevices denied", e)
            return REASON_PERMISSION
        } catch (e: Exception) {
            Log.w(TAG, "getAvailableCommunicationDevices threw", e)
            return REASON_ERROR
        }
        if (sco == null) {
            return REASON_NO_DEVICE
        }
        try {
            if (!registerDeviceListener()) {
                return REASON_ERROR
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "Device listener denied", e)
            return REASON_PERMISSION
        }
        val accepted: Boolean
        try {
            accepted = audioManager.setCommunicationDevice(sco)
        } catch (e: SecurityException) {
            Log.w(TAG, "setCommunicationDevice denied", e)
            return REASON_PERMISSION
        } catch (e: Exception) {
            Log.w(TAG, "setCommunicationDevice threw", e)
            return REASON_ERROR
        }
        if (!accepted) {
            return REASON_REFUSED
        }
        routeHeld = true
        if (isScoActiveNow()) {
            // Already on SCO (preselected route or idempotent re-request):
            // complete now instead of burning the timeout waiting for a
            // change event that will never come. The timeout stays armed as
            // fallback; setActive (or stop) removes it. Posted, so the
            // epoch check drops it if stop() or a newer start() runs first.
            armTimeout(epoch)
            scoScope.launch {
                if (isStartingEpoch(epoch) && isScoActiveNow()) {
                    setActive()
                } else {
                    Log.i(TAG, "Dropping stale SCO fast-path activation")
                }
            }
            return null
        }
        armTimeout(epoch)
        return null
    }

    // Whether SCO audio is currently routed, independent of the state
    // machine. Fail-closed false: doubt falls through to event-driven setup.
    private fun isScoActiveNow(): Boolean = try {
        audioManager.communicationDevice?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
    } catch (e: Exception) {
        false
    }

    // Null-element guard stays despite the @NonNull element type: an OEM
    // HAL may return nulls, which must stay fail-closed, not warn away.
    @Suppress("SENSELESS_COMPARISON")
    private fun findScoDevice(): AudioDeviceInfo? {
        // Explicitly nullable: the framework annotates this @NonNull, but a
        // null return from an OEM HAL must stay fail-closed, not warn away.
        val devices: List<AudioDeviceInfo>? = audioManager.availableCommunicationDevices
        if (devices == null) {
            return null
        }
        for (device in devices) {
            if (device != null && device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                return device
            }
        }
        return null
    }

    /**
     * Whether an SCO-capable device is currently available for bring-up,
     * without starting anything. Used by the route controller's device
     * arrival path as a fallback when the added array carries no SCO entry
     * itself (A2DP-first stagger, HALs that surface SCO only in the
     * availability query). Fail-closed false on any error: doubt falls
     * through to event-driven setup, never to a blind bring-up attempt.
     */
    override fun isScoDeviceAvailable(): Boolean {
        checkOnThread()
        return try {
            findScoDevice() != null
        } catch (e: Exception) {
            false
        }
    }

    private fun onDeviceChanged(device: AudioDeviceInfo?, epoch: Int) {
        checkOnThread()
        if (epoch != generation) {
            // Queued callback from a torn-down session: a newer start() owns
            // the route now and this stale event must not move the machine.
            return
        }
        val scoNow = device != null && device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        if (state == ScoState.STARTING && scoNow) {
            setActive()
        } else if (state == ScoState.ACTIVE && !scoNow) {
            dropActiveLink()
        }
        // A system move to a non-SCO device mid-bring-up is left to burn the
        // attempt timeout: selections flap transiently during routing, and
        // failing fast here would turn every blip into a fallback.
    }

    private fun onConnectTimeout(epoch: Int) {
        checkOnThread()
        if (state != ScoState.STARTING || epoch != generation) {
            return
        }
        if (!shouldRetryBringUp(attempts, maxAttempts)) {
            fail(REASON_TIMEOUT)
            return
        }
        Log.i(TAG, "SCO bring-up attempt timed out, retrying")
        // Clear observers and any half-requested route before re-attempting.
        // Reusing the same generation is safe: the teardown drops every
        // in-flight callback registration, so the first attempt has no live
        // observer left to be mistaken for the retry's.
        teardownObservers()
        releaseRouteIfHeld()
        attemptBringUp()
    }

    private fun setActive() {
        if (state != ScoState.STARTING) {
            return
        }
        state = ScoState.ACTIVE
        cancelTimeout()
        Log.i(TAG, "Bluetooth SCO connected")
        // Direct call after the flip preserves connected-then-callback
        // ordering; the controller re-posts it to its own scope.
        try {
            listener.onScoConnected()
        } catch (e: Exception) {
            Log.w(TAG, "SCO connected listener threw", e)
        }
    }

    private fun dropActiveLink() {
        if (state != ScoState.ACTIVE) {
            return
        }
        state = ScoState.IDLE
        cancelTimeout()
        teardownObservers()
        releaseRouteIfHeld()
        Log.i(TAG, "Bluetooth SCO disconnected")
        // Direct call after the flip; see setActive.
        try {
            listener.onScoDisconnected()
        } catch (e: Exception) {
            Log.w(TAG, "SCO disconnected listener threw", e)
        }
    }

    private fun fail(reason: String?) {
        if (state == ScoState.IDLE) {
            return
        }
        state = ScoState.IDLE
        cancelTimeout()
        teardownObservers()
        releaseRouteIfHeld()
        val generationCopy = generation
        Log.w(TAG, "Bluetooth SCO failed: $reason")
        // Always posted: a failure can surface inside the controller's own
        // start() call, which must return before it hears about it. The
        // generation check drops delivery when stop() or a newer start() has
        // since moved on, honoring stop()'s never-callbacks contract.
        scoScope.launch {
            if (generationCopy == generation) {
                try {
                    listener.onScoFailed(reason)
                } catch (e: Exception) {
                    Log.w(TAG, "SCO failure listener threw", e)
                }
            } else {
                Log.i(TAG, "Dropping stale SCO failure callback: " + reason)
            }
        }
    }

    // Releases only when this session holds a route request, so a teardown
    // that follows a completed fail()/drop() cannot clear another app's
    // routing selection. A failed release keeps the hold for the next try.
    private fun releaseRouteIfHeld() {
        if (!routeHeld) {
            return
        }
        if (releaseRoute()) {
            routeHeld = false
        }
    }

    private fun releaseRoute(): Boolean {
        return try {
            audioManager.clearCommunicationDevice()
            true
        } catch (e: Exception) {
            Log.w(TAG, "SCO route release threw", e)
            false
        }
    }
    // Arms this attempt's timeout, replacing any earlier one. stop(),
    // fail(), setActive() and dropActiveLink() cancel it; onConnectTimeout
    // still re-checks the epoch, so a timer that escapes a cancel is a no-op.
    private fun armTimeout(epoch: Int) {
        timeoutJob?.cancel()
        timeoutJob = scoScope.launch {
            delay(connectTimeoutMs)
            onConnectTimeout(epoch)
        }
    }

    private fun cancelTimeout() {
        timeoutJob?.cancel()
        timeoutJob = null
    }

    private fun hasConnectPermission(): Boolean {
        return context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
    }

    // Idempotent. Returns false when registration threw, in which case
    // bring-up must fail fast: without an observer nothing can ever report
    // the link connected.
    private fun registerDeviceListener(): Boolean {
        if (deviceListener != null) {
            return true
        }
        val epoch = generation
        val listenerObj = AudioManager.OnCommunicationDeviceChangedListener { device ->
            onDeviceChanged(device, epoch)
        }
        deviceListener = listenerObj
        try {
            audioManager.addOnCommunicationDeviceChangedListener(thread.executor, listenerObj)
        } catch (e: SecurityException) {
            Log.w(TAG, "addOnCommunicationDeviceChangedListener denied", e)
            deviceListener = null
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "addOnCommunicationDeviceChangedListener threw", e)
            deviceListener = null
            return false
        }
        return true
    }

    /** Unregisters the device listener; idempotent. */
    private fun teardownObservers() {
        val current = deviceListener ?: return
        deviceListener = null
        try {
            audioManager.removeOnCommunicationDeviceChangedListener(current)
        } catch (e: Exception) {
            Log.w(TAG, "Device listener removal threw", e)
        }
    }
}
