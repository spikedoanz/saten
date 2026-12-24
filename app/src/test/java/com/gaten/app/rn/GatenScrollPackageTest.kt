/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

@file:Suppress("DEPRECATION")

package com.gaten.app.rn

import android.content.Context
import android.content.ContextWrapper
import android.view.View
import com.facebook.react.ViewManagerOnDemandReactPackage
import com.facebook.react.bridge.Callback
import com.facebook.react.bridge.CatalystInstance
import com.facebook.react.bridge.JavaScriptContextHolder
import com.facebook.react.bridge.JavaScriptModule
import com.facebook.react.bridge.NativeModule
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.UIManager
import com.facebook.react.turbomodule.core.interfaces.CallInvokerHolder
import com.facebook.react.uimanager.SimpleViewManager
import com.facebook.react.uimanager.ThemedReactContext
import com.facebook.react.views.scroll.ReactHorizontalScrollViewManager
import com.facebook.react.views.scroll.ReactScrollViewManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies [GatenScrollPackage] registers as an on-demand view manager package for both vertical
 * (`RCTScrollView`) and horizontal (`AndroidHorizontalScrollView`) RN scroll views so
 * `BridgelessViewManagerResolver` resolves our managers ahead of `MainReactPackage`.
 */
class GatenScrollPackageTest {

    private class StubReactApplicationContext(base: Context) : ReactApplicationContext(base) {
        override fun <T : JavaScriptModule> getJSModule(jsInterface: Class<T>): T =
            throw UnsupportedOperationException()

        override fun <T : NativeModule> hasNativeModule(nativeModuleInterface: Class<T>): Boolean = false

        override fun getNativeModules(): MutableCollection<NativeModule> = mutableListOf()

        override fun <T : NativeModule> getNativeModule(nativeModuleInterface: Class<T>): T? = null

        override fun getNativeModule(moduleName: String): NativeModule? = null

        override fun getCatalystInstance(): CatalystInstance =
            throw UnsupportedOperationException()

        override fun hasActiveCatalystInstance(): Boolean = false

        override fun hasActiveReactInstance(): Boolean = false

        @Deprecated("Deprecated in Java")
        override fun hasCatalystInstance(): Boolean = false

        override fun hasReactInstance(): Boolean = false

        override fun destroy() = Unit

        @Deprecated("Deprecated in Java")
        override fun handleException(e: Exception) = Unit

        @Deprecated("Deprecated in Java")
        override fun isBridgeless(): Boolean = true

        @Deprecated("Deprecated in Java")
        override fun getJavaScriptContextHolder(): JavaScriptContextHolder? = null

        override fun getJSCallInvokerHolder(): CallInvokerHolder? = null

        override fun getFabricUIManager(): UIManager? = null

        override fun getSourceURL(): String? = null

        override fun registerSegment(segmentId: Int, path: String, callback: Callback) = Unit
    }

    private class NamedStubManager(private val managerName: String) : SimpleViewManager<View>() {
        override fun getName(): String = managerName
        override fun createViewInstance(reactContext: ThemedReactContext): View =
            throw UnsupportedOperationException()
    }

    private fun stubReactContext(): ReactApplicationContext {
        val appContext = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
        }
        return StubReactApplicationContext(appContext)
    }

    @Test
    fun `exposes on-demand names for both React Native scroll view managers`() {
        val pkg: Any = GatenScrollPackage()
        assertTrue(pkg is ViewManagerOnDemandReactPackage)

        val names = (pkg as ViewManagerOnDemandReactPackage)
            .getViewManagerNames(stubReactContext())
            .toSet()
        assertEquals(
            setOf(
                ReactScrollViewManager.REACT_CLASS,
                ReactHorizontalScrollViewManager.REACT_CLASS,
            ),
            names,
        )
    }

    @Test
    fun `routes RCTScrollView and AndroidHorizontalScrollView to vertical and horizontal managers`() {
        val vertical = NamedStubManager(ReactScrollViewManager.REACT_CLASS)
        val horizontal = NamedStubManager(ReactHorizontalScrollViewManager.REACT_CLASS)
        val pkg = GatenScrollPackage(
            createVerticalManager = { vertical },
            createHorizontalManager = { horizontal },
        )
        val context = stubReactContext()

        assertSame(vertical, pkg.createViewManager(context, ReactScrollViewManager.REACT_CLASS))
        assertSame(horizontal, pkg.createViewManager(context, ReactHorizontalScrollViewManager.REACT_CLASS))
        assertEquals(listOf(vertical, horizontal), pkg.createViewManagers(context))
        assertNull(pkg.createViewManager(context, "RCTView"))
    }
}
