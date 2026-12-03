package com.nsl.downloader.service

import android.app.*
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.os.PowerManager
import android.net.wifi.WifiManager
import androidx.core.app.NotificationCompat
import com.nsl.downloader.MainActivity
import com.nsl.downloader.R
import com.nsl.downloader.bilibili.BilibiliResolver
import com.nsl.downloader.data.AppDatabase
import com.nsl.downloader.data.DownloadProgressBus
import com.nsl.downloader.data.DownloadQueueBus
import com.nsl.downloader.data.DownloadStatus
import com.nsl.downloader.data.VideoEntity
import com.nsl.downloader.util.MediaStorage
import com.nsl.downloader.util.applyDownloadSettings
import com.nsl.downloader.util.VideoType
import com.nsl.downloader.util.detectVideoType
import com.nsl.downloader.youtube.YouTubeResolver
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

class DownloadService : Service() {

    companion object {
        const val ACTION_DOWNLOAD = "com.nsl.downloader.DOWNLOAD"
        const val ACTION_RETRY = "com.nsl.downloader.RETRY"
        const val ACTION_PAUSE = "com.nsl.downloader.PAUSE"
        const val ACTION_CANCEL = "com.nsl.downloader.CANCEL"
        const val ACTION_CANCEL_BATCH = "com.nsl.downloader.CANCEL_BATCH"
        const val EXTRA_VIDEO_ID = "video_id"
        const val EXTRA_BATCH_ID = "batch_id"
        const val EXTRA_URL = "url"
        const val EXTRA_TITLE = "title"
        private const val EXTRA_PAGE_URL = "web_page_url"
        private const val EXTRA_MASTER_URL = "hls_master_url"
        const val EXTRA_HEADERS = "headers"
        const val EXTRA_KIND = "kind"
        const val EXTRA_YT_FORMAT = "yt_format"
        const val EXTRA_YT_HEIGHT = "yt_height"
        const val EXTRA_MP3_BITRATE = "mp3_bitrate"
        const val EXTRA_YT_URLS = "yt_urls"
        const val EXTRA_YT_TITLES = "yt_titles"
        const val EXTRA_FOLDER_ID = "folder_id"
        const val EXTRA_FOLDER_NAME = "folder_name"
        const val EXTRA_USER_AGENT = "user_agent"

        const val CHANNEL_ID = "download_channel"
        const val NOTIF_ID = 1001            // foreground summary
        const val PROGRESS_NOTIF_BASE = 20000 // per-download progress
        const val DONE_NOTIF_BASE = 30000     // per-download complete/failed
        const val BATCH_DONE_NOTIF_BASE = 40000 // per-playlist complete

        /**
         * Transfers of one download before it is called a failure. Each attempt
         * resumes from what the last one left on disk, so the cost of another
         * go is only the part that is actually missing.
         */
        private const val MAX_JOB_ATTEMPTS = 3
        private const val JOB_RETRY_DELAY_MS = 2_000L

        /** How long a retry waits for the radio to come back before trying anyway. */
        private const val NETWORK_WAIT_MS = 45_000L

        /** Keeps batch PendingIntent request codes clear of the video-id ones. */
        private const val BATCH_REQUEST_OFFSET = 100_000L

        /** Likewise for the retry action, which shares the shade with cancel. */
        private const val RETRY_REQUEST_OFFSET = 200_000L
        private const val PAUSE_REQUEST_OFFSET = 300_000L

        /** Progress is posted at most this often; see the note in [runJob]. */
        private const val PROGRESS_INTERVAL_MS = 300L

        /**
         * In-flight transfers keyed by the library row they are filling. The
         * service owns the coroutines, but cancelling has to work from the
         * Library too, so the registry lives here rather than on the instance.
         */
        private val running = ConcurrentHashMap<Long, kotlinx.coroutines.Job>()
        private val ownedIds = ConcurrentHashMap.newKeySet<Long>()

        /** Ids cancelled before their coroutine had a chance to register. */
        private val cancelledIds: MutableSet<Long> =
            java.util.Collections.newSetFromMap(ConcurrentHashMap<Long, Boolean>())

        /** Which batch (playlist) an in-flight row belongs to; see [cancelBatch]. */
        private val batchOfVideo = ConcurrentHashMap<Long, Long>()

        private val batchSeq = java.util.concurrent.atomic.AtomicLong(1L)

        /** Ties the items of one playlist together so they can be cancelled as one. */
        fun newBatchId(): Long = batchSeq.getAndIncrement()

        /**
         * Stops the download filling library row [videoId] and discards its
         * partial file. A no-op for rows that already finished, so callers do
         * not have to check first.
         */
        private fun cancelRunning(videoId: Long) {
            cancelledIds.add(videoId)
            running[videoId]?.cancel(CancellationException("cancelled by user"))
        }

        /**
         * Cancels the coroutine immediately and also tells the live service to
         * remove its progress/foreground notifications without waiting for
         * socket, muxer or MediaStore cleanup to unwind.
         */
        fun cancel(context: Context, videoId: Long) {
            cancelRunning(videoId)
            runCatching {
                context.startService(
                    Intent(context, DownloadService::class.java).apply {
                        action = ACTION_CANCEL
                        putExtra(EXTRA_VIDEO_ID, videoId)
                    }
                )
            }
        }

        /**
         * Calls off a whole playlist: items still queued never start, and the
         * ones already transferring stop like a single cancel. The queue lives
         * on the service instance, so this has to go through an Intent.
         */
        fun cancelBatch(context: Context, batchId: Long) {
            // Drop it here as well as in the service: the banner should go away
            // on tap even if the service is already tearing itself down.
            DownloadQueueBus.remove(batchId)
            runCatching {
                context.startService(
                    Intent(context, DownloadService::class.java).apply {
                        action = ACTION_CANCEL_BATCH
                        putExtra(EXTRA_BATCH_ID, batchId)
                    }
                )
            }
        }

        /** Library rows being transferred right now. */
        fun runningIds(): Set<Long> = ownedIds.toSet() + running.keys

        fun pause(context: Context, videoId: Long) {
            context.startService(Intent(context, DownloadService::class.java).apply {
                action = ACTION_PAUSE
                putExtra(EXTRA_VIDEO_ID, videoId)
            })
        }

        /**
         * Picks a download that failed back up. The row already carries how it
         * was requested, and whatever the failed attempt managed to fetch is
         * still on disk, so this continues rather than starts again.
         */
        fun retry(context: Context, videoId: Long) {
            runCatching {
                val intent = Intent(context, DownloadService::class.java).apply {
                    action = ACTION_RETRY
                    putExtra(EXTRA_VIDEO_ID, videoId)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }

        /** A plain URL download: HLS, DASH or a direct progressive file. */
        fun start(
            context: Context,
            url: String,
            title: String,
            headers: HashMap<String, String> = HashMap(),
            folderId: Long? = null,
            folderName: String? = null,
            pageUrl: String? = null,
            masterUrl: String? = null,
            recoverId: Long? = null
        ) {
            context.startDownload(
                Intent(context, DownloadService::class.java).apply {
                    putExtra(EXTRA_KIND, Kind.GENERIC.name)
                    putExtra(EXTRA_URL, url)
                    putExtra(EXTRA_TITLE, title)
                    putExtra(EXTRA_HEADERS, headers)
                    putExtra(EXTRA_PAGE_URL, pageUrl)
                    putExtra(EXTRA_MASTER_URL, masterUrl)
                    recoverId?.let { putExtra(EXTRA_VIDEO_ID, it) }
                    putFolder(folderId, folderName)
                }
            )
        }

        fun startBilibili(context: Context, pageUrl: String, title: String, height: Int,
            apiCookies: HashMap<String, String>) {
            context.startDownload(Intent(context, DownloadService::class.java).apply {
                putExtra(EXTRA_KIND, Kind.BILIBILI.name)
                putExtra(EXTRA_URL, pageUrl)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_YT_HEIGHT, height)
                // For this kind the map contains API origin -> cookie, never CDN headers.
                putExtra(EXTRA_HEADERS, apiCookies)
            })
        }

        /**
         * A YouTube download. Only the watch URL is queued — the actual stream
         * URLs are resolved inside the service right before transfer, because
         * they are short-lived and a queued playlist can sit for a long time.
         */
        fun startYouTube(
            context: Context,
            pageUrl: String,
            title: String,
            format: YtFormat,
            targetHeight: Int = 0,
            mp3Bitrate: Int = 192,
            userAgent: String,
            folderId: Long? = null,
            folderName: String? = null
        ) {
            context.startDownload(
                Intent(context, DownloadService::class.java).apply {
                    putExtra(EXTRA_KIND, Kind.YOUTUBE.name)
                    putExtra(EXTRA_URL, pageUrl)
                    putExtra(EXTRA_TITLE, title)
                    putExtra(EXTRA_YT_FORMAT, format.name)
                    putExtra(EXTRA_YT_HEIGHT, targetHeight)
                    putExtra(EXTRA_MP3_BITRATE, mp3Bitrate)
                    putExtra(EXTRA_USER_AGENT, userAgent)
                    putFolder(folderId, folderName)
                }
            )
        }

        /**
         * A whole playlist in one go. Sending 200 separate Intents works, but
         * each one restarts the service and re-posts its notification, which
         * the system throttles ("enqueue rate … shedding") — so the items ride
         * in together and are queued in order.
         */
        fun startYouTubePlaylist(
            context: Context,
            items: List<Pair<String, String>>,
            format: YtFormat,
            mp3Bitrate: Int = 192,
            userAgent: String,
            batchId: Long,
            folderId: Long? = null,
            folderName: String? = null
        ) {
            if (items.isEmpty()) return
            context.startDownload(
                Intent(context, DownloadService::class.java).apply {
                    putExtra(EXTRA_KIND, Kind.YOUTUBE.name)
                    putStringArrayListExtra(EXTRA_YT_URLS, ArrayList(items.map { it.first }))
                    putStringArrayListExtra(EXTRA_YT_TITLES, ArrayList(items.map { it.second }))
                    putExtra(EXTRA_YT_FORMAT, format.name)
                    putExtra(EXTRA_YT_HEIGHT, 0)
                    putExtra(EXTRA_MP3_BITRATE, mp3Bitrate)
                    putExtra(EXTRA_USER_AGENT, userAgent)
                    putExtra(EXTRA_BATCH_ID, batchId)
                    putFolder(folderId, folderName)
                }
            )
        }

        private fun Intent.putFolder(folderId: Long?, folderName: String?) {
            putExtra(EXTRA_FOLDER_ID, folderId ?: -1L)
            putExtra(EXTRA_FOLDER_NAME, folderName)
        }

        private fun Context.startDownload(intent: Intent) {
            intent.action = ACTION_DOWNLOAD
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent)
            else startService(intent)
        }
    }

