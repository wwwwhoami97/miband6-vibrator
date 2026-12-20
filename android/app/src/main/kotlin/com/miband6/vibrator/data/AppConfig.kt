package com.miband6.vibrator.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class CustomPattern(
    val name: String,
    val steps: List<Pair<Int, Int>>,
    val repeat: Int,
)

/** 已保存的手环档案：一台手环一条记录，按 MAC 唯一。 */
data class SavedBand(
    val address: String,
    val name: String,
    val authKey: String,
    val lastConnectedAt: Long = 0L,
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

    var bandName: String
        get() = prefs.getString("band_name", "") ?: ""
        set(value) {
            prefs.edit().putString("band_name", value).apply()
        }

    var intensity: String
        get() = prefs.getString("intensity", "strong") ?: "strong"
        set(value) {
            prefs.edit().putString("intensity", value).apply()
        }

    /** 上次登录的小米账号与地区（仅用于预填，不保存密码）。 */
    var xiaomiAccount: String
        get() = prefs.getString("xiaomi_account", "") ?: ""
        set(value) {
            prefs.edit().putString("xiaomi_account", value).apply()
        }

    var xiaomiRegion: String
        get() = prefs.getString("xiaomi_region", "cn") ?: "cn"
        set(value) {
            prefs.edit().putString("xiaomi_region", value).apply()
        }

    // ---------- 多手环档案 ----------

    /** 读取已保存的手环列表；首次调用时把旧版单机配置迁移成一条档案。 */
    fun savedBands(): List<SavedBand> {
        migrateLegacyIfNeeded()
        val raw = prefs.getString(KEY_BANDS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val result = ArrayList<SavedBand>()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val addr = item.optString("address").trim().uppercase()
                if (addr.isEmpty()) continue
                result.add(
                    SavedBand(
                        address = addr,
                        name = item.optString("name"),
                        authKey = item.optString("auth_key"),
                        lastConnectedAt = item.optLong("last_connected_at", 0L),
                    )
                )
            }
            result.sortedByDescending { it.lastConnectedAt }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** 新增或更新一条手环档案（按 MAC 覆盖），并持久化。 */
    fun saveBand(band: SavedBand) {
        val addr = band.address.trim().uppercase()
        if (addr.isEmpty()) return
        val all = savedBands().filterNot { it.address.equals(addr, ignoreCase = true) }.toMutableList()
        all.add(band.copy(address = addr))
        all.sortByDescending { it.lastConnectedAt }
        persistBands(all)
    }

    fun deleteBand(address: String) {
        val addr = address.trim().uppercase()
        if (addr.isEmpty()) return
        val all = savedBands().filterNot { it.address.equals(addr, ignoreCase = true) }
        persistBands(all)
    }

    private fun migrateLegacyIfNeeded() {
        if (prefs.contains(KEY_BANDS)) return
        val addr = address.trim().uppercase()
        if (addr.isEmpty()) return
        persistBands(
            listOf(
                SavedBand(
                    address = addr,
                    name = bandName.ifBlank { "小米手环6" },
                    authKey = authKey.trim(),
                )
            )
        )
    }

    private fun persistBands(bands: List<SavedBand>) {
        val arr = JSONArray()
        for (band in bands) {
            val item = JSONObject()
            item.put("address", band.address)
            item.put("name", band.name)
            item.put("auth_key", band.authKey)
            item.put("last_connected_at", band.lastConnectedAt)
            arr.put(item)
        }
        prefs.edit().putString(KEY_BANDS, arr.toString()).apply()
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
        private const val KEY_BANDS = "bands"

        // 首次启动的默认值留空：请在界面中填写或扫描选择自己的手环
        const val DEFAULT_ADDRESS = ""
        const val DEFAULT_AUTH_KEY = ""
    }
}
