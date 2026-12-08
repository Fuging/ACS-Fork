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

/** Resolves a user-supplied relative path against [projectDir], refusing to escape it. */
private fun resolveSafe(projectDir: File, relativePath: String): File? {
  val candidate = File(projectDir, relativePath).canonicalFile
  val root = projectDir.canonicalFile
  return if (candidate.path == root.path || candidate.path.startsWith(root.path + File.separator)) {
    candidate
  } else {
    null
  }
}

class FileListTool(private val projectDir: File) : McpTool {
  override val name = "file_list"
  override val description = "List files and folders under a path inside the open project."
  override val inputSchema: JSONObject =
      JSONObject()
          .put("type", "object")
          .put(
              "properties",
              JSONObject().put(
                  "path",
                  JSONObject().put("type", "string").put("description", "Relative path, default '.'").put("default", "."),
              ),
          )

  override suspend fun call(arguments: JSONObject): McpToolResult =
      withContext(Dispatchers.IO) {
        val relative = arguments.optString("path", ".")
        val dir = resolveSafe(projectDir, relative)
            ?: return@withContext McpToolResult("Path escapes the project directory.", isError = true)
        if (!dir.exists()) return@withContext McpToolResult("No such path: $relative", isError = true)
        if (!dir.isDirectory) return@withContext McpToolResult("Not a directory: $relative", isError = true)

        val listing =
            dir.listFiles()
                ?.sortedBy { it.name }
                ?.joinToString("\n") { f -> (if (f.isDirectory) "${f.name}/" else f.name) }
                ?: ""
        McpToolResult(listing)
      }
}

class FileReadTool(private val projectDir: File) : McpTool {
  override val name = "file_read"
  override val description = "Read a text file's contents from inside the open project."
  override val inputSchema: JSONObject =
      JSONObject()
          .put("type", "object")
          .put("properties", JSONObject().put("path", JSONObject().put("type", "string")))
          .put("required", listOf("path"))

  override suspend fun call(arguments: JSONObject): McpToolResult =
      withContext(Dispatchers.IO) {
        val relative = arguments.optString("path").ifBlank {
          return@withContext McpToolResult("Missing required 'path' argument.", isError = true)
        }
        val file = resolveSafe(projectDir, relative)
            ?: return@withContext McpToolResult("Path escapes the project directory.", isError = true)
        if (!file.exists() || !file.isFile) {
          return@withContext McpToolResult("No such file: $relative", isError = true)
        }
        // Simple guardrail against accidentally dumping huge binaries into the chat.
        if (file.length() > 2 * 1024 * 1024) {
          return@withContext McpToolResult("File too large to read (> 2MB): $relative", isError = true)
        }
        McpToolResult(file.readText())
      }
}

class FileWriteTool(private val projectDir: File) : McpTool {
  override val name = "file_write"
  override val description = "Create or overwrite a text file inside the open project."
  override val inputSchema: JSONObject =
      JSONObject()
          .put("type", "object")
          .put(
              "properties",
              JSONObject()
                  .put("path", JSONObject().put("type", "string"))
                  .put("content", JSONObject().put("type", "string")),
          )
          .put("required", listOf("path", "content"))

  override suspend fun call(arguments: JSONObject): McpToolResult =
      withContext(Dispatchers.IO) {
        val relative = arguments.optString("path").ifBlank {
          return@withContext McpToolResult("Missing required 'path' argument.", isError = true)
        }
        val content = arguments.optString("content", "")
        val file = resolveSafe(projectDir, relative)
            ?: return@withContext McpToolResult("Path escapes the project directory.", isError = true)

        try {
          file.parentFile?.mkdirs()
          file.writeText(content)
          McpToolResult("Wrote ${content.length} bytes to $relative")
        } catch (e: Exception) {
          McpToolResult("Failed to write file: ${e.message}", isError = true)
        }
      }
}
