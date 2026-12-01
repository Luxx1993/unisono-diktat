/*
 * Copyright (C) 2026 Luxx1993
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.dictate

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * A small diagnostics log the user can copy from the About page and send along with a bug report.
 *
 * Logcat is out of reach on a phone without a computer, and the voice-input paths (SwiftKey's mic key, the
 * recognition popup, the recognition service) fail without a screen of their own to say why. So the steps
 * that matter are written here as well: which surface started, the controller's state changes, where the
 * result went, how each request ended. Never a key and never dictated text, only lengths and kinds.
 *
 * Kept in memory and mirrored to a file in the app's private storage (last [MAX_LINES] lines), so a crash or
 * a process restart between dictating and copying does not lose it.
 */
object DiagLog {
    private const val MAX_LINES = 400
    private const val FILE_NAME = "diagnostics.log"

    private val lines = ArrayDeque<String>()
    @Volatile
    private var file: File? = null

    // SimpleDateFormat is not thread-safe, and lines come from the main thread, OkHttp's threads and the IO
    // pool at once: formatted only under the lock below.
    private val time = SimpleDateFormat("dd.MM. HH:mm:ss.SSS", Locale.GERMANY)

    // One thread for the file, so writes keep their order and no caller (the main thread included) waits
    // on the disk.
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "diktat-diaglog").apply { isDaemon = true } }

    fun init(context: Context) {
        val f = File(context.filesDir, FILE_NAME)
        file = f
        synchronized(lines) {
            if (lines.isEmpty() && f.exists()) {
                runCatching { f.readLines().takeLast(MAX_LINES).forEach { lines.addLast(it) } }
            }
        }
    }

    fun i(tag: String, message: String) {
        runCatching { Log.i(tag, message) }
        val line = synchronized(lines) {
            "${time.format(Date())} [$tag] $message".also {
                lines.addLast(it)
                while (lines.size > MAX_LINES) lines.removeFirst()
            }
        }
        val f = file ?: return
        io.execute {
            runCatching { f.appendText(line + "\n") }
            trimFileIfLarge(f)
        }
    }

    fun text(): String = synchronized(lines) { lines.joinToString("\n") }

    fun clear() {
        synchronized(lines) { lines.clear() }
        val f = file ?: return
        io.execute { runCatching { f.writeText("") } }
    }

    private fun trimFileIfLarge(f: File) {
        if (f.length() < 256 * 1024) return
        runCatching { f.writeText(text() + "\n") }
    }
}
