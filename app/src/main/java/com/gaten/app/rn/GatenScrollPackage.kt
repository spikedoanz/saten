/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.rn

import com.facebook.react.ReactPackage
import com.facebook.react.ViewManagerOnDemandReactPackage
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.uimanager.ViewManager
import com.facebook.react.views.scroll.ReactHorizontalScrollViewManager
import com.facebook.react.views.scroll.ReactScrollViewManager

/**
 * Overrides React Native's built-in `RCTScrollView` and `AndroidHorizontalScrollView` view
 * managers with [GatenScrollViewManager] and [GatenHorizontalScrollViewManager].
 *
 * Implements [ViewManagerOnDemandReactPackage] and must be registered before
 * [com.facebook.react.shell.MainReactPackage] (`PackageList(this).packages`), because Bridgeless
 * Fabric's `BridgelessViewManagerResolver` resolves lazy `ViewManagerOnDemandReactPackage` entries
 * in package order before falling back to eager view managers.
 */
class GatenScrollPackage(
    private val createVerticalManager: () -> ViewManager<*, *> = { GatenScrollViewManager() },
    private val createHorizontalManager: () -> ViewManager<*, *> = { GatenHorizontalScrollViewManager() },
) : ReactPackage, ViewManagerOnDemandReactPackage {
    override fun createViewManagers(reactContext: ReactApplicationContext): List<ViewManager<*, *>> =
        listOf(
            createVerticalManager(),
            createHorizontalManager(),
        )

    override fun getViewManagerNames(reactContext: ReactApplicationContext): Collection<String> =
        VIEW_MANAGER_NAMES

    override fun createViewManager(
        reactContext: ReactApplicationContext,
        viewManagerName: String,
    ): ViewManager<*, *>? =
        when (viewManagerName) {
            ReactScrollViewManager.REACT_CLASS -> createVerticalManager()
            ReactHorizontalScrollViewManager.REACT_CLASS -> createHorizontalManager()
            else -> null
        }

    companion object {
        private val VIEW_MANAGER_NAMES = listOf(
            ReactScrollViewManager.REACT_CLASS,
            ReactHorizontalScrollViewManager.REACT_CLASS,
        )
    }
}
