package com.music2ktv.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.data.db.SourceType
import com.music2ktv.data.library.ScanResult
import com.music2ktv.data.library.ScanState
import com.music2ktv.data.source.SourceConfig
import com.music2ktv.data.source.SourceInfo
import com.music2ktv.data.source.SourceRepository
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.MainViewModel
import com.music2ktv.ui.SourceFormState
import com.music2ktv.ui.components.Badge
import com.music2ktv.ui.components.CapsuleButton
import com.music2ktv.ui.components.EmptyHint
import com.music2ktv.ui.components.GlassTextField
import com.music2ktv.ui.components.TouchBackButton
import com.music2ktv.ui.components.rememberFocusOn
import com.music2ktv.ui.components.rememberStoragePermission
import com.music2ktv.ui.glass.GlassPanel
import com.music2ktv.ui.glass.GlassStyles
import com.music2ktv.ui.glass.GlassSurface
import com.music2ktv.ui.theme.Palette
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val SourceType.label get() =
    when (this) {
        SourceType.LOCAL -> "本地"
        SourceType.WEBDAV -> "WebDAV"
        SourceType.SMB -> "SMB"
    }

/** 数据源管理：列表（编辑/扫描/删除）+ 新增或编辑表单（本地卷、WebDAV、SMB）。 */
@Composable
fun SourcesScreen(
    vm: MainViewModel,
    focusToken: Int,
    onBack: () -> Unit,
) {
    // null = 列表；否则为正在编辑的数据源（null 值表示新增）
    var formOpen by rememberSaveable { mutableStateOf(false) }
    var editing by remember { mutableStateOf<SourceInfo?>(null) }
    // 列表与表单互相切换时节点被移除，需显式把焦点交给新面板
    var localToken by remember { mutableIntStateOf(0) }
    val openForm: (SourceInfo?) -> Unit = { source ->
        editing = source
        formOpen = true
        localToken++
        if (source == null) vm.beginAddSource() else vm.beginEditSource(source)
    }
    val closeForm: () -> Unit = {
        formOpen = false
        localToken++
        vm.resetFormState()
    }
    val sources by vm.sources.collectAsStateWithLifecycle()
    val handleBack: () -> Unit = { if (formOpen) closeForm() else onBack() }
    BackHandler(enabled = formOpen) { handleBack() }
    val focusKey = focusToken to localToken

    if (formOpen) {
        SourceFormPanel(vm, focusKey, editing, onBack = handleBack, onDone = closeForm)
        return
    }
    val isTouch = LocalIsTouch.current
    val addButton = rememberFocusOn(focusKey)
    val scans by vm.scans.collectAsStateWithLifecycle()
    val focusManager = LocalFocusManager.current
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TouchBackButton(handleBack)
            Text("数据源", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            CapsuleButton("+ 添加数据源", onClick = { openForm(null) }, modifier = Modifier.focusRequester(addButton))
        }
        if (sources.isEmpty()) {
            EmptyHint("还没有数据源", "支持 U 盘/本地存储、WebDAV（坚果云、Alist、群晖等）与 SMB 局域网共享", Modifier.fillMaxSize())
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
            ) {
                items(sources, key = { it.id }) { source ->
                    SourceRow(
                        source = source,
                        scan = scans[source.id],
                        onEdit = { openForm(source) },
                        onScan = { vm.scan(source.id) },
                        onDelete = {
                            // 先把焦点交给相邻行，否则节点移除后焦点会落到侧栏
                            if (!isTouch && !focusManager.moveFocus(FocusDirection.Down)) focusManager.moveFocus(FocusDirection.Up)
                            vm.deleteSource(source)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun SourceRow(
    source: SourceInfo,
    scan: ScanState?,
    onEdit: () -> Unit,
    onScan: () -> Unit,
    onDelete: () -> Unit,
) {
    val isTouch = LocalIsTouch.current
    GlassPanel(Modifier.fillMaxWidth().height(if (isTouch) 72.dp else 64.dp), style = GlassStyles.Card) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Badge(source.type.label, accent = true)
            Column(Modifier.weight(1f)) {
                Text(source.name, style = MaterialTheme.typography.titleMedium, maxLines = 1)
                Text(source.address, style = MaterialTheme.typography.labelMedium, maxLines = 1)
                val (status, level) = statusLine(source, scan)
                val color =
                    when (level) {
                        StatusLevel.OK -> Palette.Cyan
                        StatusLevel.WARN -> Palette.Amber
                        StatusLevel.ERROR -> Palette.Danger
                    }
                Text(status, style = MaterialTheme.typography.labelMedium, color = color, maxLines = 1)
            }
            CapsuleButton("编辑", onClick = onEdit)
            val running = scan is ScanState.Running
            CapsuleButton(if (running) "扫描中…" else "重新扫描", onClick = { if (!running) onScan() })
            var confirm by remember { mutableStateOf(false) }
            CapsuleButton(
                if (confirm) "再按一次删除" else "删除",
                onClick = { if (confirm) onDelete() else confirm = true },
                modifier = Modifier.onFocusChanged { if (!it.hasFocus) confirm = false },
            )
        }
    }
}

private enum class StatusLevel { OK, WARN, ERROR }

private fun statusLine(
    source: SourceInfo,
    scan: ScanState?,
): Pair<String, StatusLevel> =
    when (scan) {
        is ScanState.Running -> "正在扫描… 已检查 ${scan.progress?.scannedFiles ?: 0} 首" to StatusLevel.OK
        is ScanState.Failed -> "扫描失败：${scan.message}" to StatusLevel.ERROR
        is ScanState.Done -> {
            val r = scan.result
            val level = if (r.failedFiles > 0 || r.failedDirs.isNotEmpty()) StatusLevel.WARN else StatusLevel.OK
            "${source.songCount} 首 · ${summary(r)}" to level
        }
        null -> {
            val error = source.lastScanError
            val at = source.lastScanAt
            when {
                error != null -> "${source.songCount} 首 · 上次扫描失败：$error" to StatusLevel.ERROR
                at != null -> "${source.songCount} 首 · 上次扫描 ${formatTime(at)}" to StatusLevel.OK
                else -> "${source.songCount} 首 · 尚未扫描" to StatusLevel.OK
            }
        }
    }

private fun summary(r: ScanResult): String =
    buildList {
        add("新增 ${r.added}")
        if (r.updated > 0) add("更新 ${r.updated}")
        if (r.removed > 0) add("移除 ${r.removed}")
        if (r.failedFiles > 0) add("${r.failedFiles} 个文件读取失败")
        if (r.failedDirs.isNotEmpty()) add("${r.failedDirs.size} 个位置无法访问")
    }.joinToString(" · ")

private fun formatTime(ms: Long): String = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(ms))

private enum class AddType { LOCAL, WEBDAV, SMB }

private fun addTypeOf(type: SourceType): AddType =
    when (type) {
        SourceType.LOCAL -> AddType.LOCAL
        SourceType.WEBDAV -> AddType.WEBDAV
        SourceType.SMB -> AddType.SMB
    }

/**
 * 新增与编辑共用同一表单：编辑时预填并固定类型（换类型等于换数据源），
 * 密码始终遮罩且不回显；留空表示保留原密码，需显式勾选「清除密码」才丢弃。
 */
@Composable
private fun SourceFormPanel(
    vm: MainViewModel,
    focusKey: Any,
    editing: SourceInfo?,
    onBack: () -> Unit,
    onDone: () -> Unit,
) {
    val isTouch = LocalIsTouch.current
    // 新增时焦点交给类型选择；编辑时类型行不存在，必须交给实际存在的名称字段
    val formFocus = rememberFocusOn(focusKey)
    val firstType = if (editing == null) formFocus else null
    val state by vm.formState.collectAsStateWithLifecycle()
    var type by rememberSaveable(editing?.id) { mutableStateOf(editing?.let { addTypeOf(it.type) } ?: AddType.WEBDAV) }
    LaunchedEffect(state) { if (state == SourceFormState.Saved) onDone() }

    Column(
        Modifier.fillMaxSize().let { if (isTouch) it.verticalScroll(rememberScrollState()) else it },
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TouchBackButton(onBack)
            Text(
                if (editing == null) "添加数据源" else "编辑数据源",
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.weight(1f),
            )
            if (!isTouch) Text("返回键取消", style = MaterialTheme.typography.labelMedium)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (editing != null) {
                Badge(editing.type.label, accent = true)
                Text("类型不可修改", style = MaterialTheme.typography.labelMedium)
            } else {
                CapsuleButton(
                    "WebDAV 网盘",
                    onClick = { type = AddType.WEBDAV },
                    selected = type == AddType.WEBDAV,
                    modifier = firstType?.let { Modifier.focusRequester(it) } ?: Modifier,
                )
                CapsuleButton("SMB 局域网共享", onClick = { type = AddType.SMB }, selected = type == AddType.SMB)
                CapsuleButton("U 盘 / 本地", onClick = { type = AddType.LOCAL }, selected = type == AddType.LOCAL)
            }
        }
        when (type) {
            AddType.LOCAL -> LocalForm(vm, state, editing, formFocus)
            AddType.WEBDAV -> WebDavForm(vm, state, editing, formFocus)
            AddType.SMB -> SmbForm(vm, state, editing, formFocus)
        }
    }
}

@Composable
private fun LocalForm(
    vm: MainViewModel,
    state: SourceFormState,
    editing: SourceInfo?,
    nameFocus: FocusRequester,
) {
    val isTouch = LocalIsTouch.current
    val permission = rememberStoragePermission()
    var settingsMissing by remember { mutableStateOf(false) }
    var name by rememberSaveable(editing?.id) { mutableStateOf(editing?.name.orEmpty()) }
    val volumes by vm.storage.volumes.collectAsStateWithLifecycle()
    LaunchedEffect(permission.granted) { vm.storage.refresh() }
    // 本地源不能在编辑里换卷（换卷等于新数据源），否则会点出一条重复源
    if (editing != null) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            GlassTextField(
                name,
                { name = it },
                "名称",
                if (editing != null) Modifier.fillMaxWidth().focusRequester(nameFocus) else Modifier.fillMaxWidth(),
                placeholder = "如：U 盘音乐",
            )
            Text("存储位置：${editing.location}", style = MaterialTheme.typography.labelMedium)
            Text(
                "要换存储卷或目录，请返回列表删除后重新添加；修改名称不会清空曲库。",
                style = MaterialTheme.typography.labelMedium,
                color = Palette.InkDim,
            )
            SubmitRow(state) {
                vm.submitEditedSource(
                    name.ifBlank { editing.name },
                    SourceConfig.Local(editing.location),
                    SourceRepository.PasswordChange.Keep,
                )
            }
        }
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!permission.granted) {
            GlassPanel(Modifier.fillMaxWidth(), style = GlassStyles.Card) {
                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("需要「所有文件访问」权限才能读取 U 盘和本地音乐", style = MaterialTheme.typography.bodyMedium)
                        if (settingsMissing) {
                            Text(
                                "此电视系统没有该设置页，请用电脑执行：adb shell appops set com.music2ktv MANAGE_EXTERNAL_STORAGE allow",
                                style = MaterialTheme.typography.labelMedium,
                                color = Palette.Danger,
                            )
                        }
                    }
                    CapsuleButton("去授权", onClick = { settingsMissing = !permission.request() })
                }
            }
        }
        // 未授权时 Android 11+ 仍能列出目录却看不到音频文件，会添加出 0 首的空数据源，故授权后才提供存储卷
        if (permission.granted && volumes.isEmpty()) {
            Text("未检测到可用存储卷；插入 U 盘后会自动刷新", style = MaterialTheme.typography.labelMedium)
        }
        if (permission.granted) {
            volumes.forEach { volume ->
                GlassSurface(
                    onClick = { vm.submitNewSource(volume.label, SourceConfig.Local(volume.path)) },
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                ) {
                    Row(Modifier.fillMaxSize().padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(volume.label, style = MaterialTheme.typography.titleMedium)
                            Text(volume.path, style = MaterialTheme.typography.labelMedium)
                        }
                        Text(if (isTouch) "点按添加并扫描" else "按 OK 添加并扫描", style = MaterialTheme.typography.labelMedium, color = Palette.Cyan)
                    }
                }
            }
        }
        val error = (state as? SourceFormState.Error)?.message
        if (error != null) Text(error, style = MaterialTheme.typography.bodyMedium, color = Palette.Danger)
    }
}

