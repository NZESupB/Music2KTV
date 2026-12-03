package com.music2ktv.data.settings

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

val ONLINE_PROVIDERS = listOf("netease", "qq", "lrclib")

data class SettingsState(
    val providerOrder: List<String> = ONLINE_PROVIDERS,
    val enabledProviders: Set<String> = ONLINE_PROVIDERS.toSet(),
    val templateId: String = "builtin.classic",
    val animations: Boolean = true,
    val lanAutoStart: Boolean = false,
)

/** 轻量设置；歌词偏移与模板正文属于领域数据，另存 Room。返听开关不持久化。 */
class Preferences(
    context: Context,
) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(read())
    val state = _state.asStateFlow()

    fun selectTemplate(id: String) = update { putString("template", id) }

    fun animations(enabled: Boolean) = update { putBoolean("animations", enabled) }

    fun lanAutoStart(enabled: Boolean) = update { putBoolean("lan_auto_start", enabled) }

    fun providerEnabled(
        id: String,
        enabled: Boolean,
    ) {
        require(id in ONLINE_PROVIDERS)
        val set = _state.value.enabledProviders.toMutableSet()
        if (enabled) set += id else set -= id
        update { putStringSet("providers", set) }
    }

    fun providerFirst(id: String): Boolean {
        val updated = reorderProviderFirst(_state.value.providerOrder, id) ?: return false
        update { putString("order", updated.joinToString(",")) }
        return true
    }

    companion object {
        internal fun reorderProviderFirst(
            order: List<String>,
            id: String,
        ): List<String>? {
            require(id in ONLINE_PROVIDERS)
            if (order.firstOrNull() == id) return null
            return listOf(id) + order.filter { it != id }
        }
    }

    private fun update(block: android.content.SharedPreferences.Editor.() -> Unit) {
        prefs.edit().apply(block).apply()
        _state.value = read()
    }

    private fun read(): SettingsState {
        val order =
            prefs
                .getString("order", "")!!
                .split(',')
                .filter { it in ONLINE_PROVIDERS }
                .distinct()
        return SettingsState(
            providerOrder = order + ONLINE_PROVIDERS.filter { it !in order },
            enabledProviders = prefs.getStringSet("providers", ONLINE_PROVIDERS.toSet())!!.intersect(ONLINE_PROVIDERS.toSet()),
            templateId = prefs.getString("template", "builtin.classic")!!,
            animations = prefs.getBoolean("animations", true),
            lanAutoStart = prefs.getBoolean("lan_auto_start", false),
        )
    }
}
