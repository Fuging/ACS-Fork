/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 */
package com.tom.rv2ide.mcp

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.regex.Pattern

/**
 * Runs a `cloudflared` quick tunnel that exposes the loopback MCP server at a random
 * `https://<random-words>.trycloudflare.com` URL (no Cloudflare account needed).
 *
 * This class only manages the tunnel process. Authentication is enforced by [McpHttpServer].
 */
class CloudflaredTunnelManager(private val context: Context) {

  @Volatile private var process: Process? = null

  private val binDir: File
    get() = File(context.filesDir, "mcp-bin").apply { mkdirs() }

  private val downloadedBinary: File
    get() = File(binDir, "cloudflared")

  /**
   * Returns a usable cloudflared binary: the [preferred] one if present (a `pkg install cloudflared`
   * build, which is patched for Android DNS), otherwise the upstream static binary, downloaded once.
   */
  suspend fun ensureBinary(preferred: File? = null): Result<File> =
      withContext(Dispatchers.IO) {
        if (preferred != null && preferred.isFile && preferred.canExecute()) {
          return@withContext Result.success(preferred)
        }
        if (downloadedBinary.isFile && downloadedBinary.canExecute()) {
          return@withContext Result.success(downloadedBinary)
        }
        try {
          val tmp = File(binDir, "cloudflared.part")
          val url = java.net.URI("https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-linux-${preferredAbi()}").toURL()
          val conn = url.openConnection() as HttpURLConnection
          conn.connectTimeout = 15_000
          conn.readTimeout = 60_000
          conn.instanceFollowRedirects = true
          if (conn.responseCode != HttpURLConnection.HTTP_OK) {
            throw IllegalStateException("HTTP ${conn.responseCode}")
          }
          conn.inputStream.use { input -> tmp.outputStream().use { out -> input.copyTo(out) } }
          conn.disconnect()
          if (!tmp.renameTo(downloadedBinary)) throw IllegalStateException("could not move downloaded file")
          downloadedBinary.setExecutable(true)
          Result.success(downloadedBinary)
        } catch (e: Exception) {
          Result.failure(
              IllegalStateException(
                  "Could not get cloudflared (${e.message}). Run `pkg install cloudflared` in the ACS terminal and try again.",
                  e,
              ),
          )
        }
      }

  /** Starts a quick tunnel to `http://127.0.0.1:<localPort>` and returns its public https base URL. */
  suspend fun start(
      localPort: Int,
      preferredBinary: File?,
      env: Map<String, String>,
  ): Result<String> =
      withContext(Dispatchers.IO) {
        stop()
        val binary = ensureBinary(preferredBinary).getOrElse { return@withContext Result.failure(it) }

        try {
          // http2 instead of the default QUIC: UDP is blocked on many mobile networks.
          val builder =
              ProcessBuilder(
                      binary.absolutePath,
                      "tunnel",
                      "--no-autoupdate",
                      "--protocol",
                      "http2",
                      "--url",
                      "http://127.0.0.1:$localPort",
                  )
                  .redirectErrorStream(true)
          builder.environment().putAll(env)
          val proc = builder.start()
          process = proc

          val urlRef = AtomicReference<String?>(null)
          val urlLatch = CountDownLatch(1)
          val connectedLatch = CountDownLatch(1)
          val recent = ArrayDeque<String>()

          // Keep draining output for the whole life of the process: if nobody reads the pipe,
          // cloudflared blocks on a full buffer and the tunnel silently stalls.
          val reader =
              Thread(
                  {
                    try {
                      proc.inputStream.bufferedReader().forEachLine { line ->
                        synchronized(recent) {
                          recent.addLast(line)
                          if (recent.size > 15) recent.removeFirst()
                        }
                        if (urlRef.get() == null) {
                          val m = URL_PATTERN.matcher(line)
                          if (m.find()) {
                            urlRef.set(m.group())
                            urlLatch.countDown()
                          }
                        }
                        if (line.contains("Registered tunnel connection")) connectedLatch.countDown()
                      }
                    } catch (_: Exception) {
                      // stream closed when the process ends
                    }
                    urlLatch.countDown() // process ended: unblock the waiter
                    connectedLatch.countDown()
                  },
                  "cloudflared-output",
              )
          reader.isDaemon = true
          reader.start()

          val signalled = urlLatch.await(URL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
          val url = urlRef.get()
          if (url == null) {
            val details = synchronized(recent) { recent.joinToString("\n") }
            proc.destroyForcibly()
            process = null
            val reason =
                if (signalled) "cloudflared exited before it printed a tunnel URL."
                else "Timed out waiting for the tunnel URL."
            return@withContext Result.failure(
                IllegalStateException(
                    "$reason If DNS fails on this device, run `pkg install cloudflared` in the ACS terminal.\n$details",
                ),
            )
          }

          // The URL is printed before the edge connection is up; give it a moment so the first request works.
          connectedLatch.await(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
          Result.success(url)
        } catch (e: Exception) {
          Result.failure(IllegalStateException("Failed to start cloudflared: ${e.message}", e))
        }
      }

  fun stop() {
    process?.destroyForcibly()
    process = null
  }

  private fun preferredAbi(): String {
    val abi = android.os.Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
    return when {
      abi.contains("arm64") -> "arm64"
      abi.contains("armeabi") || abi == "arm" -> "arm"
      abi.contains("x86_64") -> "amd64"
      else -> "arm64"
    }
  }

  private companion object {
    // Real tunnel hosts look like https://some-random-words.trycloudflare.com. The negative
    // lookahead skips https://api.trycloudflare.com, which cloudflared also prints (e.g. in errors).
    val URL_PATTERN: Pattern = Pattern.compile("https://(?!api\\.)[a-z0-9-]+\\.trycloudflare\\.com")
    const val URL_TIMEOUT_SECONDS = 30L
    const val CONNECT_TIMEOUT_SECONDS = 15L
  }
}