    enum class Kind { GENERIC, YOUTUBE, BILIBILI }
    enum class YtFormat { MP4, MP3 }

    /** A queued unit of work. (Named to stay clear of [kotlinx.coroutines.Job].) */
    private data class Task(
        val kind: Kind,
        val url: String,
        val title: String,
        val headers: Map<String, String>,
        val folderId: Long?,
        val folderName: String?,
        val ytFormat: YtFormat = YtFormat.MP4,
        val ytHeight: Int = 0,
        val mp3Bitrate: Int = 192,
        val userAgent: String = "",
        /** 0 when the download stands alone; see [DownloadService.cancelBatch]. */
        val batchId: Long = 0L,
        /**
         * The library row to fill. Null for a new download — one is created —
         * and set when resuming a row that failed earlier, which is also what
         * ties the attempt to the partial files already on disk.
         */
        val videoId: Long? = null,
        val pageUrl: String? = null,
        val masterUrl: String? = null
    )

    private val prefs by lazy { com.nsl.downloader.util.Prefs(this) }

    /** Re-read per pump so a change in Settings takes hold without a restart. */
    private val maxConcurrent: Int get() = prefs.maxConcurrentDownloads

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val commands = Mutex()
    @Volatile private var destroyed = false
    private var downloadWakeLock: PowerManager.WakeLock? = null
    private var downloadWifiLock: WifiManager.WifiLock? = null
    private val client = OkHttpClient.Builder()
        // Dispatcher limits govern asynchronous calls; our blocking calls are
        // bounded by the download workers. Retain enough idle sockets for ten
        // concurrent downloads to reuse connections between chunks.
        .dispatcher(Dispatcher().apply {
            maxRequests = 128
            maxRequestsPerHost = 32
        })
        .connectionPool(ConnectionPool(60, 5, TimeUnit.MINUTES))
        .retryOnConnectionFailure(true)
        // Generous per-read window: a genuinely stalled range is retried from
        // where it stopped, but a slow mobile link should not trip this.
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()
    private val hlsDownloader by lazy { HlsDownloader(client) }
    private val rangedDownloader by lazy { RangedDownloader(client) }

    /**
     * Scratch space for the row being filled; finished files are published to
     * shared storage. Kept per row and outside the cache so a failed attempt
     * can be resumed — see [DownloadPartials].
     */
    private fun workDir(videoId: Long): File = DownloadPartials.forVideo(this, videoId)

    // Concurrency: as many downloads as Settings allows run at once; the rest wait.
    private val lock = Any()
    private val pending = ArrayDeque<Task>()
    private var active = 0

