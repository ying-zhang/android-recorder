/* SPDX-License-Identifier: Apache-2.0 */
package org.lineageos.recorder.repository

import android.content.Context
import org.json.JSONObject
import java.io.IOException

/** Durable, session-scoped results. Reconnecting clients read until they acknowledge consumption. */
internal object RecordingResults {
    data class Result(val uri: String?)
    private fun prefs(context: Context) = context.getSharedPreferences("recording_results", 0)

    fun active(context: Context): String? = prefs(context).getString("active", null)

    fun begin(context: Context, id: String) {
        check(prefs(context).edit().putString("active", id).remove("result:$id").commit())
    }

    @Synchronized fun complete(context: Context, id: String, uri: String?) {
        val data = JSONObject().put("uri", uri ?: JSONObject.NULL).toString()
        val editor = prefs(context).edit().putString("result:$id", data)
        if (active(context) == id) editor.remove("active")
        if (!editor.commit()) throw IOException("Cannot persist recording result")
    }

    fun read(context: Context, id: String): Result? = prefs(context).getString("result:$id", null)?.let {
        val data = JSONObject(it)
        Result(if (data.isNull("uri")) null else data.getString("uri"))
    }

    fun acknowledge(context: Context, id: String) {
        prefs(context).edit().remove("result:$id").apply()
    }
}
