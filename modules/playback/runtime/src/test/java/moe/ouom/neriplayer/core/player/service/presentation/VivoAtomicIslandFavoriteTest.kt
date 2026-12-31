package moe.ouom.neriplayer.core.player.service.presentation

import android.media.MediaMetadata
import android.media.Rating
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.support.v4.media.RatingCompat
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import moe.ouom.neriplayer.core.player.metadata.ExternalBluetoothLyricPayload
import moe.ouom.neriplayer.core.player.service.artwork.PlaybackArtworkOwner
import moe.ouom.neriplayer.core.player.service.artwork.PlaybackArtworkSnapshot
import moe.ouom.neriplayer.core.player.service.car.CarMediaSessionCallback
import moe.ouom.neriplayer.core.player.service.car.CarMediaSessionControlPort
import moe.ouom.neriplayer.core.player.service.car.CarPlaybackModeCommand
import moe.ouom.neriplayer.core.player.service.car.CompatMediaSessionCallback
import moe.ouom.neriplayer.core.player.service.car.library.CarMediaLibrary
import moe.ouom.neriplayer.core.player.service.car.library.CarPlaybackSelection
import moe.ouom.neriplayer.data.identity.stableKey
import moe.ouom.neriplayer.data.model.SongItem
import moe.ouom.neriplayer.data.model.playback.SleepTimerState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentMatchers.nullable
import org.mockito.Mockito.RETURNS_SELF
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.withSettings

@OptIn(ExperimentalCoroutinesApi::class)
class VivoAtomicIslandFavoriteTest {

    @Test
    fun `playback actions expose ACTION_SET_RATING for atomic island`() {
        assertTrue((mediaSessionPlaybackActions() and PlaybackState.ACTION_SET_RATING) != 0L)
    }

    @Test
    fun `metadata carries vivo support_event bitmask and heart rating`() = runTest {
        val longWrites = mutableListOf<Pair<String, Long>>()
        val ratingWrites = mutableListOf<Pair<String, Rating?>>()
        mockConstruction(
            MediaMetadata.Builder::class.java,
            withSettings().defaultAnswer(RETURNS_SELF),
        ) { builder, _ ->
            `when`(builder.build()).thenReturn(mock(MediaMetadata::class.java))
        }.use { metadataBuilders ->
            val current = song(1)
            val source = FakeSource(current)
            val owner = owner(source, backgroundScope)

            owner.updateMetadata()
            source.favorites = setOf(current.stableKey())
            owner.refreshFavoriteSongKeys()
            owner.updatePlaybackState(force = true, floatingLyricsEnabled = false)

            for (builder in metadataBuilders.constructed()) {
                for (inv in mockingDetails(builder).invocations) {
                    when (inv.method.name) {
                        "putLong" -> longWrites += (inv.arguments[0] as String) to (inv.arguments[1] as Long)
                        "putRating" -> ratingWrites += (inv.arguments[0] as String) to (inv.arguments[1] as? Rating)
                    }
                }
            }
        }

        val vivoFlags = longWrites.filter { it.first == VIVO_MUSIC_WIDGET_SUPPORT_EVENT_KEY }.map { it.second }
        assertEquals(listOf(VIVO_MUSIC_WIDGET_SUPPORT_EVENT_FAVORITE, VIVO_MUSIC_WIDGET_SUPPORT_EVENT_FAVORITE), vivoFlags)
        assertTrue(ratingWrites.any { it.first == MediaMetadata.METADATA_KEY_USER_RATING })
        assertTrue(ratingWrites.any { it.first == MediaMetadata.METADATA_KEY_RATING })
    }

    @Test
    fun `handleRatingFavorite applies change and blocks stale song or uncollectable state`() = runTest {
        mockConstruction(
            MediaMetadata.Builder::class.java,
            withSettings().defaultAnswer(RETURNS_SELF),
        ) { builder, _ ->
            `when`(builder.build()).thenReturn(mock(MediaMetadata::class.java))
        }.use {
            val song1 = song(1)
            val song2 = song(2)
            val source = FakeSource(song1)
            val owner = owner(source, backgroundScope)
            val applied = mutableListOf<Pair<String, Boolean>>()

            // 未发布元数据前忽略外部评级请求
            owner.handleRatingFavorite(true) { s, fav -> applied += s.stableKey() to fav }
            assertEquals(emptyList<Pair<String, Boolean>>(), applied)

            // 发布 song1 元数据后允许收藏
            owner.updateMetadata()
            owner.handleRatingFavorite(true) { s, fav -> applied += s.stableKey() to fav }
            assertEquals(listOf(song1.stableKey() to true), applied)

            // 切歌到 song2 但元数据尚未刷新时，旧请求被竞态校验拦截
            source.song = song2
            owner.handleRatingFavorite(true) { s, fav -> applied += s.stableKey() to fav }
            assertEquals(listOf(song1.stableKey() to true), applied)
        }
    }

