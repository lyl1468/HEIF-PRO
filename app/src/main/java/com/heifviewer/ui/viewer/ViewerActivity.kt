package com.heifviewer.ui.viewer

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ComponentName
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.animation.ArgbEvaluator
import android.app.Activity
import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Insets
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.media.MediaScannerConnection
import com.heifviewer.MotionPhoto
import android.net.Uri
import android.provider.MediaStore
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.SurfaceControl
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.heifviewer.Decoded
import com.heifviewer.HeifLoader
import com.heifviewer.HeifNative
import com.heifviewer.JpegImage
import com.heifviewer.R
import java.io.File
import java.util.concurrent.Executors
import com.heifviewer.ui.ADDED_SRC_MEDIA
import com.heifviewer.ui.Chip
import com.heifviewer.ui.ButtonKind
import com.heifviewer.ui.Curves
import com.heifviewer.ui.Favorites
import com.heifviewer.ui.Trash
import com.heifviewer.ui.ADDED_SRC_SELF
import com.heifviewer.ui.ADDED_SRC_STAT
import com.heifviewer.ui.ADDED_SRC_NONE
import com.heifviewer.ui.GridAnchor
import com.heifviewer.ui.Material
import com.heifviewer.ui.Motion
import com.heifviewer.ui.Palette
import com.heifviewer.ui.Press
import com.heifviewer.ui.PhotoLibrary
import com.heifviewer.ui.Theme
import com.heifviewer.ui.ThumbTier
import com.heifviewer.ui.dp
import com.heifviewer.ui.dpi
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 查看器编排层：解码、缓存、详情卡填充、HDR 切换、返回键。
 *
 * 手势与转场全部交给 [ViewerRoot]；这一层只回答"第几张照片、像素从哪来"。
 */
class ViewerActivity : Activity(), PhotoDeck.Provider, ViewerRoot.Host {

    companion object {
        /** 胶囊整块按下去胀 1.1（跟底栏那条同一个口径）；独立圆钮走全站 1.2 */
        private const val DOWN_SCALE = Press.DOWN_SCALE

        const val EXTRA_URIS = "uris"
        const val EXTRA_NAMES = "names"
        const val EXTRA_MOTION = "motion"
        const val EXTRA_ASPECTS = "aspects"
        const val EXTRA_INDEX = "index"
        /** 从回收站里点开预览：底部爱心 / 删除键收起来，详情卡上的爱心也一起藏 */
        const val EXTRA_TRASH_MODE = "trash_mode"
        const val EXTRA_RECTS = "rects"
        const val EXTRA_HDR = "hdr"
        /** 调试：程序化捏合退场（只有 debuggable 包会注册） */
        const val DEBUG_ACTION = "com.heifviewer.DEBUG_VIEWER"
        private const val VIDEO_STRIP_THUMB_DIM = 240
        /** 一次分享多选最多查看的张数，避免主线程逐张查文件名/宽高卡顿 */
        private const val MAX_EXTERNAL_SHARE = 100
        /** 滤镜另存副本的长边上限：原图 7008 缩到 4096，内存和画质折中 */
        private const val EXTRA_FULLSCREEN_SHARE = "com.heifviewer.extra.FULLSCREEN_SHARE"

        /** 系统"移入最近删除"授权回来的请求码 */

        /**
         * 照片清单改成"进程内直传"。
         *
         * 旧实现把整份 URI 表塞进 Intent：一个 DCIM 目录几千张索尼 HEIF，
         * URI 加起来轻松超过 400KB，越过去就是 TransactionTooLargeException
         * ——startActivity 那一刻直接崩，且照片越多越必崩（所以表现为"偶发闪退"）。
         * 两个 Activity 同进程，直接放静态槽位，Intent 里只留一个 index。
         */
        private class Stage(
            val uris: List<String>,
            val names: List<String>,
            val aspects: FloatArray,
            val rects: FloatArray,
            val index: Int,
            val added: LongArray,
            val addedSrc: IntArray,
            /** 实况照片的动态片段 URI（SAF content:// 或 file://），没有则空串 */
            val motion: List<String>
        )

        @Volatile
        private var stage: Stage? = null

        @Synchronized
        fun stagePayload(
            uris: List<String>,
            names: List<String>,
            aspects: FloatArray,
            rects: FloatArray,
            index: Int,
            added: LongArray,
            addedSrc: IntArray,
            motion: List<String>
        ) {
            stage = Stage(uris, names, aspects, rects, index, added, addedSrc, motion)
        }

        @Synchronized
        private fun takeStage(): Stage? = stage.also { stage = null }
    }

    private lateinit var root: ViewerRoot
    private var debugRx: BroadcastReceiver? = null
    private lateinit var scrim: View
    private lateinit var deck: PhotoDeck
    private lateinit var chip: com.heifviewer.ui.GlassShell
    private lateinit var chipLabel: TextView
    /** 视频页 HDR 状态标识（不可点，样式和照片那颗可点 HDR 药丸区分） */
    private lateinit var videoHdr: TextView
    /** 实况药丸：只在当前页真的带动态片段时出现，点一下播一遍 */
    private lateinit var chipLive: com.heifviewer.ui.GlassShell
    private lateinit var chipLiveIcon: android.widget.ImageView
    private lateinit var spinner: ProgressBar
    private lateinit var status: TextView
    private lateinit var sheet: DetailSheet
    private lateinit var chrome: ChromeOverlay
    private lateinit var strip: FilmstripBar
    private lateinit var heart: android.widget.ImageButton
    private lateinit var trash: com.heifviewer.ui.GlassShell
    private lateinit var trashIcon: android.widget.ImageView
    private lateinit var back: com.heifviewer.ui.GlassShell
    private lateinit var backIcon: android.widget.ImageView
    /** 回收站查看器专用：恢复 + 彻底删除两颗并排凑一组、水平居中（同图库多选工具条口径） */
    private lateinit var bottomGroup: LinearLayout
    private lateinit var info: android.widget.ImageButton
    /** 编辑（富士滤镜 demo）：紧挨在爱心右侧 */
    private lateinit var edit: android.widget.ImageButton
    private lateinit var actions: com.heifviewer.ui.GlassShell
    /** 分享：底栏最左那颗圆玻璃，点开「分享与整理」面板（加入精选集 + 分享到其他应用） */
    private lateinit var share: com.heifviewer.ui.GlassShell
    private lateinit var shareIcon: android.widget.ImageView
    private lateinit var deleteSheet: DeleteSheet
    /** 「移动到 / 复制到」的目录弹窗：和详情确认层同一种层，互斥出现 */
    private lateinit var moveSheet: com.heifviewer.ui.MoveSheet
    /** 底部唯一入口的「分享与整理」面板：复制/移动 + 精选集文件夹 + 其他文件夹 + 分享 */
    private lateinit var shareSheet: com.heifviewer.ui.ShareSheet
    private lateinit var shareMenu: com.heifviewer.ui.ShareActionMenu
    /** 导出 / 复制 / 移动的统一进度弹窗 */
    private lateinit var taskProgress: com.heifviewer.ui.TaskProgress
    @Volatile private var cancelRequested = false

    /** 回收站预览：这一轮只给"看"，不给收藏 / 删除 */
    /** 退场时顶 / 底浮层同一条淡出时长 */
    private val DISMISS_FADE_MS = 180L

    /** HEIF 补丁长边硬上限：1.5 比例下约 9MP，F16 72MB，够 4K 屏用又不至于赌 OOM */
    private val HEIF_DETAIL_MAX = 3674

    // ---------------------------------------------------------------- 视频 / 实况

    /** 视频页的海报帧（按页缓存；页面滚出去也不释放，量很小，一张屏幕大小） */
    private val videoPosters = HashMap<Int, Bitmap>()
    private val videoPosterWorker = Executors.newSingleThreadExecutor { r -> Thread(r, "video-poster") }

    /** 视频页正中间那颗播放键：只有当前页是视频才出现 */

    // ---- 查看器内原地视频播放 ----
    private lateinit var videoUi: VideoControlsView
    /** 视频专用播放层：默认层级（在窗口之下挖洞直出），控件/浮层都画在它上面 */
    private var videoLayer: MotionPlayer? = null
    private var videoCurtain: VideoCurtainView? = null
    private var videoActive = false
    private var videoPlaying = false
    private var videoEnded = false
    private var videoMuted = false
    private var videoPage = -1
    private var videoUri: Uri? = null
    private var videoScrubbing = false
    private var videoWasPlayingBeforeScrub = false
    private var lastScrubSeekAt = 0L
    private var videoFollowing = false
    private var videoGeometryDirty = true
    private var resumedOnce = false
    /** 翻页落定后待自动起播的视频页：翻页吸附动画期间 shift 还不为 0，等它归零再起播 */
    private var pendingAutoPlayVideo = -1
    private val videoLastPhoto = RectF()
    private val videoPhotoTmp = RectF()
    private var insetTopPx = 0
    private var insetBottomPx = 0
    private val videoPosterInFlight = HashSet<Int>()

    /** 实况照片的动态片段 URI：图库扫盘时已经配好对，按页直取（以前靠 File(uri.path) 反推，SAF 下必败） */
    private val motions = ArrayList<String>()
    /** 手指还按着（内嵌实况抠视频是异步的，回来时得确认还没抬手） */
    private var livePressed = false
    /** 由药丸按钮起播（点一下就放，不靠按住）：和 [livePressed] 是同一件事的两条来路 */
    private var liveTapped = false
    /** 实况这一层此刻该不该给用户看：按住 或 按钮起播，二者等效 */
    private val liveActive: Boolean get() = livePressed || liveTapped
    /** 上一次 HDR/SDR 换档的时刻（判断"这次垫图要不要跳过"） */
    private var hdrSwitchAt = 0L
    /** 兜底缓存：名单没带 motion（进程重建 / 旧入口）时现查 */
    private val motionCache = HashMap<Int, String>()
    private var motionLayer: MotionPlayer? = null
    /** 按下时的那一页（抬手要把它的微放大收回来，不能认"当前页"——可能已经翻走了） */
    private var liveSurface: PhotoSurface? = null
    /** 按下微放大的动画：抬手、切页都要能随时掐断 */
    private var pulseAnim: ValueAnimator? = null

    private val trashMode by lazy { intent.getBooleanExtra(EXTRA_TRASH_MODE, false) }

    /** 确认层这一次要办的是哪件事：决定文案、确认按钮颜色、以及按下之后跑哪条 */
    private enum class ConfirmKind { DELETE, PURGE, RESTORE }
    private var confirmKind = ConfirmKind.DELETE

    private val uris = ArrayList<Uri>()
    private val names = ArrayList<String>()
    /** 添加时间：相册扫盘时算好的那份，和排序用的是同一个数 */
    private var addedAt = LongArray(0)
    /** 每个 addedAt 是哪一档给的（媒体库 / 文件系统 / 本应用账本），跟着详情卡一起显示 */
    private var addedSrc = IntArray(0)
    /** 兜底：名单没带过来（进程重建）时现查，一张只查一次 */
    private val addedMemo = HashMap<String, Long>()
    private var aspects = FloatArray(0)
    private var srcRects = FloatArray(0)
    private var index = 0
    /** 文件管理器等外部 App 通过 ACTION_VIEW 打开单张图片：只读临时会话 */
    private var externalMode = false

    private var useHdr = true
    private var hdrSupported = false
    private var peak = 4.6f

    private var chromeVisible = false
    private var windowOpaque = false
    /** 系统 dimen 读出来的状态栏高度，只读一次 */
    private var fallbackBar = 0
    private var chromeTimer: Runnable? = null
    /** 沉浸模式：纯黑、零 UI。大图模式 = 主题底 + 顶栏 + 底部缩略条 */
    private var immersive = false
    private var stripShown = false
    private var scrimColor = 0

    private val meta = HashMap<String, Array<String>>()
    private val metaAttempts = HashMap<String, Int>()
    /** 已经发出、还没回来的全尺寸请求：避免 bindPage 与 onPageSettled 对同一页重复排队 */
    private val fullInFlight = HashSet<Int>()
    /** 每页补丁请求的代号：只有最后发出的那一次允许落屏 */
    private val detailGen = HashMap<Int, Int>()
    /** 上一张落位的页码，用来判断这次是往哪个方向翻的（决定预取哪一侧） */
    private var prevIndex = -1
    /** 拖拽过程中已经为哪一页发过预取，避免同一个方向的每一帧重复发 */
    private var dragPrefetchFor = -1

    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private var viewerHiRate = false
    private var viewerHiModeId = 0
    private var viewerHiRefresh = 120f
    private var viewerLastBoostAt = 0L
    private val viewerRateOff = Runnable { setViewerRate(false) }

    private val progressCheck = Runnable {
        val bmp = deck.currentSurface()?.displayBitmap()
        spinner.visibility = if (bmp == null) View.VISIBLE else View.GONE
    }

    // ------------------------------------------------------------------ 生命周期

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences("viewer", MODE_PRIVATE)
        com.heifviewer.ui.Theme.attach(this, prefs)
        if (relaunchSharedFullscreenIfNeeded()) return

        // 屏幕能力走首次安装时的统一检查（DeviceScreen），不支持 HDR 的设备默认按 SDR 播放
        hdrSupported = com.heifviewer.DeviceScreen.hdrSupported(this)
        useHdr = intent.getBooleanExtra(EXTRA_HDR, true) && hdrSupported
        peak = HeifLoader.hdrPeak(this)
        applyColorMode()
        requestHighFrameRate()

        runCatching {
            val dir = java.io.File(cacheDir, "tiles").apply { mkdirs() }
            HeifNative.setTileCacheDir(dir.absolutePath)
        }

