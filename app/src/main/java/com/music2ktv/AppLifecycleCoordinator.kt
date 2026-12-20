package com.music2ktv

class AppLifecycleCoordinator(
    private val app: AppContainer,
) {
    fun onResume() {
        app.storage.refresh()
        if (app.preferences.state.value.lanAutoStart) app.lan.start()
        app.updates.onActivityResumed()
    }

    fun onStop() {
        app.stopMicrophoneIfCreated()
    }
}
