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
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.textview.MaterialTextView
import com.tom.rv2ide.R
import com.tom.rv2ide.mcp.McpServerController
import com.tom.rv2ide.mcp.McpServerState
import com.tom.rv2ide.projects.IProjectManager
import kotlinx.coroutines.launch

/**
 * UI for the "MCP Server" sidebar tab: start/stop the in-app MCP server + tunnel,
 * and show the resulting public URL and bearer token so the user can paste them
 * into Claude's custom-connector dialog.
 */
class McpServerFragment : Fragment(R.layout.fragment_mcp_server) {

  private lateinit var controller: McpServerController

  private lateinit var statusText: MaterialTextView
  private lateinit var urlText: MaterialTextView
  private lateinit var tokenText: MaterialTextView
  private lateinit var startStopButton: MaterialButton
  private lateinit var copyUrlButton: MaterialButton
  private lateinit var copyTokenButton: MaterialButton
  private lateinit var rotateTokenButton: MaterialButton
  private lateinit var warningText: MaterialTextView

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    controller = McpServerController.getInstance(requireContext().applicationContext)
  }

  override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
    super.onViewCreated(view, savedInstanceState)

    statusText = view.findViewById(R.id.mcp_status_text)
    urlText = view.findViewById(R.id.mcp_url_text)
    tokenText = view.findViewById(R.id.mcp_token_text)
    startStopButton = view.findViewById(R.id.mcp_start_stop_button)
    copyUrlButton = view.findViewById(R.id.mcp_copy_url_button)
    copyTokenButton = view.findViewById(R.id.mcp_copy_token_button)
    rotateTokenButton = view.findViewById(R.id.mcp_rotate_token_button)
    warningText = view.findViewById(R.id.mcp_warning_text)

    warningText.text = getString(R.string.mcp_public_url_warning)

    renderState(controller.state)

    startStopButton.setOnClickListener {
      if (controller.state is McpServerState.Running) {
        controller.stop()
        renderState(controller.state)
      } else {
        startServer()
      }
    }

    copyUrlButton.setOnClickListener { copyToClipboard("MCP URL", urlText.text.toString()) }
    copyTokenButton.setOnClickListener { copyToClipboard("MCP Token", tokenText.text.toString()) }
    rotateTokenButton.setOnClickListener {
      val fresh = controller.rotateToken()
      tokenText.text = fresh
      Toast.makeText(requireContext(), R.string.mcp_token_rotated, Toast.LENGTH_SHORT).show()
    }
  }

  private fun startServer() {
    val projectManager = IProjectManager.getInstance()
    val projectDir = projectManager.projectDir
    // Termux-provided login shell; matches what the Terminal sidebar tab uses.
    val shellPath = "/data/data/com.termux/files/usr/bin/bash"

    renderState(McpServerState.Starting)
    viewLifecycleOwner.lifecycleScope.launch {
      val result = controller.start(projectDir, shellPath)
      renderState(result)
    }
  }

  private fun renderState(state: McpServerState) {
    when (state) {
      is McpServerState.Stopped -> {
        statusText.setText(R.string.mcp_status_stopped)
        urlText.text = ""
        tokenText.text = ""
        startStopButton.setText(R.string.mcp_action_start)
        setResultViewsEnabled(false)
      }
      is McpServerState.Starting -> {
        statusText.setText(R.string.mcp_status_starting)
        startStopButton.isEnabled = false
      }
      is McpServerState.Running -> {
        statusText.setText(R.string.mcp_status_running)
        urlText.text = state.publicUrl + "/mcp"
        tokenText.text = state.token
        startStopButton.isEnabled = true
        startStopButton.setText(R.string.mcp_action_stop)
        setResultViewsEnabled(true)
      }
      is McpServerState.Failed -> {
        statusText.text = getString(R.string.mcp_status_failed, state.message)
        startStopButton.isEnabled = true
        startStopButton.setText(R.string.mcp_action_start)
        setResultViewsEnabled(false)
      }
    }
  }

  private fun setResultViewsEnabled(enabled: Boolean) {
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
