// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.quickcut

import android.content.Context
import android.content.SharedPreferences
import android.media.MediaMetadataRetriever
import app.concat.editor.api.Commands
import app.concat.editor.api.ConcatApi
import app.concat.editor.concat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.abs

enum class QuickCutAspect(val id: String, val label: String, val width: Int, val height: Int) {
    Portrait916("9:16", "9:16", 1080, 1920),
    Landscape169("16:9", "16:9", 1920, 1080),
    Portrait34("3:4", "3:4", 1080, 1440),
    Square11("1:1", "1:1", 1080, 1080),
}

enum class TextWrapMode { AUTO, PUNCTUATION, FIXED, MANUAL }

enum class TransparentTextPreset(
    val id: String,
    val nameKey: String,
    val fontFamily: String,
    val fontWeight: Double,
    val defaultFontSize: Double,
    val textColor: String,
    val strokeColor: String,
    val strokeWidth: Double,
    val shadow: Boolean,
    val plateColor: String, // "" means 100% pure transparent
    val platePadX: Double,
    val platePadY: Double,
    val plateRadius: Double,
    val defaultWrapMode: TextWrapMode,
    val hasBorderFrame: Boolean = false,
) {
    WHITE_STROKE(
        id = "white_stroke",
        nameKey = "bkcut.quickcut.styleWhiteStroke",
        fontFamily = "Hanken Grotesk",
        fontWeight = 700.0,
        defaultFontSize = 0.068,
        textColor = "#FFFFFF",
        strokeColor = "#000000",
        strokeWidth = 0.011,
        shadow = true,
        plateColor = "",
        platePadX = 0.0,
        platePadY = 0.0,
        plateRadius = 0.0,
        defaultWrapMode = TextWrapMode.AUTO,
    ),
    WARM_YELLOW(
        id = "warm_yellow",
        nameKey = "bkcut.quickcut.styleWarmYellow",
        fontFamily = "Hanken Grotesk",
        fontWeight = 800.0,
        defaultFontSize = 0.072,
        textColor = "#FFE169",
        strokeColor = "#141418",
        strokeWidth = 0.015,
        shadow = true,
        plateColor = "",
        platePadX = 0.0,
        platePadY = 0.0,
        plateRadius = 0.0,
        defaultWrapMode = TextWrapMode.PUNCTUATION,
    ),
    FROSTED_CARD(
        id = "frosted_card",
        nameKey = "bkcut.quickcut.styleFrostedCard",
        fontFamily = "Hanken Grotesk",
        fontWeight = 600.0,
        defaultFontSize = 0.060,
        textColor = "#F5F5F7",
        strokeColor = "#000000",
        strokeWidth = 0.0,
        shadow = false,
        plateColor = "#181B22BF",
        platePadX = 0.042,
        platePadY = 0.024,
        plateRadius = 0.022,
        defaultWrapMode = TextWrapMode.AUTO,
    ),
    ART_FRAME(
        id = "art_frame",
        nameKey = "bkcut.quickcut.styleArtFrame",
        fontFamily = "serif",
        fontWeight = 500.0,
        defaultFontSize = 0.062,
        textColor = "#FAF7F0",
        strokeColor = "#18181B",
        strokeWidth = 0.004,
        shadow = false,
        plateColor = "#14161A80",
        platePadX = 0.048,
        platePadY = 0.026,
        plateRadius = 0.008,
        defaultWrapMode = TextWrapMode.PUNCTUATION,
        hasBorderFrame = true,
    ),
}

data class QuickCutStyleConfig(
    val preset: TransparentTextPreset = TransparentTextPreset.WHITE_STROKE,
    val fontSize: Double = TransparentTextPreset.WHITE_STROKE.defaultFontSize,
    val fontWeight: Double = TransparentTextPreset.WHITE_STROKE.fontWeight,
    val color: String = TransparentTextPreset.WHITE_STROKE.textColor,
    val lineHeight: Double = 1.28,
    val letterSpacing: Double = 0.0,
    val align: String = "center", // "left", "center", "right"
    val strokeColor: String = TransparentTextPreset.WHITE_STROKE.strokeColor,
    val strokeWidth: Double = TransparentTextPreset.WHITE_STROKE.strokeWidth,
    val shadow: Boolean = TransparentTextPreset.WHITE_STROKE.shadow,
    val plateEnabled: Boolean = false,
    val plateColor: String = "#181B22BF",
    val wrapMode: TextWrapMode = TransparentTextPreset.WHITE_STROKE.defaultWrapMode,
    val fixedCharsPerLine: Int = 12,
    /** Normalized offset relative to canvas center (-0.42..0.42), matching concat-doc SetClipTransform. */
    val offsetX: Double = 0.0,
    val offsetY: Double = 0.24,
) {
    fun withPreset(p: TransparentTextPreset): QuickCutStyleConfig = copy(
        preset = p,
        fontSize = p.defaultFontSize,
        fontWeight = p.fontWeight,
        color = p.textColor,
        strokeColor = p.strokeColor,
        strokeWidth = p.strokeWidth,
        shadow = p.shadow,
        plateEnabled = p.plateColor.isNotEmpty(),
        plateColor = p.plateColor.ifEmpty { "#181B22BF" },
        wrapMode = p.defaultWrapMode,
    )

    fun clampedOffset(x: Double, y: Double): QuickCutStyleConfig = copy(
        offsetX = x.coerceIn(-0.42, 0.42),
        offsetY = y.coerceIn(-0.42, 0.42),
    )

    fun toWireTextStyle(formattedContent: String): JSONObject = JSONObject()
        .put("content", formattedContent)
        .put("fontFamily", preset.fontFamily)
        .put("fontSize", fontSize.coerceIn(0.025, 0.22))
        .put("fontWeight", fontWeight.coerceIn(100.0, 900.0))
        .put("color", color)
        .put("opacity", 1.0)
        .put("align", align)
        .put("lineHeight", lineHeight.coerceIn(0.8, 2.5))
        .put("tracking", letterSpacing.coerceIn(-0.02, 0.08))
        .put("maxWidth", 0.86)
        .put("strokeColor", strokeColor)
        .put("strokeWidth", strokeWidth.coerceIn(0.0, 0.04))
        .put("shadow", shadow)
        .put("background", if (plateEnabled) plateColor else "")
        .put("backgroundPaddingX", if (plateEnabled) preset.platePadX.coerceAtLeast(0.032) else 0.0)
        .put("backgroundPaddingY", if (plateEnabled) preset.platePadY.coerceAtLeast(0.018) else 0.0)
        .put("backgroundRadius", if (plateEnabled) preset.plateRadius.coerceAtLeast(0.012) else 0.0)
        .apply {
            if (plateEnabled && (preset == TransparentTextPreset.ART_FRAME || preset == TransparentTextPreset.FROSTED_CARD)) {
                val edgeHex = if (preset == TransparentTextPreset.ART_FRAME) "#FAF7F0CC" else "#FFFFFF38"
                val edgeWidth = if (preset == TransparentTextPreset.ART_FRAME) 0.025 else 0.018
                put("finish", JSONObject().put("plate", JSONObject().put("edge", edgeHex).put("edgeWidth", edgeWidth)))
            }
        }
}

