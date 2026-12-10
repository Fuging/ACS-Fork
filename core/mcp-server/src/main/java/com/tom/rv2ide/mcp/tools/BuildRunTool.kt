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
import java.io.File

/**
 * Runs Gradle tasks through the project's wrapper, e.g. `assembleDebug`.
 *
 * [defaultGradleArgs] carries the arguments ACS itself adds to every IDE build (most importantly
 * `-Pandroid.aapt2FromMavenOverride=...`, without which Android builds cannot run on-device).
 * Run via the shell so the wrapper's `#!/usr/bin/env` shebang (absent on Android) is not needed.
 */
class BuildRunTool(
    private val projectDir: ProjectDirProvider,
    private val shellPath: String,
    private val env: Map<String, String>,
    private val defaultGradleArgs: List<String>,
) : McpTool {

  override val name = "build_run"
  override val description =
      "Run one or more Gradle tasks (e.g. 'assembleDebug', 'clean assembleDebug', 'lint') with the open " +
          "project's Gradle wrapper and return the build output tail. Built APKs land under <module>/build/outputs/apk."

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
                          .put("description", "Gradle task name(s), space separated, e.g. 'assembleDebug'"),
                  )
                  .put(
                      "module",
                      JSONObject()
                          .put("type", "string")
                          .put("description", "Optional module path prefix, e.g. ':app'"),
                  )
                  .put(
                      "extraArgs",
                      JSONObject()
                          .put("type", "array")
                          .put("items", JSONObject().put("type", "string"))
                          .put("description", "Optional extra Gradle arguments, e.g. ['--stacktrace']"),
                  )
                  .put(
                      "timeoutSeconds",
                      JSONObject()
                          .put("type", "integer")
                          .put("description", "Seconds before the build is killed (30-7200, default 1800)")
                          .put("default", 1800),
                  ),
          )
          .put("required", JSONArray(listOf("task")))

  override suspend fun call(arguments: JSONObject): McpToolResult =
      withContext(Dispatchers.IO) {
        val taskArg = arguments.optString("task", "").trim()
        if (taskArg.isEmpty()) {
          return@withContext McpToolResult("Missing required 'task' argument.", isError = true)
        }
        val root = projectDir.currentOrNull() ?: return@withContext NO_PROJECT_RESULT

        val wrapper = File(root, "gradlew")
        if (!wrapper.isFile) {
          return@withContext McpToolResult("No gradlew found in ${root.path}.", isError = true)
        }

        val module = arguments.optString("module", "").trim()
        val tasks =
            taskArg.split(Regex("\\s+")).map { t ->
              if (module.isNotEmpty() && !t.startsWith(":") && !t.startsWith("-")) "$module:$t" else t
            }
        val extra = mutableListOf<String>()
        arguments.optJSONArray("extraArgs")?.let { arr ->
          for (i in 0 until arr.length()) extra.add(arr.optString(i))
        }
        val timeoutSeconds = arguments.optInt("timeoutSeconds", 1800).coerceIn(30, 7200)

        // Arguments are passed as argv entries (never joined into a shell string).
        val command =
            listOf(shellPath, wrapper.absolutePath) + tasks + "--console=plain" + defaultGradleArgs + extra

        try {
          val outcome = runProcess(command, root, env, timeoutSeconds.toLong())
          if (outcome.timedOut) {
            McpToolResult(
                "Build timed out after ${timeoutSeconds}s and the Gradle client was killed. Output tail:\n${outcome.output}",
                isError = true,
            )
          } else {
            McpToolResult("exit_code=${outcome.exitCode}\n${outcome.output}", isError = outcome.exitCode != 0)
          }
        } catch (e: Exception) {
          McpToolResult("Failed to run Gradle: ${e.message}", isError = true)
        }
      }
}
