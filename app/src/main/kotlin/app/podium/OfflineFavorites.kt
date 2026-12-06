package app.podium

import android.content.Context
import android.net.Uri
import androidx.work.*
import app.podium.core.database.OnlineLibraryStore
import app.podium.core.model.*
import app.podium.player.service.FavoriteAudioCache
import app.podium.sources.api.*
import app.podium.sources.youtubemusic.YouTubeMusicSource
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

class OfflineFavorites(private val context: Context) {
    private val root = File(context.noBackupFilesDir, "favorite-audio")
    private fun digest(value: String) = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    internal fun file(account: String, id: TrackId) = File(File(root, digest(account)), digest(id.value))

    internal suspend fun status(account: String, track: Track): String? = withContext(Dispatchers.IO) {
        if (track.source.sourceId != YouTubeMusicSource.SOURCE_ID || track.kind != MediaKind.SONG) return@withContext null
        val file = file(account, track.id)
        if (file.isFile) return@withContext "Available offline"
        val jobs = WorkManager.getInstance(context).getWorkInfosForUniqueWork(workName(file)).get()
        when {
            jobs.any { it.state == WorkInfo.State.RUNNING } -> "Saving offline"
            jobs.any { !it.state.isFinished } -> "Waiting to save"
            else -> "Save offline"
        }
    }

    private fun workName(file: File) = "favorite/${file.parentFile!!.name}/${file.name}"

    internal fun update(account: String, track: Track, liked: Boolean) {
        if (track.source.sourceId != YouTubeMusicSource.SOURCE_ID || track.kind != MediaKind.SONG) return
        val file = file(account, track.id)
        val work = WorkManager.getInstance(context)
        val name = workName(file)
        if (!liked) {
            work.cancelUniqueWork(name)
            file.delete()
        } else if (!file.isFile) {
            val request = OneTimeWorkRequestBuilder<SaveFavoriteWorker>()
                .setInputData(workDataOf("account" to account, "track" to track.id.value))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED)
                    .setRequiresStorageNotLow(true).build())
                .addTag(if (account == OnlineLibraryStore.DEVICE) "device-favorite" else "account-favorite")
                .build()
            work.enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, request)
        }
    }

    internal suspend fun forgetAccounts() = withContext(Dispatchers.IO) {
        WorkManager.getInstance(context).cancelAllWorkByTag("account-favorite")
        root.listFiles()?.filter { it.name != digest(OnlineLibraryStore.DEVICE) }?.forEach { it.deleteRecursively() }
        Unit
    }

    internal suspend fun find(account: String, track: Track) = withContext(Dispatchers.IO) {
        file(account, track.id).takeIf { it.isFile }?.let {
            track to PlayableMedia(Uri.fromFile(it).toString(), durationMs = track.durationMs,
                sourceId = track.source.sourceId, cacheKey = track.id.value)
        }
    }
}

class SaveFavoriteWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val account = inputData.getString("account") ?: return@withContext Result.failure()
        val trackId = TrackId(inputData.getString("track") ?: return@withContext Result.failure())
        val graph = (applicationContext as PodiumApplication).graph
        val track = graph.libraryStore.track(trackId) ?: return@withContext Result.failure()
        suspend fun liked() = trackId in graph.onlineStore.likedIds(account).first()
        if (!liked()) return@withContext Result.success()
        val file = OfflineFavorites(applicationContext).file(account, trackId)
        val part = File(file.parentFile, "${file.name}.$id.part")
        try {
            val resolved = graph.youtubeMusic.playback.resolve(track, QualityRequest.Maximum, Purpose.DOWNLOAD)
            if (resolved is FacetResolution.Miss) return@withContext Result.failure()
            val target = (resolved as? FacetResolution.Resolved)?.target as? PlaybackTarget.DirectStream
                ?: return@withContext Result.retry()
            file.parentFile!!.mkdirs()
            FavoriteAudioCache.copy(applicationContext, target.media, part)
            currentCoroutineContext().ensureActive()
            if (liked() && !part.renameTo(file)) throw IOException("Could not finish favorite")
            Result.success()
        } catch (e: IOException) {
            graph.youtubeMusic.playback.forgetStream(track)
            if (runAttemptCount < 5) Result.retry() else Result.failure()
        } finally {
            part.delete()
        }
    }
}
