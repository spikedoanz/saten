package com.gaten.app.captions

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class CaptionOutline(val id: String) {
    NONE("none"),
    THIN("thin"),
    THICK("thick");

    companion object {
        fun fromId(id: String?): CaptionOutline =
            entries.firstOrNull { it.id == id } ?: THIN
    }
}

data class CaptionBoxLayout(
    val xRatio: Float,
    val yRatio: Float,
    val widthRatio: Float,
    val heightDp: Int
)

data class CaptionStyleConfig(
    val maxLines: Int = 2,
    val fontSizeSp: Int = 18,
    val textColor: Int = 0xFFFFFFFF.toInt(),
    val textOpacity: Float = 1.0f,
    val boxColor: Int = 0xFF101114.toInt(),
    val boxOpacity: Float = 0.78f,
    val textOutline: CaptionOutline = CaptionOutline.THIN,
    val textShadow: Boolean = true,
    val boxLocked: Boolean = false,
    val showLockPill: Boolean = true,
    val portraitLayout: CaptionBoxLayout = CaptionBoxLayout(0.05f, 0.78f, 0.90f, 0),
    val landscapeLayout: CaptionBoxLayout = CaptionBoxLayout(0.175f, 0.80f, 0.65f, 0)
)

object CaptionPreferences {
    private const val PREFS_NAME = "gaten_settings"

    private const val KEY_LEGACY_AUDIO_SOURCE = "caption_audio_source"
    private const val KEY_MAX_LINES = "caption_max_lines"
    private const val KEY_FONT_SIZE = "caption_font_size_sp"
    private const val KEY_TEXT_COLOR = "caption_text_color"
    private const val KEY_TEXT_OPACITY = "caption_text_opacity"
    private const val KEY_BOX_COLOR = "caption_box_color"
    private const val KEY_BOX_OPACITY = "caption_box_opacity"
    private const val KEY_TEXT_OUTLINE = "caption_text_outline"
    private const val KEY_TEXT_SHADOW = "caption_text_shadow"
    private const val KEY_BOX_LOCKED = "caption_box_locked"
    private const val KEY_SHOW_LOCK_PILL = "caption_show_lock_pill"
    private const val PORTRAIT = "caption_portrait"
    private const val LANDSCAPE = "caption_landscape"

    private val defaults = CaptionStyleConfig()
    private val lock = Any()

    private val _styleFlow = MutableStateFlow(defaults)
    val styleFlow: StateFlow<CaptionStyleConfig> = _styleFlow.asStateFlow()

    fun read(context: Context): CaptionStyleConfig = synchronized(lock) {
        val config = load(prefs(context))
        _styleFlow.value = config
        config
    }

    fun update(
        context: Context,
        transform: (CaptionStyleConfig) -> CaptionStyleConfig
    ): CaptionStyleConfig = synchronized(lock) {
        val prefs = prefs(context)
        val next = clamp(transform(load(prefs)))
        save(prefs, next)
        _styleFlow.value = next
        next
    }

    fun resetLayouts(context: Context): CaptionStyleConfig = update(context) {
        it.copy(portraitLayout = defaults.portraitLayout, landscapeLayout = defaults.landscapeLayout)
    }

    private fun load(prefs: SharedPreferences): CaptionStyleConfig = clamp(
        CaptionStyleConfig(
            maxLines = prefs.getInt(KEY_MAX_LINES, defaults.maxLines),
            fontSizeSp = prefs.getInt(KEY_FONT_SIZE, defaults.fontSizeSp),
            textColor = prefs.getInt(KEY_TEXT_COLOR, defaults.textColor),
            textOpacity = prefs.getFloat(KEY_TEXT_OPACITY, defaults.textOpacity),
            boxColor = prefs.getInt(KEY_BOX_COLOR, defaults.boxColor),
            boxOpacity = prefs.getFloat(KEY_BOX_OPACITY, defaults.boxOpacity),
            textOutline = CaptionOutline.fromId(prefs.getString(KEY_TEXT_OUTLINE, null)),
            textShadow = prefs.getBoolean(KEY_TEXT_SHADOW, defaults.textShadow),
            boxLocked = prefs.getBoolean(KEY_BOX_LOCKED, defaults.boxLocked),
            showLockPill = prefs.getBoolean(KEY_SHOW_LOCK_PILL, defaults.showLockPill),
            portraitLayout = loadLayout(prefs, PORTRAIT, defaults.portraitLayout),
            landscapeLayout = loadLayout(prefs, LANDSCAPE, defaults.landscapeLayout)
        )
    )

