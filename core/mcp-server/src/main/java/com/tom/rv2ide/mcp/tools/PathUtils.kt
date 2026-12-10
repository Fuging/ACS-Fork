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

/**
 * Resolves [relativePath] against [root], refusing anything that ends up outside it.
 * Uses canonical paths, so `..` segments and symlinks pointing out of the project are rejected.
 */
internal fun resolveInside(root: File, relativePath: String): File? {
  val canonicalRoot = root.canonicalFile
  val candidate = File(canonicalRoot, relativePath).canonicalFile
  return if (candidate == canonicalRoot ||
      candidate.path.startsWith(canonicalRoot.path + File.separator)) {
    candidate
  } else {
    null
  }
}