/**
 * Chinese/English line-breaking engine preventing forbidden line-start punctuation
 * (禁则处理) and supporting punctuation-aware splitting, fixed width, and manual modes.
 */
object TextLayoutFormatter {
    private val FORBIDDEN_LINE_START: Set<Char> = setOf(
        '，', '。', '！', '？', '；', '：', '、', '）', '】', '》', '」', '』', '”', '’', '…', '—', '·',
        ',', '.', '!', '?', ';', ':', ')', ']', '}',
    )
    private val SPLIT_PUNCTUATION: Set<Char> = setOf('，', '。', '！', '？', '；', ',', '.', '!', '?', ';')

    fun format(
        raw: String, mode: TextWrapMode, fixedChars: Int = 12,
        fitsLine: ((String, Int, Int) -> Boolean)? = null,
    ): String {
        val text = raw.replace("\r\n", "\n").replace('\r', '\n').trim()
        if (text.isEmpty() || mode == TextWrapMode.MANUAL) return text
        return when (mode) {
            TextWrapMode.MANUAL -> text
            TextWrapMode.PUNCTUATION -> formatByPunctuation(text, maxChars = fixedChars.coerceIn(8, 20))
            TextWrapMode.FIXED -> wrapPreventLineStartPunctuation(text, maxUnits = fixedChars.coerceIn(6, 24) * 2)
            TextWrapMode.AUTO -> wrapPreventLineStartPunctuation(text, maxUnits = 24, fitsLine)
        }
    }

    private fun formatByPunctuation(text: String, maxChars: Int): String {
        val lines = ArrayList<String>()
        for (para in text.split('\n')) {
            val trimmed = para.trim()
            if (trimmed.isEmpty()) {
                lines.add("")
                continue
            }
            val firstLine = lines.size
            val current = StringBuilder()
            for ((index, ch) in trimmed.withIndex()) {
                current.append(ch)
                if (ch in SPLIT_PUNCTUATION && current.length >= 4 &&
                    trimmed.getOrNull(index + 1) !in FORBIDDEN_LINE_START) {
                    lines.add(current.toString().trim())
                    current.setLength(0)
                }
            }
            if (current.isNotEmpty()) {
                val tail = current.toString().trim()
                if (tail.length <= 3 && lines.size > firstLine) {
                    lines[lines.lastIndex] = lines.last() + tail
                } else {
                    lines.add(tail)
                }
            }
        }
        return lines.joinToString("\n") { wrapPreventLineStartPunctuation(it, maxUnits = maxChars * 2) }
    }

    /** Wraps lines while guaranteeing no forbidden punctuation character lands at column 0 of a new line. */
    fun wrapPreventLineStartPunctuation(
        text: String, maxUnits: Int, fitsLine: ((String, Int, Int) -> Boolean)? = null,
    ): String {
        val out = ArrayList<String>()
        for (para in text.split('\n')) {
            if (para.isEmpty()) {
                out.add("")
                continue
            }
            val line = StringBuilder()
            var units = 0
            // A character can span multiple UTF-16 code units (e.g. 🌈 or an accented letter).
            val boundaries = java.text.BreakIterator.getCharacterInstance(Locale.CHINESE)
            boundaries.setText(para)
            var start = boundaries.first()
            while (true) {
                val end = boundaries.next()
                if (end == java.text.BreakIterator.DONE) break
                val ch = para[start]
                val width = if (ch.code > 127) 2 else 1
                // Let an entire punctuation run stay on this line. Break before the next word.
                if (line.isNotEmpty() && ch !in FORBIDDEN_LINE_START &&
                    (units + width > maxUnits || fitsLine?.invoke(para, start - line.length, end) == false)
                ) {
                    out.add(line.toString())
                    line.setLength(0)
                    units = 0
                }
                line.append(para, start, end)
                units += width
                start = end
            }
            if (line.isNotEmpty()) out.add(line.toString())
        }
        return out.joinToString("\n")
    }

    /** Applies center magnetic snap (threshold = 0.035 normalized canvas share). */
    fun applyMagneticSnap(x: Double, y: Double, threshold: Double = 0.035): Triple<Double, Double, Pair<Boolean, Boolean>> {
        val snapX = abs(x) <= threshold
        val snapY = abs(y) <= threshold
        val fx = (if (snapX) 0.0 else x).coerceIn(-0.42, 0.42)
        val fy = (if (snapY) 0.0 else y).coerceIn(-0.42, 0.42)
        return Triple(fx, fy, snapX to snapY)
    }
}

sealed interface CopyImportResult {
    data class TextPack(val name: String, val lines: List<String>, val charset: String) : CopyImportResult
    data class ImageMedia(val kind: String) : CopyImportResult
    data class BinaryRejected(val reason: String) : CopyImportResult
}

