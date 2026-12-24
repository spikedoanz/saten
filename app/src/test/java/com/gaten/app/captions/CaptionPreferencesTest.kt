package com.gaten.app.captions

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptionPreferencesTest {

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)

        override fun getString(key: String?, defValue: String?): String? =
            if (key != null && data.containsKey(key)) data[key] as? String else defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            if (key != null && data.containsKey(key)) data[key] as? MutableSet<String> else defValues

        override fun getInt(key: String?, defValue: Int): Int =
            if (key != null && data.containsKey(key)) (data[key] as? Int) ?: defValue else defValue

        override fun getLong(key: String?, defValue: Long): Long =
            if (key != null && data.containsKey(key)) (data[key] as? Long) ?: defValue else defValue

        override fun getFloat(key: String?, defValue: Float): Float =
            if (key != null && data.containsKey(key)) (data[key] as? Float) ?: defValue else defValue

        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            if (key != null && data.containsKey(key)) (data[key] as? Boolean) ?: defValue else defValue

        override fun contains(key: String?): Boolean = key != null && data.containsKey(key)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removed = HashSet<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                if (key != null) pending[key] = value
                return this
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor {
                if (key != null) pending[key] = values?.let { HashSet(it) }
                return this
            }

            override fun putInt(key: String?, value: Int): SharedPreferences.Editor {
                if (key != null) pending[key] = value
                return this
            }

            override fun putLong(key: String?, value: Long): SharedPreferences.Editor {
                if (key != null) pending[key] = value
                return this
            }

            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor {
                if (key != null) pending[key] = value
                return this
            }

            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor {
                if (key != null) pending[key] = value
                return this
            }

            override fun remove(key: String?): SharedPreferences.Editor {
                if (key != null) removed.add(key)
                return this
            }

            override fun clear(): SharedPreferences.Editor {
                clearAll = true
                return this
            }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) data.clear()
                for (k in removed) data.remove(k)
                data.putAll(pending)
            }
        }

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) {}

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) {}
    }

    private fun stubContext(prefs: SharedPreferences = InMemorySharedPreferences()): Context =
        object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        }

    @Test
    fun outlineRoundTripWithFallbacks() {
        assertEquals(CaptionOutline.NONE, CaptionOutline.fromId("none"))
        assertEquals(CaptionOutline.THIN, CaptionOutline.fromId("thin"))
        assertEquals(CaptionOutline.THICK, CaptionOutline.fromId("thick"))
        assertEquals(CaptionOutline.THIN, CaptionOutline.fromId(null))
        assertEquals(CaptionOutline.THIN, CaptionOutline.fromId("other"))
    }

    @Test
    fun legacySavedMicPreferenceReadsCleanlyAndClearsOnUpdate() {
        val prefs = InMemorySharedPreferences()
        prefs.edit()
            .putString("caption_audio_source", "mic")
            .putInt("caption_max_lines", 3)
            .apply()
        val context = stubContext(prefs)

        val read = CaptionPreferences.read(context)
        assertEquals(3, read.maxLines)
        assertEquals(CaptionStyleConfig(maxLines = 3), read)

        prefs.edit().putString("caption_audio_source", "microphone").apply()
        val readMicrophone = CaptionPreferences.read(context)
        assertEquals(CaptionStyleConfig(maxLines = 3), readMicrophone)

        CaptionPreferences.update(context) { it.copy(fontSizeSp = 22) }
        assertFalse(prefs.contains("caption_audio_source"))
        assertEquals(22, CaptionPreferences.read(context).fontSizeSp)
    }

    @Test
    fun readsDefaultStyleFromEmptyPreferences() {
        val context = stubContext()
        val config = CaptionPreferences.read(context)
        assertEquals(CaptionStyleConfig(), config)
        assertEquals(config, CaptionPreferences.styleFlow.value)
    }

    @Test
    fun updatePersistsAndClampsStyleValues() {
        val context = stubContext()
        val updated = CaptionPreferences.update(context) {
            it.copy(
                maxLines = 10,
                fontSizeSp = 60,
                textOpacity = 0.1f,
                boxOpacity = 2.5f,
                textOutline = CaptionOutline.THICK,
                textShadow = false,
                boxLocked = true,
                showLockPill = false,
                portraitLayout = CaptionBoxLayout(-0.5f, 1.5f, 0.1f, 900),
                landscapeLayout = CaptionBoxLayout(Float.NaN, Float.POSITIVE_INFINITY, 2.0f, -10)
            )
        }

        assertEquals(4, updated.maxLines)
        assertEquals(36, updated.fontSizeSp)
        assertEquals(0.5f, updated.textOpacity, 1e-6f)
        assertEquals(1.0f, updated.boxOpacity, 1e-6f)
        assertEquals(CaptionOutline.THICK, updated.textOutline)
        assertFalse(updated.textShadow)
        assertTrue(updated.boxLocked)
        assertFalse(updated.showLockPill)
        assertEquals(0f, updated.portraitLayout.xRatio, 1e-6f)
        assertEquals(1f, updated.portraitLayout.yRatio, 1e-6f)
        assertEquals(0.35f, updated.portraitLayout.widthRatio, 1e-6f)
        assertEquals(480, updated.portraitLayout.heightDp)

        val defaults = CaptionStyleConfig()
        assertEquals(defaults.landscapeLayout.xRatio, updated.landscapeLayout.xRatio, 1e-6f)
        assertEquals(defaults.landscapeLayout.yRatio, updated.landscapeLayout.yRatio, 1e-6f)
        assertEquals(1.0f, updated.landscapeLayout.widthRatio, 1e-6f)
        assertEquals(0, updated.landscapeLayout.heightDp)

        assertEquals(updated, CaptionPreferences.read(context))
        assertEquals(updated, CaptionPreferences.styleFlow.value)
    }

    @Test
    fun resetLayoutsRestoresDefaultLayoutsAndKeepsOtherSettings() {
        val context = stubContext()
        CaptionPreferences.update(context) {
            it.copy(
                maxLines = 3,
                fontSizeSp = 24,
                portraitLayout = CaptionBoxLayout(0.2f, 0.3f, 0.6f, 200),
                landscapeLayout = CaptionBoxLayout(0.3f, 0.4f, 0.5f, 180)
            )
        }
        val reset = CaptionPreferences.resetLayouts(context)
        val defaults = CaptionStyleConfig()
        assertEquals(3, reset.maxLines)
        assertEquals(24, reset.fontSizeSp)
        assertEquals(defaults.portraitLayout, reset.portraitLayout)
        assertEquals(defaults.landscapeLayout, reset.landscapeLayout)
    }
}
