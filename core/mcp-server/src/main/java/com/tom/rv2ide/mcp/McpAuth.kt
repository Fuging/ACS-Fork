/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 */
package com.tom.rv2ide.mcp

import android.content.Context
import android.content.SharedPreferences
import java.security.SecureRandom

/**
 * Generates and stores the bearer token required to talk to the on-device MCP server.
 *
 * The tunnel URL produced by cloudflared is PUBLIC. Without this token, anyone who
 * discovers or guesses that URL would be able to run shell commands, read/write
 * project files, and trigger builds on this device. The token is therefore
 * mandatory and is never disabled, even if a caller asks for it.
 */
class McpAuth(context: Context) {

  private val prefs: SharedPreferences =
      context.getSharedPreferences("mcp_server_auth", Context.MODE_PRIVATE)

  /** Returns the current token, generating a new one on first use. */
  fun getOrCreateToken(): String {
    val existing = prefs.getString(KEY_TOKEN, null)
    if (!existing.isNullOrBlank()) {
      return existing
    }
    val fresh = generateToken()
    prefs.edit().putString(KEY_TOKEN, fresh).apply()
    return fresh
  }

  /** Invalidates the current token and generates a new one (e.g. "rotate token" button). */
  fun rotateToken(): String {
    val fresh = generateToken()
    prefs.edit().putString(KEY_TOKEN, fresh).apply()
    return fresh
  }

  fun isValid(providedHeader: String?): Boolean {
    val token = getOrCreateToken()
    val provided = providedHeader?.removePrefix("Bearer ")?.trim()
    return provided != null && constantTimeEquals(provided, token)
  }

  private fun generateToken(): String {
    val bytes = ByteArray(32)
    SecureRandom().nextBytes(bytes)
    return bytes.joinToString("") { "%02x".format(it) }
  }

  /** Avoids leaking timing information about how much of the token matched. */
  private fun constantTimeEquals(a: String, b: String): Boolean {
    if (a.length != b.length) return false
    var result = 0
    for (i in a.indices) {
      result = result or (a[i].code xor b[i].code)
    }
    return result == 0
  }

  companion object {
    private const val KEY_TOKEN = "bearer_token"
  }
}