/**
 * Strict binary/image magic-byte sniffer & UTF-8 / GB18030(GBK) batch copy parser for files like 人设.txt.
 * Never decodes PNG or binary blobs into garbled text.
 */
object CopyFileParser {
    fun read(fileName: String, input: InputStream, single: Boolean = false): CopyImportResult {
        val out = ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        while (true) {
            val n = input.read(chunk)
            if (n < 0) break
            if (out.size() + n > 8 * 1024 * 1024) return CopyImportResult.BinaryRejected("文案文件超过 8 MiB")
            val wasShort = out.size() < 12
            out.write(chunk, 0, n)
            if (wasShort && out.size() >= 12) {
                val header = out.toByteArray()
                detectImage(header)?.let { return CopyImportResult.ImageMedia(it) }
                detectBinary(header)?.let { return CopyImportResult.BinaryRejected(it) }
            }
        }
        return parseBytes(fileName, out.toByteArray(), single)
    }
    private val NUMBERED_PREFIX = Regex("^\\s*(?:\\d{1,3}[.、)）]|[(（]\\d{1,3}[)）])\\s*")

    fun parseBytes(fileName: String, bytes: ByteArray, single: Boolean = false): CopyImportResult {
        if (bytes.isEmpty()) return CopyImportResult.BinaryRejected("文件为空")
        detectImage(bytes)?.let { return CopyImportResult.ImageMedia(it) }
        detectBinary(bytes)?.let { return CopyImportResult.BinaryRejected(it) }

        val (decoded, charsetName) = decodeText(bytes)
            ?: return CopyImportResult.BinaryRejected("无法按 UTF-8 或 GBK 解码该文件")
        val lines = if (single) {
            listOf(decoded.replace("\r\n", "\n").replace('\r', '\n').trim()).filter { it.isNotEmpty() }
        } else splitCopyLines(decoded)
        if (lines.isEmpty()) return CopyImportResult.BinaryRejected("未在文本中读取到有效文案")
        return CopyImportResult.TextPack(fileName.ifBlank { "文案.txt" }, lines, charsetName)
    }

    fun detectImage(bytes: ByteArray): String? {
        if (bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() && bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()) {
            return "png"
        }
        if (bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()) {
            return "jpeg"
        }
        if (bytes.size >= 6) {
            val head6 = String(bytes, 0, 6, StandardCharsets.ISO_8859_1)
            if (head6 == "GIF87a" || head6 == "GIF89a") return "gif"
        }
        if (bytes.size >= 12) {
            val riff = String(bytes, 0, 4, StandardCharsets.ISO_8859_1)
            val webp = String(bytes, 8, 4, StandardCharsets.ISO_8859_1)
            if (riff == "RIFF" && webp == "WEBP") return "webp"
        }
        return null
    }

    fun detectBinary(bytes: ByteArray): String? {
        if (bytes.size >= 4) {
            if (bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()) return "不支持将压缩包当作文本解析"
            if (bytes[0] == '%'.code.toByte() && bytes[1] == 'P'.code.toByte() && bytes[2] == 'D'.code.toByte() && bytes[3] == 'F'.code.toByte()) {
                return "不支持将 PDF 二进制文件当作文本解析"
            }
        }
        if (bytes.size >= 8 && String(bytes, 4, 4, StandardCharsets.ISO_8859_1) == "ftyp") {
            return "不支持将视频文件当作文本解析"
        }
        val sampleLen = minOf(bytes.size, 8192)
        var nuls = 0
        for (i in 0 until sampleLen) {
            if (bytes[i].toInt() == 0) nuls++
        }
        if (nuls > 0) return "检测到二进制控制字节，已拒绝按文本解析"
        return null
    }

    private fun decodeText(bytes: ByteArray): Pair<String, String>? {
        // 1. UTF-8 BOM
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return runCatching {
                StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes, 3, bytes.size - 3)).toString() to "UTF-8"
            }.getOrNull()
        }
        // 2. Strict UTF-8 (rejects invalid byte sequences so GBK files cleanly fall through)
        runCatching {
            val decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        }.getOrNull()?.let { return it to "UTF-8" }

        // 3. GB18030 / GBK fallback for common Windows Chinese text files
        for (name in listOf("GB18030", "GBK")) {
            val decoded = runCatching {
                val cs = Charset.forName(name)
                val decoder = cs.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                decoder.decode(ByteBuffer.wrap(bytes)).toString()
            }.getOrNull()
            if (decoded != null) return decoded to name
        }
        return null
    }

    fun splitCopyLines(raw: String): List<String> {
        val normalized = raw.replace("\r\n", "\n").replace('\r', '\n').trim()
        if (normalized.isEmpty()) return emptyList()
        val rawLines = normalized.split('\n')
        val numberedCount = rawLines.count { NUMBERED_PREFIX.containsMatchIn(it) }
        if (numberedCount >= 2) {
            val items = ArrayList<String>()
            val current = StringBuilder()
            for (line in rawLines) {
                if (NUMBERED_PREFIX.containsMatchIn(line)) {
                    if (current.isNotEmpty()) {
                        items.add(current.toString().trim())
                        current.setLength(0)
                    }
                    current.append(line.replaceFirst(NUMBERED_PREFIX, "").trim())
                } else if (line.isNotBlank()) {
                    if (current.isNotEmpty()) current.append('\n')
                    current.append(line.trim())
                }
            }
            if (current.isNotEmpty()) items.add(current.toString().trim())
            return items.filter { it.isNotBlank() }
        }
        if (normalized.contains("\n\n")) {
            val blocks = normalized.split(Regex("\\n{2,}")).map { it.trim() }.filter { it.isNotEmpty() }
            if (blocks.size >= 2) return blocks
        }
        return rawLines.map { it.trim() }.filter { it.isNotEmpty() }
    }
}

data class CopyPack(
    val id: String,
    val name: String,
    val lines: List<String>,
    val createdAt: Long,
    val pinned: Boolean = false,
    val favorite: Boolean = false,
    val sortOrder: Int = 0,
)

