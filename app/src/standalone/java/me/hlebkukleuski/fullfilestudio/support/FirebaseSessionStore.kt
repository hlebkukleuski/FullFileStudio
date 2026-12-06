/*
 * Copyright (C) 2026 Hleb Kukleuski <hlebkukleuskiprojectssupport@gmail.com>
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://gnu.org>.
 */

package me.hlebkukleuski.fullfilestudio.support

import android.content.Context
import androidx.core.content.edit

class FirebaseSessionStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    val uid: String? get() = prefs.getString(KEY_UID, null)
    val refreshToken: String? get() = prefs.getString(KEY_REFRESH_TOKEN, null)

    fun save(uid: String, refreshToken: String) {
        prefs.edit(commit = true) {
            putString(KEY_UID, uid)
            putString(KEY_REFRESH_TOKEN, refreshToken)
        }
    }

    fun clear() {
        prefs.edit(commit = true) { clear() }
    }

    private companion object {
        const val PREFS_NAME = "fullfilestudio_firebase_session"
        const val KEY_UID = "uid"
        const val KEY_REFRESH_TOKEN = "refresh_token"
    }
}
