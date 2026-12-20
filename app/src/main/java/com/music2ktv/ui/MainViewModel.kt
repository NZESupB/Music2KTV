package com.music2ktv.ui

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.music2ktv.AppContainer
import com.music2ktv.Music2KtvApp
import com.music2ktv.ui.ktv.KtvStateHolder
import com.music2ktv.ui.microphone.MicrophoneActions
import com.music2ktv.ui.phone.PhoneActions
import com.music2ktv.ui.picker.PickerStateHolder
import com.music2ktv.ui.queue.QueueActions
import com.music2ktv.ui.settings.SettingsStateHolder
import com.music2ktv.ui.sources.SourcesStateHolder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

class MainViewModel(
    private val app: AppContainer,
) : ViewModel() {
    private val mutableToast = MutableStateFlow<ToastMessage?>(null)
    val toast = mutableToast.asStateFlow()
    internal val settingsDomain = SettingsStateHolder(app, viewModelScope, ::toast)
    internal val picker = PickerStateHolder(app, viewModelScope, ::toast)
    internal val ktv = KtvStateHolder(app, settingsDomain.actions)
    internal val sourcesDomain = SourcesStateHolder(app, viewModelScope, ::toast, settingsDomain::refreshCacheUsage)
    val settings = app.preferences.state
    val playback = ktv.playback
    val queue = picker.queue
    val updateState = app.updates.state
    val updateDialogRequested = app.updates.dialogRequested
    val lanState = app.lan.state
    val microphoneState = app.microphone.state
    val currentVersionName get() = app.updates.currentVersionName
    internal val phoneActions = PhoneActions(app.lan::start, app.lan::stop, app.lan::resetPairing, settingsDomain::setLanAutoStart)
    val microphoneActions =
        MicrophoneActions(app.microphone::start, app.microphone::stop, app.microphone::select, app.microphone::gain, app.microphone::reverb)
    val queueActions = QueueActions({ picker.moveToTop(it) }, { picker.removeFromQueue(it) })

    fun startPlayback() = ktv.start()

    fun togglePause() = ktv.actions.togglePause()

    fun checkForUpdates(manual: Boolean) = app.updates.checkForUpdates(manual)

    fun startUpdateDownload(forceDirect: Boolean = false) = app.updates.startDownload(forceDirect)

    fun cancelUpdateDownload() = app.updates.cancelDownload()

    fun ignoreUpdateRelease() = app.updates.ignoreCurrentRelease()

    fun dismissUpdateDialog() = app.updates.dismissDialog()

    fun requestInstallPermission() = app.updates.requestInstallPermission()

    fun installReadyApk() = app.updates.installReadyApk()

    private fun toast(text: String) {
        mutableToast.value = ToastMessage(System.nanoTime(), text)
    }

    companion object {
        val Factory =
            viewModelFactory {
                initializer { MainViewModel((this[APPLICATION_KEY] as Application as Music2KtvApp).container) }
            }
    }
}
