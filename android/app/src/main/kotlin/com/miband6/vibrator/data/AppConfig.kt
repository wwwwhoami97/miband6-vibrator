package com.miband6.vibrator.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class CustomPattern(
    val name: String,
    val steps: List<Pair<Int, Int>>,
    val repeat: Int,
)

/** 本地配置存储（SharedPreferences），与 PC 端 config.json 的字段语义保持一致。 */
class AppConfig(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("miband6_config", Context.MODE_PRIVATE)

    var address: String
        get() = prefs.getString("address", DEFAULT_ADDRESS) ?: DEFAULT_ADDRESS
        set(value) {
            prefs.edit().putString("address", value).apply()
        }

    var authKey: String
        get() = prefs.getString("auth_key", DEFAULT_AUTH_KEY) ?: DEFAULT_AUTH_KEY
        set(value) {
            prefs.edit().putString("auth_key", value).apply()
        }

    var intensity: String
        get() = prefs.getString("intensity", "strong") ?: "strong"
        set(value) {
            prefs.edit().putString("intensity", value).apply()
        }

    fun customPatterns(): Map<String, CustomPattern> {
        val raw = prefs.getString("custom_patterns", null) ?: return emptyMap()
        return try {
            val obj = JSONObject(raw)
            val result = LinkedHashMap<String, CustomPattern>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val name = keys.next()
                val item = obj.optJSONObject(name) ?: continue
                val arr = item.optJSONArray("steps") ?: continue
                val steps = ArrayList<Pair<Int, Int>>()
                for (i in 0 until arr.length()) {
                    val step = arr.optJSONArray(i) ?: continue
                    if (step.length() >= 2) steps.add(step.getInt(0) to step.getInt(1))
                }
                if (steps.isNotEmpty()) {
                    result[name] = CustomPattern(name, steps, item.optInt("repeat", 1).coerceIn(1, 255))
                }
            }
            result
        } catch (e: Exception) {
            emptyMap()
        }
    }

    fun savePattern(pattern: CustomPattern) {
        val all = customPatterns().toMutableMap()
        all[pattern.name] = pattern
        persistPatterns(all)
    }

    fun deletePattern(name: String) {
        val all = customPatterns().toMutableMap()
        all.remove(name)
        persistPatterns(all)
    }

    private fun persistPatterns(all: Map<String, CustomPattern>) {
        val obj = JSONObject()
        for ((name, pattern) in all) {
            val item = JSONObject()
            val steps = JSONArray()
            for ((onMs, offMs) in pattern.steps) {
                steps.put(JSONArray().put(onMs).put(offMs))
            }
            item.put("steps", steps)
            item.put("repeat", pattern.repeat)
            obj.put(name, item)
        }
        prefs.edit().putString("custom_patterns", obj.toString()).apply()
    }

    companion object {
        // 首次启动的默认值留空：请在界面中填写自己手环的蓝牙地址与 auth key
        const val DEFAULT_ADDRESS = ""
        const val DEFAULT_AUTH_KEY = ""
    }
}
