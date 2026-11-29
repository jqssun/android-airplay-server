package io.github.jqssun.airplay.renderer

import android.content.Context
import android.os.Looper
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.test.utils.FakeMediaSourceFactory
import androidx.media3.test.utils.FakeTimeline
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.media3.test.utils.robolectric.TestPlayerRunHelper
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

// FakeMediaSourceFactory serves every MediaItem as one window of this length
private const val FAKE_DURATION_S = FakeTimeline.TimelineWindowDefinition.DEFAULT_WINDOW_DURATION_US / 1_000_000f
private const val ANY_LOCATION = "https://example.invalid/clip.mp4"

@RunWith(RobolectricTestRunner::class)
class AirPlayVideoPlayerTest {

    private lateinit var exo: ExoPlayer
    private lateinit var player: AirPlayVideoPlayer
    private val snapshots = mutableListOf<PlaybackSnapshot>()
    private var endedCalls = 0

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        player = AirPlayVideoPlayer(context) { ctx ->
            TestExoPlayerBuilder(ctx)
                .setMediaSourceFactory(FakeMediaSourceFactory())
                .build()
                .also { exo = it }
        }
        player.onPlaybackInfo = { snapshots += it }
        player.onEnded = { endedCalls++ }
        player.play(ANY_LOCATION, 0f)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `end of media holds the session at the end instead of ending it`() {
        TestPlayerRunHelper.run(exo).untilState(Player.STATE_ENDED)
        shadowOf(Looper.getMainLooper()).idle()

        // a sender that asked for actionAtItemEnd = pause sees a paused player at the end,
        // and the session stays up for its next /scrub or /stop
        assertEquals(
            Pair(0, PlaybackSnapshot(FAKE_DURATION_S, FAKE_DURATION_S, rate = 0f, ready = true, playWhenReady = true)),
            Pair(endedCalls, snapshots.last()),
        )
    }

    @Test
    fun `scrub after the end plays again from the new position`() {
        TestPlayerRunHelper.run(exo).untilState(Player.STATE_ENDED)

        // how a looping web <video> restarts: /scrub?position=0, then /rate?value=1
        player.scrub(0f)
        player.setRate(1f)
        shadowOf(Looper.getMainLooper()).idle()
        TestPlayerRunHelper.run(exo).untilState(Player.STATE_READY)

        assertEquals(Pair(Player.STATE_READY, true), Pair(exo.playbackState, exo.playWhenReady))
    }
}
