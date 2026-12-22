package app.gyrolet.mpvrx.ui.player.ytdlp

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.StreamType
import org.schabi.newpipe.extractor.stream.VideoStream
import java.util.Collections
import java.util.concurrent.TimeUnit

data class FastYouTubeResult(
  val videoUrl: String,
  val audioUrl: String?,
  val title: String?,
  val height: Int,
  val elapsedMs: Long,
)

object FastYouTubeExtractor {
  private const val TAG = "FastYouTubeExtractor"
  private const val CACHE_TTL_MS = 15L * 60L * 1000L
  private const val MAX_CACHE_ENTRIES = 32
  private const val MAX_TARGET_HEIGHT = 2160
  private const val USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"

  private data class CacheEntry(
    val result: FastYouTubeResult,
    val expiresAtMs: Long,
  )

  private val cacheLock = Any()
  private val cache =
    object : LinkedHashMap<String, CacheEntry>(MAX_CACHE_ENTRIES, 0.75f, true) {
      override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean =
        size > MAX_CACHE_ENTRIES
    }

  @Volatile
  private var initialized = false

  private val httpClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
      .connectTimeout(8, TimeUnit.SECONDS)
      .readTimeout(12, TimeUnit.SECONDS)
      .writeTimeout(8, TimeUnit.SECONDS)
      .followRedirects(true)
      .followSslRedirects(true)
      .build()
  }

  private val downloader: Downloader by lazy {
    object : Downloader() {
      override fun execute(request: Request): Response {
        val method = request.httpMethod()
        val dataToSend = request.dataToSend()
        val body =
          when {
            dataToSend != null -> dataToSend.toRequestBody(null)
            method.equals("POST", ignoreCase = true) || method.equals("PUT", ignoreCase = true) ->
              ByteArray(0).toRequestBody("application/octet-stream".toMediaTypeOrNull())
            else -> null
          }

        val reqBuilder =
          okhttp3.Request.Builder()
            .method(method, body)
            .url(request.url())
            .header("User-Agent", USER_AGENT)

        for ((headerName, headerValues) in request.headers()) {
          if (headerValues.isEmpty()) continue
          reqBuilder.removeHeader(headerName)
          for (v in headerValues) {
            reqBuilder.addHeader(headerName, v)
          }
        }

        httpClient.newCall(reqBuilder.build()).execute().use { resp ->
          if (resp.code == 429) {
            throw ReCaptchaException("reCaptcha Challenge requested", request.url())
          }
          val responseBody = resp.body?.string().orEmpty()
          val latestUrl = resp.request.url.toString()
          return Response(
            resp.code,
            resp.message,
            resp.headers.toMultimap(),
            responseBody,
            latestUrl,
          )
        }
      }
    }
  }

  private fun ensureInitialized() {
    if (initialized) return
    synchronized(this) {
      if (!initialized) {
        NewPipe.init(downloader)
        initialized = true
      }
    }
  }

  fun isYouTubeVideoUrl(rawUrl: String): Boolean {
    if (!rawUrl.startsWith("http://", ignoreCase = true) &&
      !rawUrl.startsWith("https://", ignoreCase = true)
    ) {
      return false
    }
    val uri = runCatching { Uri.parse(rawUrl) }.getOrNull() ?: return false
    val host = uri.host?.lowercase()?.removePrefix("www.") ?: return false
    val path = uri.path.orEmpty()
    return when {
      host == "youtu.be" -> path.trim('/').isNotEmpty()
      host == "youtube.com" || host == "m.youtube.com" || host == "music.youtube.com" -> {
        (path == "/watch" && !uri.getQueryParameter("v").isNullOrBlank()) ||
          path.startsWith("/shorts/") ||
          path.startsWith("/live/")
      }
      else -> false
    }
  }

  fun resolve(url: String): FastYouTubeResult? {
    val startedAt = SystemClock.elapsedRealtime()
    val now = SystemClock.elapsedRealtime()
    synchronized(cacheLock) {
      val hit = cache[url]
      if (hit != null && hit.expiresAtMs > now) {
        Log.i(TAG, "Cache hit for YouTube URL (${hit.result.height}p) in 0ms")
        return hit.result.copy(elapsedMs = 0L)
      }
    }

    return try {
      ensureInitialized()
      val extractor = ServiceList.YouTube.getStreamExtractor(url)
      extractor.fetchPage()

      val title = runCatching { extractor.name }.getOrNull()?.takeIf { it.isNotBlank() }
      val streamType = runCatching { extractor.streamType }.getOrNull()

      if (streamType == StreamType.LIVE_STREAM || streamType == StreamType.AUDIO_LIVE_STREAM) {
        val hls = runCatching { extractor.hlsUrl }.getOrNull()
        if (!hls.isNullOrBlank()) {
          val elapsed = SystemClock.elapsedRealtime() - startedAt
          Log.i(TAG, "Resolved YouTube LIVE HLS in ${elapsed}ms")
          return FastYouTubeResult(
            videoUrl = hls,
            audioUrl = null,
            title = title,
            height = 0,
            elapsedMs = elapsed,
          )
        }
        return null
      }

      val videoOnly =
        runCatching { extractor.videoOnlyStreams }.getOrDefault(Collections.emptyList())
          .filter { it.isUrl && !it.content.isNullOrBlank() && it.height in 1..MAX_TARGET_HEIGHT }
      val audioOnly =
        runCatching { extractor.audioStreams }.getOrDefault(Collections.emptyList())
          .filter { it.isUrl && !it.content.isNullOrBlank() }

      val bestVideo = selectBestVideo(videoOnly)
      val bestAudio = selectBestAudio(audioOnly)

      val result =
        if (bestVideo != null && bestAudio != null) {
          val elapsed = SystemClock.elapsedRealtime() - startedAt
          Log.i(
            TAG,
            "Resolved YouTube ${bestVideo.height}p@${bestVideo.fps} (${bestVideo.format?.suffix}) + " +
              "audio ${bestAudio.averageBitrate}kbps (${bestAudio.format?.suffix}) in ${elapsed}ms",
          )
          FastYouTubeResult(
            videoUrl = bestVideo.content,
            audioUrl = bestAudio.content,
            title = title,
            height = bestVideo.height,
            elapsedMs = elapsed,
          )
        } else {
          val muxed =
            runCatching { extractor.videoStreams }.getOrDefault(Collections.emptyList())
              .filter { it.isUrl && !it.content.isNullOrBlank() }
          val bestMuxed = selectBestVideo(muxed) ?: return null
          val elapsed = SystemClock.elapsedRealtime() - startedAt
          Log.i(TAG, "Resolved YouTube muxed ${bestMuxed.height}p in ${elapsed}ms")
          FastYouTubeResult(
            videoUrl = bestMuxed.content,
            audioUrl = null,
            title = title,
            height = bestMuxed.height,
            elapsedMs = elapsed,
          )
        }

      synchronized(cacheLock) {
        cache[url] = CacheEntry(result, SystemClock.elapsedRealtime() + CACHE_TTL_MS)
      }
      result
    } catch (t: Throwable) {
      val elapsed = SystemClock.elapsedRealtime() - startedAt
      Log.w(TAG, "Fast YouTube extraction failed in ${elapsed}ms; falling back to yt-dlp", t)
      null
    }
  }

  private fun selectBestVideo(streams: List<VideoStream>): VideoStream? =
    streams.maxWithOrNull(
      compareBy<VideoStream>(
        { it.height },
        { it.fps },
        { if (it.format == MediaFormat.WEBM) 2 else if (it.format == MediaFormat.MPEG_4) 1 else 0 },
        { it.bitrate },
      ),
    )

  private fun selectBestAudio(streams: List<AudioStream>): AudioStream? {
    val preferred =
      streams.filter {
        it.audioTrackType == null || it.audioTrackType == AudioTrackType.ORIGINAL
      }.ifEmpty { streams }
    return preferred.maxWithOrNull(
      compareBy<AudioStream>(
        { if (it.format == MediaFormat.WEBMA_OPUS) 2 else if (it.format == MediaFormat.M4A) 1 else 0 },
        { it.averageBitrate },
      ),
    )
  }
}
