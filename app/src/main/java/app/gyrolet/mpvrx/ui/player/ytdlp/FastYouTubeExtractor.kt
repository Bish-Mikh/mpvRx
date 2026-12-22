package app.gyrolet.mpvrx.ui.player.ytdlp

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import okhttp3.ConnectionPool
import okhttp3.Dns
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
import java.net.Inet4Address
import java.net.InetAddress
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
  private const val PROBE_USER_AGENT = "mpv/0.40.0"
  private val RESOLUTION_REGEX = Regex("(\\d{3,4})p", RegexOption.IGNORE_CASE)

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

  private val ipv4PreferredDns =
    object : Dns {
      override fun lookup(hostname: String): List<InetAddress> {
        val all = Dns.SYSTEM.lookup(hostname)
        val v4 = all.filterIsInstance<Inet4Address>()
        return v4.ifEmpty { all }
      }
    }

  private val httpClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
      .dns(ipv4PreferredDns)
      .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
      .connectTimeout(8, TimeUnit.SECONDS)
      .readTimeout(15, TimeUnit.SECONDS)
      .writeTimeout(8, TimeUnit.SECONDS)
      .followRedirects(true)
      .followSslRedirects(true)
      .build()
  }

  private val probeClient: OkHttpClient by lazy {
    httpClient.newBuilder()
      .connectTimeout(4, TimeUnit.SECONDS)
      .readTimeout(4, TimeUnit.SECONDS)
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

  fun invalidate(rawUrl: String) {
    val url = rawUrl.trim()
    synchronized(cacheLock) {
      cache.remove(url)
    }
  }

  private fun isStreamPlayable(url: String, isHls: Boolean = false): Boolean {
    return try {
      val builder =
        okhttp3.Request.Builder()
          .url(url)
          .get()
          .header("User-Agent", PROBE_USER_AGENT)
      if (!isHls) {
        builder.header("Range", "bytes=0-0")
      }
      probeClient.newCall(builder.build()).execute().use { resp ->
        val ok = resp.code in 200..299
        if (!ok) {
          Log.w(TAG, "Stream probe failed (HTTP ${resp.code}, hls=$isHls)")
        }
        ok
      }
    } catch (t: Throwable) {
      Log.w(TAG, "Stream probe error (hls=$isHls): ${t.message}")
      false
    }
  }

  fun isYouTubeVideoUrl(rawUrl: String): Boolean {
    val trimmed = rawUrl.trim()
    if (!trimmed.startsWith("http://", ignoreCase = true) &&
      !trimmed.startsWith("https://", ignoreCase = true)
    ) {
      return false
    }
    val uri = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return false
    val host = uri.host?.lowercase()?.removePrefix("www.") ?: return false
    val path = uri.path.orEmpty()
    return when {
      host == "youtu.be" -> path.trim('/').isNotEmpty()
      host == "youtube.com" ||
        host == "m.youtube.com" ||
        host == "music.youtube.com" ||
        host == "youtube-nocookie.com" -> {
        (path == "/watch" && !uri.getQueryParameter("v").isNullOrBlank()) ||
          path.startsWith("/shorts/") ||
          path.startsWith("/live/") ||
          path.startsWith("/embed/")
      }
      else -> false
    }
  }

  fun resolve(rawUrl: String): FastYouTubeResult? {
    val url = rawUrl.trim()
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
      Log.d(TAG, "Resolving YouTube URL: $url")
      ensureInitialized()
      val extractor = ServiceList.YouTube.getStreamExtractor(url)
      extractor.fetchPage()

      val title = runCatching { extractor.name }.getOrNull()?.takeIf { it.isNotBlank() }
      val streamType = runCatching { extractor.streamType }.getOrNull()
      val hls = runCatching { extractor.hlsUrl }.getOrNull()?.takeIf { it.isNotBlank() }

      if (streamType == StreamType.LIVE_STREAM || streamType == StreamType.AUDIO_LIVE_STREAM) {
        if (hls != null && isStreamPlayable(hls, isHls = true)) {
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
        Log.w(TAG, "YouTube LIVE stream had no playable HLS URL; falling back to yt-dlp")
        return null
      }

      val rawVideoOnly =
        runCatching { extractor.videoOnlyStreams }
          .onFailure { Log.w(TAG, "extractor.videoOnlyStreams failed", it) }
          .getOrDefault(Collections.emptyList())
      val rawAudioOnly =
        runCatching { extractor.audioStreams }
          .onFailure { Log.w(TAG, "extractor.audioStreams failed", it) }
          .getOrDefault(Collections.emptyList())
      val rawMuxed =
        runCatching { extractor.videoStreams }
          .onFailure { Log.w(TAG, "extractor.videoStreams failed", it) }
          .getOrDefault(Collections.emptyList())

      val validVideoOnly =
        rawVideoOnly.filter { it.isUrl && !it.content.isNullOrBlank() }
      val cappedVideoOnly =
        validVideoOnly
          .filter { effectiveHeight(it) in 1..MAX_TARGET_HEIGHT }
          .ifEmpty { validVideoOnly }
      val validAudioOnly =
        rawAudioOnly.filter { it.isUrl && !it.content.isNullOrBlank() }

      val bestVideo = selectBestVideo(cappedVideoOnly)
      val bestAudio = selectBestAudio(validAudioOnly)

      var result: FastYouTubeResult? = null

      // 1. Prefer best DASH video + audio if both pass a 1-byte HTTP probe (avoids 403 VISIONOS attestation gate).
      if (bestVideo != null && bestAudio != null) {
        if (isStreamPlayable(bestVideo.content) && isStreamPlayable(bestAudio.content)) {
          val h = effectiveHeight(bestVideo)
          val proxiedVideo = YouTubeChunkedProxy.wrap(bestVideo.content, httpClient)
          val proxiedAudio = YouTubeChunkedProxy.wrap(bestAudio.content, httpClient)
          val elapsed = SystemClock.elapsedRealtime() - startedAt
          Log.i(
            TAG,
            "Resolved YouTube ${h}p@${bestVideo.fps} (${bestVideo.format?.suffix}) + " +
              "audio ${bestAudio.averageBitrate}kbps (${bestAudio.format?.suffix}) [chunked-proxy] in ${elapsed}ms",
          )
          result =
            FastYouTubeResult(
              videoUrl = proxiedVideo,
              audioUrl = proxiedAudio,
              title = title,
              height = h,
              elapsedMs = elapsed,
            )
        } else {
          // Try a non-VISIONOS DASH pair if available.
          val altVideo = selectBestVideo(cappedVideoOnly.filter { !it.content.contains("c=VISIONOS") })
          val altAudio = selectBestAudio(validAudioOnly.filter { !it.content.contains("c=VISIONOS") })
          if (altVideo != null &&
            altAudio != null &&
            isStreamPlayable(altVideo.content) &&
            isStreamPlayable(altAudio.content)
          ) {
            val h = effectiveHeight(altVideo)
            val proxiedVideo = YouTubeChunkedProxy.wrap(altVideo.content, httpClient)
            val proxiedAudio = YouTubeChunkedProxy.wrap(altAudio.content, httpClient)
            val elapsed = SystemClock.elapsedRealtime() - startedAt
            Log.i(
              TAG,
              "Resolved YouTube alt DASH ${h}p@${altVideo.fps} (${altVideo.format?.suffix}) + " +
                "audio ${altAudio.averageBitrate}kbps [chunked-proxy] in ${elapsed}ms",
            )
            result =
              FastYouTubeResult(
                videoUrl = proxiedVideo,
                audioUrl = proxiedAudio,
                title = title,
                height = h,
                elapsedMs = elapsed,
              )
          }
        }
      }

      // 2. If DASH was attestation-gated (HTTP 403), try adaptive HLS manifest (fast, high-res, no yt-dlp).
      if (result == null && hls != null && isStreamPlayable(hls, isHls = true)) {
        val elapsed = SystemClock.elapsedRealtime() - startedAt
        Log.i(TAG, "Resolved YouTube HLS fallback in ${elapsed}ms")
        result =
          FastYouTubeResult(
            videoUrl = hls,
            audioUrl = null,
            title = title,
            height = 0,
            elapsedMs = elapsed,
          )
      }

      // 3. Try muxed stream if playable.
      if (result == null) {
        val validMuxed = rawMuxed.filter { it.isUrl && !it.content.isNullOrBlank() }
        val bestMuxed = selectBestVideo(validMuxed)
        if (bestMuxed != null && isStreamPlayable(bestMuxed.content)) {
          val h = effectiveHeight(bestMuxed)
          val proxiedMuxed = YouTubeChunkedProxy.wrap(bestMuxed.content, httpClient)
          val elapsed = SystemClock.elapsedRealtime() - startedAt
          Log.i(TAG, "Resolved YouTube muxed ${h}p [chunked-proxy] in ${elapsed}ms")
          result =
            FastYouTubeResult(
              videoUrl = proxiedMuxed,
              audioUrl = null,
              title = title,
              height = h,
              elapsedMs = elapsed,
            )
        }
      }

      if (result == null) {
        val elapsed = SystemClock.elapsedRealtime() - startedAt
        Log.w(
          TAG,
          "No playable (non-403) streams from NewPipeExtractor in ${elapsed}ms " +
            "(type=$streamType, rawVideoOnly=${rawVideoOnly.size}, rawAudioOnly=${rawAudioOnly.size}, " +
            "rawMuxed=${rawMuxed.size}, hasHls=${hls != null}); falling back to yt-dlp",
        )
        return null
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

  private fun effectiveHeight(stream: VideoStream): Int {
    if (stream.height > 0) return stream.height
    return RESOLUTION_REGEX.find(stream.resolution.orEmpty())
      ?.groupValues
      ?.getOrNull(1)
      ?.toIntOrNull()
      ?: 0
  }

  private fun selectBestVideo(streams: List<VideoStream>): VideoStream? =
    streams.maxWithOrNull(
      compareBy<VideoStream>(
        { effectiveHeight(it) },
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
