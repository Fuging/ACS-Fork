/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 */
package com.tom.rv2ide.mcp

import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Minimal MCP server over the "Streamable HTTP" transport: a single POST
 * endpoint accepting JSON-RPC 2.0 requests and returning a JSON-RPC response
 * body directly (per spec, a server may answer with a plain JSON response
 * instead of opening an SSE stream when no server-initiated messages are
 * needed — true for every tool here, since none of them push progress events).
 *
 * Every request must carry `Authorization: Bearer <token>` — see [McpAuth].
 * There is no "no-auth" mode; this server is reachable from the public
 * internet once tunnelled, so the token is non-optional by design.
 */
class McpHttpServer(
    port: Int,
    private val auth: McpAuth,
    private val tools: List<McpTool>,
) : NanoHTTPD(port) {

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private val toolsByName = tools.associateBy { it.name }

  override fun serve(session: IHTTPSession): Response {
    if (session.method != Method.POST || session.uri != "/mcp") {
      return errorResponse(Response.Status.NOT_FOUND, "Not found. POST JSON-RPC to /mcp.")
    }

    if (!auth.isValid(session.headers["authorization"])) {
      return errorResponse(Response.Status.UNAUTHORIZED, "Missing or invalid bearer token.")
    }

    val body = readBody(session)
    val request =
        try {
          JSONObject(body)
        } catch (e: Exception) {
          return jsonRpcError(null, -32700, "Parse error: ${e.message}")
        }

    val id = request.opt("id")
    val method = request.optString("method")
    val params = request.optJSONObject("params") ?: JSONObject()

    return when (method) {
      "initialize" -> jsonRpcResult(id, buildInitializeResult())
      "tools/list" -> jsonRpcResult(id, buildToolsListResult())
      "tools/call" -> handleToolsCall(id, params)
      "ping" -> jsonRpcResult(id, JSONObject())
      else -> jsonRpcError(id, -32601, "Method not found: $method")
    }
  }

  private fun handleToolsCall(id: Any?, params: JSONObject): Response {
    val toolName = params.optString("name")
    val tool = toolsByName[toolName]
        ?: return jsonRpcError(id, -32602, "Unknown tool: $toolName")
    val arguments = params.optJSONObject("arguments") ?: JSONObject()

    val result =
        runBlocking { tool.call(arguments) }

    val content =
        JSONArray().put(JSONObject().put("type", "text").put("text", result.text))
    val payload =
        JSONObject()
            .put("content", content)
            .put("isError", result.isError)

    return jsonRpcResult(id, payload)
  }

  private fun buildInitializeResult(): JSONObject =
      JSONObject()
          .put("protocolVersion", "2025-06-18")
          .put("serverInfo", JSONObject().put("name", "acs-mcp-server").put("version", "0.1.0"))
          .put("capabilities", JSONObject().put("tools", JSONObject()))

  private fun buildToolsListResult(): JSONObject {
    val list = JSONArray()
    tools.forEach { tool ->
      list.put(
          JSONObject()
              .put("name", tool.name)
              .put("description", tool.description)
              .put("inputSchema", tool.inputSchema),
      )
    }
    return JSONObject().put("tools", list)
  }

  private fun readBody(session: IHTTPSession): String {
    val contentLength = session.headers["content-length"]?.toIntOrNull() ?: 0
    if (contentLength <= 0) return "{}"
    val buffer = ByteArray(contentLength)
    session.inputStream.read(buffer, 0, contentLength)
    return String(buffer)
  }

  private fun jsonRpcResult(id: Any?, result: JSONObject): Response {
    val body = JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result)
    return newFixedLengthResponse(Response.Status.OK, "application/json", body.toString())
  }

  private fun jsonRpcError(id: Any?, code: Int, message: String): Response {
    val error = JSONObject().put("code", code).put("message", message)
    val body = JSONObject().put("jsonrpc", "2.0").put("id", id).put("error", error)
    return newFixedLengthResponse(Response.Status.OK, "application/json", body.toString())
  }

  private fun errorResponse(status: Response.Status, message: String): Response =
      newFixedLengthResponse(status, "text/plain", message)

  fun stopServer() {
    stop()
  }

  companion object {
    /**
     * Builds the default tool set wired to the given open project directory.
     * [shellPath] should be the Termux-provided shell (e.g. from
     * `com.termux.shared.termux.TermuxConstants`) so commands run in the same
     * environment the in-app Terminal sidebar tab already uses.
     */
    fun defaultTools(projectDir: File, shellPath: String): List<McpTool> =
        listOf(
            com.tom.rv2ide.mcp.tools.TerminalExecTool(projectDir, shellPath),
            com.tom.rv2ide.mcp.tools.BuildRunTool(projectDir),
            com.tom.rv2ide.mcp.tools.FileListTool(projectDir),
            com.tom.rv2ide.mcp.tools.FileReadTool(projectDir),
            com.tom.rv2ide.mcp.tools.FileWriteTool(projectDir),
        )
  }
}
