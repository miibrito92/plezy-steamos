package com.edde746.plezy.presentation.player

import com.edde746.plezy.input.InputEvent
import com.edde746.plezy.input.InputKey
import com.edde746.plezy.input.InputProfile
import com.edde746.plezy.input.KeySource
import com.edde746.plezy.input.PlayerCommand
import com.edde746.plezy.playback.session.LiveAiring
import com.edde746.plezy.playback.session.LiveChannelInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

/** steamos fork: the live channel banner. */
class ChannelBannerTest {
    private val one = LiveChannelInfo("a", "RTP 1", number = "1", group = "Generalistas", now = LiveAiring("Telejornal", 0, 3600), next = LiveAiring("Prós e Contras", 3600, 7200))
    private val two = LiveChannelInfo("b", "RTP 2", number = "2")

    private fun PlayerHarness.remote(key: InputKey) {
        input(InputEvent.KeyDown(key, source = KeySource.REMOTE))
        input(InputEvent.KeyUp(key))
    }

    @Test
    fun aChannelIsAnnouncedOnceTheControlsAreDownForSevenSeconds() = playerTest(InputProfile.TV) {
        sessionInfo { it.copy(live = true, liveChannel = one) }
        playing()
        advance(1.seconds)
        val banner = assertNotNull(state.channelBanner, "announced with the controls down")
        assertEquals("RTP 1", banner.name)
        assertEquals("1", banner.number)
        assertEquals("Telejornal", banner.now)
        assertEquals("Prós e Contras", banner.next)
        advance(7.seconds)
        assertNull(state.channelBanner, "gone after its time")
    }

    @Test
    fun aZapAnnouncesTheNewChannelAndTheControlsTakeItAway() = playerTest(InputProfile.TV) {
        sessionInfo { it.copy(live = true, liveChannel = one) }
        playing()
        advance(20.seconds)
        assertNull(state.channelBanner)
        sessionInfo { it.copy(liveChannel = two) }
        advance(1.seconds)
        assertEquals("RTP 2", state.channelBanner?.name)
        remote(InputKey.SELECT)
        assertNull(state.channelBanner, "the controls take it away")
        dispatch(PlayerCommand.HideControls)
        advance(1.seconds)
        assertNull(state.channelBanner, "and it doesn't come back")
    }
}
