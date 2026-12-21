package com.music2ktv.data.update

import java.io.File

interface AppInstaller {
    fun canRequestPackageInstalls(): Boolean

    fun openUnknownSourcesSettings(): Boolean

    fun launchInstall(apkFile: File): String?
}