    private fun loadLayout(
        prefs: SharedPreferences,
        prefix: String,
        fallback: CaptionBoxLayout
    ): CaptionBoxLayout = CaptionBoxLayout(
        xRatio = prefs.getFloat("${prefix}_x_ratio", fallback.xRatio),
        yRatio = prefs.getFloat("${prefix}_y_ratio", fallback.yRatio),
        widthRatio = prefs.getFloat("${prefix}_width_ratio", fallback.widthRatio),
        heightDp = prefs.getInt("${prefix}_height_dp", fallback.heightDp)
    )

    private fun save(prefs: SharedPreferences, config: CaptionStyleConfig) {
        val editor = prefs.edit()
            .remove(KEY_LEGACY_AUDIO_SOURCE)
            .putInt(KEY_MAX_LINES, config.maxLines)
            .putInt(KEY_FONT_SIZE, config.fontSizeSp)
            .putInt(KEY_TEXT_COLOR, config.textColor)
            .putFloat(KEY_TEXT_OPACITY, config.textOpacity)
            .putInt(KEY_BOX_COLOR, config.boxColor)
            .putFloat(KEY_BOX_OPACITY, config.boxOpacity)
            .putString(KEY_TEXT_OUTLINE, config.textOutline.id)
            .putBoolean(KEY_TEXT_SHADOW, config.textShadow)
            .putBoolean(KEY_BOX_LOCKED, config.boxLocked)
            .putBoolean(KEY_SHOW_LOCK_PILL, config.showLockPill)
        saveLayout(editor, PORTRAIT, config.portraitLayout)
        saveLayout(editor, LANDSCAPE, config.landscapeLayout)
        editor.apply()
    }

    private fun saveLayout(editor: SharedPreferences.Editor, prefix: String, layout: CaptionBoxLayout) {
        editor.putFloat("${prefix}_x_ratio", layout.xRatio)
            .putFloat("${prefix}_y_ratio", layout.yRatio)
            .putFloat("${prefix}_width_ratio", layout.widthRatio)
            .putInt("${prefix}_height_dp", layout.heightDp)
    }

    private fun clamp(config: CaptionStyleConfig): CaptionStyleConfig = config.copy(
        maxLines = config.maxLines.coerceIn(1, 4),
        fontSizeSp = config.fontSizeSp.coerceIn(12, 36),
        textOpacity = config.textOpacity.safe(defaults.textOpacity).coerceIn(0.5f, 1.0f),
        boxOpacity = config.boxOpacity.safe(defaults.boxOpacity).coerceIn(0.0f, 1.0f),
        portraitLayout = clampLayout(config.portraitLayout, defaults.portraitLayout),
        landscapeLayout = clampLayout(config.landscapeLayout, defaults.landscapeLayout)
    )

    private fun clampLayout(layout: CaptionBoxLayout, fallback: CaptionBoxLayout): CaptionBoxLayout =
        CaptionBoxLayout(
            xRatio = layout.xRatio.safe(fallback.xRatio).coerceIn(0f, 1f),
            yRatio = layout.yRatio.safe(fallback.yRatio).coerceIn(0f, 1f),
            widthRatio = layout.widthRatio.safe(fallback.widthRatio).coerceIn(0.35f, 1.0f),
            heightDp = layout.heightDp.coerceIn(0, 480)
        )

    private fun Float.safe(fallback: Float): Float = if (isNaN() || isInfinite()) fallback else this

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
