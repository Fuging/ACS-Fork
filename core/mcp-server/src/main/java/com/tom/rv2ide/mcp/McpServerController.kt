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
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet

sealed class McpServerState {
  object Stopped : McpServerState()

  /** [detail] says what is going on (e.g. "retrying in 15s") and may be empty. */
  data class Starting(val detail: String = "") : McpServerState()

  data class Running(val publicUrl: String, val localPort: Int, val token: String) : McpServerState() {
    /** URL that already carries the secret: paste this into a Claude custom connector. */
    val connectorUrl: String
      get() = "$publicUrl/mcp/$token"

    /** URL without the secret, for clients that can send an `Authorization: Bearer` header. */
    val plainUrl: String
      get() = "$publicUrl/mcp"
  }

  data class Failed(val message: String) : McpServerState()
}

/**
 * Single entry point for the UI. Owns the HTTP server and the tunnel together, so "start"/"stop" is
 * one action. Work runs on the controller's own scope, so it survives the sidebar view being
 * destroyed; the UI just observes [state] through a listener.
 */
class McpServerController private constructor(appContext: Context) {

  private val log = McpLog.get().also { it.init(appContext) }
  private val auth = McpAuth(appContext)
  private val tunnel = CloudflaredTunnelManager(appContext)
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val mainHandler = Handler(Looper.getMainLooper())
  private val listeners = CopyOnWriteArraySet<(McpServerState) -> Unit>()

  @Volatile private var server: McpHttpServer? = null

  @Volatile
  var state: McpServerState = McpServerState.Stopped
    private set(value) {
      field = value
      mainHandler.post { listeners.forEach { it(value) } }
    }

  fun addListener(listener: (McpServerState) -> Unit) {
    listeners.add(listener)
  }

  fun removeListener(listener: (McpServerState) -> Unit) {
    listeners.remove(listener)
  }

  /**
   * Starts the server and tunnel in the background. [projectDir] is evaluated on every tool call,
   * so switching projects while the server runs is safe. No-op if already starting/running.
   */
  fun start(
      projectDir: ProjectDirProvider,
      shellPath: String,
      env: Map<String, String>,
      gradleArgs: List<String>,
      cloudflaredPath: String?,
  ) {
    synchronized(this) {
      if (state is McpServerState.Starting || state is McpServerState.Running) return
      state = McpServerState.Starting()
    }

    log.i(TAG, "Start requested. shell=$shellPath, cloudflared(terminal)=$cloudflaredPath")
    log.i(TAG, "Gradle args: ${gradleArgs.joinToString(" ")}")
    log.i(TAG, "env: HOME=${env["HOME"]}, JAVA_HOME=${env["JAVA_HOME"]}, ANDROID_HOME=${env["ANDROID_HOME"]}")

    scope.launch {
      val tools = McpHttpServer.defaultTools(projectDir, shellPath, env, gradleArgs)
      // Port 0 = let the OS pick a free port, so a stale socket or another dev server can't collide.
      val httpServer = McpHttpServer(0, auth, tools)
      try {
        httpServer.start(START_TIMEOUT_MS, true)
        server = httpServer
        val port = httpServer.listeningPort
        log.i(TAG, "HTTP server listening on 127.0.0.1:$port")

        val tunnelResult =
            tunnel.start(
                port,
                cloudflaredPath?.let { File(it) },
                env,
                onExit = { exitCode -> onTunnelDied(exitCode) },
                onProgress = { detail -> state = McpServerState.Starting(detail) },
            )
        if (tunnelResult.isFailure) {
          val detail = tunnelResult.exceptionOrNull()?.message
          log.e(TAG, "Tunnel could not be started: $detail")
          httpServer.stopServer()
          server = null
          state = McpServerState.Failed(shortMessage(detail, "tunnel failed to start"))
          return@launch
        }

        val publicUrl = tunnelResult.getOrThrow()
        val token = auth.getOrCreateToken()
        state = McpServerState.Starting("waiting for DNS of the new URL to propagate...")
        awaitDnsPropagation(publicUrl)
        log.i(TAG, "Server is up. Public host: $publicUrl")
        state = McpServerState.Running(publicUrl = publicUrl, localPort = port, token = token)
      } catch (e: Exception) {
        log.e(TAG, "Failed to start the MCP server", e)
        runCatching { httpServer.stopServer() }
        tunnel.stop()
        server = null
        state = McpServerState.Failed(shortMessage(e.message, "failed to start the MCP server"))
      }
    }
  }