/** Pure deterministic ordering for Copy Packs: pinned items stay on top, manual sortOrder within each group. */
object CopySortLogic {
    fun normalize(list: List<CopyPack>): List<CopyPack> {
        val pinned = list.filter { it.pinned }.sortedWith(compareBy<CopyPack> { it.sortOrder }.thenByDescending { it.createdAt })
        val normal = list.filter { !it.pinned }.sortedWith(compareBy<CopyPack> { it.sortOrder }.thenByDescending { it.createdAt })
        return pinned.mapIndexed { i, p -> p.copy(sortOrder = i) } +
            normal.mapIndexed { i, p -> p.copy(sortOrder = i) }
    }

    fun togglePin(list: List<CopyPack>, id: String): List<CopyPack> {
        val target = list.firstOrNull { it.id == id } ?: return normalize(list)
        val nextPinned = !target.pinned
        return normalize(list.map { if (it.id == id) it.copy(pinned = nextPinned, sortOrder = -1) else it })
    }

    fun move(list: List<CopyPack>, id: String, delta: Int): List<CopyPack> {
        if (delta == 0) return normalize(list)
        val normalized = normalize(list)
        val target = normalized.firstOrNull { it.id == id } ?: return normalized
        val group = normalized.filter { it.pinned == target.pinned }.toMutableList()
        val idx = group.indexOfFirst { it.id == id }
        val dst = (idx + delta).coerceIn(0, group.lastIndex)
        if (idx < 0 || idx == dst) return normalized
        val moved = group.removeAt(idx)
        group.add(dst, moved)
        val other = normalized.filter { it.pinned != target.pinned }
        val reindexed = group.mapIndexed { i, p -> p.copy(sortOrder = i) }
        return normalize(if (target.pinned) reindexed + other else other + reindexed)
    }
}

/** Reusable Quick Cut parameter setup (ratio + transparent text style + X/Y + BGM + beat-sync), distinct from Templates. */
data class QuickCutProfile(
    val id: String,
    val name: String,
    val aspectLabel: String,
    val canvasWidth: Int,
    val canvasHeight: Int,
    val presetId: String,
    val fontSize: Double,
    val lineHeight: Double,
    val letterSpacing: Double,
    val align: String,
    val strokeWidth: Double,
    val shadow: Boolean,
    val plateEnabled: Boolean,
    val wrapMode: TextWrapMode,
    val offsetX: Double,
    val offsetY: Double,
    val bgmPath: String?,
    val beatSync: Boolean,
    val pinned: Boolean = false,
    val createdAt: Long = 0L,
) {
    fun toStyleConfig(): QuickCutStyleConfig {
        val preset = TransparentTextPreset.entries.firstOrNull { it.id == presetId } ?: TransparentTextPreset.WHITE_STROKE
        return QuickCutStyleConfig().withPreset(preset).copy(
            fontSize = fontSize.coerceIn(0.025, 0.22),
            lineHeight = lineHeight.coerceIn(0.8, 2.5),
            letterSpacing = letterSpacing.coerceIn(-0.02, 0.08),
            align = align.ifBlank { "center" },
            strokeWidth = strokeWidth.coerceIn(0.0, 0.04),
            shadow = shadow,
            plateEnabled = plateEnabled,
            wrapMode = wrapMode,
            offsetX = offsetX.coerceIn(-0.42, 0.42),
            offsetY = offsetY.coerceIn(-0.42, 0.42),
        )
    }
}

/** Persistent copy library (imported 人设.txt packs with pin/fav/sort, favorite presets, and Quick Cut saved setups). */
class CopyLibraryStore(context: Context) {
    private val prefs: SharedPreferences = context.concat.requireWorkbench().getValue("bkcut-copy-library")
    private val _packs = MutableStateFlow<List<CopyPack>>(emptyList())
    val packs: StateFlow<List<CopyPack>> = _packs

    private val _favoritePresets = MutableStateFlow<Set<String>>(emptySet())
    val favoritePresets: StateFlow<Set<String>> = _favoritePresets

    private val _profiles = MutableStateFlow<List<QuickCutProfile>>(emptyList())
    val profiles: StateFlow<List<QuickCutProfile>> = _profiles

    init {
        reload()
    }

    fun reload() {
        val arr = runCatching { JSONArray(prefs.getString("packs", "[]") ?: "[]") }.getOrDefault(JSONArray())
        val list = ArrayList<CopyPack>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val linesArr = obj.optJSONArray("lines") ?: continue
            val lines = List(linesArr.length()) { idx -> linesArr.optString(idx) }.filter { it.isNotBlank() }
            if (lines.isNotEmpty()) {
                list.add(
                    CopyPack(
                        id = obj.optString("id"),
                        name = obj.optString("name"),
                        lines = lines,
                        createdAt = obj.optLong("createdAt"),
                        pinned = obj.optBoolean("pinned", false),
                        favorite = obj.optBoolean("favorite", false),
                        sortOrder = obj.optInt("sortOrder", i),
                    ),
                )
            }
        }
        _packs.value = CopySortLogic.normalize(list)
        _favoritePresets.value = prefs.getStringSet("fav_presets", emptySet()).orEmpty()

