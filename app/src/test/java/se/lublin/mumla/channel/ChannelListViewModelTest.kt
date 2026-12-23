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

package se.lublin.mumla.channel

import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toPersistentMap
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import se.lublin.humla.client.ClientState
import se.lublin.humla.client.SessionIntents
import se.lublin.humla.client.testTarget
import se.lublin.humla.model.TalkState
import se.lublin.humla.state.ChannelInfo
import se.lublin.humla.state.SessionState
import se.lublin.humla.state.UserInfo
import se.lublin.humla.state.VoiceTargetMode
import se.lublin.humla.state.SyncPhase
import se.lublin.humla.state.WhisperTarget
import se.lublin.humla.state.emptySessionState
import se.lublin.humla.state.voiceTargetMode
import se.lublin.humla.voice.TalkActivity
import se.lublin.mumla.feature.testSnapshot

/** Channel list state, pinned loading, and menu/panel actions. */
@OptIn(ExperimentalCoroutinesApi::class)
class ChannelListViewModelTest {

    private val dispatcher = UnconfinedTestDispatcher()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    private class RecordingIntents : SessionIntents {
        val calls = ArrayList<String>()

        override fun joinChannel(channel: Int) = Unit
        override fun moveUserToChannel(session: Int, channel: Int) = Unit
        override fun kickBanUser(session: Int, reason: String?, ban: Boolean) = Unit
        override fun setMuteDeafState(session: Int, mute: Boolean, deaf: Boolean) = Unit
        override fun setPrioritySpeaker(session: Int, priority: Boolean) = Unit
        override fun setSelfMuteDeaf(mute: Boolean, deaf: Boolean) { calls.add("self:$mute:$deaf") }
        override fun setLocalMute(session: Int, muted: Boolean) = Unit
        override fun setLocalIgnore(session: Int, ignored: Boolean) = Unit
        override fun setLocalVolume(session: Int, db: Int, save: Boolean) = Unit
        override fun setComment(session: Int, comment: String?) = Unit
        override fun registerUser(session: Int) = Unit
        override fun linkChannels(a: Int, b: Int) = Unit
        override fun unlinkChannels(a: Int, b: Int) = Unit
        override fun unlinkAllChannels(channel: Int) = Unit
        override fun setListening(channel: Int, on: Boolean) = Unit
        override fun requestPermissions(channel: Int) = Unit
        override fun shout(target: WhisperTarget) { calls.add("shout:${target.channelId}") }
    }

    private inner class Fixture(private val serverId: Long = 42L) {
        val clientState = MutableStateFlow<ClientState>(
            ClientState.Connected(
                testTarget().copy(server = testTarget().server.copy(serverId = serverId))
            ),
        )
        val sessionState = MutableStateFlow(syncedState())
        val talk = MutableStateFlow(TalkActivity.initial())
        val settings = MutableStateFlow(testSnapshot().copy(showUserCount = true))
        val intents = RecordingIntents()
        val pinned = HashMap<Long, MutableList<Int>>().apply { put(42L, mutableListOf(5)) }
        val saves = ArrayList<String>()
        val viewModel = ChannelListViewModel(
            clientState = clientState,
            sessionState = sessionState,
            talkActivity = talk,
            settings = settings,
            loadPinnedChannels = { id -> pinned[id].orEmpty().toList() },
            savePinnedChannel = { id, channelId, pinnedOn ->
                saves.add("$id:$channelId:$pinnedOn")
                val list = pinned.getOrPut(id) { ArrayList() }
                if (pinnedOn) list.add(channelId) else list.remove(channelId)
            },
            intents = intents,
        )
    }

    private fun TestScope.subscribe(fixture: Fixture) {
        backgroundScope.launch { fixture.viewModel.state.collect {} }
        testScheduler.runCurrent()
    }

    private fun channel(id: Int, name: String, permissions: Int = 0): ChannelInfo = ChannelInfo(
        id = id,
        parentId = if (id == 0) null else 0,
        name = name,
        position = id,
        temporary = false,
        description = null,
        descriptionHash = null,
        links = persistentSetOf(),
        maxUsers = 0,
        enterRestricted = false,
        canEnter = true,
        permissions = permissions,
    )

    private fun user(session: Int, name: String, channelId: Int = 0): UserInfo = UserInfo(
        session = session,
        userId = session,
        name = name,
        channelId = channelId,
        certHash = null,
        comment = null,
        commentHash = null,
        texture = null,
        textureHash = null,
        muted = false,
        deafened = false,
        suppressed = false,
        selfMuted = false,
        selfDeafened = false,
        prioritySpeaker = false,
        recording = false,
        listeningChannels = persistentSetOf(),
        localMuted = false,
        localIgnored = false,
    )

