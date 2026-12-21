package com.suna.player.ui.common

import java.util.concurrent.ConcurrentHashMap
import java.io.IOException
import java.io.FileNotFoundException
import android.media.MediaMetadataRetriever
import android.graphics.BitmapFactory
import android.graphics.Bitmap
import android.net.Uri
import android.util.Size
import coil3.ImageLoader
import coil3.asImage
import coil3.decode.DataSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.key.Keyer
import coil3.request.Options
import coil3.size.pxOrElse

/**
 * The cover stored in one track's own file. Android's albums lump together songs that share an
 * album name, or that have none and sit in the same folder, so an album's cover can belong to a
 * different song; this always shows the right one.
 */
data class TrackArt(val uri: Uri)

/** Loads a [TrackArt] through Android's thumbnail service, which reads the file's own picture. */
class TrackArtFetcher(private val data: TrackArt, private val options: Options) : Fetcher {
    override suspend fun fetch(): FetchResult {
        // A track known to have no picture isn't asked again on every scroll for a while.
        val now = System.currentTimeMillis()
        missing[data.uri]?.let { since -> if (now - since < MISSING_RECHECK_MS) throw FileNotFoundException("No picture") }
        val w = options.size.width.pxOrElse { 512 }.coerceIn(64, 2048)
        val h = options.size.height.pxOrElse { 512 }.coerceIn(64, 2048)
        // Big covers (the player) come straight from the picture inside the file, at full
        // quality; Android's thumbnail service can hand back a smaller, softer copy. Small ones
        // (lists) keep using the thumbnail service, which is quick and cached.
        val bitmap = try {
            (if (maxOf(w, h) > 600) embedded(w, h) else null)
                ?: options.context.contentResolver.loadThumbnail(data.uri, Size(w.coerceAtMost(1024), h.coerceAtMost(1024)), null)
        } catch (e: IOException) {
            missing[data.uri] = now
            throw e
        }
        return ImageFetchResult(image = bitmap.asImage(), isSampled = true, dataSource = DataSource.DISK)
    }

    /** The file's own picture, scaled down only as far as still covers [w] x [h]. */
    private fun embedded(w: Int, h: Int): Bitmap? = runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(options.context, data.uri)
            val bytes = retriever.embeddedPicture ?: return@runCatching null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= w && bounds.outHeight / (sample * 2) >= h) sample *= 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        } finally {
            retriever.release()
        }
    }.getOrNull()

    companion object {
        private const val MISSING_RECHECK_MS = 5 * 60_000L
        private val missing = ConcurrentHashMap<Uri, Long>()

        /** After a track's cover was edited: look for every picture again. */
        fun forgetMissing() = missing.clear()
    }

    class Factory : Fetcher.Factory<TrackArt> {
        override fun create(data: TrackArt, options: Options, imageLoader: ImageLoader): Fetcher =
            TrackArtFetcher(data, options)
    }
}

/** Remembers loaded covers by track. */
class TrackArtKeyer : Keyer<TrackArt> {
    override fun key(data: TrackArt, options: Options): String = "track-art:${data.uri}"
}
