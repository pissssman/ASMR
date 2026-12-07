package com.github.libretube.extensions

import android.support.v4.media.MediaMetadataCompat
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.core.os.bundleOf
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import com.github.libretube.api.JsonHelper
import com.github.libretube.api.obj.Streams
import com.github.libretube.constants.IntentData
import com.github.libretube.constants.PreferenceKeys
import com.github.libretube.helpers.PreferenceHelper
import com.github.libretube.db.obj.DownloadChapter
import com.github.libretube.db.obj.DownloadWithItems

const val JOKE_NOW_PLAYING_TITLE = "Madi I'm not listening to ASMR"
const val REAL_TITLE = "asmr_real_title"
const val REAL_ARTIST = "asmr_real_artist"
const val REAL_ARTWORK = "asmr_real_artwork"

@OptIn(UnstableApi::class)
fun MediaItem.Builder.setMetadata(streams: Streams, videoId: String) = apply {
    // Avoid reaching the max parcelable size of 1MB for binder transactions.
    val clearedStreams = streams.copy(audioStreams = emptyList(), videoStreams = emptyList())
    // ASMR fork: optionally show a joke title on the lock screen, notification and Android Auto.
    // Media3 copies these extras into the system's media session, so the standard keys must
    // carry the joke values too. The real values go under our own keys for the app's screens.
    val coverTitle = PreferenceHelper.getBoolean(PreferenceKeys.JOKE_NOW_PLAYING, true)
    val extras = bundleOf(
        MediaMetadataCompat.METADATA_KEY_TITLE to
            if (coverTitle) JOKE_NOW_PLAYING_TITLE else streams.title,
        MediaMetadataCompat.METADATA_KEY_ARTIST to if (coverTitle) "" else streams.uploader,
        REAL_TITLE to streams.title,
        REAL_ARTIST to streams.uploader,
        REAL_ARTWORK to streams.thumbnailUrl,
        IntentData.videoId to videoId,
        // JSON-encode as work-around for https://github.com/androidx/media/issues/564
        IntentData.streams to JsonHelper.json.encodeToString(clearedStreams),
        IntentData.chapters to JsonHelper.json.encodeToString(streams.chapters)
    )
    setMediaMetadata(
        MediaMetadata.Builder()
            .setTitle(if (coverTitle) JOKE_NOW_PLAYING_TITLE else streams.title)
            .setArtist(if (coverTitle) null else streams.uploader)
            .setDurationMs(streams.duration.times(1000))
            .setArtworkUri(if (coverTitle) null else streams.thumbnailUrl.toUri())
            .setComposer(streams.uploaderUrl.orEmpty().toID())
            .setExtras(extras)
            // send a unique timestamp to notify that the metadata changed, even if playing the same video twice
            .setTrackNumber(System.currentTimeMillis().mod(Int.MAX_VALUE))
            .build()
    )
}

@OptIn(UnstableApi::class)
fun MediaItem.Builder.setMetadata(downloadWithItems: DownloadWithItems) = apply {
    val (download, _, downloadChapters) = downloadWithItems
    val chapters = downloadChapters.map(DownloadChapter::toChapterSegment)
    val streams = downloadWithItems.toStreams()

    val extras = bundleOf(
        MediaMetadataCompat.METADATA_KEY_TITLE to download.title,
        MediaMetadataCompat.METADATA_KEY_ARTIST to download.uploader,
        IntentData.videoId to download.videoId,
        IntentData.streams to JsonHelper.json.encodeToString(streams),
        IntentData.chapters to JsonHelper.json.encodeToString(chapters)
    )
    setMediaMetadata(
        MediaMetadata.Builder()
            .setTitle(download.title)
            .setArtist(download.uploader)
            .setDurationMs(download.duration?.times(1000))
            .setArtworkUri(download.thumbnailPath?.toAndroidUri())
            .setExtras(extras)
            // send a unique timestamp to notify that the metadata changed, even if playing the same video twice
            .setTrackNumber(System.currentTimeMillis().mod(Int.MAX_VALUE))
            .build()
    )
}