    /**
     * Retries whose row is still being read out of the database. They hold the
     * service up the same way a queued task does; without that the idle check
     * would tear it down before the task ever reached [pending].
     */
    private var loading = 0

    override fun onCreate() {
        super.onCreate()
        // The service can be the first thing the system starts, so the speed
        // cap and the destination folder are applied here as well as in the UI.
        prefs.applyDownloadSettings()
        createNotificationChannel()
        // Partials used to live in the cache, where the system was free to drop
        // them; nothing there is resumable, so it is only taking up space now.
        scope.launch { runCatching { File(cacheDir, "downloading").deleteRecursively() } }
        scope.launch {
            while (isActive) {
                delay(5 * 60_000L)
                updateTransferPower()
            }
        }
    }

    /** A foreground notification alone does not keep the CPU awake. */
    @Suppress("DEPRECATION")
    private fun updateTransferPower() = synchronized(lock) {
        if (destroyed || active == 0) {
            runCatching { if (downloadWakeLock?.isHeld == true) downloadWakeLock?.release() }
            runCatching { if (downloadWifiLock?.isHeld == true) downloadWifiLock?.release() }
            return@synchronized
        }
        runCatching {
            if (downloadWakeLock == null) {
                downloadWakeLock = getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NSL:downloads")
                    .also { it.setReferenceCounted(false) }
            }
            // Bounded lease, renewed while work is active and released on pause/idle.
            downloadWakeLock?.acquire(10 * 60_000L)
        }
        runCatching {
            if (downloadWifiLock == null) {
                val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                downloadWifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "NSL:downloads")
                    .also { it.setReferenceCounted(false) }
            }
            if (downloadWifiLock?.isHeld != true) downloadWifiLock?.acquire()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_PAUSE) {
            pauseDownload(intent.getLongExtra(EXTRA_VIDEO_ID, -1L))
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_CANCEL) {
            intent.getLongExtra(EXTRA_VIDEO_ID, -1L).takeIf { it >= 0 }?.let { videoId ->
                cancelRunning(videoId)
                removeQueued(videoId)
                getSystemService(NotificationManager::class.java)
                    .cancel(PROGRESS_NOTIF_BASE + videoId.toInt())
                refreshForegroundNotification()
            }
            // Normally the cancelled job's own teardown stops us via pump();
            // this covers an id that was already gone when the action arrived.
            stopIfIdle()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_CANCEL_BATCH) {
            intent.getLongExtra(EXTRA_BATCH_ID, 0L).takeIf { it != 0L }?.let { dropBatch(it) }
            stopIfIdle()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_RETRY) {
            // Must enter foreground promptly after startForegroundService(),
            // and the row this needs is behind a database read.
            startForeground(NOTIF_ID, summaryNotification())
            enqueueRetry(intent.getLongExtra(EXTRA_VIDEO_ID, -1L))
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_DOWNLOAD) {
            val playlistUrls = intent.getStringArrayListExtra(EXTRA_YT_URLS)
            val playlistTitles = intent.getStringArrayListExtra(EXTRA_YT_TITLES)
            val url = intent.getStringExtra(EXTRA_URL)
                ?: playlistUrls?.firstOrNull()
                ?: return START_NOT_STICKY
            @Suppress("UNCHECKED_CAST")
            val headers = (intent.getSerializableExtra(EXTRA_HEADERS) as? HashMap<String, String>)
                ?: HashMap()
            val folderId = intent.getLongExtra(EXTRA_FOLDER_ID, -1L).takeIf { it >= 0 }
            val task = Task(
                kind = runCatching { Kind.valueOf(intent.getStringExtra(EXTRA_KIND).orEmpty()) }
                    .getOrDefault(Kind.GENERIC),
                url = url,
                title = intent.getStringExtra(EXTRA_TITLE) ?: "Video",
                headers = headers,
                folderId = folderId,
                folderName = intent.getStringExtra(EXTRA_FOLDER_NAME),
                ytFormat = runCatching {
                    YtFormat.valueOf(intent.getStringExtra(EXTRA_YT_FORMAT).orEmpty())
                }.getOrDefault(YtFormat.MP4),
                ytHeight = intent.getIntExtra(EXTRA_YT_HEIGHT, 0),
                mp3Bitrate = intent.getIntExtra(EXTRA_MP3_BITRATE, 192),
                userAgent = intent.getStringExtra(EXTRA_USER_AGENT).orEmpty(),
                pageUrl = intent.getStringExtra(EXTRA_PAGE_URL),
                masterUrl = intent.getStringExtra(EXTRA_MASTER_URL),
                batchId = intent.getLongExtra(EXTRA_BATCH_ID, 0L)
            )
            // One Intent can carry a whole playlist; [task] is the template the
            // entries differ from only by URL and title.
            val tasks = if (playlistUrls.isNullOrEmpty()) listOf(task)
            else playlistUrls.mapIndexed { index, itemUrl ->
                task.copy(
                    url = itemUrl,
                    title = playlistTitles?.getOrNull(index)?.takeIf { it.isNotBlank() } ?: "Video"
                )
            }

            // Must enter foreground promptly after startForegroundService() —
            // that holds even for items we are about to throw away.
            startForeground(NOTIF_ID, summaryNotification())

            // A batch cancelled while its items were still being handed over:
            // its queue entry is gone, so the stragglers are dropped.
            if (task.batchId != 0L &&
                DownloadQueueBus.state.value.none { it.id == task.batchId }
            ) {
                stopIfIdle()
                return START_NOT_STICKY
            }
            val recoverId = intent.getLongExtra(EXTRA_VIDEO_ID, -1L)
            if (recoverId >= 0 && task.kind == Kind.GENERIC) enqueueRetry(recoverId, task)
            else enqueueNew(tasks)
        }
        return START_NOT_STICKY
    }

    /** Persist the entire queue before scheduling it, including playlist tails. */
    private fun enqueueNew(tasks: List<Task>) {
        synchronized(lock) { loading++ }
        scope.launch {
            try {
                commands.withLock {
                    val dao = AppDatabase.getInstance(this@DownloadService).videoDao()
                    for (task in tasks) {
                        currentCoroutineContext().ensureActive()
                        if (task.batchId != 0L && DownloadQueueBus.state.value.none { it.id == task.batchId }) continue
                        val id = dao.insert(VideoEntity(
                            title = task.title, sourceUrl = task.url, localPath = "",
                            status = DownloadStatus.PENDING, folderId = task.folderId,
                            mimeType = if (task.kind == Kind.YOUTUBE && task.ytFormat == YtFormat.MP3)
                                "audio/mpeg" else "video/mp4",
                            request = task.toRequest()
                        ))
                        ownedIds.add(id)
                        synchronized(lock) { pending.addLast(task.copy(videoId = id)) }
                    }
                }
            } finally {
                synchronized(lock) { loading-- }
                pump()
            }
        }
    }

    private fun pauseDownload(videoId: Long) {
        synchronized(lock) { loading++ }
        scope.launch {
            try {
                commands.withLock {
                    val dao = AppDatabase.getInstance(this@DownloadService).videoDao()
                    // Persist first: process death while sockets unwind is still a pause.
                    if (dao.pause(videoId) == 0) return@withLock
                    val queued = synchronized(lock) {
                        pending.firstOrNull { it.videoId == videoId }?.also { pending.remove(it) }
                    }
                    val job = running[videoId]
                    if (job != null) job.cancel(CancellationException("paused by user"))
                    else ownedIds.remove(videoId)
                    queued?.takeIf { it.batchId != 0L }?.let { DownloadQueueBus.withdraw(it.batchId) }
                    showPausedNotification(videoId)
                }
            } finally {
                synchronized(lock) { loading-- }
                pump()
            }
        }
    }

    private fun removeQueued(videoId: Long) {
        val queued = synchronized(lock) {
            pending.firstOrNull { it.videoId == videoId }?.also { pending.remove(it) }
        } ?: return
        ownedIds.remove(videoId)
        synchronized(lock) { loading++ }
        scope.launch {
            try {
                AppDatabase.getInstance(this@DownloadService).videoDao().deleteById(videoId)
                DownloadPartials.discard(this@DownloadService, videoId)
                if (queued.batchId != 0L) DownloadQueueBus.finished(queued.batchId, ok = false)
            } finally {
                cancelledIds.remove(videoId)
                synchronized(lock) { loading-- }
                pump()
            }
        }
    }

    /**
     * Queues a fresh attempt at library row [videoId], rebuilding the original
     * request from the row itself. A row that is already transferring is left
     * alone: the user tapping retry on something that just restarted should not
     * get two writers on the same file.
     */
    private fun enqueueRetry(videoId: Long, fresh: Task? = null) {
        if (videoId < 0) {
            stopIfIdle()
            return
        }
        synchronized(lock) { loading++ }
        scope.launch {
            try {
                commands.withLock {
                    val dao = AppDatabase.getInstance(this@DownloadService).videoDao()
                    if (dao.getById(videoId)?.canResume != true) return@withLock
                    // A quick Resume tap must wait for the old file writer to exit.
                    running[videoId]?.join()
                    val row = dao.getById(videoId)?.takeIf { it.canResume } ?: return@withLock
                    if (fresh == null && row.forbidden) return@withLock
                    if (fresh != null && (!row.forbidden || row.sourceUrl != fresh.url)) return@withLock
                    if (!ownedIds.add(videoId)) return@withLock
                    val queued = if (fresh == null) dao.queueResume(videoId) else
                        dao.queueFreshRequest(videoId, fresh.headers, fresh.pageUrl, fresh.masterUrl)
                    if (queued == 0) {
                        ownedIds.remove(videoId)
                        return@withLock
                    }
                    cancelledIds.remove(videoId)
                    getSystemService(NotificationManager::class.java).cancel(DONE_NOTIF_BASE + videoId.toInt())
                    synchronized(lock) { pending.addLast(if (fresh == null) row.toTask() else row.toTask().copy(
                        headers = fresh.headers, pageUrl = fresh.pageUrl, masterUrl = fresh.masterUrl)) }
                }
            } finally {
                synchronized(lock) { loading-- }
                pump()
            }
        }
    }

    private fun VideoEntity.toTask(): Task = Task(
        kind = runCatching { Kind.valueOf(request.kind) }.getOrElse { inferKind(sourceUrl) },
        url = sourceUrl,
        pageUrl = request.pageUrl,
        masterUrl = request.masterUrl,
        title = title,
        headers = request.headers,
        folderId = folderId,
        folderName = request.folderName,
        ytFormat = runCatching { YtFormat.valueOf(request.ytFormat) }.getOrDefault(YtFormat.MP4),
        ytHeight = request.ytHeight,
        mp3Bitrate = request.mp3Bitrate,
        userAgent = request.userAgent,
        // A retry stands on its own: the playlist it came from is long finished.
        batchId = 0L,
        videoId = id
    )

    /**
     * The kind of a row written before downloads recorded how they were made.
     * Only YouTube has to be told apart: retried as a plain file download, a
     * watch URL would save the web page instead of the video. Everything else
     * stored its media URL, which the generic path classifies on its own.
     */
    private fun inferKind(sourceUrl: String): Kind =
        if (YouTubeResolver.isYouTubeUrl(sourceUrl)) Kind.YOUTUBE else Kind.GENERIC

    /** Launch as many queued downloads as the concurrency limit allows. */
    private fun pump() {
        if (destroyed) return
        val idle = synchronized(lock) {
            while (active < maxConcurrent && pending.isNotEmpty()) {
                val task = pending.removeFirst()
                val id = task.videoId ?: continue
                active++
                // Enter try/finally before cancellation is possible, then wait
                // until the registry owns this writer before touching files.
                val ready = CompletableDeferred<Unit>()
                val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        ready.await()
                        runJob(task)
                    } finally {
                        val stopped = !currentCoroutineContext().isActive
                        withContext(NonCancellable) {
                            if (stopped) {
                                settleStopped(id)
                            }
                            batchOfVideo.remove(id)?.let { batchId ->
                                if (AppDatabase.getInstance(this@DownloadService).videoDao()
                                        .getById(id)?.status == DownloadStatus.PAUSED) {
                                    DownloadQueueBus.withdraw(batchId)
                                } else DownloadQueueBus.finished(batchId, ok = false)
                            }
                        }
                        ownedIds.remove(id)
                        running.remove(id)
                        cancelledIds.remove(id)
                        synchronized(lock) { active-- }
                        pump()
                    }
                }
                running[id] = job
                if (task.batchId != 0L) batchOfVideo[id] = task.batchId
                ready.complete(Unit)
            }
            active == 0 && pending.isEmpty() && loading == 0
        }

        updateTransferPower()
        if (idle) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        } else {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, summaryNotification())
        }
    }

    /**
     * Calls off every item of one playlist. Queued entries are simply dropped;
     * the two or three already transferring go through the normal per-row
     * cancel, which discards their partial files and library rows.
     */
    private fun dropBatch(batchId: Long) {
        val queuedIds = synchronized(lock) {
            pending.filter { it.batchId == batchId }.mapNotNull { it.videoId }
        }
        queuedIds.forEach { removeQueued(it) }
        DownloadQueueBus.remove(batchId)
        batchOfVideo.entries
            .filter { it.value == batchId }
            .map { it.key }
            .forEach { videoId ->
                cancelRunning(videoId)
                getSystemService(NotificationManager::class.java)
                    .cancel(PROGRESS_NOTIF_BASE + videoId.toInt())
            }
        refreshForegroundNotification()
    }

    /** Tears the service down once nothing is left to transfer. */
    private fun stopIfIdle() {
        val idle = synchronized(lock) { active == 0 && pending.isEmpty() && loading == 0 }
        if (idle) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    // ---------------------------------------------------------------- jobs

    /** Only an explicit Cancel discards bytes; pause and service shutdown keep them. */
    private suspend fun settleStopped(id: Long) {
        val dao = AppDatabase.getInstance(this).videoDao()
        if (dao.getById(id)?.status == DownloadStatus.COMPLETED) return
        if (cancelledIds.contains(id)) {
            dao.deleteById(id)
            DownloadPartials.discard(this, id)
            getSystemService(NotificationManager::class.java).cancel(DONE_NOTIF_BASE + id.toInt())
        } else {
            dao.pause(id)
            if (!destroyed) showPausedNotification(id)
        }
    }

    private suspend fun showPausedNotification(id: Long) {
        val row = AppDatabase.getInstance(this).videoDao().getById(id)
            ?.takeIf { it.status == DownloadStatus.PAUSED } ?: return
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_pause)
            .setContentTitle(row.title)
            .setContentText(getString(R.string.download_paused))
            .setContentIntent(contentIntent())
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .addAction(android.R.drawable.ic_media_play, getString(R.string.resume_download), retryIntent(id))
            .build()
        getSystemService(NotificationManager::class.java).notify(DONE_NOTIF_BASE + id.toInt(), notification)
    }

    private suspend fun runJob(task: Task) {
        val dao = AppDatabase.getInstance(this).videoDao()
        val id = task.videoId ?: return
        // Atomic claim: a pause/delete that wins this race must stay paused/deleted.
        if (dao.startDownload(id) == 0) return
        val entity = dao.getById(id) ?: return
        val nm = getSystemService(NotificationManager::class.java)
        val progressNotifId = PROGRESS_NOTIF_BASE + id.toInt()

        // The batch cancel only sees rows already in [batchOfVideo], so a job
        // that started while it ran has to check for itself.
        val batchGone = task.batchId != 0L &&
            DownloadQueueBus.state.value.none { it.id == task.batchId }
        if (cancelledIds.contains(id) || batchGone) {
            batchOfVideo.remove(id)
            dao.deleteById(id)
            DownloadPartials.discard(this, id)
            return
        }

        // Computes a smoothed download speed and fans progress out to the
        // Library (via the bus) and this download's own notification. Both are
        // throttled: neither can use more than a few updates a second, and
        // posting one per 64 KB read measurably slows the transfer down.
        val meter = SpeedMeter()
        var lastReport = 0L
        val report: (Int, Long) -> Unit = { percent, bytes ->
            val now = SystemClock.elapsedRealtime()
            if (now - lastReport >= PROGRESS_INTERVAL_MS) {
                lastReport = now
                val speed = meter.sample(bytes)
                DownloadProgressBus.update(id, percent, speed, bytes)
                nm.notify(progressNotifId, buildProgressNotification(id, task.title, percent, speed))
            }
        }
        // Post-download stages (mux, transcode) have no byte rate to report.
        val stage: (Int) -> Unit = { percent ->
            DownloadProgressBus.update(id, percent, 0L)
            nm.notify(progressNotifId, buildProgressNotification(id, task.title, percent, 0L))
        }

        var downloaded = false
        try {
            val produced = produceWithRetries(task, id, report, stage)
            // The transfer and transcode helpers report failure by returning
            // rather than throwing, so a cancel can reach here looking like an
            // error. Turn it back into one before anything is written.
            currentCoroutineContext().ensureActive()

            // Publishing and the row update are one unit: a cancel landing
            // between them would leave a file in shared storage that no library
            // entry points at.
            withContext(NonCancellable) {
                val published = if (produced == null) null else {
                    stage(99)
                    MediaStorage.publish(
                        context = this@DownloadService,
                        source = produced.file,
                        displayName = produced.displayName,
                        mimeType = produced.mimeType,
                        folder = task.folderName
                    ) ?: keepPrivately(produced)
                }

                if (produced != null && published != null) {
                    dao.update(
                        entity.copy(
                            id = id,
                            localPath = published,
                            fileSizeBytes = produced.sizeBytes,
                            durationMs = probeDurationMs(published),
                            mimeType = produced.mimeType,
                            status = DownloadStatus.COMPLETED
                        )
                    )
                    downloaded = true
                    notifyItemDone(task, id, ok = true)
                } else {
                    if (dao.failActive(id, if (produced != null) "Could not save the file" else null) > 0) notifyItemDone(task, id, ok = false)
                }
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) { settleStopped(id) }
            throw e
        } catch (e: Exception) {
            if (!currentCoroutineContext().isActive) {
                withContext(NonCancellable) { settleStopped(id) }
            } else {
                withContext(NonCancellable) {
                    val reason = when (e) {
                        is HlsFailure -> e.message
                        is java.net.UnknownHostException -> "Server name could not be resolved"
                        is java.net.SocketTimeoutException -> "Connection timed out"
                        is java.net.ConnectException -> "Could not connect to the server"
                        is javax.net.ssl.SSLException -> "Secure connection failed"
                        else -> null
                    }
                    if (dao.failActive(id, reason) > 0) notifyItemDone(task, id, ok = false,
                        allowRetry = !(e is HlsFailure && e.status == 403))
                }
            }
        } finally {
            // Counts however it ended: a batch that finished with failures must
            // still stop showing as in progress. The last item to land is the
            // one that reports the playlist as a whole.
            if (task.batchId != 0L && currentCoroutineContext().isActive && batchOfVideo.remove(id) != null) {
                DownloadQueueBus.finished(task.batchId, ok = downloaded)
                    ?.takeIf { it.remaining == 0 }
                    ?.let { showBatchDoneNotification(it) }
            }
            // Only a finished download's scratch is thrown away. What a failed
            // one fetched is exactly what makes a later retry cheap, so it stays
            // until the row is completed or removed.
            if (downloaded) DownloadPartials.discard(this, id)
            DownloadProgressBus.clear(id)
            nm.cancel(progressNotifId)
        }
    }

    /**
     * Transfers the download, having another go when one fails.
     *
     * Nothing fetched is thrown away between attempts, so a retry costs only the
     * part that is still missing — and for YouTube it also re-resolves the
     * stream URLs, which is the usual reason a long queue's later items fail:
     * the signed links they were queued with have since expired.
     */
    private suspend fun produceWithRetries(
        task: Task,
        id: Long,
        report: (Int, Long) -> Unit,
        stage: (Int) -> Unit
    ): Produced? {
        var attempt = 0
        while (true) {
            val produced = try {
                when (task.kind) {
                    Kind.GENERIC -> runGeneric(task, id, report)
                    Kind.YOUTUBE -> runYouTube(task, id, report, stage)
                    Kind.BILIBILI -> runBilibili(task, id, report, stage)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A cancelled socket surfaces here as a plain IOException; that
                // is a stop, not a failure, and must not be retried.
                currentCoroutineContext().ensureActive()
                if (e is HlsFailure && e.status == 403) throw e
                if (attempt >= MAX_JOB_ATTEMPTS - 1) throw e
                null
            }
            if (produced != null) return produced

            currentCoroutineContext().ensureActive()
            if (++attempt >= MAX_JOB_ATTEMPTS) return null
            // No byte count to show while waiting, and the percentage from the
            // abandoned attempt would only look stuck.
            stage(-1)
            awaitNetwork()
            delay(JOB_RETRY_DELAY_MS * attempt)
        }
    }

    /**
     * Waits for the device to have a network again, giving up after
     * [NETWORK_WAIT_MS]. A dropped connection is what most download failures
     * are, and retrying into a radio that is still down just burns the attempt.
     */
    private suspend fun awaitNetwork() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        if (cm.hasInternet()) return
        var callback: ConnectivityManager.NetworkCallback? = null
        try {
            withTimeoutOrNull(NETWORK_WAIT_MS) {
                suspendCancellableCoroutine { continuation ->
                    val cb = object : ConnectivityManager.NetworkCallback() {
                        override fun onAvailable(network: Network) {
                            if (continuation.isActive) continuation.resume(Unit)
                        }
                    }
                    val registered = runCatching {
                        cm.registerNetworkCallback(
                            NetworkRequest.Builder()
                                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                                .build(),
                            cb
                        )
                    }.isSuccess
                    if (registered) callback = cb
                    else if (continuation.isActive) continuation.resume(Unit)
                }
            }
        } finally {
            callback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        }
    }

    private fun ConnectivityManager.hasInternet(): Boolean = runCatching {
        val capabilities = getNetworkCapabilities(activeNetwork) ?: return false
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(true)

    private fun Task.toRequest() = com.nsl.downloader.data.DownloadRequest(
        kind = kind.name,
        headers = headers,
        ytFormat = ytFormat.name,
        ytHeight = ytHeight,
        mp3Bitrate = mp3Bitrate,
        userAgent = userAgent,
        folderName = folderName,
        pageUrl = pageUrl,
        masterUrl = masterUrl
    )

    /**
     * Last resort when shared storage rejects the file — most plausibly a
     * pre-Android-10 device where the user declined the storage permission.
     * The download stays playable from app-private storage instead of being
     * thrown away; it just will not show up in the Files app.
     */
    private fun keepPrivately(produced: Produced): String? = runCatching {
        val dir = File(filesDir, "downloads").also { it.mkdirs() }
        val target = File(dir, produced.file.name)
        produced.file.copyTo(target, overwrite = true)
        produced.file.delete()
        target.absolutePath
    }.getOrNull()

    /** A finished file in [workDir], ready to be published. */
    private data class Produced(
        val file: File,
        val displayName: String,
        val mimeType: String,
        val sizeBytes: Long
    )

    private suspend fun runGeneric(
        task: Task,
        id: Long,
        report: (Int, Long) -> Unit
    ): Produced? {
        val sanitized = MediaStorage.sanitizeName(task.title)
        val videoType = detectVideoType(task.url)
        if (videoType == VideoType.HLS) {
            val file = HlsMovieDownloader(hlsDownloader) { url -> android.webkit.CookieManager.getInstance().getCookie(url) }
                .download(task.url, workDir(id), task.headers, task.masterUrl, report) ?: return null
            return Produced(file, "$sanitized.${file.extension}", mimeForExtension(file.extension), file.length())
        }
        val extension = when (videoType) {
            // The native HLS downloader concatenates transport-stream segments.
            VideoType.HLS -> "ts"
            VideoType.DASH -> "mp4"
            VideoType.DIRECT ->
                task.url.substringAfterLast('.').substringBefore('?')
                    .takeIf { it.length in 2..4 } ?: "mp4"
        }
        val output = File(workDir(id), "media.$extension")

        val ok = when (videoType) {
            VideoType.HLS -> hlsDownloader.download(task.url, output, task.headers, report)
            // DASH and direct are both fetched progressively; ExoPlayer plays
            // most progressive MP4/WebM. (Multi-track DASH muxing isn't supported.)
            VideoType.DASH, VideoType.DIRECT ->
                downloadDirect(task.url, output, task.headers, report)
        }
        if (!ok || !output.exists()) return null
        return Produced(
            file = output,
            displayName = "$sanitized.$extension",
            mimeType = mimeForExtension(extension),
            sizeBytes = output.length()
        )
    }

    private suspend fun runBilibili(task: Task, id: Long, report: (Int, Long) -> Unit,
        stage: (Int) -> Unit): Produced? {
        val resolved = BilibiliResolver(client).resolve(task.url) { url ->
            task.headers.entries.firstOrNull { (origin, _) ->
                origin in listOf("https://api.bilibili.tv/", "https://api.bilibili.com/") && url.startsWith(origin)
            }?.value
        }
        val option = resolved.sources.firstOrNull { it.height == task.ytHeight }
            ?: resolved.sources.firstOrNull { it.height <= task.ytHeight } ?: return null
        val dir = workDir(id)
        val headers = mapOf("User-Agent" to BilibiliResolver.DESKTOP_AGENT, "Referer" to task.url)
        val output = File(dir, "media.mp4")
        val name = MediaStorage.sanitizeName(task.title.ifBlank { resolved.title })
        if (option.audioUrl == null) {
            if (!downloadDirect(option.videoUrl, output, headers, report)) return null
        } else {
            val video = File(dir, "video.mp4")
            val audio = File(dir, "audio.m4a")
            if (!downloadDirect(option.videoUrl, video, headers) { p, b -> report(scalePercent(p, 0, 75), b) }) return null
            if (!downloadDirect(option.audioUrl, audio, headers) { p, b -> report(scalePercent(p, 75, 90), video.length() + b) }) return null
            stage(92)
            val job = currentCoroutineContext()[Job]
            if (!Mp4Muxer.mux(video, audio, output,
                    onProgress = { stage(scalePercent(it, 92, 98)) },
                    checkCancelled = { job?.ensureActive() })) return null
        }
        return Produced(output, "$name.mp4", "video/mp4", output.length())
    }

    private suspend fun runYouTube(
        task: Task,
        id: Long,
        report: (Int, Long) -> Unit,
        stage: (Int) -> Unit
    ): Produced? {
        YouTubeResolver.ensureInitialised(task.userAgent.ifBlank { DEFAULT_USER_AGENT })
        val resolved = withContext(Dispatchers.IO) {
            runCatching { YouTubeResolver.resolveVideo(task.url) }.getOrNull()
        } ?: return null
        currentCoroutineContext().ensureActive()

        val sanitized = MediaStorage.sanitizeName(
            task.title.ifBlank { resolved.title }
        )

        return if (task.ytFormat == YtFormat.MP3) {
            runYouTubeMp3(task, id, resolved, sanitized, report, stage)
        } else {
            runYouTubeMp4(task, id, resolved, sanitized, report, stage)
        }
    }

    private suspend fun runYouTubeMp4(
        task: Task,
        id: Long,
        resolved: YouTubeResolver.Resolved,
        sanitized: String,
        report: (Int, Long) -> Unit,
        stage: (Int) -> Unit
    ): Produced? {
        val option = pickVideoOption(resolved.videoOptions, task.ytHeight) ?: return null
        val dir = workDir(id)

        if (!option.needsMux) {
            val output = File(dir, "media.mp4")
            if (!downloadDirect(option.videoUrl, output, emptyMap(), report)) return null
            return Produced(output, "$sanitized.mp4", "video/mp4", output.length())
        }

        // Split renditions: fetch both tracks, then remux. The byte-level
        // progress covers the two transfers; muxing tops it up to 95.
        val videoPart = File(dir, "video.mp4")
        val audioPart = File(dir, "audio.${option.audioSuffix}")

        if (!downloadDirect(option.videoUrl, videoPart, emptyMap()) { p, b ->
                report(scalePercent(p, 0, 75), b)
            }
        ) return null
        if (!downloadDirect(option.audioUrl!!, audioPart, emptyMap()) { p, b ->
                report(scalePercent(p, 75, 90), b)
            }
        ) return null

        stage(92)
        val output = File(dir, "media.mp4")
        val job = currentCoroutineContext()[kotlinx.coroutines.Job]
        if (!Mp4Muxer.mux(
                videoPart,
                audioPart,
                output,
                onProgress = { progress -> stage(scalePercent(progress, 92, 98)) },
                checkCancelled = { job?.ensureActive() }
            )
        ) return null
        return Produced(output, "$sanitized.mp4", "video/mp4", output.length())
    }

    private suspend fun runYouTubeMp3(
        task: Task,
        id: Long,
        resolved: YouTubeResolver.Resolved,
        sanitized: String,
        report: (Int, Long) -> Unit,
        stage: (Int) -> Unit
    ): Produced? {
        val source = resolved.audioOptions.firstOrNull() ?: return null
        val dir = workDir(id)
        val audioPart = File(dir, "source.${source.suffix}")

        if (!downloadDirect(source.url, audioPart, emptyMap()) { p, b ->
                report(scalePercent(p, 0, 45), b)
            }
        ) return null

        // Pure-Java LAME: slow enough that the user needs to see it moving.
        val output = File(dir, "media.mp3")
        val ok = withContext(Dispatchers.Default) {
            val ctx = coroutineContext
            Mp3Transcoder.transcode(
                input = audioPart,
                output = output,
                bitrateKbps = task.mp3Bitrate,
                durationUsHint = resolved.durationSeconds * 1_000_000
            ) { p ->
                // The encode loop never suspends, so this callback is the only
                // place a cancel can break into it.
                ctx.ensureActive()
                stage(scalePercent(p, 45, 95))
            }
        }
        if (!ok) return null
        return Produced(output, "$sanitized.mp3", "audio/mpeg", output.length())
    }

    /** Closest available rendition at or below the target; best if none fits. */
    private fun pickVideoOption(
        options: List<YouTubeResolver.VideoOption>,
        targetHeight: Int
    ): YouTubeResolver.VideoOption? {
        if (options.isEmpty()) return null
        if (targetHeight <= 0) return options.first()
        return options.firstOrNull { it.height <= targetHeight } ?: options.last()
    }

    /** Maps a 0..100 sub-task percent onto the [from, to] slice of the whole. */
    private fun scalePercent(percent: Int, from: Int, to: Int): Int {
        if (percent < 0) return -1
        return from + (percent.coerceIn(0, 100) * (to - from) / 100)
    }

    private fun mimeForExtension(extension: String): String = when (extension.lowercase()) {
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "webm" -> "video/webm"
        "mkv" -> "video/x-matroska"
        "ts" -> "video/mp2t"
        else -> "video/mp4"
    }

    /** Reads the media duration (ms) from a published item; 0 if unknown. */
    private fun probeDurationMs(location: String): Long {
        val mmr = android.media.MediaMetadataRetriever()
        return try {
            MediaStorage.applyDataSource(mmr, this, location)
            mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
        } catch (e: Exception) {
            0L
        } finally {
            runCatching { mmr.release() }
        }
    }

    /**
     * A single file over HTTP. Split into concurrent byte ranges where the
     * server allows it — that is what keeps YouTube's per-response throttle
     * from pinning a long video to playback speed.
     */
    private suspend fun downloadDirect(
        url: String,
        output: File,
        headers: Map<String, String>,
        onProgress: (Int, Long) -> Unit
    ): Boolean = rangedDownloader.download(url, output, headers, onProgress)

    /** Smoothed bytes/sec, recomputed at most every ~0.5s. */
    private class SpeedMeter {
        private var lastTime = 0L
        private var lastBytes = 0L
        private var speed = 0L
        fun sample(bytes: Long): Long {
            val now = SystemClock.elapsedRealtime()
            if (lastTime == 0L) {
                lastTime = now
                lastBytes = bytes
                return 0L
            }
            // A muxed YouTube job reports the video and audio transfers through
            // the same meter. The second track starts its byte count at zero;
            // treat that as a new sample window instead of showing a negative
            // or stale speed inherited from the much larger video track.
            if (bytes < lastBytes) {
                lastTime = now
                lastBytes = bytes
                speed = 0L
                return 0L
            }
            val dt = now - lastTime
            if (dt >= 500) {
                speed = (bytes - lastBytes) * 1000 / dt
                lastTime = now
                lastBytes = bytes
            }
            return speed
        }
    }

    // -------------------------------------------------------- notifications

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Downloads", NotificationManager.IMPORTANCE_LOW
            ).apply { description = "Video download progress" }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun contentIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE
    )

    /** The ongoing foreground notification summarising how many downloads run. */
    private fun summaryNotification(countOverride: Int? = null): Notification {
        val count = (
            countOverride ?: synchronized(lock) { active + pending.size + loading }
            ).coerceAtLeast(1)
        val batches = DownloadQueueBus.state.value
        val single = batches.singleOrNull()
        val text = when {
            single != null ->
                "${single.label} • ${single.finished}/${single.total}"
            count == 1 -> "Downloading 1 video…"
            else -> "Downloading $count videos…"
        }
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("NSL Downloader")
            .setContentText(text)
            .setContentIntent(contentIntent())
            .setOnlyAlertOnce(true)
            .setOngoing(true)
        // With one playlist running, the shade can call the whole thing off;
        // with several there is no single obvious target, so the Library does it.
        if (single != null) {
            builder.setProgress(single.total, single.finished, false)
                .addAction(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    getString(R.string.cancel_playlist),
                    cancelBatchIntent(single.id)
                )
        }
        return builder.build()
    }

    /**
     * A cancelled coroutine may still be unwinding native/media cleanup. Hide
     * it from the foreground summary immediately; if nothing else remains,
     * remove the control-bar notification now instead of waiting for finally.
     */
    private fun refreshForegroundNotification() {
        val cancelledRunning = cancelledIds.count { running.containsKey(it) }
        val remaining = synchronized(lock) {
            (active - cancelledRunning).coerceAtLeast(0) + pending.size + loading
        }
        if (remaining == 0) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIF_ID, summaryNotification(remaining))
        }
    }

    /** Stops the download filling row [videoId] straight from the shade. */
    private fun cancelIntent(videoId: Long): PendingIntent = PendingIntent.getService(
        this,
        videoId.toInt(),
        Intent(this, DownloadService::class.java).apply {
            action = ACTION_CANCEL
            putExtra(EXTRA_VIDEO_ID, videoId)
        },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun pauseIntent(videoId: Long): PendingIntent = PendingIntent.getService(
        this, (videoId + PAUSE_REQUEST_OFFSET).toInt(),
        Intent(this, DownloadService::class.java).apply {
            action = ACTION_PAUSE
            putExtra(EXTRA_VIDEO_ID, videoId)
        }, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    /** Calls off the rest of a playlist straight from the shade. */
    private fun cancelBatchIntent(batchId: Long): PendingIntent = PendingIntent.getService(
        this,
        // Batch ids share the request-code space with video ids; keep them apart.
        (batchId + BATCH_REQUEST_OFFSET).toInt(),
        Intent(this, DownloadService::class.java).apply {
            action = ACTION_CANCEL_BATCH
            putExtra(EXTRA_BATCH_ID, batchId)
        },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    /** Per-download progress notification with percent + speed. */
    private fun buildProgressNotification(
        videoId: Long,
        title: String,
        progress: Int,
        speedBps: Long
    ): Notification {
        val indeterminate = progress < 0
        val pct = progress.coerceIn(0, 100)
        val line = buildString {
            if (!indeterminate) append("$pct%")
            if (speedBps > 0) {
                if (isNotEmpty()) append(" • ")
                append(formatSpeed(speedBps))
            }
            if (isEmpty()) append("Starting…")
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(line)
            .setProgress(100, pct, indeterminate)
            .setContentIntent(contentIntent())
            .addAction(android.R.drawable.ic_media_pause, getString(R.string.pause_download), pauseIntent(videoId))
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.cancel_download),
                cancelIntent(videoId)
            )
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun formatSpeed(bps: Long): String {
        val kb = bps / 1024.0
        val mb = kb / 1024.0
        return when {
            mb >= 1 -> String.format(java.util.Locale.US, "%.1f MB/s", mb)
            else -> String.format(java.util.Locale.US, "%.0f KB/s", kb)
        }
    }

    /**
     * A playlist item does not get its own "complete" notification: 200 of them
     * would bury the shade — and the ongoing summary, which is where the whole
     * batch can be cancelled. [showBatchDoneNotification] reports the lot once.
     */
    private fun notifyItemDone(task: Task, id: Long, ok: Boolean, allowRetry: Boolean = true) {
        if (task.batchId == 0L) showDoneNotification(id, task.title, ok, allowRetry)
    }

    /** One line for a finished playlist, saying how many of it actually landed. */
    private fun showBatchDoneNotification(batch: DownloadQueueBus.Batch) {
        val text = if (batch.failed > 0) {
            getString(
                R.string.notif_playlist_done_failed, batch.label, batch.downloaded, batch.failed
            )
        } else {
            getString(R.string.notif_playlist_done_ok, batch.label, batch.downloaded)
        }
        val n = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(getString(R.string.notif_playlist_done))
            .setContentText(text)
            .setContentIntent(contentIntent())
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java)
            .notify(BATCH_DONE_NOTIF_BASE + batch.id.toInt(), n)
    }

    private fun showDoneNotification(id: Long, title: String, ok: Boolean, allowRetry: Boolean) {
        val nm = getSystemService(NotificationManager::class.java)
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(
                if (ok) android.R.drawable.stat_sys_download_done
                else android.R.drawable.stat_notify_error
            )
            .setContentTitle(
                getString(if (ok) R.string.notif_download_done else R.string.notif_download_failed)
            )
            .setContentText(title)
            .setContentIntent(contentIntent())
            .setAutoCancel(true)
        // The bytes that did arrive are still on disk, so this picks up where
        // the attempt stopped rather than starting the file over.
        if (!ok && allowRetry) {
            builder.addAction(
                android.R.drawable.stat_sys_download,
                getString(R.string.resume_download),
                retryIntent(id)
            )
        }
        nm.notify(DONE_NOTIF_BASE + id.toInt(), builder.build())
    }

    /**
     * Resumes the download that failed on row [videoId], straight from the
     * shade. Unlike cancel, this fires when nothing is running any more, so it
     * has to start the service into the foreground — a plain background service
     * start is refused on Android 8 and up.
     */
    private fun retryIntent(videoId: Long): PendingIntent {
        // Kept clear of the cancel and batch request codes.
        val requestCode = (videoId + RETRY_REQUEST_OFFSET).toInt()
        val intent = Intent(this, DownloadService::class.java).apply {
            action = ACTION_RETRY
            putExtra(EXTRA_VIDEO_ID, videoId)
        }
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(this, requestCode, intent, flags)
        } else {
            PendingIntent.getService(this, requestCode, intent, flags)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        destroyed = true
        updateTransferPower()
        scope.cancel()
        synchronized(lock) {
            pending.mapNotNull { it.videoId }.forEach { ownedIds.remove(it) }
            pending.clear()
        }
        // The queue died with the service, so nothing is left to cancel.
        DownloadQueueBus.clear()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

private const val DEFAULT_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) " +
        "Chrome/120.0.0.0 Mobile Safari/537.36"
