package com.igris.assistant

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.abs

/**
 * Fair-play live chessboard FEN reader for ChessOverlayService `Scan`.
 * STRICT: Image analysis only — zero auto-click or tap automation.
 *
 * Pipeline:
 * 1) Crop board region from fresh screenshot (with small vertical padding for Chess.com/Lichess).
 * 2) Fast 8x8 alternating-luminance check (skips obvious non-board screens).
 * 3) Gemini Vision API call (supports Neo, Classic, and custom artistic piece themes).
 * 4) Extract FEN, strictly enforce turn from Flip state (Flip:W -> w, Flip:B -> b),
 *    and validate with ChessEngine.validateFen().
 */
object ChessVisionReader {

    const val KEY_GEMINI = "gemini_api_key"
    private val GEMINI_MODELS = listOf(
        "gemini-2.5-flash",
        "gemini-2.0-flash",
        "gemini-1.5-flash"
    )
    private val FEN_PLACEMENT_RE = Regex(
        "([pnbrqkPNBRQK1-8]+(?:/[pnbrqkPNBRQK1-8]+){7})(?:\\s+([wb]))?(?:\\s+([KQkq-]+))?(?:\\s+([a-h][36]|-))?"
    )

    data class ReadResult(
        val ok: Boolean,
        val fen: String = "",
        val model: String = "",
        val error: String = ""
    )

    fun readGeminiKey(ctx: Context): String {
        return try {
            ctx.getSharedPreferences(IgrisReplyOverlayService.PREFS_KEY, Context.MODE_PRIVATE)
                .getString(KEY_GEMINI, "")?.trim().orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    fun cropBoardRect(
        src: Bitmap,
        leftFrac: Float,
        topFrac: Float,
        rightFrac: Float,
        bottomFrac: Float
    ): Bitmap {
        val w = src.width
        val h = src.height
        val l = (w * leftFrac.coerceIn(0f, 0.95f)).toInt().coerceIn(0, (w - 64).coerceAtLeast(0))
        val t = (h * topFrac.coerceIn(0f, 0.95f)).toInt().coerceIn(0, (h - 64).coerceAtLeast(0))
        val r = (w * rightFrac.coerceIn(0.05f, 1f)).toInt().coerceIn((l + 64).coerceAtMost(w), w)
        val b = (h * bottomFrac.coerceIn(0.05f, 1f)).toInt().coerceIn((t + 64).coerceAtMost(h), h)
        val cropW = (r - l).coerceAtLeast(64.coerceAtMost(w))
        val cropH = (b - t).coerceAtLeast(64.coerceAtMost(h))
        val cropped = Bitmap.createBitmap(src, l, t, cropW, cropH)
        val maxDim = 768
        return if (cropped.width > maxDim || cropped.height > maxDim) {
            val scale = maxDim.toFloat() / maxOf(cropped.width, cropped.height).toFloat()
            val nw = (cropped.width * scale).toInt().coerceAtLeast(64)
            val nh = (cropped.height * scale).toInt().coerceAtLeast(64)
            val scaled = Bitmap.createScaledBitmap(cropped, nw, nh, true)
            if (scaled !== cropped) cropped.recycle()
            scaled
        } else {
            cropped
        }
    }

    fun cropBoardBitmap(
        src: Bitmap,
        boardLeftFrac: Float,
        boardTopFrac: Float,
        boardSizeFrac: Float
    ): Bitmap {
        val w = src.width.toFloat()
        val h = src.height.toFloat().coerceAtLeast(1f)
        val sizePx = w * boardSizeFrac
        val pad = sizePx * 0.04f
        val rFrac = (boardLeftFrac + boardSizeFrac).coerceIn(0.05f, 1f)
        val tFrac = ((h * boardTopFrac - pad) / h).coerceIn(0f, 0.95f)
        val bFrac = ((h * boardTopFrac + sizePx + pad) / h).coerceIn(0.05f, 1f)
        return cropBoardRect(src, boardLeftFrac, tFrac, rFrac, bFrac)
    }

    /** Fast lightweight 8x8 checkerboard contrast check (runs in ~2ms). */
    fun looksLikeChessboard(bmp: Bitmap): Boolean {
        return try {
            val w = bmp.width
            val h = bmp.height
            if (w < 64 || h < 64) return false
            val sqSize = minOf(w, h)
            val offX = (w - sqSize) / 2
            val offY = (h - sqSize) / 2
            val lum = Array(8) { DoubleArray(8) }
            for (r in 0 until 8) {
                for (f in 0 until 8) {
                    // Sample near square corner (avoids piece silhouette in square center)
                    val px = (offX + (f + 0.16) * (sqSize / 8.0)).toInt().coerceIn(0, w - 1)
                    val py = (offY + (r + 0.16) * (sqSize / 8.0)).toInt().coerceIn(0, h - 1)
                    val c = bmp.getPixel(px, py)
                    lum[r][f] = 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)
                }
            }
            var alternating = 0
            var pairs = 0
            for (r in 0 until 8) {
                for (f in 0 until 7) {
                    val diff = abs(lum[r][f] - lum[r][f + 1])
                    pairs++
                    if (diff >= 18.0) alternating++
                }
            }
            alternating >= (pairs * 0.45).toInt()
        } catch (_: Exception) {
            true
        }
    }

    /**
     * Parses raw Vision output into a normalized FEN, strictly forcing turn from Flip state:
     * Flip:W (flipped=false) -> 'w', Flip:B (flipped=true) -> 'b'.
     */
    fun extractAndNormalizeFen(rawText: String, flipped: Boolean): String? {
        val cleaned = rawText
            .replace("```fen", "", ignoreCase = true)
            .replace("```", "")
            .trim()
        val m = FEN_PLACEMENT_RE.find(cleaned) ?: return null
        val placement = m.groupValues[1].trim()
        val forcedTurn = if (flipped) "b" else "w"
        val rawCastle = m.groupValues.getOrNull(3)?.trim().orEmpty()
        val castle = if (rawCastle.isNotEmpty() && rawCastle.all { it in "KQkq-" }) rawCastle else "-"
        val rawEp = m.groupValues.getOrNull(4)?.trim().orEmpty()
        val ep = if (rawEp.matches(Regex("[a-h][36]|-"))) rawEp else "-"
        val candidate = "$placement $forcedTurn $castle $ep 0 1"
        return if (ChessEngine.validateFen(candidate).valid) candidate else null
    }

    private fun encodeJpegBase64(bmp: Bitmap): String {
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 82, bos)
        return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
    }