  /**
   * A fresh *.trycloudflare.com name needs 10-60 s before DNS resolvers know it. Asking this phone's
   * own resolver would be wrong twice over: it keeps answering "no such host" from its negative cache
   * (so this check would fail long after the name works for everyone else) and it would make the
   * phone remember that failure for the user's own browser too. So ask public DNS-over-HTTPS
   * resolvers instead: they are reached by their well-known names and never see this phone's cache.
   * Gives up after [DNS_TIMEOUT_MS] with a warning and carries on.
   */
  private fun awaitDnsPropagation(publicUrl: String) {
    val host = java.net.URI(publicUrl).host ?: return
    val started = System.currentTimeMillis()
    var attempt = 0
    while (System.currentTimeMillis() - started < DNS_TIMEOUT_MS) {
      attempt++
      for (endpoint in dohEndpoints) {
        val answer = queryDoh(endpoint, host)
        if (answer != null) {
          log.i(TAG, "DNS for $host is live after ${(System.currentTimeMillis() - started) / 1000}s " +
              "(${java.net.URI(endpoint).host} answered $answer).")
          return
        }
      }
      if (attempt % 3 == 1) log.i(TAG, "DNS for $host is not published yet; waiting...")
      Thread.sleep(3000)
    }
    log.w(TAG, "DNS for $host could not be confirmed within ${DNS_TIMEOUT_MS / 1000}s. " +
        "The tunnel is registered, so the URL usually starts working shortly; if Claude cannot connect, wait a minute and retry.")
  }

  /** Returns the first A/AAAA record of [host] from a DNS-over-HTTPS JSON endpoint, or null. */
  private fun queryDoh(endpoint: String, host: String): String? =
      try {
        val conn = java.net.URI("$endpoint?name=$host&type=A").toURL().openConnection() as java.net.HttpURLConnection
        conn.connectTimeout = 4000
        conn.readTimeout = 4000
        conn.setRequestProperty("Accept", "application/dns-json")
        if (conn.responseCode != 200) {
          null
        } else {
          val body = conn.inputStream.bufferedReader().use { it.readText() }
          conn.disconnect()
          val json = org.json.JSONObject(body)
          val answers = json.optJSONArray("Answer")
          var found: String? = null
          if (json.optInt("Status", -1) == 0 && answers != null) {
            for (i in 0 until answers.length()) {
              val record = answers.optJSONObject(i) ?: continue
              if (record.optInt("type") == 1 || record.optInt("type") == 28) {
                found = record.optString("data").ifEmpty { null }
                if (found != null) break
              }
            }
          }
          found
        }
      } catch (e: Exception) {
        null
      }

  /** cloudflared died after the tunnel was up: the public URL is dead, so shut everything down. */
  private fun onTunnelDied(exitCode: Int) {
    if (state !is McpServerState.Running) return
    log.e(TAG, "The tunnel process died unexpectedly (exit code $exitCode). Stopping the server.")
    server?.stopServer()
    server = null
    state = McpServerState.Failed("tunnel stopped unexpectedly (exit code $exitCode)")
  }

  /** First non-blank line, trimmed to fit the status line; the full text is in the log. */
  private fun shortMessage(text: String?, fallback: String): String =
      text?.lineSequence()?.map { it.trim() }?.firstOrNull { it.isNotEmpty() }?.take(180) ?: fallback

  fun stop() {
    log.i(TAG, "Stop requested")
    tunnel.stop()
    server?.stopServer()
    server = null
    state = McpServerState.Stopped
  }

  /** Issues a new token (old URL/token stop working immediately) and refreshes a running state. */
  fun rotateToken(): String {
    val fresh = auth.rotateToken()
    log.i(TAG, "Token rotated; the previous URL and token no longer work")
    val current = state
    if (current is McpServerState.Running) {
      state = current.copy(token = fresh)
    }
    return fresh
  }

  companion object {
    private const val TAG = "server"
    private const val START_TIMEOUT_MS = 5000
    private const val DNS_TIMEOUT_MS = 30_000L

    /** DNS-over-HTTPS JSON endpoints used to see when a new tunnel name is published (public so tests can point elsewhere). */
    @Volatile
    var dohEndpoints: List<String> = listOf("https://cloudflare-dns.com/dns-query", "https://dns.google/resolve")

    @Volatile private var instance: McpServerController? = null

    fun getInstance(context: Context): McpServerController =
        instance
            ?: synchronized(this) {
              instance ?: McpServerController(context.applicationContext).also { instance = it }
            }
  }
}
