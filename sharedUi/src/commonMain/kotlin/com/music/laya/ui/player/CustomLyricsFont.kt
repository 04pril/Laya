package com.music.laya.ui.player

import androidx.compose.runtime.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.isUnspecified
import androidx.compose.ui.unit.sp
import com.music.laya.data.settings.IosCustomization as P

/** Keeps all character offsets intact, including the word timing/sweep ranges. */
@Composable
internal fun customizedLyricText(text: String, baseSize: Float, followSizeSetting: Boolean = true): AnnotatedString {
    if (!P.installed) return AnnotatedString(text)
    val separate by P.separateFonts.collectAsState()
    val size by P.fontSize.collectAsState(); val weight by P.fontWeight.collectAsState()
    val ks by P.koreanSize.collectAsState(); val kw by P.koreanWeight.collectAsState()
    val ls by P.latinSize.collectAsState(); val lw by P.latinWeight.collectAsState()
    val customSizes by P.customFontSizeKeys.collectAsState()
    return remember(text, baseSize, followSizeSetting, separate, size, weight, ks, kw, ls, lw, customSizes) {
        val builder = AnnotatedString.Builder(text)
        fun korean(c: Char) = c in '\uAC00'..'\uD7AF' || c in '\u1100'..'\u11FF' || c in '\u3130'..'\u318F'
        var start = 0
        while (start < text.length) {
            val ko = korean(text[start]); var end = start + 1
            while (end < text.length && korean(text[end]) == ko) end++
            val s = if (!separate) size else if (ko) ks else ls
            val w = if (!separate) weight else if (ko) kw else lw
            val key = if (!separate) "font_size" else if (ko) "korean_size" else "latin_size"
            builder.addStyle(SpanStyle(fontSize = (baseSize * lyricFontScale(baseSize, s, key in customSizes, followSizeSetting)).sp, fontWeight = FontWeight(w)), start, end)
            start = end
        }
        builder.toAnnotatedString()
    }
}

@Composable
internal fun customizedLyricStyle(style: androidx.compose.ui.text.TextStyle, followSizeSetting: Boolean = true): androidx.compose.ui.text.TextStyle {
    if (!P.installed) return style
    val separate by P.separateFonts.collectAsState()
    val all by P.fontSize.collectAsState()
    val korean by P.koreanSize.collectAsState()
    val latin by P.latinSize.collectAsState()
    val customSizes by P.customFontSizeKeys.collectAsState()
    val base = style.fontSize.value
    val scale = if (separate) maxOf(
        lyricFontScale(base, korean, "korean_size" in customSizes, followSizeSetting),
        lyricFontScale(base, latin, "latin_size" in customSizes, followSizeSetting),
    ) else lyricFontScale(base, all, "font_size" in customSizes, followSizeSetting)
    return scaledLyricLineHeight(style, scale)
}

/** Unspecified means automatic layout, not a numeric sp value. Preserve relative em units too. */
internal fun scaledLyricLineHeight(style: androidx.compose.ui.text.TextStyle, scale: Float): androidx.compose.ui.text.TextStyle {
    if (style.lineHeight.isUnspecified || !scale.isFinite() || scale <= 0f) return style
    val height = style.lineHeight * scale
    if (!height.value.isFinite()) return style
    return style.copy(lineHeight = height)
}

/**
 * Device defaults enlarge full lyrics only; smaller rows keep their size unless customized.
 * The one-line strip never follows the setting: its line-synced and instrumental text has a fixed size.
 */
internal fun lyricFontScale(baseSize: Float, configuredSize: Int, customized: Boolean, followSizeSetting: Boolean = true): Float =
    if (!followSizeSetting || (baseSize < 24f && !customized)) 1f else configuredSize / 34f
