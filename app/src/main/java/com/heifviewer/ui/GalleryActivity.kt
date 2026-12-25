package com.heifviewer.ui

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.database.ContentObserver
import android.graphics.Color
import android.graphics.Insets
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.view.View
import android.view.animation.OvershootInterpolator
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.heifviewer.R
import com.heifviewer.ui.viewer.DeleteSheet
import com.heifviewer.update.UpdateCenter
import com.heifviewer.ui.viewer.ViewerActivity
import java.io.File

/**
 * 相册页：顶部一条标题栏 + 等大方格网格。
 *
 * 这里只做三件事：选目录、列照片、把"照片现在在屏幕上的位置"交给查看器做开合动画。
 */
class GalleryActivity : Activity() {

    private companion object {
        const val REQ_PICK = 100

        /** 精选集末尾那颗「＋」：去设备里挑一个文件夹导进来 */
        const val REQ_ADD_SRC = 101
        const val KEY_EXTRA = "extra_trees"
        const val KEY_TREE = "last_tree"
        const val KEY_CELL = "cell_px"
        const val KEY_THUMB = "thumb_mode"
        const val KEY_FIELD = "sort_field"
        /** 排序方向：false = 最新在下方（默认），true = 最旧在下方 */
        const val KEY_NEWEST_TOP = "sort_newest_top"
        const val KEY_APPEARANCE = "appearance"
        /** 底部切换栏对齐：靠左 / 居中 / 靠右，默认居中 */
        const val KEY_ALIGN = "tab_align"
        /** debuggable 包的程序化捏合广播：`--ei cols 2 --el dur 1200` */
        const val DEBUG_ACTION = "com.heifviewer.DEBUG_PINCH"
    }

    private val prefs by lazy { getSharedPreferences("viewer", MODE_PRIVATE) }
    private lateinit var grid: GalleryGridView
    /** 「精选集」那一页：两列的文件夹卡片。和网格同尺寸，切换只换可见性 */
    private lateinit var albumsView: AlbumGridView
    private lateinit var hint: TextView
    private lateinit var empty: View
    private lateinit var emptyIcon: ImageView
    private lateinit var emptySpinner: ProgressBar
    private lateinit var panel: GallerySettingsPanel
    private lateinit var donateSheet: DonateSheet
    private lateinit var updateSheet: UpdateSheet
    /** 已下载并校验、等待用户授权后安装的更新包 */
    private var pendingUpdateApk: File? = null
    /** 从“安装未知应用”设置页返回后，自动继续拉起安装器 */
    private var awaitingInstallPermission = false
    private lateinit var settingsBtn: GlassButton
    private lateinit var settingsScrim: View
    private lateinit var topbar: GlassBar
    private lateinit var modeBar: ModeSwitchBar
    /** 「精选集」进到某个文件夹里之后，标题左边那颗返回箭头 */
    private lateinit var backBtn: GlassButton
    /** 标题下面那行小字（只有"最近删除"用：N 个项目 · X MB · 30 天后自动清理） */
    private lateinit var subtitle: TextView
    /** 彻底删除确认层（回收站里用） */
    private lateinit var sheet: DeleteSheet
    /** 移除文件夹的确认卡：和彻底删除同一款（红色确认），文案换掉 */
    private lateinit var removeSheet: DeleteSheet
    /** 顶栏右上「选择」：多选态的总开关 */
    /** 标题的两层：换字时新旧两行同时在场，各按自己的曲线淡入 / 淡出 */
    private lateinit var titleA: TextView
    private lateinit var titleB: TextView
    /** 当前"谁在写字"：交叉淡化期间指向新那层 */
    private lateinit var titleTarget: TextView
    private lateinit var selectBtn: GlassButton
    private lateinit var selectAllBtn: GlassButton
    private lateinit var closeSelBtn: GlassButton
    /**
     * 多选态底部这一排：**照查看器那套排** —— 左一颗圆（分享）、中间一颗胶囊
     * （收藏 · 加入精选集）、右一颗圆（删除）。
     *
     * 直径、留白、端头全圆的胶囊、同一套玻璃，都是查看器底栏的规格；
     * 左右两颗是 [GlassButton]（自带壳），中间两颗只画图标，壳由 [toolCapsule] 一颗胶囊提供。
     */
    private lateinit var tools: android.widget.LinearLayout
    private lateinit var toolShare: GlassButton
    private lateinit var toolDelete: GlassButton
    private lateinit var toolCapsule: GlassShell
    private lateinit var toolCapsuleBox: android.widget.FrameLayout
    /** 普通页多选中间的圆形爱心钮（与左右两颗圆钮同规格） */
    private lateinit var toolFavRound: GlassButton
    /** 最近删除页「恢复胶囊」里的图标 */
    private lateinit var toolFav: android.widget.ImageButton
    /** 查看器同款「分享与整理」面板：图库多选共用（复制 / 移动 / 分享 / 其他文件夹） */
    private lateinit var shareSheet: ShareSheet
    private lateinit var shareMenu: ShareActionMenu
    /** 「移动到 / 复制到」的目标选择卡 */
    private lateinit var moveSheet: MoveSheet
    /** 长按文件夹卡弹出的浮窗：重命名 / 删除文件夹 */
    private lateinit var albumMenu: AlbumMenu
    /** 改名输入小卡 */
    private lateinit var renameSheet: AlbumNameSheet
    /** 这三个浮层正在对着哪张卡操作 */
    private var pendingAlbum: Album? = null
    /** 搬文件时的进度层（盖在整屏上，挡住误触） */
    private lateinit var busy: View
    private lateinit var busyLabel: TextView
    /** 复制 / 移动 / 导出的统一进度弹窗 */
    private lateinit var taskProgress: TaskProgress
    @Volatile private var cancelRequested = false
    private var selecting = false
    /** 换肤交叉淡化时盖在最上面的旧帧；只允许存在一张 */
    private var themeOverlay: View? = null
    /** 上一帧实际绘制时用的明暗档：从查看器回来时全局 Theme 可能已被同步过，靠它判断要不要补一次换肤 */
    private var appliedDark: Boolean = true
    /** debuggable 包专用：程序化捏合的广播入口（release 包里永远是 null） */
    private var debugRx: BroadcastReceiver? = null

    /** 扫出来的原始列表（按文件名），排序只在它上面投影，换排序不重新扫盘 */
    private var raw: List<Photo> = emptyList()
    /**
     * 第一次扫盘是不是已经落定。
     *
     * 「选择」在空页要灰掉，但冷启动那一刻列表本来也是空的 —— 扫描还没回来就把按钮
     * 压成灰的，几百张图扫个一两秒，用户会看到它先灰后亮。所以空只认"扫完了还空"。
     */
    private var scanned = false
    /** 正在扫描选定文件夹（冷启动 / 换文件夹）：空态位置显示载入提示 */
    private var loading = false
    /** 载入代号：连续换文件夹时只认最后一次扫描结果 */
    private var loadSeq = 0
    /** 后台增量核对是否正在进行：避免 onResume / 监听回调叠出多次扫描 */
    private var refreshing = false
    /** 核对进行中又来了新的变化通知：这一轮结束后再补一轮，避免漏掉刚拍的照片 */
    private var refreshPending = false
    /** 只在前台监听文件 / 媒体库变化；退后台立刻注销，不做后台常驻唤醒 */
    private var watching = false
    private var mediaObserver: ContentObserver? = null
    private val fileObservers = ArrayList<FileObserver>()
    private var watchedDirs: LinkedHashSet<String> = LinkedHashSet()
    private val watchHandler = Handler(Looper.getMainLooper())
    private val watchRefresh = Runnable {
        tree?.let { if (!loading) silentReload(it) }
    }
    /** 图库那一份（全量、已排序） */
    private var libraryPhotos: List<Photo> = emptyList()
    /** 当前真正交给网格的那一份：图库 = 全量，精选集 = 收藏子集（顺序仍按图库排序走） */
    private var photos: List<Photo> = emptyList()

    /** 当前停在哪一页：0 图库 / 1 精选集 / 2 最近删除 */
    /** 0 = 图库，1 = 收藏，2 = 精选集，3 = 最近删除 */
    private var tab = 0
    /** 「精选集」是不是已经进到某一个文件夹里（true = 网格在放这个文件夹的照片，false = 相簿列表） */
    private var albumOpen = false
    /** 进去的那个文件夹（相对扫盘根目录的路径，空串 = 根目录本身） */
    private var albumKey: String = ""
    /** 当前这批照片按物理目录分出来的相簿（扫盘完就重算一次） */
    private var albums: List<Album> = emptyList()

    /**
     * 「导入的文件夹」：用户从精选集末尾那颗「＋」加进来的额外目录。
     *
     * 第一棵树（[tree]）还是原来那个扫盘根，精选集里按它的子目录分卡；
     * 这里每一个额外目录自己就是一张相簿卡 —— 一个文件夹进来就是一张卡，
     * 不再按它内部的子目录拆，用户点的是"导入这个文件夹"，看到的就是这一张。
     */
    private val extraTrees = ArrayList<Uri>()
    /** 最近删除那一页的索引行（和 [photos] 一一对应，恢复 / 彻底删除要按 id 找回去） */
    private var trashEntries: List<Trash.Entry> = emptyList()
    /** 底部胶囊对齐方式 */
    private var tabAlign = ModeSwitchBar.CENTER
    /** 精选集列表为空时提示用的文案，跟着当前 tab 走 */
    private val favEmpty = "没有收藏的照片\n轻点爱心即可收藏"
    /** 收藏变更回调：相册页要跟着换列表（查看器里点爱心也会走到这里） */
    private val favListener: () -> Unit = {
        if (tab == 1) {
            applyCurrent(keepScroll = true)
        } else {
            // 图库 / 最近删除 里的爱心只是格子左下角的一枚标记：收藏一变就得给网格换一份新快照，
            // 否则那几颗心要等下一次整表重排才跟着亮 / 灭
            grid.favUris = Favorites.keys()
            grid.invalidate()
            updateEmpty()
            if (selecting) updateSelection(grid.selectionCount())
        }
    }

    private var thumbMode = ThumbMode.FILL
    private var sortField = SortField.TAKEN
    /** 照片按时间排的摆放方向：默认 false = 最新在下方，true = 最旧在下方 */
    private var newestAtTop = false
    private var tree: Uri? = null
    private var awaitingAllFiles = false
    /** 文件夹卡：重扫完成后由它自己收掉，所以宿主留一份引用 */
    private var folderDialog: FolderDialog? = null
    /** 查看器启动闸门：防止半透明查看器接管窗口前，同一拍点击再次拉起第二个 ViewerActivity */
    private var viewerOpening = false
    private var lastViewerOpenAt = 0L
    private val viewerOpenUnlock = Runnable { viewerOpening = false }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 先解析主题：后面 inflation、顶栏兜底色、系统栏图标都要按当前明暗走
        Theme.attach(this, prefs)
        appliedDark = Theme.isDark
        // 帧率不再常驻高刷：只在"手指在屏幕上 / 画面在动"时升档，静止按系统默认走。
        requestHighFrameRate()
        // 上一次启动是不是没走完就没了（Java 崩溃 / native SIGSEGV / 被系统硬杀）。
        // 标记写在 setContentView 之前，所以连"inflate 就炸"也能被下一次启动发现。
        val lastDied = takeBootMark()
        setContentView(R.layout.activity_gallery)

        grid = findViewById(R.id.gallery)
        albumsView = findViewById(R.id.albums)
        hint = findViewById(R.id.hint)
        empty = findViewById(R.id.empty)
        emptyIcon = findViewById(R.id.empty_icon)
        emptySpinner = findViewById(R.id.empty_spinner)
        panel = findViewById(R.id.settings_panel)
        donateSheet = findViewById(R.id.donate_sheet)
        donateSheet.paintSkin()
        donateSheet.onOpenXhs = { openXhsProfile() }
        updateSheet = findViewById(R.id.update_sheet)
        updateSheet.paintSkin()
        updateSheet.onOpenUrl = { openDownloadUrl(it) }
        updateSheet.onReadyToInstall = { file -> onUpdateReady(file) }
        updateSheet.onRequestPermission = { requestInstallPermission() }
        settingsScrim = findViewById(R.id.settings_scrim)
        settingsScrim.setOnClickListener { if (panel.isOpen()) closePanel() }
        panel.extraBackdropExclude = { list -> list.add(settingsScrim) }
        settingsBtn = findViewById(R.id.settings)
        topbar = findViewById(R.id.topbar)
        // 顶栏不再是"一条带下沿的横杠"：材质从上往下渐渐化开，照片从玻璃里透出来（iOS 图库那种收口）
        topbar.fadeBottom = true
        // 标题栏背后就是网格：照片滚进这一条时，玻璃要透出它们。
        // 网格每次重画都要把标题栏一起拉脏 —— 否则玻璃只有第一次那张，滚动时纹丝不动
        topbar.attach(grid)
        // 顶栏 + 底部两颗玻璃都要重录：底栏也是毛玻璃，只唤顶栏会让胶囊一直贴着旧帧
        grid.onRedrawNeeded = { refreshBars() }
        // 长按标题栏：左下角亮一行"屏幕 xx Hz · 绘制 xx fps"，用来确认到底卡在哪一边
        topbar.setOnLongClickListener { grid.toggleFrameHud(); true }

        // 底部只剩图库 / 收藏 / 精选集 这颗胶囊：最近删除不再是独立的圆钮，
        // 它的入口挪进了精选集最末那一组（组名就叫"最近删除"）
        modeBar = findViewById(R.id.mode_bar)
        Favorites.attach(this)
        modeBar.attach(grid)
        tabAlign = normalizeAlign(prefs.getInt(KEY_ALIGN, ModeSwitchBar.CENTER))
        modeBar.setAlign(tabAlign, animate = false)
        modeBar.setSelected(if (tab == 3) -1 else tab, animate = false)
        modeBar.onSelect = { i ->
            if (i == 0) syncGalleryFromDisk()
            switchTab(i)
        }
        modeBar.onReselect = { i ->
            if (i == 0) syncGalleryFromDisk()
        }
        // 最近删除并进同一个页面：三页共用一套网格，切的是同一个网格里的清单
        Trash.attach(this)
        subtitle = findViewById(R.id.subtitle)
        titleA = findViewById(R.id.title)
        titleB = findViewById(R.id.title_alt)
        titleTarget = titleA