@Composable
private fun WebDavForm(
    vm: MainViewModel,
    state: SourceFormState,
    editing: SourceInfo?,
    nameFocus: FocusRequester,
) {
    var name by rememberSaveable(editing?.id) { mutableStateOf(editing?.name.orEmpty()) }
    var url by rememberSaveable(editing?.id) { mutableStateOf(editing?.location.orEmpty()) }
    var user by rememberSaveable(editing?.id) { mutableStateOf(editing?.username.orEmpty()) }
    var domain by rememberSaveable(editing?.id) { mutableStateOf(editing?.domain.orEmpty()) }
    var password by remember(editing?.id) { mutableStateOf("") }
    var clearPassword by remember(editing?.id) { mutableStateOf(false) }
    val keepPassword = editing?.hasPassword == true
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GlassTextField(
                name,
                { name = it },
                "名称",
                if (editing != null) Modifier.weight(1f).focusRequester(nameFocus) else Modifier.weight(1f),
                placeholder = "如：坚果云",
            )
            GlassTextField(user, { user = it }, "用户名", Modifier.weight(1f), placeholder = "可留空")
        }
        GlassTextField(url, {
            url = it
        }, "地址", Modifier.fillMaxWidth(), placeholder = "https://dav.example.com/音乐/", keyboardType = KeyboardType.Uri)
        GlassTextField(
            password,
            {
                password = it
                if (it.isNotEmpty()) clearPassword = false
            },
            "密码",
            Modifier.fillMaxWidth(),
            password = true,
            placeholder = if (keepPassword) "已保存，留空则保持原密码" else "坚果云需使用应用密码",
        )
        if (keepPassword) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                CapsuleButton(
                    if (clearPassword) "将清除已保存密码" else "保留已保存密码",
                    onClick = {
                        clearPassword = !clearPassword
                        if (clearPassword) password = ""
                    },
                    selected = clearPassword,
                )
                Text("勾选后保存将删除密码", style = MaterialTheme.typography.labelMedium)
            }
        }
        SubmitRow(state) {
            val config = SourceConfig.WebDav(url.trim(), user.trim().ifEmpty { null }, null)
            val label = name.ifBlank { "WebDAV" }
            if (editing == null) {
                vm.submitNewSource(label, config.copy(password = password.ifEmpty { null }))
            } else {
                vm.submitEditedSource(label, config, passwordChangeOf(password, clearPassword, keepPassword))
            }
        }
    }
}

