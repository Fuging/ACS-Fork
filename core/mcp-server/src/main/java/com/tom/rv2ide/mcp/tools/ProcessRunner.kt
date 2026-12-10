/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 */
package com.tom.rv2ide.mcp.tools

import java.io.File
import java.util.concurrent.TimeUnit

/** Keeps only the last [maxChars] characters of a process' output (build errors are at the end). */
internal class TailBuffer(private val maxChars: Int) {
  private val sb = StringBuilder()
  private var dropped = 0L

  @Synchronized
  fun appendLine(line: String) {
    sb.append(line).append('\n')
    if (sb.length > maxChars * 2) {
      val cut = sb.length - maxChars
      sb.delete(0, cut)
      dropped += cut
    }
  }

  @Synchronized
  override fun toString(): String {
    val body = if (sb.length > maxChars) sb.substring(sb.length - maxChars) else sb.toString()
    val omitted = dropped + (sb.length - body.length)
    return if (omitted > 0) "[... $omitted earlier characters omitted ...]\n$body" else body
  }
}

internal data class ProcessOutcome(val exitCode: Int, val timedOut: Boolean, val output: String)

internal const val DEFAULT_MAX_OUTPUT_CHARS = 100_000

/**
 * Runs [command] (argv, NOT a shell string) in [workDir] with [env] merged into the environment.
 * stdin is /dev/null so commands that wait for input fail fast instead of hanging until the timeout.
 * Output (stdout+stderr) is drained on a separate thread, so the timeout is always enforced.
 */
internal fun runProcess(
    command: List<String>,
    workDir: File,
    env: Map<String, String>,
    timeoutSeconds: Long,
    maxChars: Int = DEFAULT_MAX_OUTPUT_CHARS,
): ProcessOutcome {
  val builder =
      ProcessBuilder(command)
          .directory(workDir)
          .redirectErrorStream(true)
          .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
  builder.environment().putAll(env)
  val process = builder.start()

  val buffer = TailBuffer(maxChars)
  val reader =
      Thread(
          {
            try {
              process.inputStream.bufferedReader().forEachLine { buffer.appendLine(it) }
            } catch (_: Exception) {
              // stream closed because the process was killed
            }
          },
          "mcp-process-output",
      )
  reader.isDaemon = true
  reader.start()

  val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
  if (!finished) {
    process.destroyForcibly()
    process.waitFor(2, TimeUnit.SECONDS)
    reader.join(1000)
    return ProcessOutcome(exitCode = -1, timedOut = true, output = buffer.toString())
  }
  reader.join(2000)
  return ProcessOutcome(process.exitValue(), timedOut = false, output = buffer.toString())
}