        val profArr = runCatching { JSONArray(prefs.getString("qc_profiles", "[]") ?: "[]") }.getOrDefault(JSONArray())
        val profList = ArrayList<QuickCutProfile>()
        for (i in 0 until profArr.length()) {
            val o = profArr.optJSONObject(i) ?: continue
            val name = o.optString("name")
            if (name.isBlank()) continue
            val wrap = runCatching { TextWrapMode.valueOf(o.optString("wrapMode", "AUTO")) }.getOrDefault(TextWrapMode.AUTO)
            profList.add(
                QuickCutProfile(
                    id = o.optString("id").ifBlank { UUID.randomUUID().toString().take(8) },
                    name = name,
                    aspectLabel = o.optString("aspectLabel", "9:16"),
                    canvasWidth = o.optInt("canvasWidth", 1080).coerceIn(360, 3840),
                    canvasHeight = o.optInt("canvasHeight", 1920).coerceIn(360, 3840),
                    presetId = o.optString("presetId", TransparentTextPreset.WHITE_STROKE.id),
                    fontSize = o.optDouble("fontSize", 0.068),
                    lineHeight = o.optDouble("lineHeight", 1.28),
                    letterSpacing = o.optDouble("letterSpacing", 0.0),
                    align = o.optString("align", "center"),
                    strokeWidth = o.optDouble("strokeWidth", 0.011),
                    shadow = o.optBoolean("shadow", true),
                    plateEnabled = o.optBoolean("plateEnabled", false),
                    wrapMode = wrap,
                    offsetX = o.optDouble("offsetX", 0.0),
                    offsetY = o.optDouble("offsetY", 0.24),
                    bgmPath = o.optString("bgmPath").takeIf { it.isNotBlank() },
                    beatSync = o.optBoolean("beatSync", true),
                    pinned = o.optBoolean("pinned", false),
                    createdAt = o.optLong("createdAt", 0L),
                ),
            )
        }
        _profiles.value = profList.sortedWith(compareByDescending<QuickCutProfile> { it.pinned }.thenByDescending { it.createdAt })
    }

    fun savePack(name: String, lines: List<String>): CopyPack {
        val existing = _packs.value.firstOrNull { it.name == name }
        val pack = CopyPack(
            id = existing?.id ?: UUID.randomUUID().toString().take(8),
            name = name,
            lines = lines,
            createdAt = System.currentTimeMillis(),
            pinned = existing?.pinned ?: false,
            favorite = existing?.favorite ?: false,
            sortOrder = existing?.sortOrder ?: -1,
        )
        val updated = CopySortLogic.normalize(listOf(pack) + _packs.value.filterNot { it.name == name })
        persistPacks(updated.take(40))
        return updated.firstOrNull { it.id == pack.id } ?: pack
    }

    fun togglePinPack(id: String) {
        persistPacks(CopySortLogic.togglePin(_packs.value, id))
    }

    fun toggleFavoritePack(id: String) {
        persistPacks(CopySortLogic.normalize(_packs.value.map { if (it.id == id) it.copy(favorite = !it.favorite) else it }))
    }

    fun movePackUp(id: String) {
        persistPacks(CopySortLogic.move(_packs.value, id, -1))
    }

    fun movePackDown(id: String) {
        persistPacks(CopySortLogic.move(_packs.value, id, +1))
    }

    fun deletePack(id: String) {
        persistPacks(CopySortLogic.normalize(_packs.value.filterNot { it.id == id }))
    }

    fun saveProfile(
        name: String,
        aspectLabel: String,
        canvasWidth: Int,
        canvasHeight: Int,
        style: QuickCutStyleConfig,
        bgmPath: String?,
        beatSync: Boolean,
    ): QuickCutProfile {
        val cleanName = name.trim().ifBlank { "$aspectLabel · ${style.preset.id}" }
        val existing = _profiles.value.firstOrNull { it.name == cleanName }
        val prof = QuickCutProfile(
            id = existing?.id ?: UUID.randomUUID().toString().take(8),
            name = cleanName,
            aspectLabel = aspectLabel,
            canvasWidth = canvasWidth,
            canvasHeight = canvasHeight,
            presetId = style.preset.id,
            fontSize = style.fontSize,
            lineHeight = style.lineHeight,
            letterSpacing = style.letterSpacing,
            align = style.align,
            strokeWidth = style.strokeWidth,
            shadow = style.shadow,
            plateEnabled = style.plateEnabled,
            wrapMode = style.wrapMode,
            offsetX = style.offsetX,
            offsetY = style.offsetY,
            bgmPath = bgmPath,
            beatSync = beatSync,
            pinned = existing?.pinned ?: false,
            createdAt = System.currentTimeMillis(),
        )
        val next = (listOf(prof) + _profiles.value.filterNot { it.name == cleanName })
            .sortedWith(compareByDescending<QuickCutProfile> { it.pinned }.thenByDescending { it.createdAt })
            .take(20)
        persistProfiles(next)
        return prof
    }

    fun togglePinProfile(id: String) {
        val next = _profiles.value.map { if (it.id == id) it.copy(pinned = !it.pinned) else it }
            .sortedWith(compareByDescending<QuickCutProfile> { it.pinned }.thenByDescending { it.createdAt })
        persistProfiles(next)
    }

    fun deleteProfile(id: String) {
        persistProfiles(_profiles.value.filterNot { it.id == id })
    }

    fun toggleFavoritePreset(presetId: String) {
        val next = _favoritePresets.value.toMutableSet()
        if (!next.add(presetId)) next.remove(presetId)
        prefs.edit().putStringSet("fav_presets", next).apply()
        _favoritePresets.value = next
    }

    fun loadLastSession(): QuickCutSessionPrefs = QuickCutSessionPrefs(
        presetId = prefs.getString("last_preset", TransparentTextPreset.WHITE_STROKE.id)
            ?: TransparentTextPreset.WHITE_STROKE.id,
        aspectLabel = prefs.getString("last_aspect", QuickCutAspect.Portrait916.label)
            ?: QuickCutAspect.Portrait916.label,
        canvasWidth = prefs.getInt("last_width", QuickCutAspect.Portrait916.width).coerceIn(240, 4096),
        canvasHeight = prefs.getInt("last_height", QuickCutAspect.Portrait916.height).coerceIn(240, 4096),
        beatSync = prefs.getBoolean("last_beat_sync", true),
        bgmPath = prefs.getString("last_bgm_path", null)?.takeIf { it.isNotBlank() },
    )

    internal fun forgetLastBgm(path: String) {
        if (prefs.getString("last_bgm_path", null) == path) prefs.edit().remove("last_bgm_path").apply()
    }

    fun saveLastSession(session: QuickCutSessionPrefs) {
        prefs.edit()
            .putString("last_preset", session.presetId)
            .putString("last_aspect", session.aspectLabel)
            .putInt("last_width", session.canvasWidth)
            .putInt("last_height", session.canvasHeight)
            .putBoolean("last_beat_sync", session.beatSync)
            .putString("last_bgm_path", session.bgmPath.orEmpty())
            .apply()
    }

    private fun persistPacks(list: List<CopyPack>) {
        val arr = JSONArray()
        for (p in list) {
            arr.put(
                JSONObject()
                    .put("id", p.id)
                    .put("name", p.name)
                    .put("createdAt", p.createdAt)
                    .put("pinned", p.pinned)
                    .put("favorite", p.favorite)
                    .put("sortOrder", p.sortOrder)
                    .put("lines", JSONArray(p.lines)),
            )
        }
        prefs.edit().putString("packs", arr.toString()).apply()
        _packs.value = list
    }

    private fun persistProfiles(list: List<QuickCutProfile>) {
        val arr = JSONArray()
        for (p in list) {
            arr.put(
                JSONObject()
                    .put("id", p.id)
                    .put("name", p.name)
                    .put("aspectLabel", p.aspectLabel)
                    .put("canvasWidth", p.canvasWidth)
                    .put("canvasHeight", p.canvasHeight)
                    .put("presetId", p.presetId)
                    .put("fontSize", p.fontSize)
                    .put("lineHeight", p.lineHeight)
                    .put("letterSpacing", p.letterSpacing)
                    .put("align", p.align)
                    .put("strokeWidth", p.strokeWidth)
                    .put("shadow", p.shadow)
                    .put("plateEnabled", p.plateEnabled)
                    .put("wrapMode", p.wrapMode.name)
                    .put("offsetX", p.offsetX)
                    .put("offsetY", p.offsetY)
                    .put("bgmPath", p.bgmPath.orEmpty())
                    .put("beatSync", p.beatSync)
                    .put("pinned", p.pinned)
                    .put("createdAt", p.createdAt),
            )
        }
        prefs.edit().putString("qc_profiles", arr.toString()).apply()
        _profiles.value = list
    }
}

