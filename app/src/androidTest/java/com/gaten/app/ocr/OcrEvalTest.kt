/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.ocr

import android.graphics.BitmapFactory
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * The phone half of tools/ocr-eval: reads the case images the host pushed, runs Gaten's ML Kit path
 * on each, and writes `results.json` for `python -m ocr_eval phone` to import and score.
 *
 * Not a pass/fail test: it records what ML Kit read. It is skipped (assumption) when no manifest has
 * been pushed, so an ordinary instrumented run is unaffected. Run it with
 * `tools/ocr-eval/phone_run.sh`, never `connectedAndroidTest` (that uninstalls the app and wipes its
 * data). Layout under the app's external files dir, [DIR]: `manifest.json`, `images/<file>`; output
 * `results.json`.
 *
 * - line mode: the line is cropped by its ground-truth box and read with [JapaneseOcr.readWithMlKit]
 *   (what the reader does for a tap or circle);
 * - full mode: the whole image goes through [JapaneseOcr.detectLines] (what the scanner does), for
 *   screenshot / multi-line cases whose every line has a box.
 */
@RunWith(AndroidJUnit4::class)
class OcrEvalTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun evalDir(): File {
        val arg = InstrumentationRegistry.getArguments().getString("evalDir")
        return if (arg != null) File(arg)
        else File(instrumentation.targetContext.getExternalFilesDir(null), DIR)
    }

    @Test
    fun readEveryPushedCase() = runBlocking {
        val dir = evalDir()
        val manifestFile = File(dir, "manifest.json")
        assumeTrue("no manifest at $manifestFile; push one with tools/ocr-eval/phone_run.sh", manifestFile.isFile)
        val cases = JSONObject(manifestFile.readText()).getJSONArray("cases")
        val results = JSONArray()

        // Warm the client so model load is not billed to the first case.
        BitmapFactory.decodeFile(File(dir, cases.getJSONObject(0).getString("image")).path)?.let {
            JapaneseOcr.detectLines(it)
        }

        for (c in 0 until cases.length()) {
            val case = cases.getJSONObject(c)
            val id = case.getString("id")
            val bitmap = BitmapFactory.decodeFile(File(dir, case.getString("image")).path) ?: continue
            val lines = case.getJSONArray("lines")
            val boxes = (0 until lines.length()).map { i ->
                val b = lines.getJSONObject(i).optJSONArray("box")
                if (b == null) Box(0, 0, bitmap.width, bitmap.height)
                else Box(b.getInt(0), b.getInt(1), b.getInt(2), b.getInt(3))
            }
            for (i in boxes.indices) {
                val started = SystemClock.elapsedRealtime()
                val pred = JapaneseOcr.readWithMlKit(bitmap, boxes[i]) ?: ""
                results.put(
                    JSONObject().put("type", "line").put("case", id).put("mode", "line").put("i", i)
                        .put("pred", pred).put("ms", SystemClock.elapsedRealtime() - started)
                )
            }
            if (case.getBoolean("full")) {
                val started = SystemClock.elapsedRealtime()
                val found = JapaneseOcr.detectLines(bitmap)
                val ms = SystemClock.elapsedRealtime() - started
                val arr = JSONArray()
                for (l in found) {
                    arr.put(
                        JSONObject().put("text", l.text).put(
                            "box", JSONArray(listOf(l.bounds.left, l.bounds.top, l.bounds.right, l.bounds.bottom))
                        )
                    )
                }
                results.put(JSONObject().put("type", "full").put("case", id).put("lines", arr).put("ms", ms))
            }
            bitmap.recycle()
        }

        val out = JSONObject()
            .put("model", "mlkit")
            .put("version", "mlkit-text-recognition-japanese")
            .put("device", "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} (API ${android.os.Build.VERSION.SDK_INT})")
            .put("results", results)
        File(dir, "results.json").writeText(out.toString())
    }

    private companion object {
        const val DIR = "ocr_eval"
    }
}
