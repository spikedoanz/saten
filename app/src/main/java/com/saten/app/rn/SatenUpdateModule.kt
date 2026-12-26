/*
 * Saten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.saten.app.rn

import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import com.facebook.react.bridge.UiThreadUtil
import com.saten.app.MainActivity
import com.saten.app.update.InAppUpdates

class SatenUpdateModule(reactContext: ReactApplicationContext) :
    ReactContextBaseJavaModule(reactContext) {

    init {
        SatenBridgeEmitter.attach(reactContext)
    }

    override fun getName(): String = NAME

    @ReactMethod
    fun getPrompt(promise: Promise) {
        onUpdates(
            missing = { promise.resolve(InAppUpdates.currentPrompt(reactApplicationContext).key) },
            run = { promise.resolve(it.prompt.key) },
        )
    }

    @ReactMethod
    fun accept(promise: Promise) {
        onUpdates(
            missing = { promise.resolve(false) },
            run = { promise.resolve(it.accept()) },
        )
    }

    @ReactMethod
    fun dismiss() {
        onUpdates { it.dismiss() }
    }

    private fun onUpdates(missing: () -> Unit = {}, run: (InAppUpdates) -> Unit) {
        UiThreadUtil.runOnUiThread {
            val updates = (reactApplicationContext.currentActivity as? MainActivity)?.inAppUpdates
            if (updates == null) missing() else run(updates)
        }
    }

    companion object {
        const val NAME = "SatenUpdate"
    }
}
