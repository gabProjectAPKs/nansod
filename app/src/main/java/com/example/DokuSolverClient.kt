package com.example

import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

class DokuSolverClient {
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .writeTimeout(35, TimeUnit.SECONDS)
        .build()

    // Holds normalized grid bounds returned from Gemini (values from 0 to 1000)
    var lastDetectedBounds: Rect? = null

    suspend fun solve(
        bitmap: Bitmap,
        gridRect: Rect?,
        savedApiKey: String?,
        onStatus: (String) -> Unit
    ): SudokuSolution = withContext(Dispatchers.IO) {

        lastDetectedBounds = null
        val buildKey = BuildConfig.GEMINI_API_KEY
        val hasBuildKey = buildKey.isNotEmpty() && buildKey != "MY_GEMINI_API_KEY" && !buildKey.startsWith("PLACEHOLDER")
        val finalApiKey = if (!savedApiKey.isNullOrBlank()) savedApiKey.trim() else if (hasBuildKey) buildKey else ""
        val hasGeminiKey = finalApiKey.isNotEmpty()

        if (hasGeminiKey) {
            try {
                onStatus("🧠 Solving with Native Gemini API…")
                return@withContext solveWithGemini(bitmap, finalApiKey, onStatus)
            } catch (e: Exception) {
                android.util.Log.e("DokuSolverClient", "Gemini API error; falling back to DokuSolver", e)
                onStatus("🔄 Gemini failed, falling back to Web solver…")
            }
        } else {
            onStatus("ℹ️ Please configure GEMINI_API_KEY for 3x faster solving")
        }

        // Web Solver Fallback - Always send the full original screenshot to ensure robust auto-detection
        onStatus("📤 Preparing whole screen for Web Solver…")
        val baos = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 90, baos)
        val jpegBytes = baos.toByteArray()

        onStatus("📤 Sending image to Web Solver…")
        val uploadBody = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("image", "sudoku.jpg",
                jpegBytes.toRequestBody("image/jpeg".toMediaType()))
            .build()

