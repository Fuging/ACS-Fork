/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 */
package com.tom.rv2ide.actions.sidebar

import android.content.Context
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.tom.rv2ide.R
import com.tom.rv2ide.actions.ActionData
import com.tom.rv2ide.fragments.sidebar.McpServerFragment
import kotlin.reflect.KClass

/**
 * Sidebar tab for starting/stopping the on-device MCP server (terminal, build/run
 * and file tools exposed over a Cloudflare quick tunnel) so this ACS project can
 * be connected to Claude (or any other MCP client) as a custom remote connector.
 *
 * @author Generated for ACS MCP integration
 */
class McpServerSidebarAction(context: Context, override val order: Int) : AbstractSidebarAction() {

  override val id: String = ID
  override val fragmentClass: KClass<out Fragment> = McpServerFragment::class

  init {
    label = context.getString(R.string.title_mcp_server)
    icon = ContextCompat.getDrawable(context, R.drawable.ic_mcp_server)
    iconRes = R.drawable.ic_mcp_server
  }

  companion object {
    const val ID = "ide.editor.sidebar.mcp_server"
  }

  override suspend fun execAction(data: ActionData): Any {
    return true
  }
}