        setContentView(R.layout.activity_viewer)
        root = findViewById(R.id.root)
        scrim = findViewById(R.id.scrim)
        deck = findViewById(R.id.deck)
        chip = findViewById(R.id.chip)
        chipLabel = findViewById(R.id.chip_text)
        videoHdr = findViewById(R.id.video_hdr)
        chipLive = findViewById(R.id.chip_live)
        chipLiveIcon = findViewById(R.id.chip_live_icon)
        chrome = findViewById(R.id.chrome)
        spinner = findViewById(R.id.spinner)
        status = findViewById(R.id.status)
        sheet = findViewById(R.id.sheet)
        strip = findViewById(R.id.strip)
        heart = findViewById(R.id.heart)
        trash = findViewById(R.id.trash)
        trashIcon = findViewById(R.id.trash_icon)
        back = findViewById(R.id.back)
        backIcon = findViewById(R.id.back_icon)
        info = findViewById(R.id.info)
        edit = findViewById(R.id.edit)
        actions = findViewById(R.id.actions)
        share = findViewById(R.id.share)
        shareIcon = findViewById(R.id.share_icon)
        // 回收站专用居中组容器；普通模式下整组 GONE，actions/trash 仍直接挂在 root 上左右分置
        val density = resources.displayMetrics.density
        bottomGroup = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        root.addView(
            bottomGroup,
            FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT, (48 * density).toInt(),
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = (14 * density).toInt() }
        )
        // 底部三块按 48dp 底栏档放大 1.10；顶栏返回按 36dp 小按钮档放大 1.10。
        // HDR 药丸的触摸被 ViewerRoot 整串收走（子 View 拿不到事件），它的回弹在根层喂，这里不挂。
        // 工具胶囊与垃圾桶是真按钮（根层放行），按在图标上、胀的是整颗壳。
        Press.attach(info, actions, ButtonKind.BOTTOM_NAV)
        Press.attach(heart, actions, ButtonKind.BOTTOM_NAV)
        Press.attach(edit, actions, ButtonKind.BOTTOM_NAV)
        Press.attach(trash, ButtonKind.BOTTOM_NAV)
        Press.attach(share, ButtonKind.BOTTOM_NAV)
        Press.attach(back, ButtonKind.SMALL)
        Favorites.attach(this)
        Trash.attach(this)

        // 背景、状态文字、转圈着色跟随主题；照片层与解码不受影响
        scrim.setBackgroundColor(Palette.BG)
        status.setTextColor(Palette.TEXT_DIM)
        spinner.indeterminateTintList =
            android.content.res.ColorStateList.valueOf(Theme.palette.icon)

        readIntent().let { ok -> if (!ok) { finish(); return } }
        styleChip()
        updateChip()
        // 关键是 edge-to-edge：内容始终铺满整屏，系统栏只是浮在上面。
        // 否则单击显示/隐藏状态栏会改变 decor 内容区高度 -> deck 尺寸变 -> 图片重新居中，
        // 用户看到的就是"单击一下图跳一下"。
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = window.decorView.systemUiVisibility or
                (View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
        }
        // 关键：**窗口自己要占满整块屏幕**，不能"给状态栏让出一截"。
        // 这个窗口是半透明的（退场要看见背后的网格），系统会把它当成面板类窗口，
        // 主动从状态栏下沿开始摆；于是窗口被整体推下去几十像素、底部又伸出屏幕。
        // 表现就是：全屏观看时屏幕最上面留一条不属于我们窗口的黑边，把照片切掉一条。
        // FLAG_LAYOUT_IN_SCREEN 明确告诉系统"我就是要铺满整屏"，与系统栏显隐无关。
        @Suppress("DEPRECATION")
        window.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN)
        if (Build.VERSION.SDK_INT >= 28) {
            // 刘海/挖孔也不许把窗口往下顶
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
        applyInsets()
        applyFrameRate()

        if (trashMode || externalMode) {
            // 回收站：收藏收起来，左下的胶囊换成「恢复」，右下垃圾桶改成彻底删除。
            // 外部文件管理器打开：只有临时读权限，不提供收藏 / 加入文件夹 / 删除这些写操作。
            sheet.favVisible = false
            heart.visibility = View.GONE
            edit.visibility = View.GONE
            if (trashMode) {
                share.visibility = View.GONE
                info.setImageResource(R.drawable.ic_restore)
                info.contentDescription = "恢复"
                info.setColorFilter(Theme.palette.icon, PorterDuff.Mode.SRC_IN)
            } else {
                // 外部单张只读查看：不留底部操作，避免不可见的点击区误触
                trash.visibility = View.GONE
                share.visibility = View.GONE
                actions.visibility = View.GONE
            }
        }
        root.host = this
        root.scrim = scrim
        root.deck = deck
        root.sheet = sheet
        root.chip = chip
        root.videoHdr = videoHdr
        root.liveChip = chipLive
        root.chrome = chrome
        root.strip = strip
        root.heart = heart

        styleVideoTheme()
        setupVideoUi()

        val h = resources.displayMetrics.heightPixels.toFloat()
        sheet.configure(full = h * 0.80f, peek = h * 0.42f)
        sheet.onOffsetChanged = { updateStripVisibility() }
        // 正文惯性滚动可能持续超过 800ms：每帧续一次高刷投票，松手后静止再自动回落
        sheet.onMotionActive = { boostViewerRate() }
        sheet.setOffset(0f)
        // 卡片间距必须和照片间距同源，否则翻页落位那一下卡片会横跳一截
        deck.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            sheet.setStride(deck.stride)
        }

        deck.setIndex(index, notify = false)
        deck.provider = this
        deck.alpha = 0f
        scrim.alpha = 0f

        // 查看器里的 HDR 药丸由 ViewerRoot 统一判定点击
        chip.setOnClickListener(null)
        // 视频 HDR 标识纯展示：吞掉点击但不做任何事（别让点它触发起播/显隐控件）
        videoHdr.setOnClickListener { }

        if (uris.isEmpty()) {
            status.text = "没有可显示的照片"
            status.visibility = View.VISIBLE
            return
        }

        setupBack()
        setSystemBarsVisible(false)
        if (externalMode) {
            // 外部打开时窗口背后是文件管理器，没有图库网格可垫：直接落在主题底上，不放透明淡入
            setWindowOpaque(true)
            scrim.alpha = 1f
            deck.alpha = 1f
            root.post { maybeAutoPlayVideo(index) }
        } else {
            deck.post {
                root.playOpening(
                    sourceRect(index), aspects.getOrNull(index) ?: 1.5f, sourceCrop(index)
                ) {
                    // 打开动画收尾后把窗口底换成不透明黑：万一某些机器显示系统栏时
                    // 真把窗口吃掉一截（照片被裁掉的那条边），露出来的是黑，而不是背后的网格。
                    // 打开动画期间必须保持透明，照片才是从网格里长出来的。
                    setWindowOpaque(true)
                    // 直接打开的是视频页：入场收尾后自动起播（和翻到视频页一致）
                    root.post { maybeAutoPlayVideo(index) }
                }
            }
        }
        scheduleProgressCheck()
        loadMeta(index)
        syncSheet()
        setupStrip()
        heart.setOnClickListener { toggleFav() }
        updateHeart()
        setupActions()
        setupTrash()
        setupBackButton()
        applyBottomGroup()
        applyMode(false)
    }

    /**
     * 旋转 / 折叠展开 / 分屏：**不重建**，就地按新视口重排。
     *
     * 照片层与翻页层的几何都在自己的 `onSizeChanged` 里按新宽度重算（保持"屏幕中心还是同一块原图"），
     * 这里只补两件不跟布局走的东西：
     *  1) 详情卡的三档高度是按屏高算的常量，得按新屏高重配一次；
     *  2) 系统栏方位变了（横屏导航条在侧边），重新派发一次 inset。
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (com.heifviewer.ui.Theme.refreshSystem(this)) {
            if (::chipLiveIcon.isInitialized) {
                chipLiveIcon.setColorFilter(Theme.palette.icon, PorterDuff.Mode.SRC_IN)
            }
            if (::backIcon.isInitialized) {
                backIcon.setColorFilter(Theme.palette.icon, PorterDuff.Mode.SRC_IN)
            }
            if (::info.isInitialized) info.setColorFilter(Theme.palette.icon, PorterDuff.Mode.SRC_IN)
            if (::edit.isInitialized) edit.setColorFilter(Theme.palette.icon, PorterDuff.Mode.SRC_IN)
            if (::shareIcon.isInitialized) shareIcon.setColorFilter(Theme.palette.icon, PorterDuff.Mode.SRC_IN)
            if (::trashIcon.isInitialized) trashIcon.setColorFilter(Theme.palette.icon, PorterDuff.Mode.SRC_IN)
            if (::chipLabel.isInitialized) chipLabel.setTextColor(if (Theme.isDark) Color.WHITE else Palette.TEXT)
            if (::videoUi.isInitialized) videoUi.refreshTheme()
            if (::videoHdr.isInitialized) styleVideoTheme()
            if (::back.isInitialized) back.refreshTheme()
            if (::actions.isInitialized) actions.refreshTheme()
            if (::share.isInitialized) share.refreshTheme()
            if (::trash.isInitialized) trash.refreshTheme()
            if (::chip.isInitialized) chip.refreshTheme()
            if (::chipLive.isInitialized) chipLive.refreshTheme()
            if (::filterSheet.isInitialized) filterSheet.refreshTheme()
            if (::editSheet.isInitialized) editSheet.refreshTheme()
            if (videoActive) {
                applyVideoBackdrop(!chromeVisible, animate = false)
            } else if (::scrim.isInitialized) {
                // 查看器整屏底色跟着新主题走；沉浸态仍是纯黑
                val bg = if (immersive) Color.BLACK else Palette.BG
                scrimColor = bg
                scrim.setBackgroundColor(bg)
                if (windowOpaque) window.setBackgroundDrawable(ColorDrawable(bg))
                if (::chrome.isInitialized) setSystemBarsVisible(chromeVisible)
            }
        }
        if (!::sheet.isInitialized) return
        val h = resources.displayMetrics.heightPixels.toFloat()
        sheet.configure(full = h * 0.80f, peek = h * 0.42f)
        videoGeometryDirty = true
        if (::root.isInitialized) root.requestApplyInsets()
    }

    override fun onResume() {
        super.onResume()
        resumedOnce = true
    }

    override fun onPause() {
        resumedOnce = false
        pendingAutoPlayVideo = -1
        // 切后台/来电：实况必须停，手指也早就没了 —— 锁一起放掉，别把"等抬手"带回来
        if (::root.isInitialized) root.dropLiveLock()
        // 按钮起播的那一份切后台也要收：回来时不该还停在一半画面上
        if (::chipLive.isInitialized) stopLiveTap()
        // 视频切后台：暂停在当前帧，控件常显；回来点播放继续
        if (videoActive && videoPlaying) {
            videoPlaying = false
            videoLayer?.pause(fadeMs = 0L)
            stopVideoTicker()
            videoUi.setPlaying(false, videoEnded)
            showVideoChrome(autoHide = false)
        }
        super.onPause()
    }

    override fun onStop() {
        // 离开页面后 Surface 会被销毁：回退到海报帧，回来可以重新起播
        if (videoActive) stopVideoPlayback(restoreUi = true)
        main.removeCallbacks(viewerRateOff)
        setViewerRate(false)
        super.onStop()
    }

    override fun onDestroy() {
        stopVideoFollow()
        if (videoActive) stopVideoPlayback(restoreUi = false)
        debugRx?.let { runCatching { unregisterReceiver(it) } }
        main.removeCallbacksAndMessages(null)
        HeifLoader.prefetchPaused = false
        HeifLoader.dropCompanion()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // singleTop 复用同一个查看器时，另一张外部图片进来要整套按新 URI 重新初始化
        val hasShare = intent.action == Intent.ACTION_SEND || intent.action == Intent.ACTION_SEND_MULTIPLE
        if (intent.action == Intent.ACTION_VIEW && (intent.data != null || intent.clipData != null) ||
            (hasShare && (intent.extras?.get(Intent.EXTRA_STREAM) != null || intent.clipData != null))
        ) {
            setIntent(intent)
            recreate()
        }
    }

    /**
     * ColorOS / realme UI 开启「浮窗分享」时，分享目标会被系统放进小窗。
     * 这种浮窗的任务虽然写着 fullscreen，但窗口 bounds 宽高都明显小于整屏。
     * 查看器需要全屏：把原分享 Intent 连同 ClipData 读权限交给新任务里的自己，再关掉小窗这一次。
     */
    private fun relaunchSharedFullscreenIfNeeded(): Boolean {
        val action = intent.action
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return false
        if (intent.getBooleanExtra(EXTRA_FULLSCREEN_SHARE, false)) return false
        val wm = windowManager
        val cur = wm.currentWindowMetrics.bounds
        val max = wm.maximumWindowMetrics.bounds
        if (cur.width() >= max.width() * 0.9f && cur.height() >= max.height() * 0.9f) return false
        val shared = incomingSharedUris()
        if (shared.isEmpty()) return false
        val clip = ClipData.newRawUri("", shared[0])
        for (i in 1 until shared.size) clip.addItem(ClipData.Item(shared[i]))
        val relaunch = Intent(intent).apply {
            component = ComponentName(this@ViewerActivity, ViewerActivity::class.java)
            if (shared.size == 1) {
                setAction(Intent.ACTION_VIEW)
                setData(shared[0])
            }
            clipData = clip
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            putExtra(EXTRA_FULLSCREEN_SHARE, true)
        }
        finish()
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            applicationContext.startActivity(relaunch)
        }, 160)
        return true
    }

    private fun readIntent(): Boolean {
        // 外部文件管理器点图片：只接受单张本地/内容 URI，进来是只读查看。
        // 不能走进程内槽位，也不能经过一个马上 finish 的中转 Activity —— 临时读权限会跟着失效。
        if (intent.action == Intent.ACTION_VIEW) {
            val data = intent.data
                ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
            if (data != null) {
                val name = externalDisplayName(data)
                if (!isSupportedExternal(data, name)) {
                    Toast.makeText(this, "暂不支持此图片格式", Toast.LENGTH_SHORT).show()
                    return false
                }
                externalMode = true
                uris.add(data)
                names.add(name)
                aspects = floatArrayOf(PhotoLibrary.aspectOf(this, data))
                addedAt = longArrayOf(PhotoLibrary.addedMillis(this, data))
                addedSrc = intArrayOf(ADDED_SRC_NONE)
                index = 0
                return true
            }
        }
        // 文件管理器里「分享」图片：ACTION_SEND 单张 / ACTION_SEND_MULTIPLE 多张。
        // 同样是临时读权限，直接由 ViewerActivity 接收，走只读查看。
        if (intent.action == Intent.ACTION_SEND || intent.action == Intent.ACTION_SEND_MULTIPLE) {
            val incoming = incomingSharedUris()
            val accepted = ArrayList<Uri>()
            val acceptedNames = ArrayList<String>()
            var ignored = 0
            var truncated = false
            for (u in incoming) {
                if (u.scheme != "content" && u.scheme != "file") {
                    ignored++
                    continue
                }
                val name = externalDisplayName(u)
                if (!isSupportedExternal(u, name)) {
                    ignored++
                    continue
                }
                if (accepted.size >= MAX_EXTERNAL_SHARE) {
                    truncated = true
                    continue
                }
                accepted.add(u)
                acceptedNames.add(name)
            }
            if (accepted.isEmpty()) {
                Toast.makeText(this, "暂不支持此图片格式", Toast.LENGTH_SHORT).show()
                return false
            }
            if (truncated) {
                Toast.makeText(this, "一次最多查看 $MAX_EXTERNAL_SHARE 张", Toast.LENGTH_SHORT).show()
            } else if (ignored > 0) {
                Toast.makeText(this, "已忽略 $ignored 个不支持的图片", Toast.LENGTH_SHORT).show()
            }
            externalMode = true
            uris.addAll(accepted)
            names.addAll(acceptedNames)
            aspects = FloatArray(accepted.size) { 1.5f }
            aspects[0] = PhotoLibrary.aspectOf(this, accepted[0])
            if (accepted.size > 1) {
                // 其余图片后台补真实宽高，首屏不阻塞；翻到下一页前通常已经补上
                val app = applicationContext
                Thread {
                    for (j in 1 until accepted.size) {
                        val a = PhotoLibrary.aspectOf(app, accepted[j])
                        if (a > 0f) main.post { if (!isFinishing && !isDestroyed) aspects[j] = a }
                    }
                }.apply {
                    isDaemon = true
                    name = "share-aspect"
                    start()
                }
            }
            addedAt = LongArray(accepted.size) { 0L }
            addedSrc = IntArray(accepted.size) { ADDED_SRC_NONE }
            index = 0
            return true
        }
        // 优先用进程内槽位（列表可能上千条，不能走 Binder）；取不到再回落到 Intent，
        // 这样"进程被回收后重建"这种边角情况还能靠小列表恢复正常。
        val st = takeStage()
        val rawUris = st?.uris ?: intent.getStringArrayListExtra(EXTRA_URIS).orEmpty()
        rawUris.forEach { s ->
            runCatching { Uri.parse(s) }.getOrNull()?.let { uris.add(it) }
        }
        val rawNames = st?.names ?: intent.getStringArrayListExtra(EXTRA_NAMES).orEmpty()
        names.addAll(rawNames)
        aspects = st?.aspects ?: intent.getFloatArrayExtra(EXTRA_ASPECTS) ?: FloatArray(uris.size) { 1.5f }
        srcRects = st?.rects ?: intent.getFloatArrayExtra(EXTRA_RECTS) ?: FloatArray(0)
        addedAt = st?.added ?: LongArray(0)
        addedSrc = st?.addedSrc ?: IntArray(0)
        motions.clear()
        motions.addAll(st?.motion ?: intent.getStringArrayListExtra(EXTRA_MOTION).orEmpty())
        index = (st?.index ?: intent.getIntExtra(EXTRA_INDEX, 0)).coerceIn(0, max(0, uris.lastIndex))
        // 一张都没有（槽位丢了、Intent 也没带）时不要硬着头皮进查看器
        return uris.isNotEmpty()
    }

    private fun incomingSharedUris(): List<Uri> {
        val out = LinkedHashSet<Uri>()
        val extra = intent.extras?.get(Intent.EXTRA_STREAM)
        when (intent.action) {
            Intent.ACTION_SEND -> (extra as? Uri)?.let(out::add)
            Intent.ACTION_SEND_MULTIPLE -> when (extra) {
                is Uri -> out.add(extra)
                is Array<*> -> extra.forEach { if (it is Uri) out.add(it) }
                is Iterable<*> -> extra.forEach { if (it is Uri) out.add(it) }
            }
        }
        intent.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let(out::add)
        }
        return out.toList()
    }

    private fun externalDisplayName(uri: Uri): String {
        val queried = runCatching {
            contentResolver.query(
                uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()?.trim()
        if (!queried.isNullOrEmpty()) return queried
        val seg = runCatching { Uri.decode(uri.lastPathSegment.orEmpty()) }.getOrDefault("")
        val tail = seg.substringAfterLast('/').substringAfterLast(':')
        return tail.ifEmpty { "照片" }
    }

    private fun isSupportedExternal(uri: Uri, name: String): Boolean {
        if (uri.scheme != "content" && uri.scheme != "file") return false
        val n = name.lowercase()
        if (n.endsWith(".hif") || n.endsWith(".heic") || n.endsWith(".heif") ||
            n.endsWith(".jpg") || n.endsWith(".jpeg")
        ) return true
        val mime = runCatching { contentResolver.getType(uri) }.getOrNull()?.lowercase().orEmpty()
        return mime == "image/jpeg" || mime == "image/jpg" || mime == "image/heic" ||
            mime == "image/heif" || mime == "image/hif"
    }

    // ------------------------------------------------------------------ 外观

    private fun styleChip() {
        // 和底栏同一套玻璃：真高斯模糊 + 染色 + 整圈发丝边，只是背后压的是这张照片。
        // 圆角由 ViewerGlass 按高度算（48 → 24），这里不再写数字。
        bindViewerGlass(chip)
        // 实况圆钮同一颗玻璃、同一道发丝边，只是背后压的也是这张照片
        bindViewerGlass(chipLive)
        chipLiveIcon.setColorFilter(Theme.palette.icon, PorterDuff.Mode.SRC_IN)
        styleVideoTheme()
    }

    /** 视频专属控件（HDR 标识）跟着深浅模式换肤 */
    private fun styleVideoTheme() {
        val dark = Theme.isDark
        videoHdr.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(14f)
            setColor(if (dark) 0x66000000 else 0x14000000)
            setStroke(dp(1f).toInt().coerceAtLeast(1), if (dark) 0x33FFFFFF else 0x1F000000)
        }
        videoHdr.setTextColor(if (dark) 0xE6FFFFFF.toInt() else 0xFF1C1C1E.toInt())
    }

    /** 视频浮层底色：控件展开 = 主题底（浅色白 / 深色黑）；沉浸（控件收起）= 纯黑 */
    private fun applyVideoBackdrop(immersive: Boolean, animate: Boolean) {
        val bg = if (immersive) Color.BLACK else Palette.BG
        if (animate) animateScrimTo(bg) else {
            scrimColor = bg
            scrim.setBackgroundColor(bg)
        }
        if (windowOpaque) window.setBackgroundDrawable(ColorDrawable(bg))
    }

    /**
     * 这张照片本身有没有 HDR 内容 —— 判据只认**编码侧的事实**，不看当前是哪一档。
     *
     * 三种才算：JPEG 带增益图（DJI Ultra HDR，`transfer` 被写成 "Ultra HDR"）、
     * HLG（索尼 HIF、苹果 10bit HDR HEIC）、PQ。
     * 8bit 的普通 JPG / 手机直出的 SDR .heic 一个都不占，开了 HDR 也没有任何东西可还原 ——
     * 那就干脆不给这颗药丸，省得点下去只是把画面换一种糊法。
     */
    private fun photoHasHdr(info: com.heifviewer.HeifInfo?): Boolean {
        info ?: return false
        if (info.hasGainMap) return true
        return when (info.transfer) {
            "Ultra HDR", "HLG", "PQ" -> true
            else -> false
        }
    }

    private fun updateChip() {
        val cur = uris.getOrNull(index)
        if (cur != null && isVideoAt(index)) {
            // 视频页：照片那颗可点 HDR 药丸收起，只显示不可点的 HDR 状态标识
            chip.animate().cancel()
            chip.visibility = View.GONE
            chip.alpha = 0f
            chip.isEnabled = false
            if (VideoMeta.isHdr(cur)) {
                if (videoHdr.visibility != View.VISIBLE) {
                    videoHdr.visibility = View.VISIBLE
                    videoHdr.alpha = 0f
                }
                if (videoHdr.alpha < 1f) {
                    videoHdr.animate().cancel()
                    videoHdr.animate().alpha(1f).setDuration(150L).start()
                }
            } else {
                videoHdr.animate().cancel()
                videoHdr.visibility = View.GONE
                videoHdr.alpha = 0f
            }
            return
        }
        videoHdr.animate().cancel()
        videoHdr.visibility = View.GONE
        videoHdr.alpha = 0f
        // 没有 HDR 内容的照片：这颗药丸整个不出现。
        // 以前是"常显 + 置灰 0.35"，非 HDR 照片上也杵着一颗点不动的 HDR ——
        // 用户第一反应就是"这功能坏了"。
        val hasHdr = photoHasHdr(deck.currentSurface()?.imageInfo)
        if (!hasHdr) {
            chip.animate().cancel()
            chip.visibility = View.GONE
            // alpha 归零，下一次出现才能从 0 淡上来（不然留着 1，重新出现就是"啪"一下）
            chip.alpha = 0f
            chip.isEnabled = false
            return
        }
        chip.visibility = View.VISIBLE
        // 壳只有一颗（Chip.glass），这里只管字色和"当前是哪一档"：
        // HDR 是实心亮字，SDR 收一档暗字，不改壳 —— 壳一旦跟着档位变色，两颗药丸就不像一家人了
        chipLabel.setTextColor(if (Theme.isDark) Color.WHITE else Palette.TEXT)
        chipLabel.text = if (useHdr) "HDR" else "SDR"
        // 不支持 HDR 的屏幕：药丸仍可点（点击只 toast 说明原因），不置灰禁用
        val target = if (useHdr) 1f else 0.72f
        chip.isEnabled = true
        // 它比照片晚到（要等底图解出来才知道是哪一档），所以不能硬切进来，淡一下
        if (chip.alpha != target) {
            chip.animate().cancel()
            chip.animate().alpha(target).setDuration(150L).start()
        }
    }

    // ------------------------------------------------------------------ 实况药丸

    /** 这一页能不能"点一下就播"：视频页走播放器，不算实况 */
    private fun livePlayableAt(i: Int): Boolean =
        i in uris.indices && !isVideoAt(i) && motionOf(i) != null

    /**
     * 实况药丸跟"这一页是什么"走。
     *
     * 和 HDR 药丸完全解耦：一颗看编码侧有没有 HDR，一颗看名单里有没有动态片段，
     * 两个条件各自成立——所以"又有 HDR 又有实况"时两颗同时在场，谁也不挤谁。
     */
    private fun updateLiveChip() {
        if (!::chipLive.isInitialized) return
        if (!livePlayableAt(index)) {
            chipLive.animate().cancel()
            chipLive.visibility = View.GONE
            chipLive.alpha = 0f
            // 正在靠按钮播，但这一页已经不是实况了（翻页 / 退到别的图）：收干净
            if (liveTapped) stopLiveTap()
            return
        }
        val target = if (liveTapped) 1f else 0.72f
        if (chipLive.visibility != View.VISIBLE) {
            // 和 HDR 药丸一样淡进来，不硬切
            chipLive.visibility = View.VISIBLE
            chipLive.alpha = 0f
            chipLive.animate().alpha(target).setDuration(150L).start()
            return
        }
        if (chipLive.alpha != target) {
            chipLive.animate().cancel()
            chipLive.animate().alpha(target).setDuration(150L).start()
        }
    }

    /** 待播 0.72 暗一档、播放中实心亮字：和 HDR 的 SDR/HDR 两态同一套视觉语言 */
    private fun setLiveChipState(playing: Boolean) {
        if (!::chipLive.isInitialized) return
        if (chipLive.visibility != View.VISIBLE) return
        chipLive.animate().cancel()
        chipLive.animate().alpha(if (playing) 1f else 0.72f).setDuration(150L).start()
    }

    /** 点了实况药丸：没在放就放一遍，正在放就收回静帧 */
    override fun onLiveChipTap() {
        if (liveTapped) {
            stopLiveTap()
            return
        }
        // 正按着看的那一份交给抬手逻辑收，按钮不掺和
        if (livePressed || !livePlayableAt(index)) return
        liveTapped = true
        setLiveChipState(true)
        // 播的这一两秒里药丸不能被 3.2s 的自动隐藏吃掉，否则想"停下"都没得点
        rescheduleChromeHide(4000L)
        if (!startLivePlay(pulse = false) { stopLiveTap() }) {
            liveTapped = false
            setLiveChipState(false)
            rescheduleChromeHide()
        }
    }

    /**
     * 按钮起播的收尾：淡出、停在首帧待命，药丸回落成待播态。
     * 动作和抬手收的完全一致（park 里 pause + seekTo(0)），只是不看 livePressed。
     */
    private fun stopLiveTap() {
        if (!liveTapped) return
        liveTapped = false
        setLiveChipState(false)
        rescheduleChromeHide()
        liveSurface?.let { if (!it.isZoomed) pulsePress(it, on = false) }
        liveSurface = null
        val layer = motionLayer ?: return
        HeifLoader.prefetchPaused = false
        layer.park(animated = true) {
            hideLiveLayer(layer)
        }
    }

    /**
     * 收掉实况层：释放播放器并把视频层隐藏（GONE）。
     *
     * 关键：只要窗口里挂着一个可见的 SurfaceView/TextureView，部分系统（realme/ColorOS 实测）
     * 会把整个查看器判定成"正在放视频"并强制锁到 60Hz，翻到实况页或播完一次之后整页都掉帧。
     * 所以不播的时候不能留可见的视频层，只保留后台 prepareAsync 好的播放器（无 surface，不触发锁帧）。
     */
    private fun hideLiveLayer(layer: MotionPlayer) {
        layer.stop()
        layer.visibility = View.GONE
        if (resumedOnce && !liveActive && livePlayableAt(index)) scheduleLivePreload()
    }

    /**
     * 把系统栏的高度分给两个"浮"的东西，而且**一辈子只分一次**。
     *
     * 两个原则：
     *
     *  1. 读的是"不管系统栏显不显示，那块地方本来就是多高"（ignoring visibility）。
     *     系统栏显隐只会让普通 inset 在 0 ↔ 实际值之间来回变，那样的值一旦参与布局，
     *     药丸就会在显示的那一下往下跳一格。用"忽略可见性"的 inset，这个数永远不变。
     *  2. 值变了才应用。于是整个过程里布局一次都不会动，单击只是淡入淡出。
     *
     * 照片层完全不参与——它铺满整屏、几何只认冻结视口。
     */
    private fun applyInsets() {
        var appliedTop = -1
        var appliedBottom = -1
        // 调试入口只活在 debuggable 包里：真机 adb 注入不了双指，
        // 靠它触发一次程序化捏合退场，边录屏边验"照片跟不跟质心、会不会出屏"。
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            debugRx = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, i: Intent) {
                    // --ez zoom true：直接切到 1:1（真机 adb 模拟不了双指，验画质只能这么来）
                    if (i.getBooleanExtra("zoom", false)) {
                        deck.currentSurface()?.let { it.toggleZoom(it.width / 2f, it.height / 2f) }
                    }
                    // --ez sdr true / --ez hdr true：程序化切 HDR/SDR（真机点药丸容易被 chrome 淡出干扰）
                    if (i.hasExtra("hdr") || i.hasExtra("sdr")) {
                        val want = i.getBooleanExtra("hdr", false)
                        if (hdrSupported && want != useHdr) toggleHdr()
                    }
                    // --ez tonemap true/false：强制 HDR 档走 8bit 回退 / F16，用来分清
                    // "亮部被压平"到底是我们的软肩干的，还是系统对 F16 做 tonemap 干的
                    if (i.hasExtra("tonemap")) {
                        com.heifviewer.JpegImage.forceTonemap =
                            if (i.getBooleanExtra("tonemap", false)) 1 else 0
                        android.util.Log.i("HdrProbe", "forceTonemap=" + com.heifviewer.JpegImage.forceTonemap)
                    }
                    // --ez probe true / false：验证 D 方案（面板能否真的进 HDR 输出）
                    if (i.hasExtra("probe")) hdrProbe(i.getBooleanExtra("probe", false))
                    // --ef pinch 2.0：在当前缩放上乘一个倍数，用来落到"真 1:1"那一档
                    val pin = i.getFloatExtra("pin", 0f)
                    if (pin > 0f) deck.currentSurface()?.debugZoomCentered(pin)
                    // --ef filterPinch 1.8：滤镜编辑层内注入一次真实双指捏合
                    val fpin = i.getFloatExtra("filterPinch", 0f)
                    if (fpin > 0f && filterMode) {
                        filterSheet.simulateZoomPinch(fpin)
                        main.postDelayed({
                            android.util.Log.i("FilterZoom", "scale=" + deck.currentSurface()?.debugScaleNow())
                        }, 500)
                    }
                    val pinch = i.getFloatExtra("pinch", 0f)
                    if (pinch > 0f) {
                        deck.currentSurface()?.let {
                            it.pinchBy(pinch, it.width / 2f, it.height / 2f)
                        }
                    }
                    // --ez dump true：把当前补丁/底图落成 jpg 放进 cache，拉出来和真 1:1 对比
                    if (i.getBooleanExtra("dump", false)) {
                        val s = deck.currentSurface()
                        if (s != null) {
                            val p = s.debugPatch()
                            val b = s.debugBitmap()
                            val ps = if (p == null) "none" else (p.width.toString() + "x" + p.height)
                            val bs = if (b == null) "none" else (b.width.toString() + "x" + b.height)
                            val r = s.debugPatchSrc()
                            val rs = if (r == null) "none" else
                                ("[" + r.left + "," + r.top + "," + r.right + "," + r.bottom + "]")
                            android.util.Log.i("VDump", "scale=" + s.debugScaleNow() +
                                " patchSample=" + s.debugPatchSample() + " patch=" + ps +
                                " base=" + bs + " src=" + rs + " view=" + s.debugImageView())
                            p?.let {
                                runCatching {
                                    java.io.FileOutputStream(java.io.File(cacheDir, "v_patch.png"))
                                        .use { o -> it.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, o) }
                                }
                            }
                            b?.let {
                                runCatching {
                                    java.io.FileOutputStream(java.io.File(cacheDir, "v_base.png"))
                                        .use { o -> it.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, o) }
                                }
                            }
                        }
                    }
                    // 带 dur/span 才触发捏合退场，否则只做上面的调试动作
                    if (i.hasExtra("dur") || i.hasExtra("span")) root.simulatePinchOut(
                        i.getLongExtra("dur", 1400L),
                        i.getFloatExtra("px", -1f),
                        i.getFloatExtra("py", -1f),
                        i.getFloatExtra("dx", 0f),
                        i.getFloatExtra("dy", 240f),
                        i.getFloatExtra("span", 0.62f)
                    )
                }
            }
            if (Build.VERSION.SDK_INT >= 33)
                registerReceiver(debugRx, IntentFilter(DEBUG_ACTION), Context.RECEIVER_EXPORTED)
            else registerReceiver(debugRx, IntentFilter(DEBUG_ACTION))
        }

        root.setOnApplyWindowInsetsListener { _, insets ->
            val top: Int
            val bottom: Int
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val cut = WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()
                top = maxOf(
                    insets.getInsetsIgnoringVisibility(cut).top,
                    statusBarFallback()
                )
                bottom = insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()).bottom
            } else {
                @Suppress("DEPRECATION")
                top = maxOf(insets.stableInsetTop, statusBarFallback())
                @Suppress("DEPRECATION")
                bottom = insets.stableInsetBottom
            }
            if (top != appliedTop) {
                appliedTop = top
                insetTopPx = top
                chrome.setSafeTop(top)
                root.topGuardPx = top
            }
            if (bottom != appliedBottom) {
                appliedBottom = bottom
                insetBottomPx = bottom
                sheet.setBottomInset(bottom)
                strip.translationY = -bottom.toFloat()
                // 工具排也坐在系统栏上面，否则三键导航会把它压住
                if (::actions.isInitialized) actions.translationY = -bottom.toFloat()
                if (::share.isInitialized) share.translationY = -bottom.toFloat()
                if (::trash.isInitialized) trash.translationY = -bottom.toFloat()
                if (::shareSheet.isInitialized) shareSheet.setBottomInset(bottom)
                root.bottomGuardPx = bottom
            }
            if (::videoUi.isInitialized) videoUi.setInsets(insetTopPx, insetBottomPx)
            if (::filterSheet.isInitialized) filterSheet.setInsets(top, bottom)
            if (::editSheet.isInitialized) editSheet.setInsets(top, bottom)
            insets
        }
    }

    /**
     * 系统栏高度兜底：极少数 ROM 的 inset 全给 0（尤其三键导航的老机器），
     * 那时用药丸/卡片需要的只是"别被状态栏压住"，读系统 dimen 就够。
     */
    private fun statusBarFallback(): Int {
        if (fallbackBar > 0) return fallbackBar
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        fallbackBar = if (id > 0) {
            runCatching { resources.getDimensionPixelSize(id) }.getOrDefault(0)
        } else 0
        return fallbackBar
    }

    /**
     * 窗口色彩模式：只在进查看器时定一次，**一辈子不跟着药丸翻**。
     *
     * 以前每次切 HDR/SDR 都翻一次 `window.colorMode`，那是整块窗口的显示管线一起变
     * （SDR 白点 / 色调映射 / 面板亮度档），一帧之内"啪"地亮起来，任何淡入都盖不住。
     * 现在档位只决定**解哪一套像素**（要不要把增益图合成进去），显示管线恒定，
     * 于是"亮起来"可以做成真的渐变。
     */
    private fun applyColorMode() {
        val mode =
            if (hdrSupported) ActivityInfo.COLOR_MODE_HDR else ActivityInfo.COLOR_MODE_DEFAULT
        window.colorMode = mode
        // 告诉解码层窗口已经是 HDR 图层：之后 HDR 档直接输出 F16 线性扩展色域给系统上屏
        com.heifviewer.JpegImage.hdrWindow = mode == ActivityInfo.COLOR_MODE_HDR
    }

    private fun requestHighFrameRate() {
        // 静止时不常驻 120：默认不投票，由 ViewerRoot / 正文惯性在真正动起来时抬高，
        // 800ms 没有新动作就收回（和画廊网格的"动/静投票"同一套口径）。
        // 选档必须和当前默认 mode 同分辨率：多 mode 设备上只按刷新率挑，可能挑到
        // 低分辨率 120Hz 档，一动就切 mode，既闪一下又触发额外带宽开销。
        runCatching {
            val d = if (Build.VERSION.SDK_INT >= 30) display
            else @Suppress("DEPRECATION") windowManager.defaultDisplay
            val cur = d?.mode
            val cand = d?.supportedModes.orEmpty().filter { it.refreshRate >= 119f }
            val sameSize = if (cur != null) {
                cand.filter {
                    it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight
                }
            } else emptyList()
            val best = if (sameSize.isNotEmpty()) {
                sameSize.minByOrNull { abs(it.refreshRate - 120f) }
            } else {
                // 找不到同分辨率的 120 档：优先保分辨率，再取刷新率最接近 120 的
                cand.maxWithOrNull(
                    compareBy<android.view.Display.Mode> {
                        it.physicalWidth.toLong() * it.physicalHeight.toLong()
                    }.thenByDescending { it.refreshRate }
                )
            }
            viewerHiModeId = best?.modeId ?: 0
            viewerHiRefresh = best?.refreshRate ?: 120f
            val lp = window.attributes
            lp.preferredRefreshRate = 0f
            lp.preferredDisplayModeId = 0
            if (Build.VERSION.SDK_INT >= 37) {
                lp.setFrameRateBoostOnTouchEnabled(true)
                lp.setFrameRatePowerSavingsBalanced(false)
            }
            window.attributes = lp
        }
    }

    private fun applyFrameRate() {
        if (Build.VERSION.SDK_INT >= 35) runCatching { deck.setRequestedFrameRate(0f) }
    }

    override fun onMotionActive() = boostViewerRate()

    private fun boostViewerRate() {
        if (!::deck.isInitialized) return
        val now = android.os.SystemClock.uptimeMillis()
        // 动画每帧都会续投票：已在高刷时最多每 250ms 延一次截止时间，
        // 避免每帧 removeCallbacks/postDelayed 反而制造主线程开销
        if (viewerHiRate && now - viewerLastBoostAt < 250L) return
        viewerLastBoostAt = now
        main.removeCallbacks(viewerRateOff)
        if (!viewerHiRate) setViewerRate(true)
        main.postDelayed(viewerRateOff, 800L)
    }

    private fun setViewerRate(on: Boolean) {
        if (viewerHiRate == on) return
        viewerHiRate = on
        if (!on) viewerLastBoostAt = 0L
        if (Build.VERSION.SDK_INT >= 35) runCatching {
            deck.setRequestedFrameRate(if (on) 120f else 0f)
        }
        runCatching {
            val lp = window.attributes
            lp.preferredRefreshRate = if (on) viewerHiRefresh else 0f
            lp.preferredDisplayModeId = if (on) viewerHiModeId else 0
            window.attributes = lp
        }
    }

    /** 网格那张的 6 个值：x, y, w, h, cx, cy */
    private fun sourceRect(i: Int): RectF? {
        if (i < 0 || i * 6 + 3 >= srcRects.size) return null
        val w = srcRects[i * 6 + 2]
        val h = srcRects[i * 6 + 3]
        if (w <= 1f || h <= 1f) return null
        return screenToView(srcRects[i * 6], srcRects[i * 6 + 1], w, h)
    }

    /** 网格里这一张的可见区域占整图的比例；拿不到就当整图（也就是 fit 模式） */
    private fun sourceCrop(i: Int): FloatArray {
        if (i < 0 || i * 6 + 5 >= srcRects.size) return floatArrayOf(1f, 1f)
        val cx = srcRects[i * 6 + 4]
        val cy = srcRects[i * 6 + 5]
        return floatArrayOf(
            if (cx in 0.01f..1f) cx else 1f,
            if (cy in 0.01f..1f) cy else 1f
        )
    }

    // ------------------------------------------------------------------ 返回

    private fun setupBack() {
        if (Build.VERSION.SDK_INT >= 33) {
            runCatching {
                onBackInvokedDispatcher.registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT
                ) { handleBack() }
            }
        }
    }

    @Deprecated("API 33 以下走这里")
    override fun onBackPressed() {
        handleBack()
    }

    private fun handleBack() {
        if (::taskProgress.isInitialized && taskProgress.isActive()) return
        // 编辑层开着：返回 = 取消，放弃本次调整并退出编辑
        if (editMode) {
            cancelEdit()
            return
        }
        // 弹窗开着时返回键只关弹窗：用户刚看到"删除这张照片？"，按返回是想反悔，不是想退出查看器
        if (::shareMenu.isInitialized && shareMenu.isOpen()) {
            shareMenu.dismiss()
            return
        }
        if (::shareSheet.isInitialized && shareSheet.isOpen()) {
            shareSheet.handleBack()
            return
        }
        if (::moveSheet.isInitialized && moveSheet.isOpen()) {
            moveSheet.dismiss()
            return
        }
        if (::deleteSheet.isInitialized && deleteSheet.isOpen()) {
            deleteSheet.dismiss()
            return
        }
        if (root.isDismissing) return
        if (root.isOpening) {
            finishNow()
            return
        }
        root.dismissWithAnimation()
    }

    private fun finishNow() {
        if (isFinishing) return
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    // ------------------------------------------------------------------ ViewerRoot.Host

    override fun onGridAnchor(index: Int): FloatArray? {
        val a = GridAnchor.provider?.invoke(index) ?: return null
        if (a.size < 6) return null
        val r = screenToView(a[0], a[1], a[2], a[3]) ?: return null
        return floatArrayOf(r.left, r.top, r.width(), r.height(), a[4], a[5])
    }

    /** 网格锚点拿不到时的兜底：退回入场时记录的源矩形，保证照片飞回入场格，而不是原地缩没 */
    override fun onFallbackAnchor(index: Int): FloatArray? {
        val r = sourceRect(index) ?: return null
        val c = sourceCrop(index)
        return floatArrayOf(r.left, r.top, r.width(), r.height(), c[0], c[1])
    }

    /**
     * 相册给的是屏幕绝对坐标，本窗口自己可能不在 (0,0)（刘海/手势条/多窗口），
     * 换算成本 View 的坐标系再做动画，否则退场会整体错一条状态栏。
     */
    private fun screenToView(x: Float, y: Float, w: Float, h: Float): RectF? {
        val loc = IntArray(2)
        root.getLocationOnScreen(loc)
        val l = x - loc[0]
        val t = y - loc[1]
        return RectF(l, t, l + w, t + h)
    }

    override fun onTap() {
        // 视频播放中：单击只显隐控件，不暂停（暂停用播放键 / 中央大键）
        if (videoActive) {
            toggleVideoChrome()
            return
        }
        // 视频页：点画面 / 中央播放键就在查看器内原地起播，不跳独立页面
        if (index in uris.indices && isVideoAt(index)) {
            startVideo(index)
            return
        }
        if (!sheet.isClosed) sheet.close() else toggleMode()
    }

    // ------------------------------------------------------------------ 两种模式

    private fun setupStrip() {
        strip.setPlate()
        strip.pos = index.toFloat()
        strip.provider = object : FilmstripBar.Provider {
            override fun photoCount(): Int = uris.size

            override fun thumbAt(i: Int): Bitmap? {
                val u = uris.getOrNull(i) ?: return null
                if (isVideoAt(i)) {
                    videoPosters[i]?.takeIf { !it.isRecycled }?.let { return it }
                    return VideoThumbs.cached(u)
                }
                return ThumbTier.cached(u)
            }

            override fun requestThumb(i: Int, onReady: (Bitmap?) -> Unit) {
                val u = uris.getOrNull(i) ?: return onReady(null)
                if (isVideoAt(i)) {
                    // 视频缩略图不能走 HEIF 图片解码（会失败/黑块），单独抽帧
                    VideoThumbs.request(
                        this@ViewerActivity, u, VIDEO_STRIP_THUMB_DIM,
                        wanted = { i in uris.indices && isVideoAt(i) && !isFinishing && !isDestroyed }
                    ) { b -> onReady(b) }
                    return
                }
                HeifLoader.thumbnail(this@ViewerActivity, u, ThumbTier.SMALL) { b -> onReady(b) }
            }
        }
    }

    override fun onPhotoZoomIn() {
        if (videoActive || immersive) return
        // 放大照片时直接切到沉浸模式：顶栏、缩略条、底栏和系统栏一起淡出，
        // 背景同步收成纯黑，和单击切换沉浸是同一套过渡
        immersive = true
        applyMode(true)
    }

    /** 大图模式 = 主题底（浅色白 / 深色近黑）+ 顶栏 + 底部缩略条；
     *  沉浸模式 = 纯黑、零 UI。
     *  两套只换底色和浮层，照片几何一动不动。
     */
    private fun applyMode(animate: Boolean) {
        val big = !immersive
        val bg = if (big) Palette.BG else Color.BLACK
        if (animate) animateScrimTo(bg) else {
            scrimColor = bg
            scrim.setBackgroundColor(bg)
        }
        chromeVisible = big
        setSystemBarsVisible(big)
        chromeTimer?.let { main.removeCallbacks(it) }
        chromeTimer = null
        chrome.setShown(big)
        if (big && windowOpaque) window.setBackgroundDrawable(ColorDrawable(bg))
        if (!big) window.setBackgroundDrawable(ColorDrawable(Color.BLACK))
        updateStripVisibility(animate)
    }

    private fun toggleMode() {
        immersive = !immersive
        applyMode(true)
    }

    /** 只在真正需要变的时候动 alpha，避免每帧都起一次动画 */
    private fun updateStripVisibility(animate: Boolean = true) {
        updatePlayHint()
        val want = !immersive && sheet.isClosed && (!externalMode || uris.size > 1)
        if (want == stripShown) return
        stripShown = want
        strip.setShown(want, animate)
        // 爱心、删除和缩略条同一条命：大图模式下常在，抽屉一拉开 / 切沉浸就一起收
        if (!::actions.isInitialized) return
        // 抽屉刚摆好那一刻 trash 还没装（弹窗要等照片进来才建），只动已有的那颗
        val buttons = if (::trash.isInitialized) arrayOf<View>(actions, trash, share)
        else arrayOf<View>(actions, share)
        for (b in buttons) {
            b.animate().cancel()
            if (animate) {
                b.animate().alpha(if (want) 1f else 0f)
                    .setDuration(if (want) Motion.CHROME_IN_MS else Motion.CHROME_OUT_MS)
                    .setInterpolator(if (want) Curves.Decel else Curves.Standard).start()
            } else {
                b.alpha = if (want) 1f else 0f
            }
        }
    }

    // ------------------------------------------------------------------ 工具排

    /**
     * 收藏 / 详情信息 这一组：外壳一层玻璃胶囊（和底栏同材质，端头全圆），
     * 左右跟 gallery 的「底栏靠左 / 靠右」同一枚设置走 —— 用户在设置里选的那一侧，
     * 查看器里这组也待在那一侧，删除单独去另一边。
     */
    private fun setupActions() {
        bindViewerGlass(actions)
        info.setColorFilter(Theme.palette.icon, PorterDuff.Mode.SRC_IN)
        edit.setColorFilter(Theme.palette.icon, PorterDuff.Mode.SRC_IN)
        edit.setOnClickListener {
            if (trashMode || externalMode) return@setOnClickListener
            if (videoActive) stopVideoPlayback(restoreUi = true)
            openEditEditor()
        }
        info.setOnClickListener {
            // 视频播放中复用照片底栏：先停播回海报再拉开详情抽屉
            if (videoActive) stopVideoPlayback(restoreUi = true)
            // 回收站里这颗是「恢复」，点下去先问一句；平时才是把信息抽屉拉到高档
            if (trashMode) {
                openRestore()
            } else if (sheet.isClosed) {
                flushSheetSync()
                sheet.openPeek()
            } else {
                sheet.close()
            }
        }
        bindViewerGlass(share)
        shareIcon.setColorFilter(Theme.palette.icon, PorterDuff.Mode.SRC_IN)
        share.setOnClickListener {
            if (videoActive) stopVideoPlayback(restoreUi = true)
            openShareSheet()
        }
        applyActionSide()
        root.actions = actions
        root.info = info
        root.share = share
    }

    /**
     * 底栏排布照 iOS 相册：分享靠左、中间三颗（详情 / 收藏 / 加入文件夹）居中、垃圾桶靠右。
     *
     * 不再跟 gallery 的「底栏靠左 / 靠右」走 —— 那一枚是给图库底栏三格用的，
     * 查看器这套是"左右各一颗圆钮 + 中间一颗胶囊"的对称结构，换边就散架了。
     */
    private fun applyActionSide() {
        val m = (16 * resources.displayMetrics.density).toInt()
        (share.layoutParams as? FrameLayout.LayoutParams)?.let {
            it.gravity = Gravity.BOTTOM or Gravity.START
            it.marginStart = m
            it.marginEnd = 0
            it.bottomMargin = (14 * resources.displayMetrics.density).toInt()
            share.layoutParams = it
        }
        (actions.layoutParams as? FrameLayout.LayoutParams)?.let {
            it.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            it.marginStart = 0
            it.marginEnd = 0
            actions.layoutParams = it
        }
        (trash.layoutParams as? FrameLayout.LayoutParams)?.let {
            it.gravity = Gravity.BOTTOM or Gravity.END
            it.marginStart = 0
            it.marginEnd = m
            trash.layoutParams = it
        }
    }

    /**
     * 回收站查看器：恢复 + 彻底删除两颗移进居中组，并排、水平居中（同图库多选工具条）；
     * 普通模式移回 root，由 [applyActionSide] 左右分置。
     */
    private fun applyBottomGroup() {
        val density = resources.displayMetrics.density
        val size = (48 * density).toInt()
        if (trashMode) {
            actions.parent?.let { (it as? android.view.ViewGroup)?.removeView(actions) }
            trash.parent?.let { (it as? android.view.ViewGroup)?.removeView(trash) }
            actions.layoutParams = LinearLayout.LayoutParams(size, size)
            trash.layoutParams = LinearLayout.LayoutParams(size, size)
                .apply { marginStart = (18 * density).toInt() }
            bottomGroup.addView(actions)
            bottomGroup.addView(trash)
            bottomGroup.visibility = View.VISIBLE
        } else {
            bottomGroup.removeView(actions)
            bottomGroup.removeView(trash)
            actions.parent?.let { (it as? android.view.ViewGroup)?.removeView(actions) }
            trash.parent?.let { (it as? android.view.ViewGroup)?.removeView(trash) }
            // 新建 LayoutParams 会把 XML 里的 marginBottom 丢掉，这里必须显式补回 14dp，
            // 否则按钮贴着屏幕最下沿，圆边被切掉一半（手势导航下 bottom inset=0 尤其明显）。
            actions.layoutParams = FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT, size
            ).apply { bottomMargin = (14 * density).toInt() }
            trash.layoutParams = FrameLayout.LayoutParams(size, size)
                .apply { bottomMargin = (14 * density).toInt() }
            root.addView(actions)
            root.addView(trash)
            bottomGroup.visibility = View.GONE
            applyActionSide()
        }
    }

    // ------------------------------------------------------------------ 分享

    /**
     * 分享当前这一张：走系统分享面板（iOS 那颗分享钮的同一件事 —— 交给系统，不自建面板）。
     *
     * 扫盘进来的是 `file://`（直接走文件系统遍历，比 SAF 快得多），但 `file://` 一旦塞进
     * ACTION_SEND，Android 7 起会直接抛 FileUriExposedException。所以外面套一层自己的
     * 只读 ContentProvider（[com.heifviewer.ShareFilesProvider]），把绝对路径折进查询串，
     * 再把这一条 URI 的读权限当场授给接收方 —— 不搬文件、不复制一份到缓存。
     */
    private fun shareCurrent() {
        val i = index
        if (i !in uris.indices) return
        val u = uris[i]
        val outgoing = if (u.scheme == "file") {
            val path = u.path ?: return
            Uri.parse("content://com.heifviewer.share/f").buildUpon()
                .appendQueryParameter("p", path).build()
        } else {
            u
        }
        val mime = when (names.getOrElse(i) { "" }.substringAfterLast('.', "").lowercase()) {
            "hif", "heic", "heif" -> "image/heic"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "mp4", "m4v" -> "video/mp4"
            "mov" -> "video/quicktime"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            else -> "image/jpeg"
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, outgoing)
            // ClipData 与 flag 一起给：有接收方只认 clipData 里那条
            clipData = android.content.ClipData.newRawUri(names.getOrElse(i) { "" }, outgoing)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(Intent.createChooser(send, "分享")) }
            .onFailure { Toast.makeText(this, "没有可用的分享方式", Toast.LENGTH_SHORT).show() }
    }

    
    // ------------------------------------------------------------------ 删除

    /**
     * 左上角返回钮：和系统返回走同一条退场（先关弹窗、再退场回图库）。
     * 玻璃壳压照片透出底色，图标跟随主题中性色。
     */
    private fun setupBackButton() {
        back.setOnClickListener { handleBack() }
        bindViewerGlass(back)
        backIcon.setColorFilter(Theme.palette.icon, PorterDuff.Mode.SRC_IN)
        root.back = back
    }

    /**
     * 常驻删除键：和爱心左右对称的一颗圆底按钮。
     * 图标用中性色 —— 红色只出现在真正要动手的弹窗里，不在浏览界面上先吓人。
     */
    private fun setupTrash() {
        trash.setOnClickListener {
            if (videoActive) stopVideoPlayback(restoreUi = true)
            // 实况长按/按钮起播时顶层 SurfaceView 盖在画面上，会吞掉弹窗点击：先收干净再弹
            if (liveTapped) stopLiveTap()
            root.dropLiveLock()
            openDelete()
        }
        bindViewerGlass(trash)
        // 图标跟着主题走：浅色下必须是深灰，白色描线在白底/亮照片上等于隐身
        trashIcon.setColorFilter(Theme.palette.icon, PorterDuff.Mode.SRC_IN)
        root.trash = trash

        deleteSheet = DeleteSheet(this)
        deleteSheet.onConfirm = {
            when (confirmKind) {
                ConfirmKind.PURGE -> confirmPurge()
                ConfirmKind.RESTORE -> confirmRestore()
                else -> confirmDelete()
            }
        }
        root.addView(
            deleteSheet,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        root.overlay = deleteSheet

        moveSheet = com.heifviewer.ui.MoveSheet(this)
        moveSheet.onMove = { target -> transferFromViewer(target, copy = false) }
        moveSheet.onCopy = { target -> transferFromViewer(target, copy = true) }
        // 弹窗开着时底栏让开（否则那颗胶囊和垃圾桶会压在蓝色按钮上），收起再亮回来
        moveSheet.onClosed = { if (!isFinishing && !isDestroyed) showChrome() }
        root.addView(
            moveSheet,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        root.overlay2 = moveSheet

        shareSheet = com.heifviewer.ui.ShareSheet(this)
        shareSheet.onCopy = { target -> transferFromViewer(target, copy = true) }
        shareSheet.onMove = { target -> transferFromViewer(target, copy = false) }
        shareSheet.onExport = { target -> exportFromViewer(target) }
        shareSheet.onClosed = { if (!isFinishing && !isDestroyed) showChrome() }
        root.addView(
            shareSheet,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        root.overlay3 = shareSheet
        shareSheet.setBottomInset(insetBottomPx)

        shareMenu = com.heifviewer.ui.ShareActionMenu(this)
        shareMenu.onShare = { shareCurrent() }
        shareMenu.onCopy = { openFolderPicker(com.heifviewer.ui.ShareSheet.Mode.COPY) }
        shareMenu.onMove = { openFolderPicker(com.heifviewer.ui.ShareSheet.Mode.MOVE) }
        shareMenu.onExport = { openFolderPicker(com.heifviewer.ui.ShareSheet.Mode.EXPORT) }
        root.addView(
            shareMenu,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        root.overlay6 = shareMenu

        taskProgress = com.heifviewer.ui.TaskProgress(this)
        root.addView(
            taskProgress,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        root.overlay5 = taskProgress

        // 旧版滤镜编辑层保留代码引用但不挂到视图树；统一编辑层由 editSheet 接管
        filterSheet = FilterSheet(this)
        editSheet = EditSheet(this)
        editSheet.onCancel = { cancelEdit() }
        editSheet.onDone = { finishEdit() }
        editSheet.onRelayEdit = { finishEdit(relay = true) }
        editSheet.onFilterChanged = { sel, inten, final -> onEditFilterChanged(sel, inten, final) }
        editSheet.onToneChanged = { t, final -> onEditToneChanged(t, final) }
        editSheet.onDetailTabShown = { ensureEditCropHi() }
        editSheet.onCompareBaselineRequest = { sel, inten, t, key ->
            requestCompareBaseline(sel, inten, t, key)
        }
        editSheet.onCompareBaselineCancel = {
            editCompareGen++
            pendingCompare = null
        }
        root.addView(
            editSheet,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        root.overlay4 = editSheet
        editSheet.setInsets(insetTopPx, insetBottomPx)
        editSheet.bindGlass()
        editSheet.onDetailRequest = { src, dw, dh, seq, raw -> requestEditDetail(src, dw, dh, seq, raw) }
        editSheet.onDetailCancel = {
            editDetailGen++
            cancelTonePatchSession()
        }
    }

    // ------------------------------------------------------------------ 滤镜编辑（富士滤镜 demo）

    private lateinit var filterSheet: FilterSheet
    /** 编辑层是否开着（开着时手势被它拦住，翻页 / 缩放都不响应） */
    private var filterMode = false
    /** 当前编辑层里选中的那格：0 = 原图，1.. = presets 下标 + 1 */
    private var filterSelection = 0
    /** 已经按「完成」留在当前照片上的滤镜（同上编号）；0 = 原图 */
    private var filterApplied = 0
    /** 这套滤镜属于哪一页；-1 = 没有 */
    private var filterAppliedPhoto = -1
    private var filterBase: Bitmap? = null
    /** HLG/PQ 的直通线性底图（F-Gamut，1.0=203nit，高光到 4.926）；SDR 源为 null */
    private var filterLinear: FujiLuts.LinearImage? = null
    private var filterLinToken = 0
    private var filterPreBmp: Bitmap? = null
    private var filterPreApplied = 0
    private var filterGen = 0
    private val filterPool = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "fuji-preview")
    }
    private val filterSavePool = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "fuji-save")
    }
    /** 放大后的高清补丁套 LUT：在后台线程做，不能卡主线程手势/绘制 */
    private val filterPatchPool = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY)
            r.run()
        }, "fuji-patch")
    }
    private val filterPrefs by lazy { getSharedPreferences("viewer", MODE_PRIVATE) }
    /** 当前预览画面上挂的是哪张渲染结果 + 对应编号（-1 = 没有/已过期） */
    private var filterPreviewBmp: Bitmap? = null
    private var filterPreviewSel = -1
    /** 长按看原图期间不要让后到的渲染结果把原图盖掉 */
    private var filterComparing = false
    /** 当前照片是 HLG/PQ（要等直通线性底图，别先用 SDR 底图闪一版） */
    private var filterIsHdr = false
    /** 带增益图的 HDR（DJI Ultra HDR JPG / Apple HEIC）：滤镜统一用 SDR 底图，避免与补丁/另存不同源 */
    private var filterGainHdr = false
    private var filterBaseReady = true
    private var filterBaseOwned = false
    private var filterLinFailed = false
    private var filterSaving = false

    // ---- 统一编辑层（裁切 + 滤镜强度）
    private lateinit var editSheet: EditSheet
    private var editMode = false
    private var editSelection = 0
    private var editPreSelection = 0
    private var editIntensity = 100
    private var editPreIntensity = 100
    private var editTone = ToneSettings()
    private var editPreTone = ToneSettings()
    private var editToneAvailable = true
    private var editSrcW = 0
    private var editSrcH = 0
    private var editBase: Bitmap? = null
    private var editBaseOwned = false
    private var editBaseToken = 0
    private var editLinear: FujiLuts.LinearImage? = null
    private var editLinToken = 0
    private var editSdrToken = 0
    private var editSdrLoading = false
    private var editSdrFailed = false
    private var editSdrOnReady: (() -> Unit)? = null
    private var editGen = 0
    private var editCompareGen = 0
    private data class PendingCompare(
        val sel: Int, val inten: Int, val tone: ToneSettings, val key: String, val crop: CropState
    )
    private var pendingCompare: PendingCompare? = null
    private var editIsHdr = false
    private var editGainHdr = false
    private var editLinFailed = false
    private var editSaving = false
    private val editPool = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "edit-preview")
    }
    private val editFullPool = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "edit-full")
    }
    private val editSavePool = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "edit-save")
    }
    private var editSdrCache: Bitmap? = null
    private var editDetailGen = 0

    // 三路影调连续拖动：可见视口高清瓦片会话（缓存无影调底片，每帧只重套影调，latest-wins）
    private class TonePatchSession(
        val uriStr: String,
        val src: android.graphics.Rect, val dw: Int, val dh: Int, val seq: Int,
        val crop: CropState, val sel: Int, val inten: Int,
        val rawKey: String,
        val hdrLinear: Boolean,
        val decodeSdr: Boolean, val hlg: Boolean, val gain: Boolean,
        val fPeak: Float, val fGamut: Int,
        val preset: FujiPreset?
    )
    private var tonePatchSession: TonePatchSession? = null
    private var tonePatchToken = 0
    private var tonePatchRaw: Bitmap? = null
    private var tonePatchRawPx: IntArray? = null
    private var tonePatchRawPxW = 0
    private var tonePatchRawPxH = 0
    private var tonePatchRawKey = ""
    private var tonePatchPreparing = false
    private var tonePatchPreparingToken = 0
    private var tonePatchRendering = false
    private var tonePatchPending = false
    private val tonePatchTrash = ArrayList<Bitmap>()
    // SDR 影调瓦片双缓冲输出，避免每帧分配 4MB 位图
    private val tonePatchOutBufs = arrayOfNulls<Bitmap>(2)
    private var tonePatchOutW = 0
    private var tonePatchOutH = 0
    private var tonePatchShownOut: Bitmap? = null
    private val tonePatchRetiredOut = ArrayList<Bitmap>()

    // 裁剪后的高分辨率底图（未套滤镜 / 影调）：从原图直接解当前裁剪区域，避免拿 1600 整图裁出几百像素再放大。
    // 发布在主线程，读取/回收在 editPool 线程串行执行。
    @Volatile private var editCropHi: Bitmap? = null
    @Volatile private var editCropHiCrop: CropState? = null
    private var editCropHiToken = 0
    private var editCropHiLoadingCrop: CropState? = null

    // 滤镜预览底图缓存（只在 editPool 线程访问）：裁切/缩放一次，后续切滤镜直接复用
    private var editBaseCacheSrc: Bitmap? = null
    private var editBaseCacheCrop: CropState? = null
    private var editBaseCacheHi: Bitmap? = null
    private var editBaseCache480: Bitmap? = null
    private var editBaseCache960: Bitmap? = null
    private var editBaseCache1600: Bitmap? = null
    private var editLinCacheSrc: FujiLuts.LinearImage? = null
    private var editLinCache480: FujiLuts.LinearImage? = null
    private var editLinCache960Src: FujiLuts.LinearImage? = null
    private var editLinCache960: FujiLuts.LinearImage? = null
    // 影调跟手拖动时复用的“未调色滤镜底图”（只在 editPool 线程访问）
    private var editToneBaseKey = ""
    private var editToneBase960: Bitmap? = null

    // 完整画面高清滤镜底图缓存（只在 editFullPool 线程访问）
    private var editFullCacheSrc: Bitmap? = null
    private var editFullCache1600: Bitmap? = null

    private fun openFilterEditor() {
        if (filterMode || index !in uris.indices || isVideoAt(index)) return
        val surface = deck.currentSurface() ?: return
        val base = surface.displayBitmap() ?: return
        if (base.isRecycled) return
        filterMode = true
        filterGen++
        filterBase = base
        filterPreBmp = surface.hasFilterFor()
        filterPreApplied = filterApplied
        filterPreviewBmp = filterPreBmp
        filterPreviewSel = if (filterPreApplied > 0) filterPreApplied else -1
        filterComparing = false
        filterLinFailed = false
        // 恢复这张照片上次确认过的滤镜（会话里 filterApplied 优先，跨重启读 prefs）
        val uri = uris.getOrNull(index)
        val restored = if (filterApplied > 0) filterApplied
        else if (uri != null) filterPrefs.getInt("fuji:" + uri.toString(), FujiLuts.sdrSelection) else FujiLuts.sdrSelection
        filterSelection = if (restored <= 0) FujiLuts.sdrSelection else restored.coerceIn(1, FujiLuts.sdrSelection)
        hideChrome(now = true)
        // 编辑态与其它页面一样保留系统状态栏 / 导航栏；顶栏与滤镜条按 inset 避让
        setSystemBarsVisible(true)
        filterSheet.setInsets(insetTopPx, insetBottomPx)
        hideForFilterEdit(true)
        root.bringChildToFront(filterSheet)
        filterLinear = null
        val hlgHdr = uri != null && runCatching { HeifLoader.isHdrTransfer(this, uri) }.getOrDefault(false)
        val gainHdr = !hlgHdr && uri != null &&
            runCatching { HeifLoader.isGainMapHdr(this, uri) }.getOrDefault(false)
        filterIsHdr = hlgHdr || gainHdr          // 统一走线性直通：HLG/PQ 或 增益图 HDR
        filterGainHdr = gainHdr
        filterBaseOwned = false
        filterBaseReady = true
        filterSheet.open(base, filterSelection)
        if (filterIsHdr && uri != null && !gainHdr) {
            // HLG / PQ：另解一份不经 SDR 色调映射的线性底图，滤镜直接吃原始高光（10bit 直通）
            // 在直通底图到达前不先用 SDR 底图渲染，免得高光先灰一下再亮回来
            val token = ++filterLinToken
            filterPool.execute {
                val lin = runCatching {
                    val bmp = HeifLoader.decodeFilterLinear(this, uri, 1600)
                        ?: return@runCatching null
                    val l = FujiLuts.toLinear(bmp, fgamut = true)
                    bmp.recycle()
                    l
                }.getOrNull()
                main.post {
                    if (!filterMode || token != filterLinToken || isFinishing || isDestroyed) return@post
                    if (lin != null) {
                        filterLinear = lin
                        filterSheet.setLinear(lin)
                        if (filterSelection > 0) applyFilterPreview(filterSelection)
                    } else {
                        filterLinFailed = true
                        if (filterSelection > 0) applyFilterPreview(filterSelection)
                    }
                }
                if (lin != null) {
                    // 快预览用的是内嵌小图；再后台解一份主图线性母版（与查看器 SDR / 另存同源），
                    // 静默替换掉内嵌预览的色彩基准，避免主图与内嵌预览有色彩偏差时预览/另存不一致。
                    val full = runCatching {
                        val bmp = HeifLoader.decodeFilterLinear(this, uri, 1600, preferPreview = false)
                            ?: return@runCatching null
                        val l = FujiLuts.toLinear(bmp, fgamut = true)
                        bmp.recycle()
                        l
                    }.getOrNull()
                    if (full != null) main.post {
                        if (!filterMode || token != filterLinToken || isFinishing || isDestroyed) return@post
                        filterLinear = full
                        filterSheet.setLinear(full)
                        if (filterSelection > 0) applyFilterPreview(filterSelection)
                    }
                }
            }
        } else if (gainHdr && uri != null) {
            // Ultra HDR / Apple 增益图 HDR：解出满血增益的线性母版（底色原色 = sRGB/P3），
            // 直接 →F-Gamut→F-Log2→LUT，与 HLG 直通同一条管线；预览 / 1:1 补丁 / 另存全部同源。
            // 不再用 SDR 主图：那样会丢掉增益图带来的高光和层次，富士 LUT 在成品 SDR 上反应偏弱。
            val token = ++filterLinToken
            filterPool.execute {
                val lin = runCatching {
                    val g = HeifLoader.decodeFilterGainLinear(this, uri, 1600)
                        ?: return@runCatching null
                    val l = FujiLuts.toLinear(g.bitmap, gamut = g.gamut)
                    if (!g.bitmap.isRecycled) g.bitmap.recycle()
                    l
                }.getOrNull()
                if (lin == null) {
                    // 兜底：增益图线性母版失败时退回同源 SDR 主图，至少不沿用 HDR 显示 F16 进 SDR 滤镜
                    val sdr = runCatching { HeifLoader.decodeFilterSdrBase(this, uri, 1600) }.getOrNull()
                    main.post {
                        if (!filterMode || token != filterLinToken || isFinishing || isDestroyed) {
                            sdr?.takeIf { !it.isRecycled }?.recycle()
                            return@post
                        }
                        filterLinFailed = true
                        if (sdr != null) {
                            filterBase = sdr
                            filterBaseOwned = true
                            filterSheet.setBase(sdr)
                        }
                        if (filterSelection > 0) applyFilterPreview(filterSelection)
                    }
                    return@execute
                }
                main.post {
                    if (!filterMode || token != filterLinToken || isFinishing || isDestroyed) return@post
                    filterLinear = lin
                    filterSheet.setLinear(lin)
                    if (filterSelection > 0) applyFilterPreview(filterSelection)
                }
            }
        } else if (filterSelection > 0) {
            applyFilterPreview(filterSelection)
        }
    }

    /** 长按照片：临时摘掉滤镜看原图；松手恢复当前滤镜 */
    private fun onFilterCompare(showOriginal: Boolean) {
        if (!filterMode) return
        val surface = deck.currentSurface() ?: return
        if (showOriginal) {
            filterComparing = true
            surface.setFilterBitmap(null)
        } else {
            filterComparing = false
            val pb = filterPreviewBmp
            surface.setFilterBitmap(
                if (filterSelection > 0 && filterPreviewSel == filterSelection && pb != null && !pb.isRecycled) pb else null,
                filterSelection
            )
        }
    }

    /**
     * 切滤镜预览：两段渐进渲染 —— 先 480 长边出低清跟手，再用 1600 高清静默替换。
     * 编号 gen 一变旧任务直接作废，连点多个滤镜不会排队卡死。
     */
    private fun applyFilterPreview(idx: Int) {
        if (!filterMode) return
        filterSelection = idx
        val surface = deck.currentSurface() ?: return
        val gen = ++filterGen
        if (idx <= 0) {
            filterPreviewBmp = null
            filterPreviewSel = -1
            if (!filterComparing) surface.setFilterBitmap(null, 0)
            return
        }
        val preset = FujiLuts.presets.getOrNull(idx - 1) ?: return
        if (!filterBaseReady) return                                 // 等与补丁/另存同源的 SDR 底图
        val base = filterBase ?: return
        if (base.isRecycled) return
        val lin = filterLinear
        if (filterIsHdr && lin == null && !filterLinFailed) return   // 等直通底图
        filterPool.execute {
            if (!filterMode || gen != filterGen) return@execute
            val lut = runCatching { FujiLuts.load(this, preset) }.getOrNull() ?: return@execute
            val fast = runCatching {
                if (lin != null) FujiLuts.applyLinear(lin, lut, maxDim = 480)
                else FujiLuts.apply(base, lut, maxDim = 480)
            }.getOrNull()
            if (!filterMode || gen != filterGen) return@execute
            if (fast != null) main.post {
                if (!filterMode || gen != filterGen || isFinishing || isDestroyed) return@post
                filterPreviewBmp = fast
                filterPreviewSel = idx
                if (!filterComparing) deck.currentSurface()?.setFilterBitmap(fast, idx)
            }
            val hi = runCatching {
                if (lin != null) FujiLuts.applyLinear(lin, lut, maxDim = 1600)
                else FujiLuts.apply(base, lut, maxDim = 1600)
            }.getOrNull()
            if (!filterMode || gen != filterGen) return@execute
            if (hi != null) main.post {
                if (!filterMode || gen != filterGen || isFinishing || isDestroyed) return@post
                filterPreviewBmp = hi
                filterPreviewSel = idx
                if (!filterComparing) deck.currentSurface()?.setFilterBitmap(hi, idx)
            }
        }
    }

    private fun cancelFilterEdit() {
        if (!filterMode) return
        if (filterSheet.isConfirming()) {
            filterSheet.dismissConfirm()
            return
        }
        if (filterSelection != filterPreApplied) {
            // 改过滤镜：先问一句，别让误触把挑好的效果弄丢
            filterSheet.showDiscardConfirm { exitFilterEdit(apply = false) }
            return
        }
        exitFilterEdit(apply = false)
    }

    private fun finishFilterEdit() {
        if (!filterMode) return
        val sel = filterSelection
        val uri = uris.getOrNull(index)
        val uriStr = uri?.toString()
        // 记录这张照片的滤镜选择：下次再进编辑直接恢复到这一款
        if (uriStr != null) {
            val e = filterPrefs.edit()
            if (sel > 0) e.putInt("fuji:$uriStr", sel) else e.remove("fuji:$uriStr")
            e.apply()
        }
        // 完成 = 把当前滤镜效果另存为一张 JPG 副本（不覆盖原图）；同一张同一款只存一次
        val needSave = sel > 0 && uri != null && !filterSaving &&
            filterPrefs.getInt("fuji_saved:$uriStr", -1) != sel
        exitFilterEdit(apply = true)
        if (needSave && uri != null) saveFilterCopy(uri, sel)
    }

    private fun exitFilterEdit(apply: Boolean) {
        if (!filterMode) return
        val surface = deck.currentSurface()
        val base = filterBase
        val lin = filterLinear
        var deferBaseRecycle = false
        filterMode = false
        filterGen++
        filterComparing = false
        filterSheet.hide()
        if (apply) {
            filterApplied = filterSelection
            filterAppliedPhoto = if (filterSelection == 0) -1 else index
            if (filterSelection == 0) {
                filterPreviewBmp = null
                filterPreviewSel = -1
                surface?.setFilterBitmap(null, 0)
            } else {
                val pb = filterPreviewBmp
                if (pb != null && filterPreviewSel == filterSelection && !pb.isRecycled) {
                    surface?.setFilterBitmap(pb, filterSelection)
                } else {
                    // 选完立刻点完成、预览还没跟上：后补一次高清渲染，别把旧滤镜留在屏幕上
                    deferBaseRecycle = filterBaseOwned
                    scheduleAppliedPreview(surface, base, lin, filterSelection, deferBaseRecycle)
                }
            }
        } else {
            filterApplied = filterPreApplied
            filterAppliedPhoto = if (filterPreApplied == 0) -1 else index
            filterPreviewBmp = filterPreBmp
            filterPreviewSel = if (filterPreApplied > 0) filterPreApplied else -1
            surface?.setFilterBitmap(filterPreBmp, filterPreApplied)
        }
        if (filterBaseOwned && !deferBaseRecycle) {
            filterBase?.takeIf { !it.isRecycled }?.recycle()
        }
        filterBase = null
        filterBaseOwned = false
        filterBaseReady = true
        filterGainHdr = false
        filterLinear = null
        filterLinToken++
        filterPreBmp = null
        filterIsHdr = false
        filterLinFailed = false
        hideForFilterEdit(false)
        showChrome()
    }

    /** 退出编辑后补挂的最终预览（只在该页、该滤镜仍是当前结果时才贴上去） */
    private fun scheduleAppliedPreview(surface: PhotoSurface?, base: Bitmap?, lin: FujiLuts.LinearImage?, sel: Int, recycleBase: Boolean = false) {
        val preset = FujiLuts.presets.getOrNull(sel - 1) ?: return
        if (surface == null || base == null || base.isRecycled) return
        val photoIndex = index
        filterPool.execute {
            val out = runCatching {
                val lut = FujiLuts.load(this, preset)
                if (lin != null) FujiLuts.applyLinear(lin, lut, 1600)
                else FujiLuts.apply(base, lut, 1600)
            }.getOrNull()
            if (recycleBase) base.takeIf { !it.isRecycled }?.recycle()
            if (out == null) return@execute
            main.post {
                if (isFinishing || isDestroyed || filterMode) return@post
                if (index != photoIndex || filterApplied != sel || filterAppliedPhoto != photoIndex) return@post
                val s = deck.currentSurface() ?: return@post
                if (s.pageIndex != photoIndex) return@post
                s.setFilterBitmap(out, sel)
                filterPreviewBmp = out
                filterPreviewSel = sel
            }
        }
    }

    /** SDR 滤镜另存副本：走查看器同一条 SDR 管线输出普通 8bit JPG，不套 LUT；relay=true 只写缓存且不提示 */
    private fun saveSdrCopy(uri: Uri, relay: Boolean = false, onSaved: ((File?) -> Unit)? = null) {
        if (filterSaving) return
        filterSaving = true
                val app = applicationContext
        val srcFile = if (uri.scheme == "file" || uri.scheme == null) uri.path?.let { File(it) } else null
        val dir = saveDirFor(uri, relay)
        val srcName = srcFile?.name ?: "photo"
        val stem = if (srcName.contains('.')) srcName.substringBeforeLast('.') else srcName
        val tag = if (relay) "_RELAY" else "_SDR"
        var out = File(dir, "${stem}${tag}.jpg")
        var n = 2
        while (out.exists()) {
            out = File(dir, "${stem}${tag}_$n.jpg")
            n++
        }
        editSavePool.execute {
            HeifLoader.prepareForExport()
            var ok = false
            var fail: Throwable? = null
            var full: Bitmap? = null
            try {
                val size = HeifLoader.originalUprightSize(app, uri)
                    ?: throw IllegalStateException("读不到原图尺寸")
                val maxDim = maxOf(size[0], size[1])
                full = HeifLoader.decodeFilterSdrBase(app, uri, maxDim)
                    ?: throw IllegalStateException("SDR 解码失败")
                val tmp = File(dir, out.name + ".tmp")
                val wrote = try {
                    tmp.outputStream().buffered().use { full.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                } finally {
                    full.takeIf { !it.isRecycled }?.recycle()
                    full = null
                }
                if (!wrote) {
                    tmp.delete()
                    throw IllegalStateException("压缩失败")
                }
                if (out.exists()) out.delete()
                if (!tmp.renameTo(out)) {
                    tmp.delete()
                    throw IllegalStateException("写盘失败")
                }
                ok = true
            } catch (t: Throwable) {
                fail = t
                full?.takeIf { !it.isRecycled }?.recycle()
                android.util.Log.w("EditSave", "sdr save failed: ${t.javaClass.simpleName} ${t.message}", t)
            }
            if (!ok && fail != null) android.util.Log.w("EditSave", "sdr give up: ${fail?.message}")
            if (ok && !relay) MediaScannerConnection.scanFile(app, arrayOf(out.absolutePath), arrayOf("image/jpeg"), null)
            main.post {
                filterSaving = false
                if (isFinishing || isDestroyed) return@post
                if (ok) {
                                        onSaved?.invoke(out)
                } else {
                    Toast.makeText(this, "保存副本失败", Toast.LENGTH_SHORT).show()
                    onSaved?.invoke(null)
                }
            }
        }
    }

    /** 另存副本：JPG（质量 95）写到原图同目录，文件名 原名_FUJI_滤镜名.jpg；不覆盖原图 */
    private fun saveFilterCopy(uri: Uri, sel: Int, strength: Int = 100, tone: ToneSettings = ToneSettings(),
                               relay: Boolean = false,
                               onSaved: ((File?) -> Unit)? = null) {
        if (sel == FujiLuts.sdrSelection) {
            if (!tone.isNeutral) saveToneCopy(uri, tone, relay = relay, onSaved = onSaved)
            else saveSdrCopy(uri, relay = relay, onSaved = onSaved)
            return
        }
        if (sel <= 0) {
            if (!tone.isNeutral) saveToneCopy(uri, tone, relay = relay, onSaved = onSaved)
            return
        }
        val preset = FujiLuts.presets.getOrNull(sel - 1) ?: return
        filterSaving = true
                val app = applicationContext
        val uriStr = uri.toString()
        val srcFile = if (uri.scheme == "file" || uri.scheme == null) uri.path?.let { File(it) } else null
        val dir = saveDirFor(uri, relay)
        val srcName = srcFile?.name ?: "photo"
        val stem = if (srcName.contains('.')) srcName.substringBeforeLast('.') else srcName
        val suffix = if (relay) "RELAY" else preset.id.uppercase()
        var out = File(dir, "${stem}_FUJI_${suffix}.jpg")
        var n = 2
        while (out.exists()) {
            out = File(dir, "${stem}_FUJI_${suffix}_$n.jpg")
            n++
        }
        val hdr = runCatching { HeifLoader.isHdrTransfer(app, uri) }.getOrDefault(false)
        val gainHdr = !hdr && runCatching { HeifLoader.isGainMapHdr(app, uri) }.getOrDefault(false)
        filterSavePool.execute {
            // 原分辨率输出位图本身就要 131MB；先释放预览/整图缓存、压缩缩略图 LRU，
            // 避免低内存机型在分配输出位图或 compress 时 OOM
            HeifLoader.prepareForExport()
            var ok = false
            var fail: Throwable? = null
            var attempt = 0
            while (attempt < 2) {
                attempt++
                var outBmp: Bitmap? = null
                try {
                    val lut = FujiLuts.load(app, preset)
                    // 原分辨率另存：按 512 行横向条带解码 + 套 LUT，逐条写进整幅输出位图，
                    // 峰值内存 = 输出位图（7008×4672 约 131MB）+ 一条条带，不缩分辨率。
                    val stripH = 512
                    if (!tone.isNeutral && (hdr || gainHdr)) {
                        // HDR 源 + 影调：统一输出 SDR，走 SDR 底片条带 + SDR LUT + 影调，与预览同源
                        val size = HeifLoader.originalUprightSize(app, uri)
                            ?: throw IllegalStateException("读不到原图尺寸")
                        val outW = size[0]
                        val outH = size[1]
                        val dst = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                        outBmp = dst
                        var y = 0
                        while (y < outH) {
                            val rows = minOf(stripH, outH - y)
                            val strip = HeifLoader.decodeSdrStrip(app, uri, 0, y, outW, rows)
                                ?: throw IllegalStateException("SDR 条带解码失败 @y=$y")
                            try {
                                if (!FujiLuts.applySdrInto(strip, lut, dst, y, strength)) {
                                    throw IllegalStateException("SDR 滤镜条带写入失败 @y=$y")
                                }
                            } finally {
                                if (!strip.isRecycled) strip.recycle()
                            }
                            y += rows
                        }
                    } else if (hdr) {
                        val size = HeifLoader.originalUprightSize(app, uri)
                            ?: throw IllegalStateException("读不到原图尺寸")
                        val outW = size[0]
                        val outH = size[1]
                        val dst = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                        outBmp = dst
                        // 与预览直通底图使用同一个内容峰值（HLG 4.926 / PQ 49.26），
                        // 不让 native 按屏幕峰值(≈4.6)再压一次高光，保证另存与预览一致、高光细节完整
                        val fPeak = HeifLoader.filterLinearPeak(app, uri)
                        var y = 0
                        while (y < outH) {
                            val rows = minOf(stripH, outH - y)
                            val strip = HeifLoader.decodeRegion(app, uri, 0, y, outW, rows, outW, rows, hdr = true, onStart = null, onTile = null, peakOverride = fPeak, fgamut = true)
                            var baseStrip: Bitmap? = null
                            try {
                                if (strength < 100) {
                                    baseStrip = HeifLoader.decodeSdrStrip(app, uri, 0, y, outW, rows)
                                        ?: throw IllegalStateException("SDR 基准条带解码失败 @y=$y")
                                }
                                if (!FujiLuts.applyLinearF16Into(strip, lut, dst, y, fgamut = true, strength = strength, baseStrip = baseStrip)) {
                                    throw IllegalStateException("线性滤镜条带写入失败 @y=$y")
                                }
                            } finally {
                                if (!strip.isRecycled) strip.recycle()
                                baseStrip?.takeIf { !it.isRecycled }?.recycle()
                            }
                            y += rows
                        }
                    } else if (gainHdr && HeifLoader.saveUsesPlatform(app, uri)) {
                        // Apple HEIC 增益图：整图平台底图 + 转正增益图，按 256 行条带满血合成
                        // RGBA_F16 线性（与预览/补丁同口径）→ 按底图原色（P3/sRGB）转 F-Gamut 套 LUT。
                        // 条带减半 + 锚定 buffer 复用，峰值比 512 行版本少约 60MB，避免低内存机型 OOM。
                        val appleStripH = 256
                        val size = HeifLoader.originalUprightSize(app, uri)
                        val maxDim = if (size != null) maxOf(size[0], size[1]) else 8192
                        val full = HeifLoader.decodePlatformFull(app, uri, maxDim)
                            ?: throw IllegalStateException("平台解码失败")
                        try {
                            val gamut0 = FujiLuts.gamutKindOf(full)
                            if (gamut0 < 0) throw IllegalStateException("不支持的 Apple HEIC 色域")
                            val pg = HeifLoader.appleGainOriented(app, uri)
                                ?: throw IllegalStateException("Apple 增益图解码失败")
                            val gp = pg.first
                            val g = pg.second
                            try {
                            val dst = Bitmap.createBitmap(full.width, full.height, Bitmap.Config.ARGB_8888)
                            outBmp = dst
                            val sx = g.width.toFloat() / full.width
                            val sy = g.height.toFloat() / full.height
                            var gainOk = true
                            var y = 0
                            while (y < full.height) {
                                val rows = minOf(appleStripH, full.height - y)
                                val baseStrip = Bitmap.createBitmap(full, 0, y, full.width, rows)
                                val mixBase = if (strength < 100) Bitmap.createBitmap(full, 0, y, full.width, rows) else null
                                var merged: Bitmap? = null
                                val anchored: Bitmap? = try {
                                    merged = JpegImage.composeApple(
                                        baseStrip, g, gp, HeifLoader.FILTER_GAIN_PEAK,
                                        gOriginX = 0f, gOriginY = -y * sy,
                                        gScaleX = sx, gScaleY = sy
                                    )
                                    if (merged != null) {
                                        JpegImage.anchorGainScene(baseStrip, merged, gamut0 == FujiLuts.GAMUT_P3, 1f)
                                    } else null
                                } finally {
                                    if (merged != null && !merged.isRecycled) merged.recycle()
                                    if (!baseStrip.isRecycled) baseStrip.recycle()
                                }
                                if (anchored == null) {
                                    android.util.Log.w("FilterSave", "Apple 增益图锚定失败 @y=$y，退回 SDR 底图")
                                    gainOk = false
                                    break
                                }
                                try {
                                    if (!FujiLuts.applyLinearF16Into(anchored, lut, dst, y, gamut = gamut0, strength = strength, baseStrip = mixBase)) {
                                        android.util.Log.w("FilterSave", "Apple 线性条带写入失败 @y=$y，退回 SDR 底图")
                                        gainOk = false
                                        break
                                    }
                                } finally {
                                    if (!anchored.isRecycled) anchored.recycle()
                                    mixBase?.takeIf { !it.isRecycled }?.recycle()
                                }
                                y += rows
                            }
                            if (!gainOk) {
                                // 与预览/补丁统一兜底：整张走同源平台 SDR 底图，不再出现只写了一半的副本
                                if (!FujiLuts.applySdrInto(full, lut, dst, 0, strength)) {
                                    throw IllegalStateException("Apple SDR 兜底写入失败")
                                }
                            }
                            } finally {
                                if (!g.isRecycled) g.recycle()
                            }
                        } finally {
                            if (!full.isRecycled) full.recycle()
                        }
                    } else if (gainHdr) {
                        // Ultra HDR JPG：按 512 行条带用 BitmapRegionDecoder 解原区域 + 满血增益合成
                        // RGBA_F16 线性（sRGB / P3 原色），转 F-Gamut 后套 LUT。
                        val size = HeifLoader.originalUprightSize(app, uri)
                            ?: throw IllegalStateException("读不到原图尺寸")
                        val outW = size[0]
                        val outH = size[1]
                        val gamut0 = HeifLoader.gainMapGamut(app, uri)
                        val dst = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                        outBmp = dst
                        var gainOk = true
                        var y = 0
                        while (y < outH) {
                            val rows = minOf(stripH, outH - y)
                            // SDR 锚定：区域解码直接用底图骨架 + 增益图高光层，输出场景线性值，
                            // 下游不再做均值归一化或 knee，保证与预览、1:1 补丁完全同口径。
                            val strip = JpegImage.decodeRegion(
                                app, uri, 0, y, outW, rows, outW, rows,
                                hdr = true, peak = HeifLoader.FILTER_GAIN_PEAK,
                                filterAnchor = true, p3 = gamut0 == FujiLuts.GAMUT_P3
                            )
                            if (strip == null) {
                                android.util.Log.w("FilterSave", "增益图锚定解码失败 @y=$y，退回 SDR 底图")
                                gainOk = false
                                break
                            }
                            var baseStrip: Bitmap? = null
                            try {
                                if (strip.config != Bitmap.Config.RGBA_F16) {
                                    android.util.Log.w("FilterSave", "增益图条带未合成 HDR @y=$y，退回 SDR 底图")
                                    gainOk = false
                                    break
                                }
                                if (strength < 100) {
                                    baseStrip = HeifLoader.decodeSdrStrip(app, uri, 0, y, outW, rows)
                                    if (baseStrip == null) {
                                        gainOk = false
                                        break
                                    }
                                }
                                if (!FujiLuts.applyLinearF16Into(strip, lut, dst, y, gamut = gamut0, strength = strength, baseStrip = baseStrip)) {
                                    android.util.Log.w("FilterSave", "增益图线性条带写入失败 @y=$y，退回 SDR 底图")
                                    gainOk = false
                                    break
                                }
                            } finally {
                                if (!strip.isRecycled) strip.recycle()
                                baseStrip?.takeIf { !it.isRecycled }?.recycle()
                            }
                            y += rows
                        }
                        if (!gainOk) {
                            // 与预览/补丁统一兜底：整张改用同源 SDR 底图重新输出
                            y = 0
                            while (y < outH) {
                                val rows = minOf(stripH, outH - y)
                                val strip = HeifLoader.decodeSdrStrip(app, uri, 0, y, outW, rows)
                                    ?: throw IllegalStateException("SDR 兜底条带解码失败 @y=$y")
                                try {
                                    if (!FujiLuts.applySdrInto(strip, lut, dst, y, strength)) {
                                        throw IllegalStateException("SDR 兜底滤镜写入失败 @y=$y")
                                    }
                                } finally {
                                    if (!strip.isRecycled) strip.recycle()
                                }
                                y += rows
                            }
                        }
                    } else if (HeifLoader.saveUsesPlatform(app, uri)) {
                        // 8bit HEIC 走平台解码（颜色与预览一致）：平台没有局部接口，整图一次出
                        val size = HeifLoader.originalUprightSize(app, uri)
                        val maxDim = if (size != null) maxOf(size[0], size[1]) else 8192
                        val full = HeifLoader.decodePlatformFull(app, uri, maxDim)
                            ?: throw IllegalStateException("平台解码失败")
                        try {
                            val dst = Bitmap.createBitmap(full.width, full.height, Bitmap.Config.ARGB_8888)
                            outBmp = dst
                            if (!FujiLuts.applySdrInto(full, lut, dst, 0, strength)) {
                                throw IllegalStateException("SDR 滤镜整图写入失败")
                            }
                        } finally {
                            if (!full.isRecycled) full.recycle()
                        }
                    } else {
                        val size = HeifLoader.originalUprightSize(app, uri)
                            ?: throw IllegalStateException("读不到原图尺寸")
                        val outW = size[0]
                        val outH = size[1]
                        val dst = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                        outBmp = dst
                        var y = 0
                        while (y < outH) {
                            val rows = minOf(stripH, outH - y)
                            val strip = HeifLoader.decodeSdrStrip(app, uri, 0, y, outW, rows)
                                ?: throw IllegalStateException("条带解码失败 @y=$y")
                            try {
                                if (strip.width != outW || strip.height != rows) {
                                    throw IllegalStateException("条带尺寸不符 ${strip.width}x${strip.height} != ${outW}x$rows")
                                }
                                if (!FujiLuts.applySdrInto(strip, lut, dst, y, strength)) {
                                    throw IllegalStateException("SDR 滤镜条带写入失败 @y=$y")
                                }
                            } finally {
                                if (!strip.isRecycled) strip.recycle()
                            }
                            y += rows
                        }
                    }
                    val rendered = outBmp ?: throw IllegalStateException("渲染失败")
                    if (!tone.isNeutral) ToneGrading.applyInPlace(rendered, tone)
                    android.util.Log.i("FilterSave", "render ${rendered.width}x${rendered.height} hdr=$hdr gain=$gainHdr attempt=$attempt")
                    val tmp = File(dir, out.name + ".tmp")
                    val wrote = try {
                        tmp.outputStream().buffered().use { rendered.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                    } finally {
                        rendered.recycle()
                        outBmp = null
                    }
                    if (!wrote) {
                        tmp.delete()
                        throw IllegalStateException("压缩失败")
                    }
                    if (out.exists()) out.delete()
                    if (!tmp.renameTo(out)) {
                        tmp.delete()
                        throw IllegalStateException("写盘失败")
                    }
                    ok = true
                    break
                } catch (t: Throwable) {
                    runCatching { outBmp?.recycle() }
                    outBmp = null
                    fail = t
                    android.util.Log.w("FilterSave", "save failed attempt=$attempt: ${t.javaClass.simpleName} ${t.message}", t)
                    if (t !is OutOfMemoryError) break
                    System.gc()
                }
            }
            if (!ok && fail != null) android.util.Log.w("FilterSave", "give up: ${fail?.message}")
            if (ok && !relay) {
                MediaScannerConnection.scanFile(app, arrayOf(out.absolutePath), arrayOf("image/jpeg"), null)
            }
            main.post {
                filterSaving = false
                if (isFinishing || isDestroyed) return@post
                if (ok) {
                    filterPrefs.edit().putInt("fuji_saved:$uriStr", sel).apply()
                                        onSaved?.invoke(out)
                } else {
                    Toast.makeText(this, "保存副本失败", Toast.LENGTH_SHORT).show()
                    onSaved?.invoke(null)
                }
            }
        }
    }

    // ------------------------------------------------------------------ 统一编辑（裁切 + 滤镜强度）


    private fun openEditEditor() {
        if (editMode || index !in uris.indices || isVideoAt(index)) return
        val surface = deck.currentSurface() ?: return
        val surfaceBase = surface.displayBitmap() ?: return
        if (surfaceBase.isRecycled) return
        if (liveTapped) stopLiveTap()
        val uri = uris.getOrNull(index)
        val uriStr = uri?.toString()
        val hlgHdr = uri != null && runCatching { HeifLoader.isHdrTransfer(this, uri) }.getOrDefault(false)
        val gainHdr = !hlgHdr && uri != null &&
            runCatching { HeifLoader.isGainMapHdr(this, uri) }.getOrDefault(false)
        // 查看器的 HDR/SDR 只是「原图 / SDR 滤镜」两档；编辑页的「原图」始终是完整 HDR 原图。
        // 外部停在 SDR 时，优先借用已备好的 HDR companion，没有则先拿 SDR 顶上、后台换回 HDR。
        val hdrSource = (hlgHdr || gainHdr) && hdrSupported
        val companionHdr = if (hdrSource && !useHdr && uri != null)
            HeifLoader.peekCompanion(uri, fullMaxDim(index), true)?.bitmap?.takeIf { !it.isRecycled }
        else null
        val base = companionHdr ?: surfaceBase
        editMode = true
        editGen++
        editLinToken++
        editBaseToken++
        editBase = base
        editBaseOwned = false
        editLinear = null
        editLinFailed = false
        editSdrToken++
        editSdrLoading = false
        editSdrFailed = false
        editSdrOnReady = null
        editSheet.setInsets(insetTopPx, insetBottomPx)
        editIsHdr = hlgHdr || gainHdr
        editGainHdr = gainHdr
        val savedSel = if (uriStr != null) filterPrefs.getInt("fuji:" + uriStr, 0) else 0
        var restored = savedSel.coerceIn(0, FujiLuts.sdrSelection)
        if (!editIsHdr && restored == FujiLuts.sdrSelection) restored = 0
        val restoredInt = if (uriStr != null) filterPrefs.getInt("fuji_intensity:" + uriStr, 100).coerceIn(0, 100) else 100
        val restoredCrop = if (uriStr != null) decodeCrop(filterPrefs.getString("crop:" + uriStr, null)) ?: CropState() else CropState()
        editSelection = restored
        editPreSelection = restored
        editIntensity = restoredInt
        editPreIntensity = restoredInt
        editToneAvailable = true
        val savedTone = if (uriStr != null)
            ToneSettings.decode(filterPrefs.getString("tone:" + uriStr, null)) else ToneSettings()
        editTone = savedTone
        editPreTone = savedTone
        hideChrome(now = true)
        setSystemBarsVisible(true)
        hideForFilterEdit(true)
        root.bringChildToFront(editSheet)
        val srcSize = if (uri != null) runCatching { HeifLoader.originalUprightSize(this, uri) }.getOrNull() else null
        editSrcW = srcSize?.getOrNull(0) ?: base.width
        editSrcH = srcSize?.getOrNull(1) ?: base.height
        editSheet.setSourceSize(editSrcW, editSrcH)
        editSheet.open(base, restored, restoredCrop, hdr = editIsHdr,
            initialTone = savedTone, toneAvailable = true)
        if (restored > 0 && restoredInt > 0) {
            requestEditPreview(restored, restoredInt, true)
        } else if (!savedTone.isNeutral) {
            requestEditPreview(0, 100, true)
        }
        if (hdrSource && !useHdr && companionHdr == null && uri != null) {
            val hdrUri = uri
            val token = ++editBaseToken
            editPool.execute {
                val hdr = runCatching { HeifLoader.decodePreview(this, hdrUri, true, peak) }
                    .getOrNull()?.bitmap?.takeIf { !it.isRecycled } ?: return@execute
                main.post {
                    if (!editMode || token != editBaseToken || editLinFailed || isFinishing || isDestroyed) {
                        if (!hdr.isRecycled) hdr.recycle()
                        return@post
                    }
                    val old = editBase
                    val oldOwned = editBaseOwned
                    editBase = hdr
                    editBaseOwned = true
                    editSheet.setBase(hdr)
                    if (oldOwned && old != null && old !== hdr && !old.isRecycled) old.recycle()
                    // 底图从 SDR 换回 HDR 后，已有滤镜/影调的预览也要按新底图重算，避免原图与滤镜颜色不一致
                    if (editSelection > 0 || !editTone.isNeutral) retriggerEditAfterLinear()
                }
            }
        }
        if (editIsHdr && uri != null && !gainHdr) {
            val token = ++editLinToken
            editPool.execute {
                val lin = runCatching {
                    val bmp = HeifLoader.decodeFilterLinear(this, uri, 1600)
                        ?: return@runCatching null
                    val l = FujiLuts.toLinear(bmp, fgamut = true)
                    bmp.recycle()
                    l
                }.getOrNull()
                main.post {
                    if (!editMode || token != editLinToken || isFinishing || isDestroyed) return@post
                    if (lin != null) {
                        editLinear = lin
                        editSheet.setLinear(lin)
                        retriggerEditAfterLinear()
                    } else {
                        editLinFailed = true
                        retriggerEditAfterLinear()
                    }
                }
                if (lin != null) {
                    val full = runCatching {
                        val bmp = HeifLoader.decodeFilterLinear(this, uri, 1600, preferPreview = false)
                            ?: return@runCatching null
                        val l = FujiLuts.toLinear(bmp, fgamut = true)
                        bmp.recycle()
                        l
                    }.getOrNull()
                    if (full != null) main.post {
                        if (!editMode || token != editLinToken || isFinishing || isDestroyed) return@post
                        editLinear = full
                        editSheet.setLinear(full)
                        retriggerEditAfterLinear()
                    }
                }
            }
        } else if (gainHdr && uri != null) {
            val token = ++editLinToken
            editPool.execute {
                val lin = runCatching {
                    val g = HeifLoader.decodeFilterGainLinear(this, uri, 1600)
                        ?: return@runCatching null
                    val l = FujiLuts.toLinear(g.bitmap, gamut = g.gamut)
                    if (!g.bitmap.isRecycled) g.bitmap.recycle()
                    l
                }.getOrNull()
                if (lin == null) {
                    val sdr = runCatching { HeifLoader.decodeFilterSdrBase(this, uri, 1600) }.getOrNull()
                    main.post {
                        if (!editMode || token != editLinToken || isFinishing || isDestroyed) {
                            sdr?.takeIf { !it.isRecycled }?.recycle()
                            return@post
                        }
                        editLinFailed = true
                        if (sdr != null) {
                            editBase = sdr
                            editBaseOwned = true
                            editSheet.setBase(sdr)
                        }
                        retriggerEditAfterLinear()
                    }
                    return@execute
                }
                main.post {
                    if (!editMode || token != editLinToken || isFinishing || isDestroyed) return@post
                    editLinear = lin
                    editSheet.setLinear(lin)
                    retriggerEditAfterLinear()
                }
            }
        }
        if (uri != null && editIsHdr) {
            val thumbUri = uri
            editPool.execute {
                val th = runCatching { HeifLoader.decodeFilterSdrBase(this, thumbUri, 240) }.getOrNull()
                main.post {
                    if (!editMode || isFinishing || isDestroyed) {
                        th?.takeIf { !it.isRecycled }?.recycle()
                    } else {
                        editSheet.setSdrThumb(th)
                    }
                }
            }
            // 提前备好 1600 SDR 底图：HDR 一旦调影调就切到 SDR 链路（预览与导出同为 SDR）
            ensureEditSdrBase(uri) {
                if (editMode && editIsHdr && !editTone.isNeutral) {
                    requestEditPreview(editSheet.currentSelection(), editSheet.currentIntensity(), true)
                }
            }
        }
    }

    /** HDR 源在影调链路下使用的 SDR 预览底图（1600），只解码一次并缓存 */
    private fun ensureEditSdrBase(uri: Uri, onReady: (() -> Unit)? = null) {
        val cached = editSdrCache
        if (cached != null && !cached.isRecycled) {
            onReady?.invoke()
            return
        }
        if (editSdrFailed) return
        if (onReady != null) editSdrOnReady = onReady
        if (editSdrLoading) return
        editSdrLoading = true
        val token = editSdrToken
        editPool.execute {
            val bmp = runCatching { HeifLoader.decodeFilterSdrBase(this, uri, 1600) }.getOrNull()
            main.post {
                editSdrLoading = false
                if (!editMode || token != editSdrToken || isFinishing || isDestroyed) {
                    bmp?.takeIf { !it.isRecycled }?.recycle()
                    editSdrOnReady = null
                    return@post
                }
                if (bmp == null) {
                    editSdrFailed = true
                    editSdrOnReady = null
                    return@post
                }
                val old = editSdrCache
                editSdrCache = bmp
                if (old != null && old !== bmp && !old.isRecycled) old.recycle()
                val cb = editSdrOnReady
                editSdrOnReady = null
                cb?.invoke()
                retryPendingCompare()
            }
        }
    }

    // ------------------------------------------------------------------ 原图对比基准（当前页参数归零）

    private fun retryPendingCompare() {
        val p = pendingCompare ?: return
        if (!editMode) {
            pendingCompare = null
            return
        }
        requestCompareBaseline(p.sel, p.inten, p.tone, p.key)
    }

    private fun deliverCompareBaseline(out: Bitmap?, gen: Int, key: String, stateCrop: CropState) {
        if (out == null) return
        if (!editMode || gen != editCompareGen || isFinishing || isDestroyed) {
            if (!out.isRecycled) out.recycle()
            return
        }
        out.setHasAlpha(false)
        main.post {
            if (!editMode || gen != editCompareGen || isFinishing || isDestroyed) {
                if (!out.isRecycled) out.recycle()
                return@post
            }
            editSheet.acceptCompareBaseline(out, key, stateCrop)
        }
    }

    private fun copyOwned(src: Bitmap): Bitmap? = runCatching {
        if (src.config == Bitmap.Config.RGBA_F16) src.copy(Bitmap.Config.RGBA_F16, false)
        else src.copy(Bitmap.Config.ARGB_8888, false)
    }.getOrNull()

    /**
     * 生成「当前页参数归零」的对比基准：
     * - 滤镜页：sel=0（无滤镜），保留当前三路影调与裁剪；
     * - 阴影 / 中间调 / 高光页：只把当前这一路归零，保留其余两路、滤镜与裁剪。
     */
    private fun requestCompareBaseline(sel: Int, inten: Int, toneReq: ToneSettings, key: String) {
        if (!editMode) return
        val crop = editSheet.currentCrop()
        val tone = if (editToneAvailable) toneReq else ToneSettings()
        val hasTone = !tone.isNeutral

        // 无滤镜、无影调：直接回到底图 + 裁剪矩阵显示
        if ((sel <= 0 || inten <= 0) && !hasTone) {
            pendingCompare = null
            editCompareGen++
            editSheet.acceptCompareBaseline(null, key, crop)
            return
        }

        val gen = ++editCompareGen
        pendingCompare = null
        val sdrSel = sel == FujiLuts.sdrSelection

        // 1. 原图 + HDR + 影调：在线性 HDR 域调色，与当前预览 / 导出同源
        if (editIsHdr && sel <= 0 && hasTone && !editLinFailed) {
            val lin = editLinear
            if (lin == null) {
                pendingCompare = PendingCompare(sel, inten, tone, key, crop)
                return
            }
            editPool.execute {
                if (!editMode || gen != editCompareGen) return@execute
                val hdrOut = useHdrTonePreview()
                val out = runCatching {
                    val hiLin = FujiLuts.scaled(lin, 1600)
                    val full = (if (hdrOut) ToneGrading.applyLinearPreviewHdr(hiLin, tone)
                                else ToneGrading.applyLinearPreview(hiLin, tone))
                        ?: return@runCatching null
                    if (crop.isIdentity) full else {
                        val cut = if (hdrOut) CropMath.renderCroppedF16(full, crop)
                                  else CropMath.renderCropped(full, crop)
                        if (cut != null && cut !== full) {
                            full.takeIf { !it.isRecycled }?.recycle()
                            cut
                        } else full
                    }
                }.getOrNull()
                deliverCompareBaseline(out, gen, key, crop)
            }
            return
        }

        // 2. 准备底图：HDR + 影调 / SDR 芯片走 SDR 底图，其余走编辑底图
        val needSdr = editIsHdr && (hasTone || sdrSel)
        val base = if (needSdr) editSdrCache?.takeIf { !it.isRecycled }
                   else editBase?.takeIf { !it.isRecycled }
        if (base == null) {
            pendingCompare = PendingCompare(sel, inten, tone, key, crop)
            val uri = uris.getOrNull(index)
            if (needSdr && uri != null) ensureEditSdrBase(uri)
            return
        }

        val hdrTone = editIsHdr && hasTone

        // 3. 无滤镜（含 HDR + 影调、SDR 芯片 + 影调）：只套影调
        if (sel <= 0 || inten <= 0 || (hdrTone && sdrSel)) {
            editPool.execute {
                if (!editMode || gen != editCompareGen) return@execute
                val out = runCatching {
                    val src = cachedPreviewBase(base, crop, 1600)
                    applyTone(src, tone, recycleSrc = false)
                }.getOrNull()
                deliverCompareBaseline(out, gen, key, crop)
            }
            return
        }

        // 4. SDR 滤镜芯片、无影调：显示 SDR 底图（保持当前裁剪）
        if (sdrSel) {
            editPool.execute {
                if (!editMode || gen != editCompareGen) return@execute
                val out = runCatching {
                    val src = cachedPreviewBase(base, crop, 1600)
                    copyOwned(src)
                }.getOrNull()
                deliverCompareBaseline(out, gen, key, crop)
            }
            return
        }

        val preset = FujiLuts.presets.getOrNull(sel - 1)
        if (preset == null) {
            editPool.execute {
                if (!editMode || gen != editCompareGen) return@execute
                val out = runCatching { copyOwned(cachedPreviewBase(base, crop, 1600)) }.getOrNull()
                deliverCompareBaseline(out, gen, key, crop)
            }
            return
        }

        // 5. HDR 无影调滤镜：走线性直通 LUT
        val lin = if (editIsHdr && !hasTone) editLinear else null
        if (editIsHdr && !hasTone && lin == null && !editLinFailed) {
            pendingCompare = PendingCompare(sel, inten, tone, key, crop)
            return
        }
        if (lin != null) {
            val mixBase = editBase
            editPool.execute {
                if (!editMode || gen != editCompareGen) return@execute
                val out = runCatching {
                    val lut = FujiLuts.load(this, preset)
                    val raw = FujiLuts.applyLinear(lin, lut, 1600)
                    val full = if (inten >= 100 || mixBase == null) raw
                               else FujiLuts.applyPreviewWithStrength(mixBase, raw, inten)
                    if (crop.isIdentity) full else {
                        val cut = CropMath.renderCropped(full, crop)
                        if (cut != null && cut !== full) {
                            full.takeIf { !it.isRecycled }?.recycle()
                            cut
                        } else full
                    }
                }.getOrNull()
                deliverCompareBaseline(out, gen, key, crop)
            }
            return
        }

        // 6. SDR 滤镜（HDR + 影调也走这条，与预览 / 导出一致）
        editPool.execute {
            if (!editMode || gen != editCompareGen) return@execute
            val out = runCatching {
                val lut = FujiLuts.load(this, preset)
                val src = cachedPreviewBase(base, crop, 1600)
                val raw = FujiLuts.apply(src, lut, 1600)
                val filtered = if (inten >= 100) raw
                               else FujiLuts.applyPreviewWithStrength(src, raw, inten)
                if (hasTone) applyTone(filtered, tone, recycleSrc = true) else filtered
            }.getOrNull()
            deliverCompareBaseline(out, gen, key, crop)
        }
    }

    private fun onEditFilterChanged(sel: Int, inten: Int, final: Boolean) {
        if (!editMode) return
        editSelection = sel
        editIntensity = inten
        requestEditPreview(sel, inten, final)
    }

    private fun onEditToneChanged(tone: ToneSettings, final: Boolean) {
        if (!editMode) return
        if (!editToneAvailable) {
            editTone = ToneSettings()
            return
        }
        editTone = tone
        if (final) {
            // 松手：让当前高清瓦片用最终参数出最后一帧，再完整重算 480/1600
            requestTonePatchFrame()
            requestEditPreview(editSelection, editIntensity, true)
        } else {
            // 视口高清瓦片已覆盖可见区域时，不再同时重算整张低清快帧，避免抢 CPU 掉帧
            if (tonePatchSession == null) requestTonePreviewFast(tone)
            // 手指持续不离开屏幕：只对缓存的视口高清底片重套影调，保持细节清晰跟手
            requestTonePatchFrame()
        }
    }

    /**
     * 对一张位图应用影调；[recycleSrc] 表示 src 是本次临时结果、可回收。
     * 未开启影调时原样返回 src。
     */
    private fun applyTone(src: Bitmap, tone: ToneSettings, recycleSrc: Boolean, preview: Boolean = false): Bitmap? {
        if (tone.isNeutral) return src
        val out = runCatching {
            if (preview) ToneGrading.applyPreview(src, tone) else ToneGrading.apply(src, tone)
        }.getOrNull()
        if (out == null) return null
        if (recycleSrc && out !== src && !src.isRecycled) src.recycle()
        return out
    }

    /**
     * 三路影调实时预览是否走真正的 HDR 显示通道：
     * HDR 原图 + 当前窗口已按 HDR 上屏且系统有 HDR 余量时，输出 RGBA_F16 线性扩展色域；
     * 否则（SDR 屏幕 / 未开 HDR 窗口 / SDR 原图）仍走 SDR 软肩兜底。
     */
    private fun useHdrTonePreview(): Boolean =
        editIsHdr && JpegImage.hdrWindow && !JpegImage.sdrTonemap

    /**
     * 影调拖动跟手帧：复用当前滤镜/原图的 960 未调色底图，只做 OKLab 影调 + 抖动，
     * 不重跑 LUT，保证拖动跟手的同时预览清晰不糊。松手后的 1600 与完整底图由 requestEditPreview 补齐。
     */
    private fun requestTonePreviewFast(tone: ToneSettings) {
        if (!editMode) return
        ensureEditCropHi()
        val gen = ++editGen
        val sel = editSelection
        val inten = editIntensity
        if (sel <= 0 && tone.isNeutral) {
            editSheet.clearPreview()
            return
        }
        // HDR 把影调拖回 0：立即回到当前滤镜的无影调预览（有 LUT 走线性 HDR 快帧，松手后再补高清）
        if (editIsHdr && tone.isNeutral) {
            requestEditPreview(sel, inten, false)
            return
        }
        // 原图 + HDR + 三路影调：在 HDR 线性域调色；
        // 有 HDR 显示余量时直接出 RGBA_F16 真 HDR，否则压回 SDR 底图兜底
        if (editIsHdr && sel <= 0 && !tone.isNeutral && !editLinFailed) {
            val lin = editLinear ?: return
            val crop = editSheet.currentCrop()
            val hdrOut = useHdrTonePreview()
            editPool.execute {
                if (!editMode || gen != editGen) return@execute
                val out = runCatching {
                    val srcLin = linearScaled960(lin)
                    val full = (if (hdrOut) ToneGrading.applyLinearPreviewHdr(srcLin, tone)
                                else ToneGrading.applyLinearPreview(srcLin, tone))
                        ?: return@runCatching null
                    if (crop.isIdentity) full else {
                        val cut = if (hdrOut) CropMath.renderCroppedF16(full, crop)
                                  else CropMath.renderCropped(full, crop)
                        if (cut != null && cut !== full) { full.recycle(); cut } else full
                    }
                }.getOrNull() ?: return@execute
                if (out.isRecycled) return@execute
                out.setHasAlpha(false)
                main.post {
                    if (!editMode || gen != editGen || isFinishing || isDestroyed) {
                        if (!out.isRecycled) out.recycle()
                        return@post
                    }
                    editSheet.setCroppedPreview(out, owned = true)
                }
            }
            return
        }
        val base = if (editIsHdr) {
            val sdr = editSdrCache?.takeIf { !it.isRecycled }
            if (sdr == null) {
                val uri = uris.getOrNull(index)
                if (uri != null) ensureEditSdrBase(uri) {
                    if (editMode && editIsHdr && !editTone.isNeutral) {
                        requestEditPreview(editSheet.currentSelection(), editSheet.currentIntensity(), true)
                    }
                }
                return
            }
            sdr
        } else {
            editBase?.takeIf { !it.isRecycled } ?: return
        }
        val crop = editSheet.currentCrop()
        val hi = editCropHiFor(crop)
        val previewDim = if (hi != null) 1280 else 960
        val key = "$sel|$inten|$crop|${if (editIsHdr) "hdr-sdr" else "sdr"}|${System.identityHashCode(hi)}"
        val noFilter = sel <= 0 || inten <= 0
        val preset = if (noFilter) null else FujiLuts.presets.getOrNull(sel - 1)
        if (!noFilter && preset == null) return
        editPool.execute {
            if (!editMode || gen != editGen) return@execute
            val untoned = runCatching {
                if (noFilter) {
                    cachedPreviewBase(base, crop, previewDim)
                } else {
                    val cached = editToneBase960
                    if (editToneBaseKey == key && cached != null && !cached.isRecycled) {
                        cached
                    } else {
                        val lut = FujiLuts.load(this, preset!!)
                        val b = cachedPreviewBase(base, crop, previewDim)
                        val raw = FujiLuts.apply(b, lut, previewDim)
                        val filtered = if (inten >= 100) raw else FujiLuts.applyPreviewWithStrength(b, raw, inten)
                        editToneBase960?.takeIf { !it.isRecycled && it !== filtered }?.recycle()
                        editToneBase960 = filtered
                        editToneBaseKey = key
                        filtered
                    }
                }
            }.getOrNull() ?: return@execute
            if (untoned.isRecycled) return@execute
            val out = try {
                applyTone(untoned, tone, recycleSrc = false, preview = true)?.let { r ->
                    if (r === untoned) untoned.copy(Bitmap.Config.ARGB_8888, false) else r
                }
            } catch (_: Throwable) {
                null
            }
            if (out == null || out.isRecycled) return@execute
            out.setHasAlpha(false)
            main.post {
                if (!editMode || gen != editGen || isFinishing || isDestroyed) {
                    if (!out.isRecycled) out.recycle()
                    return@post
                }
                editSheet.setCroppedPreview(out, owned = true)
            }
        }
    }

    /** 两段渐进预览：final=false 只出 480 跟手；final=true 再补 1600 高清 */
    private fun requestEditPreview(sel: Int, inten: Int, final: Boolean) {
        if (!editMode) return
        ensureEditCropHi()
        val gen = ++editGen
        val tone = if (editToneAvailable) editTone else ToneSettings()
        val hasTone = !tone.isNeutral
        // 原图（无 LUT）+ HDR + 三路影调：保留 HDR 线性母版，在 HDR 色彩空间里调色；
        // 设备支持 HDR 显示时实时预览直接出 RGBA_F16 线性扩展色域（不做 SDR 软肩映射）
        if (editIsHdr && sel <= 0 && hasTone && !editLinFailed) {
            val lin = editLinear ?: return
            val crop = editSheet.currentCrop()
            val identity = crop.isIdentity
            val hdrOut = useHdrTonePreview()
            editPool.execute {
                if (!editMode || gen != editGen) return@execute
                val fast = runCatching {
                    val b = (if (hdrOut) ToneGrading.applyLinearPreviewHdr(linearScaled480(lin), tone)
                             else ToneGrading.applyLinearPreview(linearScaled480(lin), tone))
                        ?: return@runCatching null
                    if (identity) b else {
                        val cut = if (hdrOut) CropMath.renderCroppedF16(b, crop)
                                  else CropMath.renderCropped(b, crop)
                        if (cut != null && cut !== b) { b.recycle(); cut } else b
                    }
                }.getOrNull()
                if (fast != null) main.post {
                    if (!editMode || gen != editGen || isFinishing || isDestroyed) {
                        if (!fast.isRecycled) fast.recycle()
                        return@post
                    }
                    editSheet.setCroppedPreview(fast, owned = true)
                }
                if (!final) return@execute
                val hiFull = runCatching {
                    val hiLin = FujiLuts.scaled(lin, 1600)
                    if (hdrOut) ToneGrading.applyLinearPreviewHdr(hiLin, tone)
                    else ToneGrading.applyLinearPreview(hiLin, tone)
                }.getOrNull()
                val hiCrop = runCatching {
                    if (hiFull == null) null
                    else if (identity) hiFull
                    else if (hdrOut) CropMath.renderCroppedF16(hiFull, crop)
                    else CropMath.renderCropped(hiFull, crop)
                }.getOrNull()
                if (!editMode || gen != editGen) {
                    hiFull?.takeIf { !it.isRecycled }?.recycle()
                    hiCrop?.takeIf { !it.isRecycled && it !== hiFull }?.recycle()
                    return@execute
                }
                if (hiFull != null && hiCrop != null) main.post {
                    if (!editMode || gen != editGen || isFinishing || isDestroyed) {
                        hiFull.takeIf { !it.isRecycled }?.recycle()
                        hiCrop.takeIf { !it.isRecycled && it !== hiFull }?.recycle()
                        return@post
                    }
                    editSheet.setPreviewPair(hiFull, hiCrop, owned = true)
                } else if (hiFull != null) main.post {
                    if (!editMode || gen != editGen || isFinishing || isDestroyed) {
                        if (!hiFull.isRecycled) hiFull.recycle()
                        return@post
                    }
                    hiFull.setHasAlpha(false)
                    editSheet.setCroppedPreview(hiFull, owned = true)
                }
            }
            return
        }
        val hdrTone = editIsHdr && hasTone
        // HDR + 富士 LUT 等带影调：切到 SDR 底图走 SDR 链路，保证预览与导出（SDR）一致
        val base = if (hdrTone) {
            val sdr = editSdrCache?.takeIf { !it.isRecycled }
            if (sdr == null) {
                val sdrUri = uris.getOrNull(index)
                if (sdrUri != null) ensureEditSdrBase(sdrUri) {
                    if (editMode && editIsHdr && !editTone.isNeutral) {
                        requestEditPreview(editSheet.currentSelection(), editSheet.currentIntensity(), true)
                    }
                }
                return
            }
            sdr
        } else {
            editBase?.takeIf { !it.isRecycled } ?: return
        }
        val crop = editSheet.currentCrop()
        val identity = crop.isIdentity
        if (sel <= 0 || inten <= 0 || (hdrTone && sel == FujiLuts.sdrSelection)) {
            if (!hasTone) {
                editSheet.clearPreview()
                return
            }
            // 原图 + 影调：SDR 原图直接走影调，不经过 LUT
            editPool.execute {
                if (!editMode || gen != editGen) return@execute
                fun toneCrop(src: Bitmap): Bitmap? = applyTone(src, tone, recycleSrc = false)
                val fastDim = if (editCropHiFor(crop) != null) 960 else 480
                val fastOut = runCatching { toneCrop(cachedPreviewBase(base, crop, fastDim)) }.getOrNull()
                if (fastOut != null) main.post {
                    if (!editMode || gen != editGen || isFinishing || isDestroyed) {
                        if (!fastOut.isRecycled) fastOut.recycle()
                        return@post
                    }
                    editSheet.setCroppedPreview(fastOut, owned = true)
                }
                if (final) {
                    val hiCrop = runCatching { toneCrop(cachedPreviewBase(base, crop, 1600)) }.getOrNull()
                    val hiFull = runCatching {
                        if (identity) hiCrop else toneCrop(fullFilterBase(base))
                    }.getOrNull()
                    if (!editMode || gen != editGen) {
                        hiCrop?.takeIf { !it.isRecycled }?.recycle()
                        hiFull?.takeIf { !it.isRecycled && it !== hiCrop }?.recycle()
                        return@execute
                    }
                    if (hiCrop != null && hiFull != null) main.post {
                        if (!editMode || gen != editGen || isFinishing || isDestroyed) {
                            hiCrop.takeIf { !it.isRecycled }?.recycle()
                            hiFull.takeIf { !it.isRecycled && it !== hiCrop }?.recycle()
                            return@post
                        }
                        editSheet.setPreviewPair(hiFull, hiCrop, owned = true)
                    }
                }
            }
            return
        }
        if (sel == FujiLuts.sdrSelection) {
            val uri = uris.getOrNull(index)
            if (uri == null) return
            val hdrSource = editIsHdr
            if (hdrSource && editSdrCache?.takeIf { !it.isRecycled } == null) {
                ensureEditSdrBase(uri) {
                    if (editMode) requestEditPreview(editSelection, editIntensity, true)
                }
                return
            }
            editPool.execute {
                if (!editMode || gen != editGen) return@execute
                val sdrFull: Bitmap? = if (!hdrSource) {
                    base
                } else {
                    editSdrCache?.takeIf { !it.isRecycled }
                }
                if (sdrFull == null || sdrFull.isRecycled) {
                    if (editMode && gen == editGen) main.post {
                        if (editMode && gen == editGen && !isFinishing && !isDestroyed) editSheet.clearPreview()
                    }
                    return@execute
                }
                val cropped = runCatching {
                    if (identity) sdrFull else CropMath.renderCropped(sdrFull, crop) ?: sdrFull
                }.getOrNull() ?: sdrFull
                if (!editMode || gen != editGen) {
                    if (cropped !== sdrFull && !cropped.isRecycled) cropped.recycle()
                    return@execute
                }
                val ownedCrop = cropped !== sdrFull
                if (hasTone) {
                    val fullOut = runCatching {
                        applyTone(sdrFull, tone, recycleSrc = false)
                    }.getOrNull()
                    val cropOut = if (identity) fullOut else runCatching {
                        applyTone(cropped, tone, recycleSrc = ownedCrop)
                    }.getOrNull()
                    if (identity && ownedCrop && !cropped.isRecycled) cropped.recycle()
                    if (fullOut == null || cropOut == null) {
                        if (fullOut != null && fullOut !== cropOut && !fullOut.isRecycled) fullOut.recycle()
                        if (cropOut != null && cropOut !== cropped && !cropOut.isRecycled) cropOut.recycle()
                        if (!ownedCrop && cropped !== sdrFull && !cropped.isRecycled) cropped.recycle()
                        return@execute
                    }
                    main.post {
                        if (!editMode || gen != editGen || isFinishing || isDestroyed) {
                            if (!fullOut.isRecycled) fullOut.recycle()
                            if (cropOut !== fullOut && !cropOut.isRecycled) cropOut.recycle()
                            return@post
                        }
                        editSheet.setPreviewPair(fullOut, cropOut, owned = true)
                    }
                    return@execute
                }
                // HDR 源：裁剪页显示 SDR 全图（缓存归 editSdrCache 所有，不交给编辑层回收）
                // SDR 源：full === base，编辑层内部自动走原图底图
                main.post {
                    if (!editMode || gen != editGen || isFinishing || isDestroyed) {
                        if (ownedCrop && !cropped.isRecycled) cropped.recycle()
                        return@post
                    }
                    editSheet.setPreviewPair(
                        sdrFull, cropped,
                        ownedFull = false,
                        ownedCropped = ownedCrop
                    )
                }
            }
            return
        }
        val preset = FujiLuts.presets.getOrNull(sel - 1) ?: return
        val lin = if (hdrTone) null else editLinear
        if (editIsHdr && !hasTone && lin == null && !editLinFailed) return
        editPool.execute {
            if (!editMode || gen != editGen) return@execute
            val lut = runCatching { FujiLuts.load(this, preset) }.getOrNull() ?: return@execute
            fun toneOut(src: Bitmap?): Bitmap? {
                if (src == null) return null
                if (!hasTone) return src
                return applyTone(src, tone, recycleSrc = true)
            }

            // 跟手首帧：SDR 先裁切、再对裁切结果套滤镜；HDR 直通线性域先出线性图再裁切。
            // 裁切底图缓存后切滤镜不再重复裁切/缩放；强度 100 时不需要混合底图。
            val fastCropRaw = runCatching {
                if (lin != null) {
                    val rawFull = FujiLuts.applyLinear(linearScaled480(lin), lut, 480)
                    val rawCrop = if (identity) rawFull else {
                        val cut = CropMath.renderCropped(rawFull, crop)
                        if (cut != null) {
                            if (cut !== rawFull) rawFull.takeIf { !it.isRecycled }?.recycle()
                            cut
                        } else rawFull
                    }
                    if (inten >= 100) rawCrop else {
                        val baseCrop = cachedPreviewBase(base, crop, 480)
                        FujiLuts.applyPreviewWithStrength(baseCrop, rawCrop, inten)
                    }
                } else {
                    val fastDim = if (editCropHiFor(crop) != null) 960 else 480
                    val baseCrop = cachedPreviewBase(base, crop, fastDim)
                    val raw = FujiLuts.apply(baseCrop, lut, fastDim)
                    if (inten >= 100) raw else FujiLuts.applyPreviewWithStrength(baseCrop, raw, inten)
                }
            }.getOrNull()
            val fastCrop = toneOut(fastCropRaw)
            if (!editMode || gen != editGen) {
                fastCrop?.takeIf { !it.isRecycled }?.recycle()
                return@execute
            }
            if (fastCrop != null) main.post {
                if (!editMode || gen != editGen || isFinishing || isDestroyed) {
                    if (!fastCrop.isRecycled) fastCrop.recycle()
                    return@post
                }
                editSheet.setCroppedPreview(fastCrop, owned = true)
            }

            if (final) {
                if (lin != null) {
                    // HDR 直通线性：完整画面先算一次，裁切预览由它裁出，避免第二次套滤镜
                    val hiFull = runCatching {
                        val raw = FujiLuts.applyLinear(lin, lut, 1600)
                        if (inten >= 100) raw else FujiLuts.applyPreviewWithStrength(base, raw, inten)
                    }.getOrNull()
                    val hiFullToned = toneOut(hiFull)
                    val hiCrop = runCatching {
                        if (identity) hiFullToned
                        else hiFullToned?.let { CropMath.renderCropped(it, crop) }
                    }.getOrNull()
                    if (!editMode || gen != editGen) {
                        hiFullToned?.takeIf { !it.isRecycled }?.recycle()
                        hiCrop?.takeIf { !it.isRecycled && it !== hiFullToned }?.recycle()
                        return@execute
                    }
                    if (hiFullToned != null || hiCrop != null) main.post {
                        if (!editMode || gen != editGen || isFinishing || isDestroyed) {
                            hiFullToned?.takeIf { !it.isRecycled }?.recycle()
                            hiCrop?.takeIf { !it.isRecycled && it !== hiFullToned }?.recycle()
                            return@post
                        }
                        editSheet.setPreviewPair(hiFullToned, hiCrop, owned = true)
                    }
                } else if (identity) {
                    val hiRaw = runCatching {
                        val b = cachedPreviewBase(base, crop, 1600)
                        val raw = FujiLuts.apply(b, lut, 1600)
                        if (inten >= 100) raw else FujiLuts.applyPreviewWithStrength(b, raw, inten)
                    }.getOrNull()
                    val hi = toneOut(hiRaw)
                    if (!editMode || gen != editGen) {
                        hi?.takeIf { !it.isRecycled }?.recycle()
                        return@execute
                    }
                    if (hi != null) main.post {
                        if (!editMode || gen != editGen || isFinishing || isDestroyed) {
                            if (!hi.isRecycled) hi.recycle()
                            return@post
                        }
                        editSheet.setPreviewPair(hi, hi, owned = true)
                    }
                } else {
                    // SDR 裁切后：高清滤镜页只算裁切图，先交给预览；
                    // 完整画面滤镜图在独立线程后台补算，供切到裁切页显示，不阻塞下一次切滤镜
                    val hiCropRaw = runCatching {
                        val b = cachedPreviewBase(base, crop, 1600)
                        val raw = FujiLuts.apply(b, lut, 1600)
                        if (inten >= 100) raw else FujiLuts.applyPreviewWithStrength(b, raw, inten)
                    }.getOrNull()
                    val hiCrop = toneOut(hiCropRaw)
                    if (!editMode || gen != editGen) {
                        hiCrop?.takeIf { !it.isRecycled }?.recycle()
                        return@execute
                    }
                    if (hiCrop != null) main.post {
                        if (!editMode || gen != editGen || isFinishing || isDestroyed) {
                            if (!hiCrop.isRecycled) hiCrop.recycle()
                            return@post
                        }
                        editSheet.setCroppedPreview(hiCrop, owned = true)
                    }
                    if (editMode && gen == editGen) {
                        editFullPool.execute {
                            if (!editMode || gen != editGen) return@execute
                            val fullRaw = runCatching {
                                val b = fullFilterBase(base)
                                val raw = FujiLuts.apply(b, lut, 1600)
                                if (inten >= 100) raw else FujiLuts.applyPreviewWithStrength(b, raw, inten)
                            }.getOrNull()
                            val full = toneOut(fullRaw)
                            if (!editMode || gen != editGen) {
                                full?.takeIf { !it.isRecycled }?.recycle()
                                return@execute
                            }
                            if (full != null) main.post {
                                if (!editMode || gen != editGen || isFinishing || isDestroyed) {
                                    if (!full.isRecycled) full.recycle()
                                    return@post
                                }
                                editSheet.setFullPreview(full, owned = true)
                            }
                        }
                    }
                }
            }
        }
    }

    /** 影调拖动会话：只解一次视口无影调底片，之后每帧只重套影调，latest-wins 合并请求 */
    private fun startTonePatchSession(uri: Uri, src: android.graphics.Rect, dw: Int, dh: Int, seq: Int) {
        if (!editMode) return
        val sel = editSelection
        val inten = editIntensity
        val crop = editSheet.currentCrop()
        val sdrSel = sel == FujiLuts.sdrSelection
        val noFilter = sel <= 0 || inten <= 0 || sdrSel
        val preset = if (sel > 0 && inten > 0 && !sdrSel) FujiLuts.presets.getOrNull(sel - 1) else null
        if (!noFilter && preset == null) return
        // 与现有预览一致：HDR 原图无滤镜在 HDR 线性域调色；其余（SDR / 滤镜 / SDR 芯片）用 SDR 底片
        val hdrLinear = editIsHdr && noFilter && !sdrSel && !editLinFailed
        val decodeSdr = !hdrLinear
        val hlg = hdrLinear && !editGainHdr
        val gain = hdrLinear && editGainHdr
        val fPeak = when {
            hlg -> HeifLoader.filterLinearPeak(this, uri)
            gain -> HeifLoader.FILTER_GAIN_PEAK
            else -> -1f
        }
        val fGamut = when {
            hlg -> FujiLuts.GAMUT_F
            gain -> HeifLoader.gainMapGamut(this, uri)
            else -> FujiLuts.GAMUT_709
        }
        val rawKey = "${uri}|$editSrcW|$editSrcH|$crop|$sel|$inten|$editIsHdr|$editGainHdr|$editLinFailed|" +
            "${if (hdrLinear) "lin" else "sdr"}|${src.left},${src.top},${src.right},${src.bottom}|${dw}x${dh}"
        val session = TonePatchSession(
            uri.toString(), android.graphics.Rect(src), dw, dh, seq, crop, sel, inten, rawKey,
            hdrLinear, decodeSdr, hlg, gain, fPeak, fGamut, preset
        )
        tonePatchToken++
        editDetailGen++
        tonePatchPreparingToken++
        tonePatchPreparing = false
        tonePatchSession = session
        tonePatchPending = true
        pumpTonePatch()
    }

    private fun endTonePatchSession() {
        tonePatchToken++
        tonePatchSession = null
        tonePatchPending = false
        tonePatchPreparingToken++
        tonePatchPreparing = false
    }

    private fun cancelTonePatchSession() {
        endTonePatchSession()
        tonePatchShownOut = null
    }

    private fun ensureTonePatchOutBuffer(w: Int, h: Int): Bitmap? {
        if (w <= 0 || h <= 0) return null
        if (tonePatchOutW != w || tonePatchOutH != h ||
            tonePatchOutBufs[0]?.isRecycled != false || tonePatchOutBufs[1]?.isRecycled != false) {
            for (b in tonePatchOutBufs) if (b != null && !b.isRecycled) tonePatchRetiredOut.add(b)
            tonePatchOutBufs[0] = null
            tonePatchOutBufs[1] = null
            val a = runCatching { Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) }.getOrNull() ?: return null
            val b = runCatching { Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) }.getOrNull()
            if (b == null) { a.recycle(); return null }
            tonePatchOutBufs[0] = a
            tonePatchOutBufs[1] = b
            tonePatchOutW = w
            tonePatchOutH = h
            tonePatchShownOut = null
        }
        val a = tonePatchOutBufs[0]!!
        val b = tonePatchOutBufs[1]!!
        return if (tonePatchShownOut === a) b else a
    }

    private fun recycleTonePatchOutBuffers() {
        // 渲染线程可能仍在使用复用缓冲：退出瞬间先转入回收队列，等在途帧结束后统一回收
        val defer = tonePatchRendering
        for (b in tonePatchOutBufs) if (b != null && !b.isRecycled) {
            if (defer) tonePatchTrash.add(b) else b.recycle()
        }
        tonePatchOutBufs[0] = null
        tonePatchOutBufs[1] = null
        tonePatchOutW = 0
        tonePatchOutH = 0
        tonePatchShownOut = null
        for (b in tonePatchRetiredOut) if (!b.isRecycled) {
            if (defer) tonePatchTrash.add(b) else b.recycle()
        }
        tonePatchRetiredOut.clear()
        if (!defer) drainTonePatchTrash()
    }

    private fun clearTonePatchCache() {
        endTonePatchSession()
        val old = tonePatchRaw
        tonePatchRaw = null
        tonePatchRawPx = null
        tonePatchRawPxW = 0
        tonePatchRawPxH = 0
        tonePatchRawKey = ""
        recycleTonePatchBitmapSoon(old)
        drainTonePatchTrash()
    }

    private fun recycleTonePatchBitmapSoon(bmp: Bitmap?) {
        if (bmp == null || bmp.isRecycled) return
        if (tonePatchRendering) tonePatchTrash.add(bmp) else bmp.recycle()
    }

    private fun drainTonePatchTrash() {
        if (tonePatchRendering) return
        for (b in tonePatchTrash) if (!b.isRecycled) b.recycle()
        tonePatchTrash.clear()
    }

    private fun installTonePatchRaw(bmp: Bitmap, key: String) {
        val existing = tonePatchRaw
        if (tonePatchRawKey == key && existing != null && !existing.isRecycled) {
            if (!bmp.isRecycled) bmp.recycle()
            return
        }
        recycleTonePatchBitmapSoon(existing)
        tonePatchRawPx = null
        tonePatchRawPxW = 0
        tonePatchRawPxH = 0
        tonePatchRaw = bmp
        tonePatchRawKey = key
    }

    /** ARGB 底片缓存为像素数组：之后每帧跳过 Bitmap.getPixels 的 50ms+ 拷贝 */
    private fun installTonePatchPixels(px: IntArray, w: Int, h: Int, key: String) {
        if (tonePatchRawKey == key && tonePatchRawPx != null && tonePatchRawPxW == w && tonePatchRawPxH == h) return
        recycleTonePatchBitmapSoon(tonePatchRaw)
        tonePatchRaw = null
        tonePatchRawPx = px
        tonePatchRawPxW = w
        tonePatchRawPxH = h
        tonePatchRawKey = key
    }

    /** 手指每次移动都调用：只标记有最新影调待出帧，单帧在途 + 完成后再出最新帧 */
    private fun requestTonePatchFrame() {
        if (tonePatchSession == null) return
        tonePatchPending = true
        pumpTonePatch()
    }

    private fun pumpTonePatch() {
        val session = tonePatchSession ?: return
        if (!editMode || tonePatchPreparing || tonePatchRendering) return
        val rawBmp = tonePatchRaw
        val rawPx = tonePatchRawPx
        val rawReady = tonePatchRawKey == session.rawKey && if (session.hdrLinear) {
            rawBmp != null && !rawBmp.isRecycled
        } else {
            rawPx != null && rawPx.size >= tonePatchRawPxW * tonePatchRawPxH
        }
        if (!rawReady) {
            prepareTonePatchRaw(session)
            return
        }
        tonePatchPending = false
        tonePatchRendering = true
        val token = tonePatchToken
        val tone = if (editToneAvailable) editTone else ToneSettings()
        val rawW = tonePatchRawPxW
        val rawH = tonePatchRawPxH
        val targetBuf = if (rawPx != null) ensureTonePatchOutBuffer(rawW, rawH) else null
        filterPatchPool.execute {
            val out = runCatching { renderTonePatchFrame(rawBmp, rawPx, rawW, rawH, tone, session, targetBuf) }.getOrNull()
            main.post {
                tonePatchRendering = false
                val cur = tonePatchSession
                val valid = out != null && !out.isRecycled && editMode && token == tonePatchToken &&
                    cur === session && !isFinishing && !isDestroyed &&
                    editSheet.currentCrop() == session.crop &&
                    editSheet.currentSelection() == session.sel &&
                    editSheet.currentIntensity() == session.inten &&
                    editSheet.isDetailTab()
                if (out != null && !out.isRecycled) {
                    val reusable = out === targetBuf
                    if (valid) {
                        editSheet.setDetailPatch(out, session.src, session.dw, session.dh, session.seq, session.sel, false, owned = !reusable)
                        if (reusable) tonePatchShownOut = out
                    } else if (!reusable) {
                        out.recycle()
                    }
                }
                drainTonePatchTrash()
                if (tonePatchPending) pumpTonePatch()
            }
        }
    }

    private fun renderTonePatchFrame(
        rawBmp: Bitmap?, rawPx: IntArray?, rawW: Int, rawH: Int,
        tone: ToneSettings, session: TonePatchSession, targetBuf: Bitmap?
    ): Bitmap? {
        if (session.hdrLinear && rawBmp != null && !rawBmp.isRecycled) {
            if (rawBmp.config == Bitmap.Config.RGBA_F16) {
                val copy = rawBmp.copy(Bitmap.Config.RGBA_F16, false) ?: return null
                val hdrOut = useHdrTonePreview()
                val out = if (hdrOut) ToneGrading.gradeF16Hdr(copy, session.fGamut, tone)
                else ToneGrading.applyF16Bitmap(copy, session.fGamut, tone)
                if (out == null && !copy.isRecycled) copy.recycle()
                return out
            }
            return ToneGrading.applyPreview(rawBmp, tone)
        }
        if (rawPx != null && rawW > 0 && rawH > 0) {
            if (targetBuf != null && !targetBuf.isRecycled) {
                return if (ToneGrading.applyPreviewFromPixelsInto(rawPx, rawW, rawH, tone, targetBuf)) targetBuf else null
            }
            return ToneGrading.applyPreviewFromPixels(rawPx, rawW, rawH, tone)
        }
        if (rawBmp != null && !rawBmp.isRecycled) return ToneGrading.applyPreview(rawBmp, tone)
        return null
    }

    private fun finishTonePatchPrepare(token: Int) {
        if (token == tonePatchPreparingToken) tonePatchPreparing = false
    }

    private fun prepareTonePatchRaw(session: TonePatchSession) {
        if (tonePatchPreparing) return
        val uri = uris.getOrNull(index) ?: return
        if (uri.toString() != session.uriStr) return
        tonePatchPreparing = true
        val token = ++tonePatchPreparingToken
        HeifLoader.region(
            this, uri, session.src.left, session.src.top, session.src.width(), session.src.height(),
            session.dw, session.dh,
            if (session.decodeSdr) false else true,
            onStart = {}, onTile = {},
            onDone = { bmp ->
                if (bmp == null) {
                    finishTonePatchPrepare(token)
                    if (tonePatchPending) pumpTonePatch()
                    return@region
                }
                val cur = tonePatchSession
                if (token != tonePatchPreparingToken || cur !== session || !editMode) {
                    if (!bmp.isRecycled) bmp.recycle()
                    finishTonePatchPrepare(token)
                    return@region
                }
                val preset = session.preset
                if (preset != null) {
                    filterPatchPool.execute {
                        val raw = runCatching {
                            val lut = FujiLuts.load(this@ViewerActivity, preset)
                            FujiLuts.applySdrFull(bmp, lut, strength = session.inten)
                        }.getOrNull()
                        if (!bmp.isRecycled) bmp.recycle()
                        var px: IntArray? = null
                        var w = 0
                        var h = 0
                        if (raw != null && !raw.isRecycled) {
                            w = raw.width
                            h = raw.height
                            val arr = IntArray(w * h)
                            if (runCatching { raw.getPixels(arr, 0, w, 0, 0, w, h) }.isSuccess) px = arr
                            raw.recycle()
                        }
                        main.post {
                            finishTonePatchPrepare(token)
                            val arr = px ?: return@post
                            val cur2 = tonePatchSession
                            if (token != tonePatchPreparingToken || cur2 !== session || !editMode) return@post
                            installTonePatchPixels(arr, w, h, session.rawKey)
                            pumpTonePatch()
                        }
                    }
                } else if (session.hdrLinear) {
                    installTonePatchRaw(bmp, session.rawKey)
                    finishTonePatchPrepare(token)
                    pumpTonePatch()
                } else {
                    // SDR 无滤镜底片：在后台线程抽出像素数组缓存起来，主线程不卡顿
                    filterPatchPool.execute {
                        val w = bmp.width
                        val h = bmp.height
                        val arr = IntArray(w * h)
                        val ok = runCatching { bmp.getPixels(arr, 0, w, 0, 0, w, h) }.isSuccess
                        if (!bmp.isRecycled) bmp.recycle()
                        main.post {
                            finishTonePatchPrepare(token)
                            if (!ok) return@post
                            val cur2 = tonePatchSession
                            if (token != tonePatchPreparingToken || cur2 !== session || !editMode) return@post
                            installTonePatchPixels(arr, w, h, session.rawKey)
                            pumpTonePatch()
                        }
                    }
                }
            },
            peakOverride = session.fPeak,
            fgamut = session.hlg,
            filterGainAnchor = session.gain,
            filterGainP3 = session.gain && session.fGamut == FujiLuts.GAMUT_P3
        )
    }

    /** 放大后的 1:1 细节补丁：解码当前可见原图区域，套当前滤镜后交回编辑层叠加 */
    private fun requestEditDetail(src: android.graphics.Rect, dw: Int, dh: Int, seq: Int, raw: Boolean) {
        if (!editMode) return
        val uri = uris.getOrNull(index) ?: return
        // 影调拖动期间的视口高清会话：几何只建一次，后续帧由 requestTonePatchFrame 驱动
        if (editSheet.isToneDragging()) {
            startTonePatchSession(uri, src, dw, dh, seq)
            return
        }
        endTonePatchSession()
        val sel = editSelection
        val inten = editIntensity
        val tone = if (editToneAvailable) editTone else ToneSettings()
        val detSrcH = editSrcH
        val pureRaw = raw
        val cropSnap = editSheet.currentCrop()
        val gen = ++editDetailGen
        val sdrSel = sel == FujiLuts.sdrSelection
        val noFilter = sel <= 0 || inten <= 0 || sdrSel
        val preset = if (sel > 0 && inten > 0 && !sdrSel) FujiLuts.presets.getOrNull(sel - 1) else null
        // 编辑页的「原图」始终按完整 HDR 显示（放大 1:1 与裁切页原图同理），不跟随外部查看器的 SDR 档
        val wantHdrRaw = editIsHdr && hdrSupported && !sdrSel &&
            (pureRaw || (noFilter && tone.isNeutral))
        // 原图 + HDR + 影调：细节补丁也解线性 F16，在 HDR 域调色后压回 SDR 底图，与预览同源
        val hdrLinearTone = editIsHdr && !tone.isNeutral && sel <= 0 && !sdrSel && !pureRaw
        // HDR + 非中性影调 + 富士滤镜：细节补丁也切到 SDR 底片 + SDR LUT + 影调，与预览同源
        val hdrToneSdr = editIsHdr && !tone.isNeutral && !noFilter
        val decodeRawSdr = !wantHdrRaw && (pureRaw || sdrSel || (noFilter && !hdrLinearTone) || hdrToneSdr)
        if (!decodeRawSdr && !wantHdrRaw && preset == null && !hdrLinearTone) return
        val hlg = !decodeRawSdr && !wantHdrRaw && editIsHdr && !editGainHdr
        val gain = !decodeRawSdr && !wantHdrRaw && editGainHdr
        val fHdr = wantHdrRaw || hlg || gain
        val fPeak = when {
            hlg -> HeifLoader.filterLinearPeak(this, uri)
            gain -> HeifLoader.FILTER_GAIN_PEAK
            else -> -1f
        }
        val fGamut = when {
            hlg -> FujiLuts.GAMUT_F
            gain -> HeifLoader.gainMapGamut(this, uri)
            else -> FujiLuts.GAMUT_709
        }
        val valid = {
            editMode && gen == editDetailGen && !isFinishing && !isDestroyed &&
                editSelection == sel && editIntensity == inten &&
                editTone == tone &&
                editSheet.currentTone() == tone &&
                editSheet.currentCrop() == cropSnap && editSheet.isDetailTab()
        }
        HeifLoader.region(
            this, uri, src.left, src.top, src.width(), src.height(), dw, dh,
            if (decodeRawSdr) false else fHdr,
            onStart = {}, onTile = {},
            onDone = { bmp ->
                if (bmp == null) return@region
                if (!valid() || bmp.isRecycled) {
                    if (!bmp.isRecycled) bmp.recycle()
                    return@region
                }
                if (pureRaw) {
                    editSheet.setDetailPatch(bmp, src, dw, dh, seq, sel, true)
                    return@region
                }
                if (hdrLinearTone) {
                    val g = fGamut
                    filterPatchPool.execute {
                        val hdrPatch = useHdrTonePreview()
                        val out = runCatching {
                            if (bmp.config == Bitmap.Config.RGBA_F16) {
                                if (hdrPatch) ToneGrading.gradeF16Hdr(bmp, g, tone)
                                else ToneGrading.applyF16Bitmap(bmp, g, tone)
                            } else {
                                ToneGrading.applyInPlace(bmp, tone)
                                bmp
                            }
                        }.getOrNull()
                        if (out == null || out.isRecycled) {
                            if (!bmp.isRecycled) bmp.recycle()
                            return@execute
                        }
                        main.post {
                            if (!valid() || out.isRecycled) {
                                if (!out.isRecycled) out.recycle()
                                return@post
                            }
                            editSheet.setDetailPatch(out, src, dw, dh, seq, sel, false)
                        }
                    }
                    return@region
                }
                if (noFilter) {
                    if (tone.isNeutral) {
                        // sel<=0 无滤镜走 raw 补丁；HDR 的 SDR 芯片属于非 raw 展示，但同样不套影调
                        editSheet.setDetailPatch(bmp, src, dw, dh, seq, sel, !sdrSel)
                        return@region
                    }
                    val toned = try {
                        ToneGrading.applyInPlace(bmp, tone)
                        bmp
                    } catch (_: Throwable) {
                        null
                    }
                    if (toned == null || toned.isRecycled) {
                        if (!bmp.isRecycled) bmp.recycle()
                        return@region
                    }
                    if (!valid()) {
                        toned.recycle()
                        return@region
                    }
                    editSheet.setDetailPatch(toned, src, dw, dh, seq, sel, false)
                    return@region
                }
                if (preset == null) {
                    bmp.recycle()
                    return@region
                }
                val p = preset
                filterPatchPool.execute {
                    val lut = runCatching { FujiLuts.load(this@ViewerActivity, p) }.getOrNull()
                    val out = try {
                        val o = if (lut == null) null
                        else if (fHdr && bmp.config == Bitmap.Config.RGBA_F16) {
                            // F16 线性路径需要同区域 SDR 底片才能做强度混合；100% 直接套满
                            if (inten >= 100) FujiLuts.applyLinearF16Full(bmp, lut, gamut = fGamut, strength = 100)
                            else null
                        } else {
                            FujiLuts.applySdrFull(bmp, lut, strength = inten)
                        }
                        if (o != null && !tone.isNeutral) ToneGrading.applyInPlace(o, tone)
                        o
                    } catch (_: Throwable) {
                        null
                    } finally {
                        if (!bmp.isRecycled) bmp.recycle()
                    }
                    main.post {
                        if (out == null || out.isRecycled) return@post
                        if (!valid()) {
                            if (!out.isRecycled) out.recycle()
                            return@post
                        }
                        editSheet.setDetailPatch(out, src, dw, dh, seq, sel, false)
                    }
                }
            },
            peakOverride = fPeak,
            fgamut = hlg,
            filterGainAnchor = gain,
            filterGainP3 = gain && fGamut == FujiLuts.GAMUT_P3
        )
    }

    private fun retriggerEditAfterLinear() {
        if (editSelection > 0 && editIntensity > 0) requestEditPreview(editSelection, editIntensity, true)
        else if (!editTone.isNeutral) requestEditPreview(0, 100, true)
        if (editMode) editSheet.refreshCompareBaseline()
        retryPendingCompare()
    }

    private fun linearScaled480(lin: FujiLuts.LinearImage): FujiLuts.LinearImage {
        if (editLinCacheSrc !== lin) {
            editLinCacheSrc = lin
            editLinCache480 = FujiLuts.scaled(lin, 480)
        }
        return editLinCache480 ?: lin
    }

    private fun linearScaled960(lin: FujiLuts.LinearImage): FujiLuts.LinearImage {
        if (editLinCache960Src !== lin) {
            editLinCache960Src = lin
            editLinCache960 = FujiLuts.scaled(lin, 960)
        }
        return editLinCache960 ?: lin
    }

    /** 当前裁剪可用的高清裁切底图（由原图局部解出，未套滤镜/影调） */
    private fun editCropHiFor(crop: CropState): Bitmap? {
        if (crop.isIdentity) return null
        val b = editCropHi ?: return null
        return if (!b.isRecycled && editCropHiCrop == crop) b else null
    }

    /**
     * 裁剪后进入滤镜/影调前，提前从原图解一份当前裁剪区域的高清底图（长边 <=1600）。
     * 这样拖动影调/强度时直接对高清裁切底图套 LUT / OKLab，而不是拿整图 1600 底图裁出几百像素再放大。
     */
    private fun ensureEditCropHi() {
        if (!editMode) return
        val uri = uris.getOrNull(index) ?: return
        val crop = editSheet.currentCrop()
        if (crop.isIdentity) return
        val existing = editCropHi
        if (editCropHiCrop == crop && existing != null && !existing.isRecycled) return
        if (editCropHiLoadingCrop == crop) return
        val srcW = editSrcW
        val srcH = editSrcH
        if (srcW <= 0 || srcH <= 0) return
        val o = CropMath.orientedSize(srcW, srcH, crop.quarter)
        val outSz = CropMath.outputSize(crop, o[0], o[1])
        val outW = outSz[0]
        val outH = outSz[1]
        if (outW <= 0 || outH <= 0) return
        val orientM = CropMath.sourceToOrientedMatrix(srcW, srcH, crop.quarter, crop.flipH)
        val outM = CropMath.orientedToOutputMatrix(crop, o[0], o[1])
        val srcToOut = Matrix()
        srcToOut.setConcat(outM, orientM)
        val inv = Matrix()
        if (!srcToOut.invert(inv)) return
        val pts = floatArrayOf(0f, 0f, outW.toFloat(), 0f, outW.toFloat(), outH.toFloat(), 0f, outH.toFloat())
        inv.mapPoints(pts)
        var sx0 = minOf(pts[0], pts[2], pts[4], pts[6])
        var sx1 = maxOf(pts[0], pts[2], pts[4], pts[6])
        var sy0 = minOf(pts[1], pts[3], pts[5], pts[7])
        var sy1 = maxOf(pts[1], pts[3], pts[5], pts[7])
        val mx = (sx1 - sx0) * 0.03f + 4f
        val my = (sy1 - sy0) * 0.03f + 4f
        sx0 = (sx0 - mx).coerceIn(0f, srcW - 1f)
        sx1 = (sx1 + mx).coerceIn(sx0 + 1f, srcW.toFloat())
        sy0 = (sy0 - my).coerceIn(0f, srcH - 1f)
        sy1 = (sy1 + my).coerceIn(sy0 + 1f, srcH.toFloat())
        val rect = Rect(
            floor(sx0).toInt().coerceIn(0, srcW - 1),
            floor(sy0).toInt().coerceIn(0, srcH - 1),
            ceil(sx1).toInt().coerceIn(1, srcW),
            ceil(sy1).toInt().coerceIn(1, srcH)
        )
        if (rect.width() <= 0 || rect.height() <= 0) return
        val targetMax = 1600f
        val outMax = max(outW, outH).toFloat()
        val scaleOut = if (outMax > targetMax) targetMax / outMax else 1f
        val tw = max(1, (outW * scaleOut + 0.5f).toInt())
        val th = max(1, (outH * scaleOut + 0.5f).toInt())
        val mv = FloatArray(9)
        srcToOut.getValues(mv)
        val pxScale = max(hypot(mv[0], mv[3]), hypot(mv[1], mv[4]))
        val needW = rect.width() * pxScale * scaleOut
        val needH = rect.height() * pxScale * scaleOut
        val dm = resources.displayMetrics
        val cap = max(2048f, max(dm.widthPixels, dm.heightPixels) * 1.25f).coerceIn(2176f, 4096f)
        val k = minOf(1f, cap / max(needW, needH).coerceAtLeast(1f))
        val rw = max(1, (needW * k).roundToInt())
        val rh = max(1, (needH * k).roundToInt())
        val drawM = Matrix()
        drawM.setScale(rect.width().toFloat() / rw, rect.height().toFloat() / rh)
        drawM.postTranslate(rect.left.toFloat(), rect.top.toFloat())
        drawM.postConcat(srcToOut)
        drawM.postScale(tw.toFloat() / outW, th.toFloat() / outH)
        val token = ++editCropHiToken
        editCropHiLoadingCrop = crop
        HeifLoader.region(this, uri, rect.left, rect.top, rect.width(), rect.height(), rw, rh, false,
            onStart = {}, onTile = {},
            onDone = { rgb ->
                if (rgb == null) {
                    if (token == editCropHiToken && editCropHiLoadingCrop == crop) editCropHiLoadingCrop = null
                    return@region
                }
                editPool.execute {
                    val out = runCatching {
                        val b = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
                        val c = Canvas(b)
                        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG or Paint.ANTI_ALIAS_FLAG)
                        c.drawBitmap(rgb, drawM, paint)
                        b.setHasAlpha(false)
                        b
                    }.getOrNull()
                    if (!rgb.isRecycled) rgb.recycle()
                    main.post {
                        if (out == null) {
                            if (token == editCropHiToken && editCropHiLoadingCrop == crop) editCropHiLoadingCrop = null
                            return@post
                        }
                        if (!editMode || token != editCropHiToken || isFinishing || isDestroyed ||
                            editSheet.currentCrop() != crop) {
                            out.takeIf { !it.isRecycled }?.recycle()
                            if (token == editCropHiToken && editCropHiLoadingCrop == crop) editCropHiLoadingCrop = null
                            return@post
                        }
                        val old = editCropHi
                        editCropHi = out
                        editCropHiCrop = crop
                        editCropHiLoadingCrop = null
                        editPool.execute {
                            if (old != null && old !== out && !old.isRecycled) old.recycle()
                        }
                        if (!editSheet.isComparing() && editSheet.isDetailTab()) {
                            if (editSheet.isToneTab() && (editSelection > 0 || !editTone.isNeutral)) {
                                requestTonePreviewFast(editTone)
                            } else if (editSelection > 0 || !editTone.isNeutral) {
                                requestEditPreview(editSelection, editIntensity, true)
                            }
                        }
                        // 高清裁切底图比预览先到时，对比基准可能还是从整图裁出的低清版本，补算一次
                        if (editSheet.isDetailTab()) editSheet.refreshCompareBaseline()
                    }
                }
            },
            cancellable = false
        )
    }

    /** 滤镜页用的裁切底图：优先用高清裁切底图，否则按裁切输出尺寸渲染到 <=maxDim 并缓存 */
    private fun cachedPreviewBase(base: Bitmap, crop: CropState, maxDim: Int): Bitmap {
        val hi = editCropHiFor(crop)
        if (editBaseCacheSrc !== base || editBaseCacheCrop != crop || editBaseCacheHi !== hi) {
            editBaseCache480?.takeIf { !it.isRecycled }?.recycle()
            editBaseCache960?.takeIf { !it.isRecycled }?.recycle()
            editBaseCache1600?.takeIf { !it.isRecycled }?.recycle()
            editBaseCache480 = null
            editBaseCache960 = null
            editBaseCache1600 = null
            editBaseCacheSrc = base
            editBaseCacheCrop = crop
            editBaseCacheHi = hi
        }
        if (hi != null) {
            val m = max(hi.width, hi.height)
            if (m <= maxDim) return hi
            val s = maxDim.toFloat() / m
            val tw = max(1, (hi.width * s + 0.5f).toInt())
            val th = max(1, (hi.height * s + 0.5f).toInt())
            if (maxDim <= 480) {
                editBaseCache480?.takeIf { !it.isRecycled }?.let { return it }
                val bmp = Bitmap.createScaledBitmap(hi, tw, th, true)
                editBaseCache480 = bmp
                return bmp
            } else if (maxDim <= 960) {
                editBaseCache960?.takeIf { !it.isRecycled }?.let { return it }
                val bmp = Bitmap.createScaledBitmap(hi, tw, th, true)
                editBaseCache960 = bmp
                return bmp
            } else {
                editBaseCache1600?.takeIf { !it.isRecycled }?.let { return it }
                val bmp = Bitmap.createScaledBitmap(hi, tw, th, true)
                editBaseCache1600 = bmp
                return bmp
            }
        }
        if (maxDim <= 480) {
            editBaseCache480?.let { if (!it.isRecycled) return it }
            val bmp = renderFilterBase(base, crop, maxDim)
            if (bmp !== base) editBaseCache480 = bmp
            return bmp
        } else if (maxDim <= 960) {
            editBaseCache960?.let { if (!it.isRecycled) return it }
            val bmp = renderFilterBase(base, crop, maxDim)
            if (bmp !== base) editBaseCache960 = bmp
            return bmp
        } else {
            editBaseCache1600?.let { if (!it.isRecycled) return it }
            val bmp = renderFilterBase(base, crop, maxDim)
            if (bmp !== base) editBaseCache1600 = bmp
            return bmp
        }
    }

    private fun renderFilterBase(base: Bitmap, crop: CropState, maxDim: Int): Bitmap {
        val fullMax = max(base.width, base.height)
        if (crop.isIdentity) {
            if (fullMax <= maxDim) return base
            val s = maxDim.toFloat() / fullMax
            val w = max(1, (base.width * s + 0.5f).toInt())
            val h = max(1, (base.height * s + 0.5f).toInt())
            return Bitmap.createScaledBitmap(base, w, h, true)
        }
        val o = CropMath.orientedSize(base.width, base.height, crop.quarter)
        val out = CropMath.outputSize(crop, o[0], o[1])
        val outMax = max(out[0], out[1])
        val s = if (outMax > maxDim) maxDim.toFloat() / outMax else 1f
        val tw = max(1, (out[0] * s + 0.5f).toInt())
        val th = max(1, (out[1] * s + 0.5f).toInt())
        val bmp = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val orientM = CropMath.sourceToOrientedMatrix(base.width, base.height, crop.quarter, crop.flipH)
        val outM = CropMath.orientedToOutputMatrix(crop, o[0], o[1])
        val total = Matrix()
        total.setConcat(outM, orientM)
        if (tw != out[0] || th != out[1]) {
            val scaleM = Matrix()
            scaleM.setScale(tw.toFloat() / out[0], th.toFloat() / out[1])
            total.postConcat(scaleM)
        }
        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG or Paint.ANTI_ALIAS_FLAG)
        canvas.drawBitmap(base, total, paint)
        return bmp
    }

    /** 裁切页显示用的完整画面滤镜底图（按完整画面缩放一次缓存） */
    private fun fullFilterBase(base: Bitmap): Bitmap {
        if (editFullCacheSrc !== base) {
            editFullCache1600?.takeIf { !it.isRecycled }?.recycle()
            editFullCache1600 = null
            editFullCacheSrc = base
        }
        editFullCache1600?.let { if (!it.isRecycled) return it }
        val m = max(base.width, base.height)
        if (m <= 1600) return base
        val s = 1600f / m
        val w = max(1, (base.width * s + 0.5f).toInt())
        val h = max(1, (base.height * s + 0.5f).toInt())
        val scaled = Bitmap.createScaledBitmap(base, w, h, true)
        editFullCache1600 = scaled
        return scaled
    }

    private fun recycleEditPreviewCaches() {
        editBaseCache480?.takeIf { !it.isRecycled }?.recycle()
        editBaseCache960?.takeIf { !it.isRecycled }?.recycle()
        editBaseCache1600?.takeIf { !it.isRecycled }?.recycle()
        editBaseCache480 = null
        editBaseCache960 = null
        editBaseCache1600 = null
        editBaseCacheSrc = null
        editBaseCacheCrop = null
        editBaseCacheHi = null
        editLinCacheSrc = null
        editLinCache480 = null
        editLinCache960Src = null
        editLinCache960 = null
        editSdrCache?.takeIf { !it.isRecycled }?.recycle()
        editSdrCache = null
        editToneBase960?.takeIf { !it.isRecycled }?.recycle()
        editToneBase960 = null
        editToneBaseKey = ""
    }

    private fun recycleEditFullCache() {
        editFullCache1600?.takeIf { !it.isRecycled }?.recycle()
        editFullCache1600 = null
        editFullCacheSrc = null
    }

    private fun cancelEdit() {
        if (!editMode) return
        if (editSheet.isConfirming()) {
            editSheet.dismissConfirm()
            return
        }
        if (editSheet.hasChanges()) {
            editSheet.showDiscardConfirm { exitEdit() }
            return
        }
        exitEdit()
    }

    /** 记住这张图本轮导出前的编辑参数；下次进入编辑自动载入 */
    private fun persistEditParams(uriStr: String, sel: Int, inten: Int, tone: ToneSettings, crop: CropState = CropState()) {
        val e = filterPrefs.edit()
        if (sel > 0) {
            e.putInt("fuji:$uriStr", sel)
            e.putInt("fuji_intensity:$uriStr", inten)
        } else {
            e.remove("fuji:$uriStr")
            e.remove("fuji_intensity:$uriStr")
        }
        if (!tone.isNeutral) e.putString("tone:$uriStr", tone.encode())
        else e.remove("tone:$uriStr")
        if (crop != CropState()) e.putString("crop:$uriStr", crop.encodeCrop())
        else e.remove("crop:$uriStr")
        e.remove("fill:$uriStr")
        e.apply()
    }

    private fun exitEdit() {
        if (!editMode) return
        editMode = false
        editGen++
        editDetailGen++
        clearTonePatchCache()
        editLinToken++
        editBaseToken++
        editSdrToken++
        editSdrLoading = false
        editSdrFailed = false
        editSdrOnReady = null
        val oldCropHi = editCropHi
        editCropHi = null
        editCropHiCrop = null
        editCropHiLoadingCrop = null
        editCropHiToken++
        editPool.execute {
            recycleEditPreviewCaches()
            if (oldCropHi != null && !oldCropHi.isRecycled) oldCropHi.recycle()
        }
        editFullPool.execute { recycleEditFullCache() }
        editSheet.hide()
        editSheet.releaseDetailPatch()
        recycleTonePatchOutBuffers()
        if (editBaseOwned) {
            editBase?.takeIf { !it.isRecycled }?.recycle()
        }
        editBase = null
        editBaseOwned = false
        editLinear = null
        editLinFailed = false
        editIsHdr = false
        editGainHdr = false
        editTone = ToneSettings()
        editPreTone = ToneSettings()
        editToneAvailable = true
        editSrcW = 0
        editSrcH = 0
        hideForFilterEdit(false)
        showChrome()
    }

    
    /** 接力编辑的中间成片只落在应用缓存里，不写入相册，也不显示“另存副本” */
    private fun relayDir(): File {
        val d = File(cacheDir, "relay_edit")
        runCatching {
            if (d.exists()) d.listFiles()?.forEach { it.delete() }
            if (!d.exists()) d.mkdirs()
        }
        return d
    }

    private fun saveDirFor(uri: Uri, relay: Boolean): File {
        if (relay) return relayDir()
        val srcFile = if (uri.scheme == "file" || uri.scheme == null) uri.path?.let { File(it) } else null
        return srcFile?.parentFile?.takeIf { it.isDirectory && it.canWrite() } ?: run {
            val d = File(android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_PICTURES), "HEIF PRO")
            if (!d.exists()) d.mkdirs()
            d
        }
    }

    private fun finishEdit(relay: Boolean = false) {
        if (!editMode || editSaving) return
        val sel = editSheet.currentSelection()
        val inten = editSheet.currentIntensity()
        val crop = editSheet.currentCrop()
        val tone = editTone
        val uri = uris.getOrNull(index) ?: return
        val uriStr = uri.toString()
        val cropChanged = crop != CropState()
        // 用户已经点了导出：无论最终保存成功还是失败，本轮参数都记下来。
        // 只有未保存退出（取消 / 返回放弃）才清空参数记忆。
        exitEdit()
        persistEditParams(uriStr, sel, inten, tone, crop)
        val onSaved: (java.io.File?) -> Unit = { out ->
            if (out != null) {
                if (relay) {
                    // 接力编辑：中间成片只用于交接给系统编辑页，最终由系统编辑页保存
                    launchSystemEditor(out)
                } else {
                    openSavedCopy(out)
                }
            } else if (relay) {
                Toast.makeText(this, "无法跳转到系统图片编辑", Toast.LENGTH_SHORT).show()
            }
        }
        if (cropChanged) {
            saveCropCopy(uri, sel, inten, crop, tone, relay = relay) { out -> onSaved(out) }
        } else if (sel > 0) {
            saveFilterCopy(uri, sel, strength = inten, tone = tone, relay = relay) { out -> onSaved(out) }
        } else if (!tone.isNeutral) {
            saveToneCopy(uri, tone, relay = relay) { out -> onSaved(out) }
        } else {
            // 什么都没编辑也允许导出：相当于把原图转成新片（HDR 源保留 HDR 输出 Ultra HDR JPEG，其余输出 JPG）
            val srcHdr = runCatching { HeifLoader.isHdrTransfer(this, uri) }.getOrDefault(false) ||
                runCatching { HeifLoader.isGainMapHdr(this, uri) }.getOrDefault(false)
            if (srcHdr) {
                saveToneCopy(uri, ToneSettings(), relay = relay,
                    tag = if (relay) "_RELAY" else "_HDR") { out -> onSaved(out) }
            } else {
                saveSdrCopy(uri, relay = relay) { out -> onSaved(out) }
            }
        }
    }

    /** 仅在原图上调影调（无滤镜、无裁剪）另存副本：原名_TONE.jpg；relay=true 时只写缓存且不提示 */
    private fun saveToneCopy(uri: Uri, tone: ToneSettings,
                             relay: Boolean = false,
                             tag: String? = null,
                             onSaved: ((File?) -> Unit)? = null) {
        if (editSaving) return
        editSaving = true
                val app = applicationContext
        val srcFile = if (uri.scheme == "file" || uri.scheme == null) uri.path?.let { File(it) } else null
        val dir = saveDirFor(uri, relay)
        val srcName = srcFile?.name ?: "photo"
        val stem = if (srcName.contains('.')) srcName.substringBeforeLast('.') else srcName
        val suff = tag ?: if (relay) "_RELAY" else "_TONE"
        var out = File(dir, "${stem}${suff}.jpg")
        var n = 2
        while (out.exists()) {
            out = File(dir, "${stem}${suff}_$n.jpg")
            n++
        }
        editSavePool.execute {
            HeifLoader.prepareForExport()
            var ok = false
            var fail: Throwable? = null
            var full: Bitmap? = null
            var toned: Bitmap? = null
            try {
                val size = HeifLoader.originalUprightSize(app, uri)
                    ?: throw IllegalStateException("读不到原图尺寸")
                val maxDim = maxOf(size[0], size[1])
                // 原图 + HDR + 三路影调：在 HDR 线性域调色，导出 Ultra HDR JPEG（SDR 底图 + 增益图）
                var hdrBytes: ByteArray? = null
                val srcHlg = runCatching { HeifLoader.isHdrTransfer(app, uri) }.getOrDefault(false)
                val srcGain = !srcHlg && runCatching { HeifLoader.isGainMapHdr(app, uri) }.getOrDefault(false)
                if (srcHlg || srcGain) {
                    var f16: Bitmap? = null
                    var gamut = FujiLuts.GAMUT_709
                    var rot = 0
                    var mirror = 0
                    try {
                        if (srcHlg) {
                            // 整图 HLG/PQ：按条带 native 局部解码（只需一条带 F16），方向在条带内换算，
                            // 不生成整图 F16（4672×7008 约 262MB，512MB 堆上限下会 OOM）
                            val exp = ToneGrading.exportHdrFromHeif(app, uri, FujiLuts.GAMUT_F, tone)
                            if (exp != null) {
                                try {
                                    hdrBytes = UltraHdr.encode(exp.base, exp.gain, exp.gainMaxLog)
                                } finally {
                                    exp.base.takeIf { !it.isRecycled }?.recycle()
                                    exp.gain.takeIf { !it.isRecycled }?.recycle()
                                }
                            }
                        } else {
                            val g = HeifLoader.decodeFilterGainLinear(app, uri, maxDim)
                            f16 = g?.bitmap
                            gamut = g?.gamut ?: FujiLuts.GAMUT_709
                            val fsrc = f16
                            if (fsrc != null) {
                                val exp = ToneGrading.exportHdr(fsrc, gamut, tone)
                                f16 = null
                                if (exp != null) {
                                    try {
                                        hdrBytes = UltraHdr.encode(exp.base, exp.gain, exp.gainMaxLog)
                                    } finally {
                                        exp.base.takeIf { !it.isRecycled }?.recycle()
                                        exp.gain.takeIf { !it.isRecycled }?.recycle()
                                    }
                                }
                            }
                        }
                    } catch (t: Throwable) {
                        android.util.Log.w("EditSave", "hdr tone export failed: ${t.javaClass.simpleName} ${t.message}", t)
                    } finally {
                        f16?.takeIf { !it.isRecycled }?.recycle()
                    }
                }
                if (hdrBytes != null) {
                    val tmp = File(dir, out.name + ".tmp")
                    tmp.outputStream().buffered().use { it.write(hdrBytes) }
                    if (out.exists()) out.delete()
                    if (!tmp.renameTo(out)) {
                        tmp.delete()
                        throw IllegalStateException("写盘失败")
                    }
                    ok = true
                } else {
                    full = HeifLoader.decodeFilterSdrBase(app, uri, maxDim)
                        ?: throw IllegalStateException("SDR 解码失败")
                    if (!tone.isNeutral) ToneGrading.applyInPlace(full, tone)
                    toned = full
                    full = null
                    val tmp = File(dir, out.name + ".tmp")
                    val wrote = try {
                        tmp.outputStream().buffered().use { toned!!.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                    } finally {
                        toned?.takeIf { !it.isRecycled }?.recycle()
                        toned = null
                        full?.takeIf { !it.isRecycled }?.recycle()
                        full = null
                    }
                    if (!wrote) {
                        tmp.delete()
                        throw IllegalStateException("压缩失败")
                    }
                    if (out.exists()) out.delete()
                    if (!tmp.renameTo(out)) {
                        tmp.delete()
                        throw IllegalStateException("写盘失败")
                    }
                    ok = true
                }
            } catch (t: Throwable) {
                fail = t
                toned?.takeIf { !it.isRecycled }?.recycle()
                full?.takeIf { !it.isRecycled }?.recycle()
                android.util.Log.w("EditSave", "tone save failed: ${t.javaClass.simpleName} ${t.message}", t)
            }
            if (!ok && fail != null) android.util.Log.w("EditSave", "tone give up: ${fail?.message}")
            if (ok && !relay) MediaScannerConnection.scanFile(app, arrayOf(out.absolutePath), arrayOf("image/jpeg"), null)
            main.post {
                editSaving = false
                if (isFinishing || isDestroyed) return@post
                if (ok) {
                                        onSaved?.invoke(out)
                } else {
                    Toast.makeText(this, "保存副本失败", Toast.LENGTH_SHORT).show()
                    onSaved?.invoke(null)
                }
            }
        }
    }

    /** 裁剪（可叠加滤镜/强度）另存副本：JPG 质量 95，原图不覆盖 */
    private fun saveCropCopy(uri: Uri, sel: Int, inten: Int, crop: CropState, tone: ToneSettings = ToneSettings(),
                             relay: Boolean = false, onSaved: (File?) -> Unit) {
        if (editSaving) return
        editSaving = true
                val app = applicationContext
        val uriStr = uri.toString()
        val srcFile = if (uri.scheme == "file" || uri.scheme == null) uri.path?.let { File(it) } else null
        val dir = saveDirFor(uri, relay)
        val srcName = srcFile?.name ?: "photo"
        val stem = if (srcName.contains('.')) srcName.substringBeforeLast('.') else srcName
        val selSdr = sel == FujiLuts.sdrSelection
        val preset = if (sel > 0 && !selSdr) FujiLuts.presets.getOrNull(sel - 1) else null
        fun cropOutName(n: Int?): String = buildString {
            append(stem).append("_CROP")
            if (relay) append("_RELAY")
            else if (selSdr) append("_SDR")
            else if (preset != null) append("_FUJI_").append(preset.id.uppercase())
            else if (!tone.isNeutral) append("_TONE")
            if (n != null) append("_").append(n)
            append(".jpg")
        }
        var out = File(dir, cropOutName(null))
        var n = 2
        while (out.exists()) {
            out = File(dir, cropOutName(n))
            n++
        }
        editSavePool.execute {
            HeifLoader.prepareForExport()
            var ok = false
            var fail: Throwable? = null
            var outBmp: Bitmap? = null
            try {
                val size = HeifLoader.originalUprightSize(app, uri)
                    ?: throw IllegalStateException("读不到原图尺寸")
                val maxDim = maxOf(size[0], size[1])
                // 原图滤镜 + HDR 源 + 影调（含裁剪）：在 HDR 线性域裁剪调色，输出 Ultra HDR JPEG
                var hdrBytes: ByteArray? = null
                val srcHlg = runCatching { HeifLoader.isHdrTransfer(app, uri) }.getOrDefault(false)
                val srcGain = !srcHlg && runCatching { HeifLoader.isGainMapHdr(app, uri) }.getOrDefault(false)
                if (sel <= 0 && !tone.isNeutral && (srcHlg || srcGain)) {
                    var f16: Bitmap? = null
                    var cropF: Bitmap? = null
                    var gamut = FujiLuts.GAMUT_709
                    try {
                        if (srcHlg) {
                            f16 = HeifLoader.decodeFilterLinear(app, uri, maxDim, preferPreview = false)
                            gamut = FujiLuts.GAMUT_F
                        } else {
                            val g = HeifLoader.decodeFilterGainLinear(app, uri, maxDim)
                            f16 = g?.bitmap
                            gamut = g?.gamut ?: FujiLuts.GAMUT_709
                        }
                        val srcF = f16
                        if (srcF != null) {
                            cropF = if (crop.isIdentity) srcF else CropMath.renderCroppedF16(srcF, crop)
                            if (cropF != null) {
                                val exp = ToneGrading.exportHdr(cropF, gamut, tone)
                                if (exp != null) {
                                    try {
                                        hdrBytes = UltraHdr.encode(exp.base, exp.gain, exp.gainMaxLog)
                                    } finally {
                                        exp.base.takeIf { !it.isRecycled }?.recycle()
                                        exp.gain.takeIf { !it.isRecycled }?.recycle()
                                    }
                                }
                            }
                        }
                    } catch (t: Throwable) {
                        android.util.Log.w("EditSave", "hdr crop tone export failed: ${t.javaClass.simpleName} ${t.message}", t)
                    } finally {
                        if (cropF != null && cropF !== f16 && !cropF.isRecycled) cropF.recycle()
                        f16?.takeIf { !it.isRecycled }?.recycle()
                    }
                }
                if (hdrBytes != null) {
                    val tmp = File(dir, out.name + ".tmp")
                    tmp.outputStream().buffered().use { it.write(hdrBytes) }
                    if (out.exists()) out.delete()
                    if (!tmp.renameTo(out)) {
                        tmp.delete()
                        throw IllegalStateException("写盘失败")
                    }
                    ok = true
                } else {
                val full = HeifLoader.decodeFilterSdrBase(app, uri, maxDim)
                    ?: throw IllegalStateException("原图解码失败")
                var cropped: Bitmap? = null
                var rendered: Bitmap? = null
                try {
                    cropped = CropMath.renderCropped(full, crop)
                        ?: throw IllegalStateException("裁切渲染失败")
                    if (preset != null && inten > 0) {
                        val lut = FujiLuts.load(app, preset)
                        val outFiltered = Bitmap.createBitmap(cropped.width, cropped.height, Bitmap.Config.ARGB_8888)
                        try {
                            if (!FujiLuts.applySdrInto(cropped, lut, outFiltered, 0, inten)) {
                                outFiltered.recycle()
                                throw IllegalStateException("滤镜强度写入失败")
                            }
                        } catch (t: Throwable) {
                            if (!outFiltered.isRecycled) outFiltered.recycle()
                            throw t
                        }
                        rendered = outFiltered
                    } else {
                        rendered = cropped
                    }
                    outBmp = rendered
                    if (!tone.isNeutral) ToneGrading.applyInPlace(rendered, tone)
                    val tmp = File(dir, out.name + ".tmp")
                    val wrote = try {
                        tmp.outputStream().buffered().use { rendered.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                    } finally {
                        if (!rendered.isRecycled) rendered.recycle()
                        if (rendered !== cropped) cropped?.takeIf { !it.isRecycled }?.recycle()
                        outBmp = null
                    }
                    if (!wrote) {
                        tmp.delete()
                        throw IllegalStateException("压缩失败")
                    }
                    if (out.exists()) out.delete()
                    if (!tmp.renameTo(out)) {
                        tmp.delete()
                        throw IllegalStateException("写盘失败")
                    }
                    ok = true
                } finally {
                    if (full !== cropped && !full.isRecycled) full.recycle()
                }
                }
            } catch (t: Throwable) {
                fail = t
                android.util.Log.w("EditSave", "crop save failed: ${t.javaClass.simpleName} ${t.message}", t)
                runCatching { outBmp?.recycle() }
            }
            if (!ok && fail != null) android.util.Log.w("EditSave", "crop give up: ${fail?.message}")
            if (ok && !relay) MediaScannerConnection.scanFile(app, arrayOf(out.absolutePath), arrayOf("image/jpeg"), null)
            main.post {
                editSaving = false
                if (isFinishing || isDestroyed) return@post
                if (ok) {
                                        onSaved(out)
                } else {
                    Toast.makeText(this, "保存副本失败", Toast.LENGTH_SHORT).show()
                    onSaved(null)
                }
            }
        }
    }

    /** 接力编辑：把中间成片通过临时内容 URI 交给系统相册编辑页，不在相册里先留副本 */
    private fun launchSystemEditor(out: File) {
        if (!out.isFile) {
            Toast.makeText(this, "无法跳转到系统图片编辑", Toast.LENGTH_SHORT).show()
            return
        }
        val target = Uri.parse("content://com.heifviewer.share/f").buildUpon()
            .appendQueryParameter("p", out.absolutePath)
            .build()
        val send = Intent(Intent.ACTION_EDIT).apply {
            setDataAndType(target, "image/jpeg")
            clipData = ClipData.newRawUri(out.name, target)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        val r = runCatching { startActivity(send) }
        if (r.isFailure) {
            Toast.makeText(this, "未找到系统相册编辑页", Toast.LENGTH_SHORT).show()
        }
    }

    private fun mediaStoreUriFor(out: File): Uri? {
        val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        return runCatching {
            contentResolver.query(
                collection, arrayOf(MediaStore.Images.Media._ID),
                "${MediaStore.Images.Media.DATA} = ?", arrayOf(out.absolutePath), null
            )?.use { c ->
                if (c.moveToFirst()) ContentUris.withAppendedId(collection, c.getLong(0)) else null
            }
        }.getOrNull()
    }

    private fun openSavedCopy(out: File) {
        if (isFinishing || isDestroyed) return
        // singleTop 复用当前实例：清掉进程内槽位后发一个 VIEW Intent，让 onNewIntent 走 recreate，
        // 仅加载刚导出的副本（先 finish 再延迟 startActivity 会被 onDestroy 清掉回调，Android 12 也会拦截后台启动）
        takeStage()
        val next = Intent(this, ViewerActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            data = Uri.fromFile(out)
            putStringArrayListExtra(EXTRA_URIS, arrayListOf(Uri.fromFile(out).toString()))
            putStringArrayListExtra(EXTRA_NAMES, arrayListOf(out.name))
            putExtra(EXTRA_HDR, useHdr)
        }
        runCatching { startActivity(next) }
    }

    /** 编辑层打开时把底栏 / 缩略条一并收掉，整个屏幕只剩照片 + 滤镜条；退出时原样恢复 */
    private fun hideForFilterEdit(on: Boolean) {
        if (::strip.isInitialized) strip.setShown(!on, false)
        if (!::actions.isInitialized) return
        val buttons = if (::trash.isInitialized) arrayOf<View>(actions, trash, share)
        else arrayOf<View>(actions, share)
        for (b in buttons) {
            b.animate().cancel()
            b.alpha = if (on) 0f else 1f
        }
    }

    /**
     * 底栏左下角分享钮：先展开四功能菜单（分享 / 复制 / 移动 / 导出 JPG / HDR），
     * 选了具体动作再进入系统分享或文件夹选择弹窗。
     */
    private fun openShareSheet() {
        if (index !in uris.indices) return
        if (!::shareMenu.isInitialized) return
        if (liveTapped) stopLiveTap()
        root.dropLiveLock()
        root.bringChildToFront(shareMenu)
        shareMenu.show(share)
    }

    /** 复制 / 移动 / 导出：弹出目标文件夹选择弹窗（相簿 + 其他文件夹逐级进入） */
    private fun openFolderPicker(mode: com.heifviewer.ui.ShareSheet.Mode) {
        if (index !in uris.indices) return
        if (!::shareSheet.isInitialized) return
        val photoPath: String = uris.getOrNull(index)?.path ?: return
        shareSheet.prepare(
            sourceDir = File(photoPath).parentFile,
            imported = PhotoLibrary.collectionFolders(this),
            mode = mode
        )
        hideChrome(now = true)
        root.bringChildToFront(shareSheet)
        shareSheet.open()
    }

    /** 「其他文件夹…」：进目录树挑任意目录（MoveSheet 直接落在「所有文件」根层） */
    private fun openMoveSheet() {
        if (index !in uris.indices) return
        if (!::moveSheet.isInitialized) return
        val photoPath: String = uris.getOrNull(index)?.path ?: return
        val dir: String? = java.io.File(photoPath).parent
        moveSheet.prepare(
            sourceDirs = setOfNotNull(dir),
            imported = PhotoLibrary.collectionFolders(this)
        )
        moveSheet.startAtRoot = true
        hideChrome(now = true)
        // 抬到最上层：底栏胶囊 / 垃圾桶压在弹窗上会很难看
        root.bringChildToFront(moveSheet)
        moveSheet.open()
    }

    /**
     * 单张搬移。
     *
     * 和相册多选那套口径一致：收藏键跟着新路径改、媒体库旧路径扫一遍让它掉出去、
     * 新路径扫进来。移动成功后直接退场回图库 —— GalleryActivity.onResume 会静默重扫，
     * 图库那边就是新位置了；复制只提示一句，留在原地看着这张照片。
     */
    private fun transferFromViewer(target: File, copy: Boolean) {
        if (index !in uris.indices) return
        val uri = uris[index]
        val name = names.getOrElse(index) { uri.path?.let { File(it).name } ?: "photo" }
        val isVid = PhotoLibrary.isVideoName(name)
        val src = uri.path?.let { File(it) }
        val verb = if (copy) "复制" else "移动"
        cancelRequested = false
        taskProgress.onCancel = { cancelRequested = true }
        root.bringChildToFront(taskProgress)
        taskProgress.show(
            "正在$verb", "取消$verb", target, 1, if (isVid) "项" else "张", delayMs = 300L
        )
        Thread {
            var ok = false
            var cancelled = false
            var dstPath: String? = null
            if (cancelRequested) {
                cancelled = true
            } else if (src != null && src.isFile) {
                val same = !copy && src.parentFile?.absolutePath == target.absolutePath
                if (same) {
                    ok = true
                    dstPath = src.absolutePath
                } else {
                    val dst = com.heifviewer.ui.FileMoves.unique(target, src.name)
                    ok = if (copy) {
                        com.heifviewer.ui.FileMoves.copy(src, dst)
                    } else {
                        com.heifviewer.ui.FileMoves.move(src, dst)
                    }
                    if (ok) {
                        if (!copy) {
                            MediaScannerConnection.scanFile(this, arrayOf(src.absolutePath), null, null)
                        }
                        MediaScannerConnection.scanFile(this, arrayOf(dst.absolutePath), null, null)
                        dstPath = dst.absolutePath
                    }
                }
            }
            val from = src?.absolutePath
            val to = dstPath
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    taskProgress.finish()
                    return@runOnUiThread
                }
                taskProgress.finish()
                if (cancelled) return@runOnUiThread
                if (!ok) {
                    closeTransferSheets(quiet = false)
                    Toast.makeText(this, "无法$verb：目标文件夹没有写入权限", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                // 收藏是路径的记号：路径变了不跟着搬，收藏就丢了（必须在主线程落盘）
                if (to != null && from != null && to != from && Favorites.isFav(from)) {
                    Favorites.setFavs(listOf(from), false)
                    Favorites.setFavs(listOf(to), true)
                }
                closeTransferSheets(quiet = true)
                if (!copy) finishNow()
            }
        }.start()
    }

    /** 导出当前这一张到指定文件夹：HDR 源输出 Ultra HDR JPEG，其余 JPG，视频原样复制 */
    private fun exportFromViewer(target: File) {
        if (index !in uris.indices) return
        val uri = uris[index]
        val name = names.getOrElse(index) { uri.path?.let { File(it).name } ?: "photo" }
        val isVid = PhotoLibrary.isVideoName(name)
        cancelRequested = false
        taskProgress.onCancel = { cancelRequested = true }
        root.bringChildToFront(taskProgress)
        taskProgress.show(
            "正在导出", "取消导出", target, 1, if (isVid) "项" else "张", delayMs = 0L
        )
        val app = applicationContext
        Thread {
            val r = com.heifviewer.ui.MediaExport.export(
                app, uri, name, isVid, target,
                cancelled = { cancelRequested },
                onProgress = { frac ->
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed && taskProgress.isActive() && !cancelRequested) {
                            taskProgress.update(0, frac)
                        }
                    }
                }
            )
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    taskProgress.finish()
                    return@runOnUiThread
                }
                taskProgress.finish()
                if (r != com.heifviewer.ui.MediaExport.CANCELLED &&
                    r != com.heifviewer.ui.MediaExport.OK
                ) {
                    Toast.makeText(this, "导出失败：目标文件夹没有写入权限", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    /** 搬移结束后收掉还开着的面板（分享面板点选即收；目录树弹窗要等搬完才收） */
    private fun closeTransferSheets(quiet: Boolean) {
        if (::shareSheet.isInitialized && shareSheet.isOpen()) {
            if (quiet) shareSheet.closeQuietly() else shareSheet.dismiss()
        }
        if (::moveSheet.isInitialized && moveSheet.isOpen()) {
            if (quiet) moveSheet.closeQuietly() else moveSheet.dismiss()
        }
    }

    /**
     * 「打开文件所在位置」：交给系统文件管理器定位到这张照片所在目录。
     * 和精选集的「在文件管理中显示」同一套探测顺序；只给外部存储的文档 URI。
     */
    private fun revealInFiles(fileUri: Uri) {
        val dir = fileUri.path?.let { File(it).parentFile }
        val docId = dir?.let { documentIdOf(it) }
        val uri = docId?.let {
            runCatching {
                android.provider.DocumentsContract.buildDocumentUri(
                    "com.android.externalstorage.documents", it
                )
            }.getOrNull()
        }
        if (uri == null) {
            Toast.makeText(this, "无法打开文件管理器", Toast.LENGTH_SHORT).show()
            return
        }
        val types = listOf("vnd.android.document/directory", "resource/folder")
        val packages = listOf(null, "com.android.documentsui", "com.google.android.documentsui")
        for (type in types) for (pkg in packages) {
            val i = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, type)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            if (pkg != null) i.setPackage(pkg)
            if (i.resolveActivity(packageManager) == null) continue
            if (runCatching { startActivity(i) }.isSuccess) return
        }
        Toast.makeText(this, "未安装文件管理器", Toast.LENGTH_SHORT).show()
    }

    /** 绝对路径 → DocumentsUI 的 documentId（primary:sony HIF/back / 1B2C-3D4E:DCIM） */
    private fun documentIdOf(dir: File): String? {
        val canon = runCatching { dir.canonicalPath }.getOrNull()?.trimEnd('/') ?: return null
        val primary = runCatching {
            android.os.Environment.getExternalStorageDirectory().canonicalPath
        }.getOrNull()?.trimEnd('/')
        return when {
            primary != null && canon.startsWith("$primary/") ->
                "primary:" + canon.removePrefix("$primary/")
            canon.startsWith("/storage/") -> {
                val rest = canon.removePrefix("/storage/")
                if (rest.contains('/')) "${rest.substringBefore('/')}:" + rest.substringAfter('/') else null
            }
            else -> null
        }
    }

    private fun openDelete() {
        if (index !in uris.indices) return
        if (!::deleteSheet.isInitialized) return
        if (liveTapped) stopLiveTap()
        root.dropLiveLock()
        confirmKind = if (trashMode) ConfirmKind.PURGE else ConfirmKind.DELETE
        if (trashMode) {
            // 回收站里这一下是不可撤销的，文案要说清楚"没了"，不让用户以为还能再找回来
            deleteSheet.titleText = "永久删除这张照片？"
            deleteSheet.bodyText = "此操作不可撤销。照片将从所有相簿中永久移除。"
            deleteSheet.confirmText = "永久删除"
            deleteSheet.confirmTint = null
            deleteSheet.confirmCountdownSeconds = 3
        } else {
            // 和图库多选那张同一个口径：标题带张数（这里恒为 1），小字走默认
            deleteSheet.titleText = "删除这张照片？"
            deleteSheet.bodyText = null
            deleteSheet.confirmText = null
            deleteSheet.confirmTint = null
            deleteSheet.confirmCountdownSeconds = 0
        }
        deleteSheet.open(root)
    }

    /** 恢复：先问一句再动。照片会回到删除前所在的文件夹 */
    private fun openRestore() {
        if (index !in uris.indices) return
        if (!::deleteSheet.isInitialized) return
        confirmKind = ConfirmKind.RESTORE
        deleteSheet.titleText = "恢复此照片？"
        deleteSheet.bodyText = "照片将移回原文件夹，并重新出现在图库中。"
        deleteSheet.confirmText = "恢复"
        deleteSheet.confirmTint = Theme.palette.accent
        deleteSheet.confirmCountdownSeconds = 0
        deleteSheet.open(root)
    }

    /** 当前这张在回收站里的条目 */
    private fun currentTrashEntry(): Trash.Entry? {
        val uri = uris.getOrNull(index) ?: return null
        val path = uri.path ?: return null
        return Trash.list().firstOrNull { Trash.fileOf(it)?.absolutePath == path }
    }

    private fun confirmPurge() {
        val entry = currentTrashEntry() ?: run {
            closeDeleteSheet()
            Toast.makeText(this, "“最近删除”中找不到此照片", Toast.LENGTH_SHORT).show()
            return
        }
        Trash.purge(listOf(entry))
        closeDeleteSheet()
        removeCurrentPhoto()
    }

    private fun confirmRestore() {
        val entry = currentTrashEntry() ?: run {
            closeDeleteSheet()
            Toast.makeText(this, "“最近删除”中找不到此照片", Toast.LENGTH_SHORT).show()
            return
        }
        if (Trash.restore(entry)) {
            closeDeleteSheet()
            removeCurrentPhoto()
        } else {
            closeDeleteSheet()
            Toast.makeText(
                this, "无法恢复：原文件夹不存在或已有同名文件", Toast.LENGTH_LONG
            ).show()
        }
    }

    /**
     * 真的删：只走系统"最近删除"。
     *
     * 不用 delete() 直接抹文件 —— 那样删了就没了，用户要的是能在系统文件管理里找回。
     * 也就意味着必须先在这张照片和 MediaStore 的一行对上；对不上（没被系统索引）
     * 就如实说删不了，不偷偷退化成永久删除。
     */
    /**
     * 删除不经过系统：文件搬进 App 私有目录里的回收站（[Trash]），
     * 再把媒体库里对应的那一行摘掉（不然系统相册还会挂一张指向空路径的灰块）。
     */
    private fun confirmDelete() {
        val uri = uris.getOrNull(index) ?: return closeDeleteSheet()
        val path = uri.path
        if (path == null) {
            closeDeleteSheet()
            Toast.makeText(this, "无法删除：此照片不位于本机文件", Toast.LENGTH_SHORT).show()
            return
        }
        val added = addedAt.getOrNull(index)?.takeIf { it > 0L }
            ?: com.heifviewer.ui.PhotoLibrary.addedMillis(this, uri)
        val entry = Trash.moveIn(File(path), added, addedSrc.getOrNull(index) ?: com.heifviewer.ui.ADDED_SRC_NONE)
        if (entry == null) {
            closeDeleteSheet()
            Toast.makeText(this, "无法移动文件：可能正被其他 App 使用", Toast.LENGTH_SHORT).show()
            return
        }
        runCatching {
            val mName = if (entry.motionOrigPath.isNotEmpty()) File(entry.motionOrigPath).name else ""
            Trash.detachFromMediaStore(this, path, entry.name, entry.motionOrigPath, mName)
        }
        removeCurrentPhoto()
    }

    /** 文件路径 → MediaStore 那一行；路径查不到再退回按文件名查（同名多份取最新一条） */
    private fun mediaStoreUri(path: String, name: String): Uri? {
        val col = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        @Suppress("DEPRECATION")
        val dataCol = MediaStore.Images.Media.DATA
        val cursor = runCatching {
            contentResolver.query(col, arrayOf(MediaStore.Images.Media._ID), "$dataCol=?", arrayOf(path), null)
                ?: return null
        }.getOrNull()
        cursor?.use {
            if (it.moveToFirst()) return ContentUris.withAppendedId(col, it.getLong(0))
        }
        if (name.isBlank()) return null
        val c2 = runCatching {
            contentResolver.query(
                col,
                arrayOf(MediaStore.Images.Media._ID),
                "${MediaStore.Images.Media.DISPLAY_NAME}=?",
                arrayOf(name),
                "${MediaStore.Images.Media._ID} DESC"
            )
        }.getOrNull() ?: return null
        c2.use {
            return if (it.moveToFirst()) ContentUris.withAppendedId(col, it.getLong(0)) else null
        }
    }

    private fun closeDeleteSheet() {
        if (::deleteSheet.isInitialized) deleteSheet.closeQuietly()
    }

    /** 删成之后：把这一张从名单里摘掉，落到相邻那张（删的是最后一张就往前退一张） */
    private fun removeCurrentPhoto() {
        val pos = index
        if (pos !in uris.indices) {
            closeDeleteSheet()
            return
        }
        uris.removeAt(pos)
        if (pos < names.size) names.removeAt(pos)
        aspects = aspects.without(pos)
        addedAt = addedAt.without(pos)
        addedSrc = addedSrc.without(pos)
        addedMemo.clear()
        closeDeleteSheet()
                if (uris.isEmpty()) {
            finishNow()
            return
        }
        index = pos.coerceAtMost(uris.lastIndex)
        prevIndex = index
        deck.refreshList(index)
        onPageSettled(index)
        strip.pos = index.toFloat()
    }

    private fun FloatArray.without(i: Int): FloatArray {
        if (i !in indices) return this
        val out = FloatArray(size - 1)
        var k = 0
        for (j in indices) if (j != i) out[k++] = this[j]
        return out
    }

    private fun LongArray.without(i: Int): LongArray {
        if (i !in indices) return this
        val out = LongArray(size - 1)
        var k = 0
        for (j in indices) if (j != i) out[k++] = this[j]
        return out
    }

    private fun IntArray.without(i: Int): IntArray {
        if (i !in indices) return this
        val out = IntArray(size - 1)
        var k = 0
        for (j in indices) if (j != i) out[k++] = this[j]
        return out
    }

    // ------------------------------------------------------------------ 收藏

    /** 圆底：半径给到一半高度就是正圆，用的就是底栏那颗同一套毛玻璃壳 */
    /** 当前这张是不是收藏了：换图标 + 换颜色 */
    private fun updateHeart() {
        if (!::heart.isInitialized) return
        if (::edit.isInitialized) {
            edit.visibility = if (trashMode || externalMode || isVideoAt(index)) View.GONE else View.VISIBLE
        }
        val u = uris.getOrNull(index)?.toString() ?: return
        val on = Favorites.isFav(u)
        heart.setImageResource(
            if (on) com.heifviewer.R.drawable.ic_heart_fill_light else com.heifviewer.R.drawable.ic_heart_light
        )
        heart.setColorFilter(if (on) Theme.palette.accent else Theme.palette.icon, PorterDuff.Mode.SRC_IN)
        heart.contentDescription = if (on) "取消收藏" else "收藏"
    }

    /**
     * 点爱心：就这一张，就地改。
     *
     * 从精选集进来的那一趟，取消收藏之后当前这张不会立刻消失 —— 用户正看着它。
     * 等退回相册，列表已经是新的了（那边挂的是同一个变更通知）。
     */
    private fun toggleFav() = toggleFavAt(index)

    /** 收藏 / 取消收藏第 [pos] 张：底部常驻爱心与三张卡上的爱心一起对齐 */
    private fun toggleFavAt(pos: Int) {
        if (pos !in uris.indices) return
        Favorites.toggle(uris[pos].toString())
        updateHeart()
        refreshCardFavs()
    }

    /** 三张卡上的爱心按各自绑的照片重画（卡是复用的，绑定关系随时会变） */
    private fun refreshCardFavs() {
        if (!::sheet.isInitialized) return
        for (c in sheet.cards) {
            val i = c.boundIndex
            val u = uris.getOrNull(i)?.toString()
            c.setFav(u != null && Favorites.isFav(u))
        }
    }

    private fun animateScrimTo(bg: Int) {
        val from = scrimColor
        if (from == bg) {
            scrim.setBackgroundColor(bg)
            return
        }
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = Motion.OVERLAY_MS
            interpolator = Curves.Standard
            val ev = ArgbEvaluator()
            addUpdateListener { a ->
                val t = a.animatedValue as Float
                val c = ev.evaluate(t, from, bg) as Int
                scrimColor = c
                scrim.setBackgroundColor(c)
                if (windowOpaque) window.setBackgroundDrawable(ColorDrawable(c))
            }
            start()
        }
    }

    override fun onStripTap(index: Int) {
        if (index !in uris.indices || !::deck.isInitialized) return
        if (index == deck.index) return
        val delta = index - deck.index
        val slide = abs(delta) == 1 && deck.stride > 0f
        val oldPos = strip.pos
        deck.jumpTo(index, animate = true)
        // 相邻页：主图位移会通过 onShiftChanged 带动缩略条一起滑；
        // 跨多张直接落位时，条自身补一段平滑滑到选中项。
        if (!slide) {
            strip.pos = oldPos
            strip.animatePosTo(index.toFloat())
        }
        onMotionActive()
    }

    override fun onChipPressDown() {
        if (chromeVisible) rescheduleChromeHide(6000L)
    }

    override fun onChipTap() {
        if (chromeVisible) rescheduleChromeHide(4000L)
        if (!hdrSupported) {
            Toast.makeText(this, "此屏幕不支持 HDR 显示", Toast.LENGTH_SHORT).show()
            return
        }
        toggleHdr()
    }

    override fun onDismissStarted() {
        // 下滑退场：视频立刻收掉回到海报层，让照片跟着手指走（不能钉在屏幕中间）
        pendingAutoPlayVideo = -1
        if (videoActive) stopVideoPlayback(restoreUi = false)
        // 大拇指一走，顶上的 HDR 和底下的缩略条、工具排是"一起"淡掉的（同一条时长），
        // 不能上面瞬间没、下面还亮着 —— 那样退场一眼就看出是两套东西在各自收尾
        chromeVisible = false
        setSystemBarsVisible(false)
        chromeTimer?.let { main.removeCallbacks(it) }
        chromeTimer = null
        chrome.setShown(false)
        stripShown = false
        strip.setShown(false, animate = true)
        fadeBottoms(0f, DISMISS_FADE_MS)
        // 退场要把网格露出来，窗口底立刻恢复透明；
        // 外部查看器背后不是网格，保持不透明，避免透明窗口退场合成出照片残影
        if (!externalMode) setWindowOpaque(false)
    }

    override fun onDismissCancelled() {
        // 下滑拉了一半松手退回：窗口底色和顶栏/底栏要一起回来（视频已在开始下滑时收回海报）
        setWindowOpaque(true)
        applyMode(false)
    }

    /** 底部这一排（分享 + 工具排整组 + 删除）一起淡：退场时谁都不能单独留着 */
    private fun fadeBottoms(target: Float, ms: Long) {
        val views = if (::trash.isInitialized) arrayOf<View>(actions, trash, share)
        else arrayOf<View>(actions, share)
        for (v in views) {
            v.animate().cancel()
            v.animate().alpha(target).setDuration(ms)
                .setInterpolator(if (target > 0.5f) Curves.Decel else Curves.Standard)
                .start()
        }
    }

    /** 窗口背景：透明 = 退场时能看见背后的网格；不透明 = 裁边不露背后，底色随主题 */
    private fun setWindowOpaque(opaque: Boolean) {
        val color = if (opaque) Palette.BG else Color.TRANSPARENT
        if (windowOpaque == opaque) return
        windowOpaque = opaque
        window.setBackgroundDrawable(ColorDrawable(color))
    }

    override fun finishViewer() {
        finishNow()
    }

    // ------------------------------------------------------------------ 翻页回调

    override fun photoCount(): Int = uris.size

    // ---------------------------------------------------------------- 视频 / 实况

    private fun isVideoAt(i: Int): Boolean =
        uris.getOrNull(i)?.let { com.heifviewer.ui.PhotoLibrary.isVideoUri(this, it) } ?: false

    /**
     * 视频页：画一张海报帧，中间摆播放键。
     *
     * 不走 HeifLoader 那条解码路，也不请求高清补丁 —— 视频的"清楚"由播放器给，
     * 静态海报只要够铺满屏。
     */
    private fun bindVideoPage(i: Int, surface: PhotoSurface, primary: Boolean) {
        val uri = uris[i]
        val cached = videoPosters[i]
        if (cached != null && !cached.isRecycled) {
            if (surface.displayBitmap() !== cached) surface.setPhoto(cached, null)
            if (primary) spinner.visibility = View.GONE
        } else {
            if (surface.displayBitmap() == null) {
                surface.clearPhoto()
                if (primary) spinner.visibility = View.VISIBLE
            }
            requestVideoPoster(i)
        }
        VideoMeta.ensure(this, uri) {
            updatePlayHint()
            invalidateAllSurfaces()
            syncSheet()
        }
        VideoMeta.ensureHdr(this, uri) {
            updateChip()
            syncSheet()
        }
        if (primary) {
            updatePlayHint()
            updateChip()
            syncSheet()
        }
    }

    /** 后台抽视频海报帧；同一页 in-flight 去重，抽完塞进缓存并贴到已绑定的页上 */
    private fun requestVideoPoster(i: Int) {
        if (i !in uris.indices || !isVideoAt(i)) return
        val cached = videoPosters[i]
        if (cached != null && !cached.isRecycled) return
        if (!videoPosterInFlight.add(i)) return
        val uri = uris[i]
        videoPosterWorker.execute {
            val b = VideoThumbs.poster(this, uri, videoPosterDim())
            main.post {
                videoPosterInFlight.remove(i)
                if (b != null) {
                    videoPosters[i] = b
                    for (s in deck.allSurfaces()) {
                        if (s.pageIndex == i && s.displayBitmap() == null) {
                            s.setPhoto(b, null)
                        }
                    }
                }
                if (index == i) {
                    spinner.visibility = View.GONE
                    updatePlayHint()
                }
            }
        }
    }

    private fun videoPosterDim(): Int {
        val dm = resources.displayMetrics
        return max(dm.widthPixels, dm.heightPixels).coerceAtLeast(1280)
    }

    private fun invalidateAllSurfaces() {
        for (s in deck.allSurfaces()) s.invalidate()
    }

    private fun updatePlayHint() {}

    private fun openVideoAt(i: Int) = startVideo(i)

    // ---------------------------------------------------------------- 查看器内视频播放

    override fun blocksSheet(): Boolean = false

    /** 视频上滑拉详情：先停播回到海报，再让抽屉接管这段手势 */
    override fun onSheetPullUp() {
        if (videoActive) stopVideoPlayback(restoreUi = true)
        flushSheetSync()
    }

    private fun setupVideoUi() {
        val vc = VideoControlsView(this)
        // 插在 chrome 浮层之前：视频只贡献浮在照片底栏上的播放胶囊，
        // 顶栏返回/信息药丸、底栏分享/工具排/删除、缩略条全部沿用照片那一套，
        // z 序上也让它们压在视频层之上
        val at = if (::chrome.isInitialized) root.indexOfChild(chrome).coerceAtLeast(0) else -1
        if (at >= 0) {
            root.addView(vc, at, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            ))
        } else {
            root.addView(vc, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            ))
        }
        videoUi = vc
        root.videoUi = vc
        vc.listener = object : VideoControlsView.Listener {
            override fun onPlayPause() = videoPlayPause()
            override fun onMuteToggle() = videoToggleMute()
            override fun onScrubStart() = onVideoScrubStart()
            override fun onScrubPreview(fraction: Float) = onVideoScrubPreview(fraction)
            override fun onScrubEnd(fraction: Float) = onVideoScrubEnd(fraction)
            override fun onScrubCancel() = onVideoScrubCancel()
        }
        vc.setInsets(insetTopPx, insetBottomPx)
    }

    private fun ensureVideoLayer(): MotionPlayer {
        videoLayer?.let { return it }
        val layer = MotionPlayer(this, useTexture = false)
        layer.visibility = View.GONE
        // 紧跟在 scrim/deck 之后：默认层级 SurfaceView 在窗口上挖洞透出视频帧，
        // 后画的浮层/控件仍然压在它上面（和旧独立视频页同一套层级）。
        root.addView(layer, 2, FrameLayout.LayoutParams(1, 1))
        // 窗口层里的幕布：视频 SurfaceView 挖洞透出，它的 alpha 不能小于 1（否则透出后面的相册）。
        // 首帧前用海报盖住洞，首帧后视频直接不透明、幕布淡出，过渡不露相册。
        val curtain = VideoCurtainView(this).apply {
            visibility = View.GONE
            alpha = 0f
            isClickable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        root.addView(curtain, 3, FrameLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.MATCH_PARENT
        ))
        videoCurtain = curtain
        videoLayer = layer
        return layer
    }

    private fun startVideo(i: Int) {
        if (videoActive) return
        if (i !in uris.indices || !isVideoAt(i)) return
        val uri = uris[i]
        val surface = deck.currentSurface() ?: return
        if (surface.pageIndex != i) return
        val fit = RectF()
        surface.fitRect(fit)
        if (fit.width() < 8f || fit.height() < 8f) return
        // 实况层先收干净，两套动态层不复用同一个解码器
        if (liveTapped) stopLiveTap() else onPhotoLongPressEnd()
        cancelLivePreload()
        releaseLive()
        val layer = ensureVideoLayer()
        val curRect = videoPhotoTmp
        surface.photoRect(curRect)
        if (curRect.width() >= 8f && curRect.height() >= 8f) {
            layer.setVideoBounds(curRect.left, curRect.top, curRect.width(), curRect.height())
            videoLastPhoto.set(curRect)
        } else {
            layer.setVideoBounds(fit.left, fit.top, fit.width(), fit.height())
            videoLastPhoto.setEmpty()
        }
        // 进视频前先在窗口层盖上海报幕布：视频层随后从 alpha 0 藏到首帧上屏，
        // 这期间洞下面透出来的也是海报，而不是相册网格。
        val poster = videoPosters[i] ?: surface.displayBitmap()
        if (poster != null && !poster.isRecycled && curRect.width() >= 8f && curRect.height() >= 8f) {
            videoCurtain?.show(poster, curRect)
        } else {
            videoCurtain?.hideNow()
        }
        layer.visibility = View.VISIBLE
        layer.conceal()
        videoActive = true
        videoPage = i
        videoUri = uri
        videoPlaying = true
        videoEnded = false
        videoScrubbing = false
        videoWasPlayingBeforeScrub = false
        videoMuted = systemMuted()
        videoGeometryDirty = true
        videoLastPhoto.setEmpty()
        prepareVideoChrome()
        videoUi.begin(uri, videoMuted)
        videoUi.setInsets(insetTopPx, insetBottomPx)
        videoUi.setProgress(0L, VideoMeta.duration(uri))
        layer.setPreferredFrameRate(VideoMeta.frameRate(uri))
        // HDR 视频：海报是 SDR 帧、硬解输出是 HDR 帧，屏幕亮度会明显抬一档。
        // 首次从海报切进视频时用更长的匀速交叉淡入，避免 140ms 急淡入看起来像突然闪亮。
        val revealMs = if (VideoMeta.isHdr(uri)) 480L else 140L
        startVideoFollow()
        startVideoTicker()
        layer.play(
            uri,
            muted = videoMuted,
            loop = false,
            onFirstFrame = {
                if (videoActive && index == videoPage && videoUri == uri) {
                    updateVideoGeometry(force = true)
                    // 首帧已经上屏：视频层直接置为不透明（避免洞透出相册），
                    // 由上面的海报幕布做 480ms(HDR)/140ms 淡出完成交叉过渡。
                    layer.reveal(animated = false)
                    videoCurtain?.fadeOut(revealMs)
                    showVideoChrome(autoHide = true, delayMs = 2500L)
                }
            },
            onEnd = {
                if (videoActive && index == videoPage && videoUri == uri) onVideoEnded()
            }
        )
        updateVideoGeometry(force = true)
        showVideoChrome(autoHide = true, delayMs = 2200L)
    }

    /** 视频起播前：收起详情抽屉，并把浮层状态切回普通照片那一套 */
    private fun prepareVideoChrome() {
        chromeTimer?.let { main.removeCallbacks(it) }
        chromeTimer = null
        immersive = false
        applyVideoBackdrop(immersive = false, animate = false)
        if (::sheet.isInitialized && !sheet.isClosed) sheet.close()
    }

    private fun videoPlayPause() {
        if (!videoActive || videoScrubbing) return
        if (videoPlaying) {
            videoPlaying = false
            videoLayer?.pause(fadeMs = 120L)
            stopVideoTicker()
            val d = videoLayer?.duration() ?: VideoMeta.duration(videoUri ?: return)
            val p = videoLayer?.position() ?: 0L
            if (d > 0) videoUi.setProgress(p, d)
            videoUi.setPlaying(false, videoEnded)
            showVideoChrome(autoHide = false)
            return
        }
        if (videoEnded) {
            val u = videoUri ?: return
            val layer = videoLayer ?: return
            videoEnded = false
            videoPlaying = true
            videoUi.setPlaying(true, false)
            layer.play(
                u,
                muted = videoMuted,
                loop = false,
                onFirstFrame = {
                    if (videoActive && index == videoPage && videoUri == u) {
                        updateVideoGeometry(force = true)
                        // 重播时视频层本来就还是不透明的，直接保持 alpha 1；
                        // 千万不能做 0→1 淡入，否则洞会透出后面的相册。
                        layer.reveal(animated = false)
                    }
                },
                onEnd = {
                    if (videoActive && index == videoPage && videoUri == u) onVideoEnded()
                }
            )
            startVideoTicker()
            showVideoChrome(autoHide = true, delayMs = 2500L)
        } else {
            videoLayer?.resume()
            videoPlaying = true
            startVideoTicker()
            videoUi.setPlaying(true, false)
            showVideoChrome(autoHide = true, delayMs = 2500L)
        }
    }

    private fun videoToggleMute() {
        if (!videoActive) return
        videoMuted = !videoMuted
        videoLayer?.setMuted(videoMuted)
        videoUi.setMuted(videoMuted)
    }

    private fun onVideoEnded() {
        videoPlaying = false
        videoEnded = true
        stopVideoTicker()
        cancelVideoChromeHide()
        val d = videoLayer?.duration() ?: VideoMeta.duration(videoUri ?: return)
        if (d > 0) videoUi.setProgress(d, d)
        videoUi.setPlaying(false, true)
        showVideoChrome(autoHide = false)
    }

    private fun onVideoScrubStart() {
        if (!videoActive) return
        videoScrubbing = true
        videoWasPlayingBeforeScrub = videoPlaying
        if (videoPlaying) {
            videoLayer?.pause(fadeMs = 0L)
            videoPlaying = false
            stopVideoTicker()
        }
        cancelVideoChromeHide()
        videoUi.setDragging(true)
        videoUi.setPlaying(false, videoEnded, hideCenter = true)
        lastScrubSeekAt = 0L
        videoLayer?.beginScrub()
    }

    private fun onVideoScrubPreview(fraction: Float) {
        if (!videoActive) return
        val d = videoLayer?.duration()?.takeIf { it > 0L }
            ?: VideoMeta.duration(videoUri ?: return)
        if (d <= 0L) return
        val f = fraction.coerceIn(0f, 1f)
        val ms = (f * d).toLong().coerceIn(0L, d)
        videoUi.setScrubFraction(f, ms, d)
        // 不走固定 120ms 定时器：MotionPlayer 内部串行化为"最多一个在途关键帧 seek + 只保留最新目标"，
        // 每个拖动事件都能立刻更新目标，不会把旧位置堆进 MediaPlayer 队列。
        lastScrubSeekAt = SystemClock.uptimeMillis()
        videoLayer?.scrubTo(ms)
    }

    private fun onVideoScrubEnd(fraction: Float) {
        if (!videoActive) return
        val d = videoLayer?.duration()?.takeIf { it > 0L }
            ?: VideoMeta.duration(videoUri ?: return)
        val f = fraction.coerceIn(0f, 1f)
        val ms = (f * d).toLong().coerceIn(0L, d)
        val wasPlaying = videoWasPlayingBeforeScrub
        videoWasPlayingBeforeScrub = false
        videoScrubbing = false
        videoUi.setDragging(false)
        videoUi.setProgress(ms, d)
        val targetUri = videoUri
        if (wasPlaying) {
            videoEnded = false
            videoPlaying = true
            videoUi.setPlaying(true, false)
            videoLayer?.endScrub(ms) {
                if (!videoActive || videoUri != targetUri || videoScrubbing) return@endScrub
                videoLayer?.resume()
                startVideoTicker()
                showVideoChrome(autoHide = true, delayMs = 2500L)
            }
        } else {
            val atEnd = ms >= d - 120L
            videoEnded = atEnd
            videoPlaying = false
            videoUi.setPlaying(false, atEnd)
            videoLayer?.endScrub(ms)
            showVideoChrome(autoHide = false)
        }
    }

    private fun onVideoScrubCancel() {
        if (!videoActive) return
        val wasPlaying = videoWasPlayingBeforeScrub
        videoWasPlayingBeforeScrub = false
        videoScrubbing = false
        videoUi.setDragging(false)
        videoLayer?.cancelScrub()
        val d = videoLayer?.duration() ?: videoUri?.let { VideoMeta.duration(it) } ?: 0L
        val p = videoLayer?.position() ?: 0L
        if (d > 0) videoUi.setProgress(p, d)
        if (wasPlaying) {
            videoPlaying = true
            videoLayer?.resume()
            videoUi.setPlaying(true, false)
            startVideoTicker()
            showVideoChrome(autoHide = true, delayMs = 2500L)
        } else {
            videoUi.setPlaying(false, videoEnded)
            showVideoChrome(autoHide = false)
        }
    }

    private val videoTick = object : Runnable {
        override fun run() {
            if (!videoActive || !videoPlaying || videoScrubbing) return
            val layer = videoLayer
            if (layer != null) {
                val d = layer.duration()
                val p = layer.position()
                if (d > 0L) videoUi.setProgress(p, d)
            }
            main.postDelayed(this, 80L)
        }
    }

    private fun startVideoTicker() {
        main.removeCallbacks(videoTick)
        if (videoActive && videoPlaying) main.post(videoTick)
    }

    private fun stopVideoTicker() {
        main.removeCallbacks(videoTick)
    }

    private val videoChromeHide = Runnable {
        if (videoActive && videoPlaying && !videoScrubbing) hideVideoChrome()
    }

    private fun scheduleVideoChromeHide(delayMs: Long = 2800L) {
        main.removeCallbacks(videoChromeHide)
        if (videoActive && videoPlaying && !videoScrubbing) main.postDelayed(videoChromeHide, delayMs)
    }

    private fun cancelVideoChromeHide() {
        main.removeCallbacks(videoChromeHide)
    }

    /** 视频播放时整套 chrome（顶栏药丸 + 底栏 + 缩略条 + 播放胶囊）一起显隐 */
    private fun showVideoChrome(autoHide: Boolean, delayMs: Long = 2800L) {
        if (!videoActive) return
        chromeVisible = true
        applyVideoBackdrop(immersive = false, animate = true)
        setSystemBarsVisible(true)
        chrome.setShown(true)
        stripShown = true
        strip.setShown(true, animate = true)
        fadeBottoms(1f, 190L)
        videoUi.showChrome(animated = true)
        cancelVideoChromeHide()
        if (autoHide) scheduleVideoChromeHide(delayMs)
    }

    private fun hideVideoChrome() {
        if (videoScrubbing) return
        cancelVideoChromeHide()
        chromeVisible = false
        applyVideoBackdrop(immersive = true, animate = true)
        setSystemBarsVisible(false)
        chrome.setShown(false)
        stripShown = false
        strip.setShown(false, animate = true)
        fadeBottoms(0f, 150L)
        videoUi.hideChrome(animated = true)
    }

    private fun toggleVideoChrome() {
        if (videoScrubbing) return
        if (videoPlaying) {
            if (videoUi.isChromeShown) hideVideoChrome()
            else showVideoChrome(autoHide = true)
        } else {
            showVideoChrome(autoHide = false)
        }
    }

    private val videoFollowFrame = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!videoActive) {
                videoFollowing = false
                return
            }
            updateVideoGeometry(force = false)
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private fun startVideoFollow() {
        if (videoFollowing) return
        videoFollowing = true
        Choreographer.getInstance().postFrameCallback(videoFollowFrame)
    }

    private fun stopVideoFollow() {
        videoFollowing = false
        runCatching { Choreographer.getInstance().removeFrameCallback(videoFollowFrame) }
    }

    /**
     * 视频图层贴住海报当前矩形：直接改 SurfaceView 布局位置/尺寸（不缩放图层）。
     *
     * SurfaceView 在宿主窗口里是"挖洞透出视频"，窗口只挖 View 布局这么大的洞；
     * 用 SurfaceControl 把图层放大，超出洞的部分会被窗口里的照片/底色挡住，
     * 而且静态海报与动态视频帧对不上，看起来就是断层错位。布局跟着缩放走，
     * 挖洞区域与视频画面始终一致，双指/双击缩放都完整跟手。
     */
    private fun updateVideoGeometry(force: Boolean) {
        if (!videoActive) return
        val layer = videoLayer ?: return
        // 翻页吸附期间页号已经切到新页，但视频层还跟着正在滑走的那一页（videoPage）走；
        // 两页都在 PhotoDeck 的 pages 里，按 pageIndex 找到源页，再把它当前的 translationX 叠上。
        val surface = deck.surfaceAt(videoPage) ?: return
        if (surface.pageIndex != videoPage) return
        val photo = videoPhotoTmp
        surface.photoRect(photo)
        val tx = surface.translationX
        val ty = surface.translationY
        photo.offset(tx, ty)
        if (photo.width() < 8f || photo.height() < 8f) return
        if (force || videoGeometryDirty ||
            abs(photo.left - videoLastPhoto.left) > 0.05f ||
            abs(photo.top - videoLastPhoto.top) > 0.05f ||
            abs(photo.right - videoLastPhoto.right) > 0.05f ||
            abs(photo.bottom - videoLastPhoto.bottom) > 0.05f
        ) {
            videoLastPhoto.set(photo)
            videoGeometryDirty = false
            layer.setVideoBounds(photo.left, photo.top, photo.width(), photo.height())
            videoCurtain?.updateRect(photo)
        }
    }

    private fun stopVideoPlayback(restoreUi: Boolean = true) {
        if (!videoActive) return
        videoActive = false
        videoPlaying = false
        videoEnded = false
        videoScrubbing = false
        videoWasPlayingBeforeScrub = false
        videoPage = -1
        videoUri = null
        stopVideoFollow()
        stopVideoTicker()
        cancelVideoChromeHide()
        if (::videoUi.isInitialized) videoUi.end()
        videoLayer?.let { layer ->
            layer.pause(fadeMs = 0L)
            layer.resetTransform()
            layer.stop()
            layer.park()
            layer.visibility = View.GONE
        }
        videoLastPhoto.setEmpty()
        videoCurtain?.hideNow()
        if (restoreUi) {
            applyMode(false)
            updatePlayHint()
            syncSheet()
        }
    }

    /** 这一页有没有"动"：视频由播放器负责，实况才走长按 */
    private fun motionOf(i: Int): String? {
        motions.getOrNull(i)?.takeIf { it.isNotEmpty() }?.let { return it }
        motionCache[i]?.let { return it.ifEmpty { null } }
        // 兜底：老入口（进程重建后名单丢了 motion）才走目录反推；SAF 路径反推不出来就是没有
        val u = uris.getOrNull(i) ?: return null
        val f = u.path?.let { File(it) }
        var m = if (f != null) {
            runCatching { com.heifviewer.ui.PhotoLibrary.liveSibling(f)?.absolutePath }.getOrNull() ?: ""
        } else ""
        // 兜底也要认「视频直接接在 JPG 后面」的实况（OPPO OLive / 大疆 / Google）：
        // 从文件管理器、分享或旧入口直接打开查看器时，motion 名单可能是空的。
        if (m.isEmpty() && f != null && f.isFile && com.heifviewer.MotionPhoto.isJpegName(f.name)) {
            val len = runCatching { com.heifviewer.MotionPhoto.detect(f) }.getOrDefault(0L)
            if (len > 0) m = com.heifviewer.MotionPhoto.tag(len)
        } else if (m.isEmpty() && f?.isFile != true) {
            val len = runCatching { com.heifviewer.MotionPhoto.detect(this, u) }.getOrDefault(0L)
            if (len > 0) m = com.heifviewer.MotionPhoto.tag(len)
        }
        motionCache[i] = m
        return m.ifEmpty { null }
    }

    override fun canLongPressPlay(): Boolean {
        val m = !isVideoAt(index) && motionOf(index) != null
        return m
    }

    /**
     * 长按照片：实况在这一刻开始动。
     *
     * 动态片段盖在照片**当前所在的矩形**上（就是它本身的几何），静音、播一遍。
     * 松手 / 手指一动就收（见 ViewerRoot 的 onPhotoLongPressEnd），
     * 和 iOS 的"按住看那一秒半"是同一个手感。
     */
    override fun onPhotoLongPress() {
        // 已经靠按钮在放了：手指再按下去不该重起一遍（那会从头跳一下）
        if (liveTapped) return
        livePressed = true
        if (!startLivePlay(pulse = true)) livePressed = false
    }

    /**
     * 实况起播：按住看和点按钮播共用这一条。
     *
     * [pulse] 只有手指真的按着才给（轻触感 + 1.8% 微放大）；点药丸是"命令"，
     * 照片不该跟着顶一下。起播之后由 [liveActive] 判断这一层还该不该存在，
     * 抠视频是异步的，回来时可能已经翻页/已经收回。
     */
    private fun startLivePlay(pulse: Boolean, onEnded: () -> Unit = {}): Boolean {
        val path = motionOf(index) ?: return false
        val surface = deck.currentSurface() ?: return false
        val r = RectF()
        surface.photoRect(r)
        if (r.width() < 8f || r.height() < 8f) return false
        val layer = ensureMotionLayer()
        // 按下第一帧就给回执：轻触感 + 照片轻轻顶一下。
        // 视频真正动起来之前（预载没赶上的时候）这段是唯一的"我收到了"，没有它
        // 屏幕上什么都不发生，用户读到的就是"卡了"。
        if (pulse) {
            liveSurface = surface
            root.performHapticFeedback(android.view.HapticFeedbackConstants.CONTEXT_CLICK)
            if (!surface.isZoomed) pulsePress(surface, on = true)
        }
        // 先摆位、先别亮：新片段的首帧真上屏了才淡入（MotionPlayer 里的首帧闸门）。
        // 这块 Surface 是常驻复用的，上一段的最后一帧还留在上面；如果按下就淡入，
        // 新片段还没 prepare 完的那 200~450ms 里铺的就是上一张照片 —— 就是"闪别的照片"。
        layer.placeAt(r.left, r.top, r.width(), r.height())
        layer.visibility = View.VISIBLE
        // 首帧上屏前这一层保持完全透明（SurfaceView 的 alpha 走 SurfaceControl）
        layer.conceal()
        // 实况播放期间后台整图/预取让路，避免抢解码器和 CPU
        HeifLoader.prefetchPaused = true
        val page = index
        // 首帧到了：按**这一刻**的照片矩形重新摆一次再淡入。
        // 按下瞬间若翻页惯性还没停，矩形是旧的，层会和照片错位、露出旁边那张。
        val revealNow = {
            if (liveActive && index == page) {
                placeLiveLayer(layer)
                layer.reveal(animated = true)
            }
        }

        // 视频直接接在 jpg 后面的那一种（大疆导出、OPPO OLive）：先把那段抠成文件再播。
        // 进页面时已经预抽 + 预载过，这里通常只是一个 start()。
        if (MotionPhoto.isEmbedded(path)) {
            val uri = uris[page]
            val len = MotionPhoto.lengthOf(path)
            fun start(f: java.io.File?) {
                if (!liveActive || index != page) return
                if (f == null) {
                    // 抠不出来：按钮不能一直亮着"正在播"
                    stopLiveTap()
                    return
                }
                layer.play(Uri.fromFile(f), muted = systemMuted(), loop = false,
                    onFirstFrame = revealNow, onEnd = onEnded)
            }
            val ready = MotionPhoto.cachedVideo(this, uri, len)
            if (ready != null) start(ready) else MotionPhoto.ensure(this, uri, len) { f -> start(f) }
            return true
        }

        val mu = if (path.startsWith("content://")) Uri.parse(path) else Uri.fromFile(File(path))
        // 苹果实况那条同名 .mov：先换成"只有视频轨"的版本再播（见 MotionPhoto.remuxVideoOnly）
        layer.play(mu, muted = systemMuted(), loop = false, onFirstFrame = revealNow, onEnd = onEnded)
        return true
    }

    /**
     * 手指落到照片上了（没落在药丸上）。
     *
     * 按钮起播的那一份必须在这一刻收住：视频层是绝对定位在 root 上的，
     * 不跟着照片平移——一滑页就会看到视频钉在原地、照片从它下面滑走。
     */
    override fun onPhotoTouchDown() {
        if (liveTapped) stopLiveTap()
    }

    override fun onPhotoLongPressEnd() {
        // 按钮起播那一份由 stopLiveTap 收，别让抬手逻辑把它顺带停掉
        if (liveTapped) return
        livePressed = false
        liveSurface?.let { if (!it.isZoomed) pulsePress(it, on = false) }
        val layer = motionLayer ?: return
        // 不 stop、不 GONE：Surface 和播放器都留着，回到第一帧挪到屏幕外待命。
        // 下次按下只差一个 start()，不用再走"建 surface + prepareAsync"那几百毫秒。
        // 先淡出再停：视频在淡出的这 170ms 里还在走，收回时不会"啪"地跳回静帧。
        // 停后等 seek(0) 真正完成才标 ready，下一次按下不会和异步 seek 抢。
        HeifLoader.prefetchPaused = false
        layer.park(animated = true) {
            hideLiveLayer(layer)
        }
    }

    /**
     * 按下实况的微放大：照片和视频层用**同一个倍率**、**同一个中心**一起放大。
     *
     * 只放大照片不动视频层是绝对不行的 —— 1.8% 的差就是照片四周露出一圈静图，
     * 正好是最扎眼的那种"错位"。所以每一帧都跟着 [placeLiveLayer] 重摆一次，
     * 两层永远严丝合缝。
     */
    private fun pulsePress(s: PhotoSurface, on: Boolean) {
        pulseAnim?.cancel()
        val to = if (on) 1.018f else 1f
        val a = ValueAnimator.ofFloat(s.pressPulse, to)
        a.duration = if (on) 110L else 150L
        a.interpolator =
            if (on) android.view.animation.DecelerateInterpolator()
            else android.view.animation.AccelerateDecelerateInterpolator()
        a.addUpdateListener {
            s.pressPulse = it.animatedValue as Float
            val layer = motionLayer ?: return@addUpdateListener
            // 抬手之后的淡出（170ms）也要跟着缩回去：视频层比照片大 1.8% 留在那儿，
            // 收起最后那几帧会在照片外露出一圈。页已经翻走就不摆（那是别人的矩形）
            if (layer.alpha > 0f && s.pageIndex == index) placeLiveLayer(layer, s)
        }
        a.start()
        pulseAnim = a
    }

    /** 把实况层摆到照片"此刻"的矩形上（含按下微放大），保证两层严丝合缝 */
    private fun placeLiveLayer(layer: MotionPlayer, s: PhotoSurface? = null) {
        val ps = s ?: deck.currentSurface() ?: return
        val r = RectF()
        ps.photoRect(r)
        val k = ps.pressPulse
        val w = r.width() * k
        val h = r.height() * k
        if (w < 8f || h < 8f) return
        layer.placeAt(r.centerX() - w / 2f, r.centerY() - h / 2f, w, h)
    }

    /**
     * 系统现在是不是静音：静音/振动档、媒体音量为 0、或者整体静音都为真。
     * 实况跟着走，不自己另立一套开关。
     */
    private fun systemMuted(): Boolean {
        val am = getSystemService(android.media.AudioManager::class.java) ?: return false
        if (runCatching { am.isStreamMute(android.media.AudioManager.STREAM_MUSIC) }.getOrDefault(false)) return true
        if (am.ringerMode == android.media.AudioManager.RINGER_MODE_SILENT) return true
        return runCatching { am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) == 0 }
            .getOrDefault(false)
    }

    // ---------------------------------------------------------------- HDR 探针（D 方案验证）

    private var probe: SurfaceView? = null

    /**
     * D 方案第一步：让**面板真的进 HDR 输出**。
     *
     * 现在 `dumpsys display` 里 base 层 hdrSdrRatio = 4.926、override 层却是 1.0 ——
     * 面板有 4.9 倍余量，但当前显示管线跑在 SDR，于是 `syncDisplayHdr` 永远判
     * `sdrTonemap = true`，HDR 档只能把高光压进 8bit（0.82→0.94），亮部细节就是
     * 这么被压平的。只设 `window.colorMode` 不会让它切：窗口 buffer 还是 sRGB 8bit，
     * SurfaceFlinger 没有理由开 HDR。
     *
     * 这里建一块 1×1 的 SurfaceView 当"引信"：提交一帧，再对它的 SurfaceControl 设
     * BT2020/PQ dataspace + 4.926 的 desired headroom。只要 SF 认了这个 layer，
     * display 就会切到 HDR 模式，override 的 hdrSdrRatio 应当从 1.0 跳到 4.926。
     */
    private fun hdrProbe(on: Boolean) {
        if (!on) {
            probe?.let { runCatching { root.removeView(it) } }
            probe = null
            android.util.Log.i("HdrProbe", "off")
            return
        }
        if (probe != null) return
        // HDR 提升一般要求承载内容的那块 layer 不透明：半透明窗口下面还有合成结果，
        // SF 没法定"这块内容是 HDR"。先把它变实，再看 display 肯不肯切。
        setWindowOpaque(true)
        val sv = SurfaceView(this)
        // 先探一下这一版有没有 SurfaceView#setColorMode（14 起给 HDR 内容用的口子），
        // SDK stub 里不一定有，反射试，成不成只记日志。
        runCatching {
            SurfaceView::class.java
                .getMethod("setColorMode", Int::class.javaPrimitiveType)
                .invoke(sv, ActivityInfo.COLOR_MODE_HDR)
            android.util.Log.i("HdrProbe", "sv.setColorMode ok")
        }.onFailure { android.util.Log.i("HdrProbe", "sv.setColorMode absent: ${it.javaClass.simpleName}") }
        sv.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) = pushProbe(sv)
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) = pushProbe(sv)
            override fun surfaceDestroyed(h: SurfaceHolder) {}
        })
        root.addView(sv, FrameLayout.LayoutParams(300, 300))
        probe = sv
    }

    private fun pushProbe(sv: SurfaceView) {
        runCatching {
            // 必须有 buffer 提交，SF 才会把这个 layer 算进合成
            runCatching {
                val c = sv.holder.lockCanvas() ?: return@runCatching
                // 别画纯黑：全黑 layer 会被 SF 当"没内容"优化掉，宁可一块 PQ 中灰
                c.drawColor(0xFF808080.toInt())
                sv.holder.unlockCanvasAndPost(c)
            }
            val sc = sv.surfaceControl ?: return@runCatching
            val tx = SurfaceControl.Transaction()
            // setDataspace / setDesiredHdrHeadroom 都是 @hide（平台内部用它给 HDR layer 打标），
            // 公开 API 里没有，只能反射。失败就只记一条日志，别把探针搞崩。
            val dsMsg = runCatching {
                SurfaceControl.Transaction::class.java
                    .getMethod("setDataSpace", SurfaceControl::class.java, Int::class.javaPrimitiveType)
                    .invoke(tx, sc, 0x00060601) // BT2020 + ST2084(PQ) + FULL
                "ok"
            }.getOrElse { it.javaClass.simpleName + ":" + (it.message ?: "") }
            val hdMsg = runCatching {
                SurfaceControl.Transaction::class.java
                    .getMethod("setDesiredHdrHeadroom", SurfaceControl::class.java, Float::class.javaPrimitiveType)
                    .invoke(tx, sc, 4.926f)
                "ok"
            }.getOrElse { it.javaClass.simpleName + ":" + (it.message ?: "") }
            tx.apply()
            val dm = getSystemService(android.hardware.display.DisplayManager::class.java)
            val ratio = runCatching { dm?.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.hdrSdrRatio }.getOrNull()
            android.util.Log.i("HdrProbe", "dataspace=$dsMsg headroom=$hdMsg ratio=$ratio sc=$sc")
            // 系统这一版到底给了哪些和 HDR/dataspace 有关的口子（反射列一遍，只看名字）
            val txNames = SurfaceControl.Transaction::class.java.declaredMethods
                .map { it.name }
                .filter { it.contains("ataspace", true) || it.contains("Hdr", true) || it.contains("Color", true) }
                .distinct().sorted()
            val scNames = SurfaceControl::class.java.declaredMethods
                .map { it.name }
                .filter { it.contains("ataspace", true) || it.contains("Hdr", true) }
                .distinct().sorted()
            android.util.Log.i("HdrProbe", "tx[$txNames] sc[$scNames]")
        }.onFailure { android.util.Log.i("HdrProbe", "fail: $it") }
    }

    /** 实况那一层（SurfaceView + MediaPlayer）：只建一次，之后一直复用 */
    private fun ensureMotionLayer(): MotionPlayer {
        motionLayer?.let { if (it.parent != null) return it }
        // 实况用 TextureView，并插在 deck 之后、chrome / 缩略条 / 底部按钮之前：
        // 视频只盖住照片本身，各种按钮和底部预览条始终压在视频之上
        val layer = MotionPlayer(this, useTexture = true)
        layer.visibility = View.GONE
        root.addView(layer, 2, FrameLayout.LayoutParams(1, 1))
        motionLayer = layer
        return layer
    }

    /** 翻到别的照片 / 页：把常驻的实况层收起来，别白占一个解码器 */
    private fun releaseLive() {
        if (liveActive) return
        HeifLoader.prefetchPaused = false
        val layer = motionLayer ?: return
        layer.stop()
        layer.park()
        layer.visibility = View.GONE
    }

    // ------------------------------------------------------------------ 实况预载（落定后才做）

    /**
     * 落定之后的延时预载。
     *
     * 之前是 bindPage 里立刻预载 —— 一次翻页就是「抠视频 + 新建 MediaPlayer + setDataSource」，
     * 全压在翻页动画那几帧上，浏览一串实况就是一路卡。现在滑动途中一律不碰解码器，
     * 等页面真的停了（[scheduleLivePreload] 的延时）再建，手指底下永远是干净的。
     *
     * 220ms：短于一次连续翻页的间隔，又长于吸附弹簧的收尾，按下时通常已经准备好。
     */
    private var livePreload: Runnable? = null

    private fun cancelLivePreload() {
        livePreload?.let { main.removeCallbacks(it) }
        livePreload = null
    }

    private fun scheduleLivePreload(delayMs: Long = 90L) {
        cancelLivePreload()
        val r = Runnable {
            livePreload = null
            startLivePreload()
        }
        livePreload = r
        main.postDelayed(r, delayMs)
    }

    /** 真的去准备当前这一页：内嵌视频先抠到缓存，然后"准备好、停在第一帧" */
    private fun startLivePreload() {
        val i = index
        if (liveActive || i !in uris.indices || isVideoAt(i)) return
        val path = motionOf(i) ?: return
        val uri = uris[i]
        // 邻居的内嵌实况也顺手抽到缓存（独立线程池 + 去重），翻过去再按不用等抽视频
        for (j in intArrayOf(i + 1, i - 1)) {
            if (j !in uris.indices || isVideoAt(j)) continue
            val p = motionOf(j) ?: continue
            if (MotionPhoto.isEmbedded(p)) {
                MotionPhoto.ensure(this, uris[j], MotionPhoto.lengthOf(p)) {}
            }
        }
        if (MotionPhoto.isEmbedded(path)) {
            val len = MotionPhoto.lengthOf(path)
            val ready = MotionPhoto.cachedVideo(this, uri, len)
            if (ready != null) {
                preloadLiveAt(Uri.fromFile(ready), i)
                return
            }
            MotionPhoto.ensure(this, uri, len) { f ->
                if (f != null) preloadLiveAt(Uri.fromFile(f), i)
            }
        } else {
            preloadLiveAt(if (path.startsWith("content://")) Uri.parse(path) else Uri.fromFile(File(path)), i)
        }
    }

    /** 按照片此刻的矩形预载；页已经翻走/已经开始播就作废 */
    private fun preloadLiveAt(u: Uri, page: Int, tries: Int = 0) {
        if (liveActive || index != page) return
        val surface = deck.currentSurface() ?: return
        if (surface.pageIndex != page) return
        val r = RectF()
        surface.photoRect(r)
        if (r.width() < 8f || r.height() < 8f) {
            // 还没量出来（图还没挂上）：隔一帧再试。最多 12 次 ≈ 400ms，
            // 之后大概率是这张图解码失败，别留一个 30Hz 的空转在那儿
            if (tries < 12) {
                main.postDelayed({ preloadLiveAt(u, page, tries + 1) }, 32L)
            }
            return
        }
        preloadLive(u, r)
    }

    /**
     * 预载当前这一页的动图：后台把片头解析好，但视频层始终保持隐藏、不挂 surface。
     *
     * 这样按下时省掉打开片源/解析片头的耗时；同时窗口里没有可见的视频层，
     * 系统不会把查看器判成视频场景而锁 60Hz（realme/ColorOS 实测）。首帧等按下亮层后再渲染。
     */
    private fun preloadLive(u: Uri, r: RectF) {
        val layer = ensureMotionLayer()
        // 保持隐藏，只让 MediaPlayer 在后台 prepareAsync（不挂 surface）：
        // 这样按下时已经解析完片头，起播快；但窗口里没有可见的视频层，系统不会锁 60Hz。
        layer.visibility = View.GONE
        layer.preload(u, muted = systemMuted())
        layer.park()
    }

    override fun bindPage(i: Int, surface: PhotoSurface, primary: Boolean) {
        if (i !in uris.indices) return
        surface.pageIndex = i
        // 滤镜预览只属于当前这张：别的页（或重新装订）先摘掉，免得旧的套色图挂在新照片上
        if (i != filterAppliedPhoto && surface.filterActive()) surface.setFilterBitmap(null, 0)
        val uri = uris[i]
        // 实况：只在"这一页是当前页"时排队预载（滑动途中不建解码器）。
        // 邻居页什么都不做 —— 以前连邻居也去抠视频，几 MB 的拷贝和当前页的解码抢 IO。
        val motion = motionOf(i)
        if (motion == null || isVideoAt(i)) {
            if (primary) {
                cancelLivePreload()
                releaseLive()
            }
        } else if (primary) {
            scheduleLivePreload()
        }
        if (isVideoAt(i)) {
            bindVideoPage(i, surface, primary)
            return
        }

        // 整图已经在缓存里（翻回来、或者刚才预取过）：直接用。
        // 不要先塞一张预览再换 —— 那会白白闪一下低清。
        val full = HeifLoader.cachedFull(uri)
        if (full != null) {
            fullInFlight.remove(i)
            surface.setPhoto(full.bitmap, full.info)
            if (primary) {
                spinner.visibility = View.GONE
                syncSheet()
                // 当前页在显示一种模式时，顺手备好另一种模式：切 HDR/SDR 直接换图
                if (!HeifLoader.hasCompanion(uri, fullMaxDim(i), !full.hdr)) {
                    HeifLoader.prepareCompanion(this, uri, fullMaxDim(i), !full.hdr)
                }
            }
            return
        }

        if (surface.displayBitmap() == null) {
            // 先给"已经解过的内嵌预览"（连扫时这一步几乎瞬时，不会停在网格小图上），
            // 实在没有再退到网格缩略图。
            val pv = HeifLoader.cachedPreview(uri)
            if (pv != null) surface.setPhoto(pv.bitmap, pv.info) else {
                val thumb = ThumbTier.cached(uri)
                if (thumb != null) surface.setPhoto(thumb, null) else surface.clearPhoto()
            }
        }

        val want = fullMaxDim(i)
        if (primary && fullInFlight.add(i)) {
            val hdrReq = useHdr
            HeifLoader.load(this, uri, want, hdrReq) { d, err ->
                // 解码途中用户切了 HDR/SDR：这份旧模式结果不能盖到新画面上
                if (hdrReq != useHdr) return@load
                if (d != null) {
                    fullInFlight.remove(i)
                    surface.setPhoto(d.bitmap, d.info)
                    if (primary) {
                        spinner.visibility = View.GONE
                        syncSheet()
                        // 全尺寸落地就先把"中心那一屏的 1:1"解出来备着：
                        // 用户下一步八成是放大，等他放大再解就是那段"等一下就变锐"。
                        surface.prefetchDetailOnce()
                        // 同一份图块平面再备好另一模式，HDR/SDR 切换时直接换图
                        HeifLoader.prepareCompanion(this, uri, want, !hdrReq)
                    }
                } else {
                    fullInFlight.remove(i)
                    if (err != HeifLoader.SUPERSEDED && surface.displayBitmap() == null) {
                        status.text = "无法显示此照片"
                        status.visibility = View.VISIBLE
                    }
                }
            }
        }

        // 邻居也要有预览：翻过去的一瞬间不能是空的。
        // 已经缓存过就不必再解。
        if (HeifLoader.cachedPreview(uri) == null) {
            val hdrReq = useHdr
            HeifLoader.preview(this, uri, hdrReq, peak, want * 2 / 3) { d ->
                // 换档途中先别垫 1400 的预览：整图马上就到，垫了就是"淡一次预览、再淡一次整图"
                if (d != null && hdrReq == useHdr && surface.pageIndex == i &&
                    HeifLoader.cachedFull(uri) == null && !hdrSwitching(surface)
                ) {
                    surface.setPhoto(d.bitmap, d.info)
                    if (primary) {
                        spinner.visibility = View.GONE
                        syncSheet()
                    }
                }
            }
        }
    }

    /**
     * 全尺寸只给当前页解：解码单线程排队，邻居也排会把当前页拖死。
     * 页面切到台前时补一次（它在当邻居时只解过预览）。
     */
    private fun upgrade(i: Int, surface: PhotoSurface) {
        if (i !in uris.indices) return
        if (isVideoAt(i)) return
        val uri = uris[i]
        HeifLoader.cachedFull(uri)?.let {
            surface.setPhoto(it.bitmap, it.info)
            if (i == index) {
                surface.prefetchDetailOnce()
                if (!HeifLoader.hasCompanion(uri, fullMaxDim(i), !it.hdr)) {
                    HeifLoader.prepareCompanion(this, uri, fullMaxDim(i), !it.hdr)
                }
            }
            return
        }
        if (!fullInFlight.add(i)) return
        val want = fullMaxDim(i)
        val hdrReq = useHdr
        HeifLoader.load(this, uri, want, hdrReq) { d, err ->
            if (hdrReq != useHdr) return@load
            if (d != null) {
                fullInFlight.remove(i)
                if (surface.pageIndex == i) {
                    surface.setPhoto(d.bitmap, d.info)
                    if (i == index) {
                        surface.prefetchDetailOnce()
                        HeifLoader.prepareCompanion(this, uri, want, !hdrReq)
                    }
                    spinner.visibility = View.GONE
                    syncSheet()
                }
            } else {
                fullInFlight.remove(i)
                if (err == HeifLoader.SUPERSEDED) {
                    // 被翻页顶掉了。停稳后立刻补一次：不要延后 —— 延后正是"停下还在糊"的来源。
                    if (index == i) {
                        deck.currentSurface()?.let { s2 ->
                            if (s2.pageIndex == i) upgrade(i, s2)
                        }
                    }
                } else if (surface.displayBitmap() == null) {
                    status.text = "无法显示此照片"
                    status.visibility = View.VISIBLE
                }
            }
        }
    }

    /**
     * 整图按"屏幕上这张图实际要画多大"解就够，1:1 的细节由局部补丁单独补。
     *
     * 上限从 2160 提到屏幕长边：竖构图（9:16 之类）适屏高度就是 2520，
     * 卡在 2160 等于一进查看器就先放大 1.17 倍，适屏状态下就比 iOS 软一档。
     */
    private fun fullMaxDim(i: Int): Int {
        val dm = resources.displayMetrics
        val sw = dm.widthPixels.toFloat()
        val sh = dm.heightPixels.toFloat()
        val a = aspects.getOrNull(i)?.takeIf { it > 0f } ?: 1.5f
        val fitW = if (a >= sw / sh) sw else sh * a
        val fitH = fitW / a
        // 底图不再只解"刚好铺满"的那一档：双击 / 捏合最初 200~400ms 露的就是这张底图，
        // 按 fit×1.5 解（再夹到屏幕长边 2520），这段过渡从"糊一下"变成"基本清楚"。
        // 16:9 的 8K 图：1680 → 2520；竖图 2240 → 夹到 2520。内存 2520×1418×4B ≈ 14MB，大堆完全吃得下。
        val want = (max(fitW, fitH) * 1.5f).toInt()
        return want.coerceIn(1024, max(dm.widthPixels, dm.heightPixels))
    }

    private fun fullMaxDim(): Int {
        val dm = resources.displayMetrics
        return max(dm.widthPixels, dm.heightPixels).coerceIn(1600, 2520)
    }

    override fun onPageSettled(i: Int) {
        val dir = when {
            prevIndex < 0 -> 0
            i > prevIndex -> 1
            i < prevIndex -> -1
            else -> 0
        }
        prevIndex = i
        index = i
        if (videoActive) {
            // 横向翻页提交（commitNow）时页号已经先切到新页、吸附动画还在走：
            // 让视频接着播、跟着旧页一起滑走，等吸附归零（onShiftChanged）再停；
            // 硬切（缩略条/删除等 shift=0）或已经停在同一页就直接收掉。
            val settlingAway = videoPage != i && abs(deck.shift) >= 0.5f &&
                    deck.surfaceAt(videoPage) != null
            if (!settlingAway) stopVideoPlayback(restoreUi = true)
        }
        dragPrefetchFor = -1
        root.resetTransientState()
        sheet.resetScroll()
        syncSheet()
        deck.currentSurface()?.let {
            upgrade(i, it)
            // 停稳就开始预取"中心那一屏的 1:1"：用户接下来八成要放大，
            // 等他要的时候这块已经在内存里了。
            it.prefetchDetailOnce()
        }
        prefetchSide(i, dir)
        // 左右两张的元数据也一起抓：卡片是提前绑好的，
        // 等翻过去才取就会"先空白、再补内容"，看起来就是载入慢、内容跳进来
        loadMeta(i)
        deck.releasePatchesExcept(i)
        if (i + 1 in uris.indices) loadMeta(i + 1)
        if (i - 1 in uris.indices) loadMeta(i - 1)
        // 相邻视频：海报帧和元数据提前备好，翻过去点播放立刻起播
        for (j in intArrayOf(i + 1, i - 1)) {
            if (j in uris.indices && isVideoAt(j)) {
                requestVideoPoster(j)
                VideoMeta.ensure(this, uris[j]) { updatePlayHint(); invalidateAllSurfaces(); syncSheet() }
                VideoMeta.ensureHdr(this, uris[j]) { updateChip(); syncSheet() }
            }
        }
        scheduleProgressCheck()
        strip.pos = i.toFloat()
        strip.trim(i)
        if (i != filterAppliedPhoto) {
            filterApplied = 0
            filterAppliedPhoto = -1
        }
        updateHeart()
        updateStripVisibility()
        updatePlayHint()
        // 翻页了就把实况那块动态层收掉，别让它停在新照片上。
        // 按钮起播的那一份走 stopLiveTap（同样的收法，只是不认 livePressed）
        if (liveTapped) stopLiveTap() else onPhotoLongPressEnd()
        // 停在哪儿就在哪儿准备实况：这一页是实况才预载，否则把常驻层收掉。
        // 只认"落定"这一个时机 —— 滑动途中一帧解码器都不建。
        if (motionOf(i) != null && !isVideoAt(i)) scheduleLivePreload() else {
            cancelLivePreload()
            releaseLive()
        }
        // 翻到视频页（或缩略条点到视频）：停稳后自动起播，不用再点一下。
        // 翻页提交那一刻 deck.shift 还在吸附途中，立刻起播会被 onShiftChanged 当"横向滑走"停掉，
        // 所以 shift 不为 0 时先挂起，等吸附归零的那一帧再起播。
        if (isVideoAt(i)) {
            if (abs(deck.shift) < 0.5f) {
                pendingAutoPlayVideo = -1
                root.post { maybeAutoPlayVideo(i) }
            } else {
                pendingAutoPlayVideo = i
            }
        } else {
            pendingAutoPlayVideo = -1
        }
    }

    /** 当前停稳在视频页就自动起播；已经在播 / 不在前台 / 页面已变都直接忽略 */
    private fun maybeAutoPlayVideo(i: Int) {
        if (!resumedOnce || videoActive || isFinishing || isDestroyed) return
        if (i !in uris.indices || i != index || !isVideoAt(i)) return
        if (::root.isInitialized && root.height <= 0) return
        startVideo(i)
    }

    /**
     * 停稳之后立刻把"下一次要翻到的那张"解出来。
     * 这是快速连扫不糊的关键：手指再扫一下时整图已经在缓存里，落位就是清晰的。
     */
    private fun prefetchSide(i: Int, dir: Int) {
        val d = if (dir == 0) 1 else dir
        prefetchOne(i + d)
        if (dir == 0) prefetchOne(i - 1)
        // 再远一张只解预览：连扫两下时，中间那一格也不至于先摊一张网格小图
        val far = i + d * 2
        if (far in uris.indices && HeifLoader.cachedPreview(uris[far]) == null) {
            HeifLoader.prefetchPreview(this, uris[far], useHdr, peak) {}
        }
    }

    private fun prefetchOne(t: Int) {
        if (isVideoAt(t)) return
        if (t !in uris.indices) return
        if (fullInFlight.contains(t)) return
        val uri = uris[t]
        if (HeifLoader.cachedFull(uri) != null) return
        HeifLoader.prefetchFull(this, uri, fullMaxDim(t), useHdr) { d ->
            // 回来时用户可能已经翻到这一页了：直接补上，省掉一次重新排队
            if (d != null && index == t) {
                val s = deck.surfaceAt(t)
                if (s != null && s.pageIndex == t) {
                    s.setPhoto(d.bitmap, d.info)
                    spinner.visibility = View.GONE
                    syncSheet()
                }
            }
        }
    }

    override fun onShiftChanged(shiftPx: Float) {
        // 翻页吸附归零 = 划走了：如果还吊着上一页的视频，现在才停播回海报；
        // 拖动/吸附过程中视频继续播放并跟着页面一起滑走，不提前掐画面/声音。
        if (abs(shiftPx) < 0.5f) {
            scheduleGlassRefresh()
            if (videoActive && videoPage != index) {
                stopVideoPlayback(restoreUi = true)
            }
            // 翻页吸附归零：此前挂起的视频页现在真正停稳，可以自动起播了
            if (pendingAutoPlayVideo >= 0) {
                val want = pendingAutoPlayVideo
                pendingAutoPlayVideo = -1
                if (want == index) root.post { maybeAutoPlayVideo(want) }
            }
        }
        if (abs(shiftPx) >= 0.5f) main.removeCallbacks(glassRefreshRunnable)
        val st = deck.stride
        if (st > 0f) {
            strip.stopPosAnim()
            strip.pos = deck.index + (-shiftPx / st)
        }
        updateStripVisibility()
        sheet.setShift(shiftPx)
        // 手指滑出一点点就说明要去哪一页：这时候就开始解，
        // 比"停稳之后再解"早 200~300ms —— 快速连扫来得及加载靠的就是这一段提前量。
        if (abs(shiftPx) < 8f) {
            dragPrefetchFor = -1
            return
        }
        val dir = if (shiftPx < 0f) 1 else -1
        val t = index + dir
        if (t in uris.indices && t != dragPrefetchFor) {
            dragPrefetchFor = t
            prefetchOne(t)
            // 卡片内容也跟着提前备好：手指还没松，对面那张的标题和参数就已经在了
            loadMeta(t)
        }
    }

    override fun detailMaxEdge(): Int = detailCap()

    override fun requestDetail(surface: PhotoSurface, src: Rect, wantW: Int, wantH: Int, scale: Float) {
        val i = surface.pageIndex
        // 视频页没有"高清补丁"这回事：海报帧是抽出来的，补丁只会白烧一次解码
        if (isVideoAt(i)) { surface.onDetailFailed(); return }
        val uri = uris.getOrNull(i) ?: return surface.onDetailFailed()
        // 补丁长边上限统一按屏幕算：以前 JPEG 走死数 3200、HEIF 按屏算 2176–3674，
        // 同一块屏上两种格式的"1:1 到底多细"口径都不一样。
        val cap = detailCap()
        val longest = max(wantW, wantH)
        val k = if (longest > cap) cap.toFloat() / longest else 1f
        val dw = (wantW * k).roundToInt().coerceAtLeast(1)
        val dh = (wantH * k).roundToInt().coerceAtLeast(1)
        // 最新优先：同一页只有最后发出的那块能落屏。慢的那次回来时如果已经被
        // 更新的请求顶掉，直接丢掉 —— 否则会把"旧位置 / 旧倍率"的补丁画上去，
        // 表现为画面忽然跳一下再变回去。
        val gen = (detailGen[i] ?: 0) + 1
        detailGen[i] = gen

        // 滤镜态：补丁也必须套当前同一款 LUT，否则放大后清晰的那块会是没有滤镜的原色。
        // 原图区域 → 后台套 LUT → 交回 PhotoSurface 叠在 1600 预览上（只补细节，不降清晰度）。
        val fSel = if (surface.filterActive()) surface.filterPreset else 0
        val preset = if (fSel > 0) FujiLuts.presets.getOrNull(fSel - 1) else null
        if (preset != null) {
            val fHlg = runCatching { HeifLoader.isHdrTransfer(this, uri) }.getOrDefault(false)
            val fGain = !fHlg && runCatching { HeifLoader.isGainMapHdr(this, uri) }.getOrDefault(false)
            // 增益图 HDR（Ultra HDR JPEG / Apple HEIC）：区域解码直接产出 SDR 锚定场景值（norm=0、不再 knee）。
            val fHdr = fHlg || fGain
            val fPeak = when {
                fHlg -> HeifLoader.filterLinearPeak(this, uri)
                fGain -> HeifLoader.FILTER_GAIN_PEAK
                else -> -1f
            }
            val fGamut = when {
                fHlg -> FujiLuts.GAMUT_F
                fGain -> HeifLoader.gainMapGamut(this, uri)
                else -> FujiLuts.GAMUT_709
            }
            android.util.Log.i("FilterPatch", "req ${src.width()}x${src.height()} -> ${dw}x${dh} preset=${preset.id} hdr=$fHdr gamut=$fGamut")
            HeifLoader.region(
                this, uri, src.left, src.top, src.width(), src.height(), dw, dh, fHdr,
                onStart = {}, onTile = {},
                onDone = { bmp ->
                    val sameRequest = detailGen[i] == gen && surface.pageIndex == i &&
                        !isFinishing && !isDestroyed
                    if (bmp == null) {
                        if (sameRequest) surface.onDetailFailed()
                        return@region
                    }
                    if (!sameRequest || !surface.filterActive() || surface.filterPreset != fSel) {
                        if (!bmp.isRecycled) bmp.recycle()
                        if (sameRequest && surface.pageIndex == i) surface.onDetailFailed()
                        return@region
                    }
                    filterPatchPool.execute {
                        val filtered = try {
                            val lut = FujiLuts.load(this@ViewerActivity, preset)
                            // 增益图锚定失败时底层会退回 SDR 底图补丁（ARGB_8888），
                            // 这里按位图实际格式走对应曲线，避免补丁缺一块或口径不一致
                            val out = if (fHdr && bmp.config == Bitmap.Config.RGBA_F16) {
                                FujiLuts.applyLinearF16Full(bmp, lut, gamut = fGamut)
                            } else {
                                FujiLuts.applySdrFull(bmp, lut)
                            }
                            out
                        } catch (_: Throwable) {
                            null
                        } finally {
                            if (!bmp.isRecycled) bmp.recycle()
                        }
                        main.post {
                            val alive = detailGen[i] == gen && surface.pageIndex == i &&
                                !isFinishing && !isDestroyed &&
                                surface.filterActive() && surface.filterPreset == fSel
                            if (filtered == null || filtered.isRecycled) {
                                if (alive) surface.onDetailFailed()
                                return@post
                            }
                            if (!alive) {
                                filtered.recycle()
                                if (detailGen[i] == gen && surface.pageIndex == i && !isFinishing && !isDestroyed) {
                                    surface.onDetailFailed()
                                }
                                return@post
                            }
                            android.util.Log.i("FilterPatch", "apply ${filtered.width}x${filtered.height} preset=${preset.id} k=$k")
                            surface.applyDetail(filtered, src, scale, k)
                        }
                    }
                },
                peakOverride = fPeak, fgamut = fHlg,
                filterGainAnchor = fGain, filterGainP3 = fGain && fGamut == FujiLuts.GAMUT_P3
            )
            return
        }

        HeifLoader.region(
            this, uri, src.left, src.top, src.width(), src.height(), dw, dh, useHdr,
            onStart = {}, onTile = {},
            onDone = { bmp ->
                val stale = detailGen[i] != gen
                if (bmp == null) {
                    if (!stale) surface.onDetailFailed()
                } else if (stale || surface.pageIndex != i) {
                    bmp.recycle()
                } else {
                    // k 是这块补丁的真实采样密度（被 cap 夹过之后）。必须如实回传，
                    // 否则 0.69 采样的补丁会被当成 1:1，后续细化全被挡掉。
                    surface.applyDetail(bmp, src, scale, k)
                }
            }
        )
    }

    /**
     * HEIF / HIF 补丁的长边上限：必须覆盖"屏幕长边 × 1.24 余量"。
     *
     * 之前是 2176 / HDR 2048，那是按 1680 宽的手机横屏定的；竖屏视口的**长边是 2520**，
     * 1:1 时那块补丁的长边要 2520×1.24 ≈ 3125，被 2176 一夹就变成 0.70 采样，
     * 再双线性放大 1.44 倍落屏 —— 高频直接掉一半，看起来就是"放大了但不清楚"。
     *
     * 内存：这块按 F16 算是 长×宽×8B ≈ 52MB，加上 copy 成 HARDWARE 的那一份峰值约 104MB；
     * 大堆 512MB 的机器可以接受。再大的屏（4K 平板）按面积 9MP 截断，宁可欠一点采样也不赌 OOM。
     */
    private fun detailCap(): Int = heifDetailCap()

    private fun heifDetailCap(): Int {
        val dm = resources.displayMetrics
        val longEdge = max(dm.widthPixels, dm.heightPixels)
        val need = ceil(longEdge * 1.24f).toInt()
        return need.coerceIn(2176, HEIF_DETAIL_MAX)
    }

    private fun scheduleProgressCheck() {
        main.removeCallbacks(progressCheck)
        spinner.visibility = View.GONE
        main.postDelayed(progressCheck, 350L)
    }

    // ------------------------------------------------------------------ HDR

    private fun toggleHdr() {
        if (!hdrSupported) return
        val curUri = uris.getOrNull(index)
        val want = if (curUri != null && index in uris.indices && !isVideoAt(index)) fullMaxDim(index) else 0
        useHdr = !useHdr
        if (chromeVisible) rescheduleChromeHide(4000L)
        // 窗口色彩模式不再跟着翻（见 applyColorMode）：现在只换像素，不换显示管线
        updateChip()
        // 成对缓存命中的话：直接把另一模式位图换上来，零等待、同源同细节。
        val comp = if (curUri != null && want > 0) HeifLoader.takeCompanion(curUri, want, useHdr) else null
        // 只清"真的有增益图"的那些：普通 SDR 照片两种模式解出来的像素完全一样，
        // 切一次药丸就把三页全丢掉重解，用户等的那一下纯属白等。
        HeifLoader.clearImageCaches(gainMapOnly = true)
        if (curUri != null && comp != null) HeifLoader.putFull(curUri, comp)
        // 旧模式在途的补丁请求一律作废，并把当前页的旧补丁（HDR 带 Gainmap / SDR 纯底图）
        // 立刻撤掉，避免放大态切档后旧补丁还叠在新底图上，出现一块亮矩形。
        for (k in detailGen.keys.toList()) detailGen[k] = (detailGen[k] ?: 0) + 1
        deck.currentSurface()?.resetDetailState()
        fullInFlight.clear()
        prevIndex = index
        // 这一轮换图走"逐渐亮起"：同一张照片换一套像素，340ms 缓出淡入
        hdrSwitchAt = android.os.SystemClock.uptimeMillis()
        deck.currentSurface()?.hdrRamp = true
        deck.rebindAll()
        syncSheet()
        applyMode(false)
    }

    /** HDR/SDR 换档进行中：这段时间里不要先垫一张预览（那会变成连做两次淡入） */
    private fun hdrSwitching(surface: PhotoSurface): Boolean =
        surface.hdrRamp && android.os.SystemClock.uptimeMillis() - hdrSwitchAt < 1500L

    // ------------------------------------------------------------------ Chrome

    private fun toggleChrome() {
        if (chromeVisible) hideChrome() else showChrome()
    }

    private fun setSystemBarsVisible(visible: Boolean) {
        runCatching {
            if (Build.VERSION.SDK_INT >= 30) {
                val c = window.insetsController ?: return@runCatching
                val bars = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                // 深色底 → 浅色图标；浅色底 → 深色图标，否则状态栏时间看不见
                // 沉浸态（控件收起）底下就是纯黑，浅色主题下也必须是浅色图标
                val darkBg = Theme.isDark || !chromeVisible
                c.setSystemBarsAppearance(if (darkBg) 0 else bars, bars)
                if (visible) c.show(WindowInsets.Type.systemBars())
                else c.hide(WindowInsets.Type.systemBars())
                c.systemBarsBehavior =
                    android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            } else {
                // 注意：LAYOUT_* 三个标志在"显示系统栏"时也必须保留。
                // 只把 FULLSCREEN / HIDE_NAVIGATION 去掉，内容区才不会因为
                // 系统栏出现而被重新挤压——否则就是这个 bug：单击一下图缩一下。
                @Suppress("DEPRECATION")
                val layout = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                // 26–29 没有 insetsController 那条路：浅色主题必须显式声明"要深色图标"
                @Suppress("DEPRECATION")
                val light = if (Theme.isDark || !chromeVisible) 0 else
                    (View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR)
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = if (visible) (layout or light) else
                    (layout or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                        View.SYSTEM_UI_FLAG_FULLSCREEN or
                        View.SYSTEM_UI_FLAG_HIDE_NAVIGATION)
            }
        }
    }

    /**
     * 显示浮层。[autoHideMs] 之后自动收起（iOS 相册点一下也是过几秒自己消失）。
     * 只动 alpha，不碰 visibility —— visibility 会 requestLayout，图片就会跟着跳一格。
     */
    /** 重新给自动隐藏计时（浮层没显示就什么也不用做） */
    private fun rescheduleChromeHide(ms: Long = 3200L) {
        if (!chromeVisible) return
        chromeTimer?.let { main.removeCallbacks(it) }
        val r = Runnable { hideChrome() }
        chromeTimer = r
        main.postDelayed(r, ms)
    }

    private fun showChrome(autoHideMs: Long = 3200L) {
        chromeVisible = true
        setSystemBarsVisible(true)
        chrome.setShown(true)
        chromeTimer?.let { main.removeCallbacks(it) }
        val r = Runnable { hideChrome() }
        chromeTimer = r
        main.postDelayed(r, autoHideMs)
    }

    private fun hideChrome(now: Boolean = false) {
        chromeVisible = false
        setSystemBarsVisible(false)
        if (now) chrome.hideNow() else chrome.setShown(false)
        chromeTimer?.let { main.removeCallbacks(it) }
        chromeTimer = null
    }

    // ------------------------------------------------------------------ 信息卡

    private fun loadMeta(i: Int) {
        val uri = uris.getOrNull(i) ?: return
        val key = uri.toString()
        if (meta.containsKey(key)) return
        val attempt = metaAttempts[key] ?: 0
        if (attempt >= 2) return
        metaAttempts[key] = attempt + 1
        HeifLoader.metadata(this, uri) { lines ->
            if (lines == null) return@metadata
            meta[key] = lines
            if (lines.none { it.startsWith("K|分辨率|") } && attempt < 1 && i == index) {
                main.postDelayed({ loadMeta(i) }, 600L)
            }
            syncSheet()
        }
    }

    /**
     * 查看器里玻璃壳背后是否只是纯色留白：当前照片适屏矩形和这颗玻璃在窗口里的矩形不相交，
     * 就说明背后只有 [scrimColor]，不需要把整棵照片层再画进软件 Canvas 做模糊。
     * 竖图铺满屏高会压到上下按钮区时返回 null，走真实抓拍。
     */
    private fun viewerGlassFlatColor(v: View): Int? {
        if (!::deck.isInitialized || !::scrim.isInitialized) return null
        if (kotlin.math.abs(deck.shift) > 0.01f) return scrimColor
        val s = deck.currentSurface() ?: return null
        val pr = glassPhotoRect
        s.photoRect(pr)
        if (pr.isEmpty) return null
        val a = IntArray(2)
        val b = IntArray(2)
        v.getLocationInWindow(a)
        deck.getLocationInWindow(b)
        val l = (a[0] - b[0]).toFloat()
        val t = (a[1] - b[1]).toFloat()
        val r = l + v.width
        val bo = t + v.height
        val overlap = pr.right > l && pr.left < r && pr.bottom > t && pr.top < bo
        return if (overlap) null else scrimColor
    }

    private var glassStamp = 0L
    private val viewerGlasses = ArrayList<com.heifviewer.ui.GlassShell>(6)
    private val glassRefreshRunnable = Runnable {
        // 翻页时照片只改 translation，PhotoDeck 的 display list 不会重录，
        // settledStamp 不一定会变；这里主动推进签名，保证停稳后玻璃补抓一次最终背板。
        glassStamp++
        for (g in viewerGlasses) if (g.isAttachedToWindow) g.invalidate()
    }

    /**
     * 玻璃背板只在"翻页停稳后静置 450ms"才补抓：连翻/拖动/回弹全程一次都不抓；
     * 停稳后的空闲帧再补，翻页动画与触控帧上不会挤进软件抓背板。
     */
    private fun scheduleGlassRefresh() {
        main.removeCallbacks(glassRefreshRunnable)
        main.postDelayed(glassRefreshRunnable, 450L)
    }

    private fun bindViewerGlass(g: com.heifviewer.ui.GlassShell) {
        if (!viewerGlasses.contains(g)) viewerGlasses.add(g)
        g.bindBackdrop(deck) { glassStamp }
        g.flatBackdropColor = { v -> viewerGlassFlatColor(v) }
    }

    private val glassPhotoRect = android.graphics.RectF()

    private var sheetCardsDirty = false

    /** 抽屉要拉起来/点开之前，把挂起的卡片重建立刻补上，不能让用户看见旧内容 */
    private fun flushSheetSync() {
        if (!sheetCardsDirty) return
        sheetCardsDirty = false
        syncSheet(force = true)
    }

    private fun syncSheet(force: Boolean = false) {
        if (!::deck.isInitialized) return
        // 药丸跟"这一页是什么"走：翻页、底图换代（info 里才带 bitDepth/transfer）都在这里对齐
        updateChip()
        updateLiveChip()
        // 抽屉关着时三张卡在屏幕外：不重建也不排版，只记脏；真正拉开前 flushSheetSync 再建。
        // 以前这里还挂 280ms 定时重建，翻完页空闲时仍会整套卡片重建（几十个 TextView + 矢量图标），
        // 实测每次落页后砸出一帧 4~10ms 的主线程 Record。
        if (!force && sheet.isClosed) {
            sheetCardsDirty = true
            return
        }
        sheetCardsDirty = false
        var refilled = false
        for (slot in -1..1) {
            val pos = index + slot
            val card = sheet.card(slot)
            if (pos !in uris.indices) {
                card.sig = ""
                card.boundIndex = -1
                card.setLoading(false)
                card.title.text = ""
                card.subtitle.text = ""
                card.openDir.isEnabled = false
                card.openDir.setOnClickListener(null)
                card.content.removeAllViews()
                continue
            }
            val uri = uris[pos]
            val lines = meta[uri.toString()]
            val dec = HeifLoader.cachedFull(uri)
            val vsig = if (isVideoAt(pos)) {
                val sz = VideoMeta.size(uri)
                "${VideoMeta.duration(uri)}|${sz?.getOrNull(0)}x${sz?.getOrNull(1)}|${VideoMeta.frameRate(uri)}|${VideoMeta.isHdr(uri)}"
            } else ""
            val sig = "$pos|${lines != null}|${dec?.bitmap?.width}x${dec?.bitmap?.height}|${dec?.hdr}|$vsig"
            if (card.sig == sig) continue
            card.sig = sig
            card.boundIndex = pos
            fillCard(card, pos, uri, lines, dec)
            refilled = true
        }
        // 正文换过：让卡片自己把内部重排一遍，别指望上层的 layout 请求一定传得到
        if (refilled) sheet.refreshCards()
    }

    private fun fillCard(
        card: DetailSheet.Card,
        pos: Int,
        uri: Uri,
        lines: Array<String>?,
        dec: Decoded?
    ) {
        val fileName = names.getOrNull(pos)?.takeIf { it.isNotBlank() }
            ?: Uri.decode(uri.lastPathSegment ?: "").substringAfterLast('/')
        // 元数据是异步回来的，之后还会重建一次内容。用户正在看的时候
        // 重建不能把正文弹回顶部，否则就是"翻着看，字突然跳走"
        val keepScroll = if (card === sheet.current) card.scroll.scrollY else 0
        // 卡片上的爱心：点它收藏这一张。pos 是这张卡此刻绑的照片（-1 = 左边那张还没绑）
        card.fav.setOnClickListener { toggleFavAt(pos) }
        card.setFav(Favorites.isFav(uri.toString()))
        // 顶部大标题 = 文件名；小字 = 文件地址（右侧小图标可一键在系统文件管理器中打开所在位置）
        card.title.text = fileName.ifEmpty { "照片" }
        card.subtitle.text = uri.path ?: uri.toString()
        card.openDir.isEnabled = true
        card.openDir.alpha = 1f
        card.openDir.setColorFilter(Theme.palette.icon, android.graphics.PorterDuff.Mode.SRC_IN)
        card.openDir.setOnClickListener { revealInFiles(uri) }

        card.content.removeAllViews()
        for (sec in MetaFormat.parse(lines)) addSection(card, sec.title, sec.rows)
        if (isVideoAt(pos)) {
            val d = VideoMeta.duration(uri)
            val sz = VideoMeta.size(uri)
            val fps = VideoMeta.frameRate(uri)
            val rows = ArrayList<Pair<String, String>>()
            if (d > 0L) {
                val s = d / 1000L
                val h = s / 3600L
                val m = (s % 3600L) / 60L
                val sec = s % 60L
                rows.add("时长" to if (h > 0L) "%d:%02d:%02d".format(h, m, sec) else "%02d:%02d".format(m, sec))
            }
            if (sz != null && sz[0] > 0 && sz[1] > 0) {
                rows.add("分辨率" to "${sz[0]} × ${sz[1]}（%.1f MP）".format(sz[0].toDouble() * sz[1] / 1e6))
            }
            if (fps > 0f) rows.add("帧率" to "%.2f fps".format(fps).replace(Regex("\\.?0+ fps"), " fps"))
            if (VideoMeta.isHdr(uri)) rows.add("动态范围" to "HDR（HLG / PQ）") else if (d > 0L) rows.add("动态范围" to "SDR")
            addSection(card, "视频", rows)
        }
        if (dec != null) {
            val p = HeifLoader.hdrPeak(this)
            addSection(card, "显示", listOf(
                "输出" to if (dec.hdr)
                    "HDR · 峰值 ${"%.2f".format(p)}× SDR 白（≈${HeifLoader.peakNits(p)} nit）"
                else "SDR · 参考白 203 nit",
                "像素" to "${dec.bitmap.width} × ${dec.bitmap.height}" +
                        if (dec.downscaled) "（已按屏幕缩放）" else "（原始尺寸）",
                "解码耗时" to "${dec.millis} ms" + if (dec.preview) "（内嵌预览）" else ""
            ))
        }
        // 文件层：这张是什么时候落到设备上的。相册里"添加时间"排序用的就是同一个数，
        // 摆在这里是为了能当场核对 —— 排序看着没变时，翻一张就知道到底读到没有
        val added = addedAt.getOrNull(pos)?.takeIf { it > 0L }
            ?: addedMemo.getOrPut(uri.toString()) { PhotoLibrary.addedMillis(this, uri) }
        // 两个时间都用秒级并排摆出来：一样就是真的一样，不一样就是排序那一层的问题
        val shot = MetaFormat.value(lines, "拍摄时间")
        val fileRows = ArrayList<Pair<String, String>>()
        if (!shot.isNullOrBlank()) fileRows.add("拍摄时间" to shot)
        val addedText = MetaFormat.prettyDateSec(added)
        if (addedText.isNotEmpty()) {
            // 后面挂一个来源，出问题时不用再猜"读没读到"：
            // 媒体库=真正的入库时间；本应用首次收录=媒体库里没有这张，用的是我们自己的账本
            val tag = when (addedSrc.getOrNull(pos)) {
                ADDED_SRC_MEDIA -> " · 媒体库"
                ADDED_SRC_STAT -> " · 文件系统"
                ADDED_SRC_SELF -> " · 首次收录"
                else -> ""
            }
            fileRows.add("添加时间" to (addedText + tag))
        }
        if (fileRows.isNotEmpty()) addSection(card, "文件", fileRows)
        // 元数据还没回来：正文先让位给骨架，别让用户看一张空卡（视频不走 HEIF 元数据，不等骨架）
        card.setLoading(lines == null && !isVideoAt(pos))
        if (keepScroll > 0) {
            card.scroll.scrollTo(0, keepScroll)
            card.scroll.post { card.scroll.scrollTo(0, keepScroll) }
        }
    }

    private fun addSection(card: DetailSheet.Card, title: String, rows: List<Pair<String, String>>) {
        if (rows.isEmpty()) return
        val head = TextView(this).apply {
            text = title
            setTextColor(Palette.TEXT_FAINT)
            textSize = 11f
            letterSpacing = 0.08f
            layoutParams = LinearLayout.LayoutParams(-1, -2).also {
                it.topMargin = if (card.content.childCount > 0) dpi(20f) else dpi(4f)
                it.bottomMargin = dpi(8f)
            }
        }
        card.content.addView(head)

        val group = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(Material.RADIUS_GROUP)
                setColor(Palette.ROW)
            }
            setPadding(0, dpi(3f), 0, dpi(3f))
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        rows.forEachIndexed { i, pair ->
            if (i > 0) {
                group.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(-1, maxOf(1, dpi(0.5f))).also {
                        it.leftMargin = dpi(16f)
                    }
                    setBackgroundColor(Palette.HAIRLINE)
                })
            }
            group.addView(rowOf(pair.first, pair.second))
        }
        card.content.addView(group)
    }

    private fun rowOf(label: String, value: String): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dpi(42f)
            setPadding(dpi(16f), dpi(9f), dpi(16f), dpi(9f))
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        row.addView(TextView(this).apply {
            text = label
            setTextColor(Palette.TEXT_DIM)
            textSize = 13f
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(dpi(104f), -2)
        })
        row.addView(TextView(this).apply {
            text = value
            setTextColor(Palette.TEXT)
            textSize = 13f
            setLineSpacing(dp(2f), 1f)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        })
        return row
    }
}