        // ---- 多选：右上「选择」+ 底部工具药丸
        selectBtn = findViewById(R.id.select)
        selectAllBtn = findViewById(R.id.select_all)
        closeSelBtn = findViewById(R.id.close_sel)
        // 顶栏这几颗现在都是玻璃壳：内容（字 / 图标）写在壳里，壳自己去抓背后那一条网格
        settingsBtn.iconRes = R.drawable.ic_line_3_horizontal_decrease
        selectBtn.text = "选择"
        selectAllBtn.text = "全选"
        closeSelBtn.iconRes = R.drawable.ic_close_x
        backBtn = findViewById(R.id.back)
        backBtn.iconRes = R.drawable.ic_chevron_left
        // 同一颗箭头两个出口：相簿里退回精选集，最近删除里退回精选集
        backBtn.setOnClickListener { if (tab == 3) backToCollections() else closeAlbum() }
        listOf(
            settingsBtn, selectBtn, selectAllBtn, closeSelBtn, backBtn
        ).forEach { it.attach(grid) }
        selectBtn.setOnClickListener { enterSelection() }
        closeSelBtn.setOnClickListener { exitSelection() }
        // 一颗按钮两个身份：没全选就全选，已经全选就撤回来
        selectAllBtn.setOnClickListener { if (grid.allSelected()) grid.clearPicks() else grid.selectAll() }
        tools = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        // 左右两颗圆钮：和查看器的分享 / 删除同一颗玻璃、同一个直径
        toolShare = toolButton(R.drawable.ic_share_light) { onToolShare() }
        toolDelete = toolButton(R.drawable.ic_trash_light) { onToolDelete() }
        // 普通页中间是圆形爱心钮；最近删除页的「恢复」仍是胶囊里的一颗图标
        toolFavRound = toolButton(R.drawable.ic_heart_light) { onToolFav() }
        toolFav = toolIcon(R.drawable.ic_restore) { onToolFav() }
        toolCapsule = GlassShell(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER
            bindBackdrop(grid)
            // 和查看器那颗胶囊同规格：左右各 8dp 内收，图标才不顶到圆头上
            setPadding(dp(8f).toInt(), 0, dp(8f).toInt(), 0)
        }
        listOf(toolFav).forEach {
            toolCapsule.addView(
                it,
                android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }
        // 一颗不落：顶栏按 36dp 小按钮档，底部圆钮 / 工具胶囊按 48dp 底栏档
        listOf(settingsBtn, selectBtn, selectAllBtn, closeSelBtn, backBtn).forEach {
            Press.attach(it, ButtonKind.SMALL)
        }
        listOf(toolShare, toolDelete, toolFav, toolFavRound).forEach {
            Press.attach(it, ButtonKind.BOTTOM_NAV)
        }
        // 排布：左圆贴左 16dp · 中间胶囊居中 · 右圆贴右 16dp。
        // 两侧留白一样宽，中间那段 weight 才是真的居中。
        val side = dp(48f).toInt()
        toolCapsuleBox = android.widget.FrameLayout(this).apply {
            addView(
                toolFavRound,
                android.widget.FrameLayout.LayoutParams(
                    dp(48f).toInt(), dp(48f).toInt(),
                    android.view.Gravity.CENTER
                )
            )
        }
        arrangeTools(trash = false)
        findViewById<ViewGroup>(R.id.root).addView(
            tools,
            android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48f).toInt(),
                android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = dp(14f).toInt() }
        )
        grid.onLongPress = { i -> enterSelection(i) }
        grid.onSelectionChanged = { n -> updateSelection(n) }
        // 「精选集」卡片页：顶栏玻璃跟着它重画；点一张就进这个目录
        albumsView.onRedrawNeeded = { refreshBars() }
        albumsView.onOpen = { a -> openAlbum(a) }
        albumsView.onAdd = { addSourceFolder() }
        // 精选集最末那组「最近删除」的卡片：点它就等于切到回收站那一页
        albumsView.onTrash = { if (tab != 3) switchTab(3) }
        // 点标题栏 / 长按卡片：改名、定位、移除从这几个入口进
        albumsView.onRename = { a -> askRename(a) }
        albumsView.onLongPress = { a, rect -> albumMenu.show(rect).also { pendingAlbum = a } }

        albumMenu = AlbumMenu(this)
        albumMenu.onRename = { pendingAlbum?.let { askRename(it) } }
        albumMenu.onReveal = { pendingAlbum?.let { revealInFiles(it) } }
        albumMenu.onHide = { pendingAlbum?.let { askRemove(it) } }
        findViewById<ViewGroup>(R.id.root).addView(
            albumMenu,
            android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        renameSheet = AlbumNameSheet(this)
        renameSheet.onConfirm = { name -> pendingAlbum?.let { commitRename(it, name) } }
        findViewById<ViewGroup>(R.id.root).addView(
            renameSheet,
            android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        // 彻底删除的确认层：和查看器里那张是同一个类，文案在这里换成"回收站版"
        sheet = DeleteSheet(this).apply { onConfirm = { purgeSelected() } }
        findViewById<ViewGroup>(R.id.root).addView(
            sheet,
            android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        removeSheet = DeleteSheet(this).apply {
            confirmText = "移除"
            onConfirm = {
                val a = pendingAlbum
                closeQuietly()
                if (a != null) hideAlbum(a)
            }
        }
        findViewById<ViewGroup>(R.id.root).addView(
            removeSheet,
            android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        // 「移动到 / 复制到」的选择卡：底下一张 sheet，只在多选里从两颗按钮唤出来
        moveSheet = MoveSheet(this)
        moveSheet.onMove = { target -> performTransfer(target, copy = false) }
        moveSheet.onCopy = { target -> performTransfer(target, copy = true) }
        moveSheet.onNewFolder = { dir -> onNewFolderCreated(dir) }
        moveSheet.onClosed = { if (selecting && !transferring && !isFinishing && !isDestroyed) {
            if (::shareSheet.isInitialized && shareSheet.isOpen()) Unit else showToolsForSheet(false)
        } }
        findViewById<ViewGroup>(R.id.root).addView(
            moveSheet,
            android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        // 查看器同款「复制 / 移动 / 导出」目标文件夹选择弹窗：多选后走这一个入口
        shareSheet = ShareSheet(this)
        shareSheet.onCopy = { target -> performTransfer(target, copy = true) }
        shareSheet.onMove = { target -> performTransfer(target, copy = false) }
        shareSheet.onExport = { target -> exportPicked(target) }
        shareSheet.onClosed = { if (selecting && !transferring && !isFinishing && !isDestroyed) {
            if (::moveSheet.isInitialized && moveSheet.isOpen()) Unit else showToolsForSheet(false)
        } }
        findViewById<ViewGroup>(R.id.root).addView(
            shareSheet,
            android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        // 左下角分享钮展开的四功能菜单（分享 / 复制 / 移动 / 导出 JPG / HDR）
        shareMenu = ShareActionMenu(this)
        shareMenu.onShare = { sharePicked() }
        shareMenu.onCopy = { openShareSheet(ShareSheet.Mode.COPY) }
        shareMenu.onMove = { openShareSheet(ShareSheet.Mode.MOVE) }
        shareMenu.onExport = { openShareSheet(ShareSheet.Mode.EXPORT) }
        findViewById<ViewGroup>(R.id.root).addView(
            shareMenu,
            android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        // 搬文件的进度层：一张居中的小卡，整屏挡住触摸
        busyLabel = TextView(this).apply {
            includeFontPadding = false
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = android.view.Gravity.CENTER
            setPadding(dp(22f).toInt(), dp(14f).toInt(), dp(22f).toInt(), dp(14f).toInt())
            setTextColor(Theme.palette.textBright)
        }
        val busyCard = android.widget.FrameLayout(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(20f)
                setColor(Theme.palette.card)
                setStroke(dp(0.7f).toInt().coerceAtLeast(1), Theme.palette.hairline)
            }
            elevation = dp(20f)
            addView(busyLabel)
        }
        busy = android.widget.FrameLayout(this).apply {
            visibility = View.GONE
            isClickable = true
            setBackgroundColor(0x33000000)
            addView(
                busyCard,
                android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    android.view.Gravity.CENTER
                )
            )
        }
        findViewById<ViewGroup>(R.id.root).addView(
            busy,
            android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        taskProgress = TaskProgress(this)
        findViewById<ViewGroup>(R.id.root).addView(
            taskProgress,
            android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        Favorites.addListener(favListener)

        applyThemeViews()

        // 三件显示偏好：缩略图排法、排序维度、排序方向。都存在本地，下次进来还是这个样子
        thumbMode = runCatching { ThumbMode.valueOf(prefs.getString(KEY_THUMB, ThumbMode.FILL.name)!!) }
            .getOrDefault(ThumbMode.FILL)
        sortField = runCatching { SortField.valueOf(prefs.getString(KEY_FIELD, SortField.TAKEN.name)!!) }
            .getOrDefault(SortField.TAKEN)
        newestAtTop = prefs.getBoolean(KEY_NEWEST_TOP, false)
        grid.setNewestAtTop(newestAtTop)

        grid.onOpen = { open(it) }
        grid.onColumnsChanged = {
            prefs.edit().putFloat(KEY_CELL, grid.currentCellWidth()).apply()
        }

        // 查看器退出时问网格要"这张照片现在在哪"，滚到哪算哪
        GridAnchor.provider = { index -> grid.anchorRectOnScreen(index) }

        grid.restoreCellWidth(prefs.getFloat(KEY_CELL, 0f))
        grid.setThumbMode(thumbMode, animate = false)

        // 调试入口只活在 debuggable 包里：真机没法用 adb 注入双指，靠它触发一次程序化捏合，
        // 边录屏边验动效。release 包这段分支不会执行。
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            debugRx = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, i: Intent) {
                    // --es uri <file uri>：把这条 URI 从容器探测到平台解码各走一遍，结果进 logcat
                    if (i.action == "com.heifviewer.SELFTEST") {
                        if (i.getBooleanExtra("grid", false)) {
                            // 把网格当前这一份清单原样打出来：顺序、类型、缩略图有没有到位
                            val list = grid.currentPhotos()
                            android.util.Log.i("GridDump", "n=" + list.size + " cols=" + grid.columnsNow())
                            list.forEachIndexed { idx, ph ->
                                val th = com.heifviewer.HeifLoader.cachedThumbAny(ph.uri)
                                val ths = if (th == null) "none" else th.width.toString() + "x" + th.height
                                android.util.Log.i("GridDump", "#$idx ${ph.name} video=${ph.isVideo} " +
                                    "live=${ph.motionPath.isNotEmpty()} aspect=${ph.aspect} thumb=$ths")
                            }
                            return
                        }
                        val u = i.getStringExtra("uri")
                        if (u != null) {
                            if (i.getBooleanExtra("jpegregion", false))
                                DecoderSelfTest.jpegRegion(this@GalleryActivity, Uri.parse(u))
                            else DecoderSelfTest.run(this@GalleryActivity, Uri.parse(u))
                        }
                        return
                    }
                    val to = i.getIntExtra("cols", 0)
                    // --ef cellw <px>：捏到指定格宽（不是整数档），验"没捏到位就松手"的场景
                    val cellw = i.getFloatExtra("cellw", 0f)
                    if (to > 0 || cellw > 0f)
                        grid.simulatePinchTo(
                            to, i.getLongExtra("dur", 1200L), cellw, i.getFloatExtra("backw", 0f),
                            i.getFloatExtra("px", -1f), i.getFloatExtra("py", -1f)
                        )
                    // --ez lift true：真实 MotionEvent 走一遍"张开 → 抬一指 → 剩下那指下滑"
                    if (i.getBooleanExtra("lift", false)) grid.simulateLiftOneFinger()
                    // --ef span <ratio>：按真实双指间距比例走一遍（走增益映射，验"位移多、缩放小"）
                    val spanRatio = i.getFloatExtra("span", 0f)
                    if (spanRatio > 0f) grid.simulateSpanTo(spanRatio, i.getLongExtra("dur", 1200L))
                    // 过渡参数：--ef dg 200 --ef ds 380 --ei curve 1 --ef stg 60
                    if (i.hasExtra("dg") || i.hasExtra("ds") || i.hasExtra("curve") || i.hasExtra("stg") || i.hasExtra("carry"))
                        grid.tuneReflow(
                            i.getFloatExtra("dg", 0f), i.getFloatExtra("ds", 0f),
                            i.getIntExtra("curve", 0), i.getFloatExtra("stg", 0f),
                            i.getIntExtra("carry", 1)
                        )
                }
            }
            // 只给 adb 用：必须 EXPORTED，否则 shell 的广播投递不进来；仅在 debuggable 包里注册
            val debugFilter = IntentFilter(DEBUG_ACTION).apply {
                addAction("com.heifviewer.SELFTEST")
            }
            if (Build.VERSION.SDK_INT >= 33)
                registerReceiver(debugRx, debugFilter, Context.RECEIVER_EXPORTED)
            else registerReceiver(debugRx, debugFilter)
        }

        val pick = findViewById<TextView>(R.id.pick)
        pick.setOnClickListener { pickFolder() }
        // 空相册页「选择文件夹」统一成 50dp 大按钮，与弹窗主操作同一档
        pick.gravity = android.view.Gravity.CENTER
        pick.minHeight = btnH(ButtonKind.LARGE)
        Press.attach(pick, ButtonKind.LARGE)
        settingsBtn.setOnClickListener { togglePanel() }

        panel.onThumbMode = { m ->
            thumbMode = m
            prefs.edit().putString(KEY_THUMB, m.name).apply()
            grid.setThumbMode(m, animate = true)
        }
        panel.onSortField = { f ->
            sortField = f
            prefs.edit().putString(KEY_FIELD, f.name).apply()
            reorder()
        }
        panel.onSortDir = { top ->
            newestAtTop = top
            prefs.edit().putBoolean(KEY_NEWEST_TOP, top).apply()
            grid.setNewestAtTop(top)
            reorder()
        }
        panel.onAppearance = { a -> applyAppearance(a) }
        panel.onTabAlign = { a ->
            tabAlign = a
            prefs.edit().putInt(KEY_ALIGN, a).apply()
            modeBar.setAlign(a, animate = true)
        }
        panel.onDismiss = { closePanel() }
        panel.onDonate = { openDonateSheet() }
        panel.onCheckUpdate = { openUpdateSheet() }

        // 相册页也做 edge-to-edge。否则从查看器回来时系统栏重新出现，
        // 窗口内容区高度变化 -> 网格重新按比例分配滚动位置 -> 格子整体位移，
        // 退场动画刚落地的照片和真实格子对不上，就是"闪现跳一下"。
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
        }
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
        applySystemBarIcons()

        applyInsets()
        // 有的 ROM 首次不派发 insets：兜一次，保证面板不会压在顶栏上
        settingsBtn.post {
            panel.setTopOffset(findViewById<View>(R.id.topbar).bottom + dp(6f))
        }

        readExtraTrees()
        val savedTree = prefs.getString(KEY_TREE, null)
        val savedUri = runCatching { savedTree?.let { Uri.parse(it) } }.getOrNull()
        if (savedUri != null && lastDied) {
            // 安全模式：上次是死在"加载照片"这一段（native 解码崩了就是没有任何弹窗，
            // 进程直接没）。这次不自动加载，先把界面交到用户手里，重试要点一下。
            empty.visibility = View.VISIBLE
            hint.text = "上次未正常退出，照片未加载\n轻点重试"
            hint.setOnClickListener { load(savedUri) }
        } else {
            savedUri?.let { load(it) }
        }

        // 上次要是崩了，把栈交给用户（相册页是启动页，摆在这里最合适）
        grid.post { offerCrashReport() }

        // 窗口真正可见之后再要一次刷新率：有些设备（尤其平板）会把 onCreate 阶段的
        // 模式切换请求丢掉，等首帧出来再要才生效
        grid.postDelayed({ requestHighFrameRate() }, 400L)
    }

    override fun onStart() {
        super.onStart()
        startWatching()
    }

    override fun onStop() {
        stopWatching()
        super.onStop()
    }

    /**
     * 前台变化监听：只保活两样东西 ——
     * ① 媒体库 ContentObserver：相机 / 系统相册增删改会回调，防抖后走一次增量核对；
     * ② 少量热点目录 FileObserver（根目录 + 最新照片所在目录）：兜住进不了媒体库的 HIF 等裸文件。
     * 退到后台（onStop）全部注销，不在后台产生唤醒。
     */
    private fun startWatching() {
        if (watching) return
        watching = true
        runCatching {
            val obs = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) { scheduleWatchRefresh() }
                override fun onChange(selfChange: Boolean, uri: Uri?) { scheduleWatchRefresh() }
            }
            contentResolver.registerContentObserver(
                MediaStore.Files.getContentUri("external"), true, obs
            )
            mediaObserver = obs
        }
        armFileObservers()
    }

    private fun stopWatching() {
        watching = false
        watchHandler.removeCallbacks(watchRefresh)
        mediaObserver?.let { runCatching { contentResolver.unregisterContentObserver(it) } }
        mediaObserver = null
        fileObservers.forEach { runCatching { it.stopWatching() } }
        fileObservers.clear()
        watchedDirs.clear()
    }

    private fun scheduleWatchRefresh() {
        if (!watching) return
        watchHandler.removeCallbacks(watchRefresh)
        watchHandler.postDelayed(watchRefresh, 400L)
    }

    private fun armFileObservers() {
        if (!watching) return
        val dirs = LinkedHashSet<String>()
        tree?.let { PhotoLibrary.dirOfTree(it) }?.takeIf { it.isDirectory }?.let {
            dirs.add(it.absolutePath)
        }
        // 最新的一批照片所在目录：取排好序的图库尾部，最多 3 个热点目录
        var picked = 0
        for (i in libraryPhotos.indices.reversed()) {
            if (picked >= 3) break
            val dk = libraryPhotos[i].dirKey
            if (!dk.startsWith("/")) continue
            val f = File(dk)
            if (!f.isDirectory) continue
            if (dirs.add(f.absolutePath)) picked++
        }
        if (dirs == watchedDirs) return
        fileObservers.forEach { runCatching { it.stopWatching() } }
        fileObservers.clear()
        watchedDirs = dirs
        for (p in dirs) {
            runCatching {
                val mask = FileObserver.CREATE or FileObserver.DELETE or
                    FileObserver.MOVED_FROM or FileObserver.MOVED_TO or FileObserver.CLOSE_WRITE
                val fo = object : FileObserver(File(p), mask) {
                    override fun onEvent(event: Int, path: String?) { scheduleWatchRefresh() }
                }
                fo.startWatching()
                fileObservers.add(fo)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewerOpening = false
        if (::grid.isInitialized) grid.removeCallbacks(viewerOpenUnlock)
        // 从“安装未知应用”设置页回来：拿到权限就直接继续安装刚才下载好的更新包
        if (awaitingInstallPermission) {
            awaitingInstallPermission = false
            val apk = pendingUpdateApk
            if (apk != null && apk.isFile && canInstallUnknownApps()) {
                if (::updateSheet.isInitialized) updateSheet.closeQuietly()
                installUpdateApk(apk)
            }
        }
        // 跟随系统：系统深浅色变化（前台 onConfigurationChanged / 后台回来 onResume）就地换肤
        syncSystemTheme()
        if (awaitingAllFiles && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            android.os.Environment.isExternalStorageManager()
        ) {
            awaitingAllFiles = false
            tree?.let { load(it) }
            return
        }
        // 停在最近删除这一页：索引可能被查看器、系统时钟、或别处的恢复动过，重读一遍再走；
        // 查看器里恢复的照片也要让图库清单同步补上，不能等切页才刷新
        if (tab == 3) {
            applyCurrent(keepScroll = true)
            tree?.let { silentReload(it) }
            return
        }
        // 从查看器回来、或外部文件管理器里删/加过文件：静默增量核对，滚动位置不动。
        // 图库为空但有完整索引（scanned=true）时也要查，否则后台新增的照片永远进不来。
        if (scanned) tree?.let { silentReload(it) }
    }

    /** 点击底部「图库」：后台增量同步一次，不滚动、不清空列表 */
    private fun syncGalleryFromDisk() {
        if (loading) return
        val t = tree ?: return
        silentReload(t)
    }

    override fun onPause() {
        super.onPause()
        if (::grid.isInitialized) {
            prefs.edit().putFloat(KEY_CELL, grid.currentCellWidth()).apply()
        }
        // 走到 onPause 说明这一轮启动是活的：撤掉标记，下次正常加载
        runCatching { bootFile().delete() }
    }

    // ------------------------------------------------------------------ 启动标记

    private fun bootFile() = File(filesDir, "launch.mark")

    /**
     * 读上一次启动的状态，并写下这一次的标记。
     *
     * 返回 true 表示上一次启动没走完：Java 崩溃、native SIGSEGV，或者被系统直接杀掉。
     * 后两种连 UncaughtExceptionHandler 都抓不到，用户看到的就是"点图标就闪退，
     * 没有任何弹窗"，连"上次运行崩了"那张卡都来不及出现 —— 只能靠这个落盘标记。
     */
    private fun takeBootMark(): Boolean {
        val f = bootFile()
        val died = f.exists()
        runCatching {
            f.parentFile?.mkdirs()
            f.writeText(System.currentTimeMillis().toString())
        }
        return died
    }

    override fun onDestroy() {
        debugRx?.let { runCatching { unregisterReceiver(it) } }
        debugRx = null
        Favorites.removeListener(favListener)
        GridAnchor.provider = null
        super.onDestroy()
    }

    // ------------------------------------------------------------------ 目录

    private fun pickFolder() {
        startActivityForResult(
            Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            },
            REQ_PICK
        )
    }

    /** 精选集那颗「＋」：系统文件夹选择器，挑一个已有的文件夹导进来 */
    private fun addSourceFolder() {
        startActivityForResult(
            Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            },
            REQ_ADD_SRC
        )
    }

    /**
     * 精选集那颗「＋」：系统文件夹选择器。
     *
     * 拍平的口径：导入的这个目录，连同它下面「有受支持文件」的子目录，一起来的是一排卡；
     * 空目录、只放了别的格式的子目录不自动进来（根目录自己例外，它永远有一张卡）。
     */
    private fun addSourceTree(t: Uri) {
        runCatching {
            contentResolver.takePersistableUriPermission(t, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val key = PhotoLibrary.treeKey(t)
        val dir = PhotoLibrary.dirOfTree(t)
        val canon = dir?.let { canonOf(it) }
        val hidden = PhotoLibrary.hiddenDirs(this)
        // 移除过的目录：手动加回来就当场恢复，不再当成"重复"
        if (canon != null && hidden.contains(canon)) {
            unhidePath(canon)
            importRefresh()
            return
        }
        // 已经在扫的目录里（它自己或某一层上级登记过）：照片早就扫进来了，不再加一遍
        val roots = HashSet<String>()
        tree?.let { roots.add(PhotoLibrary.treeKey(it)) }
        extraTrees.forEach { roots.add(PhotoLibrary.treeKey(it)) }
        if (roots.contains(key)) {
            Toast.makeText(this, "已在精选集中", Toast.LENGTH_SHORT).show()
            return
        }
        if (roots.any { under(key, it) }) {
            Toast.makeText(this, "已在图库中", Toast.LENGTH_SHORT).show()
            return
        }
        extraTrees.add(t)
        saveExtraTrees()
        importRefresh()
    }

    /** 导入之后重扫一遍：列目录是真 I/O，放后台，提示写「导入中」 */
    private fun importRefresh() {
        val t = tree ?: return
        showBusy("正在导入…")
        val roots = rootUris(t)
        Thread {
            val list = rebuildIndexed(t, roots)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                hideBusy()
                applyList(list, t)
            }
        }.start()
    }

    /** 把某个目录（连同它的上级）从移除名单里摘掉 */
    private fun unhidePath(canon: String) {
        val hidden = PhotoLibrary.hiddenDirs(this)
        if (hidden.isEmpty()) return
        val kept = hidden.filterNot { h -> canon == h || canon.startsWith(h + "/") }.toSet()
        if (kept.size != hidden.size) PhotoLibrary.setHiddenDirs(this, kept)
    }

    /** 把某个来源目录（连同它的上级）从移除名单里摘掉 */
    private fun unhideTree(t: Uri) {
        val dir = PhotoLibrary.dirOfTree(t) ?: return
        unhidePath(canonOf(dir))
    }

    /** 规范化路径：比较和记账都用它，免得 /sdcard 与 /storage/emulated/0 两种写法打架 */
    private fun canonOf(dir: File): String =
        runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath).trimEnd('/')

    /** 读回来时也按物理目录去一次重：老版本存下来的重复项就地消掉，不用等用户再点一次 */
    /** a 是不是就在 b 里面（含相等）：路径按"/"分段比，避免 "测试1" 被当成 "测试" 的子目录 */
    private fun under(a: String, b: String): Boolean =
        a == b || a.startsWith(b.trimEnd('/') + "/")

    private fun readExtraTrees() {
        extraTrees.clear()
        val seen = HashSet<String>()
        prefs.getString(KEY_EXTRA, null)
            ?.split('\n')
            ?.filter { it.isNotBlank() }
            ?.forEach { line ->
                val u = runCatching { Uri.parse(line) }.getOrNull() ?: return@forEach
                if (seen.add(PhotoLibrary.treeKey(u))) extraTrees.add(u)
            }
    }

    private fun saveExtraTrees() {
        prefs.edit().putString(KEY_EXTRA, extraTrees.joinToString("\n")).apply()
    }

    /**
     * 弹窗里新建了一个文件夹：当场把它变成精选集的一张卡。
     *
     * 拍平之后卡片按真实目录分，空目录扫不出来，所以这里把它单独登记成一个来源，
     * 这样立刻就有那张 0 张的卡；顺手把它和它的上级从移除名单里摘掉，免得"新建完就消失"。
     * 照片一张没变，不走重扫，只重排一次相簿。
     */
    private fun onNewFolderCreated(dir: File) {
        treeUriOf(dir)?.let { u ->
            val key = PhotoLibrary.treeKey(u)
            val known = HashSet<String>()
            tree?.let { known.add(PhotoLibrary.treeKey(it)) }
            extraTrees.forEach { known.add(PhotoLibrary.treeKey(it)) }
            if (known.none { it == key }) {
                extraTrees.add(u)
                saveExtraTrees()
            }
        }
        unhidePath(canonOf(dir))
        recomputeLibrary()
        if (tab == 2 && !albumOpen) applyCurrent(keepScroll = true)
    }

    /** 真实目录 → 文件管理器那套 tree URI（只认外部存储；转不出来就 null） */
    private fun treeUriOf(dir: File): Uri? {
        val canon = runCatching { dir.canonicalPath }.getOrNull() ?: return null
        val primary = runCatching {
            android.os.Environment.getExternalStorageDirectory().canonicalPath
        }.getOrNull()?.trimEnd('/')
        val id = when {
            primary != null && canon.startsWith("$primary/") -> "primary:" + canon.removePrefix("$primary/")
            canon.startsWith("/storage/") -> {
                val rest = canon.removePrefix("/storage/")
                val vol = rest.substringBefore('/')
                if (rest.contains('/')) "$vol:" + rest.substringAfter('/') else null
            }
            else -> null
        } ?: return null
        return runCatching {
            android.provider.DocumentsContract.buildTreeDocumentUri(
                "com.android.externalstorage.documents", id
            )
        }.getOrNull()
    }

    @Deprecated("SAF 目录选择仍然走 startActivityForResult")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        if (requestCode == REQ_ADD_SRC) {
            val t = data?.data ?: return
            addSourceTree(t)
            return
        }
        if (requestCode != REQ_PICK) return
        val t = data?.data ?: return
        runCatching {
            contentResolver.takePersistableUriPermission(t, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        prefs.edit().putString(KEY_TREE, t.toString()).apply()
        load(t)
    }

    /** 当前所有来源：主文件夹 + 导入的文件夹；索引和扫盘都按这个顺序去重。 */
    private fun rootUris(t: Uri): List<Uri> {
        val roots = ArrayList<Uri>()
        roots.add(t)
        roots.addAll(extraTrees)
        return roots
    }

    private fun load(t: Uri, keepScroll: Boolean = false) {
        tree = t
        if (PhotoLibrary.needsAllFilesAccess()) requestAllFiles()
        val seq = ++loadSeq
        refreshing = false
        refreshPending = false
        val roots = rootUris(t)

        // 冷启动优先读磁盘索引：有完整索引就同步交给界面，首帧直接是图库；随后后台只补变化。
        val cached = if (PhotoIndex.hasCache(this, roots)) {
            runCatching { PhotoIndex.load(this, roots) }.getOrNull()
        } else null
        if (cached != null) {
            loading = false
            raw = cached
            scanned = true
            recomputeLibrary()
            applyCurrent(keepScroll = keepScroll)
            silentReload(t)
            return
        }

        // 首次安装 / 该文件夹还没有索引：允许完整扫一次，扫完就落盘，之后不再全量重扫。
        loading = true
        updateEmpty()
        Thread {
            val list = rebuildIndexed(t, roots)
            runOnUiThread {
                if (isFinishing || isDestroyed || seq != loadSeq) return@runOnUiThread
                loading = false
                raw = list
                scanned = true
                recomputeLibrary()
                applyCurrent(keepScroll = keepScroll)
            }
        }.start()
    }

    /** 完整重建索引；SQLite 异常时退回原来的纯扫盘，保证界面还能出图。 */
    private fun rebuildIndexed(t: Uri, roots: List<Uri> = rootUris(t)): List<Photo> {
        return runCatching { PhotoIndex.rebuildAll(this, roots) }.getOrElse {
            runCatching { scanAll(t) }.getOrDefault(emptyList())
        }
    }

    /**
     * 扫全部来源：主树 + 每个导入的文件夹。
     *
     * 导入的目录整棵压成一张卡：所有照片的 dirKey 统一写成 `\u0001src<i>`，
     * dirName 写成那个文件夹的名字。这样精选集既不用改分组逻辑，也不会和主树里
     * 同名的子目录（比如两个 `100MSDCF`）撞在一起。
     */
    private fun scanAll(t: Uri): List<Photo> {
        // 每个登记的来源各扫一遍；分组 key 一律换成"真实目录的绝对路径"，
        // 这样导入一棵目录树，里面每层文件夹自然各得一张卡，不需要再单独登记子目录。
        val roots = ArrayList<Uri>()
        roots.add(t)
        roots.addAll(extraTrees)
        val out = ArrayList<Photo>()
        val seenRoot = HashSet<String>()
        for (root in roots) {
            if (!seenRoot.add(PhotoLibrary.treeKey(root))) continue
            val base = PhotoLibrary.dirOfTree(root)?.let { canonOf(it) }
            val key = PhotoLibrary.treeKey(root)
            PhotoLibrary.enumerate(this, root).forEach { p ->
                val abs = when {
                    base == null -> "$key|${p.dirKey}"
                    p.dirKey.isEmpty() -> base
                    else -> "$base/${p.dirKey}"
                }
                out.add(p.copy(dirKey = abs, dirName = abs.substringAfterLast('/')))
            }
        }
        // 最后一道保险：同一个物理文件被两条来源同时扫到（导入的文件夹正好在主树下面），
        // 按"卷:相对路径"去重，先出现的（主树）留下来 —— 精选集里就不会出现两张同名的卡
        val seen = HashSet<String>(out.size)
        return out.filter { seen.add(it.favKey) }
    }

    /**
     * 手动重扫：入口在文件夹卡里（"重新载入"）。
     * 扫描期间卡片停在"载入中…"，扫完自己收掉 —— 反馈集中在用户按下的那颗按钮上，
     * 不再有"下拉到某个位置才触发"的隐藏手势。
     */
    private fun reloadFolder() {
        val t = tree
        if (t == null) {
            folderDialog?.finishReload()
            return
        }
        val roots = rootUris(t)
        Thread {
            val list = rebuildIndexed(t, roots)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                applyList(list, t)
                folderDialog?.finishReload()
            }
        }.start()
    }

    /**
     * 后台增量核对：只查目录变化，新/变化文件才读元数据。
     * 没变化时索引返回 null，界面完全不动；有变化才把新清单合并进来。
     */
    private fun silentReload(t: Uri) {
        if (loading) return
        if (refreshing) {
            refreshPending = true
            return
        }
        val seq = loadSeq
        val roots = rootUris(t)
        refreshing = true
        Thread {
            val list = try {
                PhotoIndex.refresh(this, roots)
            } catch (_: Throwable) {
                // 索引异常兜底：完整重建一次（仍走磁盘扫描，只是把索引修好）
                runCatching { PhotoIndex.rebuildAll(this, roots) }.getOrNull()
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    refreshing = false
                    refreshPending = false
                    return@runOnUiThread
                }
                if (seq != loadSeq) return@runOnUiThread
                refreshing = false
                if (list != null) applyRefreshed(list, t)
                if (refreshPending) {
                    refreshPending = false
                    silentReload(t)
                }
            }
        }.start()
    }

    /** 增量结果合并：没变的照片复用旧 Photo 对象，格子上的缩略图缓存不丢。 */
    private fun applyRefreshed(list: List<Photo>, t: Uri) {
        val old = HashMap<String, Photo>(raw.size * 2)
        for (p in raw) old[p.uri.toString()] = p
        val merged = list.map { p ->
            val o = old[p.uri.toString()]
            if (o != null && o == p) o else p
        }
        if (merged != raw) applyList(merged, t)
        else if (watching) armFileObservers()
    }

    private fun applyList(list: List<Photo>, t: Uri) {
        loading = false
        raw = list
        scanned = true
        recomputeLibrary()
        applyCurrent(keepScroll = true)
    }

    /** 全量列表投影：换排序、重扫都只走这一步，精选集自动跟着走同一个顺序 */
    private fun recomputeLibrary() {
        // 被"隐藏"的目录：照片自己也不再进图库 / 收藏 / 精选集（文件仍在原处）
        val hidden = PhotoLibrary.hiddenDirs(this)
        val visible = if (hidden.isEmpty()) raw else {
            val verdict = HashMap<String, Boolean>()
            raw.filter { p ->
                !verdict.getOrPut(p.dirKey) {
                    val d = dirOfKey(p.dirKey)
                    d != null && PhotoLibrary.isHidden(d, hidden)
                }
            }
        }
        libraryPhotos = PhotoOrder.forWall(PhotoOrder.sorted(visible, sortField, SortDir.NEWEST), newestAtTop)
        buildAlbums()
        if (watching) armFileObservers()
        // 不做 prune：收藏本来就是"当前这批照片里被收藏的那几张"投影出来的，
        // 照片被删掉自然就不出现。删掉存着的 URI 反而会在换文件夹时误伤用户的收藏。
    }

    /**
     * 把"已经排好序的清单"按物理目录切成一摞相簿。
     *
     * 组 = 扫盘时看到的那一层目录（[Photo.dirKey]），不另记成员表：
     * 照片被删、被挪、重扫之后，下一次重算自然就对上了。
     * 顺序按目录名排（iOS 相簿就是这个序）；根目录（key 为空）天然排在最前，
     * 它是"直接扔在你选的那个文件夹里"的那一批。封面取这个目录里排在最前的一张，
     * 所以换排序维度时封面跟着换。
     */
    private fun buildAlbums() {
        val hidden = PhotoLibrary.hiddenDirs(this)
        val map = LinkedHashMap<String, MutableList<Photo>>()
        libraryPhotos.forEach { p -> map.getOrPut(p.dirKey) { ArrayList() }.add(p) }
        // 组的 key 就是真实目录的绝对路径：一层目录一张卡，导入进来的树也照这个拍平
        val rows = ArrayList<Array<Any?>>()
        map.forEach { (key, list) ->
            val dir = dirOfKey(key) ?: return@forEach
            // 移除过的目录：卡不摆（它的子目录是各自独立的卡，不跟着一起消失）
            if (PhotoLibrary.isHidden(dir, hidden)) return@forEach
            rows.add(
                arrayOf(key, list.first().dirName.ifEmpty { dir.name }, list.size, list.first())
            )
        }
        // 登记着的来源一张照片都没有也要有卡：显式导入的空文件夹、刚在弹窗里建好的那个
        val have = HashSet<String>()
        rows.forEach { have.add(it[0] as String) }
        rootDirs().forEach { dir ->
            val canon = canonOf(dir)
            if (!have.add(canon)) return@forEach
            if (PhotoLibrary.isHidden(dir, hidden)) return@forEach
            rows.add(arrayOf(canon, dir.name.ifEmpty { "未命名" }, 0, null))
        }
        // 拍平之后同名的会撞在一起（一堆 100MSDCF）：撞了就带上上级那一段
        val dup = HashMap<String, Int>()
        rows.forEach {
            val n = (it[1] as String).lowercase()
            dup[n] = (dup[n] ?: 0) + 1
        }
        val built = ArrayList<Album>(rows.size)
        rows.forEach { r ->
            val key = r[0] as String
            var name = r[1] as String
            if ((dup[name.lowercase()] ?: 0) > 1) {
                val parent = key.trimEnd('/').substringBeforeLast('/').substringAfterLast('/')
                if (parent.isNotEmpty()) name = "$parent/$name"
            }
            built.add(Album(key = key, name = name, count = r[2] as Int, cover = r[3] as Photo?))
        }
        built.sortWith(
            compareBy(String.CASE_INSENSITIVE_ORDER) { a: Album -> a.name }.thenBy { it.key }
        )
        albums = built
    }

    // ---------------------------------------------------------- 文件夹改名 / 隐藏

    /** 分组 key 就是真实目录的绝对路径：拍平之后每一层都是它自己的一张卡 */
    private fun dirOfKey(key: String): File? =
        if (key.startsWith("/")) File(key) else null

    /** 一张卡背后的真实目录：来源根、子目录、导入的整棵树都走同一个出口 */
    private fun albumDirOf(a: Album): File? = dirOfKey(a.key)

    /** 登记着的来源目录（主树 + 单独导入的那些） */
    private fun rootDirs(): List<File> {
        val out = ArrayList<File>()
        tree?.let { PhotoLibrary.dirOfTree(it) }?.let { out.add(it) }
        extraTrees.forEach { PhotoLibrary.dirOfTree(it)?.let { d -> out.add(d) } }
        return out
    }

    /** 只有存储本身（/storage/emulated/0）改不了：它上面没有父目录，系统也不许改 */
    private fun isStorageRoot(dir: File): Boolean {
        if (dir.parentFile == null) return true
        val primary = runCatching {
            android.os.Environment.getExternalStorageDirectory().canonicalPath
        }.getOrNull()?.trimEnd('/')
        return primary != null && canonOf(dir) == primary
    }

    /** 绝对路径 → 收藏键那段"卷:相对路径"（和 Favorites.pathKey 同一套算法） */
    private fun volumeKey(canon: String): String {
        val primary = runCatching {
            android.os.Environment.getExternalStorageDirectory().canonicalPath
        }.getOrNull()?.trimEnd('/')
        if (primary != null && canon.startsWith("$primary/")) return canon.removePrefix("$primary/")
        if (canon.startsWith("/storage/")) {
            val rest = canon.removePrefix("/storage/")
            val slash = rest.indexOf('/')
            if (slash > 0) return "${rest.substring(0, slash)}:${rest.substring(slash + 1)}"
        }
        return canon
    }

    private fun askRename(a: Album) {
        // 来源根也能改：改完由 migratePath 把 last_tree / extra_trees 的 URI 一起换掉
        val dir = albumDirOf(a)
        if (dir == null || isStorageRoot(dir)) {
            Toast.makeText(this, "存储根目录不可重命名", Toast.LENGTH_SHORT).show()
            return
        }
        pendingAlbum = a
        renameSheet.open(a.name)
    }

    private fun commitRename(a: Album, name: String) {
        val dir = albumDirOf(a) ?: return
        val clean = name.trim()
        if (clean.isEmpty()) return
        if (clean == dir.name) return
        if (clean.contains('/') || clean.contains('\u0000')) {
            Toast.makeText(this, "名称不能包含“/”", Toast.LENGTH_SHORT).show()
            return
        }
        val target = File(dir.parentFile ?: dir, clean)
        if (target.exists()) {
            Toast.makeText(this, "名称已存在", Toast.LENGTH_SHORT).show()
            return
        }
        val oldCanon = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath).trimEnd('/')
        if (!runCatching { dir.renameTo(target) }.getOrDefault(false)) {
            Toast.makeText(this, "无法重命名", Toast.LENGTH_SHORT).show()
            return
        }
        val newCanon = runCatching { target.canonicalPath }.getOrDefault(target.absolutePath).trimEnd('/')
        migratePath(oldCanon, newCanon)
        rescanAfterAlbumChange()
    }

    /**
     * 目录换了位置（改名）：所有按路径记账的东西一起搬过去。
     *
     * 收藏、最近删除、隐藏名单都存的是路径，不改就会"照片全丢、回收站也认不回原处"。
     */
    /**
     * tree URI 对应的真实路径，**不看目录还在不在**。
     *
     * 改名/搬家刚做完的那一瞬间，旧路径已经不存在了，dirOfTree 会拿 isDirectory 判死、
     * 返回 null，于是"根自己就是被改的那个"永远匹配不上。这里直接从 documentId 拼路径。
     */
    private fun canonOfTreeUri(t: Uri): String? {
        val id = runCatching {
            android.provider.DocumentsContract.getTreeDocumentId(t)
        }.getOrNull() ?: return null
        val vol = id.substringBefore(':', "")
        val rel = id.substringAfter(':', "")
        val primary = runCatching {
            android.os.Environment.getExternalStorageDirectory().canonicalPath
        }.getOrNull()?.trimEnd('/')
        val dir = when {
            rel.isEmpty() -> if (vol == "primary") File(primary ?: return null) else File("/storage/$vol")
            vol == "primary" -> File(primary ?: return null, rel)
            else -> File("/storage/$vol/$rel")
        }
        return runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath).trimEnd('/')
    }

    private fun migratePath(oldCanon: String, newCanon: String) {
        // 扫盘根就在改的这个目录里面（含根自己）：last_tree 跟着换
        val lastTree = prefs.getString(KEY_TREE, null)
        if (lastTree != null) {
            val rootCanon = runCatching { Uri.parse(lastTree) }.getOrNull()?.let { canonOfTreeUri(it) }
            if (rootCanon != null && (rootCanon == oldCanon || rootCanon.startsWith(oldCanon + "/"))) {
                val moved = File(newCanon + rootCanon.removePrefix(oldCanon))
                treeUriOf(moved)?.let {
                    prefs.edit().putString(KEY_TREE, it.toString()).apply()
                    // 换了 id 的 tree 授权是新的：顺手再要一次，拿不到也不影响真实目录扫描
                    runCatching {
                        contentResolver.takePersistableUriPermission(
                            it, Intent.FLAG_GRANT_READ_URI_PERMISSION
                        )
                    }
                    tree = it
                }
            }
        }
        // 额外导入的来源同理：URI 里的目录段换掉
        var extraChanged = false
        val newExtras = extraTrees.map { u ->
            val canon = canonOfTreeUri(u)
            if (canon != null && (canon == oldCanon || canon.startsWith(oldCanon + "/"))) {
                treeUriOf(File(newCanon + canon.removePrefix(oldCanon)))?.let { extraChanged = true; it } ?: u
            } else u
        }
        if (extraChanged) {
            extraTrees.clear()
            extraTrees.addAll(newExtras)
            saveExtraTrees()
        }
        // 收藏键是"卷:相对路径"，按同一个前缀替换
        Favorites.remapPrefix(volumeKey(oldCanon), volumeKey(newCanon))
        Trash.remapOrigPaths(oldCanon, newCanon)
        // 隐藏名单
        val hidden = PhotoLibrary.hiddenDirs(this)
        val movedHidden = hidden.map { h ->
            if (h == oldCanon || h.startsWith(oldCanon + "/")) newCanon + h.removePrefix(oldCanon) else h
        }
        if (movedHidden.toSet() != hidden) PhotoLibrary.setHiddenDirs(this, movedHidden.toSet())
    }

    /**
     * 「打开文件所在位置」：交给系统文件管理器，定位到这个文件夹。
     *
     * 只给外部存储的文档 URI（file:// 在 targetSdk 34 上直接抛异常）。
     * 各家的文件管理器登记的 type 不一样，所以按几种常见写法依次试，
     * 一个都接不住就明确说一声，别点完没反应。
     */
    private fun revealInFiles(a: Album) {
        val dir = albumDirOf(a)
        val docId = dir?.let { documentIdOf(it) }
        if (docId == null) {
            Toast.makeText(this, "无法打开文件管理器", Toast.LENGTH_SHORT).show()
            return
        }
        val uri = runCatching {
            android.provider.DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents", docId
            )
        }.getOrNull()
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

    /** 「移除文件夹」先弹一张确认卡：会连图库里的照片一起收起来，说清楚再动手 */
    private fun askRemove(a: Album) {
        pendingAlbum = a
        removeSheet.titleText = "从图库中移除“${a.name}”？"
        removeSheet.bodyText = if (a.count > 0) {
            "照片将从图库中隐藏，文件不会被删除。"
        } else {
            "文件不会被删除。"
        }
        removeSheet.open(findViewById(R.id.root) as ViewGroup)
    }

    /**
     * 移除文件夹：这张卡不摆了，这个目录自己的照片也从图库 / 收藏里收起来（文件原地不动）。
     *
     * 只认这一个目录、不含子目录 —— 所以把一棵树的根移除掉，它下面那些子文件夹的卡
     * 会自然留下，等于各自变成了独立的根。来源登记照旧保留：不然连子目录的照片一起扫不到了。
     */
    private fun hideAlbum(a: Album) {
        val dir = albumDirOf(a) ?: return
        val canon = canonOf(dir)
        val hidden = PhotoLibrary.hiddenDirs(this).toMutableSet()
        hidden.add(canon)
        PhotoLibrary.setHiddenDirs(this, hidden)
        if (albumOpen && albumKey == a.key) closeAlbum()
        recomputeLibrary()
        applyCurrent(keepScroll = true)
    }

    /** 改完名 / 删完目录：回磁盘重扫，别去猜缓存 */
    private fun rescanAfterAlbumChange() {
        val t = tree ?: return
        showBusy("正在更新…")
        val roots = rootUris(t)
        Thread {
            val list = rebuildIndexed(t, roots)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                hideBusy()
                applyList(list, t)
            }
        }.start()
    }

    /**
     * 当前 tab 该看到的那一份。三页都从"已经排好序的清单"里投影出来，谁也不另立顺序：
     * 图库 = 全量；精选集 = 全量里被收藏的那几张；最近删除 = 回收站索引，按删除时刻倒序。
     */
    private fun currentList(): List<Photo> = when (tab) {
        1 -> libraryPhotos.filter { Favorites.isFav(it.uri.toString()) }
        2 -> {
            val media = MediaCategory.ofKey(albumKey)
            if (media != null) libraryPhotos.filter { mediaCategoryOf(it) == media }
            else libraryPhotos.filter { it.dirKey == albumKey }
        }
        3 -> trashPhotos()
        else -> libraryPhotos
    }

    /**
     * 回收站索引 → 网格照片。
     *
     * 比例必须和图库走同一套算法（`PhotoLibrary.aspectOf`：读 HEIF 头里的宽高 + 旋转位），
     * 不能偷懒写 1f —— 原比例布局下格子就是按这个值排的，写错整页都是方格子。
     * probe 一次的结果按 id 缓存，切页来回不会反复开文件。
     */
    private val trashAspect = HashMap<String, Float>()

    /** 媒体类型三类互不重叠：实况照片 / 视频 / 其余静态图片 */
    private fun mediaCategoryOf(p: Photo): MediaCategory = when {
        p.isVideo -> MediaCategory.VIDEO
        p.motionPath.isNotEmpty() -> MediaCategory.LIVE
        else -> MediaCategory.IMAGE
    }

    /** 「媒体类型」那一组的三张卡：跨全部目录按当前排序取封面，跟着图库刷新自动重算 */
    private fun mediaAlbums(): List<Album> = MediaCategory.values().map { cat ->
        val list = libraryPhotos.filter { mediaCategoryOf(it) == cat }
        Album(key = cat.key, name = cat.label, count = list.size, cover = list.firstOrNull(), media = cat)
    }

    private fun trashPhotos(): List<Photo> = trashEntries.mapNotNull { e ->
        val f = Trash.fileOf(e) ?: return@mapNotNull null
        val uri = Uri.fromFile(f)
        val video = PhotoLibrary.isVideoName(e.name)
        Photo(
            uri = uri,
            name = e.name,
            aspect = trashAspect.getOrPut(e.id) { PhotoLibrary.aspectOf(this, uri) },
            addedAt = e.deletedAt,
            addedSrc = ADDED_SRC_NONE,
            isVideo = video,
            motionPath = if (video) "" else (Trash.motionFileOf(e)?.absolutePath ?: ""),
            durationMs = if (video) com.heifviewer.ui.viewer.VideoMeta.duration(uri) else 0L
        )
    }

    private fun applyCurrent(keepScroll: Boolean) {
        // 回收站每次进这一页都重读索引：30 天过期、或刚从查看器退回来，清单都可能变了
        if (tab == 3) {
            Trash.refresh()
            trashEntries = Trash.list()
            trashAspect.clear()
        }
        // 「精选集」停在相簿列表时，网格让位给卡片页（这一页没有"照片清单"可挑）
        val listPage = tab == 2 && !albumOpen
        photos = if (listPage) emptyList() else currentList()
        // 收藏角标要读一次存储，不能每格去读；这里一次性把快照灌给网格
        grid.favUris = Favorites.keys()
        // 图库底排铺满；收藏 / 精选集 / 最近删除 只有几张，不能那样摆（唯一一张会贴到最右边）
        grid.flushBottomRow = tab == 0
        grid.setPhotos(photos, keepScroll = keepScroll)
        if (listPage) {
            // 最末那组「最近删除」：张数 + 最新一张当封面（空回收站就只画一枚垃圾桶）
            val entries = Trash.list()
            val latest = entries.maxByOrNull { it.deletedAt }
            val cover = latest?.let { e ->
                Trash.fileOf(e)?.let { f -> Photo(uri = Uri.fromFile(f), name = e.name) }
            }
            albumsView.setAlbums(albums, entries.size, cover, keepScroll, media = mediaAlbums())
        }
        setPanel(listPage)
        updateEmpty()
        updateSubtitle()
    }

    /**
     * 露哪一块：true = 相簿卡片页，false = 网格。
     *
     * 两块视图同尺寸叠着，切换只换可见性 —— 网格的列数、格宽、滚动位置一概不动，
     * 从相簿退回图库时还是原来那个样子。顶栏 / 底部胶囊的玻璃跟着换背板，
     * 否则它们会一直透出已经看不见的那一层。
     */
    private fun setPanel(albumsOn: Boolean) {
        albumsView.visibility = if (albumsOn) View.VISIBLE else View.GONE
        grid.visibility = if (albumsOn) View.GONE else View.VISIBLE
        val behind: View = if (albumsOn) albumsView else grid
        topbar.attach(behind)
        modeBar.attach(behind)
        refreshBars()
    }

    /** 背板换帧：顶栏和底部胶囊都跟着重录 */
    private fun refreshBars() {
        topbar.onBehindRedrawn()
        modeBar.onBehindRedrawn()
    }

    /** 现在露着的是哪一块（交叉淡化的旧帧就是它） */
    private fun currentPanel(): View = if (albumsView.visibility == View.VISIBLE) albumsView else grid

    /**
     * 最近删除那行统计：N 个项目 · X MB · 30 天后自动清理。
     *
     * 这行出现时顶栏会高出一行，两件后续都得跟上，否则切 tab 会看到：
     * ① 大标题被整块推上去半行（三页标题不在同一条基线）；
     * ② 网格第一排钻进玻璃底下（留白是按旧栏高算的）。
     */
    private fun updateSubtitle() {
        if (!::subtitle.isInitialized) return
        // 顶部那行"N 个项目 · X MB · 30 天后自动清理"不要了：最近删除的标题栏只留大标题
        subtitle.visibility = View.GONE
        // 栏高出这一行之后，网格第一排的留白得重算（否则照片会钻到玻璃底下）
        findViewById<View>(R.id.topbar).post { syncGridTop() }
    }

    /**
     * 菜单栏里所有"变了的东西"都走同一套交叉淡化：两头都用 smoothstep 软进软出。
     *
     *   0 – 300ms：旧的一层 100% → 0%（这一刻新的一层还是全透明，屏上只剩在退的旧的）；
     *  75 – 375ms：新的一层 0 → 100%，捡着旧层退干净的位置接上来。
     *
     * 旧的先起跑、新的晚 75ms 进场：任何一帧都不会出现"两层各一半叠在一起"的糊；
     * 没有位移、没有缩放，整个顶栏就是"原地化一下"。
     */
    private val smooth = android.animation.TimeInterpolator { t -> t * t * (3f - 2f * t) }
    private val swapInMs = 220L
    /** 新的一层晚 75ms 才起跑：先让旧的那层退，避免两层同时半透明叠糊 */
    private val swapInDelayMs = 50L
    private val swapOutDelayMs = 0L
    private val swapOutMs = 220L

    /** 新的一层淡进来（75–375ms） */
    private fun fadeIn(v: View, to: Float = 1f, end: (() -> Unit)? = null) {
        v.animate().cancel()
        // 别带着上一轮的按压倍率淡进来：缩放归位，淡入只负责透明度
        v.scaleX = 1f
        v.scaleY = 1f
        v.visibility = View.VISIBLE
        v.alpha = 0f
        v.animate().alpha(to)
            .setStartDelay(swapInDelayMs)
            .setDuration(swapInMs).setInterpolator(smooth)
            .withEndAction { end?.invoke() }.start()
    }

    /** 旧的一层淡出去（0–300ms），完了收成 INVISIBLE，别在下面透出一半 */
    private fun fadeOut(v: View, gone: Boolean = false, end: (() -> Unit)? = null) {
        v.animate().cancel()
        v.animate().alpha(0f).setStartDelay(swapOutDelayMs).setDuration(swapOutMs)
            .setInterpolator(smooth)
            .withEndAction {
                v.visibility = if (gone) View.GONE else View.INVISIBLE
                v.alpha = 0f
                end?.invoke()
            }.start()
    }

    /**
     * 标题交叉淡化：旧字留在原位淡出，新字写进另一层淡入。
     * 三页来回切、进出多选、选中张数变化都用这一套。
     */
    private fun crossfadeTitle(apply: () -> Unit) {
        val old = titleTarget
        val new = if (old === titleA) titleB else titleA
        new.animate().cancel()
        old.animate().cancel()
        titleTarget = new
        new.visibility = View.VISIBLE
        new.alpha = 0f
        apply()                       // 写进新那层
        new.animate().alpha(1f).setStartDelay(swapInDelayMs).setDuration(swapInMs)
            .setInterpolator(smooth).start()
        old.animate().alpha(0f).setStartDelay(swapOutDelayMs).setDuration(swapOutMs)
            .setInterpolator(smooth)
            .withEndAction {
                old.alpha = 0f
                old.visibility = View.INVISIBLE
            }.start()
    }

    /** 标题：图库 / 收藏 / 精选集 / 最近删除 统一用同一套正体粗字（不斜） */
    private fun titleIdle() {
        val t = titleTarget
        when (tab) {
            0 -> {
                t.text = "图库"
                plainTitle(t)
            }
            1 -> {
                t.text = "收藏"
                plainTitle(t)
            }
            2 -> {
                t.text = if (albumOpen) albumName() else "精选集"
                plainTitle(t)
            }
            else -> {
                t.text = "最近删除"
                plainTitle(t)
            }
        }
        updateSubtitle()
        updateChrome()
    }

    /** 进到相簿里之后标题用的名字；相簿被删光了就退回扫盘根目录的名字 */
    private fun albumName(): String =
        MediaCategory.ofKey(albumKey)?.label
            ?: albums.firstOrNull { it.key == albumKey }?.name
            ?: tree?.let { PhotoLibrary.folderLabel(it).substringAfterLast('/') }
            ?: "精选集"

    private fun plainTitle(t: TextView) {
        t.typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
        t.letterSpacing = 0f
    }

    /**
     * 空态四套：图库没照片 = 请选文件夹；收藏 = 去查看器点爱心；
     * 精选集 = 还没有文件夹（或这个文件夹已经空了）；最近删除 = 这里本来就该空。
     */
    private fun updateEmpty() {
        // 空态一变，「选择」在不在、设置贴不贴边就得跟着变
        syncSelectState()
        val noPhotos = when (tab) {
            1 -> photos.isEmpty()
            3 -> photos.isEmpty()
            // 精选集列表页末尾永远有一颗「＋」，所以这一页不存在"空"
            2 -> albumOpen && photos.isEmpty()
            // 全被移除掉也算空：raw 还在，但用户眼前确实没东西了
            else -> libraryPhotos.isEmpty()
        }
        val pickBtn = findViewById<TextView>(R.id.pick)
        // 已选定文件夹正在扫描：空态位置换成转圈 + 「正在载入…」，不显示"没有照片"
        if (loading && tab == 0) {
            empty.visibility = View.VISIBLE
            emptyIcon.visibility = View.GONE
            emptySpinner.visibility = View.VISIBLE
            hint.text = "正在载入…"
            hint.setOnClickListener(null)
            pickBtn.visibility = View.GONE
            return
        }
        emptyIcon.visibility = View.VISIBLE
        emptySpinner.visibility = View.GONE
        empty.visibility = if (noPhotos) View.VISIBLE else View.GONE
        val openMedia = if (tab == 2 && albumOpen) MediaCategory.ofKey(albumKey) else null
        emptyIcon.setImageResource(
            when {
                openMedia != null -> when (openMedia) {
                    MediaCategory.LIVE -> R.drawable.ic_livephoto_light
                    MediaCategory.VIDEO -> R.drawable.ic_video_sf
                    MediaCategory.IMAGE -> R.drawable.ic_photo_sf
                }
                tab == 1 -> R.drawable.ic_heart_tab
                tab == 3 -> R.drawable.ic_trash_line
                tab == 2 -> R.drawable.ic_tab_collection_sf
                else -> R.drawable.ic_folder_line
            }
        )
        emptyIcon.setColorFilter(Theme.palette.icon)
        // 「选择」跟着内容走：空着就没什么可选 —— 但不是把它藏掉，而是留在原位置灰、点不动
        syncSelectState()
        when (tab) {
            1 -> {
                hint.text = favEmpty
                pickBtn.visibility = View.GONE
                // 精选集的空态不该保留"点这里重试"的监听（那颗按钮属于图库的加载态）
                hint.setOnClickListener(null)
            }
            2 -> {
                hint.text = if (albumOpen) {
                    when (MediaCategory.ofKey(albumKey)) {
                        MediaCategory.LIVE -> "没有实况照片"
                        MediaCategory.VIDEO -> "没有视频"
                        MediaCategory.IMAGE -> "没有图片"
                        null -> "此文件夹中没有照片"
                    }
                } else {
                    "没有文件夹\n在图库中选择一个包含 .HIF 的文件夹"
                }
                pickBtn.visibility = View.GONE
                hint.setOnClickListener(null)
            }
            3 -> {
                hint.text = "没有最近删除的项目\n删除的照片会在这里保留 ${Trash.KEEP_DAYS} 天。"
                pickBtn.visibility = View.GONE
                hint.setOnClickListener(null)
            }
            else -> {
                hint.text = "此文件夹中没有支持的照片\n${tree?.let { PhotoLibrary.folderLabel(it) } ?: ""}"
                pickBtn.visibility = if (libraryPhotos.isEmpty()) View.VISIBLE else View.GONE
            }
        }
    }

    /**
     * 切换底部三段（图库 / 收藏 / 精选集）＋ 最近删除那一页。
     *
     * 换的是同一块网格的列表（精选集列表页换成卡片页）：不重建布局，所以列数、格宽、圆角、缓动都不重走。
     * 每页各自记住自己的像素位置，切回来还在原处。
     * 内容用一张旧帧淡出来代替"硬换"：先把眼前这块拍下来，换完内容再让旧帧 200ms 淡下去。
     */
    private fun switchTab(to: Int) {
        if (to == tab || to !in 0..3) return
        if (selecting) exitSelection()
        // 从相簿里切走：回到相簿列表那一层，下次进来还是"一排文件夹"
        if (albumOpen && to != 2) {
            albumOpen = false
            albumKey = ""
        }
        val scrolls = tabScrolls
        scrolls[tab] = if (tab == 2 && !albumOpen) albumsView.scrollTop() else grid.scrollTop()
        val out = currentPanel()
        tab = to
        // 标题 / 副标题先换掉，再换内容：玻璃栏不该跟着那层旧帧一起淡
        titleIdle()
        syncGridTop()
        crossfadePanel(out) {
            applyCurrent(keepScroll = false)
            if (to == 2 && !albumOpen) albumsView.restoreScrollTop(scrolls[to])
            else grid.restoreScrollTop(scrolls[to])
        }
        // 停在最近删除时，底栏三段全灭、选中片淡掉（它已经不在底栏上了）
        modeBar.setSelected(if (to == 3) -1 else to, animate = true)
    }

    /** 每个 tab 各自记住的滚动位置（内容像素）：图库 / 收藏 / 精选集 / 最近删除 */
    private val tabScrolls = floatArrayOf(0f, 0f, 0f, 0f)

    /**
     * 点开一张相簿：卡片页退场，网格换成这个目录的照片，标题换成目录名，左边亮出返回箭头。
     *
     * 和切 tab 走同一套旧帧淡出 —— 从"一排文件夹"到"这个文件夹里的照片"是同一次交叉淡化，
     * 不是先白一下再出照片。
     */
    private fun openAlbum(a: Album) {
        if (selecting) exitSelection()
        albumOpen = true
        albumKey = a.key
        albumListScroll = albumsView.scrollTop()
        fadeTitleTo(a.name)
        updateChrome()
        crossfadePanel(albumsView) { applyCurrent(keepScroll = false) }
    }

    /** 相簿里的返回：回到那一排文件夹，位置还是刚才离开的地方 */
    private fun closeAlbum() {
        if (!albumOpen) return
        if (selecting) exitSelection()
        albumOpen = false
        albumKey = ""
        fadeTitleTo("精选集")
        updateChrome()
        crossfadePanel(grid) {
            applyCurrent(keepScroll = false)
            albumsView.restoreScrollTop(albumListScroll)
        }
    }

    /** 最近删除的返回：它现在是精选集最末那一组，退回精选集列表（位置还是刚才离开的地方） */
    private fun backToCollections() {
        if (tab != 3) return
        switchTab(2)
    }

    /** 相簿列表的滚动位置：进相簿再退回来要落在原处 */
    private var albumListScroll = 0f

    /** 只换标题文字（交叉淡化），不动其余 chrome */
    private fun fadeTitleTo(name: String) {
        crossfadeTitle {
            val t = titleTarget
            t.text = name
            plainTitle(t)
        }
    }

    /**
     * 盖住「眼前这一块」的一层旧帧：切页 / 进相簿时不想要"整屏一闪"，
     * 所以不动标题栏、不动胶囊，只把面板这一块拍下来、换完内容再淡掉。
     *
     * 旧帧插在两块面板之上、其余浮层之下：顶栏玻璃、底部胶囊都还对得上。
     */
    private fun crossfadePanel(out: View, swap: () -> Unit) {
        val root = findViewById<ViewGroup>(R.id.root)
        val w = out.width
        val h = out.height
        val snap: android.graphics.Bitmap? =
            if (w > 0 && h > 0) runCatching {
                android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
            }.getOrNull() else null
        snap?.let { runCatching { android.graphics.Canvas(it).also { c -> out.draw(c) } } }

        swap()

        if (snap == null) return
        val overlay = android.widget.ImageView(this).apply {
            setImageBitmap(snap)
            layoutParams = android.widget.FrameLayout.LayoutParams(w, h).apply {
                leftMargin = out.left
                topMargin = out.top
            }
            alpha = 1f
            isClickable = false
        }
        // 插在两块面板里最上面那块之上：否则会压在另一块不透明的背板底下，看不见淡出
        val top = maxOf(root.indexOfChild(grid), root.indexOfChild(albumsView))
        root.addView(overlay, if (top >= 0) top + 1 else root.childCount)
        overlay.animate().alpha(0f).setDuration(200)
            .setInterpolator(Curves.Soft)
            .withEndAction {
                root.removeView(overlay)
                snap.recycle()
            }.start()
    }

    private fun requestAllFiles() {
        if (awaitingAllFiles || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        awaitingAllFiles = true
        Toast.makeText(this, "需要开启“所有文件访问”权限", Toast.LENGTH_LONG).show()
        runCatching {
            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
        }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
        }
    }

    private fun showFolderInfo() {
        val t = tree ?: return pickFolder()
        // 毛玻璃背板在弹窗出现之前抓：抓的是相册画面，且把设置面板排除在外
        // （否则面板正在收起的残影会被拍进玻璃里）
        val frost = (findViewById<ViewGroup?>(R.id.root))?.let {
            Frost.backdrop(it, listOfNotNull(panel, settingsScrim))
        }
        if (panel.isOpen()) closePanel()
        val dlg = FolderDialog(
            this, PhotoLibrary.folderLabel(t), photos.size, frost,
            onReload = { reloadFolder() },
            onPick = { pickFolder() }
        )
        dlg.onClosed = { if (folderDialog === dlg) folderDialog = null }
        folderDialog = dlg
        dlg.show()
    }

    // ------------------------------------------------------------------ 设置面板

    private fun togglePanel() {
        if (panel.isOpen()) closePanel() else openPanel()
    }

    private fun openPanel() {
        // 菜单要从这颗齿轮里"长"出来：把按钮矩形换算到 root 坐标交给面板当展开锚点。
        // 按钮躺在 GlassBar 的容器里，直接读 x/y 是父容器坐标，必须用"窗口坐标相减"来换。
        val anchor = android.graphics.RectF()
        if (settingsBtn.width > 0) {
            val a = IntArray(2)
            val b = IntArray(2)
            settingsBtn.getLocationInWindow(a)
            findViewById<View>(R.id.root).getLocationInWindow(b)
            val x = (a[0] - b[0]).toFloat()
            val y = (a[1] - b[1]).toFloat()
            anchor.set(x, y, x + settingsBtn.width, y + settingsBtn.height)
        }
        panel.setTopOffset(findViewById<View>(R.id.topbar).bottom + dp(6f))
        panel.setAnchor(anchor)
        // 先让面板抓干净背板（此时遮罩必须不可见，否则拍进玻璃会发灰、完全不像毛玻璃），
        // 再把遮罩静止显示出来；遮罩仍不做整屏 alpha 动画，避免每帧重绘顶栏玻璃
        settingsScrim.animate().cancel()
        settingsScrim.visibility = View.GONE
        panel.open()
        settingsScrim.visibility = View.VISIBLE
        settingsScrim.alpha = Theme.palette.scrim / 255f
        // 放在 open() 之后：open() 会清掉换肤期间的"先别动"锁，
        // 这时再来对齐选中态才是最终生效的那一次
        panel.setState(thumbMode, sortField, newestAtTop, Theme.appearance, tabAlign)
        refreshUpdateHint()
    }

    private fun closePanel() {
        panel.close()
        if (settingsScrim.visibility == View.VISIBLE) {
            settingsScrim.animate().cancel()
            settingsScrim.postDelayed({
                if (!panel.isOpen()) settingsScrim.visibility = View.GONE
            }, 180L)
        }
    }

    /** 赞赏作者：面板先收，再把收款码卡弹出来（等面板 170ms 收起完，背板才干净） */
    private fun openDonateSheet() {
        val wasOpen = panel.isOpen()
        if (wasOpen) closePanel()
        val root = findViewById<ViewGroup>(R.id.root)
        root.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            if (!::donateSheet.isInitialized || donateSheet.isOpen()) return@postDelayed
            donateSheet.open(root)
        }, if (wasOpen) 190L else 0L)
    }

    /** 私信反馈问题：直接用系统浏览器打开作者小红书链接，不再直接拉起小红书 App */
    private fun openXhsProfile() {
        val uri = Uri.parse(DonateSheet.XHS_URL)
        // 解析系统默认浏览器包名，避免 xhslink 被小红书 App 的 App Links 接管
        val browserPkg = runCatching {
            val probe = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_BROWSER)
            packageManager.resolveActivity(probe, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo?.packageName
        }.getOrNull()
        val external = Intent(Intent.ACTION_VIEW, uri).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            if (!browserPkg.isNullOrBlank()) setPackage(browserPkg)
        }
        val opened = runCatching { startActivity(external); true }.getOrElse {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)); true }.getOrDefault(false)
        }
        if (!opened) {
            Toast.makeText(this, "无法打开浏览器", Toast.LENGTH_SHORT).show()
        }
    }

    /** 设置面板入口静默检查一次更新：有新版就在「检查更新」右侧换版本号并亮红点 */
    private fun refreshUpdateHint() {
        val installed = UpdateCenter.installedVersion(this)
        panel.setUpdateState(installed.versionName, false)
        Thread {
            runCatching { UpdateCenter.fetchManifest(this) }.onSuccess { m ->
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && m.versionCode > installed.versionCode) {
                        panel.setUpdateState(m.versionName, true)
                    }
                }
            }
        }.apply { isDaemon = true }.start()
    }

    // ------------------------------------------------------------------ 检查更新

    /** 检查更新：面板先收，再弹出更新卡（等面板 170ms 收起完，背板才干净） */
    private fun openUpdateSheet() {
        val wasOpen = panel.isOpen()
        if (wasOpen) closePanel()
        val root = findViewById<ViewGroup>(R.id.root)
        root.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            if (!::updateSheet.isInitialized || updateSheet.isOpen()) return@postDelayed
            updateSheet.open(root)
        }, if (wasOpen) 190L else 0L)
    }

    /** 百度网盘备用入口：交给系统浏览器 / 网盘 App 打开，由用户手动下载 */
    private fun openDownloadUrl(url: String) {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure {
            Toast.makeText(this, "无法打开下载链接", Toast.LENGTH_SHORT).show()
        }
    }

    /** APK 已下载并校验通过：有权限就直接调起系统安装器，没有就先去授权 */
    private fun onUpdateReady(file: File) {
        pendingUpdateApk = file
        if (canInstallUnknownApps()) {
            updateSheet.closeQuietly()
            installUpdateApk(file)
        } else {
            updateSheet.showNeedPermission()
        }
    }

    private fun canInstallUnknownApps(): Boolean =
        runCatching { packageManager.canRequestPackageInstalls() }.getOrDefault(false)

    /** 跳到本应用的“安装未知应用”授权页；返回后 onResume 自动续上安装 */
    private fun requestInstallPermission() {
        if (pendingUpdateApk == null) return
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:$packageName")
        )
        runCatching {
            awaitingInstallPermission = true
            startActivity(intent)
        }.onFailure {
            awaitingInstallPermission = false
            // 个别 ROM 没有这个二级页：退回应用详情页，让用户手动找“安装未知应用”
            val fallback = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName")
            )
            runCatching {
                awaitingInstallPermission = true
                startActivity(fallback)
            }.onFailure {
                awaitingInstallPermission = false
                Toast.makeText(this, "无法打开安装权限设置", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** 走已有的只读 ContentProvider 把缓存目录里的 APK 交给系统安装器；安装仍需用户点确认 */
    private fun installUpdateApk(file: File) {
        if (!file.isFile) {
            Toast.makeText(this, "安装包已不存在，请重新下载", Toast.LENGTH_SHORT).show()
            return
        }
        val uri = Uri.Builder()
            .scheme("content")
            .authority("com.heifviewer.share")
            .path("f")
            .appendQueryParameter("p", file.absolutePath)
            .build()
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = android.content.ClipData.newUri(contentResolver, "HEIF PRO 更新包", uri)
        }
        runCatching {
            startActivity(intent)
            pendingUpdateApk = null
            awaitingInstallPermission = false
        }.onFailure {
            Toast.makeText(this, "无法打开系统安装器", Toast.LENGTH_SHORT).show()
        }
    }

    /** 底栏对齐：靠左 / 居中 / 靠右 三档都留着，认不出来的值默认居中 */
    private fun normalizeAlign(a: Int): Int = when (a) {
        ModeSwitchBar.START, ModeSwitchBar.END -> a
        else -> ModeSwitchBar.CENTER
    }

    // ------------------------------------------------------------------ 多选

    /**
     * 多选态底部的两颗圆钮：图标按钮，但壳用的是 [GlassButton] ——
     * 和底栏回收站、查看器三颗同一套玻璃（真模糊 + 同一组染色），不再是 Chip.glass 那块不抓背板的半透明底。
     */
    private fun toolButton(icon: Int, onClick: () -> Unit) = GlassButton(this).apply {
        contentDescription = null
        iconTint(Theme.palette.icon)
        // 内收 10dp：48dp 的壳里留出 28dp 给图标，与底栏回收站那颗同尺寸
        setPadding(dp(10f).toInt(), dp(10f).toInt(), dp(10f).toInt(), dp(10f).toInt())
        bindBackdrop(grid)
        iconRes = icon
        setOnClickListener { onClick() }
    }

    /**
     * 胶囊里的一颗：只画图标，不带自己的壳 —— 壳统一由 [toolCapsule] 那颗胶囊提供。
     * 40dp 宽（24 图标 + 左右各 8），和查看器那颗胶囊里的三颗同一尺寸。
     */
    private fun toolIcon(icon: Int, onClick: () -> Unit) = android.widget.ImageButton(this).apply {
        contentDescription = null
        setBackgroundColor(android.graphics.Color.TRANSPARENT)
        setPadding(dp(8f).toInt(), 0, dp(8f).toInt(), 0)
        scaleType = android.widget.ImageView.ScaleType.CENTER
        setImageResource(icon)
        setColorFilter(Theme.palette.icon, android.graphics.PorterDuff.Mode.SRC_IN)
        setOnClickListener { onClick() }
    }

    /** 一颗工具钮"只淡内容"：带壳的淡内容层，胶囊里的淡图标本身（壳留在原地） */
    private fun toolContentAlpha(v: View, a: Float) {
        when (v) {
            is GlassButton -> v.contentAlpha = a
            else -> v.alpha = a
        }
    }

    private fun enterSelection(first: Int = -1) {
        if (selecting) return
        selecting = true
        crossEnterSelection()
        hideForSelection(modeBar, true)
        updateToolIcons()
        updateSubtitle()
        tools.animate().cancel()
        tools.visibility = View.VISIBLE
        tools.alpha = 0f
        tools.animate().alpha(1f).setDuration(180)
            .setInterpolator(Curves.Decel).start()
        updateChrome()
        // 标题那一层必须**先**交叉淡化换好，再让网格开始选择：
        // grid.beginSelection() 会立刻回调一次 updateSelection(fade = false)，
        // 那时旧的那层还在台上 —— 新字会被直接写进正在淡出的旧层，屏幕上是"啪"一下换字，
        // 淡化等于白做。先换层之后，这次回调只是往正在淡入的新层里补同一个字，看不出跳。
        updateSelection(0, fade = true)
        if (first < 0) grid.beginSelection() else grid.beginSelection(first)
    }

    private fun exitSelection() {
        if (!selecting) return
        selecting = false
        grid.endSelection()
        crossExitSelection()
        crossfadeTitle { titleIdle() }
        hideForSelection(modeBar, false)
        tools.animate().cancel()
        tools.animate().alpha(0f).setDuration(150)
            .withEndAction { if (!selecting) tools.visibility = View.GONE }.start()
    }

    /**
     * 进多选：三样东西原地交叉淡化，谁都不挪位置。
     *
     *   0 – 300ms：旧的「选择」从 100% 淡到 0%，设置那颗同时淡走（它让位给这三样）；
     *  75 – 375ms：「全选」+「✕」从 0 淡到 100%，等旧的退干净再补位。
     *
     * 全选 / ✕ 在淡入结束（300ms）前不吃点击，免得半透明的壳被误触。
     */
    private fun crossEnterSelection() {
        selectAllBtn.text = "全选"
        selectAllBtn.isEnabled = false
        closeSelBtn.isEnabled = false
        fadeIn(selectAllBtn)
        fadeIn(closeSelBtn) {
            if (selecting) {
                selectAllBtn.isEnabled = true
                closeSelBtn.isEnabled = true
            }
        }
        fadeOut(selectBtn)
        settingsBtn.animate().cancel()
        settingsBtn.isEnabled = false
        settingsBtn.animate().alpha(0f).setStartDelay(swapOutDelayMs).setDuration(swapOutMs)
            .setInterpolator(smooth).start()
    }

    /** 退出多选：反过来化一遍 —— 「选择」淡进来，「全选」+「✕」淡出去，设置淡回来 */
    private fun crossExitSelection() {
        val off = scanned && photos.isEmpty()
        selectBtn.isEnabled = !off
        fadeIn(selectBtn, if (off) 0.35f else 1f)
        fadeOut(selectAllBtn, gone = true)
        fadeOut(closeSelBtn, gone = true) {
            if (!selecting) selectAllBtn.isEnabled = false
        }
        settingsBtn.animate().cancel()
        settingsBtn.isEnabled = true
        fadeIn(settingsBtn)
    }

    /**
     * 顶栏随页 / 随状态换脸。
     *
     * 文件夹只属于图库页（精选集 / 最近删除 都是从清单里投影出来的，没有"换文件夹"这回事），
     * 多选态里也收掉 —— 那时候人是来挑照片的，不是来换目录的。
     */
    private fun updateChrome() {
        if (!::selectBtn.isInitialized) return
        syncSelectState()
        // 返回箭头出现在"进到下一层"的那两眼：相簿里、最近删除里。多选态先收掉
        showBack(!selecting && (albumOpen || tab == 3))
    }

    /**
     * 返回箭头的进出：180ms 淡，收起来时**彻底让位**（GONE，不是 INVISIBLE）。
     *
     * 它占了 36dp + 6dp 的槽位：留成 INVISIBLE 的话，没有返回按钮的页面（图库 / 收藏 /
     * 精选集列表）标题会平白右移 42dp，左边空一截。收成 GONE 之后标题自己
     * 贴回 16dp 那条边 —— 和进相簿时标题随箭头一起右移是对称的。
     */
    private fun showBack(show: Boolean) {
        if (!::backBtn.isInitialized) return
        backBtn.animate().cancel()
        if (show) {
            if (backBtn.visibility == View.VISIBLE && backBtn.alpha > 0.99f) return
            backBtn.visibility = View.VISIBLE
            backBtn.alpha = 0f
            backBtn.animate().alpha(1f).setDuration(180)
                .setInterpolator(Curves.Decel).start()
        } else {
            if (backBtn.visibility != View.VISIBLE) return
            backBtn.animate().alpha(0f).setDuration(160)
                .setInterpolator(Curves.Decel)
                .withEndAction { backBtn.visibility = View.GONE }.start()
        }
    }

    /**
     * 「选择」的可用状态：**任何一页空着**（图库没有照片、精选集没收藏、最近删除空回收站）
     * 时一颗都选不了 —— 那就把「选择」整颗收掉，别留一颗灰的占着位置；
     * 它一让开，设置自己贴到右边去（两颗中间那 70dp 的让位也跟着收）。
     */
    private fun syncSelectState() {
        if (!::selectBtn.isInitialized || selecting) return
        val off = scanned && photos.isEmpty()
        selectBtn.visibility = if (off) View.GONE else View.VISIBLE
        selectBtn.isEnabled = !off
        selectBtn.animate().cancel()
        selectBtn.alpha = 1f
        selectBtn.contentAlpha = 1f
        selectBtn.scaleX = 1f
        selectBtn.scaleY = 1f
        placeSettings(flushRight = off)
    }

    /**
     * 设置那颗的落位：有「选择」时让开 70dp（两颗并排），
     * 「选择」不在了就 marginEnd 归零，自己顶着右缘（和「选择」原本的右缘同一根线）。
     */
    private fun placeSettings(flushRight: Boolean) {
        if (!::settingsBtn.isInitialized) return
        val lp = settingsBtn.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        val want = if (flushRight) 0 else dpi(70f)
        if (lp.marginEnd != want) {
            lp.marginEnd = want
            settingsBtn.layoutParams = lp
        }
    }


    /** 底栏胶囊在多选态里让位，退回多选时再淡回来 */
    private fun hideForSelection(v: View, hide: Boolean) {
        v.animate().cancel()
        if (hide) {
            v.animate().alpha(0f).setDuration(160)
                .withEndAction { if (selecting) v.visibility = View.INVISIBLE }.start()
        } else {
            v.visibility = View.VISIBLE
            v.alpha = 0f
            v.animate().alpha(1f).setDuration(200)
                .setInterpolator(Curves.Decel).start()
        }
    }

    private fun updateSelection(n: Int, fade: Boolean = false) {
        if (!selecting) return
        val text = if (n > 0) "已选择 $n 项" else "选择照片"
        if (fade) {
            // 必须进到 apply 里再取 titleTarget：crossfadeTitle 会先换到新那一层，
            // 在外面提前取等于把新字写进了正在淡出的旧层（标题就会显示错）
            crossfadeTitle {
                val t = titleTarget
                t.text = text
                plainTitle(t)
            }
        } else {
            val t = titleTarget
            t.text = text
            plainTitle(t)
        }
        val on = n > 0
        listOf(toolShare, toolFavRound, toolFav, toolDelete).forEach {
            it.isEnabled = on
            // 只淡内容不淡壳：没有选中时玻璃壳还在原地，和顶栏"空页选择置灰"是同一种做法
            toolContentAlpha(it, if (on) 1f else 0.35f)
        }
        // 全选那颗的身份跟着"是不是已经全选"换：全选 = 实心勾，取消全选 = 空勾
        if (::selectAllBtn.isInitialized && selectAllBtn.visibility == View.VISIBLE) {
            val all = grid.allSelected()
            selectAllBtn.text = if (all) "取消全选" else "全选"
        }
        if (tab == 3) return
        // 爱心跟着"选中这批是不是都已经收藏了"变实心/空心
        val allFav = grid.selectedIndices().let { idx ->
            idx.isNotEmpty() && idx.all { i -> photos.getOrNull(i)?.let { Favorites.isFav(it.uri.toString()) } == true }
        }
        val heart = if (allFav) R.drawable.ic_heart_fill_light else R.drawable.ic_heart_light
        toolFavRound.iconRes = heart
        toolFav.setImageResource(heart)
    }

    /**
     * 多选底栏的排布：
     * - 普通页：左分享圆钮 ｜ 中间爱心圆钮居中 ｜ 右删除圆钮（左右贴边 16dp）
     * - 最近删除：和回收站查看器底栏同形同位置 —— 恢复胶囊 + 18dp + 删除圆钮，整组水平居中
     */
    private fun arrangeTools(trash: Boolean) {
        if (!::tools.isInitialized || !::toolCapsuleBox.isInitialized) return
        val side = dp(48f).toInt()
        tools.removeAllViews()
        toolShare.visibility = if (trash) View.GONE else View.VISIBLE
        if (trash) {
            tools.addView(View(this), android.widget.LinearLayout.LayoutParams(0, 1, 1f))
            tools.addView(
                toolCapsuleBox,
                android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(48f).toInt()
                )
            )
            tools.addView(View(this), android.widget.LinearLayout.LayoutParams(dp(18f).toInt(), 1))
            tools.addView(toolDelete, android.widget.LinearLayout.LayoutParams(side, side))
            tools.addView(View(this), android.widget.LinearLayout.LayoutParams(0, 1, 1f))
        } else {
            tools.addView(
                toolShare, android.widget.LinearLayout.LayoutParams(side, side)
                    .apply { marginStart = dp(16f).toInt() }
            )
            tools.addView(
                toolCapsuleBox,
                android.widget.LinearLayout.LayoutParams(0, side, 1f)
            )
            tools.addView(
                toolDelete, android.widget.LinearLayout.LayoutParams(side, side)
                    .apply { marginEnd = dp(16f).toInt() }
            )
        }
    }

    /**
     * 多选底栏换脸：
     * 图库 / 收藏 / 精选集 = 分享 ｜ 收藏 · 加入精选集 ｜ 删除；
     * 最近删除 = 恢复 · 彻底删除（分享和「加入精选集」整段收掉：回收站里的照片
     * 没有"分享出去"和"移到哪儿"这回事）。
     */
    private fun updateToolIcons() {
        if (!::toolFav.isInitialized) return
        val trash = tab == 3
        // 中间位换脸：普通页 = 圆形爱心钮；最近删除 = 恢复胶囊
        toolCapsuleBox.removeAllViews()
        if (trash) {
            toolCapsuleBox.addView(
                toolCapsule,
                android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(48f).toInt(),
                    android.view.Gravity.CENTER
                )
            )
            toolFav.setImageResource(R.drawable.ic_restore)
            toolDelete.iconRes = R.drawable.ic_trash_light
        } else {
            toolCapsuleBox.addView(
                toolFavRound,
                android.widget.FrameLayout.LayoutParams(
                    dp(48f).toInt(), dp(48f).toInt(),
                    android.view.Gravity.CENTER
                )
            )
            toolFavRound.iconRes = R.drawable.ic_heart_light
            toolDelete.iconRes = R.drawable.ic_trash_light
        }
        arrangeTools(trash)
        val icon = Theme.palette.icon
        toolFav.setColorFilter(icon, android.graphics.PorterDuff.Mode.SRC_IN)
        toolFavRound.iconTint(icon)
        toolShare.iconTint(icon)
        toolDelete.iconTint(icon)
    }

    /** 选中这批：五个动作都从这一份里取，顺序就是网格顺序 */
    private fun pickedPhotos(): List<Photo> = grid.selectedIndices().mapNotNull { photos.getOrNull(it) }

    /**
     * 分享选中的照片：走系统分享面板，和查看器那颗分享钮同一套做法 ——
     * `file://` 换成自己那条只读 ContentProvider，读权限当场授给接收方，不搬文件。
     * 一张是 ACTION_SEND，多张是 ACTION_SEND_MULTIPLE，ClipData 里每条都带上，
     * 有的接收方只认 clipData。
     */
    private fun onToolShare() {
        if (pickedPhotos().isEmpty()) return
        val root = findViewById<ViewGroup>(R.id.root)
        root.bringChildToFront(shareMenu)
        shareMenu.show(toolShare)
    }

    /** 四功能菜单选了复制 / 移动 / 导出：打开目标文件夹选择弹窗 */
    private fun openShareSheet(mode: ShareSheet.Mode) {
        val picks = pickedPhotos()
        if (picks.isEmpty()) return
        transferItems = picks.distinctBy { it.uri.toString() }
        val dirs = transferItems.mapNotNull { p -> p.uri.path?.let { File(it).parentFile } }.toSet()
        shareSheet.prepare(
            sourceDirs = dirs,
            imported = PhotoLibrary.collectionFolders(this),
            mode = mode
        )
        showToolsForSheet(true)
        val root = findViewById<ViewGroup>(R.id.root)
        root.bringChildToFront(shareSheet)
        shareSheet.open()
    }

    /** 弹窗盖住底栏时把多选工具栏淡掉，收起后再亮回来 */
    private fun showToolsForSheet(hidden: Boolean) {
        if (!::tools.isInitialized) return
        tools.animate().cancel()
        if (hidden) {
            // 整条底栏淡走后要藏起来：只调 alpha 会留下一截白色底板，从面板底下露出来
            tools.animate().alpha(0f).setDuration(120)
                .setInterpolator(android.view.animation.DecelerateInterpolator())
                .withEndAction { if (::tools.isInitialized && selecting) tools.visibility = View.INVISIBLE }
                .start()
        } else {
            tools.visibility = View.VISIBLE
            tools.animate().alpha(1f).setDuration(180)
                .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
        }
    }

    /** 分享选中的照片 / 视频：系统分享面板（单张 ACTION_SEND，多张 ACTION_SEND_MULTIPLE） */
    private fun sharePicked() {
        val picks = pickedPhotos()
        if (picks.isEmpty()) return
        val outgoing = ArrayList<Uri>()
        var clip: android.content.ClipData? = null
        for (p in picks) {
            val u = if (p.uri.scheme == "file") {
                val path = p.uri.path ?: continue
                Uri.parse("content://com.heifviewer.share/f").buildUpon()
                    .appendQueryParameter("p", path).build()
            } else {
                p.uri
            }
            val c = clip
            clip = if (c == null) {
                android.content.ClipData.newRawUri(p.name, u)
            } else {
                c.apply { addItem(android.content.ClipData.Item(u)) }
            }
            outgoing.add(u)
        }
        if (outgoing.isEmpty()) return
        val mimes = picks.map { mimeOf(it.name) }.distinct()
        val send = if (outgoing.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = mimes.first()
                putExtra(Intent.EXTRA_STREAM, outgoing[0])
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                // 同类型收窄；照片+视频混选放开到 */*，别把接收方挡在门外
                val allImage = mimes.all { it.startsWith("image/") }
                val allVideo = mimes.all { it.startsWith("video/") }
                type = when {
                    mimes.size == 1 -> mimes.first()
                    allImage -> "image/*"
                    allVideo -> "video/*"
                    else -> "*/*"
                }
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, outgoing)
            }
        }
        send.clipData = clip
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { startActivity(Intent.createChooser(send, "分享")) }
            .onFailure { Toast.makeText(this, "没有可用的分享方式", Toast.LENGTH_SHORT).show() }
    }

    private fun mimeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "hif", "heic", "heif" -> "image/heic"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "mp4", "m4v" -> "video/mp4"
        "mov" -> "video/quicktime"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        else -> "image/jpeg"
    }

    private fun onToolFav() = if (tab == 3) askRestore() else favSelected()

    private fun onToolDelete() = if (tab == 3) askPurge() else askTrash()

    /**
     * 移入最近删除前先问一句。
     *
     * 多选里一按就整批搬走、屏幕当场就变，误触的代价是"照片去哪了"；
     * 和彻底删除共用同一张确认卡，只是文案说清"还找得回来"。
     */
    private fun askTrash() {
        val n = grid.selectionCount()
        if (n == 0) return
        sheet.onConfirm = { deleteSelected() }
        // 和查看器那张同一个口径：标题带张数，小字说明去哪找回来
        sheet.confirmCountdownSeconds = 0
        sheet.titleText = "删除 $n 张照片？"
        sheet.bodyText = null
        sheet.confirmText = null
        sheet.confirmTint = null
        sheet.open(findViewById(R.id.root) as ViewGroup)
    }

    /** 这次要搬的是哪几张（开工时再取一次，避免中途改选把清单和画面对不上） */
    private var transferItems: List<Photo> = emptyList()

    /** 正在搬：这一轮没走完之前，任何再来一次都直接丢掉（防手里快两下搬成两份） */
    private var transferring = false

    /**
     * 真搬。放在后台线程逐张过，进度写在那张居中的小卡上。
     *
     * 三件事跟着一起做，少一件页面就会"看着搬了、其实还是旧的"：
     * ① 收藏键跟着新路径改（收藏是路径的记号，路径变了不跟着搬，收藏就丢了）；
     * ② 媒体库里旧的那行摘掉、新的那份扫进来（否则系统相册里留一张点不开的灰块）；
     * ③ 搬完静默重扫一遍，网格、相簿张数、空态一次性对齐。
     */
    private fun performTransfer(target: File, copy: Boolean) {
        val items = transferItems
        if (items.isEmpty() || transferring) return
        transferring = true
        cancelRequested = false
        moveSheet.closeQuietly()
        val total = items.size
        val unit = if (items.any { it.isVideo }) "项" else "张"
        val title = if (copy) "正在复制" else "正在移动"
        val cancelText = if (copy) "取消复制" else "取消移动"
        taskProgress.onCancel = { cancelRequested = true }
        (findViewById<ViewGroup>(R.id.root)).bringChildToFront(taskProgress)
        taskProgress.show(title, cancelText, target, total, unit, delayMs = 300L)
        Thread {
            var done = 0
            var failed = 0
            var processed = 0
            var cancelled = false
            val favOld = ArrayList<String>()
            val favNew = ArrayList<String>()
            for (p in items) {
                if (cancelRequested) {
                    cancelled = true
                    break
                }
                val src = p.uri.path?.let { File(it) }
                var ok = false
                if (src != null && src.isFile) {
                    // 移动时"本来就在目标里"的那些直接算过：不然会给自己造一个 (1) 出来
                    val same = !copy && src.parentFile?.absolutePath == target.absolutePath
                    if (same) {
                        ok = true
                    } else {
                        val dst = FileMoves.unique(target, src.name)
                        ok = if (copy) FileMoves.copy(src, dst) else FileMoves.move(src, dst)
                        if (ok) {
                            val np = dst.absolutePath
                            if (Favorites.isFav(src.absolutePath)) {
                                favOld.add(src.absolutePath)
                                favNew.add(np)
                            }
                            if (!copy) {
                                // 旧路径"扫一遍"就是让它从媒体库里掉出去：文件已经不在了，
                                // 扫描器找不到文件就会把那一行摘掉。
                                android.media.MediaScannerConnection.scanFile(
                                    this, arrayOf(src.absolutePath), null, null
                                )
                            }
                            android.media.MediaScannerConnection.scanFile(
                                this, arrayOf(np), null, null
                            )
                        }
                    }
                }
                if (ok) done++ else failed++
                processed++
                val n = processed
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && taskProgress.isActive()) {
                        taskProgress.update(n)
                    }
                }
            }
            if (processed < total && cancelRequested) cancelled = true
            // 收藏键必须在主线程改：它一落盘就会顺着监听回调把网格重排一遍
            runOnUiThread {
                transferring = false
                if (isFinishing || isDestroyed) {
                    taskProgress.finish()
                    return@runOnUiThread
                }
                if (favOld.isNotEmpty()) {
                    Favorites.setFavs(favOld, false)
                    Favorites.setFavs(favNew, true)
                }
                taskProgress.finish()
                exitSelection()
                val verb = if (copy) "复制" else "移动"
                val msg = when {
                    cancelled && done > 0 -> "已取消，已$verb $done 项"
                    cancelled -> null
                    failed > 0 -> resultText(copy, done, failed)
                    else -> null
                }
                msg?.let { Toast.makeText(this, it, Toast.LENGTH_SHORT).show() }
                tree?.let { silentReload(it) }
            }
        }.start()
    }

    /** 导出选中的照片 / 视频到当前文件夹：HDR 源输出 Ultra HDR JPEG，其余输出 JPG，视频原样复制 */
    private fun exportPicked(target: File) {
        val items = transferItems.ifEmpty { pickedPhotos().distinctBy { it.uri.toString() } }
        if (items.isEmpty() || transferring) return
        transferring = true
        transferItems = items
        cancelRequested = false
        val total = items.size
        val unit = if (items.any { it.isVideo }) "项" else "张"
        taskProgress.onCancel = { cancelRequested = true }
        (findViewById<ViewGroup>(R.id.root)).bringChildToFront(taskProgress)
        taskProgress.show("正在导出", "取消导出", target, total, unit, delayMs = 0L)
        Thread {
            var done = 0
            var failed = 0
            var processed = 0
            var cancelled = false
            for (p in items) {
                if (cancelRequested) {
                    cancelled = true
                    break
                }
                val base = processed
                val r = MediaExport.export(
                    this, p.uri, p.name, p.isVideo, target,
                    cancelled = { cancelRequested },
                    onProgress = { frac ->
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed && taskProgress.isActive() && !cancelRequested) {
                                taskProgress.update(base, frac)
                            }
                        }
                    }
                )
                if (r == MediaExport.CANCELLED) {
                    cancelled = true
                    break
                }
                if (r == MediaExport.OK) done++ else failed++
                processed++
                val n = processed
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && taskProgress.isActive()) {
                        taskProgress.update(n, 0f)
                    }
                }
            }
            if (processed < total && cancelRequested) cancelled = true
            runOnUiThread {
                transferring = false
                if (isFinishing || isDestroyed) {
                    taskProgress.finish()
                    return@runOnUiThread
                }
                taskProgress.finish()
                exitSelection()
                val msg = when {
                    cancelled && done > 0 -> "已取消，已导出 $done 张"
                    cancelled -> null
                    failed > 0 && done > 0 -> "已导出 $done 张，$failed 张失败"
                    failed > 0 -> "导出失败：目标文件夹没有写入权限"
                    else -> null
                }
                msg?.let { Toast.makeText(this, it, Toast.LENGTH_SHORT).show() }
                tree?.let { silentReload(it) }
            }
        }.start()
    }

    private fun resultText(copy: Boolean, done: Int, failed: Int): String {
        val verb = if (copy) "复制" else "移动"
        return if (done > 0) {
            "已$verb $done 项，$failed 项未$verb"
        } else {
            "无法$verb：文件可能正被其他 App 使用，或没有写入权限"
        }
    }

    private fun showBusy(text: String) {
        busyLabel.text = text
        busy.visibility = View.VISIBLE
        busy.alpha = 0f
        busy.animate().alpha(1f).setDuration(140).start()
    }

    private fun hideBusy() {
        busy.animate().cancel()
        busy.animate().alpha(0f).setDuration(160)
            .withEndAction { busy.visibility = View.GONE }.start()
    }

    /** 恢复选中的那几张：放回原文件夹，媒体库那边会立刻重新扫到 */
    private fun restoreSelected() {
        sheet.closeQuietly()
        val idx = grid.selectedIndices()
        val list = idx.mapNotNull { trashEntries.getOrNull(it) }
        if (list.isEmpty()) return
        var ok = 0
        list.forEach { if (Trash.restore(it)) ok++ }
        val fail = list.size - ok
        val msg = when {
            ok > 0 && fail == 0 -> null
            ok > 0 -> "已恢复 $ok 张，$fail 张未恢复（原位置已有同名文件）"
            else -> "无法恢复：原文件夹不存在或已有同名文件"
        }
        msg?.let { Toast.makeText(this, it, Toast.LENGTH_SHORT).show() }
        exitSelection()
        applyCurrent(keepScroll = true)
        if (ok > 0) tree?.let { silentReload(it) }
    }

    /** 从最近删除恢复：先确认再动，文案和查看器里那张保持同一口径 */
    private fun askRestore() {
        val n = grid.selectionCount()
        if (n == 0) return
        sheet.onConfirm = { restoreSelected() }
        sheet.confirmCountdownSeconds = 0
        sheet.titleText = if (n == 1) "恢复这张照片？" else "恢复 $n 张照片？"
        sheet.bodyText = "照片将移回原文件夹，并重新出现在图库中。"
        sheet.confirmText = "恢复"
        sheet.confirmTint = Theme.palette.accent
        sheet.open(findViewById(R.id.root) as ViewGroup)
    }

    /** 彻底删除：先问一句，确认了才真删 */
    private fun askPurge() {
        val n = grid.selectionCount()
        if (n == 0) return
        sheet.onConfirm = { purgeSelected() }
        sheet.titleText = "永久删除 $n 张照片？"
        sheet.bodyText = "此操作不可撤销。"
        sheet.confirmText = "永久删除"
        sheet.confirmTint = null
        sheet.confirmCountdownSeconds = 3
        sheet.open(findViewById(R.id.root) as ViewGroup)
    }

    private fun purgeSelected() {
        val idx = grid.selectedIndices()
        val list = idx.mapNotNull { trashEntries.getOrNull(it) }
        if (list.isEmpty()) return
        Trash.purge(list)
        sheet.closeQuietly()
        exitSelection()
        applyCurrent(keepScroll = true)
    }

    /** 批量删除：一张张搬进回收站，再把媒体库里的行摘掉 */
    private fun deleteSelected() {
        val idx = grid.selectedIndices()
        val items = idx.mapNotNull { photos.getOrNull(it) }
        sheet.closeQuietly()
        if (items.isEmpty()) return
        var moved = 0
        var failed = 0
        items.forEach { photo ->
            val path = photo.uri.path ?: return@forEach
            val added = photo.addedAt.takeIf { it > 0L }
                ?: PhotoLibrary.addedMillis(this, photo.uri)
            val entry = Trash.moveIn(File(path), added, photo.addedSrc) ?: return@forEach
            runCatching {
                val mName = if (entry.motionOrigPath.isNotEmpty()) File(entry.motionOrigPath).name else ""
                Trash.detachFromMediaStore(this, path, entry.name, entry.motionOrigPath, mName)
            }
            moved++
        }
        failed = items.size - moved
        val msg = when {
            moved > 0 && failed == 0 -> null
            moved > 0 -> "已移动 $moved 张，$failed 张未移动"
            else -> "未移动：文件可能正被其他 App 使用"
        }
        msg?.let { Toast.makeText(this, it, Toast.LENGTH_SHORT).show() }
        val gone = items.map { it.uri.toString() }.toSet()
        exitSelection()
        raw = raw.filterNot { it.uri.toString() in gone }
        recomputeLibrary()
        applyCurrent(keepScroll = true)
        // 索引里同步摘掉，避免下次冷启动首帧又闪一下已删除的照片
        Thread { runCatching { PhotoIndex.removeUris(this, gone) } }.start()
    }

    /** 批量收藏 / 取消收藏：整批按一个方向走，一次落盘 */
    private fun favSelected() {
        val idx = grid.selectedIndices()
        val items = idx.mapNotNull { photos.getOrNull(it) }
        if (items.isEmpty()) return
        val allFav = items.all { Favorites.isFav(it.uri.toString()) }
        Favorites.setFavs(items.map { it.uri.toString() }, !allFav)
        exitSelection()
    }

    /**
     * 跟随系统时的深浅同步。
     *
     * 系统改档后 Activity 不重建（manifest 声明了 uiMode 自行处理），前台必须靠
     * [onConfigurationChanged] 主动换肤，不能只等 onResume。
     */
    private fun syncSystemTheme() {
        if (!::panel.isInitialized) return
        val pending = Theme.appearance == Appearance.SYSTEM &&
            Theme.resolve(this, Appearance.SYSTEM) != Theme.isDark
        if (pending) {
            // 旧帧还在（全局 Theme 尚未变更）：先拍旧帧，再切主题做交叉淡化
            crossfadeTheme { Theme.refreshSystem(this) }
        } else if (appliedDark != Theme.isDark) {
            // 全局主题已被查看器先同步过，这里抓不到纯旧帧；直接刷成新主题，
            // 返回相册的过程本身就在转场里，硬切不显眼，也避免拍出半新半旧的画面
            refreshThemeViews()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        syncSystemTheme()
    }

    /** 切档：先落盘并更新内存主题，再就地换肤（深浅没变就只重绘） */
    private fun applyAppearance(a: Appearance) {
        val nextDark = Theme.resolve(this, a)
        if (nextDark != Theme.isDark) {
            // 整屏淡化期间胶囊先别动，等旧帧淡完再滑，免得新旧两帧各有一颗
            panel.holdPill()
            // 先把旧主题整屏拍下来，再切全局主题并重刷视图：
            // 若先切 Theme 再抓帧，GridView.onDraw 会按新调色板画格子，而 root 底色还是旧的，
            // 抓出来的"旧帧"夹着新旧两套颜色，淡化时就是一条条格线在闪
            crossfadeTheme { Theme.apply(this, prefs, a) }
        } else {
            Theme.apply(this, prefs, a)
            refreshThemeViews()
        }
    }

    /**
     * 就地换肤：先把当前整屏抓成快照，切到新主题重绘，再把旧帧淡出盖在上面。
     *
     * 不走 recreate —— 网格滚动位置、下拉回弹、面板开合状态全部原样保留；
     * 渐变只是新旧两帧之间的一次交叉淡化，不动任何手势 / 解码状态。
     */
    private fun crossfadeTheme(switchTheme: () -> Unit) {
        val root = findViewById<ViewGroup>(R.id.root)
        val w = root.width
        val h = root.height
        if (w <= 0 || h <= 0) {
            switchTheme()
            refreshThemeViews()
            panel.releasePill()
            return
        }
        // 连点两档时，先把上一张还没淡完的旧帧撤掉：否则新快照会把"半透明的旧帧"也拍进去，
        // 画面叠成两层，越点越糊
        themeOverlay?.let { old ->
            // 先把上一趟淡化的收尾动作掐掉，否则它会提前把胶囊放出去
            old.animate().cancel()
            root.removeView(old)
            (old as? android.widget.ImageView)?.setImageDrawable(null)
        }
        themeOverlay = null

        // 快照连菜单一起拍：卡片的玻璃色也要跟着淡化，不能硬切。
        // 但选中块此刻原地不动（见 GallerySettingsPanel.holdPill），所以新旧两帧里
        // 胶囊位置是一致的，不会出现"旧帧停在浅色、新帧已经滑走"的双影。
        val snap = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        android.graphics.Canvas(snap).let { root.draw(it) }

        switchTheme()
        refreshThemeViews()

        val overlay = android.widget.ImageView(this).apply {
            setImageBitmap(snap)
            layoutParams = android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT
            )
            alpha = 1f
            isClickable = false
        }
        root.addView(overlay)
        themeOverlay = overlay
        overlay.animate().alpha(0f).setDuration(300)
            .setInterpolator(Curves.Soft)
            .withEndAction {
                if (themeOverlay === overlay) themeOverlay = null
                root.removeView(overlay)
                snap.recycle()
                // 旧帧淡完了，选中块这会儿再滑到新的一档
                panel.releasePill()
            }.start()
    }

    /** 刷新所有缓存了颜色的视图 + 系统栏图标明暗；不重建界面 */
    private fun refreshThemeViews() {
        appliedDark = Theme.isDark
        applyThemeViews()
        // 顶栏这几颗壳各自缓存了一份染色（attach 时算好就不再算），换肤必须逐颗重染，
        // 否则切深/浅色后它们还停在旧色上，跟旁边已经换过的底栏对不上
        listOf(
            settingsBtn, selectBtn, selectAllBtn, closeSelBtn, backBtn
        ).forEach { it.refreshTheme() }
        grid.refreshTheme()
        albumsView.refreshTheme()
        topbar.refreshTheme()
        modeBar.refreshTheme()
        panel.refreshTheme()
        if (::donateSheet.isInitialized) donateSheet.paintSkin()
        if (::updateSheet.isInitialized) updateSheet.paintSkin()
        if (::albumMenu.isInitialized) albumMenu.refreshTheme()
        if (::renameSheet.isInitialized) renameSheet.refreshTheme()
        if (::removeSheet.isInitialized) removeSheet.paintSkin()
        // 外部改主题（如跟随系统后台切换）后，把面板各行选中态与当前设置重新对齐
        panel.setState(thumbMode, sortField, newestAtTop, Theme.appearance, tabAlign)
        applySystemBarIcons()
    }

    /**
     * 帧率：不再常驻 120，只让系统"手指在屏幕上时"升档。
     *
     * 静止的画面（停在相册页看照片）没有任何东西在动，120Hz 纯属白烧电；
     * 真正需要高刷的是手势和动画期间，那段由 [GalleryGridView] 自己在
     * "动/静"翻转时投票/收票（`setRequestedFrameRate` + 窗口 `preferredRefreshRate`）。
     *
     * 这里只留平台给的正规入口：37+ 打开"触摸时升帧"，松手后由平台自行回落，
     * 不写死低帧率、不改显示模式 —— 按安卓规范走。
     */
    private fun requestHighFrameRate() {
        if (Build.VERSION.SDK_INT < 37) return
        runCatching {
            val lp = window.attributes
            lp.setFrameRateBoostOnTouchEnabled(true)
            window.attributes = lp
        }
    }

    /**
     * 系统栏图标明暗：深色底 → 浅色图标；浅色底 → 深色图标。
     *
     * 两条路都要走全：30+ 用 insetsController；26–29 必须自己补
     * [View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR] / LIGHT_NAVIGATION_BAR，
     * 只设 LAYOUT_* 的话浅色主题下白色时间直接糊在浅灰底上，看不见。
     */
    private fun applySystemBarIcons() {
        if (Build.VERSION.SDK_INT >= 30) {
            runCatching {
                val bars = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                window.insetsController?.setSystemBarsAppearance(if (Theme.isDark) 0 else bars, bars)
            }
        } else {
            @Suppress("DEPRECATION")
            var v = window.decorView.systemUiVisibility or
                (View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
            @Suppress("DEPRECATION")
            v = if (Theme.isDark) {
                v and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv() and
                    View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
            } else {
                v or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
                    View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            }
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = v
        }
    }

    /** XML 里写死的文字色 / 底色按当前主题覆盖一遍；图标统一染主题色 */
    private fun applyThemeViews() {
        findViewById<View>(R.id.root).setBackgroundColor(Palette.BG)
        findViewById<TextView>(R.id.hint).setTextColor(Palette.TEXT_DIM)
        titleA.setTextColor(Palette.TEXT_BRIGHT)
        titleB.setTextColor(Palette.TEXT_BRIGHT)
        val icon = Theme.palette.icon
        settingsBtn.iconTint(icon)
        if (::backBtn.isInitialized) backBtn.iconTint(icon)
        emptyIcon.setColorFilter(icon)
        emptySpinner.indeterminateTintList =
            android.content.res.ColorStateList.valueOf(icon)
        if (::subtitle.isInitialized) subtitle.setTextColor(Theme.palette.textDim)
        if (::selectBtn.isInitialized) {
            val label = Palette.TEXT_BRIGHT
            selectBtn.labelColor = label
            selectAllBtn.labelColor = label
            closeSelBtn.iconTint(icon)
            // 多选态里标题已经不是页名了，换肤时别把它改回页名
            if (selecting) {
                updateSelection(grid.selectionCount())
            } else {
                titleIdle()
            }
        }
        if (::tools.isInitialized) {
            // 工具组不要外框：左右两颗圆钮、中间一颗胶囊各自带壳（GlassBar 那套），换肤时各自重染一遍
            tools.background = null
            listOf(toolShare, toolDelete, toolFavRound).forEach { it.refreshTheme() }
            toolCapsule.refreshTheme()
            updateToolIcons()
            if (selecting) updateSelection(grid.selectionCount())
        }
    }

    /**
     * 换排序：不重新扫盘，只在已经扫好的 [raw] 上换个投影。
     * 重排后回到顶部 —— 顺序整个变了还停在原来那个滚动位置，看到的是一堆随机照片。
     */
    private fun reorder() {
        if (raw.isEmpty()) return
        recomputeLibrary()
        // 顺序整个变了还停在原来那个滚动位置，看到的是一堆随机照片 → 回到标准位
        applyCurrent(keepScroll = false)
    }

    @Deprecated("面板开着的时候，返回键先收面板；多选态先退多选")
    override fun onBackPressed() {
        if (::taskProgress.isInitialized && taskProgress.isActive()) return
        if (::donateSheet.isInitialized && donateSheet.isOpen()) {
            donateSheet.dismiss()
            return
        }
        if (::updateSheet.isInitialized && updateSheet.isOpen()) {
            updateSheet.dismiss()
            return
        }
        if (::shareMenu.isInitialized && shareMenu.isOpen()) {
            shareMenu.dismiss()
            return
        }
        if (::shareSheet.isInitialized && shareSheet.isOpen()) {
            shareSheet.handleBack()
            return
        }
        // 目标选择卡是最上面一层：返回键先把它收掉，别一按就把多选也退了
        if (::moveSheet.isInitialized && moveSheet.isOpen()) {
            moveSheet.dismiss()
            return
        }
        // 三个浮层：改名输入卡 → 删除确认卡 → 长按浮窗，逐层收
        if (::renameSheet.isInitialized && renameSheet.isOpen()) {
            renameSheet.dismiss()
            return
        }
        if (::removeSheet.isInitialized && removeSheet.isOpen()) {
            removeSheet.dismiss()
            return
        }
        if (::albumMenu.isInitialized && albumMenu.isOpen()) {
            albumMenu.dismiss()
            return
        }
        if (selecting) {
            exitSelection()
            return
        }
        // 相簿里按返回：先退回那一排文件夹，再按一次才退出相册页
        if (tab == 2 && albumOpen) {
            closeAlbum()
            return
        }
        // 最近删除按返回：退回精选集（它就是从那儿进来的）
        if (tab == 3) {
            backToCollections()
            return
        }
        if (::panel.isInitialized && panel.isOpen()) {
            closePanel()
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    // ------------------------------------------------------------------ 打开

    private fun open(index: Int) {
        if (index !in photos.indices) return
        val now = android.os.SystemClock.uptimeMillis()
        if (viewerOpening || now - lastViewerOpenAt < 250L) return
        viewerOpening = true
        lastViewerOpenAt = now
        grid.removeCallbacks(viewerOpenUnlock)
        grid.postDelayed(viewerOpenUnlock, 1500L)
        val rects = grid.rectsOnScreen()
        // 清单走进程内直传（见 ViewerActivity.stagePayload 的注释）：
        // 几千张 URI 塞进 Intent 会撞 Binder 500KB 上限，startActivity 直接崩。
        ViewerActivity.stagePayload(
            uris = photos.map { it.uri.toString() },
            names = photos.map { it.name },
            aspects = FloatArray(photos.size) { photos[it].aspect },
            rects = rects,
            index = index,
            added = LongArray(photos.size) { photos[it].addedAt },
            addedSrc = IntArray(photos.size) { photos[it].addedSrc },
            motion = photos.map { it.motionPath ?: "" }
        )
        val started = runCatching {
            startActivity(
                Intent(this, ViewerActivity::class.java).apply {
                    putExtra(ViewerActivity.EXTRA_INDEX, index)
                    // 最近删除这一页进来的照片都在回收站里：查看器那块不挂删除 / 爱心
                    putExtra(ViewerActivity.EXTRA_TRASH_MODE, tab == 3)
                }
            )
        }.isSuccess
        if (!started) {
            viewerOpening = false
            grid.removeCallbacks(viewerOpenUnlock)
            return
        }
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    private fun applyInsets() {
        val topbar = findViewById<GlassBar>(R.id.topbar)
        val rootView = findViewById<View>(R.id.root)
        val base = topbar.paddingTop
        // 查看器隐藏系统栏时 inset 会归零；标题栏不能跟着往上跳，否则转场第一帧会看到网格抖一下。
        // 一律取"见过的最大值"，系统栏来回显隐都不再改布局。
        var safeTop = base
        var safeBottom = 0
        rootView.setOnApplyWindowInsetsListener { _, insets ->
            val bars = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                insets.getInsets(WindowInsets.Type.systemBars())
            else @Suppress("DEPRECATION")
                Insets.of(0, insets.systemWindowInsetTop, 0, insets.systemWindowInsetBottom)
            safeTop = maxOf(safeTop, base + bars.top)
            safeBottom = maxOf(safeBottom, bars.bottom)
            topbar.setPadding(topbar.paddingLeft, safeTop, topbar.paddingRight, topbar.paddingBottom)
            rootView.setPadding(
                rootView.paddingLeft, rootView.paddingTop,
                rootView.paddingRight, safeBottom
            )
            // 面板的卡片要贴着顶栏底边，不能用固定 dp：状态栏高度一变它就会飘到状态栏底下
            topbar.post {
                panel.setTopOffset(topbar.bottom + dp(6f))
                syncGridTop()
            }
            insets
        }
        // 顶栏是 wrap_content：最近删除多一行统计、进多选标题换一行，栏高都会变。
        // 靠 post 补一次不可靠（可能早于这一轮 layout），直接盯住布局变化，留白永远跟栏对齐
        topbar.addOnLayoutChangeListener { _, _, _, _, b, _, _, _, ob ->
            if (b != ob) syncGridTop()
        }
    }

    /**
     * 网格的第一行从哪开始、最后一排要滚到哪停。
     *
     * 网格铺满整屏（照片要从标题栏底下滚过去），所以第一行得由标题栏实际高度让出来 ——
     * 用 bottom 而不是固定 dp：状态栏显隐、刘海高度变化都会跟着走。
     * 最近删除的标题下面多一行统计，栏高了几个像素，这里跟着重算一次即可。
     * 底部那颗胶囊浮在网格上：最后一排必须还能滚到它上面去。
     * 70dp = 胶囊 48 + 下边距 14 + 呼吸 8 —— 胶囊从 62 收到 48 之后这里必须跟着收，
     * 否则最后一行底下会空出一条 20dp 的空白带。
     */
    private fun syncGridTop() {
        val topbar = findViewById<GlassBar>(R.id.topbar)
        if (topbar.height <= 0) {
            topbar.post { syncGridTop() }
            return
        }
        val want = topbar.bottom + dp(2f).toInt()
        val wantBottom = dp(70f).toInt()
        if (grid.paddingTop != want || grid.paddingBottom != wantBottom) {
            grid.setPadding(grid.paddingLeft, want, grid.paddingRight, wantBottom)
            grid.onInsetChanged()
        }
        // 相簿卡片页铺在同一块位置：留白跟网格一模一样，第一排才不会钻到玻璃底下
        if (albumsView.paddingTop != want || albumsView.paddingBottom != wantBottom) {
            albumsView.setPadding(albumsView.paddingLeft, want, albumsView.paddingRight, wantBottom)
            albumsView.onInsetChanged()
        }
    }

    // ------------------------------------------------------------------ 崩溃回执

    /**
     * 上次进程崩溃留下的栈，交给用户。
     *
     * 这个 App 的反馈一直是"闪退"两个字，没有 logcat 就只能靠猜，改一版赌一版。
     * 有了这段：崩一次就把设备、版本、堆占用和完整调用栈写进文件，下次启动在这里
     * 摆一个跟相册同一套语言的深色卡片，一按复制就能发过来。
     */
    private fun offerCrashReport() {
        if (isFinishing || isDestroyed) return
        val f = com.heifviewer.HeifApp.crashFile(application)
        if (!f.exists()) return
        val body = runCatching { f.readText() }.getOrNull().orEmpty()
        if (body.isBlank()) {
            runCatching { f.delete() }
            return
        }

        val dlg = android.app.Dialog(this, android.R.style.Theme_Material_Dialog_NoActionBar)
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)

        val px = { v: Int -> dpi(v.toFloat()) }
        val medium = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)

        val pad = px(18)
        val root = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, px(16), pad, px(12))
        }
        root.addView(TextView(this).apply {
            text = "上次运行异常退出"
            setTextColor(Palette.TEXT)
            textSize = 16f
            setTypeface(medium, android.graphics.Typeface.NORMAL)
        })
        root.addView(TextView(this).apply {
            text = "请将以下信息发送给开发者"
            setTextColor(Palette.TEXT_DIM)
            textSize = 12f
            setPadding(0, px(4), 0, px(12))
        })
        val scroll = android.widget.ScrollView(this).apply {
            setBackgroundColor(Palette.CARD)
            addView(TextView(this@GalleryActivity).apply {
                text = body
                setTextColor(Palette.TEXT_DIM)
                textSize = 9.5f
                setTextIsSelectable(true)
                typeface = android.graphics.Typeface.MONOSPACE
                setPadding(px(10), px(10), px(10), px(10))
            }, android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
        root.addView(scroll, android.widget.LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT, px(200)
        ))
        val row = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.END
            setPadding(0, px(8), 0, 0)
        }
        row.addView(crashButton(medium, "好", false) {
            runCatching { f.delete() }
            dlg.dismiss()
        })
        row.addView(crashButton(medium, "复制详情", true) {
            val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                    as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("crash", body))
            Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show()
            runCatching { f.delete() }
            dlg.dismiss()
        })
        root.addView(row)

        dlg.setContentView(root)
        dlg.window?.let { w ->
            w.setBackgroundDrawable(android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(18f)
                setColor(Palette.CARD)
            })
            w.setLayout(
                dialogWidth(resources.displayMetrics.widthPixels, wide = true),
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        runCatching { dlg.show() }
    }

    private fun crashButton(
        medium: android.graphics.Typeface,
        label: String,
        accent: Boolean,
        onClick: () -> Unit
    ): TextView = TextView(this).apply {
        text = label
        textSize = 14f
        setTextColor(if (accent) Palette.TEXT else Palette.TEXT_DIM)
        setTypeface(medium, android.graphics.Typeface.NORMAL)
        val h = dpi(8f)
        val w = dpi(14f)
        setPadding(w, h, w, h)
        setOnClickListener { onClick() }
    }
}