data class QuickCutSessionPrefs(
    val presetId: String = TransparentTextPreset.WHITE_STROKE.id,
    val aspectLabel: String = QuickCutAspect.Portrait916.label,
    val canvasWidth: Int = QuickCutAspect.Portrait916.width,
    val canvasHeight: Int = QuickCutAspect.Portrait916.height,
    val beatSync: Boolean = true,
    val bgmPath: String? = null,
)

data class BgmTrack(
    val id: String,
    val name: String,
    val path: String,
    val durationMs: Long = 0L,
    val sourceLabel: String = "本地导入",
    val pinned: Boolean = false,
    val favorite: Boolean = false,
    val sortOrder: Int = 0,
    val createdAt: Long = 0L,
    /** Default playback gain (0.05..1.0); 0.25 suits voiceover background without drowning speech. */
    val defaultVolume: Double = 0.25,
    /** Default fade-out duration in seconds (0.0 disables fade). */
    val fadeOutSec: Double = 1.5,
) {
    val durationLabel: String
        get() {
            if (durationMs <= 0L) return "--:--"
            val sec = durationMs / 1000L
            return String.format(Locale.ROOT, "%d:%02d", sec / 60L, sec % 60L)
        }

    val volumePercentLabel: String
        get() = "${(defaultVolume.coerceIn(0.05, 1.0) * 100).toInt()}%"
}

/** Pure, deterministic ordering engine for BGM Library: pinned items on top, then manual sortOrder. */
object BgmSortLogic {
    fun normalize(list: List<BgmTrack>): List<BgmTrack> {
        val pinned = list.filter { it.pinned }.sortedWith(compareBy<BgmTrack> { it.sortOrder }.thenByDescending { it.createdAt })
        val normal = list.filter { !it.pinned }.sortedWith(compareBy<BgmTrack> { it.sortOrder }.thenByDescending { it.createdAt })
        return pinned.mapIndexed { i, t -> t.copy(sortOrder = i) } +
            normal.mapIndexed { i, t -> t.copy(sortOrder = i) }
    }

    fun togglePin(list: List<BgmTrack>, id: String): List<BgmTrack> {
        val target = list.firstOrNull { it.id == id } ?: return normalize(list)
        val nextPinned = !target.pinned
        val updated = list.map { t ->
            if (t.id == id) t.copy(pinned = nextPinned, sortOrder = -1) else t
        }
        return normalize(updated)
    }

    fun move(list: List<BgmTrack>, id: String, delta: Int): List<BgmTrack> {
        if (delta == 0) return normalize(list)
        val normalized = normalize(list)
        val target = normalized.firstOrNull { it.id == id } ?: return normalized
        val group = normalized.filter { it.pinned == target.pinned }.toMutableList()
        val idx = group.indexOfFirst { it.id == id }
        val dst = (idx + delta).coerceIn(0, group.lastIndex)
        if (idx < 0 || idx == dst) return normalized
        val moved = group.removeAt(idx)
        group.add(dst, moved)
        val other = normalized.filter { it.pinned != target.pinned }
        val reindexedGroup = group.mapIndexed { i, t -> t.copy(sortOrder = i) }
        return normalize(if (target.pinned) reindexedGroup + other else other + reindexedGroup)
    }
}

/** Persistent Reusable BGM Library supporting import, favorite, pin-to-top, and manual ordering. */
class BgmLibraryStore(private val context: Context) {
    private val prefs: SharedPreferences = context.concat.requireWorkbench().getValue("bkcut-bgm-library")
    val bgmDir: File
        get() = File(context.filesDir, "bkcut-bgm").apply { mkdirs() }

    private val _tracks = MutableStateFlow<List<BgmTrack>>(emptyList())
    val tracks: StateFlow<List<BgmTrack>> = _tracks

    init {
        reload()
    }