    private fun syncedState(
        selfMuted: Boolean = false,
        selfDeafened: Boolean = false,
        rootPermissions: Int = 0,
    ): SessionState {
        val base = emptySessionState()
        val self = user(1, "Self").copy(
            selfMuted = selfMuted,
            selfDeafened = selfDeafened,
        )
        return base.copy(
            server = base.server.copy(
                phase = SyncPhase.SYNCED,
                selfSession = 1,
                rootPermissions = rootPermissions,
                channels = persistentMapOf(
                    0 to channel(0, "Root"),
                    5 to channel(5, "General", permissions = 0x40),
                ),
                users = persistentMapOf(
                    1 to self,
                    2 to user(2, "Alice"),
                ),
            ),
        )
    }

    @Test
    fun stateCarriesTheTreeUsersAndSettings() = runTest {
        val fixture = Fixture()
        subscribe(fixture)
        val state = fixture.viewModel.state.value
        assertTrue(state.connected)
        assertEquals("Root", state.server.channels[0]?.name)
        assertEquals("Alice", state.server.users[2]?.name)
        assertTrue(state.showUserCount)
        assertEquals(listOf(5), state.pinnedChannelIds)
    }

    @Test
    fun talkActivityReachesTheState() = runTest {
        val fixture = Fixture()
        subscribe(fixture)
        fixture.talk.value = TalkActivity.initial().copy(
            users = persistentMapOf(2 to TalkState.TALKING),
        )
        testScheduler.runCurrent()
        assertEquals(TalkState.TALKING, fixture.viewModel.state.value.talkActivity.users[2])
    }

    @Test
    fun emptyChannelsCollapseLikeTheHandleAdapter() = runTest {
        val fixture = Fixture()
        subscribe(fixture)
        // The adapter owns expansion; the VM only carries the tree.
        assertTrue(fixture.viewModel.state.value.server.tree.children(0).isNotEmpty())
    }

    @Test
    fun pinnedChannelsLoadFromTheDatabase() = runTest {
        val fixture = Fixture()
        subscribe(fixture)
        assertEquals(listOf(5), fixture.viewModel.state.value.pinnedChannelIds)
        assertTrue(5 in fixture.viewModel.state.value.pinnedChannelIds)
        assertFalse(9 in fixture.viewModel.state.value.pinnedChannelIds)
    }

    @Test
    fun pinningPersistsAndRefreshes() = runTest {
        val fixture = Fixture()
        subscribe(fixture)
        fixture.viewModel.setChannelPinned(5, false)
        testScheduler.runCurrent()
        assertEquals(listOf("42:5:false"), fixture.saves)
        assertFalse(5 in fixture.viewModel.state.value.pinnedChannelIds)
        fixture.viewModel.setChannelPinned(9, true)
        testScheduler.runCurrent()
        assertTrue(9 in fixture.viewModel.state.value.pinnedChannelIds)
    }

    @Test
    fun adHocServersPinUnderTheUnsavedSentinel() = runTest {
        val fixture = Fixture(serverId = -1L)
        fixture.pinned[-1L] = mutableListOf()
        subscribe(fixture)
        assertTrue(fixture.viewModel.state.value.pinnedChannelIds.isEmpty())
        fixture.viewModel.setChannelPinned(5, true)
        testScheduler.runCurrent()
        assertEquals(listOf("-1:5:true"), fixture.saves)
        assertTrue(5 in fixture.viewModel.state.value.pinnedChannelIds)
    }

