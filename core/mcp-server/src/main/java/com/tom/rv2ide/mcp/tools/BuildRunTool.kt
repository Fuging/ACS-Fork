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
import org.json.JSONObject
import java.io.File

/**
 * Invokes the project's Gradle wrapper (`./gradlew <task>`), mirroring what the
 * "Build Variants" sidebar action already does, but callable remotely.
 *
 * Kept deliberately close to [TerminalExecTool] rather than wired into
 * tooling/api's BuildLauncher directly, so this module stays decoupled from
 * ACS's internal build-event bus. Swap the body for a BuildLauncher call if/when
 * you want build progress streamed back as MCP notifications instead of a
 * single final result.
 */
class BuildRunTool(private val projectDir: File) : McpTool {

  override val name = "build_run"
  override val description =
      "Run a Gradle task (e.g. 'assembleDebug', 'installDebug') against the open project."

  override val inputSchema: JSONObject =
      JSONObject()
          .put("type", "object")
          .put(
              "properties",
              JSONObject()
                  .put(
                      "task",
                      JSONObject()
                          .put("type", "string")
                          .put("description", "Gradle task name, e.g. assembleDebug"),
                  )
                  .put(
                      "module",
                      JSONObject()
                          .put("type", "string")
                          .put("description", "Optional Gradle module path, e.g. :app"),
                  ),
          )
          .put("required", listOf("task"))

  override suspend fun call(arguments: JSONObject): McpToolResult =
      withContext(Dispatchers.IO) {
        val task = arguments.optString("task").ifBlank {
          return@withContext McpToolResult("Missing required 'task' argument.", isError = true)
        }
        val module = arguments.optString("module", "").trim()
        val gradleTask = if (module.isNotEmpty()) "$module:$task" else task

        val wrapper = File(projectDir, "gradlew")
        if (!wrapper.exists()) {
          return@withContext McpToolResult(
              "No gradlew wrapper found at ${wrapper.path}. Is a project open?",
              isError = true,
          )
        }
        if (!wrapper.canExecute()) {
          wrapper.setExecutable(true)
        }

        try {
          val process =
              ProcessBuilder(wrapper.absolutePath, gradleTask, "--console=plain")
                  .directory(projectDir)
                  .redirectErrorStream(true)
                  .start()

          val output = process.inputStream.bufferedReader().readText()
          val exitCode = process.waitFor()
          McpToolResult("exit_code=$exitCode\n$output", isError = exitCode != 0)
        } catch (e: Exception) {
          McpToolResult("Failed to run Gradle task: ${e.message}", isError = true)
        }
      }
}