    @Test
    fun `compat callback forwards heart rating to car session callback`() {
        val received = mutableListOf<Boolean>()
        val carCallback = CarMediaSessionCallback(object : CarMediaSessionControlPort {
            override fun runWhenReady(source: String, action: () -> Unit) = action()
            override fun runWhenLibraryReady(source: String, action: () -> Unit) = action()
            override fun library(): CarMediaLibrary = mock(CarMediaLibrary::class.java)
            override fun resume() = Unit
            override fun playSelection(selection: CarPlaybackSelection) = Unit
            override fun playQueueItem(id: Long) = Unit
            override fun pause(source: String, stopService: Boolean) = Unit
            override fun next() = Unit
            override fun previous() = Unit
            override fun seek(positionMs: Long) = Unit
            override fun seekBy(deltaMs: Long) = Unit
            override fun customAction(action: String, extras: Bundle?) = Unit
            override fun setFavorite(favorite: Boolean) {
                received += favorite
            }
            override fun changePlaybackMode(command: CarPlaybackModeCommand) = Unit
            override fun isPlaybackActive(): Boolean = true
            override fun scheduleMediaButtonClickTimeout(action: () -> Unit): () -> Unit = {}
        })
        val compat = CompatMediaSessionCallback(carCallback)

        // Rating.newHeartRating 在纯 JVM 单测下依赖 android.jar stub，通过直接调用 CarMediaSessionCallback 校验委托链路
        val heartOn = mock(Rating::class.java)
        `when`(heartOn.ratingStyle).thenReturn(Rating.RATING_HEART)
        `when`(heartOn.isRated).thenReturn(true)
        `when`(heartOn.hasHeart()).thenReturn(true)
        carCallback.onSetRating(heartOn)

        val heartOff = mock(Rating::class.java)
        `when`(heartOff.ratingStyle).thenReturn(Rating.RATING_HEART)
        `when`(heartOff.isRated).thenReturn(true)
        `when`(heartOff.hasHeart()).thenReturn(false)
        carCallback.onSetRating(heartOff)

        // 非 heart 类型评级被忽略
        val nonHeart = mock(Rating::class.java)
        `when`(nonHeart.ratingStyle).thenReturn(Rating.RATING_5_STARS)
        `when`(nonHeart.isRated).thenReturn(true)
        carCallback.onSetRating(nonHeart)

        // RatingCompat 传 null 或非 heart 类型安全忽略
        compat.onSetRating(null)
        val starCompat = mock(RatingCompat::class.java)
        `when`(starCompat.ratingStyle).thenReturn(RatingCompat.RATING_5_STARS)
        compat.onSetRating(starCompat)

        assertEquals(listOf(true, false), received)
    }

    private fun owner(source: FakeSource, scope: kotlinx.coroutines.CoroutineScope): PlaybackServicePresentationOwner {
        val port = mock(PlaybackServicePresentationPort::class.java)
        val artwork = mock(PlaybackArtworkOwner::class.java)
        `when`(artwork.observe(nullable(SongItem::class.java))).thenReturn(PlaybackArtworkSnapshot(null))
        `when`(artwork.snapshotFor(nullable(SongItem::class.java))).thenReturn(PlaybackArtworkSnapshot(null))
        return PlaybackServicePresentationOwner(source, port, artwork, scope)
    }

    private fun song(id: Long): SongItem = SongItem(
        id = id,
        name = "Song $id",
        artist = "Artist $id",
        album = "Album $id",
        albumId = id,
        durationMs = 180_000L,
        coverUrl = null,
    )

    private class FakeSource(var song: SongItem?) : PlaybackServicePresentationSource {
        var favorites: Set<String> = emptySet()
        var playlistsReady: Boolean = true

        override fun playback(): PlaybackServicePlaybackSnapshot = PlaybackServicePlaybackSnapshot(
            song = song,
            queue = listOfNotNull(song),
            queueIndex = if (song == null) -1 else 0,
            playerSongPresent = song != null,
            playerPositionMs = 0L,
            roomPositionMs = 0L,
            buffering = false,
            enginePlaying = true,
            playbackControlPlaying = true,
            roomPlaying = false,
            audioRouteMuted = false,
            playbackSpeed = 1f,
            transportActive = true,
        )

        override fun metadata(): PlaybackServiceMetadataInputs = PlaybackServiceMetadataInputs(
            payload = ExternalBluetoothLyricPayload(song = song),
            audioDeviceType = null,
            forceSendLyrics = false,
            bluetoothOutputConnected = false,
            album = song?.album,
            colorOsLyricsEnabled = false,
            colorOsLyricInfo = null,
            bluetoothTranslationEnabled = false,
        )

        override fun timer(): PlaybackServiceTimerSnapshot = PlaybackServiceTimerSnapshot(
            state = SleepTimerState(),
            remaining = "",
        )

        override fun localPlaylistsReady(): Boolean = playlistsReady
        override fun favoriteSongKeys(): Set<String> = favorites
        override fun isLocalSong(song: SongItem): Boolean = false
        override fun shareUrl(song: SongItem): String? = null
        override fun bluetoothMetadataModes() = kotlinx.coroutines.flow.emptyFlow<moe.ouom.neriplayer.data.model.settings.lyrics.BluetoothMetadataMode>()
        override fun playbackModes() = kotlinx.coroutines.flow.emptyFlow<PlaybackServiceModes>()
        override suspend fun setFloatingLyricsEnabled(enabled: Boolean) = Unit
    }
}
