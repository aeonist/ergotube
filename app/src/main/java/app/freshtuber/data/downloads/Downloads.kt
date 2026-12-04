package app.freshtuber.data.downloads

import android.content.Context
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.room.withTransaction
import androidx.work.*
import app.freshtuber.background.DownloadWorker
import app.freshtuber.core.di.ApplicationScope
import app.freshtuber.data.local.AppDatabase
import app.freshtuber.data.settings.AppSettings
import app.freshtuber.domain.model.VideoSummary
import app.freshtuber.domain.model.ChannelSummary
import app.freshtuber.player.*
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@androidx.annotation.OptIn(UnstableApi::class)
@Singleton
class Downloads @Inject constructor(
    @ApplicationContext private val context: Context,
    private val database: AppDatabase,
    private val resolver: StreamResolver,
    private val settings: AppSettings,
    private val videos: app.freshtuber.data.video.VideoRepository,
    private val network: app.freshtuber.core.connectivity.NetworkMonitor,
    okHttp: OkHttpClient,
    @ApplicationScope private val scope: CoroutineScope,
) {
    private val dao get() = database.downloads()
    val items = dao.observe(DownloadKind.Video)
    val audioItems = dao.observe(DownloadKind.Audio)
    fun isOnline(): Boolean = network.online.value
    private val manager get() = WorkManager.getInstance(context)
    private val controls = Mutex()
    private val transfers = Semaphore(2)
    private val fileLocks = ConcurrentHashMap<String, Mutex>()
    private val client = okHttp.newBuilder().apply { interceptors().clear() }.addInterceptor(GoogleVideoInterceptor()).build()
    private val root = File(context.filesDir, "downloads")
    private fun folder(id: String, kind: DownloadKind = DownloadKind.Video): File {
        require(DownloadFiles.validId(id))
        return File(root, kind.storageId(id))
    }
    /** Where a downloaded song keeps its files; once it is in the Music folder only a pointer stays here. */
    fun audioFolder(id: String): File = folder(id, DownloadKind.Audio)

    /** The song's file in the phone's Music folder, when it was moved there and is still readable. */
    private fun exported(dir: File): String? {
        val uri = File(dir, EXPORTED).takeIf { it.isFile }?.let { runCatching { it.readText().trim() }.getOrNull() }?.takeIf { it.startsWith("content://") } ?: return null
        return try { context.contentResolver.openAssetFileDescriptor(android.net.Uri.parse(uri), "r")?.use { uri } }
        catch (_: Exception) { null }
    }

    /** YouTube id to Music-folder address of every song that was moved there. */
    suspend fun exportedAudio(): Map<String, String> = withContext(Dispatchers.IO) {
        dao.all().filter { it.kind == DownloadKind.Audio }.mapNotNull { item ->
            File(folder(item.videoId, DownloadKind.Audio), EXPORTED).takeIf { it.isFile }?.let { item.videoId to runCatching { it.readText().trim() }.getOrDefault("") }
        }.toMap()
    }

    private fun workName(id: String, kind: DownloadKind) = "download-${kind.storageId(id)}"

    /** Repairs interrupted work and applies a changed Wi-Fi policy to the persistent queue. */
    fun start() {
        scope.launch {
            var previousWifi: Boolean? = null
            settings.downloadWifiOnly.distinctUntilChanged().collect { wifi ->
                controls.withLock {
                    dao.all().filter { it.state in listOf(DownloadStatus.Queued, DownloadStatus.Downloading) }.forEach { item ->
                        val info = runCatching { manager.getWorkInfoById(UUID.fromString(item.workId)).get(10, TimeUnit.SECONDS) }.getOrNull()
                        if (info == null || info.state.isFinished || (previousWifi != null && previousWifi != wifi && info.state == WorkInfo.State.RUNNING)) enqueueLocked(item)
                        else manager.updateWork(request(item, wifi)).get(10, TimeUnit.SECONDS)
                    }
                    dao.all().filter { it.state == DownloadStatus.Deleting }.forEach { removeFiles(it.videoId, it.kind) }
                }
                previousWifi = wifi
            }
        }
    }

    suspend fun enqueue(video: VideoSummary, kind: DownloadKind = DownloadKind.Video): Boolean = scope.async(Dispatchers.IO) {
        require(DownloadFiles.validId(video.id))
        controls.withLock {
            val old = dao.get(video.id, kind)
            if (old != null && old.state in listOf(DownloadStatus.Complete, DownloadStatus.Queued, DownloadStatus.Downloading, DownloadStatus.Deleting)) return@withLock false
            enqueueLocked(old ?: Download(video.id, video.title, video.channelName, video.channelId, video.thumbnailUrl,
                workId = UUID.randomUUID().toString(), requestedHeight = settings.downloadQuality.first(), kind = kind))
            true
        }
    }.await()

    private suspend fun enqueueLocked(item: Download) {
        val next = item.copy(status = DownloadStatus.Queued.name, error = null, workId = UUID.randomUUID().toString())
        dao.save(next)
        manager.enqueueUniqueWork(workName(item.videoId, item.kind), ExistingWorkPolicy.REPLACE, request(next, settings.downloadWifiOnly.first()))
    }

    private fun request(item: Download, wifi: Boolean) = OneTimeWorkRequestBuilder<DownloadWorker>()
        .setId(UUID.fromString(item.workId))
        .setInputData(workDataOf("videoId" to item.videoId, "kind" to item.kind.name))
        .setConstraints(Constraints.Builder().setRequiredNetworkType(if (wifi) NetworkType.UNMETERED else NetworkType.CONNECTED).setRequiresStorageNotLow(true).build())
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
        .build()

    suspend fun pause(id: String, kind: DownloadKind = DownloadKind.Video) = scope.async(Dispatchers.IO) {
        controls.withLock {
            val item = dao.get(id, kind) ?: return@withLock
            if (item.state !in listOf(DownloadStatus.Downloading, DownloadStatus.Queued)) return@withLock
            dao.state(id, DownloadStatus.Paused.name, kind)
            manager.cancelUniqueWork(workName(id, kind))
        }
    }.await()

    suspend fun resume(id: String, kind: DownloadKind = DownloadKind.Video) = scope.async(Dispatchers.IO) {
        controls.withLock { dao.get(id, kind)?.takeIf { it.state in listOf(DownloadStatus.Paused, DownloadStatus.Failed) }?.let { enqueueLocked(it) } }
    }.await()

    suspend fun failedBeforeTransfer(id: String, work: String, kind: DownloadKind) = withContext(Dispatchers.IO) {
        database.withTransaction {
            dao.get(id, kind)?.takeIf { it.workId == work && it.state in listOf(DownloadStatus.Queued, DownloadStatus.Downloading) }
                ?.let { dao.save(it.copy(status = DownloadStatus.Failed.name, error = "background")) }
        }
    }

    fun delete(id: String, kind: DownloadKind = DownloadKind.Video) {
        scope.launch {
            controls.withLock {
                dao.state(id, DownloadStatus.Deleting.name, kind)
                manager.cancelUniqueWork(workName(id, kind))
                removeFiles(id, kind)
            }
        }
    }

    private suspend fun removeFiles(id: String, kind: DownloadKind) = fileLocks.getOrPut(kind.storageId(id)) { Mutex() }.withLock {
        // A song moved to the Music folder is removed there as well.
        File(folder(id, kind), EXPORTED).takeIf { it.isFile }?.let { pointer ->
            runCatching { context.contentResolver.delete(android.net.Uri.parse(pointer.readText().trim()), null, null) }
        }
        if (folder(id, kind).deleteRecursively()) {
            // The file lock also orders this after the worker's completion callback.
            context.getSystemService(android.app.NotificationManager::class.java).cancel("complete-${kind.storageId(id)}".hashCode())
            dao.delete(id, kind)
        }
        else dao.get(id, kind)?.let { dao.save(it.copy(status = DownloadStatus.Failed.name, error = "storage")) }
    }

    suspend fun available(id: String, kind: DownloadKind = DownloadKind.Video): Download? = withContext(Dispatchers.IO) {
        val item = dao.get(id, kind)?.takeIf { it.state == DownloadStatus.Complete } ?: return@withContext null
        val dir = folder(id, kind)
        val audio = File(dir, "audio.media").isFile || (kind == DownloadKind.Audio && exported(dir) != null)
        val present = if (kind == DownloadKind.Audio) audio else File(dir, "video.media").isFile && (!item.separateAudio || audio)
        if (present) item else {
            database.withTransaction {
                if (dao.get(id, kind) == item) dao.save(item.copy(status = DownloadStatus.Failed.name, error = "storage"))
            }
            null
        }
    }

    fun thumbnail(item: Download): String? = File(folder(item.videoId, item.kind), "thumbnail.jpg").takeIf { it.isFile }?.toURI()?.toString() ?: item.thumbnailUrl

    suspend fun localAudio(id: String): Pair<Download, String>? = available(id, DownloadKind.Audio)?.let { item ->
        val dir = folder(id, DownloadKind.Audio)
        item to (File(dir, "audio.media").takeIf { it.isFile }?.toURI()?.toString() ?: exported(dir) ?: return null)
    }

    suspend fun localVideo(id: String): ResolvedVideo? = available(id)?.let { item ->
        val dir = folder(id)
        val video = File(dir, "video.media").toURI().toString()
        ResolvedVideo(id, item.title, item.channelName, thumbnail(item), item.durationSeconds, false, null,
            if (item.separateAudio) listOf(VideoTrack(item.height, 30, video, item.videoMime, "${item.height}p", item.codecMime)) else emptyList(),
            if (item.separateAudio) File(dir, "audio.media").toURI().toString() else null, item.audioMime,
            if (item.separateAudio) null else video,
            if (item.subtitleMime != null && File(dir, "subtitle").isFile) listOf(SubtitleTrack(File(dir, "subtitle").toURI().toString(), item.subtitleMime, item.subtitleLanguage.orEmpty(), item.subtitleLabel.orEmpty(), false)) else emptyList(),
            item.channelId?.let { ChannelSummary(it, item.channelName.orEmpty()) })
    }

    suspend fun related(except: String) = withContext(Dispatchers.IO) { dao.all().filter { it.kind == DownloadKind.Video && it.videoId != except && it.state == DownloadStatus.Complete }.map { it.summary(thumbnail(it)) } }

    suspend fun details(id: String) = withContext(Dispatchers.IO) {
        available(id)?.let { item ->
            val metadata = runCatching {
                val file = File(folder(id), "metadata.json")
                if (file.length() > 1024 * 1024) null else Json.decodeFromString<OfflineMetadata>(file.readText())
            }.getOrNull()
            item.details(related(id)).copy(description = metadata?.description, viewsText = metadata?.views, dateText = metadata?.date, descriptionLinks = metadata?.descriptionLinks.orEmpty())
        }
    }

    /** Runs under WorkManager cancellation; database generations prevent stale workers overwriting retries. */
    /**
     * [attempt] counts WorkManager's runs of this work. A network error (a dropped mobile connection,
     * a Wi-Fi to mobile handover, a stalled read) leaves the download queued and throws [RetryLater]
     * while [DownloadRetry] allows another attempt; the partial file is kept and continued.
     */
    suspend fun transfer(id: String, workId: String, kind: DownloadKind, attempt: Int = 0, progress: (Download) -> Unit) = withContext(Dispatchers.IO) {
        transfers.withPermit {
        fileLocks.getOrPut(kind.storageId(id)) { Mutex() }.withLock {
            val original = dao.get(id, kind)?.takeIf { it.workId == workId && it.state in listOf(DownloadStatus.Queued, DownloadStatus.Downloading) } ?: return@withLock
            var item = original.copy(status = DownloadStatus.Downloading.name, error = null)
            updateCurrent(item)
            progress(item)
            try {
                resolver.invalidate(id)
                val audioOnly = kind == DownloadKind.Audio
                val video = if (audioOnly) resolver.resolveAudio(id) else resolver.resolve(id)
                if (video.isLive) throw UnsupportedDownload()
                val tracks = if (audioOnly) emptyList() else StreamChoice.videoTracks(video.videoCandidates)
                val track = tracks.getOrNull(StreamChoice.pick(tracks, item.requestedHeight))?.takeIf { video.audioUrl != null }
                val videoUrl = if (audioOnly) null else track?.url ?: video.muxedUrl ?: throw UnsupportedDownload()
                val preferences = settings.preferences.first()
                val economy = audioOnly && preferences.musicDownloads == app.freshtuber.data.settings.MusicQuality.Economy
                // A song bound for the Music folder is taken as AAC, the format every player reads.
                val forFolder = audioOnly && !economy && android.os.Build.VERSION.SDK_INT >= 29 && preferences.enabled(app.freshtuber.data.settings.AppFeature.MusicToFolder)
                val aac = video.aacAudioUrl.takeIf { forFolder }
                val audioUrl = if (audioOnly) (aac ?: if (economy) video.economyAudioUrl ?: video.audioUrl else video.audioUrl)
                    else if (track != null) video.audioUrl else null
                val dir = folder(id, kind).apply { mkdirs() }
                val vf = videoUrl?.let(DownloadFiles::fingerprint)
                val af = audioUrl?.let(DownloadFiles::fingerprint)
                if (!DownloadFiles.canResume(item.videoFingerprint, vf.orEmpty())) { File(dir, "video.part").delete(); File(dir, "video.media").delete() }
                if (!DownloadFiles.canResume(item.audioFingerprint, af.orEmpty())) { File(dir, "audio.part").delete(); File(dir, "audio.media").delete() }
                val total = (videoUrl?.let(ChunkPlan::streamLength) ?: 0L) + (audioUrl?.let(ChunkPlan::streamLength) ?: 0L)
                val existing = listOf("video.part", "audio.part", "video.media", "audio.media").sumOf { File(dir, it).length() }
                if (dir.usableSpace < (total - existing).coerceAtLeast(0) + 16L * 1024 * 1024) throw StorageFull()
                item = item.copy(title = video.title, channelName = video.channelName, channelId = video.channel?.id ?: item.channelId,
                    thumbnailUrl = video.thumbnailUrl, height = track?.height ?: 0, durationSeconds = video.durationSeconds,
                    videoFingerprint = vf, audioFingerprint = af, videoMime = track?.mimeType, audioMime = if (aac != null) "audio/mp4" else video.audioMimeType,
                    codecMime = track?.codecMime, separateAudio = audioUrl != null, bytesTotal = total, bytesDone = existing)
                updateCurrent(item)
                var lastUpdate = 0L
                suspend fun report() {
                    val done = listOf("video.part", "audio.part", "video.media", "audio.media").sumOf { File(dir, it).length() }
                    if (System.currentTimeMillis() - lastUpdate > 750) {
                        lastUpdate = System.currentTimeMillis()
                        dao.progress(id, workId, done, total, kind)
                        progress(item.copy(bytesDone = done))
                    }
                }
                if (videoUrl != null) copyStream(videoUrl, File(dir, "video.part"), File(dir, "video.media"), ::report)
                if (audioUrl != null) copyStream(audioUrl, File(dir, "audio.part"), File(dir, "audio.media"), ::report)
                val details = if (audioOnly) null else try { withTimeoutOrNull(6_000) { videos.details(id) } }
                    catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                if (details != null) {
                    item = item.copy(channelId = details.channel?.id ?: item.channelId, channelName = details.channel?.name ?: item.channelName)
                    runCatching {
                        val temp = File(dir, "metadata.json.part")
                        temp.writeText(Json.encodeToString(OfflineMetadata(details.description?.take(200_000), details.viewsText, details.dateText, details.descriptionLinks)))
                        temp.renameTo(File(dir, "metadata.json"))
                    }
                }
                // Artwork and a preferred-language caption are optional; media stays usable without them.
                video.thumbnailUrl?.let { runCatching { copySmall(it, File(dir, "thumbnail.jpg"), 5L * 1024 * 1024) }.onFailure { if (it is CancellationException) throw it } }
                val language = context.resources.configuration.locales[0].language
                val subtitle = if (audioOnly) null else video.subtitles.firstOrNull { it.language.substringBefore('-') == language }
                    ?: video.subtitles.firstOrNull { it.language.startsWith("en") }
                var caption = false
                if (subtitle != null) try { copySmall(subtitle.url, File(dir, "subtitle"), 8L * 1024 * 1024); caption = true } catch (e: CancellationException) { throw e } catch (_: Exception) { }
                val done = File(dir, "video.media").length() + File(dir, "audio.media").length()
                item = item.copy(status = DownloadStatus.Complete.name, bytesDone = done, bytesTotal = done,
                    subtitleMime = subtitle?.mimeType?.takeIf { caption }, subtitleLanguage = subtitle?.language?.takeIf { caption }, subtitleLabel = subtitle?.label?.takeIf { caption })
                updateCurrent(item)
                progress(item)
            } catch (e: CancellationException) {
                withContext(NonCancellable) { updateCurrent(item.copy(status = DownloadStatus.Queued.name, bytesDone = mediaBytes(folder(id, kind)))) }
                throw e
            } catch (e: Exception) {
                if (app.freshtuber.BuildConfig.DEBUG) android.util.Log.w("Downloads", "Transfer failed: ${e.javaClass.simpleName}; cause=${e.cause?.javaClass?.simpleName}")
                val error = when (e) { is UnsupportedDownload, is app.freshtuber.player.NothingPlayableException, is org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException -> "unsupported"; is StorageFull -> "space"; is java.io.FileNotFoundException -> "storage"; else -> "network" }
                if (DownloadRetry.shouldRetry(error, attempt)) {
                    updateCurrent(item.copy(status = DownloadStatus.Queued.name, error = null, bytesDone = mediaBytes(folder(id, kind))))
                    throw RetryLater(e)
                }
                updateCurrent(item.copy(status = DownloadStatus.Failed.name, error = error, bytesDone = mediaBytes(folder(id, kind))))
                throw e
            }
        }
        }
    }

    private suspend fun updateCurrent(item: Download) = database.withTransaction {
        val current = dao.get(item.videoId, item.kind)
        if (current?.workId == item.workId && current.state in listOf(DownloadStatus.Queued, DownloadStatus.Downloading)) dao.save(item)
    }

    private fun mediaBytes(dir: File) = listOf("video.part", "audio.part", "video.media", "audio.media").sumOf { File(dir, it).length() }

    private suspend fun copyStream(url: String, part: File, target: File, report: suspend () -> Unit) {
        if (target.isFile) return
        val length = ChunkPlan.streamLength(url)
        if (length != null && part.length() > length) part.delete()
        if (length == null || part.length() != length) {
            val actual = ChunkedDataSource(OkHttpDataSource.Factory(client).createDataSource())
            try {
                actual.open(DataSpec.Builder().setUri(url).setPosition(part.length()).build())
                java.io.FileOutputStream(part, true).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = actual.read(buffer, 0, buffer.size)
                        if (count == -1) break
                        output.write(buffer, 0, count)
                        report()
                    }
                    output.fd.sync()
                }
            } finally { actual.close() }
        }
        if (length != null && part.length() != length) throw IOException("Incomplete media")
        currentCoroutineContext().ensureActive()
        if (!part.renameTo(target)) throw IOException("Cannot finalize media")
    }

    private suspend fun copySmall(url: String, file: File, limit: Long) {
        client.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Optional resource unavailable")
            val body = response.body
            val temp = File(file.parentFile, file.name + ".part")
            try {
                body.byteStream().use { input -> temp.outputStream().use { output ->
                    val buffer = ByteArray(16 * 1024); var total = 0L
                    while (true) { currentCoroutineContext().ensureActive(); val n = input.read(buffer); if (n == -1) break; total += n; if (total > limit) throw IOException("Resource too large"); output.write(buffer, 0, n) }
                } }
                if (!temp.renameTo(file)) throw IOException("Cannot finalize resource")
            } finally { temp.delete() }
        }
    }
}

/** Holds the Music-folder address of a song whose file was moved there. */
const val EXPORTED = "audio.uri"

class UnsupportedDownload : IOException("This stream cannot be downloaded")
class StorageFull : IOException("Not enough storage")
/** A network failure the worker should retry once a connection is back; the download stays queued. */
class RetryLater(cause: Exception) : IOException("Retry after a network error", cause)

/** How many times a download is retried after network errors before it shows as failed. */
object DownloadRetry {
    const val MAX_ATTEMPTS = 8
    /** [attempt] is WorkManager's run count, 0 for the first run. */
    fun shouldRetry(error: String, attempt: Int): Boolean = error == "network" && attempt + 1 < MAX_ATTEMPTS
}
