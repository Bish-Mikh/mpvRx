package app.gyrolet.mpvrx.ui.player.ytdlp

import android.net.Uri
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Localhost HTTP/1.1 range-chunking proxy for YouTube googlevideo.com DASH streams.
 *
 * Uses YouTube's native `&range=start-end&rn=N` query parameters (matching NewPipe/ExoPlayer)
 * with 512 KiB chunks over a persistent IPv4 HTTP/2 OkHttp connection pool to avoid both
 * open-ended range throttling and HTTP 403 rejections on large Range headers.
 */
object YouTubeChunkedProxy {
  private const val TAG = "YouTubeChunkedProxy"
  private const val CHUNK_BYTES = 512L * 1024L
  private const val COPY_BUFFER_BYTES = 64 * 1024
  private const val MAX_REGISTERED_STREAMS = 64
  private const val STREAM_USER_AGENT = "mpv/0.40.0"

  private val RANGE_REGEX = Regex("^bytes=(\\d+)-(\\d*)$", RegexOption.IGNORE_CASE)
  private val CONTENT_RANGE_TOTAL_REGEX = Regex("/(\\d+)$")

  private data class UpstreamStream(
    val url: String,
    @Volatile var contentLength: Long,
    val requestCounter: AtomicInteger = AtomicInteger(0),
  )

  private val idCounter = AtomicLong(1L)
  private val streamsLock = Any()
  private val streams =
    object : LinkedHashMap<String, UpstreamStream>(MAX_REGISTERED_STREAMS, 0.75f, true) {
      override fun removeEldestEntry(
        eldest: MutableMap.MutableEntry<String, UpstreamStream>?,
      ): Boolean = size > MAX_REGISTERED_STREAMS
    }

  private val workerPool =
    Executors.newCachedThreadPool { r ->
      Thread(r, "yt-chunked-proxy-worker").apply { isDaemon = true }
    }

  @Volatile
  private var serverPort: Int = -1

  @Volatile
  private var httpClientRef: OkHttpClient? = null

  private val startLock = Any()

  private fun ensureStarted(client: OkHttpClient): Int {
    httpClientRef = client
    val existing = serverPort
    if (existing > 0) return existing
    synchronized(startLock) {
      if (serverPort > 0) return serverPort
      val server = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
      val port = server.localPort
      serverPort = port
      Thread(
        {
          while (!server.isClosed) {
            try {
              val socket = server.accept()
              workerPool.execute { handleClient(socket) }
            } catch (t: Throwable) {
              if (!server.isClosed) {
                Log.w(TAG, "Accept error: ${t.message}")
              }
            }
          }
        },
        "yt-chunked-proxy-accept",
      ).apply {
        isDaemon = true
        start()
      }
      Log.i(TAG, "Started YouTubeChunkedProxy on 127.0.0.1:$port")
      return port
    }
  }

  /**
   * Wraps a direct googlevideo.com DASH URL in a local 127.0.0.1 chunked proxy URL.
   * Returns the original URL unchanged if wrapping fails or contentLength cannot be determined.
   */
  fun wrap(upstreamUrl: String, client: OkHttpClient, knownLength: Long = -1L): String {
    return try {
      val clen =
        if (knownLength > 0L) {
          knownLength
        } else {
          extractClenFromUrl(upstreamUrl) ?: probeContentLength(upstreamUrl, client)
        }
      if (clen <= 0L) {
        return upstreamUrl
      }
      val port = ensureStarted(client)
      val id = idCounter.getAndIncrement().toString()
      synchronized(streamsLock) {
        streams[id] = UpstreamStream(upstreamUrl, clen)
      }
      "http://127.0.0.1:$port/yt/$id"
    } catch (t: Throwable) {
      Log.w(TAG, "Failed to wrap URL in chunked proxy: ${t.message}")
      upstreamUrl
    }
  }

  private fun extractClenFromUrl(url: String): Long? =
    runCatching {
      Uri.parse(url).getQueryParameter("clen")?.toLongOrNull()?.takeIf { it > 0L }
    }.getOrNull()

  private fun buildRangeUrl(baseUrl: String, start: Long, end: Long, rn: Int): String {
    val sep = if (baseUrl.contains('?')) '&' else '?'
    return "$baseUrl${sep}range=$start-$end&rn=$rn"
  }

  private fun probeContentLength(url: String, client: OkHttpClient): Long {
    return try {
      val req =
        Request.Builder()
          .url(url)
          .get()
          .header("User-Agent", STREAM_USER_AGENT)
          .header("Range", "bytes=0-0")
          .build()
      client.newCall(req).execute().use { resp ->
        if (resp.code !in 200..299) return -1L
        val cr = resp.header("Content-Range")
        if (cr != null) {
          CONTENT_RANGE_TOTAL_REGEX.find(cr)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: -1L
        } else {
          resp.header("Content-Length")?.toLongOrNull() ?: -1L
        }
      }
    } catch (_: Throwable) {
      -1L
    }
  }

