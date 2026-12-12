/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 */
package com.tom.rv2ide.mcp;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.RandomAccessFile;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Log of everything the MCP server does (start/stop, tunnel output, every HTTP request and tool
 * call), written to {@code mcp-log.txt} in the app's external files directory, i.e.
 * {@code /storage/emulated/0/Android/data/<package>/files/mcp-log.txt}, so it survives restarts and
 * can be read even when the app UI is unusable.
 *
 * <p>Secrets never reach the file: every registered secret (the bearer token, past and present) and
 * the token segment of {@code /mcp/<token>} URLs are replaced with {@code <token>}.
 *
 * <p>Thread-safe. Until {@link #init(Context)} is called, lines go to {@code System.err}.
 */
public final class McpLog {

  public static final String FILE_NAME = "mcp-log.txt";

  private static final long MAX_BYTES = 2L * 1024 * 1024;
  private static final long KEEP_BYTES = 512L * 1024;
  private static final Pattern URL_TOKEN = Pattern.compile("(/mcp/)[^\\s\"'/?#]+");
  private static final McpLog INSTANCE = new McpLog();

  private final Object lock = new Object();
  private final Set<String> secrets = new LinkedHashSet<>();
  private final SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US);
  private volatile File file;

  private McpLog() {}

  public static McpLog get() {
    return INSTANCE;
  }

  /** Chooses the log file. Idempotent. Falls back to internal storage if external is unavailable. */
  public void init(Context context) {
    synchronized (lock) {
      if (file != null) return;
      File dir = null;
      try {
        dir = context.getExternalFilesDir(null);
        if (dir != null && !dir.exists() && !dir.mkdirs()) dir = null;
      } catch (Exception ignored) {
        dir = null;
      }
      if (dir == null) dir = context.getFilesDir();
      file = new File(dir, FILE_NAME);
    }
    i("log", "---- log opened: " + file.getAbsolutePath());
  }

  /** The log file, or null before {@link #init(Context)}. */
  public File getFile() {
    return file;
  }

  /** Registers a value that must never appear in the log (e.g. the bearer token). */
  public void addSecret(String secret) {
    if (secret == null || secret.length() < 8) return;
    synchronized (lock) {
      secrets.add(secret);
    }
  }

  public void i(String tag, String message) {
    write("I", tag, message, null);
  }

  public void w(String tag, String message) {
    write("W", tag, message, null);
  }

  public void e(String tag, String message) {
    write("E", tag, message, null);
  }

  public void e(String tag, String message, Throwable error) {
    write("E", tag, message, error);
  }

  /** Empties the log file. */
  public void clear() {
    synchronized (lock) {
      File f = file;
      if (f == null) return;
      try (FileOutputStream out = new FileOutputStream(f, false)) {
        out.write(new byte[0]);
      } catch (IOException ignored) {
        // nothing sensible to do
      }
    }
    i("log", "---- log cleared");
  }

  /**
   * Returns at most the last {@code maxChars} characters of the log (whole lines only), for the
   * "Copy all" button. Clipboard transactions are limited to ~1 MB, hence the cap.
   */
  public String readTail(int maxChars) {
    File f = file;
    if (f == null || !f.isFile()) return "";
    synchronized (lock) {
      try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
        long length = raf.length();
        long start = Math.max(0, length - (long) maxChars * 2);
        raf.seek(start);
        byte[] bytes = new byte[(int) (length - start)];
        raf.readFully(bytes);
        String text = new String(bytes, StandardCharsets.UTF_8);
        boolean truncated = start > 0;
        if (truncated) {
          int firstNewline = text.indexOf('\n');
          text = firstNewline >= 0 ? text.substring(firstNewline + 1) : text;
        }
        if (text.length() > maxChars) {
          text = text.substring(text.length() - maxChars);
          int firstNewline = text.indexOf('\n');
          text = firstNewline >= 0 ? text.substring(firstNewline + 1) : text;
          truncated = true;
        }
        return truncated ? "[... earlier log lines omitted ...]\n" + text : text;
      } catch (IOException e) {
        return "(could not read log: " + e.getMessage() + ")";
      }
    }
  }

  private void write(String level, String tag, String message, Throwable error) {
    StringBuilder line = new StringBuilder();
    synchronized (lock) {
      line.append(format.format(new Date()));
    }
    line.append(' ').append(level).append('/').append(tag).append(": ");
    line.append(message == null ? "null" : message.replace("\n", "\n    "));
    line.append('\n');
    if (error != null) {
      StringWriter trace = new StringWriter();
      error.printStackTrace(new PrintWriter(trace));
      line.append(trace.toString().replace("\n", "\n    ").trim()).append('\n');
    }
    append(redact(line.toString()));
  }

  private String redact(String text) {
    String result = text;
    synchronized (lock) {
      for (String secret : secrets) {
        if (result.contains(secret)) result = result.replace(secret, "<token>");
      }
    }
    Matcher matcher = URL_TOKEN.matcher(result);
    return matcher.replaceAll("$1<token>");
  }

  private void append(String text) {
    synchronized (lock) {
      File f = file;
      if (f == null) {
        System.err.print(text);
        return;
      }
      try {
        if (f.length() > MAX_BYTES) rotate(f);
        try (FileOutputStream out = new FileOutputStream(f, true)) {
          out.write(text.getBytes(StandardCharsets.UTF_8));
        }
      } catch (IOException e) {
        System.err.print(text);
      }
    }
  }

  /** Keeps only the last {@link #KEEP_BYTES} of the file. */
  private void rotate(File f) throws IOException {
    byte[] tail;
    try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
      long start = Math.max(0, raf.length() - KEEP_BYTES);
      raf.seek(start);
      tail = new byte[(int) (raf.length() - start)];
      raf.readFully(tail);
    }
    int offset = 0;
    for (int i = 0; i < tail.length; i++) {
      if (tail[i] == '\n') {
        offset = i + 1;
        break;
      }
    }
    try (FileOutputStream out = new FileOutputStream(f, false)) {
      out.write("[... log rotated, earlier lines dropped ...]\n".getBytes(StandardCharsets.UTF_8));
      out.write(tail, offset, tail.length - offset);
    }
  }
}
