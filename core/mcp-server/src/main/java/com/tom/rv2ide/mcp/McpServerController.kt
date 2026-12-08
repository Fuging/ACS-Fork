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

sealed class McpServerState {
  object Stopped : McpServerState()
  object Starting : McpServerState()
  data class Running(val publicUrl: String, val localPort: Int, val token: String) : McpServerState()
  data class Failed(val message: String) : McpServerState()
}

/**
 * Single entry point the UI (sidebar fragment) talks to. Owns the HTTP server
 * lifecycle and the cloudflared tunnel lifecycle together so "start" / "stop"
 * is one action from the user's perspective.
 */
class McpServerController(private val appContext: Context) {

  private val auth = McpAuth(appContext)
  private val tunnel = CloudflaredTunnelManager(appContext)
  private var server: McpHttpServer? = null

  var state: McpServerState = McpServerState.Stopped
    private set

  suspend fun start(projectDir: File, shellPath: String, port: Int = 8765): McpServerState {
    if (state is McpServerState.Running) return state
    state = McpServerState.Starting

    val tools = McpHttpServer.defaultTools(projectDir, shellPath)
    val httpServer = McpHttpServer(port, auth, tools)
    return try {
      withContext(Dispatchers.IO) { httpServer.start(NanoHttpStartTimeoutMs, false) }
      server = httpServer

      val tunnelResult = tunnel.start(port)
      if (tunnelResult.isFailure) {
        httpServer.stopServer()
        server = null
        state = McpServerState.Failed(tunnelResult.exceptionOrNull()?.message ?: "Tunnel failed to start.")
        return state
      }

      state =
          McpServerState.Running(
              publicUrl = tunnelResult.getOrThrow(),
              localPort = port,
              token = auth.getOrCreateToken(),
          )
      state
    } catch (e: Exception) {
      state = McpServerState.Failed(e.message ?: "Failed to start MCP server.")
      state
    }
  }

  fun stop() {
    tunnel.stop()
    server?.stopServer()
    server = null
    state = McpServerState.Stopped
  }

  fun rotateToken(): String = auth.rotateToken()

  companion object {
    private const val NanoHttpStartTimeoutMs = 5000

    @Volatile private var instance: McpServerController? = null

    fun getInstance(context: Context): McpServerController =
        instance ?: synchronized(this) {
          instance ?: McpServerController(context.applicationContext).also { instance = it }
        }
  }
}