    fun readFenWithGemini(ctx: Context, boardBmp: Bitmap, flipped: Boolean): ReadResult {
        val apiKey = readGeminiKey(ctx)
        if (!apiKey.startsWith("AIza") || apiKey.length < 20) {
            return ReadResult(
                ok = false,
                error = "Gemini key Settings me add karo (live Scan ke liye)."
            )
        }
        val b64 = try {
            encodeJpegBase64(boardBmp)
        } catch (e: Exception) {
            return ReadResult(ok = false, error = "Image encode error.")
        }
        val sideBottom = if (flipped) "BLACK" else "WHITE"
        val turnChar = if (flipped) "b" else "w"
        val prompt = """
Read this 8x8 chessboard screenshot carefully (supports Classic, Neo, 3D, or custom artistic piece themes).
The player's pieces at the BOTTOM edge are $sideBottom.
Standard FEN piece placement ALWAYS starts at RANK 8 (Black's back rank) and ends at RANK 1 (White's back rank):
- Uppercase = White (P N B R Q K), lowercase = Black (p n b r q k).
- Empty squares = digits 1-8.
- Side to move is '$turnChar'.
If no clear 8x8 chessboard with both kings is visible, reply ONLY: NO_BOARD
Otherwise reply ONLY with the single FEN string (no markdown, no explanation):
<rank8>/<rank7>/<rank6>/<rank5>/<rank4>/<rank3>/<rank2>/<rank1> $turnChar - - 0 1
""".trim()

        val payload = JSONObject().apply {
            put("contents", JSONArray().put(
                JSONObject().put("parts", JSONArray()
                    .put(JSONObject().put("text", prompt))
                    .put(JSONObject().put("inline_data", JSONObject()
                        .put("mime_type", "image/jpeg")
                        .put("data", b64)
                    ))
                )
            ))
            put("generationConfig", JSONObject()
                .put("temperature", 0.0)
                .put("maxOutputTokens", 120)
            )
        }.toString()

        var lastErr = "Board clear nahi dikha — Classic/Neo theme try karo"
        for (model in GEMINI_MODELS) {
            var conn: HttpURLConnection? = null
            try {
                val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
                conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 6000
                    readTimeout = 10000
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("x-goog-api-key", apiKey)
                }
                conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                if (code == 404) continue
                if (code == 401 || code == 403) {
                    return ReadResult(ok = false, error = "Gemini key invalid ya expired hai.")
                }
                if (code !in 200..299) {
                    lastErr = "Vision HTTP $code — phir Scan dabao"
                    continue
                }
                val text = JSONObject(body)
                    .optJSONArray("candidates")
                    ?.optJSONObject(0)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts")
                    ?.optJSONObject(0)
                    ?.optString("text", "")
                    ?.trim().orEmpty()
                if (text.contains("NO_BOARD", ignoreCase = true)) {
                    return ReadResult(ok = false, error = "Board clear nahi dikha — Classic/Neo theme try karo")
                }
                val fen = extractAndNormalizeFen(text, flipped)
                if (fen != null) {
                    return ReadResult(ok = true, fen = fen, model = model)
                }
                lastErr = "Board clear nahi dikha — Classic/Neo theme try karo"
            } catch (_: Exception) {
                lastErr = "Vision network error — internet check karo"
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }
        return ReadResult(ok = false, error = lastErr)
    }
}
