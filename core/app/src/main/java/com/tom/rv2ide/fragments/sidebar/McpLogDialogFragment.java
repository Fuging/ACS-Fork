/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 */
package com.tom.rv2ide.fragments.sidebar;

import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.DialogFragment;

import com.termux.shared.shell.command.environment.ShellEnvironmentUtils;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.shell.command.environment.TermuxShellEnvironment;
import com.termux.shared.termux.terminal.TermuxTerminalSessionClientBase;
import com.termux.shared.termux.terminal.TermuxTerminalViewClientBase;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;
import com.tom.rv2ide.R;
import com.tom.rv2ide.mcp.McpLog;

import java.io.File;
import java.io.IOException;
import java.util.HashMap;

/**
 * Full-screen, terminal-style view of the MCP server log ({@code mcp-log.txt}).
 *
 * <p>It is a real {@link TerminalView} attached to a {@link TerminalSession} that runs
 * {@code tail -F} on the log file, so it scrolls, wraps and supports text selection exactly like
 * the ACS terminal and follows new lines live. "Copy all" copies the log text itself (not the
 * wrapped screen contents). If the terminal cannot be created, a plain monospace text view with the
 * current log is shown instead, so the log is never unreachable.
 */
public class McpLogDialogFragment extends DialogFragment {

  private static final String TAG = "log-view";
  private static final int COPY_MAX_CHARS = 300_000;
  private static final int TRANSCRIPT_ROWS = 5000;

  @Nullable private FrameLayout body;
  @Nullable private TerminalView terminalView;
  @Nullable private TerminalSession session;

  @NonNull
  @Override
  public Dialog onCreateDialog(@Nullable Bundle savedInstanceState) {
    return new Dialog(requireContext(), android.R.style.Theme_DeviceDefault_NoActionBar);
  }

  @Override
  public void onStart() {
    super.onStart();
    Dialog dialog = getDialog();
    if (dialog != null && dialog.getWindow() != null) {
      Window window = dialog.getWindow();
      window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
    }
  }

