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
import android.net.ConnectivityManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.regex.Pattern

/**
 * Runs a `cloudflared` quick tunnel that exposes the loopback MCP server at a random
 * `https://<random-words>.trycloudflare.com` URL (no Cloudflare account needed).
 *
 * Android has no `/etc/resolv.conf`, so the upstream static cloudflared binary cannot resolve any
 * host name ("lookup api.trycloudflare.com on [::1]:53: connection refused"). We therefore run a
 * cloudflared built by this repository's `build-cloudflared.yml` workflow, whose DNS resolver reads
 * `$ACS_RESOLV_CONF`, and write that file from the device's real DNS servers before every start.
 *
 * This class only manages the tunnel process. Authentication is enforced by [McpHttpServer].
 */
class CloudflaredTunnelManager(private val context: Context) {

  private val log = McpLog.get()

  @Volatile private var process: Process? = null
  @Volatile private var stopping = false

  private val binDir: File
    get() = File(context.filesDir, "mcp-bin").apply { mkdirs() }

  private val patchedBinary: File
    get() = File(binDir, "cloudflared-acs")

  private val resolvConf: File
    get() = File(binDir, "resolv.conf")

  /**
   * Returns a usable cloudflared: [preferred] (a build installed in the ACS terminal) if present,
   * otherwise the DNS-patched release binary, downloaded once and re-downloaded when its published
   * SHA-256 changes.
   */
  suspend fun ensureBinary(preferred: File? = null): Result<File> =
      withContext(Dispatchers.IO) {
        if (preferred != null && preferred.isFile && preferred.canExecute()) {
          log.i(TAG, "Using cloudflared installed in the ACS terminal: ${preferred.path}")
          return@withContext Result.success(preferred)
        }

        // An unpatched binary downloaded by an earlier version cannot resolve DNS on Android.
        File(binDir, "cloudflared").delete()

        val assetName = "cloudflared-linux-${preferredAbi()}"
        val remoteSha = fetchChecksum("$RELEASE_BASE/$assetName.sha256")
        val local = patchedBinary

        if (local.isFile && local.canExecute()) {
          when {
            remoteSha == null -> {
              log.w(TAG, "Could not check for a newer cloudflared (offline?); using the cached one.")
              return@withContext Result.success(local)
            }
            sha256Of(local) == remoteSha -> {
              log.i(TAG, "Cached cloudflared is up to date (sha256 ${remoteSha.take(12)}...).")
              return@withContext Result.success(local)
            }
            else -> log.i(TAG, "A newer cloudflared build was published; downloading it.")
          }
        }

        if (remoteSha == null) {
          return@withContext Result.failure(
              IllegalStateException(
                  "cloudflared is not available: $RELEASE_BASE/$assetName.sha256 is unreachable. " +
                      "Check the internet connection, and that the 'Build cloudflared for ACS' workflow has run.",
              ),
          )
        }
        download(assetName, remoteSha, local)
      }

