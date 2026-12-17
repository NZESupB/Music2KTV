package com.music2ktv

import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.lifecycle.ViewModelProvider
import androidx.room.withTransaction
import com.music2ktv.data.db.MusicDatabase
import com.music2ktv.data.db.SongEntity
import com.music2ktv.data.db.SourceEntity
import com.music2ktv.data.db.SourceType
import com.music2ktv.data.library.ScanState
import com.music2ktv.data.source.SourceConfig
import com.music2ktv.ui.AppShell
import com.music2ktv.ui.BrowseMode
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.MainViewModel
import com.music2ktv.ui.theme.Music2KtvTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowEnvironment
import java.io.File
import java.time.Duration
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 运行 ./gradlew -PtvBenchmark :app:testDebugUnitTest --tests com.music2ktv.TvTransitionBenchmark --rerun。
 * 对比同机的主线程工作量，真机响应与掉帧需在目标电视上另测。
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    application = Music2KtvApp::class,
    qualifiers = "w960dp-h540dp-land-television-xhdpi",
    shadows = [StorageAccessShadow::class],
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class TvTransitionBenchmark {
    private val main = shadowOf(Looper.getMainLooper())
    private lateinit var activity: MainActivity
    private val canvas = Canvas(Bitmap.createBitmap(1920, 1080, Bitmap.Config.ARGB_8888))

    // Android 编译类路径不包含 java.management，计时器仅在宿主 JVM 上解析。
    private val cpu = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
    private val cpuTime = Class.forName("java.lang.management.ThreadMXBean").getMethod("getCurrentThreadCpuTime")

    private fun mainCpuNanos(): Long = (cpuTime.invoke(cpu) as Long).also { check(it >= 0) { "主线程 CPU 计时未启用" } }

    private data class Sample(
        val ui: Long,
        val draw: Long,
        val peak: Long,
    )

    @Test
    fun switchPages() {
        check(Looper.myLooper() == Looper.getMainLooper())
        val app = RuntimeEnvironment.getApplication() as Music2KtvApp
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_LEANBACK, true)
        Settings.Global.putFloat(app.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        app.container.preferences.autoCheckUpdate(false)
        app.container.preferences.animations(true)
        seedLibrary(app)
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            activity = controller.get()
            controller.windowFocusChanged(true)
            // 窗口挂载后再接管 vsync，防止默认时钟在一次 idle 内跑完整个过渡。
            ShadowChoreographer.setPaused(true)
            ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
            advance(64)
            awaitUi("队列与点歌页加载") { "已点 8" in pageTexts() && "夏夜的风 001" in pageTexts() }
            val decor = activity.window.decorView
            check(decor.width == 1920 && decor.height == 1080 && decor.resources.displayMetrics.densityDpi == 320)
            try {
                measureTransitions()
                checkPickerNavigation(app)
                checkBatchPaging()
                checkRapidEnqueue(app)
                checkSearchLoadingFocus(app)
                checkScanWhileAway(app)
                checkTouchThrough()
            } finally {
                ShadowChoreographer.setPaused(false)
            }
        }
    }

    private fun measureTransitions() {
        val decor = activity.window.decorView
        println(
            "主机 ${System.getProperty("os.name")} ${System.getProperty("os.version")} ${System.getProperty("os.arch")}，" +
                "JVM ${System.getProperty("java.version")}，可见 CPU ${Runtime.getRuntime().availableProcessors()} 核，" +
                "最大堆 ${Runtime.getRuntime().maxMemory() / 1024 / 1024} MiB",
        )
        println(
            "Android TV API 34，窗口 ${decor.width}×${decor.height}px @ ${decor.resources.displayMetrics.densityDpi}dpi；" +
                "240 首样例曲，8 首队列，动画开启，预热 5 轮、统计 9 轮、400ms（25 步）采样窗口",
        )
        checkFocus("夏夜的风 001")
        checkPage("首字母搜索", "查看已点  ›", "夏夜的风 001", "✓ 第 1 位")
        repeat(5) { cycle() }
        val runs = List(9) { cycle() }
        listOf("点歌→已点", "已点→点歌", "点歌→设置", "设置→点歌").forEachIndexed { index, label ->
            runs.map { it[index].ui }.report("$label 窗口")
            runs.map { it[index].peak }.report("$label 最重单步")
            runs.map { it[index].draw }.report("$label 强制绘图")
        }
        runs.map { it.sumOf(Sample::ui) }.report("整轮窗口")
        runs.map { it.sumOf(Sample::draw) }.report("整轮强制绘图")
    }

    private fun checkPickerNavigation(app: Music2KtvApp) {
        checkFocus("夏夜的风 001")
        val picker = item("首字母搜索").layoutInfo
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        advance(4)
        checkFocus("夏夜的风 010")
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        advance(4)
        checkFocus("首字母搜索")
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        advance(4)
        checkFocus("夏夜的风 010")
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        advance(4)
        checkFocus("查看已点  ›")
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        advance(4)
        checkFocus("手机点歌")
        val top = item("歌手").boundsInRoot.top
        select("已点 8", steps = 4)
        check(picker.isPlaced) { "点歌页没有淡出过渡" }
        checkFocus("+ 继续点歌")
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        advance(21)
        checkFocus("开始演唱")
        check(!picker.isPlaced)
        activity.onBackPressedDispatcher.onBackPressed()
        advance(4)
        check(item("歌手").boundsInRoot.top > top) { "点歌页缺少入场位移" }
        advance(21)
        checkFocus("夏夜的风 010")
        check(item("歌手").boundsInRoot.top == top)

        // 关闭动画后首帧直切，歌手和文件夹的子浏览都只在第二次返回时退出。
        app.container.preferences.animations(false)
        advance(3)
        for ((mode, row, detail) in listOf(
            Triple("歌手", "歌手0", "歌手：歌手0"),
            Triple("文件夹", "本地曲库 / 专辑0", "本地曲库 / 专辑0"),
        )) {
            select(mode)
            select(row)
            val selectedSong = if (mode == "歌手") "夏夜的风 100" else "夏夜的风 108"
            awaitUi("进入分类详情") { detail in pageTexts() && selectedSong in pageTexts() }
            advance(4)
            checkFocus(selectedSong)
            select("设置", steps = 1)
            check(!picker.isPlaced) { "关闭动画后点歌页仍在绘制" }
            advance(3)
            checkFocus("已关闭")
            activity.onBackPressedDispatcher.onBackPressed()
            advance(4)
            check(picker.isPlaced && item("歌手").boundsInRoot.top == top) { "关闭动画后点歌页未直接回到原位" }
            checkPage(detail, selectedSong, absent = "界面与背景动画")
            checkFocus(selectedSong)
            activity.onBackPressedDispatcher.onBackPressed()
            advance(4)
            awaitUi("回到分类列表") { row in pageTexts() }
            advance(4)
            checkFocus(row)
        }
    }

    private fun checkBatchPaging() {
        select("全部歌曲")
        val vm = ViewModelProvider(activity, MainViewModel.Factory)[MainViewModel::class.java]
        vm.browsePage(19)
        awaitUi("批次末屏") { "夏夜的风 185" in pageTexts() }
        advance(4)
        checkFocus("夏夜的风 185")
        select("下一页")
        awaitUi("跨越一百首批次") { "夏夜的风 019" in pageTexts() }
        advance(4)
        checkFocus("夏夜的风 019")
        select("上一页")
        awaitUi("返回相邻批次") { "夏夜的风 185" in pageTexts() }
        advance(4)
        checkFocus("夏夜的风 189")
        select("全部歌曲")
    }

    // 持有真实 Room 写事务，确保第二首 OK 发生在首笔写入尚未完成时。
    private fun checkRapidEnqueue(app: Music2KtvApp) {
        select("全部歌曲")
        val database = MusicDatabase.create(app)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val blocked = CountDownLatch(1)
        val release = CompletableDeferred<Unit>()
        val transaction =
            scope.launch {
                database.withTransaction {
                    database.queueDao().count()
                    blocked.countDown()
                    release.await()
                }
            }
        try {
            check(blocked.await(5, TimeUnit.SECONDS))
            val vm = ViewModelProvider(activity, MainViewModel.Factory)[MainViewModel::class.java]
            val first = item("夏夜的风 010")
            check(first.config[SemanticsActions.RequestFocus].action?.invoke() == true)
            advance(3)
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            advance(2)
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            advance(2)
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            advance(2)
            check(vm.addingSongs.value == setOf(10L, 100L)) { "快速点两首被丢弃：${vm.addingSongs.value}" }
            release.complete(Unit)
            awaitUi("两首歌均完成写入") { vm.addingSongs.value.isEmpty() && vm.queue.value.size == 10 }
            var duplicate = false
            val song =
                runBlocking(Dispatchers.IO) {
                    app.container.library
                        .search("XYDF10")
                        .first()
                        .first { it.id == 10L }
                }
            vm.enqueue(song) { duplicate = true }
            awaitUi("队列同步前重复点歌要求确认") { duplicate }
            check(
                runBlocking(Dispatchers.IO) {
                    app.container.library
                        .queue()
                        .first()
                        .count { it.songId == 10L }
                } == 1,
            )
        } finally {
            release.complete(Unit)
            runBlocking { transaction.join() }
            scope.cancel()
            database.close()
        }
    }

    // 阻塞真实 Room 查询执行器，覆盖右移进入加载态、返回键盘继续输入、空态三种交接。
    private fun checkSearchLoadingFocus(app: Music2KtvApp) {
        select("首字母搜索")
        advance(8)
        val dialog = checkNotNull(ShadowDialog.getLatestDialog())
        val root = checkNotNull(dialog.window).decorView
        root.dispatchWindowFocusChanged(true)

        fun node(label: String) = checkNotNull(root.composeRoot()).semanticsOwner.unmergedRootSemanticsNode.findItem(label)

        fun draw() {
            advance(2)
            root.measure(
                View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            )
            root.layout(0, 0, 1920, 1080)
            root.draw(canvas)
        }

        fun focus(label: String) {
            check(checkNotNull(node(label)).config[SemanticsActions.RequestFocus].action?.invoke() == true)
            draw()
        }

        fun key(code: Int) {
            dialog.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            dialog.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
            draw()
        }

        fun focused(label: String) = node(label)?.config?.getOrNull(SemanticsProperties.Focused) == true

        fun awaitDialog(label: String) {
            repeat(100) {
                draw()
                if (node(label) != null) return
                Thread.sleep(10)
            }
            error("搜索状态未抵达：$label")
        }
        awaitDialog("夏夜的风 001")
        val field =
            app.container.javaClass
                .getDeclaredField("db")
                .apply { isAccessible = true }
        val database = field.get(app.container) as MusicDatabase
        try {
            for ((letter, result, returnToKeyboard) in listOf(
                Triple("X", "夏夜的风 001", false),
                Triple("Y", "夏夜的风 001", true),
                Triple("Z", "清空搜索", false),
            )) {
                val release = CountDownLatch(1)
                val ready = CountDownLatch(4)
                repeat(4) {
                    database.queryExecutor.execute {
                        ready.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                    }
                }
                try {
                    check(ready.await(5, TimeUnit.SECONDS))
                    focus(letter)
                    key(KeyEvent.KEYCODE_DPAD_CENTER)
                    awaitDialog("正在加载…")
                    focus("F")
                    key(KeyEvent.KEYCODE_DPAD_RIGHT)
                    check(focused("正在加载…")) { "键盘右移未进入加载态" }
                    if (returnToKeyboard) {
                        key(KeyEvent.KEYCODE_DPAD_LEFT)
                        focus(letter)
                    }
                    release.countDown()
                    awaitDialog(result)
                    repeat(8) { draw() }
                    check(focused(if (returnToKeyboard) letter else result)) { "搜索焦点交接错误：$letter" }
                } finally {
                    release.countDown()
                }
            }
        } finally {
            dialog.onBackPressed()
            advance(8)
        }
    }

    private fun checkScanWhileAway(app: Music2KtvApp) {
        app.container.preferences.animations(true)
        select("全部歌曲")
        val vm = ViewModelProvider(activity, MainViewModel.Factory)[MainViewModel::class.java]
        select("歌手")
        checkPage("选择歌手 · 20 位")
        select("文件夹")
        checkPage("选择文件夹 · 12 个")
        select("设置")
        // 让 WhileSubscribed 的 5 秒宽限期结束。只在测试应用自己的目录添加扫描源。
        main.idleFor(6, TimeUnit.SECONDS)
        val dir = File(app.cacheDir, "scan-test")
        check(dir.mkdir())
        File(dir, "AA - AA.mp3").writeBytes(ByteArray(512))
        StorageAccessShadow.granted = true
        try {
            val source = runBlocking(Dispatchers.IO) { app.container.sources.add("AA", SourceConfig.Local(dir.path)) }
            val scans = app.container.scans
            check(scans.scan(source))
            val state = runBlocking { withTimeout(10_000) { scans.states.first { it[source] !is ScanState.Running }[source] } }
            check(state is ScanState.Done && state.result.added == 1) { "扫描样例失败：$state" }
            advance(12)
            val inactiveCounts = listOf(vm.songCount.value, vm.artists.value.size, vm.folders.value.size)
            check(inactiveCounts == listOf(240, 20, 12)) { "离页后曲库仍刷新或未建立初始快照：$inactiveCounts" }
            check(vm.results.value.isEmpty())
            checkFocus("已开启")
            activity.onBackPressedDispatcher.onBackPressed()
            awaitUi("更新文件夹列表") { "AA / 根目录" in pageTexts() }
            advance(12)
            checkPage("选择文件夹 · 13 个", "AA / 根目录")
            checkFocus("AA / 根目录")
            select("歌手")
            awaitUi("更新歌手列表") { "选择歌手 · 21 位" in pageTexts() && vm.artists.value.any { it.name == "AA" } }
            select("全部歌曲")
            awaitUi("更新搜索结果") {
                "AA" in pageTexts() && vm.songCount.value == 241
            }
            check(vm.songCount.value == 241)
        } finally {
            StorageAccessShadow.granted = false
            dir.deleteRecursively()
        }
    }

    // 同一窗口切到触屏布局。用相同坐标做正反两次点击，避免未送达的事件被误判为拦截成功。
    private fun checkTouchThrough() {
        val vm = ViewModelProvider(activity, MainViewModel.Factory)[MainViewModel::class.java]
        vm.browseMode(BrowseMode.SEARCH)
        activity.setContent {
            CompositionLocalProvider(LocalIsTouch provides true) {
                Music2KtvTheme { AppShell(vm) }
            }
        }
        advance(25)
        val artist = item("歌手").boundsInWindow.center
        tap(item("设置").boundsInWindow.center)
        advance(25)
        checkPage("界面与背景动画", absent = "歌手")
        tap(artist)
        advance(4)
        check(vm.browse.value.mode == BrowseMode.SEARCH) { "点击设置页穿透到了点歌页" }
        activity.onBackPressedDispatcher.onBackPressed()
        advance(25)
        tap(artist)
        advance(4)
        check(vm.browse.value.mode == BrowseMode.ARTIST) { "点歌页未响应同位置触摸" }
    }

    private fun tap(point: Offset) {
        val down = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, point.x, point.y, 0)
            try {
                activity.dispatchTouchEvent(event)
            } finally {
                event.recycle()
            }
        }
    }

    private fun cycle(): List<Sample> = roundTrip("已点 8", "+ 继续点歌", mainAction = "+ 继续点歌") + roundTrip("设置", "界面与背景动画", mainAction = "已开启")

    private fun roundTrip(
        destination: String,
        target: String,
        mainAction: String,
    ): List<Sample> {
        // 保存真实布局节点，独立于无障碍标记验证退场；所有断言都在计时窗口外。
        val picker = item("首字母搜索").layoutInfo
        val enter = select(destination)
        checkPage(target, absent = "首字母搜索")
        check(!picker.isPlaced) { "退场的点歌页仍参与布局绘制" }
        checkFocus(mainAction)
        val back = select("点歌")
        checkPage("首字母搜索", "夏夜的风 001", absent = target)
        checkFocus("夏夜的风 001")
        return listOf(enter, back)
    }

    private fun item(label: String): SemanticsNode {
        val owner = checkNotNull(activity.window.decorView.composeRoot()).semanticsOwner
        return checkNotNull(owner.unmergedRootSemanticsNode.findItem(label)) { "没有可聚焦的操作：$label" }
    }

    private fun checkFocus(label: String) {
        val node = item(label)
        check(node.layoutInfo.isPlaced && node.config[SemanticsProperties.Focused]) { "主操作未聚焦：$label" }
    }

    private fun press(key: Int) {
        check(activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key)))
        val handled = activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
        if (key == KeyEvent.KEYCODE_DPAD_CENTER) check(handled)
    }

    private fun select(
        label: String,
        steps: Int = 25,
    ): Sample {
        if (label == "设置") {
            select("更多")
            val dialog = checkNotNull(ShadowDialog.getLatestDialog())
            val root = checkNotNull(dialog.window).decorView
            val owner = checkNotNull(root.composeRoot()).semanticsOwner
            val settings = checkNotNull(owner.unmergedRootSemanticsNode.findItem(label))
            check(settings.config[SemanticsActions.RequestFocus].action?.invoke() == true)
            advance(4)
            return advance(steps) {
                dialog.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER))
                dialog.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER))
            }
        }
        check(item(label).config[SemanticsActions.RequestFocus].action?.invoke() == true) { "无法聚焦：$label" }
        advance(12)
        checkFocus(label)
        val start = SystemClock.uptimeMillis()
        val sample = advance(steps) { press(KeyEvent.KEYCODE_DPAD_CENTER) }
        check(SystemClock.uptimeMillis() - start == steps * 16L) { "切页虚拟时钟偏离 ${steps * 16}ms" }
        return sample
    }

    // 每步用同一张位图驱动完整绘制。单列手工 draw，避免软件光栅化开销掩盖导航与布局的变化。
    private fun advance(
        steps: Int,
        onStart: () -> Unit = {},
    ): Sample {
        val decor = activity.window.decorView
        var ui = 0L
        var draw = 0L
        var peak = 0L
        repeat(steps) { index ->
            val start = mainCpuNanos()
            if (index == 0) onStart()
            main.idleFor(16, TimeUnit.MILLISECONDS)
            if (decor.isLayoutRequested) {
                decor.measure(
                    View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                )
                decor.layout(0, 0, 1920, 1080)
            }
            val beforeDraw = mainCpuNanos()
            ui += beforeDraw - start
            peak = maxOf(peak, beforeDraw - start)
            decor.draw(canvas)
            draw += mainCpuNanos() - beforeDraw
        }
        return Sample(ui, draw, peak)
    }

    private fun View.composeRoot(): ViewRootForTest? =
        when (this) {
            is ViewRootForTest -> this
            is ViewGroup -> (0 until childCount).firstNotNullOfOrNull { getChildAt(it).composeRoot() }
            else -> null
        }

    // Room 与分类聚合在后台线程运行，等待条件只用于计时窗口外的检查。
    private fun awaitUi(
        label: String,
        ready: () -> Boolean,
    ) {
        repeat(80) {
            if (ready()) return
            Thread.sleep(10)
            advance(1)
        }
        check(ready()) { "界面未就绪：$label" }
    }

    private fun pageTexts(): List<String> = checkNotNull(activity.window.decorView.composeRoot()).semanticsOwner.rootSemanticsNode.texts()

    private fun checkPage(
        vararg labels: String,
        absent: String? = null,
    ) {
        val texts = pageTexts()
        labels.forEach { label -> check(label in texts) { "未找到页面文本：$label" } }
        check(absent !in texts) { "退场页面仍存在：$absent" }
    }

    private fun SemanticsNode.findItem(label: String): SemanticsNode? {
        if (config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }) {
            var node: SemanticsNode? = this
            while (node != null) {
                if (SemanticsActions.RequestFocus in node.config) return node
                node = node.parent
            }
        }
        return children.firstNotNullOfOrNull { it.findItem(label) }
    }

    // 按实际放置状态判断，不允许 hideFromAccessibility 代替页面退场。
    private fun SemanticsNode.texts(): List<String> =
        if (layoutInfo.isPlaced) {
            config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + children.flatMap { it.texts() }
        } else {
            emptyList()
        }

    private fun List<Long>.format() = joinToString { String.format(Locale.ROOT, "%.3f", it / 1_000_000.0) }

    private fun List<Long>.report(label: String) {
        val sorted = sorted()
        val summary = listOf(sorted[size / 2], sorted.first(), sorted.last())
        println("$label 主线程 CPU ms ${format()} 中位/最小/最大 ${summary.format()}")
    }

    private fun seedLibrary(app: Music2KtvApp) =
        runBlocking(Dispatchers.IO) {
            val database = MusicDatabase.create(app)
            try {
                val local = SourceEntity(type = SourceType.LOCAL, name = "本地曲库", location = "/music", createdAt = 1)
                val source = database.sourceDao().insert(local)
                val songs =
                    (1L..240L).map { id ->
                        val title = "夏夜的风 ${id.toString().padStart(3, '0')}"
                        SongEntity(
                            id = id,
                            sourceId = source,
                            path = "专辑${id % 12}/$title.mp3",
                            size = 5_000_000,
                            modifiedMs = 1,
                            title = title,
                            artist = "歌手${id % 20}",
                            album = "专辑${id % 12}",
                            durationMs = 210_000,
                            format = "MP3",
                            titleInitials = "XYDF$id",
                            artistInitials = "GS${id % 20}",
                            hasLyrics = true,
                            coverOffset = null,
                            coverLength = null,
                            coverMime = null,
                            addedAt = id,
                        )
                    }
                database.songDao().upsert(songs)
                songs.take(8).forEach { database.queueDao().enqueue(it.id, null, it.id) }
            } finally {
                database.close()
            }
        }
}

// 默认未授权，只有独立扫描用例会临时开放测试应用的本地源。
@Implements(android.os.Environment::class)
class StorageAccessShadow : ShadowEnvironment() {
    companion object {
        var granted = false

        @Implementation
        @JvmStatic
        fun isExternalStorageManager() = granted
    }
}