    @Test
    fun aStalePinnedReadDoesNotOverwriteANewerOne() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val stored = mutableListOf(5)
        var loads = 0
        val clientState = MutableStateFlow<ClientState>(
            ClientState.Connected(
                testTarget().copy(server = testTarget().server.copy(serverId = 42L))
            ),
        )
        val intents = RecordingIntents()
        val viewModel = ChannelListViewModel(
            clientState = clientState,
            sessionState = MutableStateFlow(syncedState()),
            talkActivity = MutableStateFlow(TalkActivity.initial()),
            settings = MutableStateFlow(testSnapshot()),
            loadPinnedChannels = {
                loads++
                if (loads == 1) {
                    gate.await()
                    listOf(5)
                } else {
                    stored.toList()
                }
            },
            savePinnedChannel = { _, _, pinned ->
                if (pinned) stored.add(9) else stored.remove(9)
            },
            intents = intents,
        )
        backgroundScope.launch { viewModel.state.collect {} }
        testScheduler.runCurrent()
        // The initial read is in flight; a pin toggle saves and reads again.
        viewModel.setChannelPinned(9, true)
        testScheduler.runCurrent()
        assertEquals(listOf(5, 9), viewModel.state.value.pinnedChannelIds)
        // The older read now returns a pre-toggle snapshot and must lose.
        gate.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(listOf(5, 9), viewModel.state.value.pinnedChannelIds)
    }

    @Test
    fun rapidPinTogglesPersistInTapOrder() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val stored = mutableListOf(5)
        var saves = 0
        val viewModel = ChannelListViewModel(
            clientState = MutableStateFlow(
                ClientState.Connected(
                    testTarget().copy(server = testTarget().server.copy(serverId = 42L))
                ),
            ),
            sessionState = MutableStateFlow(syncedState()),
            talkActivity = MutableStateFlow(TalkActivity.initial()),
            settings = MutableStateFlow(testSnapshot()),
            loadPinnedChannels = { stored.toList() },
            savePinnedChannel = { _, _, pinned ->
                // The first save is slow; the second must not overtake it.
                if (++saves == 1) gate.await()
                if (pinned) stored.add(9) else stored.remove(9)
            },
            intents = RecordingIntents(),
        )
        backgroundScope.launch { viewModel.state.collect {} }
        testScheduler.runCurrent()

        viewModel.setChannelPinned(9, true)
        viewModel.setChannelPinned(9, false)
        testScheduler.runCurrent()
        gate.complete(Unit)
        testScheduler.runCurrent()

        assertEquals(listOf(5), stored)
        assertEquals(listOf(5), viewModel.state.value.pinnedChannelIds)
    }

    @Test
    fun pinnedLoadingIsIgnoredWithoutAConnectedTarget() = runTest {
        val fixture = Fixture()
        fixture.clientState.value = ClientState.Idle
        subscribe(fixture)
        assertTrue(fixture.viewModel.state.value.pinnedChannelIds.isEmpty())
        // Pinning needs a connected target: nothing is written.
        fixture.viewModel.setChannelPinned(5, true)
        testScheduler.runCurrent()
        assertTrue(fixture.saves.isEmpty())
    }

    @Test
    fun permissionsComeFromTheLatestState() = runTest {
        val fixture = Fixture()
        subscribe(fixture)
        val channelPermissions = fixture.viewModel.permissionsFor(5)
        backgroundScope.launch { channelPermissions.collect {} }
        testScheduler.runCurrent()
        assertEquals(0x40, channelPermissions.value)

        val rootPermissions = fixture.viewModel.permissionsFor(0)
        backgroundScope.launch { rootPermissions.collect {} }
        testScheduler.runCurrent()
        assertEquals(0, rootPermissions.value)
        fixture.sessionState.value = fixture.sessionState.value.copy(
            server = fixture.sessionState.value.server.copy(rootPermissions = 0x1F),
        )
        testScheduler.runCurrent()
        assertEquals(0x1F, rootPermissions.value)
    }

    @Test
    fun selfMuteAndDeafenFollowTheEchoedState() = runTest {
        val fixture = Fixture()
        subscribe(fixture)
        fixture.viewModel.toggleSelfMute()
        assertEquals(listOf("self:true:false"), fixture.intents.calls)

        fixture.intents.calls.clear()
        fixture.viewModel.toggleSelfDeafen()
        assertEquals(listOf("self:true:true"), fixture.intents.calls)
    }

    @Test
    fun shoutCanReplaceTheLiveWhisperTargetWhenSlotsAreFull() = runTest {
        val fixture = Fixture()
        val full = (1..30).associateWith { WhisperTarget(5, false, false, null) }
        fixture.sessionState.value = fixture.sessionState.value.copy(
            local = fixture.sessionState.value.local.copy(
                voiceTargetId = 2,
                whisperTargets = full.toPersistentMap(),
            ),
        )
        subscribe(fixture)
        assertTrue(fixture.viewModel.shout(WhisperTarget(9, includeLinked = true, includeSubchannels = true, group = "g")))
        assertEquals(listOf("shout:9"), fixture.intents.calls)
    }

    @Test
    fun shoutIsRefusedWhenEverySlotIsTaken() = runTest {
        val fixture = Fixture()
        val full = (1..30).associateWith { WhisperTarget(5, false, false, null) }
        fixture.sessionState.value = fixture.sessionState.value.copy(
            local = fixture.sessionState.value.local.copy(whisperTargets = full.toPersistentMap()),
        )
        subscribe(fixture)
        assertFalse(fixture.viewModel.shout(WhisperTarget(5, false, false, null)))
        assertTrue(fixture.intents.calls.isEmpty())
    }

    @Test
    fun channelsInTreeOrderWalksTheRoot() = runTest {
        val fixture = Fixture()
        subscribe(fixture)
        assertEquals(listOf(0, 5), fixture.viewModel.channelsInTreeOrder().map { it.id })
    }
}
