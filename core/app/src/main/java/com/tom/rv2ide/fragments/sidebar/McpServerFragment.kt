/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 */
package com.tom.rv2ide.fragments.sidebar

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.fragment.app.Fragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.textview.MaterialTextView
import com.termux.shared.termux.TermuxConstants
import com.termux.shared.termux.shell.command.environment.TermuxShellEnvironment
import com.tom.rv2ide.R
import com.tom.rv2ide.mcp.McpServerController
import com.tom.rv2ide.mcp.McpServerState
import com.tom.rv2ide.preferences.internal.BuildPreferences
import com.tom.rv2ide.projects.IProjectManager
import com.tom.rv2ide.utils.Environment
import java.io.File

/**
 * UI for the "MCP Server" sidebar tab: start/stop the in-app MCP server + tunnel and show the
 * connector URL (which carries the secret token) to paste into Claude's custom connector dialog.
 */
class McpServerFragment : Fragment(R.layout.fragment_mcp_server) {

  private lateinit var controller: McpServerController

  private lateinit var statusText: MaterialTextView
  private lateinit var urlText: MaterialTextView
  private lateinit var tokenText: MaterialTextView
  private lateinit var warningText: MaterialTextView
  private lateinit var startStopButton: MaterialButton
  private lateinit var copyUrlButton: MaterialButton
  private lateinit var copyTokenButton: MaterialButton
  private lateinit var rotateTokenButton: MaterialButton
  private lateinit var openLogButton: MaterialButton

  private val stateListener: (McpServerState) -> Unit = { renderState(it) }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    controller = McpServerController.getInstance(requireContext().applicationContext)
  }

  override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
    super.onViewCreated(view, savedInstanceState)

    statusText = view.findViewById(R.id.mcp_status_text)
    urlText = view.findViewById(R.id.mcp_url_text)
    tokenText = view.findViewById(R.id.mcp_token_text)
    warningText = view.findViewById(R.id.mcp_warning_text)
    startStopButton = view.findViewById(R.id.mcp_start_stop_button)
    copyUrlButton = view.findViewById(R.id.mcp_copy_url_button)
    copyTokenButton = view.findViewById(R.id.mcp_copy_token_button)
    rotateTokenButton = view.findViewById(R.id.mcp_rotate_token_button)
    openLogButton = view.findViewById(R.id.mcp_open_log_button)

    warningText.text = getString(R.string.mcp_public_url_warning)

    startStopButton.setOnClickListener {
      when (controller.state) {
        is McpServerState.Running -> controller.stop()
        is McpServerState.Starting -> Unit
        else -> startServer()
      }
    }
    copyUrlButton.setOnClickListener { copyToClipboard("MCP URL", urlText.text.toString()) }
    copyTokenButton.setOnClickListener { copyToClipboard("MCP token", tokenText.text.toString()) }
    rotateTokenButton.setOnClickListener {
      controller.rotateToken()
      Toast.makeText(requireContext(), R.string.mcp_token_rotated, Toast.LENGTH_LONG).show()
    }

    openLogButton.setOnClickListener {
      McpLogDialogFragment().show(parentFragmentManager, "mcp_log")
    }

    controller.addListener(stateListener)
    renderState(controller.state)
  }

  override fun onDestroyView() {
    controller.removeListener(stateListener)
    super.onDestroyView()
  }

  private fun startServer() {
    val ctx = requireContext().applicationContext

    // Same environment ACS uses for its terminal and Gradle tooling server (JAVA_HOME, ANDROID_HOME, PATH...).
    val env: Map<String, String> = TermuxShellEnvironment().getEnvironment(ctx, false)

    val bash = File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "bash")
    val shell =
        when {
          bash.exists() -> bash.absolutePath
          File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "sh").exists() ->
              File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "sh").absolutePath
          else -> "/system/bin/sh"
        }

    // Arguments ACS itself adds to every IDE build; the aapt2 override is mandatory on-device.
    val gradleArgs = buildList {
      add("-Pandroid.aapt2FromMavenOverride=" + Environment.AAPT2.absolutePath)
      if (BuildPreferences.isStacktraceEnabled) add("--stacktrace")
      if (BuildPreferences.isOfflineEnabled) add("--offline")
      if (BuildPreferences.isBuildCacheEnabled) add("--build-cache")
    }

    controller.start(
        projectDir = { IProjectManager.getInstance().projectDir },
        shellPath = shell,
        env = env,
        gradleArgs = gradleArgs,
        cloudflaredPath = File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "cloudflared").absolutePath,
    )
  }

  private fun renderState(state: McpServerState) {
    if (!isAdded || view == null) return
    when (state) {
      is McpServerState.Stopped -> {
        statusText.setText(R.string.mcp_status_stopped)
        urlText.text = ""
        tokenText.text = ""
        startStopButton.isEnabled = true
        startStopButton.setText(R.string.mcp_action_start)
        setResultButtonsEnabled(false)
      }
      is McpServerState.Starting -> {
        if (state.detail.isBlank()) statusText.setText(R.string.mcp_status_starting)
        else statusText.text = getString(R.string.mcp_status_starting_detail, state.detail)
        startStopButton.isEnabled = false
        setResultButtonsEnabled(false)
      }
      is McpServerState.Running -> {
        statusText.setText(R.string.mcp_status_running)
        urlText.text = state.connectorUrl
        tokenText.text = state.token
        startStopButton.isEnabled = true
        startStopButton.setText(R.string.mcp_action_stop)
        setResultButtonsEnabled(true)
      }
      is McpServerState.Failed -> {
        statusText.text = getString(R.string.mcp_status_failed, state.message)
        urlText.text = ""
        tokenText.text = ""
        startStopButton.isEnabled = true
        startStopButton.setText(R.string.mcp_action_start)
        setResultButtonsEnabled(false)
      }
    }
  }

  private fun setResultButtonsEnabled(enabled: Boolean) {
    copyUrlButton.isEnabled = enabled
    copyTokenButton.isEnabled = enabled
    rotateTokenButton.isEnabled = enabled
  }

  private fun copyToClipboard(label: String, value: String) {
    if (value.isBlank()) return
    val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText(label, value))
    Toast.makeText(requireContext(), getString(R.string.mcp_copied, label), Toast.LENGTH_SHORT).show()
  }
}
