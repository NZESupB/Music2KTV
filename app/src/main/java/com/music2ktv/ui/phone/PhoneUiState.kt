package com.music2ktv.ui.phone

import com.music2ktv.data.lan.LanState

internal data class PhoneUiState(
    val lan: LanState = LanState(),
    val autoStart: Boolean = false,
)

internal data class PhoneActions(
    val start: () -> Unit = {},
    val stop: () -> Unit = {},
    val resetPairing: () -> Unit = {},
    val setAutoStart: (Boolean) -> Unit = {},
)

internal data class LanUiDescription(
    val title: String,
    val message: String,
    val compactHint: String,
    val startLabel: String,
)

internal fun LanState.describeUi(
    isTouch: Boolean,
    autoStart: Boolean,
): LanUiDescription {
    val action = if (isTouch) "点按" else "按 OK"
    val failure = error
    return when {
        running && urls.isNotEmpty() ->
            LanUiDescription(
                "扫码点歌",
                "手机和电视连接同一局域网。用相机扫描二维码，在浏览器中打开即可搜歌。昵称选填。",
                "$action 放大\n连接同一网络",
                "开启并显示二维码",
            )
        failure != null -> LanUiDescription("服务启动失败", failure, "启动失败\n$action 查看", "重试")
        starting -> LanUiDescription("正在开启手机点歌…", "正在启动服务…", "正在启动…", "开启并显示二维码")
        running ->
            LanUiDescription(
                "等待局域网连接",
                "请连接 Wi-Fi 或以太网，网络接通后会自动显示二维码。",
                "等待网络连接",
                "开启并显示二维码",
            )
        else ->
            LanUiDescription(
                "开启手机点歌",
                if (autoStart) {
                    "已开启自动启动；服务尚未运行时，打开或回到应用前台会自动开启并生成新配对码。关闭自动启动不停止当前会话，需另按「关闭手机点歌」。"
                } else {
                    "开启后会显示配对二维码。退出应用进程后需重新开启。"
                },
                "$action 开启\n服务未开启",
                "开启并显示二维码",
            )
    }
}
