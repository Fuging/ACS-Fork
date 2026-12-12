/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 */
package com.tom.rv2ide.mcp

import com.tom.rv2ide.mcp.tools.BuildRunTool
import com.tom.rv2ide.mcp.tools.FileListTool
import com.tom.rv2ide.mcp.tools.FileReadTool
import com.tom.rv2ide.mcp.tools.FileWriteTool
import com.tom.rv2ide.mcp.tools.TerminalExecTool
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Minimal MCP server over the "Streamable HTTP" transport.
 *
 * One endpoint accepts JSON-RPC 2.0 messages via POST and answers with a plain JSON body (allowed
 * by the spec when the server never needs to push messages itself, which holds for these tools).
 * Notifications are acknowledged with `202 Accepted` and an empty body, GET/DELETE get `405`.
 *
 * Every request must be authenticated, either with `Authorization: Bearer <token>` on `/mcp`, or
 * with the token as the last URL segment (`/mcp/<token>`). See [McpAuth]. The socket is bound to
 * loopback only, so the only way in from outside the device is the cloudflared tunnel.
 */
class McpHttpServer(
    port: Int,
    private val auth: McpAuth,
    tools: List<McpTool>,
) : NanoHTTPD("127.0.0.1", port) {

  private val log = McpLog.get()
  private val toolsList = tools
  private val toolsByName = tools.associateBy { it.name }

  // Brute-force protection: after MAX_FAILURES bad credentials, reject everything for LOCKOUT_MS.
  private val lock = Any()
  private var failures = 0
  private var lockedUntil = 0L

  override fun serve(session: IHTTPSession): Response {
    val started = System.nanoTime()
    val response =
        try {
          handle(session)
        } catch (t: Throwable) {
          log.e(TAG, "Unhandled error while serving ${session.method} ${session.uri}", t)
          plain(Response.Status.INTERNAL_ERROR, "Internal error.")
        }
    val millis = (System.nanoTime() - started) / 1_000_000
    // The logger masks the token segment of /mcp/<token>.
    log.i(TAG, "${session.method} ${session.uri} -> ${response.status.requestStatus} (${millis} ms)")
    return response
  }

  private fun handle(session: IHTTPSession): Response {
    val path = session.uri.trimEnd('/')
    val isMcpPath = path == MCP_PATH || path.startsWith("$MCP_PATH/")
    if (!isMcpPath) {
      return plain(Response.Status.NOT_FOUND, "Not found.")
    }

    // Authenticate first, so unauthenticated callers learn nothing about the server.
    val urlToken = if (path.startsWith("$MCP_PATH/")) path.removePrefix("$MCP_PATH/") else null
    when (checkCredentials(session, urlToken)) {
      Auth.LOCKED_OUT -> return plain(Response.Status.FORBIDDEN, "Too many failed attempts. Try again later.")
      Auth.DENIED -> return plain(Response.Status.UNAUTHORIZED, "Missing or invalid credentials.")
      Auth.OK -> Unit
    }

    return when (session.method) {
      Method.POST -> handlePost(session)
      else ->
          plain(Response.Status.METHOD_NOT_ALLOWED, "Only POST is supported.").also {
            it.addHeader("Allow", "POST")
          }
    }
  }

  private enum class Auth { OK, DENIED, LOCKED_OUT }

  private fun checkCredentials(session: IHTTPSession, urlToken: String?): Auth {
    val now = System.currentTimeMillis()
    synchronized(lock) {
      if (now < lockedUntil) {
        log.w(TAG, "Request refused: locked out")
        return Auth.LOCKED_OUT
      }
    }
    val ok =
        if (urlToken != null) auth.isValidToken(urlToken)
        else auth.isValidHeader(session.headers["authorization"])
    synchronized(lock) {
      if (ok) {
        failures = 0
      } else {
        failures++
        log.w(TAG, "Authentication failed ($failures/$MAX_FAILURES)")
        if (failures >= MAX_FAILURES) {
          lockedUntil = now + LOCKOUT_MS
          failures = 0
          log.w(TAG, "Too many failed attempts: locked out for ${LOCKOUT_MS / 1000}s")
        }
      }
    }
    return if (ok) Auth.OK else Auth.DENIED
  }

  private fun handlePost(session: IHTTPSession): Response {
    val body =
        try {
          readBody(session)
        } catch (e: Exception) {
          return jsonResponse(rpcError(null, -32700, "Could not read request body: ${e.message}"))
        }

    val trimmed = body.trim()
    return try {
      if (trimmed.startsWith("[")) {
        // JSON-RPC batch
        val batch = JSONArray(trimmed)
        val replies = JSONArray()
        for (i in 0 until batch.length()) {
          dispatch(batch.getJSONObject(i))?.let { replies.put(it) }
        }
        if (replies.length() == 0) accepted() else jsonResponse(replies)
      } else {
        val reply = dispatch(JSONObject(trimmed))
        if (reply == null) accepted() else jsonResponse(reply)
      }
    } catch (e: JSONException) {
      jsonResponse(rpcError(null, -32700, "Parse error: ${e.message}"))
    }
  }

  /** Handles one JSON-RPC message. Returns null for notifications / client responses (no reply). */
  private fun dispatch(message: JSONObject): JSONObject? {
    val method = message.optString("method", "")
    val hasId = message.has("id") && !message.isNull("id")
    if (method.isEmpty() || !hasId) return null // notification, or a response from the client

    val id = message.get("id")
    val params = message.optJSONObject("params") ?: JSONObject()
    if (method != "tools/call") log.i(TAG, "rpc $method")
    return try {
      when (method) {
        "initialize" -> rpcResult(id, initializeResult(params))
        "ping" -> rpcResult(id, JSONObject())
        "tools/list" -> rpcResult(id, toolsListResult())
        "tools/call" -> callTool(id, params)
        else -> rpcError(id, -32601, "Method not found: $method")
      }
    } catch (e: Exception) {
      log.e(TAG, "rpc $method failed", e)
      rpcError(id, -32603, "Internal error: ${e.message}")
    }
  }

  private fun callTool(id: Any, params: JSONObject): JSONObject {
    val toolName = params.optString("name", "")
    val tool = toolsByName[toolName] ?: return rpcError(id, -32602, "Unknown tool: $toolName")
    val arguments = params.optJSONObject("arguments") ?: JSONObject()

    val started = System.nanoTime()
    val result =
        try {
          runBlocking { tool.call(arguments) }
        } catch (e: Exception) {
          log.e(TAG, "Tool '$toolName' threw", e)
          McpToolResult("Tool '$toolName' failed: ${e.message}", isError = true)
        }
    val millis = (System.nanoTime() - started) / 1_000_000
    log.i(
        TAG,
        "tool $toolName ${summarize(arguments)} -> ${if (result.isError) "ERROR" else "ok"} " +
            "(${millis} ms, ${result.text.length} chars of output)",
    )

    val content = JSONArray().put(JSONObject().put("type", "text").put("text", result.text))
    return rpcResult(id, JSONObject().put("content", content).put("isError", result.isError))
  }

  /** Short, log-safe description of tool arguments (file contents are reduced to their length). */
  private fun summarize(args: JSONObject): String {
    val copy = JSONObject()
    for (key in args.keys()) {
      val value = args.opt(key)
      copy.put(key, if (key == "content" && value is String) "<${value.length} chars>" else value)
    }
    val text = copy.toString()
    return if (text.length > 300) text.take(300) + "..." else text
  }

  private fun initializeResult(params: JSONObject): JSONObject {
    val requested = params.optString("protocolVersion", "")
    val version = if (requested in SUPPORTED_VERSIONS) requested else LATEST_VERSION
    return JSONObject()
        .put("protocolVersion", version)
        .put("capabilities", JSONObject().put("tools", JSONObject().put("listChanged", false)))
        .put("serverInfo", JSONObject().put("name", "acs-mcp-server").put("version", "0.2.0"))
        .put(
            "instructions",
            "Tools operate on the project currently open in Android Code Studio on the user's device.",
        )
  }

  private fun toolsListResult(): JSONObject {
    val list = JSONArray()
    toolsList.forEach { tool ->
      list.put(
          JSONObject()
              .put("name", tool.name)
              .put("description", tool.description)
              .put("inputSchema", tool.inputSchema),
      )
    }
    return JSONObject().put("tools", list)
  }

  /**
   * Reads the raw POST body bytes and decodes them as UTF-8 (as JSON-RPC requires).
   *
   * NanoHTTPD's own parseBody() is NOT used: when the request has no `charset` it decodes the body
   * as US-ASCII, which silently corrupts every non-ASCII character (accents, emoji, CJK...). At this
   * point NanoHTTPD has already positioned [IHTTPSession.getInputStream] at the first body byte.
   * Handles both `Content-Length` and `Transfer-Encoding: chunked` (which NanoHTTPD 2.3.1 can't decode).
   */
  private fun readBody(session: IHTTPSession): String {
    val input = session.inputStream
    val chunked = session.headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true
    val bytes =
        if (chunked) {
          readChunked(input)
        } else {
          val length = session.headers["content-length"]?.trim()?.toLongOrNull() ?: 0L
          if (length < 0 || length > MAX_BODY_BYTES) throw IllegalStateException("Invalid or too large body")
          readExactly(input, length.toInt())
        }
    return String(bytes, Charsets.UTF_8)
  }

  private fun readExactly(input: InputStream, length: Int): ByteArray {
    val buffer = ByteArray(length)
    var read = 0
    while (read < length) {
      val n = input.read(buffer, read, length - read)
      if (n < 0) throw IllegalStateException("Unexpected end of request body")
      read += n
    }
    return buffer
  }

  private fun readChunked(input: InputStream): ByteArray {
    val out = ByteArrayOutputStream()
    fun readLine(): String? {
      val sb = StringBuilder()
      while (true) {
        val b = input.read()
        if (b == -1) return if (sb.isEmpty()) null else sb.toString()
        if (b == '\n'.code) return sb.toString().trimEnd('\r')
        sb.append(b.toChar())
      }
    }
    while (true) {
      val sizeLine = readLine() ?: break
      val size = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: break
      if (size == 0) break
      if (out.size() + size > MAX_BODY_BYTES) throw IllegalStateException("Request body too large")
      val chunk = ByteArray(size)
      var read = 0
      while (read < size) {
        val n = input.read(chunk, read, size - read)
        if (n < 0) throw IllegalStateException("Unexpected end of chunked body")
        read += n
      }
      out.write(chunk)
      readLine() // CRLF after each chunk
    }
    return out.toByteArray()
  }

  private fun rpcResult(id: Any?, result: JSONObject): JSONObject =
      JSONObject().put("jsonrpc", "2.0").put("id", id ?: JSONObject.NULL).put("result", result)

  private fun rpcError(id: Any?, code: Int, message: String): JSONObject =
      JSONObject()
          .put("jsonrpc", "2.0")
          .put("id", id ?: JSONObject.NULL)
          .put("error", JSONObject().put("code", code).put("message", message))

  private fun jsonResponse(body: Any): Response =
      newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", body.toString())

  private fun accepted(): Response =
      newFixedLengthResponse(Response.Status.ACCEPTED, "application/json; charset=utf-8", "")

  private fun plain(status: Response.Status, message: String): Response =
      newFixedLengthResponse(status, "text/plain; charset=utf-8", message)

  fun stopServer() {
    stop()
  }

  companion object {
    private const val TAG = "mcp"
    private const val MCP_PATH = "/mcp"
    private const val MAX_FAILURES = 5
    private const val LOCKOUT_MS = 60_000L
    private const val MAX_BODY_BYTES = 8 * 1024 * 1024

    private const val LATEST_VERSION = "2025-06-18"
    private val SUPPORTED_VERSIONS = setOf("2024-11-05", "2025-03-26", "2025-06-18")

    /** Builds the default tool set. [projectDir] is re-evaluated on every tool call. */
    fun defaultTools(
        projectDir: ProjectDirProvider,
        shellPath: String,
        env: Map<String, String>,
        gradleArgs: List<String>,
    ): List<McpTool> =
        listOf(
            TerminalExecTool(projectDir, shellPath, env),
            BuildRunTool(projectDir, shellPath, env, gradleArgs),
            FileListTool(projectDir),
            FileReadTool(projectDir),
            FileWriteTool(projectDir),
        )
  }
}