        val uploadReq = Request.Builder()
            .url("https://www.dokusolver.com/api/solve-image")
            .post(uploadBody)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 10; K)")
            .header("Origin", "https://www.dokusolver.com")
            .header("Referer", "https://www.dokusolver.com/")
            .header("Accept", "*/*")
            .build()

        val uuid = client.newCall(uploadReq).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("Upload HTTP ${resp.code}")
            val body = resp.body?.string() ?: throw IOException("Empty response body")
            Regex(""""uuid"\s*:\s*"([0-9a-f-]+)"""").find(body)?.groupValues?.get(1)
                ?: throw IOException("No UUID in upload response: $body")
        }

        onStatus("🧠 Solver active… [id: ${uuid.take(8)}]")
        delay(3000)

        val statusUrl = "https://www.dokusolver.com/solution/$uuid/status"
        repeat(20) { attempt ->
            if (attempt > 0) delay(2000)

            val statusReq = Request.Builder()
                .url(statusUrl)
                .header("Referer", "https://www.dokusolver.com/")
                .header("Accept", "*/*")
                .build()

            val (status, body) = client.newCall(statusReq).execute().use { resp ->
                val b = resp.body?.string() ?: throw IOException("Empty polling response")
                val s = Regex(""""status"\s*:\s*"([^"]+)"""").find(b)?.groupValues?.get(1) ?: ""
                Pair(s, b)
            }

            when (status) {
                "done" -> {
                    onStatus("📋 Parsing JSON matrix…")
                    return@withContext parseGrids(body)
                }
                "failed", "error" -> throw IOException("DokuSolver website error: $status")
                else -> onStatus("🧠 Engine solving… (${(attempt + 1) * 2}s)")
            }
        }

        throw IOException("Web solver timed out")
    }

    private suspend fun solveWithGemini(bitmap: Bitmap, apiKey: String, onStatus: (String) -> Unit): SudokuSolution {
        // Compress image to JPEG
        val baos = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 85, baos)
        val jpegBytes = baos.toByteArray()
        val base64Image = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)

        val prompt = """
            Analyze this screenshot containing a Sudoku puzzle.
            1. Detect the 9x9 board on the screen.
            2. Build the 'original_grid' representing pre-filled values (cells containing numbers 1-9; use 0 for empty cells).
            3. Compute the completely solved valid Sudoku board 'solved_grid'. It must strictly satisfy all rules of Sudoku (rows, columns, and 3x3 blocks containing digits 1-9 without duplicates) and match the original board numbers.
            4. Detect the region where the 9x9 Sudoku grid is situated. Return coordinates 'top', 'left', 'bottom', 'right' as integers representing its location as fraction components from 0 to 1000.
            
            Format your final response in raw JSON adhering to this exact schema:
            {
              "original_grid": [[0,0,3,...],[...]],
              "solved_grid": [[5,8,3,...],[...]],
              "grid_bounds_1000": { "top": 210, "left": 45, "bottom": 715, "right": 955 }
            }
        """.trimIndent()

        val escapedPrompt = escapeJsonString(prompt)
        val jsonPayload = """
            {
              "contents": [
                {
                  "parts": [
                    { "text": "$escapedPrompt" },
                    {
                      "inlineData": {
                        "mimeType": "image/jpeg",
                        "data": "$base64Image"
                      }
                    }
                  ]
                }
              ],
              "generationConfig": {
                "responseMimeType": "application/json"
              }
            }
        """.trimIndent()

        val url = "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash:generateContent?key=$apiKey"
        val body = jsonPayload.toRequestBody("application/json; charset=utf-8".toMediaType())
        val req = Request.Builder()
            .url(url)
            .post(body)
            .build()

        val responseStr = client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                val errBody = resp.body?.string() ?: ""
                throw IOException("Gemini API returned error: HTTP ${resp.code}. Details: $errBody")
            }
            resp.body?.string() ?: throw IOException("Empty response from Gemini Content API")
        }

        val root = JSONObject(responseStr)
        val candidates = root.getJSONArray("candidates")
        val candidate = candidates.getJSONObject(0)
        val contentObj = candidate.getJSONObject("content")
        val parts = contentObj.getJSONArray("parts")
        val part = parts.getJSONObject(0)
        val textJson = part.getString("text")

        val jsonStartIndex = textJson.indexOf("{")
        val jsonEndIndex = textJson.lastIndexOf("}")
        if (jsonStartIndex == -1 || jsonEndIndex == -1) {
            throw IOException("Invalid JSON within model output: $textJson")
        }
        val cleanJson = textJson.substring(jsonStartIndex, jsonEndIndex + 1)
        val responseObj = JSONObject(cleanJson)

        val origArray = responseObj.getJSONArray("original_grid")
        val solvedArray = responseObj.getJSONArray("solved_grid")

        val originalGrid = Array(9) { IntArray(9) }
        val solvedGrid = Array(9) { IntArray(9) }

        for (r in 0 until 9) {
            val rowOrig = origArray.getJSONArray(r)
            val rowSolved = solvedArray.getJSONArray(r)
            for (c in 0 until 9) {
                originalGrid[r][c] = rowOrig.getInt(c)
                solvedGrid[r][c] = rowSolved.getInt(c)
            }
        }

        if (responseObj.has("grid_bounds_1000")) {
            val boundsObj = responseObj.optJSONObject("grid_bounds_1000")
            if (boundsObj != null) {
                val gTop = boundsObj.optInt("top")
                val gLeft = boundsObj.optInt("left")
                val gBottom = boundsObj.optInt("bottom")
                val gRight = boundsObj.optInt("right")
                lastDetectedBounds = Rect(gLeft, gTop, gRight, gBottom)
            }
        }

        return SudokuSolution(originalGrid, solvedGrid)
    }

    private fun escapeJsonString(str: String): String {
        val out = StringBuilder()
        for (ch in str) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        val ss = "0000" + Integer.toHexString(ch.code)
                        out.append("\\u" + ss.substring(ss.length - 4))
                    } else {
                        out.append(ch)
                    }
                }
            }
        }
        return out.toString()
    }

    private fun parseGrids(json: String): SudokuSolution {
        fun extractGrid(key: String): Array<IntArray> {
            val start = json.indexOf(""""$key"""")
            check(start >= 0) { "Key $key not found" }
            val arrStart = json.indexOf('[', start)

            var depth = 0; var pos = arrStart
            while (pos < json.length) {
                when (json[pos]) { '[' -> depth++; ']' -> { depth--; if (depth == 0) break } }
                pos++
            }
            val outerArray = json.substring(arrStart, pos + 1)

            val grid = Array(9) { IntArray(9) }
            var row = 0
            val rowPattern = Regex("""\[([^\[\]]+)]""")
            rowPattern.findAll(outerArray).forEach { match ->
                if (row >= 9) return@forEach
                val nums = match.groupValues[1].split(",").map { it.trim().toInt() }
                nums.forEachIndexed { col, v -> if (col < 9) grid[row][col] = v }
                row++
            }
            return grid
        }

        return SudokuSolution(
            originalGrid = extractGrid("original_grid"),
            solvedGrid   = extractGrid("solved_grid")
        )
    }
}
