// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.content.Context

internal class UpdatePreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("update_preferences", Context.MODE_PRIVATE)

    var includeBeta: Boolean
        get() = prefs.getBoolean("include_beta", false)
        set(value) { prefs.edit().putBoolean("include_beta", value).apply() }
}
