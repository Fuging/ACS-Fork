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
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.URL
import java.util.regex.Pattern

/**
 * Downloads (once) and runs the `cloudflared` quick-tunnel binary, exposing the
 * local MCP server at [localPort] under a random `https://*.trycloudflare.com`
 * URL. No Cloudflare account/token is required for quick tunnels.
 *
 * NOTE: this class only manages the *tunnel* process. It does not implement
 * authentication — that lives in [McpAuth] and is enforced by [McpHttpServer]
 * regardless of how the request reached the device.
 */
class CloudflaredTunnelManager(private val context: Context) {

  private var process: Process? = null

  private val binDir: File
    get() = File(context.filesDir, "mcp-bin").apply { mkdirs() }

  private val binary: File
    get() = File(binDir, "cloudflared")

  /**
   * Ensures the cloudflared binary is present for this device's ABI, downloading
   * it from Cloudflare's official GitHub releases on first use.
   */
  suspend fun ensureBinary(): Result<File> =
      withContext(Dispatchers.IO) {
        if (binary.exists() && binary.canExecute()) {
          return@withContext Result.success(binary)
        }
        try {
          val abi = preferredAbi()
          val url = URL("https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-linux-$abi")
          url.openStream().use { input ->
            binary.outputStream().use { output -> input.copyTo(output) }
          }
          binary.setExecutable(true)
          Result.success(binary)
        } catch (e: Exception) {
          Result.failure(IllegalStateException("Failed to download cloudflared: ${e.message}", e))
        }
      }

  /** Starts a quick tunnel to `http://127.0.0.1:<localPort>` and returns its public URL. */
  suspend fun start(localPort: Int): Result<String> =
      withContext(Dispatchers.IO) {
        val binResult = ensureBinary()
        if (binResult.isFailure) {
          return@withContext Result.failure(binResult.exceptionOrNull()!!)
        }

        try {
          val proc =
              ProcessBuilder(
                      binary.absolutePath,
                      "tunnel",
                      "--url",
                      "http://127.0.0.1:$localPort",
                      "--no-autoupdate",
                  )
                  .redirectErrorStream(true)
                  .start()
          process = proc

          val reader = BufferedReader(InputStreamReader(proc.inputStream))
          val urlPattern = Pattern.compile("https://[\\w.-]+\\.trycloudflare\\.com")

          var line: String?
          var foundUrl: String? = null
          val deadline = System.currentTimeMillis() + 20_000
          while (System.currentTimeMillis() < deadline) {
            line = reader.readLine() ?: break
            val matcher = urlPattern.matcher(line)
            if (matcher.find()) {
              foundUrl = matcher.group()
              break
            }
          }

          if (foundUrl == null) {
            proc.destroy()
            Result.failure(IllegalStateException("Timed out waiting for cloudflared tunnel URL."))
          } else {
            Result.success(foundUrl)
          }
        } catch (e: Exception) {
          Result.failure(IllegalStateException("Failed to start cloudflared: ${e.message}", e))
        }
      }

  fun stop() {
    process?.destroy()
    process = null
  }

  private fun preferredAbi(): String {
    val supported = android.os.Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
    return when {
      supported.contains("arm64") -> "arm64"
      supported.contains("arm") -> "arm"
      supported.contains("x86_64") -> "amd64"
      else -> "arm64"
    }
  }
}
