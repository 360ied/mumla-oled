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

package se.lublin.humla.phone

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.lublin.humla.route.RoutePreferences

/** Whole-call audio routing on a simulated phone; see [PhoneRig]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [SimAudioManagerShadow::class, NoNativeShadow::class])
class CallAudioScenarioTest {
    private var rig: PhoneRig? = null

    @After fun close() { rig?.close() }

    private fun scenario(
        prefs: RoutePreferences = RoutePreferences(bluetoothSco = false, earpiece = false),
        steps: PhoneRig.() -> Unit,
    ) = PhoneRig(prefs).also { rig = it }.steps()

    /**
     * Settles, then expects exactly the [known] open defects: a new problem
     * fails, and so does a fixed one until its entry here is removed.
     */
    private fun PhoneRig.settled(vararg known: String) {
        settle()
        assertEquals(
            "${phone.describe()}\n${phone.trace.joinToString("\n")}\n",
            known.toList(), problems(),
        )
    }

    private val sco = RoutePreferences(bluetoothSco = true, earpiece = false)
    private val media = RoutePreferences(bluetoothSco = false, earpiece = false, speakerMedia = true)

    @Test fun speakerCall() = scenario { startCall(); settled(); endCall(); settled() }

    @Test fun earpieceToggledMidCall() = scenario {
        startCall(); settled()
        setPrefs { it.copy(earpiece = true) }; settled()
        setPrefs { it.copy(earpiece = false) }; settled()
    }

    @Test fun speakerCallModeToggledMidCall() = scenario {
        startCall(); settled()
        setPrefs { it.copy(speakerMedia = true) }; settled()
        setPrefs { it.copy(speakerMedia = false) }; settled()
    }

    @Test fun headsetArrivesMidCallWithEitherProfileFirst() {
        for (hfpFirst in listOf(true, false)) for (gap in listOf(0L, 1_500, 6_000)) scenario {
            startCall(); settled()
            phone.connectHeadset(hfpFirst, gap); settled()
            phone.disconnectHeadset(); settled()
            close()
        }
    }

    @Test fun twoWayBluetoothFromTheStart() = scenario(sco) {
        phone.connectHeadset(); settle()
        startCall(); settled()
        endCall(); settled()
    }

    @Test fun twoWayBluetoothToggledRepeatedly() = scenario {
        phone.connectHeadset(); settle()
        startCall(); settled()
        repeat(2) {
            setPrefs { it.copy(bluetoothSco = true) }; settled()
            setPrefs { it.copy(bluetoothSco = false) }; settled()
        }
    }

    @Test fun brokenScoFallsBack() = scenario(sco) {
        phone.scoWorks = false
        phone.connectHeadset(); settle()
        startCall(); settled()
        phone.disconnectHeadset(); settled()
    }

    @Test fun headsetLostDuringScoBringUp() = scenario(sco) {
        phone.connectHeadset(); settle()
        startCall(); advance(300)
        phone.disconnectHeadset(); settled()
    }

    @Test fun scoReturnsAfterTheHeadsetClosedIt() = scenario(sco) {
        phone.connectHeadset(); settle()
        startCall(); settled()
        phone.dropScoLink(); settled()
        phone.disconnectHeadset(); settled()
        phone.connectHeadset(); settled()
        phone.dropScoLink(); settled()
        endCall(); settle()
        startCall(); settled()
        phone.dropScoLink(); settled()
        setPrefs { it.copy(bluetoothSco = false) }; settled()
        setPrefs { it.copy(bluetoothSco = true) }; settled()
    }

    @Test fun hungUpDuringScoBringUp() {
        for (works in listOf(true, false)) scenario(sco) {
            phone.scoWorks = works
            phone.connectHeadset(); settle()
            startCall(); advance(300); endCall()
            settled()
            close()
        }
    }

    @Test fun wiredSwapOnTheMediaRoute() {
        // Before and after the 300 ms device debounce.
        for (delay in listOf(50L, 600L)) scenario(media) {
            phone.disconnectDelayMs = delay
            startCall(); settled()
            phone.plugWired(); advance(1_000); phone.unplugWired(); settled()
            phone.plugWired(); settled()
            close()
        }
    }

    @Test fun volumeKeysStayOnMediaAfterAHeadsetCall() {
        for (wired in listOf(true, false)) scenario {
            if (wired) phone.plugWired() else phone.connectHeadset()
            settle()
            startCall(); settled()
            endCall(); settled()
            close()
        }
    }

    @Test fun mediaFollowsTheLastConnectedHeadset() = scenario {
        phone.plugWired(); settle()
        startCall(); settled()
        assertEquals(SimPhone.Output.WIRED, phone.heardOn())
        phone.connectHeadset(); settled()
        assertEquals(SimPhone.Output.A2DP, phone.heardOn())
        phone.unplugWired(); phone.plugWired(); settled()
        assertEquals(SimPhone.Output.WIRED, phone.heardOn())
    }

    @Test fun phoneCallInterruptsSpeakerCall() = scenario {
        startCall(); settled()
        phone.startCellCall(); settle(); phone.endCellCall(); settled()
        endCall(); settled()
    }

    /** A declined or missed call: two route changes within the reopen window. */
    @Test fun shortPhoneCallInterruptsSpeakerCall() = scenario {
        startCall(); settled()
        phone.startCellCall(); advance(2_000); phone.endCellCall(); settled()
    }

    @Test fun headsetSwapDuringPhoneCall() = scenario {
        startCall(); settled()
        phone.startCellCall(); settle()
        phone.plugWired(); settle(); phone.unplugWired(); settle()
        phone.endCellCall(); settled()
    }

    @Test fun phoneCallInterruptsScoCall() = scenario(sco) {
        phone.connectHeadset(); settle()
        startCall(); settled()
        phone.startCellCall(); settle(); phone.endCellCall(); settled()
    }

    /** Another app took SCO, so ours is idle when the phone call ends, but the phone call's is not. */
    @Test fun phoneCallClosesScoLate() = scenario(sco) {
        phone.telecomScoCloseMs = 1_000
        phone.connectHeadset(); settle()
        startCall(); settled()
        phone.startOtherAppCall(); advance(2_000)
        phone.startCellCall(); phone.endOtherAppCall(); advance(5_000)
        phone.endCellCall(); settled()
    }

    @Test fun declinedCallRingsInTheHeadset() {
        for (closeMs in listOf(0L, 1_000)) scenario(sco) {
            phone.inBandRing = true
            phone.telecomScoCloseMs = closeMs
            phone.connectHeadset(); settle()
            startCall(); settled()
            phone.startRinging(); advance(5_000); phone.stopRinging(); settled()
            close()
        }
    }

    /** Neither a reconnect nor an unplugged headset may move the other app's call. */
    @Test fun otherAppsCallKeepsTheMode() {
        for (reconnect in listOf(true, false)) scenario {
            phone.plugWired(); settle()
            startCall(); settled()
            phone.startOtherAppCall(); advance(2_000)
            phone.unplugWired(); advance(2_000)
            if (reconnect) loseConnection()
            advance(10_000)
            phone.endOtherAppCall(); settled()
        }
    }

    @Test fun callStartedWhileAnotherAppHoldsTheMode() = scenario {
        phone.startOtherAppCall()
        startCall(); settle()
        phone.endOtherAppCall(); settled()
    }

    private companion object {
        // Open defects this suite found; see the scenarios that name them.
    }
}
