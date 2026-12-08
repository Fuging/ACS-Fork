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
   * Executes the tool. Implementations should never throw — catch and return the
   * error as a tool result so the client gets a structured response either way.
   */
  suspend fun call(arguments: JSONObject): McpToolResult
}

data class McpToolResult(
    val text: String,
    val isError: Boolean = false,
)
