package com.echo.xcast.ui.api

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class ExtensionSetting(val id: String, val title: String, val enabled: Boolean,
    val available: Boolean = true, val detail: String = "")
interface ExtensionSettings {
    val options: StateFlow<List<ExtensionSetting>>
    fun setEnabled(id: String, enabled: Boolean)
    companion object { val NONE = object : ExtensionSettings {
        override val options = MutableStateFlow(emptyList<ExtensionSetting>())
        override fun setEnabled(id: String, enabled: Boolean) = Unit
    } }
}