  /**
   * Starts a quick tunnel to `http://127.0.0.1:<localPort>` and returns its public https base URL.
   *
   * Cloudflare's free quick-tunnel API sporadically answers `429 ... Tunnelstore request failed`
   * (a rate limit that clears within seconds; verified from a separate network), so creation is
   * retried a few times with growing pauses. [onProgress] reports what is happening for the UI, and
   * [onExit] is called (from a background thread) if cloudflared dies later, after it was ready.
   */
  suspend fun start(
      localPort: Int,
      preferredBinary: File?,
      env: Map<String, String>,
      onExit: ((Int) -> Unit)? = null,
      onProgress: (String) -> Unit = {},
  ): Result<String> =
      withContext(Dispatchers.IO) {
        stop()
        stopping = false
        onProgress("preparing cloudflared...")
        val binary = ensureBinary(preferredBinary).getOrElse { return@withContext Result.failure(it) }

        val tunnelEnv: Map<String, String>
        try {
          val env2 = HashMap<String, String>(env)
          env2["ACS_RESOLV_CONF"] = writeResolvConf().absolutePath
          // Go's Linux build does not know Android's certificate store.
          if (File(ANDROID_CA_DIR).isDirectory) env2["SSL_CERT_DIR"] = ANDROID_CA_DIR
          logVersion(binary, env2)
          tunnelEnv = env2
        } catch (e: Exception) {
          log.e(TAG, "Failed to prepare cloudflared", e)
          return@withContext Result.failure(IllegalStateException("Failed to prepare cloudflared: ${e.message}", e))
        }

        var last: Attempt.Failed? = null
        for (attempt in 1..MAX_ATTEMPTS) {
          if (attempt > 1) {
            val pause = RETRY_PAUSES_SECONDS[attempt - 2]
            val why = if (last?.rateLimited == true) "Cloudflare is rate-limiting new free tunnels" else "tunnel creation failed"
            log.w(TAG, "$why; retrying in ${pause}s (attempt $attempt of $MAX_ATTEMPTS)")
            onProgress("$why, retrying in ${pause}s (attempt $attempt/$MAX_ATTEMPTS)")
            delay(pause * 1000L)
          } else {
            onProgress("creating the tunnel...")
          }
          stopping = false
          when (val result = attemptOnce(binary, tunnelEnv, localPort, onExit)) {
            is Attempt.Ready -> return@withContext Result.success(result.url)
            is Attempt.Failed -> {
              last = result
              if (!result.retryable) break
            }
          }
        }

        val failure = last ?: Attempt.Failed("unknown error", retryable = false, rateLimited = false)
        val message =
            if (failure.rateLimited) {
              "Cloudflare rejected the creation of a free tunnel (HTTP 429) $MAX_ATTEMPTS times in a row. " +
                  "Wait a few minutes (or switch between Wi-Fi and mobile data) and press Start again."
            } else {
              failure.message
            }
        log.e(TAG, "Giving up: $message")
        Result.failure(IllegalStateException(message))
      }

  private sealed class Attempt {
    class Ready(val url: String) : Attempt()

    class Failed(val message: String, val retryable: Boolean, val rateLimited: Boolean) : Attempt()
  }