  private fun handleClient(socket: Socket) {
    socket.use { sock ->
      try {
        sock.tcpNoDelay = true
        sock.soTimeout = 15_000
        val reader = BufferedReader(InputStreamReader(BufferedInputStream(sock.getInputStream())))
        val requestLine = reader.readLine() ?: return
        val parts = requestLine.split(' ')
        if (parts.size < 2) return
        val method = parts[0].uppercase()
        val path = parts[1].substringBefore('?')

        var rangeHeader: String? = null
        while (true) {
          val line = reader.readLine() ?: break
          if (line.isEmpty()) break
          val colon = line.indexOf(':')
          if (colon > 0) {
            val name = line.substring(0, colon).trim()
            if (name.equals("Range", ignoreCase = true)) {
              rangeHeader = line.substring(colon + 1).trim()
            }
          }
        }

        val out = BufferedOutputStream(sock.getOutputStream(), COPY_BUFFER_BYTES)
        if (!path.startsWith("/yt/")) {
          writeSimpleError(out, 404, "Not Found")
          return
        }
        val id = path.removePrefix("/yt/")
        val stream = synchronized(streamsLock) { streams[id] }
        val client = httpClientRef
        if (stream == null || client == null) {
          writeSimpleError(out, 404, "Stream Not Found")
          return
        }

        val total = stream.contentLength
        var start = 0L
        var end = total - 1L
        var isRange = false

        if (rangeHeader != null) {
          val m = RANGE_REGEX.matchEntire(rangeHeader)
          if (m != null) {
            isRange = true
            start = m.groupValues[1].toLongOrNull() ?: 0L
            val parsedEnd = m.groupValues[2].toLongOrNull()
            if (parsedEnd != null && parsedEnd < end) {
              end = parsedEnd
            }
          }
        }

        if (start < 0L || start >= total || end < start) {
          val hdr =
            "HTTP/1.1 416 Range Not Satisfiable\r\n" +
              "Content-Range: bytes */$total\r\n" +
              "Content-Length: 0\r\n" +
              "Connection: close\r\n\r\n"
          out.write(hdr.toByteArray(Charsets.US_ASCII))
          out.flush()
          return
        }

        val responseLen = end - start + 1L
        val statusLine = if (isRange) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"
        val headers = StringBuilder()
        headers.append(statusLine).append("\r\n")
        headers.append("Accept-Ranges: bytes\r\n")
        headers.append("Content-Type: application/octet-stream\r\n")
        headers.append("Content-Length: ").append(responseLen).append("\r\n")
        if (isRange) {
          headers.append("Content-Range: bytes ").append(start).append('-').append(end)
            .append('/').append(total).append("\r\n")
        }
        headers.append("Connection: close\r\n\r\n")
        out.write(headers.toString().toByteArray(Charsets.US_ASCII))
        out.flush()

        if (method == "HEAD") return

        val buf = ByteArray(COPY_BUFFER_BYTES)
        var cursor = start

        while (cursor <= end) {
          val chunkEnd = minOf(cursor + CHUNK_BYTES - 1L, end)
          var fetched = false
          var attempt = 0
          while (!fetched && attempt < 3) {
            attempt++
            val rn = stream.requestCounter.incrementAndGet()
            val chunkUrl = buildRangeUrl(stream.url, cursor, chunkEnd, rn)
            val req =
              Request.Builder()
                .url(chunkUrl)
                .get()
                .header("User-Agent", STREAM_USER_AGENT)
                .build()
            try {
              client.newCall(req).execute().use { resp ->
                if (resp.code !in 200..299) {
                  if (attempt >= 3) {
                    Log.w(TAG, "Upstream HTTP ${resp.code} at $cursor-$chunkEnd (rn=$rn)")
                    return
                  }
                } else {
                  val bodyStream = resp.body?.byteStream() ?: return
                  var writtenInChunk = 0L
                  while (true) {
                    val n = bodyStream.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    writtenInChunk += n
                  }
                  out.flush()
                  if (writtenInChunk <= 0L) return
                  cursor += writtenInChunk
                  fetched = true
                }
              }
            } catch (_: IOException) {
              if (sock.isClosed || sock.isOutputShutdown) return
              if (attempt >= 3) return
            }
          }
          if (!fetched) return
        }
      } catch (_: IOException) {
        // Normal when mpv cancels/seeks mid-stream.
      } catch (t: Throwable) {
        Log.w(TAG, "Proxy handler error: ${t.message}")
      }
    }
  }

  private fun writeSimpleError(out: BufferedOutputStream, code: Int, reason: String) {
    val resp =
      "HTTP/1.1 $code $reason\r\n" +
        "Content-Length: 0\r\n" +
        "Connection: close\r\n\r\n"
    out.write(resp.toByteArray(Charsets.US_ASCII))
    out.flush()
  }
}
