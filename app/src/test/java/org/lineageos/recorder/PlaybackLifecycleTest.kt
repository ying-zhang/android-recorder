/* SPDX-License-Identifier: Apache-2.0 */
package org.lineageos.recorder

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PlaybackLifecycleTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @After fun clear() { PlaybackSession.stop() }

    private fun open(id: Int): MediaPlayer {
        val source = Uri.parse("content://media/external_primary/audio/media/$id")
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(app, source), ShadowMediaPlayer.MediaInfo(60_000, -1))
        assertTrue(PlaybackSession.open(app, source, "$id.m4a"))
        return PlaybackSession.player!!.also {
            shadowOf(it).setState(ShadowMediaPlayer.State.PREPARED)
            shadowOf(it).invokePreparedListener()
        }
    }

    @Test fun delayedOldServiceDestructionDoesNotCloseNewPlayer() {
        open(1)
        val service = Robolectric.buildService(PlaybackService::class.java).create()
        PlaybackSession.stop() // Service requests stopSelf; Android has not delivered onDestroy yet.
        val next = open(2)
        service.destroy()
        assertSame(next, PlaybackSession.player)
        assertTrue(PlaybackSession.prepared)
        PlaybackSession.play()
        assertTrue(PlaybackSession.isPlaying())
    }

    @Test fun destructionOfOwningServiceStillReleasesPlayer() {
        open(1)
        val service = Robolectric.buildService(PlaybackService::class.java).create()
        service.destroy()
        assertFalse(PlaybackSession.isOpen)
    }

    @Test fun playerErrorClearsPreparedStateAndAllowsReopening() {
        val failed = open(1)
        shadowOf(failed).invokeErrorListener(MediaPlayer.MEDIA_ERROR_UNKNOWN, 0)
        assertTrue(PlaybackSession.loadFailed)
        assertFalse(PlaybackSession.prepared)
        assertFalse(PlaybackSession.isPlaying())
        assertFalse(PlaybackSession.isOpen)
        val next = open(1)
        assertNotSame(failed, next)
        assertFalse(PlaybackSession.loadFailed)
        PlaybackSession.play()
        assertTrue(PlaybackSession.isPlaying())
    }

    @Test fun openWithResolverIncludesRecorderForM4aMimeTypes() {
        for (mime in listOf("audio/mp4", "audio/m4a", "audio/x-m4a", "application/mp4")) {
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(Uri.parse("content://files/shared/recording.m4a"), mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val matches = app.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            assertTrue("Missing handler for $mime", matches.any {
                it.activityInfo.name == PlaybackActivity::class.java.name && it.activityInfo.exported
            })
        }
    }

    @Test fun externalViewOpensGrantedUriAndFocusDenialDoesNotShowPlaying() {
        val source = Uri.parse("content://files/shared/recording.m4a")
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(app, source), ShadowMediaPlayer.MediaInfo(60_000, -1))
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(source, "audio/mp4")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val controller = Robolectric.buildActivity(PlaybackActivity::class.java, intent).setup()
        PlaybackSession.setWaveform(floatArrayOf(0f))
        shadowOf(PlaybackSession.player!!).apply {
            setState(ShadowMediaPlayer.State.PREPARED)
            invokePreparedListener()
        }
        assertEquals(source, PlaybackSession.uri)
        assertFalse(PlaybackSession.isPlaying())
        shadowOf(app.getSystemService(AudioManager::class.java))
            .setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        val play = controller.get().findViewById<android.widget.ImageView>(R.id.playPauseImageView)
        play.performClick()
        assertFalse(PlaybackSession.isPlaying())
        assertEquals(app.getString(R.string.play), play.contentDescription)
        shadowOf(app.getSystemService(AudioManager::class.java))
            .setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        play.performClick()
        assertTrue(PlaybackSession.isPlaying())
        controller.pause().stop().destroy()
    }

    @Test fun newViewIntentSwitchesTheRecordingOnAnExistingPlaybackScreen() {
        open(1)
        val initial = PlaybackSession.uri!!
        val controller = Robolectric.buildActivity(PlaybackActivity::class.java,
            Intent(app, PlaybackActivity::class.java).putExtra(PlaybackActivity.EXTRA_URI, initial.toString())).setup()
        val next = Uri.parse("content://files/shared/next.m4a")
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(app, next), ShadowMediaPlayer.MediaInfo(60_000, -1))
        controller.newIntent(Intent(Intent.ACTION_VIEW).setDataAndType(next, "audio/mp4")
            .putExtra(PlaybackActivity.EXTRA_TITLE, "next.m4a"))
        assertEquals(next, PlaybackSession.uri)
        assertEquals("next.m4a", controller.get().title.toString())
        controller.pause().stop().destroy()
    }

    @Test fun returningToAnOlderPlaybackScreenDoesNotControlAnotherRecording() {
        open(1)
        val initial = PlaybackSession.uri!!
        val controller = Robolectric.buildActivity(PlaybackActivity::class.java,
            Intent(app, PlaybackActivity::class.java).putExtra(PlaybackActivity.EXTRA_URI, initial.toString())).setup()
        controller.pause().stop()
        open(2)
        controller.start().resume()
        assertEquals(initial, PlaybackSession.uri)
        assertFalse(PlaybackSession.isPlaying())
        controller.pause().stop().destroy()
    }
    @Test fun queueAdvancesWithoutActivityAndPauseCancelsPendingAutoplay() {
        val tracks = (1..3).map {
            val uri = Uri.parse("content://music/$it")
            ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(app, uri), ShadowMediaPlayer.MediaInfo(60000, -1))
            Track(uri.toString(), "$it.mp3")
        }
        fun prepare() = shadowOf(PlaybackSession.player!!).apply {
            setState(ShadowMediaPlayer.State.PREPARED)
            invokePreparedListener()
        }
        PlaybackSession.startQueue(app, tracks, tracks[0], PlayMode.ORDER, true)
        val first = prepare()
        assertTrue(PlaybackSession.isPlaying())
        first.invokeCompletionListener()
        assertEquals(tracks[1].title, PlaybackSession.title)
        PlaybackSession.pause()
        prepare()
        assertFalse(PlaybackSession.isPlaying())
        PlaybackSession.skip()
        prepare()
        assertTrue(PlaybackSession.isPlaying())
        PlaybackSession.sleepAfter(1)
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMinutes(1))
        assertFalse(PlaybackSession.isPlaying())
        assertEquals(0L, PlaybackSession.sleepMinutes)
    }

    @Test fun savedPlaylistsPreserveOrderAndNeverChangeTheSourceList() {
        val library = AudioLibrary(app)
        val a = Track("content://a", "a.mp3")
        val b = Track("content://b", "b.m4a", true)
        library.save("A", listOf(b, a, b))
        library.save(AudioLibrary.FAVORITES, listOf(a))
        library.rename("A", "B")
        assertEquals(listOf(b, a), AudioLibrary(app).playlist("B"))
        assertTrue(library.playlist("A").isEmpty())
        library.delete("B")
        assertEquals(listOf(a), library.playlist(AudioLibrary.FAVORITES))
    }
    @Test fun recordingResumesButExternalAudioRequiresOptIn() {
        open(30)
        val track = PlaybackSession.queue!!.current
        PlaybackSession.seekTo(16000, false)
        PlaybackSession.stop()
        open(30)
        assertEquals(16000L, PlaybackSession.positionMs())
        PlaybackSession.stop()
        val external = track.copy(recording = false)
        fun reopen() {
            PlaybackSession.startQueue(app, listOf(external), external, PlayMode.ORDER, false)
            shadowOf(PlaybackSession.player!!).apply {
                setState(ShadowMediaPlayer.State.PREPARED)
                invokePreparedListener()
            }
        }
        reopen()
        assertEquals(0L, PlaybackSession.positionMs())
        PlaybackSession.rememberExternal(true)
        PlaybackSession.seekTo(11000, false)
        PlaybackSession.stop()
        reopen()
        assertEquals(11000L, PlaybackSession.positionMs())
    }
}