    fun reload() {
        val arr = runCatching { JSONArray(prefs.getString("tracks", "[]") ?: "[]") }.getOrDefault(JSONArray())
        val list = ArrayList<BgmTrack>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val path = o.optString("path")
            // An offline file is still a library entry. Only an explicit
            // removal may drop it when another track is edited.
            if (path.isBlank()) continue
            list.add(
                BgmTrack(
                    id = o.optString("id").ifBlank { UUID.randomUUID().toString().take(8) },
                    name = o.optString("name").ifBlank { File(path).nameWithoutExtension },
                    path = path,
                    durationMs = o.optLong("durationMs", 0L),
                    sourceLabel = o.optString("sourceLabel").ifBlank { "本地导入" },
                    pinned = o.optBoolean("pinned", false),
                    favorite = o.optBoolean("favorite", false),
                    sortOrder = o.optInt("sortOrder", i),
                    createdAt = o.optLong("createdAt", 0L),
                    defaultVolume = o.optDouble("defaultVolume", 0.25).coerceIn(0.05, 1.0),
                    fadeOutSec = o.optDouble("fadeOutSec", 1.5).coerceIn(0.0, 5.0),
                ),
            )
        }
        _tracks.value = BgmSortLogic.normalize(list)
    }

    fun importFile(source: File, displayName: String, sourceLabel: String = "本地导入"): BgmTrack? {
        if (!source.isFile || source.length() <= 0L) return null
        // Deduplicate by exact path
        _tracks.value.firstOrNull { it.path == source.absolutePath }?.let { return it }

        val durationMs = probeDuration(source)
        if (durationMs <= 0) return null
        val target = if (source.absolutePath.startsWith(bgmDir.absolutePath) ||
            source.absolutePath.startsWith(context.getExternalFilesDir(null)?.absolutePath ?: "\u0000")
        ) {
            source
        } else {
            val ext = source.extension.ifBlank { "m4a" }.take(8)
            val safe = displayName.substringBeforeLast('.').replace(Regex("[^\\p{L}\\p{N}_-]"), "_").take(40).ifBlank { "bgm" }
            // Timestamp-only names can collide when several files are imported together.
            val dest = runCatching { File.createTempFile("bgm-", "-$safe.$ext", bgmDir) }.getOrNull() ?: return null
            try {
                source.inputStream().use { input -> dest.outputStream().use { input.copyTo(it) } }
            } catch (_: Exception) {
                dest.delete()
                return null
            }
            if (source.parentFile?.name == "media" && source.name.startsWith("qc-")) {
                runCatching { source.delete() }
            }
            dest
        }
        val cleanName = displayName.substringBeforeLast('.').ifBlank { target.nameWithoutExtension }
        val track = BgmTrack(
            id = UUID.randomUUID().toString().take(8),
            name = cleanName,
            path = target.absolutePath,
            durationMs = durationMs,
            sourceLabel = sourceLabel,
            pinned = false,
            favorite = false,
            sortOrder = -1,
            createdAt = System.currentTimeMillis(),
        )
        val next = BgmSortLogic.normalize(listOf(track) + _tracks.value)
        persist(next)
        return next.firstOrNull { it.id == track.id } ?: track
    }

    /** Install a verified private-library snapshot without overwriting any existing track. */
    internal fun restoreCloudTrack(id: String, source: File, meta: JSONObject, previous: BgmTrack?): Boolean {
        require(id.matches(Regex("[0-9a-f]{64}")))
        val localId = "cloud-$id"
        require(previous == null || previous.id == localId)
        val duration = probeDuration(source)
        require(duration > 0) { "无法读取此音频" }
        val target = File.createTempFile("saved-", "." + source.extension, bgmDir)
        try {
            source.copyTo(target, overwrite = true)
            val track = BgmTrack(
                id = localId, name = meta.getString("name").take(240), path = target.absolutePath,
                durationMs = duration, sourceLabel = "云同步", createdAt = System.currentTimeMillis(),
                favorite = meta.getBoolean("favorite"), sortOrder = _tracks.value.size,
                defaultVolume = meta.getDouble("volume").coerceIn(0.05, 1.0),
                fadeOutSec = meta.getDouble("fade").coerceIn(0.0, 5.0),
            )
            val current = _tracks.value
            check(current.firstOrNull { it.id == localId } == previous) { "本地音频已变化，请重新核对" }
            val updated = if (previous == null) current + track else {
                val oldFile = File(previous.path)
                val restored = previous.copy(path = target.absolutePath, durationMs = duration)
                val entries = current.map { if (it.id == localId) restored else it }
                // A changed file may still be used in an existing project. Keep a local copy.
                if (oldFile.isFile && oldFile.length() > 0) entries + previous.copy(
                    id = UUID.randomUUID().toString(), name = previous.name + "（本地副本）", sourceLabel = "本地副本"
                ) else entries
            }
            persist(BgmSortLogic.normalize(updated))
            return true
        } catch (e: Exception) {
            target.delete()
            throw e
        }
    }

    fun toggleFavorite(id: String) {
        val next = _tracks.value.map { if (it.id == id) it.copy(favorite = !it.favorite) else it }
        persist(BgmSortLogic.normalize(next))
    }

    fun togglePin(id: String) {
        persist(BgmSortLogic.togglePin(_tracks.value, id))
    }

    fun moveUp(id: String) {
        persist(BgmSortLogic.move(_tracks.value, id, -1))
    }

    fun moveDown(id: String) {
        persist(BgmSortLogic.move(_tracks.value, id, +1))
    }

    fun cycleVolume(id: String) {
        val steps = listOf(0.20, 0.40, 0.70, 1.00)
        val next = _tracks.value.map { t ->
            if (t.id != id) t
            else {
                val nextVol = steps.firstOrNull { it > t.defaultVolume + 0.05 } ?: steps.first()
                t.copy(defaultVolume = nextVol)
            }
        }
        persist(BgmSortLogic.normalize(next))
    }

    fun toggleFadeOut(id: String) {
        val next = _tracks.value.map { t ->
            if (t.id != id) t
            else t.copy(fadeOutSec = if (t.fadeOutSec > 0.0) 0.0 else 1.5)
        }
        persist(BgmSortLogic.normalize(next))
    }

    fun deleteTrack(id: String) {
        val target = _tracks.value.firstOrNull { it.id == id } ?: return
        // Projects reference the file directly. Removing a library entry must not unlink it.
        persist(BgmSortLogic.normalize(_tracks.value.filterNot { it.id == id }))
        context.concat.copyLibrary.forgetLastBgm(target.path)
    }

    private fun probeDuration(file: File): Long {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(file.absolutePath)
            if (mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) != "yes") return 0L
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Exception) {
            0L
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun persist(list: List<BgmTrack>) {
        val arr = JSONArray()
        for (t in list) {
            arr.put(
                JSONObject()
                    .put("id", t.id)
                    .put("name", t.name)
                    .put("path", t.path)
                    .put("durationMs", t.durationMs)
                    .put("sourceLabel", t.sourceLabel)
                    .put("pinned", t.pinned)
                    .put("favorite", t.favorite)
                    .put("sortOrder", t.sortOrder)
                    .put("createdAt", t.createdAt)
                    .put("defaultVolume", t.defaultVolume)
                    .put("fadeOutSec", t.fadeOutSec),
            )
        }
        prefs.edit().putString("tracks", arr.toString()).apply()
        _tracks.value = list
    }
}

