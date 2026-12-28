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

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.lublin.humla.phone.CallAudioHuntTest.Event.*
import java.io.File
import kotlin.random.Random

/**
 * Looks for unknown call-audio bugs: random sessions of everyday events on
 * a [PhoneRig], each failure cut down to the fewest events that still show
 * it. A defect is a problem plus the events needed to cause it. A problem
 * counts as known only if it goes away without the cause or trigger of the
 * known defect, so that one bug does not hide another with the same symptom.
 *
 * The gate runs fixed seeds and fails on any defect not in [KNOWN] or
 * [SWITCHED_OFF].
 * scripts/hunt_call_audio.sh runs fresh seeds for as many sessions as asked
 * and reports everything.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [SimAudioManagerShadow::class, NoNativeShadow::class])
class CallAudioHuntTest {
    private enum class Event(val run: PhoneRig.(Long) -> Unit) {
        START({ startCall() }),
        END({ endCall() }),
        QUICK_CALL({ endCall(); startCall(); advance(it / 8); endCall() }),
        RECONNECT({ loseConnection() }),
        SCO_PREF_ON({ setPrefs { it.copy(bluetoothSco = true) } }),
        SCO_PREF_OFF({ setPrefs { it.copy(bluetoothSco = false) } }),
        EARPIECE_ON({ setPrefs { it.copy(earpiece = true, speakerMedia = false) } }),
        EARPIECE_OFF({ setPrefs { it.copy(earpiece = false) } }),
        SPEAKER_MEDIA_ON({ setPrefs { it.copy(speakerMedia = !it.earpiece) } }),
        SPEAKER_MEDIA_OFF({ setPrefs { it.copy(speakerMedia = false) } }),
        HEADSET_ON({ phone.connectHeadset(hfpFirst = it % 2 == 0L, gapMs = it) }),
        HEADSET_OFF({ if (phone.headsetConnected) phone.disconnectHeadset() }),
        SCO_BROKEN({ phone.scoWorks = false }),
        SCO_CLOSED({ phone.dropScoLink() }),
        WIRED_IN({ phone.plugWired() }),
        WIRED_OUT({ phone.unplugWired() }),
        RING({ phone.startRinging(); advance(it); phone.stopRinging() }),
        PHONE_CALL({ phone.startCellCall(); advance(it); phone.endCellCall() }),
        VOIP_CALL({ phone.startOtherAppCall(); advance(it * 4); phone.endOtherAppCall() }),
        RING_WITH_START({ if (!inCall) { phone.startRinging(); startCall(); advance(it); phone.stopRinging() } }),
        PHONE_CALL_WITH_START({ if (!inCall) { phone.startCellCall(); startCall(); advance(it * 4); phone.endCellCall() } }),
        VOIP_CALL_WITH_START({ if (!inCall) { phone.startOtherAppCall(); startCall(); advance(it * 4); phone.endOtherAppCall() } }),
        STREAMS_REFUSED({ phone.refuseStreams(it) }),
        SLOW_DISCONNECTS({ phone.disconnectDelayMs = it / 8 }),
        ;

        /**
         * The defect-relevant part: a quick call is an end. Joining during a
         * ring or another call stays apart from one that interrupts a call,
         * so those events do nothing during a call.
         */
        val cause get() = if (this == QUICK_CALL) END else this

        /** Starts a call that later events may need, so it is replaced by a start, not dropped. */
        val startsCall get() = this in setOf(QUICK_CALL, RING_WITH_START, PHONE_CALL_WITH_START, VOIP_CALL_WITH_START)

        /**
         * Sets the scene for a defect that has another trigger. An end is one
         * too: without it, later events would move into the call.
         */
        val isSetup get() = this in setOf(END, SCO_PREF_ON, EARPIECE_ON, EARPIECE_OFF, SPEAKER_MEDIA_ON, SPEAKER_MEDIA_OFF, HEADSET_ON, WIRED_IN)
    }

    /** [wait] after the event; null settles and checks. */
    private data class Step(val event: Event, val arg: Long, val wait: Long?) {
        override fun toString() = "$event($arg)" + if (wait == null) "" else " +${wait}ms"
    }

    private class Failure(val problem: String, val steps: List<Step>, val trace: String) {
        val causes = steps.map { it.event.cause }.filter { it != Event.START }.toSortedSet()
        val name = "$problem <- ${causes.joinToString("+").ifEmpty { "a plain call" }}"
    }

    private fun session(seed: Int): List<Step> {
        val random = Random(seed)
        // A third of the sessions begin with two-way Bluetooth in use, which
        // random steps alone seldom reach.
        val bluetooth = listOf(
            Step(Event.SCO_PREF_ON, 0, 0), Step(Event.HEADSET_ON, random.nextLong(3_000), null), Step(Event.START, 0, null),
        )
        return (if (seed % 3 == 0) bluetooth else emptyList()) + List(random.nextInt(3, 13)) {
            // Extra starts, so that most events happen during a call.
            val event = if (random.nextInt(4) == 0) Event.START else Event.entries.random(random)
            Step(event, random.nextLong(7_000), if (random.nextInt(3) == 0) null else random.nextLong(3_000))
        }
    }

    /** Plays [steps], with the known cause of [hidden] switched off, and returns every problem seen at a settled point. */
    private fun play(steps: List<Step>, hidden: String? = null): Map<String, String> {
        val found = linkedMapOf<String, String>()
        val rig = PhoneRig()
        rig.phone.silentOwnerLosesMode = hidden != MODE_LEAK
        rig.phone.ringtoneRestorable = hidden != RINGTONE_MODE
        rig.speakerEndsWithVoiceCall = hidden == REQUEST_LEAK
        rig.keysMayBeStale = hidden == KEYS_ON_CALL || hidden == KEYS_ON_MEDIA
        try {
            var opens = 0
            var events = 0
            for (step in steps + Step(Event.START, 0, null) + Step(Event.END, 0, null)) {
                step.event.run(rig, step.arg)
                events++
                if (step.wait != null) {
                    rig.advance(step.wait)
                    continue
                }
                rig.settle()
                val problems = rig.problems().toMutableList()
                if (rig.phone.streamOpens - opens > 4 * events) problems += "streams keep restarting"
                opens = rig.phone.streamOpens
                events = 0
                for (p in problems) found.getOrPut(p) { "${rig.phone.describe()}\n${rig.phone.trace.joinToString("\n")}" }
            }
        } finally {
            rig.close()
        }
        return found
    }

    /**
     * The trace of [problem] in [steps], or null. The defects in
     * [SWITCHED_OFF] do not show.
     */
    private fun traceOf(problem: String, steps: List<Step>): String? =
        play(steps, hidden = problem)[problem]

    /** Drops steps, then waits, while [problem] still shows. */
    private fun shrink(problem: String, from: List<Step>, fromTrace: String): Failure {
        var steps = from
        var trace = fromTrace
        fun shows(candidate: List<Step>) = traceOf(problem, candidate)?.also { trace = it } != null
        do {
            val before = steps
            for (i in steps.indices.reversed()) {
                val without = steps.filterIndexed { j, _ -> j != i }
                if (shows(without)) steps = without
            }
        } while (steps != before)
        for (i in steps.indices) {
            val settled = steps.mapIndexed { j, s -> if (j == i) s.copy(wait = null) else s }
            if (settled != steps && shows(settled)) steps = settled
        }
        return Failure(problem, steps, trace)
    }

    /**
     * [steps] without what triggers each defect that could explain [problem],
     * and the trace that still shows it; null once the problem is gone. The
     * setup stays, since other defects may need it too.
     */
    private fun unexplained(problem: String, steps: List<Step>, trace: String, defects: List<Failure>): Pair<List<Step>, String>? {
        var left = steps
        var shown = if (SWITCHED_OFF.any { it.problem == problem }) traceOf(problem, left) ?: return null else trace
        for (defect in defects) {
            if (defect.problem != problem || !left.map { it.event.cause }.containsAll(defect.causes)) continue
            if (defect.causes.isEmpty()) return null
            val triggers = defect.causes.filterNot { it.isSetup }.ifEmpty { defect.causes }
            left = left.mapNotNull {
                when {
                    it.event.cause !in triggers -> it
                    it.event.startsCall -> it.copy(event = Event.START)
                    else -> null
                }
            }
            shown = traceOf(problem, left) ?: return null
        }
        return left to shown
    }

    @Test fun knownDefectsStillShow() {
        val fixed = (SWITCHED_OFF.filterNot { it.problem in play(it.steps) } + KNOWN.filter { traceOf(it.problem, it.steps) == null })
            .map { "${it.name}: fixed, remove it" }
        assertEquals(emptyList<String>(), fixed)
    }

    @Test fun findsNoUnknownDefect() {
        val runs = System.getenv("CALL_AUDIO_HUNT_RUNS")?.toInt()
        val firstSeed = System.getenv("CALL_AUDIO_HUNT_SEED")?.toInt() ?: 1
        val smallest = sortedMapOf<String, Failure>()
        val crashed = mutableListOf<String>()
        fun report() = (crashed + smallest.values.map { "## ${it.name}\nsteps: ${it.steps}\n${it.trace}" }).joinToString("\n\n")
        fun save() {
            if (runs != null) File("build/call-audio-hunt.txt").writeText("seeds from $firstSeed, $runs sessions\n\n${report()}\n")
        }
        for (seed in firstSeed until firstSeed + (runs ?: GATE_RUNS)) {
            val steps = session(seed)
            try {
                for ((problem, trace) in play(steps)) {
                    val (left, shown) = unexplained(problem, steps, trace, KNOWN + smallest.values) ?: continue
                    val failure = shrink(problem, left, shown)
                    val old = smallest[failure.name]
                    if (old == null || failure.steps.size < old.steps.size) smallest[failure.name] = failure
                    save()
                }
            } catch (e: Exception) {
                // One broken session must not lose what the others found.
                crashed += "## session $seed crashed: $e\nsteps: $steps"
                save()
            }
        }
        save()
        if (runs == null) assertEquals("", report())
    }

    private companion object {
        const val GATE_RUNS = 200

        /** [wait] is between the events; the last one always settles. */
        fun known(problem: String, vararg events: Event, arg: Long = 2_000, wait: Long? = null) =
            Failure(problem, events.mapIndexed { i, e -> Step(e, arg, wait.takeIf { i < events.lastIndex }) }, "")

        const val MODE_LEAK = "audio mode still held after the call"
        const val REQUEST_LEAK = "speaker request still held after the call"
        const val NO_STREAMS = "in a call without voice streams"
        const val NO_CALL_MODE = "call mode held=false but voice usage=true"
        const val RINGTONE_MODE = "the app keeps the phone in ringtone mode"
        const val KEYS_ON_CALL = "volume keys on call, next call is media"
        const val KEYS_ON_MEDIA = "volume keys on media, next call is voice"

        /**
         * Open defects that [play] can switch off at their cause, as their
         * smallest repro. Leaving out their events instead would take a
         * plain call or every headset out of the session.
         */
        val SWITCHED_OFF = listOf(
            // RouteControl.releaseVoiceMode skips the release when getMode
            // already reads NORMAL because the streams closed first.
            known(MODE_LEAK),
            // VoiceEngine never takes back speakerphone at the end of a call.
            known(REQUEST_LEAK),
            // Call mode claimed while the phone rings, by joining or by moving
            // to a voice route, saves RINGTONE as the mode to restore, so
            // releasing call mode sets it.
            known(RINGTONE_MODE, RING_WITH_START, END, wait = 500),
            known(RINGTONE_MODE, RING_WITH_START, HEADSET_ON),
            known(RINGTONE_MODE, RING_WITH_START, WIRED_IN),
            known(RINGTONE_MODE, RING_WITH_START, SPEAKER_MEDIA_ON),
            known(RINGTONE_MODE, HEADSET_ON, START, SCO_PREF_ON, RING, END, arg = 400, wait = 500),
            // Device changes outside a call do not update the media route.
            known(KEYS_ON_CALL, HEADSET_ON),
            known(KEYS_ON_CALL, WIRED_IN),
            known(KEYS_ON_MEDIA, START, HEADSET_ON, END, HEADSET_OFF),
            known(KEYS_ON_MEDIA, START, WIRED_IN, END, WIRED_OUT),
            // useMediaRoute ignores that the next call will use SCO.
            known(KEYS_ON_MEDIA, SCO_PREF_ON, HEADSET_ON),
        )

        /** The other open defects, ruled out by leaving out their trigger. Remove an entry with its fix. */
        val KNOWN = listOf(
            // releaseVoiceMode skips the release while the phone rings, and ensureVoiceMode
            // forgets the hold during a phone call without giving it back.
            known(MODE_LEAK, START, HEADSET_ON, RING, wait = 180),
            known(MODE_LEAK, START, WIRED_IN, RING, wait = 200),
            known(MODE_LEAK, HEADSET_ON, RING_WITH_START, wait = 1_000),
            known(MODE_LEAK, START, PHONE_CALL, wait = 1_000),
            // Two stream disconnects within 5 s give up, and an open that
            // fails is not tried again, until the route or a device changes.
            known(NO_STREAMS, START, PHONE_CALL),
            known(NO_STREAMS, START, VOIP_CALL, arg = 1_000),
            known(NO_STREAMS, START, STREAMS_REFUSED),
            // Call mode is not claimed while someone else has it, nor later.
            known(NO_CALL_MODE, PHONE_CALL_WITH_START),
            known(NO_CALL_MODE, VOIP_CALL_WITH_START),
            // Another call takes SCO, and nothing asks for it again.
            known("heard on A2DP, expected SCO", SCO_PREF_ON, HEADSET_ON, START, PHONE_CALL),
            known("heard on A2DP, expected SCO", SCO_PREF_ON, HEADSET_ON, START, VOIP_CALL),
            known("heard on WIRED, expected SCO", SCO_PREF_ON, HEADSET_ON, WIRED_IN, START, PHONE_CALL),
            known("heard on WIRED, expected SCO", SCO_PREF_ON, HEADSET_ON, WIRED_IN, START, VOIP_CALL),
            known("heard on A2DP, expected SCO", SCO_PREF_ON, HEADSET_ON, PHONE_CALL_WITH_START),
            known("heard on A2DP, expected SCO", SCO_PREF_ON, HEADSET_ON, VOIP_CALL_WITH_START, arg = 5_000),
            known("heard on WIRED, expected SCO", SCO_PREF_ON, HEADSET_ON, WIRED_IN, PHONE_CALL_WITH_START),
            known("heard on WIRED, expected SCO", SCO_PREF_ON, HEADSET_ON, WIRED_IN, VOIP_CALL_WITH_START, arg = 5_000),
        )
    }
}
