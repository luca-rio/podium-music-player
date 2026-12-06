package app.podium.player.service

import android.content.Context
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.*
import androidx.media3.datasource.cache.*
import app.podium.sources.api.PlayableMedia
import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Only progressive streams with an explicit representation key enter the rolling cache. */
object FavoriteAudioCache {
    private var instance: SimpleCache? = null
    @Synchronized private fun cache(context: Context): SimpleCache = instance ?: SimpleCache(
        File(context.cacheDir, "song-streams"), LeastRecentlyUsedCacheEvictor(96L * 1024 * 1024),
        StandaloneDatabaseProvider(context.applicationContext),
    ).also { instance = it }

    internal fun cached(context: Context, upstream: DataSource.Factory = DefaultDataSource.Factory(context)) = CacheDataSource.Factory()
        .setCache(cache(context)).setUpstreamDataSourceFactory(upstream)
        .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR).createDataSource()

    internal fun playback(context: Context) = DataSource.Factory {
        object : DataSource {
            private var source: DataSource? = null
            private val listeners = mutableListOf<TransferListener>()
            override fun addTransferListener(listener: TransferListener) {
                listeners += listener
                source?.addTransferListener(listener)
            }
            override fun open(dataSpec: DataSpec): Long {
                val selected = if (dataSpec.key != null && dataSpec.uri.scheme == "https") cached(context)
                    else DefaultDataSource.Factory(context).createDataSource()
                source = selected
                listeners.forEach(selected::addTransferListener)
                return selected.open(dataSpec)
            }
            override fun read(buffer: ByteArray, offset: Int, length: Int) = checkNotNull(source).read(buffer, offset, length)
            override fun getUri() = source?.uri
            override fun getResponseHeaders() = source?.responseHeaders.orEmpty()
            override fun close() { try { source?.close() } finally { source = null } }
        }
    }

    suspend fun copy(context: Context, media: PlayableMedia, destination: File) {
        require(media.uri.startsWith("https://"))
        val spec = DataSpec.Builder().setUri(media.uri).setKey(media.cacheKey)
            .setHttpRequestHeaders(media.headers).build()
        val coroutine = currentCoroutineContext()
        val input = cached(context)
        try {
            val expected = input.open(spec)
            destination.outputStream().buffered().use { out ->
                val buffer = ByteArray(65536)
                while (true) {
                    coroutine.ensureActive()
                    val size = input.read(buffer, 0, buffer.size)
                    if (size < 0) break
                    out.write(buffer, 0, size)
                }
            }
            val actual = destination.length()
            if (actual == 0L || (expected >= 0 && actual != expected)) throw java.io.EOFException("Incomplete audio")
        } finally {
            input.close()
        }
    }
}
