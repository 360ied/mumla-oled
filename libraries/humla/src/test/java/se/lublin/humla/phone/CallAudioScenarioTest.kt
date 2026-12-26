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
import kotlin.random.Random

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

    @Test fun speakerCall() = scenario { startCall(); settled(); endCall(); settled(MODE_LEAK, REQUEST_LEAK) }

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
        endCall(); settled(MODE_LEAK)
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

    @Test fun phoneCallInterruptsSpeakerCall() = scenario {
        startCall(); settled()
        phone.startCellCall(); settle(); phone.endCellCall(); settled()
        endCall(); settled(MODE_LEAK, REQUEST_LEAK)
    }

    /** A declined or missed call: two route changes within the reopen window. */
    @Test fun shortPhoneCallInterruptsSpeakerCall() = scenario {
        startCall(); settled()
        phone.startCellCall(); advance(2_000); phone.endCellCall(); settled(VOICE_LOST)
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
        phone.startCellCall(); settle(); phone.endCellCall(); settled(SCO_NOT_RESTORED)
    }

    @Test fun callStartedWhileAnotherAppHoldsTheMode() = scenario {
        phone.startOtherAppCall()
        startCall(); settle()
        phone.endOtherAppCall(); settled(MODE_NOT_CLAIMED)
    }

    /** Seeded random sessions; reports the shortest failing one per problem. */
    @Test fun randomSessions() {
        val worst = sortedMapOf<String, Pair<Int, String>>()
        val counts = mutableMapOf<String, Int>()
        for (seed in 1..RUNS) {
            val random = Random(seed)
            val r = PhoneRig(RoutePreferences(random.nextBoolean(), random.nextBoolean(), false)).also { rig = it }
            r.phone.scoWorks = random.nextInt(4) != 0
            r.phone.disconnectDelayMs = random.nextLong(800)
            // Half the sessions have no phone call, so the open phone-call
            // defects cannot hide anything there.
            val phoneCalls = seed % 2 == 0
            val known = if (phoneCalls) LEAKS + PHONE_CALL_DEFECTS else LEAKS
            steps@ for (step in 1..12) {
                when (random.nextInt(if (phoneCalls) 9 else 8)) {
                    0, 1 -> if (r.inCall) r.endCall() else r.startCall()
                    2 -> r.setPrefs { it.copy(bluetoothSco = !it.bluetoothSco) }
                    3 -> r.setPrefs { it.copy(earpiece = !it.earpiece, speakerMedia = false) }
                    4 -> if (!r.prefs.value.earpiece) r.setPrefs { it.copy(speakerMedia = !it.speakerMedia) }
                    5 -> if (r.phone.headsetConnected) r.phone.disconnectHeadset()
                        else r.phone.connectHeadset(random.nextBoolean(), random.nextLong(7_000))
                    6 -> if (r.phone.wiredConnected) r.phone.unplugWired() else r.phone.plugWired()
                    7 -> r.advance(random.nextLong(10_000))
                    8 -> if (r.phone.callElsewhere) r.phone.endCellCall() else r.phone.startCellCall()
                }
                if (random.nextInt(3) != 0) { r.advance(random.nextLong(1_500)); continue }
                r.settle()
                if (r.phone.callElsewhere) continue
                val problems = r.problems().filterNot { p -> known.any(p::endsWith) }
                for (p in problems) {
                    counts.merge(p, 1, Int::plus)
                    if (r.phone.trace.size < (worst[p]?.first ?: Int.MAX_VALUE)) {
                        worst[p] = r.phone.trace.size to "seed $seed: ${r.phone.describe()}\n" + r.phone.trace.joinToString("\n")
                    }
                }
                if (problems.isNotEmpty()) break@steps
            }
            r.close()
        }
        assertEquals("", worst.entries.joinToString("\n\n") { "## ${it.key} (${counts[it.key]} of $RUNS)\n${it.value.second}" })
    }

    private companion object {
        const val RUNS = 300

        // Open defects this suite found; see the scenarios that name them.
        const val MODE_LEAK = "audio mode still held after the call"
        const val REQUEST_LEAK = "output request still held after the call"
        const val SCO_NOT_RESTORED = "heard on A2DP, expected SCO"
        const val MODE_NOT_CLAIMED = "call mode held=false but voice usage=true"
        const val VOICE_LOST = "in a call without voice streams"
        val LEAKS = setOf(MODE_LEAK, REQUEST_LEAK)
        val PHONE_CALL_DEFECTS = setOf("expected SCO", MODE_NOT_CLAIMED, VOICE_LOST)
    }
}
