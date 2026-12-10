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

private const val MAX_READ_BYTES = 2L * 1024 * 1024
private const val MAX_LIST_ENTRIES = 2000
private const val ESCAPES = "Path escapes the project directory."

class FileListTool(private val projectDir: ProjectDirProvider) : McpTool {
  override val name = "file_list"
  override val description = "List files and folders under a path inside the open project (folders end with '/')."
  override val inputSchema: JSONObject =
      JSONObject()
          .put("type", "object")
          .put(
              "properties",
              JSONObject()
                  .put(
                      "path",
                      JSONObject()
                          .put("type", "string")
                          .put("description", "Relative path, default '.'")
                          .put("default", "."),
                  ),
          )

  override suspend fun call(arguments: JSONObject): McpToolResult =
      withContext(Dispatchers.IO) {
        val root = projectDir.currentOrNull() ?: return@withContext NO_PROJECT_RESULT
        val relative = arguments.optString("path", ".").ifBlank { "." }
        val dir = resolveInside(root, relative) ?: return@withContext McpToolResult(ESCAPES, isError = true)
        if (!dir.exists()) return@withContext McpToolResult("No such path: $relative", isError = true)
        if (!dir.isDirectory) return@withContext McpToolResult("Not a directory: $relative", isError = true)

        val children = dir.listFiles()?.sortedWith(compareBy({ !it.isDirectory }, { it.name })) ?: emptyList()
        val lines = children.take(MAX_LIST_ENTRIES).map { if (it.isDirectory) "${it.name}/" else it.name }
        val suffix = if (children.size > MAX_LIST_ENTRIES) "\n[... ${children.size - MAX_LIST_ENTRIES} more entries omitted ...]" else ""
        McpToolResult(lines.joinToString("\n") + suffix)
      }
}

class FileReadTool(private val projectDir: ProjectDirProvider) : McpTool {
  override val name = "file_read"
  override val description = "Read a UTF-8 text file (max 2 MB) from inside the open project."
  override val inputSchema: JSONObject =
      JSONObject()
          .put("type", "object")
          .put(
              "properties",
              JSONObject().put("path", JSONObject().put("type", "string").put("description", "Relative file path")),
          )
          .put("required", JSONArray(listOf("path")))

  override suspend fun call(arguments: JSONObject): McpToolResult =
      withContext(Dispatchers.IO) {
        val relative = arguments.optString("path", "")
        if (relative.isBlank()) return@withContext McpToolResult("Missing required 'path' argument.", isError = true)
        val root = projectDir.currentOrNull() ?: return@withContext NO_PROJECT_RESULT
        val file = resolveInside(root, relative) ?: return@withContext McpToolResult(ESCAPES, isError = true)
        if (!file.isFile) return@withContext McpToolResult("No such file: $relative", isError = true)
        if (file.length() > MAX_READ_BYTES) {
          return@withContext McpToolResult("File too large to read (> 2 MB): $relative", isError = true)
        }
        try {
          McpToolResult(file.readText(Charsets.UTF_8))
        } catch (e: Exception) {
          McpToolResult("Failed to read file: ${e.message}", isError = true)
        }
      }
}

class FileWriteTool(private val projectDir: ProjectDirProvider) : McpTool {
  override val name = "file_write"
  override val description = "Create or overwrite a UTF-8 text file inside the open project (parent folders are created)."
  override val inputSchema: JSONObject =
      JSONObject()
          .put("type", "object")
          .put(
              "properties",
              JSONObject()
                  .put("path", JSONObject().put("type", "string").put("description", "Relative file path"))
                  .put("content", JSONObject().put("type", "string").put("description", "Full new file content")),
          )
          .put("required", JSONArray(listOf("path", "content")))

  override suspend fun call(arguments: JSONObject): McpToolResult =
      withContext(Dispatchers.IO) {
        val relative = arguments.optString("path", "")
        if (relative.isBlank()) return@withContext McpToolResult("Missing required 'path' argument.", isError = true)
        if (!arguments.has("content")) {
          return@withContext McpToolResult("Missing required 'content' argument.", isError = true)
        }
        val content = arguments.optString("content", "")
        val root = projectDir.currentOrNull() ?: return@withContext NO_PROJECT_RESULT
        val file = resolveInside(root, relative) ?: return@withContext McpToolResult(ESCAPES, isError = true)
        if (file.isDirectory) return@withContext McpToolResult("Path is a directory: $relative", isError = true)
        try {
          file.parentFile?.mkdirs()
          file.writeText(content, Charsets.UTF_8)
          McpToolResult("Wrote ${content.toByteArray(Charsets.UTF_8).size} bytes to $relative")
        } catch (e: Exception) {
          McpToolResult("Failed to write file: ${e.message}", isError = true)
        }
      }
}
