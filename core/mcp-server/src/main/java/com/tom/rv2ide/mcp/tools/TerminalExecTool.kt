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
import com.tom.rv2ide.mcp.NO_PROJECT_RESULT
import com.tom.rv2ide.mcp.ProjectDirProvider
import com.tom.rv2ide.mcp.currentOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Runs a shell command inside the open project (or a sub-directory of it) using ACS's own shell
 * environment ([shellPath] + [env], the same one the in-app terminal and Gradle tooling server use).
 *
 * This is the most powerful tool exposed by the MCP server. Access control is enforced at the
 * HTTP layer ([com.tom.rv2ide.mcp.McpAuth]); the command itself is intentionally NOT restricted.
 */
class TerminalExecTool(
    private val projectDir: ProjectDirProvider,
    private val shellPath: String,
    private val env: Map<String, String>,
) : McpTool {

  override val name = "terminal_exec"
  override val description =
      "Run a shell command in the open ACS project directory (bash, ACS/Termux environment) and " +
          "return exit code plus combined stdout/stderr. stdin is empty, so interactive commands will not work."

  override val inputSchema: JSONObject =
      JSONObject()
          .put("type", "object")
          .put(
              "properties",
              JSONObject()
                  .put("command", JSONObject().put("type", "string").put("description", "Shell command to run"))
                  .put(
                      "cwd",
                      JSONObject()
                          .put("type", "string")
                          .put("description", "Optional sub-directory of the project to run in (relative path)"),
                  )
                  .put(
                      "timeoutSeconds",
                      JSONObject()
                          .put("type", "integer")
                          .put("description", "Seconds before the process is killed (1-600, default 60)")
                          .put("default", 60),
                  ),
          )
          .put("required", JSONArray(listOf("command")))

  override suspend fun call(arguments: JSONObject): McpToolResult =
      withContext(Dispatchers.IO) {
        val command = arguments.optString("command", "")
        if (command.isBlank()) {
          return@withContext McpToolResult("Missing required 'command' argument.", isError = true)
        }
        val root = projectDir.currentOrNull() ?: return@withContext NO_PROJECT_RESULT
        val cwdArg = arguments.optString("cwd", "")
        val workDir =
            if (cwdArg.isBlank()) root
            else resolveInside(root, cwdArg)?.takeIf { it.isDirectory }
                ?: return@withContext McpToolResult(
                    "'cwd' must be an existing directory inside the project.",
                    isError = true,
                )
        val timeoutSeconds = arguments.optInt("timeoutSeconds", 60).coerceIn(1, 600)

        try {
          val outcome = runProcess(listOf(shellPath, "-c", command), workDir, env, timeoutSeconds.toLong())
          if (outcome.timedOut) {
            McpToolResult(
                "Command timed out after ${timeoutSeconds}s and was killed. Output so far:\n${outcome.output}",
                isError = true,
            )
          } else {
            McpToolResult("exit_code=${outcome.exitCode}\n${outcome.output}", isError = outcome.exitCode != 0)
          }
        } catch (e: Exception) {
          McpToolResult("Failed to run command: ${e.message}", isError = true)
        }
      }
}
