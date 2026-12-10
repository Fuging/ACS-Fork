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

  object Starting : McpServerState()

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
      state = McpServerState.Starting
    }

    scope.launch {
      val tools = McpHttpServer.defaultTools(projectDir, shellPath, env, gradleArgs)
      // Port 0 = let the OS pick a free port, so a stale socket or another dev server can't collide.
      val httpServer = McpHttpServer(0, auth, tools)
      try {
        httpServer.start(START_TIMEOUT_MS, true)
        server = httpServer
        val port = httpServer.listeningPort

        val tunnelResult = tunnel.start(port, cloudflaredPath?.let { File(it) }, env)
        if (tunnelResult.isFailure) {
          httpServer.stopServer()
          server = null
          state = McpServerState.Failed(tunnelResult.exceptionOrNull()?.message ?: "Tunnel failed to start.")
          return@launch
        }

        state =
            McpServerState.Running(
                publicUrl = tunnelResult.getOrThrow(),
                localPort = port,
                token = auth.getOrCreateToken(),
            )
      } catch (e: Exception) {
        runCatching { httpServer.stopServer() }
        tunnel.stop()
        server = null
        state = McpServerState.Failed(e.message ?: "Failed to start MCP server.")
      }
    }
  }

  fun stop() {
    tunnel.stop()
    server?.stopServer()
    server = null
    state = McpServerState.Stopped
  }

  /** Issues a new token (old URL/token stop working immediately) and refreshes a running state. */
  fun rotateToken(): String {
    val fresh = auth.rotateToken()
    val current = state
    if (current is McpServerState.Running) {
      state = current.copy(token = fresh)
    }
    return fresh
  }

  companion object {
    private const val START_TIMEOUT_MS = 5000

    @Volatile private var instance: McpServerController? = null

    fun getInstance(context: Context): McpServerController =
        instance
            ?: synchronized(this) {
              instance ?: McpServerController(context.applicationContext).also { instance = it }
            }
  }
}
