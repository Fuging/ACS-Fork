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
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Generates and stores the secret required to talk to the on-device MCP server.
 *
 * The cloudflared tunnel URL is PUBLIC. Without this secret, anyone who finds that URL could
 * run shell commands, read/write project files and trigger builds on this device, so the secret
 * is mandatory and there is deliberately no "disable auth" switch.
 *
 * The secret can be presented in two equivalent ways:
 *  - `Authorization: Bearer <token>` header, or
 *  - as the last path segment of the URL (`/mcp/<token>`), for clients (such as a Claude custom
 *    connector without the "request headers" option) that cannot send a custom header.
 */
class McpAuth(context: Context) {

  private val prefs: SharedPreferences =
      context.getSharedPreferences("mcp_server_auth", Context.MODE_PRIVATE)

  /** Returns the current token, generating a new one on first use. */
  @Synchronized
  fun getOrCreateToken(): String {
    val existing = prefs.getString(KEY_TOKEN, null)
    if (!existing.isNullOrBlank()) {
      McpLog.get().addSecret(existing)
      return existing
    }
    val fresh = generateToken()
    prefs.edit().putString(KEY_TOKEN, fresh).apply()
    McpLog.get().addSecret(fresh)
    return fresh
  }

  /** Invalidates the current token and generates a new one. */
  @Synchronized
  fun rotateToken(): String {
    val fresh = generateToken()
    prefs.edit().putString(KEY_TOKEN, fresh).apply()
    McpLog.get().addSecret(fresh)
    return fresh
  }

  /** Validates an `Authorization` header value of the form `Bearer <token>`. */
  fun isValidHeader(headerValue: String?): Boolean {
    if (headerValue == null) return false
    val trimmed = headerValue.trim()
    if (!trimmed.startsWith("Bearer ", ignoreCase = true)) return false
    return isValidToken(trimmed.substring("Bearer ".length).trim())
  }

  /** Validates a raw token (e.g. taken from the URL path). */
  fun isValidToken(candidate: String?): Boolean {
    if (candidate.isNullOrEmpty()) return false
    val expected = getOrCreateToken()
    // Compare digests so the comparison time does not depend on how much of the token matched.
    return MessageDigest.isEqual(sha256(candidate), sha256(expected))
  }

  private fun sha256(value: String): ByteArray =
      MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))

  private fun generateToken(): String {
    val bytes = ByteArray(32)
    SecureRandom().nextBytes(bytes)
    return bytes.joinToString("") { "%02x".format(it) }
  }

  private companion object {
    const val KEY_TOKEN = "bearer_token"
  }
}
