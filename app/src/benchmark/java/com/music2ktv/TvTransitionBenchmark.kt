package com.music2ktv

import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.music2ktv.data.db.MusicDatabase
import com.music2ktv.data.db.SongEntity
import com.music2ktv.data.db.SourceEntity
import com.music2ktv.data.db.SourceType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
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
import org.robolectric.shadows.ShadowEnvironment
import java.time.Duration
import java.util.Locale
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
            val decor = activity.window.decorView
            check(decor.width == 1920 && decor.height == 1080 && decor.resources.displayMetrics.densityDpi == 320)
            println(
                "主机 ${System.getProperty("os.name")} ${System.getProperty("os.version")} ${System.getProperty("os.arch")}，" +
                    "JVM ${System.getProperty("java.version")}，可见 CPU ${Runtime.getRuntime().availableProcessors()} 核，" +
                    "最大堆 ${Runtime.getRuntime().maxMemory() / 1024 / 1024} MiB",
            )
            println(
                "Android TV API 34，窗口 ${decor.width}×${decor.height}px @ ${decor.resources.displayMetrics.densityDpi}dpi；" +
                    "240 首样例曲，8 首队列，动画开启，预热 5 轮、统计 9 轮、400ms（25 步）采样窗口",
            )
            checkPage("输入歌名或歌手首字母", "已点 8 首", "夏夜的风 001")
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
    }

    private fun cycle(): List<Sample> =
        roundTrip("已点 8", "+ 继续点歌", mainAction = "+ 继续点歌") + roundTrip("设置", "界面与背景动画", mainAction = "已开启")

    private fun roundTrip(
        destination: String,
        target: String,
        mainAction: String,
    ): List<Sample> {
        val enter = navigate(destination)
        checkPage(target, absent = "首字母搜索")
        // 切换后的主操作应拿到焦点，而不是停留在侧栏（常见于切页后焦点未转移的回归）
        check(hasFocused(mainAction)) { "切页后主操作未聚焦：$mainAction" }
        val back = navigate("点歌")
        checkPage("首字母搜索", "夏夜的风 001", absent = target)
        // 返回点歌后焦点应回到搜索模式按钮（主操作），不是侧栏
        check(hasFocused("首字母")) { "返回点歌后搜索未聚焦" }
        return listOf(enter, back)
    }

    private fun navigate(label: String): Sample {
        val owner = checkNotNull(activity.window.decorView.composeRoot()).semanticsOwner

        fun item() = checkNotNull(owner.unmergedRootSemanticsNode.findNavItem(label)) { "没有可聚焦的导航项：$label" }

        check(item().config[SemanticsActions.RequestFocus].action?.invoke() == true) { "无法聚焦：$label" }
        advance(12)
        check(item().config[SemanticsProperties.Focused]) { "侧栏焦点丢失：$label" }
        val start = SystemClock.uptimeMillis()
        val sample =
            advance(25) {
                check(activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER)))
                check(activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER)))
            }
        check(SystemClock.uptimeMillis() - start == 400L) { "切页虚拟时钟偏离 400ms" }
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

    private fun checkPage(
        vararg labels: String,
        absent: String? = null,
    ) {
        val texts = checkNotNull(activity.window.decorView.composeRoot()).semanticsOwner.rootSemanticsNode.texts()
        labels.forEach { label -> check(label in texts) { "未找到页面文本：$label" } }
        check(absent !in texts) { "退场页面仍存在：$absent" }
    }

    private fun SemanticsNode.findNavItem(label: String): SemanticsNode? {
        if (config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }) {
            var node: SemanticsNode? = this
            while (node != null) {
                if (SemanticsActions.RequestFocus in node.config) return node
                node = node.parent
            }
        }
        return children.firstNotNullOfOrNull { it.findNavItem(label) }
    }

    // 常驻页面切走后只以 hideFromAccessibility 隐藏，文本仍留在语义树里：隐藏节点的整棵子树都不算可见。
    private fun SemanticsNode.texts(): List<String> =
        if (config.getOrNull(SemanticsProperties.HideFromAccessibility) != null) {
            emptyList()
        } else {
            config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + children.flatMap { it.texts() }
        }

    private fun hasFocused(label: String): Boolean {
        val root = checkNotNull(activity.window.decorView.composeRoot()).semanticsOwner.unmergedRootSemanticsNode
        return root.findFocusedByText(label) != null
    }

    // 焦点属性通常挂在文本的祖先按钮节点上，与 findNavItem 一样沿父链查找。
    private fun SemanticsNode.findFocusedByText(label: String): SemanticsNode? {
        if (config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }) {
            var node: SemanticsNode? = this
            while (node != null) {
                if (node.config.getOrNull(SemanticsProperties.Focused) == true) return node
                node = node.parent
            }
        }
        return children.firstNotNullOfOrNull { it.findFocusedByText(label) }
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

// 固定为未授予共享存储权限，避免宿主上的存储卷影响样例曲库。
@Implements(android.os.Environment::class)
class StorageAccessShadow : ShadowEnvironment() {
    companion object {
        @Implementation
        @JvmStatic
        fun isExternalStorageManager() = false
    }
}
