package app.podium.player.service

import android.content.Context
import androidx.media3.datasource.*
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.podium.core.model.SourceId
import app.podium.sources.api.PlayableMedia
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertContentEquals

@RunWith(AndroidJUnit4::class)
class FavoriteAudioCacheTest {
    @Test fun savedAudioReusesPlayedBytesAfterUrlChanges() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val data = ByteArray(16000) { it.toByte() }
        val key = "test-song|opus"
        val url = "https://expired.invalid/audio"
        val source = FavoriteAudioCache.cached(context, DataSource.Factory { ByteArrayDataSource(data) })
        DataSourceInputStream(source, DataSpec.Builder().setUri(url).setKey(key).build()).use { it.readBytes() }
        val file = File.createTempFile("favorite", ".audio", context.filesDir)
        try {
            FavoriteAudioCache.copy(context, PlayableMedia("https://replacement.invalid/audio",
                sourceId = SourceId("test"), cacheKey = key), file)
            assertContentEquals(data, file.readBytes())
        } finally {
            file.delete()
        }
    }
}
