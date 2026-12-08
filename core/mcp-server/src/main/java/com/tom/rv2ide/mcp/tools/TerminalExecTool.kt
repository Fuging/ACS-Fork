/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 */
package com.tom.rv2ide.mcp.tools

import com.tom.rv2ide.mcp.McpTool
import com.tom.rv2ide.mcp.McpToolResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Runs a shell command inside the project's working directory using the same
 * shell environment Termux-based projects already use elsewhere in ACS.
 *
 * This is the most powerful (and most dangerous) tool exposed by the MCP
 * server — it is gated by [com.tom.rv2ide.mcp.McpAuth] at the HTTP layer,
 * never by this class.
 */
class TerminalExecTool(private val projectDir: File, private val shellPath: String) : McpTool {

  override val name = "terminal_exec"
  override val description =
      "Run a shell command inside the currently open ACS project directory and return its output."

  override val inputSchema: JSONObject =
      JSONObject()
          .put("type", "object")
          .put(
              "properties",
              JSONObject()
                  .put("command", JSONObject().put("type", "string").put("description", "Shell command to run"))
                  .put(
                      "timeoutSeconds",
                      JSONObject()
                          .put("type", "integer")
                          .put("description", "Max seconds to wait before killing the process")
                          .put("default", 60),
                  ),
          )
          .put("required", listOf("command"))

  override suspend fun call(arguments: JSONObject): McpToolResult =
      withContext(Dispatchers.IO) {
        val command = arguments.optString("command").ifBlank {
          return@withContext McpToolResult("Missing required 'command' argument.", isError = true)
        }
        val timeoutSeconds = arguments.optInt("timeoutSeconds", 60).coerceIn(1, 600)

        try {
          val process =
              ProcessBuilder(shellPath, "-c", command)
                  .directory(projectDir)
                  .redirectErrorStream(true)
                  .start()

          val output = StringBuilder()
          val finished =
              withTimeoutOrNull(timeoutSeconds * 1000L) {
                process.inputStream.bufferedReader().forEachLine { output.appendLine(it) }
                process.waitFor()
                true
              }

          if (finished == null) {
            process.destroyForcibly()
            return@withContext McpToolResult(
                "Command timed out after ${timeoutSeconds}s. Partial output:\n$output",
                isError = true,
            )
          }

          val exitCode = process.exitValue()
          McpToolResult("exit_code=$exitCode\n$output", isError = exitCode != 0)
        } catch (e: Exception) {
          McpToolResult("Failed to run command: ${e.message}", isError = true)
        }
      }
}