  @Nullable
  @Override
  public View onCreateView(
      @NonNull android.view.LayoutInflater inflater,
      @Nullable ViewGroup container,
      @Nullable Bundle savedInstanceState) {
    Context context = requireContext();
    McpLog.get().init(context.getApplicationContext());

    LinearLayout root = new LinearLayout(context);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setBackgroundColor(Color.BLACK);

    TextView title = new TextView(context);
    title.setText(R.string.mcp_log_title);
    title.setTextColor(Color.WHITE);
    title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
    title.setTypeface(Typeface.DEFAULT_BOLD);
    title.setPadding(dp(12), dp(10), dp(12), dp(2));
    root.addView(title);

    File logFile = McpLog.get().getFile();
    TextView path = new TextView(context);
    path.setText(getString(R.string.mcp_log_file, logFile == null ? "?" : logFile.getAbsolutePath()));
    path.setTextColor(0xFF9E9E9E);
    path.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
    path.setTypeface(Typeface.MONOSPACE);
    path.setTextIsSelectable(true);
    path.setPadding(dp(12), 0, dp(12), dp(6));
    root.addView(path);

    LinearLayout buttons = new LinearLayout(context);
    buttons.setOrientation(LinearLayout.HORIZONTAL);
    buttons.setPadding(dp(8), 0, dp(8), dp(6));
    buttons.addView(button(context, R.string.mcp_log_copy_all, v -> copyAll()), weighted());
    buttons.addView(button(context, R.string.mcp_log_clear, v -> clearLog()), weighted());
    buttons.addView(button(context, R.string.mcp_log_close, v -> dismissAllowingStateLoss()), weighted());
    root.addView(buttons);

    body = new FrameLayout(context);
    root.addView(body, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

    setUpTerminal();
    return root;
  }

  @Override
  public void onDestroyView() {
    if (session != null) {
      session.finishIfRunning();
      session = null;
    }
    terminalView = null;
    body = null;
    super.onDestroyView();
  }

  private void setUpTerminal() {
    if (body == null) return;
    try {
      Context context = requireContext();
      TerminalView view = new TerminalView(context, null);
      view.setTerminalViewClient(new TermuxTerminalViewClientBase());
      view.setTextSize(
          (int)
              TypedValue.applyDimension(
                  TypedValue.COMPLEX_UNIT_SP, 10, context.getResources().getDisplayMetrics()));
      view.setTypeface(Typeface.MONOSPACE);
      body.removeAllViews();
      body.addView(view, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
      terminalView = view;
      startTail();
    } catch (Throwable error) {
      McpLog.get().e(TAG, "Could not create the terminal view; falling back to plain text", error);
      showPlainText();
    }
  }

  /** Runs `tail -n +1 -F mcp-log.txt` inside a terminal session attached to the view. */
  private void startTail() {
    Context appContext = requireContext().getApplicationContext();
    File logFile = McpLog.get().getFile();
    if (logFile == null) throw new IllegalStateException("log file is not initialised");
    try {
      if (!logFile.exists()) {
        //noinspection ResultOfMethodCallIgnored
        logFile.createNewFile();
      }
    } catch (IOException ignored) {
      // tail -F copes with a missing file
    }

    File prefixTail = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "tail");
    String tail = prefixTail.canExecute() ? prefixTail.getAbsolutePath() : "/system/bin/tail";

    HashMap<String, String> environment = new TermuxShellEnvironment().getEnvironment(appContext, false);
    environment.put("TERM", "xterm-256color");
    String[] environ = ShellEnvironmentUtils.convertEnvironmentToEnviron(environment).toArray(new String[0]);

    session =
        new TerminalSession(
            tail,
            logFile.getParent(),
            new String[] {"tail", "-n", "+1", "-F", logFile.getAbsolutePath()},
            environ,
            TRANSCRIPT_ROWS,
            new LogSessionClient());
    if (terminalView != null) terminalView.attachSession(session);
  }

  /** Last-resort view: the log as selectable monospace text. */
  private void showPlainText() {
    if (body == null) return;
    Context context = requireContext();
    TextView text = new TextView(context);
    text.setTypeface(Typeface.MONOSPACE);
    text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
    text.setTextColor(0xFFE0E0E0);
    text.setTextIsSelectable(true);
    text.setPadding(dp(8), dp(4), dp(8), dp(4));
    text.setText(McpLog.get().readTail(100_000));
    ScrollView scroll = new ScrollView(context);
    scroll.addView(text);
    body.removeAllViews();
    body.addView(scroll);
    terminalView = null;
    scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
  }

  private void copyAll() {
    String text = McpLog.get().readTail(COPY_MAX_CHARS);
    if (text.isEmpty()) {
      Toast.makeText(requireContext(), R.string.mcp_log_empty, Toast.LENGTH_SHORT).show();
      return;
    }
    copyToClipboard("MCP log", text);
    Toast.makeText(requireContext(), getString(R.string.mcp_log_copied, text.length()), Toast.LENGTH_SHORT).show();
  }

  private void clearLog() {
    McpLog.get().clear();
    if (terminalView == null) {
      showPlainText();
      return;
    }
    // A fresh session resets the screen; tail then starts again from the (now short) file.
    if (session != null) session.finishIfRunning();
    try {
      startTail();
    } catch (Throwable error) {
      McpLog.get().e(TAG, "Could not restart the log tail", error);
      showPlainText();
    }
  }

  private void copyToClipboard(String label, String text) {
    ClipboardManager clipboard = (ClipboardManager) requireContext().getSystemService(Context.CLIPBOARD_SERVICE);
    if (clipboard != null) clipboard.setPrimaryClip(ClipData.newPlainText(label, text));
  }

  private Button button(Context context, int textRes, View.OnClickListener listener) {
    Button button = new Button(context);
    button.setText(textRes);
    button.setAllCaps(false);
    button.setOnClickListener(listener);
    return button;
  }

  private LinearLayout.LayoutParams weighted() {
    LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    params.setMargins(dp(4), 0, dp(4), 0);
    params.gravity = Gravity.CENTER_VERTICAL;
    return params;
  }

  private int dp(int value) {
    return (int)
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, value, requireContext().getResources().getDisplayMetrics());
  }

  /** Redraws the terminal when tail prints, and lets long-press selection copy to the clipboard. */
  private final class LogSessionClient extends TermuxTerminalSessionClientBase {
    @Override
    public void onTextChanged(@NonNull TerminalSession changedSession) {
      if (terminalView != null) terminalView.onScreenUpdated();
    }

    @Override
    public void onCopyTextToClipboard(@NonNull TerminalSession copiedSession, String text) {
      if (text != null && !text.isEmpty() && isAdded()) copyToClipboard("MCP log", text);
    }
  }
}