  /** One launch of cloudflared. Returns the public URL once the tunnel is registered, or a failure. */
  private fun attemptOnce(
      binary: File,
      tunnelEnv: Map<String, String>,
      localPort: Int,
      onExit: ((Int) -> Unit)?,
  ): Attempt {
    return try {
      // http2 instead of the default QUIC: UDP is blocked on many mobile networks.
      val command =
          listOf(
              binary.absolutePath,
              "tunnel",
              "--no-autoupdate",
              "--protocol",
              "http2",
              "--url",
              "http://127.0.0.1:$localPort",
          )
      log.i(TAG, "Starting: ${command.joinToString(" ")}")
      val builder = ProcessBuilder(command).redirectErrorStream(true)
      builder.environment().putAll(tunnelEnv)
      val proc = builder.start()
      process = proc

      val urlRef = AtomicReference<String?>(null)
      val urlLatch = CountDownLatch(1)
      val connectedLatch = CountDownLatch(1)
      val recent = ArrayDeque<String>()

      // Keep draining output for the whole life of the process: if nobody reads the pipe,
      // cloudflared blocks on a full buffer and the tunnel silently stalls. Every line is logged.
      val reader =
          Thread(
              {
                try {
                  proc.inputStream.bufferedReader().forEachLine { line ->
                    log.i("cloudflared", line)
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
                val code = runCatching { proc.waitFor() }.getOrDefault(-1)
                log.w(TAG, "cloudflared exited with code $code")
                val wasReady = urlRef.get() != null
                urlLatch.countDown()
                connectedLatch.countDown()
                if (wasReady && !stopping) onExit?.invoke(code)
              },
              "cloudflared-output",
          )
      reader.isDaemon = true
      reader.start()

      val signalled = urlLatch.await(URL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
      val url = urlRef.get()
      if (url == null) {
        stopping = true
        proc.destroyForcibly()
        process = null
        val lines = synchronized(recent) { recent.toList() }
        val lastLine = lines.lastOrNull { it.contains("ERR") || it.contains("failed") } ?: lines.lastOrNull().orEmpty()
        val joined = lines.joinToString("\n")
        val rateLimited = joined.contains("status 429")
        val transient =
            rateLimited ||
                Regex("status 5\\d\\d").containsMatchIn(joined) ||
                joined.contains("failed to request quick Tunnel") ||
                joined.contains("failed to unmarshal quick Tunnel") ||
                !signalled
        val reason =
            if (signalled) "cloudflared exited before it printed a tunnel URL"
            else "timed out waiting for the tunnel URL"
        log.e(TAG, "Tunnel attempt failed: $reason. Last output: $lastLine")
        return Attempt.Failed("$reason. $lastLine".trim(), retryable = transient, rateLimited = rateLimited)
      }

      log.i(TAG, "Tunnel URL assigned: $url (waiting for the edge connection)")
      val connected = connectedLatch.await(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
      if (connected) log.i(TAG, "Tunnel connection registered.")
      else log.w(TAG, "No 'Registered tunnel connection' line yet; the URL may take a moment to work.")
      Attempt.Ready(url)
    } catch (e: Exception) {
      log.e(TAG, "Failed to start cloudflared", e)
      Attempt.Failed("Failed to start cloudflared: ${e.message}", retryable = false, rateLimited = false)
    }
  }

  fun stop() {
    stopping = true
    process?.destroyForcibly()
    process = null
  }

  /** Writes the device's DNS servers (plus public fallbacks) where the patched resolver reads them. */
  private fun writeResolvConf(): File {
    val servers = LinkedHashSet<String>()
    try {
      val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
      val network = cm.activeNetwork
      val link = if (network != null) cm.getLinkProperties(network) else null
      link?.dnsServers?.forEach { address -> address.hostAddress?.let { servers.add(it) } }
    } catch (e: Exception) {
      log.w(TAG, "Could not read the system DNS servers: ${e.message}")
    }
    val system = servers.toList()
    servers.add("1.1.1.1")
    servers.add("8.8.8.8")
    val file = resolvConf
    file.writeText(servers.joinToString("\n") { "nameserver $it" } + "\noptions timeout:2 attempts:2\n")
    log.i(TAG, "DNS for cloudflared (${file.path}): system=$system, plus 1.1.1.1 and 8.8.8.8")
    return file
  }

  /** Runs `cloudflared --version` (max 5 s, so a hanging binary cannot block Start) and logs it. */
  private fun logVersion(binary: File, env: Map<String, String>) {
    val output = StringBuffer()
    try {
      val builder = ProcessBuilder(binary.absolutePath, "--version").redirectErrorStream(true)
      builder.environment().putAll(env)
      val p = builder.start()
      val reader =
          Thread(
              {
                try {
                  p.inputStream.bufferedReader().useLines { lines ->
                    lines.take(5).forEach { output.append(it).append('\n') }
                  }
                } catch (_: Exception) {
                  // process killed
                }
              },
              "cloudflared-version",
          )
      reader.isDaemon = true
      reader.start()
      if (!p.waitFor(5, TimeUnit.SECONDS)) {
        p.destroyForcibly()
        log.w(TAG, "cloudflared --version did not finish within 5 s")
      }
      reader.join(500)
    } catch (e: Exception) {
      throw IllegalStateException("Cannot execute ${binary.path}: ${e.message}", e)
    }
    log.i(TAG, "cloudflared --version: ${output.toString().trim().lineSequence().firstOrNull().orEmpty()}")
  }

  private fun fetchChecksum(url: String): String? =
      try {
        val conn = java.net.URI(url).toURL().openConnection() as HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 10_000
        conn.instanceFollowRedirects = true
        if (conn.responseCode != HttpURLConnection.HTTP_OK) {
          log.w(TAG, "Checksum request failed: HTTP ${conn.responseCode} for $url")
          null
        } else {
          val text = conn.inputStream.bufferedReader().use { it.readText() }.trim().lowercase()
          conn.disconnect()
          text.takeIf { SHA256_PATTERN.matcher(it).matches() }
        }
      } catch (e: Exception) {
        log.w(TAG, "Could not fetch checksum ($url): ${e.message}")
        null
      }

  private fun download(assetName: String, expectedSha: String, target: File): Result<File> {
    val url = "$RELEASE_BASE/$assetName"
    val tmp = File(binDir, "cloudflared-acs.part")
    return try {
      log.i(TAG, "Downloading $url")
      val started = System.currentTimeMillis()
      val conn = java.net.URI(url).toURL().openConnection() as HttpURLConnection
      conn.connectTimeout = 15_000
      conn.readTimeout = 60_000
      conn.instanceFollowRedirects = true
      if (conn.responseCode != HttpURLConnection.HTTP_OK) {
        throw IllegalStateException("HTTP ${conn.responseCode}")
      }
      val digest = MessageDigest.getInstance("SHA-256")
      conn.inputStream.use { input ->
        DigestOutputStream(tmp.outputStream(), digest).use { out -> input.copyTo(out) }
      }
      conn.disconnect()

      val actual = digest.digest().joinToString("") { "%02x".format(it) }
      if (actual != expectedSha) {
        throw IllegalStateException("checksum mismatch (expected ${expectedSha.take(12)}..., got ${actual.take(12)}...)")
      }
      if (!isElf(tmp)) throw IllegalStateException("downloaded file is not an executable (ELF) binary")

      target.delete()
      if (!tmp.renameTo(target)) throw IllegalStateException("could not move the downloaded file into place")
      target.setExecutable(true, false)
      log.i(TAG, "Downloaded ${target.length() / 1024} KB in ${System.currentTimeMillis() - started} ms, sha256 ${actual.take(12)}... verified.")
      Result.success(target)
    } catch (e: Exception) {
      tmp.delete()
      log.e(TAG, "Download failed", e)
      Result.failure(IllegalStateException("Could not download cloudflared: ${e.message}", e))
    }
  }

  private fun sha256Of(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
      val buffer = ByteArray(64 * 1024)
      while (true) {
        val n = input.read(buffer)
        if (n < 0) break
        digest.update(buffer, 0, n)
      }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
  }

  private fun isElf(file: File): Boolean =
      file.inputStream().use { input ->
        val magic = ByteArray(4)
        input.read(magic) == 4 &&
            magic[0] == 0x7f.toByte() &&
            magic[1] == 'E'.code.toByte() &&
            magic[2] == 'L'.code.toByte() &&
            magic[3] == 'F'.code.toByte()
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
    const val TAG = "tunnel"

    // Published by .github/workflows/build-cloudflared.yml. Change the owner if you fork the fork.
    const val RELEASE_BASE = "https://github.com/Fuging/ACS-Fork/releases/download/mcp-cloudflared"

    const val ANDROID_CA_DIR = "/system/etc/security/cacerts"

    // Real tunnel hosts look like https://some-random-words.trycloudflare.com. The negative
    // lookahead skips https://api.trycloudflare.com, which cloudflared also prints (e.g. in errors).
    val URL_PATTERN: Pattern = Pattern.compile("https://(?!api\\.)[a-z0-9-]+\\.trycloudflare\\.com")
    val SHA256_PATTERN: Pattern = Pattern.compile("[0-9a-f]{64}")
    const val MAX_ATTEMPTS = 5

    // Pauses before attempts 2..5. A rate limit seen from another network cleared within ~15 s.
    val RETRY_PAUSES_SECONDS = intArrayOf(5, 15, 30, 45)
    const val URL_TIMEOUT_SECONDS = 30L
    const val CONNECT_TIMEOUT_SECONDS = 15L
  }
}