/** Builds 100% real, editable BK CUT native projects from Quick-Cut settings via ConcatApi. */
object QuickCutProjectBuilder {
    suspend fun buildSingleProject(
        api: ConcatApi,
        projectsDir: File,
        projectName: String,
        width: Int,
        height: Int,
        mediaPaths: List<String>,
        bgmPath: String?,
        beatSync: Boolean,
        copyLine: String,
        style: QuickCutStyleConfig,
        bgmVolume: Double = 0.25,
        bgmFadeOut: Double = 1.5,
    ): String = withContext(Dispatchers.IO) {
        if (mediaPaths.any { !File(it).isFile } || (!bgmPath.isNullOrBlank() && !File(bgmPath).isFile)) {
            error(api.locale.text("agent.mediaMissing"))
        }
        val name = "$projectName-${UUID.randomUUID().toString().take(8)}"
        val path = api.createProject(projectsDir.absolutePath, name, width, height, 30)
        try {
            var view = api.open(path)
            val importedMediaIds = ArrayList<String>()
            for (file in mediaPaths) {
                view = api.import(path, file)
                val id = view.createdId ?: view.media.firstOrNull { it.path == file }?.id
                if (id != null) importedMediaIds.add(id)
            }
            if (importedMediaIds.isNotEmpty()) {
                view = api.apply(path, Commands.addClipsInSequence(importedMediaIds, 0.0))
            }
            if (!bgmPath.isNullOrBlank()) {
                view = api.import(path, bgmPath)
                val bgmId = view.createdId ?: view.media.firstOrNull { it.path == bgmPath }?.id
                if (bgmId != null) {
                    if (beatSync) {
                        runCatching { api.apply(path, Commands.setMediaBeats(bgmId, "every")) }
                    }
                    val audioLane = api.apply(path, Commands.addTrack(bottom = true))
                    val trackId = audioLane.createdId ?: audioLane.tracks.firstOrNull()?.id
                    if (trackId != null) {
                        val bgmAdded = api.apply(path, Commands.addClip(bgmId, trackId, 0.0, ripple = false))
                        view = bgmAdded
                        bgmAdded.createdId?.let { bgmClipId ->
                            val patch = JSONObject().put("volume", bgmVolume.coerceIn(0.05, 1.0))
                            if (bgmFadeOut > 0.0) {
                                patch.put("fadeIn", 0.3).put("fadeOut", bgmFadeOut.coerceIn(0.0, 5.0))
                            }
                            view = api.apply(path, Commands.updateClip(bgmClipId, patch))
                        }
                    }
                }
            }
            val formatted = TextLayoutFormatter.format(copyLine, style.wrapMode, style.fixedCharsPerLine)
            if (formatted.isNotBlank()) {
                val clipDuration = view.duration.takeIf { it > 0.0 } ?: if (beatSync) 6.0 else 5.0
                val textStyleJson = style.toWireTextStyle(formatted)
                val added = api.apply(path, Commands.addTextClip(0.0, textStyleJson, duration = clipDuration))
                added.createdId?.let { clipId ->
                    api.apply(path, Commands.setClipTransform(clipId, 1.0, style.offsetX, style.offsetY, 0.0))
                }
            }
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                runCatching { api.close(path, save = false) }.onFailure { failure.addSuppressed(it) }
            }
            throw failure
        }
        withContext(NonCancellable) { api.close(path, save = true) }
        path
    }

    suspend fun buildBatchProjects(
        api: ConcatApi,
        projectsDir: File,
        baseName: String,
        width: Int,
        height: Int,
        mediaPaths: List<String>,
        bgmPath: String?,
        beatSync: Boolean,
        lines: List<String>,
        style: QuickCutStyleConfig,
        bgmVolume: Double = 0.25,
        bgmFadeOut: Double = 1.5,
    ): List<String> {
        val created = ArrayList<String>()
        val stamp = SimpleDateFormat("MMdd-HHmm", Locale.ROOT).format(Date())
        for ((index, line) in lines.withIndex()) {
            val sliceMedia = if (mediaPaths.isEmpty()) emptyList()
            else List(mediaPaths.size) { offset -> mediaPaths[(index + offset) % mediaPaths.size] }.distinct()
            val name = "$baseName-${index + 1}-$stamp"
            created.add(
                buildSingleProject(
                    api = api,
                    projectsDir = projectsDir,
                    projectName = name,
                    width = width,
                    height = height,
                    mediaPaths = sliceMedia.distinct(),
                    bgmPath = bgmPath,
                    beatSync = beatSync,
                    copyLine = line,
                    style = style,
                    bgmVolume = bgmVolume,
                    bgmFadeOut = bgmFadeOut,
                ),
            )
        }
        return created
    }
}
