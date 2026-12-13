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
        state = McpServerState.Starting("waiting for the public URL to become reachable...")
        awaitPublicUrl(publicUrl, token)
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
   * A fresh *.trycloudflare.com name needs ~10-20 s before it resolves everywhere. Before reporting
   * "Running", send a GET to our own endpoint through the tunnel: the server answers 405 only if the
   * request really travelled public URL -> Cloudflare -> tunnel -> this server (and passed auth).
   * Gives up after [PUBLIC_URL_TIMEOUT_MS] with a warning; this device's DNS may lag behind others.
   */
  private fun awaitPublicUrl(publicUrl: String, token: String) {
    val deadline = System.currentTimeMillis() + PUBLIC_URL_TIMEOUT_MS
    var attempt = 0
    var lastNote = ""
    while (System.currentTimeMillis() < deadline) {
      attempt++
      try {
        val conn = java.net.URI("$publicUrl/mcp/$token").toURL().openConnection() as java.net.HttpURLConnection
        conn.connectTimeout = 4000
        conn.readTimeout = 4000
        conn.requestMethod = "GET"
        val code = conn.responseCode
        conn.disconnect()
        if (code == 405) {
          log.i(TAG, "Public URL reachable end to end (attempt $attempt).")
          return
        }
        lastNote = "HTTP $code"
      } catch (e: Exception) {
        lastNote = e.javaClass.simpleName + ": " + (e.message ?: "")
      }
      if (attempt % 3 == 1) log.i(TAG, "Public URL not reachable yet ($lastNote); waiting...")
      Thread.sleep(2000)
    }
    log.w(TAG, "Public URL still not reachable from this device after ${PUBLIC_URL_TIMEOUT_MS / 1000}s ($lastNote). " +
        "It may still work for Claude; if the connector fails, press Stop and Start again.")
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
    private const val PUBLIC_URL_TIMEOUT_MS = 45_000L

    @Volatile private var instance: McpServerController? = null

    fun getInstance(context: Context): McpServerController =
        instance
            ?: synchronized(this) {
              instance ?: McpServerController(context.applicationContext).also { instance = it }
            }
  }
}
