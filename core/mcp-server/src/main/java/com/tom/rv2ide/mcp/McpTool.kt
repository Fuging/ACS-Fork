/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 */
package com.tom.rv2ide.mcp

import org.json.JSONObject
import java.io.File

/** Supplies the directory of the project that is open *right now* (evaluated on every call). */
typealias ProjectDirProvider = () -> File

/** Returns the open project's directory, or null if no project is open. */
internal fun ProjectDirProvider.currentOrNull(): File? =
    try {
      invoke().takeIf { it.isDirectory }
    } catch (e: Exception) {
      null
    }

internal val NO_PROJECT_RESULT = McpToolResult("No project is currently open in ACS.", isError = true)

/**
 * One callable MCP "tool". Each tool declares a JSON schema for its input and
 * performs the corresponding action against the open ACS project when invoked.
 */
interface McpTool {

  /** Unique tool name, as advertised in `tools/list` (e.g. "terminal_exec"). */
  val name: String

  /** Short human-readable description shown to the connected model. */
  val description: String

  /** JSON schema (object) describing the expected `arguments` shape. */
  val inputSchema: JSONObject

  /**
   * Executes the tool. Implementations should not throw: return the error as a
   * tool result so the client always gets a structured response.
   */
  suspend fun call(arguments: JSONObject): McpToolResult
}

data class McpToolResult(
    val text: String,
    val isError: Boolean = false,
)