@Composable
private fun SmbForm(
    vm: MainViewModel,
    state: SourceFormState,
    editing: SourceInfo?,
    nameFocus: FocusRequester,
) {
    var name by rememberSaveable(editing?.id) { mutableStateOf(editing?.name.orEmpty()) }
    var host by rememberSaveable(editing?.id) { mutableStateOf(editing?.location.orEmpty()) }
    var port by rememberSaveable(editing?.id) { mutableStateOf((editing?.port ?: 445).toString()) }
    var share by rememberSaveable(editing?.id) { mutableStateOf(editing?.share.orEmpty()) }
    var path by rememberSaveable(editing?.id) { mutableStateOf(editing?.subPath.orEmpty()) }
    var user by rememberSaveable(editing?.id) { mutableStateOf(editing?.username.orEmpty()) }
    var domain by rememberSaveable(editing?.id) { mutableStateOf(editing?.domain.orEmpty()) }
    var password by remember(editing?.id) { mutableStateOf("") }
    var clearPassword by remember(editing?.id) { mutableStateOf(false) }
    val keepPassword = editing?.hasPassword == true
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GlassTextField(
                name,
                { name = it },
                "名称",
                if (editing != null) Modifier.weight(1f).focusRequester(nameFocus) else Modifier.weight(1f),
                placeholder = "如：客厅 NAS",
            )
            GlassTextField(host, { host = it }, "主机", Modifier.weight(1f), placeholder = "192.168.1.10", keyboardType = KeyboardType.Uri)
            GlassTextField(
                port,
                { port = it.filter(Char::isDigit).take(5) },
                "端口",
                Modifier.width(130.dp),
                keyboardType = KeyboardType.Number,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GlassTextField(share, { share = it }, "共享名", Modifier.weight(1f), placeholder = "music")
            GlassTextField(path, { path = it }, "子目录", Modifier.weight(1f), placeholder = "可留空，如 华语/KTV")
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GlassTextField(user, { user = it }, "用户名", Modifier.weight(1f), placeholder = "留空为匿名")
            // 域账号必须能预填与保留，缺失时不能静默按空域保存
            GlassTextField(domain, { domain = it }, "域", Modifier.width(180.dp), placeholder = "可留空")
            GlassTextField(
                password,
                {
                    password = it
                    if (it.isNotEmpty()) clearPassword = false
                },
                "密码",
                Modifier.weight(1f),
                password = true,
                placeholder = if (keepPassword) "留空则保持原密码" else "",
            )
        }
        if (keepPassword) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                CapsuleButton(
                    if (clearPassword) "将清除已保存密码" else "保留已保存密码",
                    onClick = {
                        clearPassword = !clearPassword
                        if (clearPassword) password = ""
                    },
                    selected = clearPassword,
                )
                Text("勾选后保存将删除密码", style = MaterialTheme.typography.labelMedium)
            }
        }
        SubmitRow(state) {
            val config =
                SourceConfig.Smb(
                    host = host.trim(),
                    port = port.toIntOrNull() ?: 445,
                    share = share.trim().trim('/', '\\'),
                    path = path.trim(),
                    username = user.trim().ifEmpty { null },
                    password = null,
                    domain = domain.trim().ifEmpty { null },
                )
            val label = name.ifBlank { host.ifBlank { "SMB" } }
            if (editing == null) {
                vm.submitNewSource(label, config.copy(password = password.ifEmpty { null }))
            } else {
                vm.submitEditedSource(label, config, passwordChangeOf(password, clearPassword, keepPassword))
            }
        }
    }
}

/** 留空保留原密码；显式勾选清除才丢弃；输入了内容则替换。 */
private fun passwordChangeOf(
    password: String,
    clearPassword: Boolean,
    keepPassword: Boolean,
): SourceRepository.PasswordChange =
    when {
        clearPassword -> SourceRepository.PasswordChange.Clear
        password.isNotEmpty() || !keepPassword -> SourceRepository.PasswordChange.Set(password)
        else -> SourceRepository.PasswordChange.Keep
    }

@Composable
private fun SubmitRow(
    state: SourceFormState,
    onSubmit: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        CapsuleButton(if (state == SourceFormState.Testing) "正在连接…" else "测试连接并保存", onClick = onSubmit)
        when (state) {
            is SourceFormState.Error ->
                Text(
                    state.message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Palette.Danger,
                    maxLines = 3,
                )
            SourceFormState.Testing -> Text("正在列出目录以确认可访问", style = MaterialTheme.typography.labelMedium)
            else -> Text("保存后自动扫描 mp3 / flac", style = MaterialTheme.typography.labelMedium)
        }
    }
}
