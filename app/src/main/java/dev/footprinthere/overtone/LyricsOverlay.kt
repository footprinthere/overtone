package dev.footprinthere.overtone

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.ShapeDrawable
import android.graphics.drawable.shapes.OvalShape
import android.hardware.input.InputManager
import android.os.Build
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 다른 앱 위에 떠 있는 가사 창. 여러 줄 모드와 얇은 띠 모드를 오가고, 화면 가장자리의 아이콘으로 접을 수 있다. */
class LyricsOverlay(
    private val ctx: Context,
    private val prefs: Prefs,
    private val actions: Actions,
) {
    interface Actions {
        fun onClose()
        fun onOffsetDelta(deltaMs: Long)
        fun onOffsetReset()
        fun onPickOther()
        fun onClickThroughChanged()
    }

    private sealed interface Content {
        data class Message(val text: String) : Content
        data class Plain(val text: String) : Content
        data class Synced(val lines: List<LrcLine>) : Content
    }

    private val wm = ctx.getSystemService(WindowManager::class.java)
    private val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop

    private val root = FrameLayout(ctx)
    private val background = GradientDrawable().apply {
        cornerRadius = dp(RADIUS_FULL_DP).toFloat()
        setStroke(dp(1), Palette.GLASS_EDGE)
    }

    // 여러 줄 모드
    private val full = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private val titleView = text(14f, Palette.TEXT).apply {
        typeface = Typeface.DEFAULT_BOLD
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val artistView = text(12f, Palette.GLASS_TITLE).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val moreActive = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(Color.TRANSPARENT)
    }
    private val scrollView = ScrollView(ctx).apply {
        isVerticalScrollBarEnabled = false
        isVerticalFadingEdgeEnabled = true
        setFadingEdgeLength(dp(36))
    }
    private val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    /** 메시지와 싱크 없는 가사. */
    private val lyricsView = text(16f, Palette.LYRIC_DIM).apply {
        setLineSpacing(0f, 1.25f)
        setPadding(dp(16), dp(6), dp(16), dp(24))
    }
    /** 싱크 가사. 줄마다 따로 된 글상자라서 줄 사이 간격과 줄별 밝기를 따로 줄 수 있다. */
    private val linesView = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(8), dp(18), dp(40))
    }
    private val lineViews = mutableListOf<TextView>()

    // 더 보기 판
    private val panelHolder = ScrollView(ctx).apply {
        isVerticalScrollBarEnabled = false
        clipToPadding = false
        setPadding(dp(8), 0, dp(8), dp(12))
        visibility = View.GONE
    }
    private val offsetView = text(15f, Color.WHITE).apply {
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
    }
    private val panelMenu = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private val panelConfirm = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
    }

    // 얇은 띠 모드
    private val compactView = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(18), dp(10), dp(6), dp(10))
        background = RippleDrawable(ColorStateList.valueOf(Palette.RIPPLE), null, rounded(Color.WHITE, RADIUS_COMPACT_DP))
    }
    private val stripLines = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private val currentLine = text(17f, Palette.ACCENT).apply {
        typeface = Typeface.DEFAULT_BOLD
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }
    private val nextLine = text(13f, Palette.LYRIC_DIM).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    // 접었을 때의 아이콘
    private val bubble = ImageView(ctx).apply {
        setImageResource(R.drawable.ic_tile)
        imageTintList = ColorStateList.valueOf(Palette.ACCENT)
        setPadding(dp(12), dp(12), dp(12), dp(12))
        background = RippleDrawable(ColorStateList.valueOf(Palette.RIPPLE), null, ShapeDrawable(OvalShape()))
        visibility = View.GONE
    }

    private val params = WindowManager.LayoutParams(
        0, 0,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
        PixelFormat.TRANSLUCENT,
    ).apply { gravity = Gravity.TOP or Gravity.START }

    private var attached = false
    private var compact = prefs.compact
    private var picking = false
    private var content: Content = Content.Message("")
    private var index = -1
    private var minimized = false
    private var restoreHeight = 0
    /** 더 보기 판 때문에 창을 늘렸을 때의 원래 높이와 위로 올린 거리. */
    private var panelRestore: IntArray? = null
    private var anim: ValueAnimator? = null
    private var landscape = isLandscape()

    init {
        root.background = background
        buildFull()
        buildCompact()
        bubble.setOnClickListener { restore() }
        bubble.setOnTouchListener(DragListener())
        root.addView(full, FrameLayout.LayoutParams(MATCH, MATCH))
        root.addView(compactView, FrameLayout.LayoutParams(MATCH, WRAP))
        root.addView(bubble, FrameLayout.LayoutParams(MATCH, MATCH))
        applySettings()
    }

    // ---------- 외부에서 부르는 것 ----------

    fun show() {
        if (attached) return
        wm.addView(root, params)
        attached = true
    }

    fun hide() {
        anim?.end()
        if (!attached) return
        wm.removeView(root)
        attached = false
    }

    val isShowing: Boolean get() = attached

    fun setTitle(title: String, artist: String = "") {
        titleView.text = title
        artistView.text = artist
        artistView.visibility = if (artist.isBlank()) View.GONE else View.VISIBLE
    }

    fun showMessage(text: String) = setContent(Content.Message(text))

    fun showPlain(text: String) = setContent(Content.Plain(text))

    fun showSynced(lines: List<LrcLine>) = setContent(Content.Synced(lines))

    /** 지금 부르는 줄 번호. 첫 줄 전이면 -1. */
    fun highlight(i: Int) {
        if (i == index) return
        index = i
        renderSynced()
    }

    fun setOffset(ms: Long) {
        offsetView.text = if (ms == 0L) "0.0초" else "%+.1f초".format(ms / 1000.0).replace('-', '−')
    }

    /** 후보 목록을 보여준다. null 이면 찾는 중. 고르기 동안은 얇은 모드여도 펼쳐서 보여준다. */
    fun showPicker(cands: List<Candidate>?, durationSec: Int, onPick: (Candidate) -> Unit) {
        picking = true
        hidePanel(animated = false)
        applyMode()
        body.removeAllViews()
        body.addView(text(13f, Palette.LYRIC_DIM).apply {
            setPadding(dp(16), dp(6), dp(16), dp(6))
            text = when {
                cands == null -> "후보를 찾는 중…"
                cands.isEmpty() -> "검색 결과가 없어요"
                else -> "맞는 가사를 골라 주세요"
            }
        })
        cands?.forEach { c -> body.addView(candidateRow(c, durationSec) { closePicker(); onPick(c) }) }
        body.addView(chip("취소") { closePicker() }.apply {
            (layoutParams as LinearLayout.LayoutParams).setMargins(dp(16), dp(8), 0, dp(12))
        })
        scrollView.scrollTo(0, 0)
    }

    val isPicking: Boolean get() = picking

    /** 설정 화면이나 알림에서 바뀐 값을 다시 읽어 반영한다. */
    fun applySettings() {
        // 위쪽을 조금 더 비치게 해서 평평한 판보다 유리처럼 보이게 한다. 아래쪽이 설정한 불투명도다.
        val alpha = prefs.opacity * 255 / 100
        background.colors = intArrayOf(glass(alpha * 87 / 100), glass(alpha))
        val font = prefs.fontSp.toFloat()
        lyricsView.setTextSize(TypedValue.COMPLEX_UNIT_SP, font)
        lineViews.forEach { it.setTextSize(TypedValue.COMPLEX_UNIT_SP, font) }
        currentLine.setTextSize(TypedValue.COMPLEX_UNIT_SP, font * 1.1f)
        nextLine.setTextSize(TypedValue.COMPLEX_UNIT_SP, font * 0.85f)

        applyTouchFlags()
        compact = prefs.compact
        applyMode()
    }

    /** 접힌 아이콘은 눌러서 펼 수 있어야 하므로 터치 통과를 적용하지 않는다. */
    private fun applyTouchFlags() {
        val through = prefs.clickThrough && !minimized
        params.flags = if (through) {
            params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        }
        // 안드로이드 12부터는 창 전체 투명도가 이 값보다 높으면 터치가 밑의 앱으로 전달되지 않고 막힌다.
        params.alpha = if (through && Build.VERSION.SDK_INT >= 31) {
            ctx.getSystemService(InputManager::class.java).maximumObscuringOpacityForTouch
        } else {
            1f
        }
    }

    fun onConfigurationChanged() {
        val rotated = landscape != isLandscape()
        landscape = isLandscape()
        if (rotated && !minimized && anim == null) {
            hidePanel(animated = false)
            applyMode()
            return
        }
        if (minimized && anim == null) {
            val (sw, _) = screenSize()
            val saved = prefs.bubble(landscape)
            if (saved != null) params.y = saved.second
            params.x = if (saved?.first ?: (params.x > 0)) sw - params.width else 0
        }
        clampToScreen()
        update()
    }

    // ---------- 접기·펴기 ----------

    /** 가사를 먼저 흐리게 한 뒤, 창을 가까운 화면 가장자리로 빨아들이듯 줄여 아이콘으로 만든다. */
    private fun minimize() {
        if (minimized || anim != null) return
        hidePanel(animated = false)
        minimized = true
        applyTouchFlags()
        val (sw, sh) = screenSize()
        val size = dp(BUBBLE_DP)
        val h = if (params.height > 0) params.height else root.height
        restoreHeight = h
        params.height = h
        // 아이콘을 옮겨 둔 적이 있으면 그 자리로, 없으면 창에서 가까운 가장자리로 접는다.
        val saved = prefs.bubble(landscape)
        val toRight = saved?.first ?: (params.x + params.width / 2 > sw / 2)
        val target = intArrayOf(
            if (toRight) sw - size else 0,
            (saved?.second ?: (params.y + h / 2 - size / 2)).coerceIn(0, max(0, sh - size)),
            size, size,
        )
        val content = if (full.visibility == View.VISIBLE) full else compactView
        val startRadius = background.cornerRadius
        animateWindow(target, 320, AccelerateInterpolator(1.5f), onFrame = { t ->
            content.alpha = (1 - t * 2.5f).coerceAtLeast(0f)
            if (content.alpha == 0f) content.visibility = View.GONE
            background.cornerRadius = startRadius + (size / 2f - startRadius) * t
        }) {
            content.visibility = View.GONE
            content.alpha = 1f
            background.cornerRadius = size / 2f
            bubble.visibility = View.VISIBLE
            bubble.alpha = 0f
            bubble.animate().alpha(1f).setDuration(120).start()
        }
    }

    /** 아이콘을 원래 자리와 크기로 다시 펼친다. */
    private fun restore() {
        if (!minimized || anim != null) return
        minimized = false
        bubble.visibility = View.GONE
        val asCompact = compact && !picking
        val target = targetBounds(asCompact)
        if (target[3] == WRAP) target[3] = restoreHeight
        val startRadius = background.cornerRadius
        val endRadius = dp(if (asCompact) RADIUS_COMPACT_DP else RADIUS_FULL_DP).toFloat()
        animateWindow(target, 260, DecelerateInterpolator(), onFrame = { t ->
            background.cornerRadius = startRadius + (endRadius - startRadius) * t
        }) {
            applyTouchFlags()
            applyMode()
            val content = if (asCompact) compactView else full
            content.alpha = 0f
            content.animate().alpha(1f).setDuration(150).start()
        }
    }

    /** 아이콘을 끌다 놓으면 가까운 쪽 가장자리에 붙인다. */
    private fun snapToEdge() {
        val (sw, _) = screenSize()
        val size = params.width
        val x = if (params.x + size / 2 > sw / 2) sw - size else 0
        animateWindow(intArrayOf(x, params.y, size, size), 180, DecelerateInterpolator(), onFrame = {}) {
            prefs.saveBubble(landscape, x > 0, params.y)
        }
    }

    private fun animateWindow(
        to: IntArray,
        durationMs: Long,
        easing: TimeInterpolator,
        onFrame: (Float) -> Unit,
        onEnd: () -> Unit,
    ) {
        val from = intArrayOf(params.x, params.y, params.width, params.height)
        anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = easing
            addUpdateListener {
                val t = it.animatedValue as Float
                params.x = from[0] + ((to[0] - from[0]) * t).toInt()
                params.y = from[1] + ((to[1] - from[1]) * t).toInt()
                params.width = from[2] + ((to[2] - from[2]) * t).toInt()
                params.height = from[3] + ((to[3] - from[3]) * t).toInt()
                onFrame(t)
                update()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    anim = null
                    onEnd()
                }
            })
            start()
        }
    }

    // ---------- 화면 구성 ----------

    private fun buildFull() {
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(6), dp(6), dp(2))
            setOnTouchListener(DragListener())
        }
        val titles = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(titleView)
        titles.addView(artistView)
        header.addView(titles, LinearLayout.LayoutParams(0, WRAP, 1f))
        header.addView(iconButton(R.drawable.ic_more, "더 보기", moreActive) { togglePanel() })
        header.addView(iconButton(R.drawable.ic_minimize, "접기") { minimize() })

        buildPanel()

        body.addView(lyricsView)
        scrollView.addView(body)

        val resize = ImageView(ctx).apply {
            setImageResource(R.drawable.ic_resize)
            imageTintList = ColorStateList.valueOf(Palette.GRIP)
            setPadding(dp(12), dp(12), dp(4), dp(4))
            setOnTouchListener(ResizeListener())
        }
        val content = FrameLayout(ctx)
        content.addView(scrollView, FrameLayout.LayoutParams(MATCH, MATCH))
        content.addView(resize, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.END))
        content.addView(panelHolder, FrameLayout.LayoutParams(MATCH, WRAP))

        full.addView(header)
        full.addView(content, LinearLayout.LayoutParams(MATCH, 0, 1f))
    }

    /** 싱크 보정 조절기와 버튼 네 개가 든 판. 가사를 밀어내지 않고 그 위에 덮인다. */
    private fun buildPanel() {
        val panel = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = rounded(Palette.PANEL, 16).apply { setStroke(dp(1), Palette.GLASS_EDGE) }
            elevation = dp(8).toFloat()
        }

        panelMenu.addView(text(12f, Palette.GLASS_TITLE).apply {
            text = "싱크 보정"
            setPadding(dp(2), 0, 0, dp(6))
        })
        val stepper = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(Palette.PANEL_FIELD, 12)
            clipToOutline = true
        }
        val center = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = ripple(null)
            setOnClickListener { actions.onOffsetReset() }
        }
        center.addView(offsetView)
        center.addView(text(11f, Palette.GLASS_TITLE).apply { text = "누르면 0으로" })
        stepper.addView(stepButton("−", "0.5초 늦게") { actions.onOffsetDelta(-OFFSET_STEP_MS) })
        stepper.addView(divider())
        stepper.addView(center, LinearLayout.LayoutParams(0, MATCH, 1f))
        stepper.addView(divider())
        stepper.addView(stepButton("+", "0.5초 빠르게") { actions.onOffsetDelta(OFFSET_STEP_MS) })
        panelMenu.addView(stepper, LinearLayout.LayoutParams(MATCH, dp(48)))
        panelMenu.addView(text(12f, Palette.GLASS_TITLE).apply {
            text = "가사가 노래보다 늦게 나오면 +, 먼저 나오면 −"
            setPadding(dp(2), dp(6), 0, dp(12))
        })

        val tiles = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        tiles.addView(tile(R.drawable.ic_compact, "얇게", Palette.GLASS_ICON) { setCompact(true) })
        tiles.addView(tile(R.drawable.ic_search, "다른 가사", Palette.GLASS_ICON) {
            hidePanel(animated = false)
            actions.onPickOther()
        })
        tiles.addView(tile(R.drawable.ic_touch, "터치 통과", Palette.GLASS_ICON) {
            panelMenu.visibility = View.GONE
            panelConfirm.visibility = View.VISIBLE
        })
        tiles.addView(tile(R.drawable.ic_close, "닫기", Palette.DANGER) { actions.onClose() })
        panelMenu.addView(tiles)

        // 터치 통과를 켜면 창을 다시 누를 수 없으므로, 끄는 방법을 먼저 알려 준다.
        panelConfirm.addView(text(13f, Palette.TEXT).apply {
            text = "터치 통과를 켜면 가사 창을 눌러도 밑의 앱이 눌려요. 다시 끌 때는 알림의 '터치 통과 끄기'를 쓰세요."
            setLineSpacing(0f, 1.2f)
        })
        val buttons = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        buttons.addView(panelButton("취소", Palette.PANEL_FIELD, Color.WHITE) {
            panelConfirm.visibility = View.GONE
            panelMenu.visibility = View.VISIBLE
        })
        buttons.addView(panelButton("켜기", Palette.ACCENT, Palette.ON_ACCENT) {
            hidePanel(animated = false)
            prefs.clickThrough = true
            applySettings()
            actions.onClickThroughChanged()
        })
        panelConfirm.addView(buttons)

        panel.addView(panelMenu)
        panel.addView(panelConfirm)
        panelHolder.addView(panel)
    }

    private fun togglePanel() {
        if (anim != null) return
        if (panelHolder.visibility == View.VISIBLE) hidePanel(animated = true) else showPanel()
    }

    /** 창이 판보다 작으면 판이 다 보이도록 창을 잠시 늘린다. 닫을 때 원래 크기로 돌린다. */
    private fun showPanel() {
        panelMenu.visibility = View.VISIBLE
        panelConfirm.visibility = View.GONE
        moreActive.setColor(Palette.CHIP)
        panelHolder.visibility = View.VISIBLE
        panelHolder.alpha = 0f
        panelHolder.translationY = -dp(8).toFloat()
        panelHolder.animate().alpha(1f).translationY(0f).setDuration(200)
            .setInterpolator(DecelerateInterpolator()).withEndAction(null).start()

        panelHolder.measure(
            View.MeasureSpec.makeMeasureSpec(root.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val (_, sh) = screenSize()
        val needed = min(full.getChildAt(0).height + panelHolder.measuredHeight, sh)
        if (params.height <= 0 || params.height >= needed) return
        // 화면 아래로 넘치면 넘치는 만큼 창을 위로 올렸다가, 닫을 때 다시 내린다.
        val dy = max(0, params.y + needed - sh)
        panelRestore = intArrayOf(params.height, dy)
        animateWindow(intArrayOf(params.x, params.y - dy, params.width, needed), 200, DecelerateInterpolator(), onFrame = {}) {}
    }

    private fun hidePanel(animated: Boolean) {
        moreActive.setColor(Color.TRANSPARENT)
        if (panelHolder.visibility != View.VISIBLE) return
        panelHolder.animate().cancel()
        if (!animated) {
            panelHolder.visibility = View.GONE
            anim?.cancel()
            panelRestore?.let { (h, dy) ->
                params.y += dy
                params.height = h
                panelRestore = null
                clampToScreen()
                update()
            }
            return
        }
        panelHolder.animate().alpha(0f).translationY(-dp(6).toFloat()).setDuration(150).withEndAction {
            panelHolder.visibility = View.GONE
            val (h, dy) = panelRestore ?: return@withEndAction
            panelRestore = null
            animateWindow(intArrayOf(params.x, params.y + dy, params.width, h), 180, DecelerateInterpolator(), onFrame = {}) {}
        }.start()
    }

    private fun buildCompact() {
        stripLines.addView(currentLine)
        stripLines.addView(nextLine)
        compactView.addView(stripLines, LinearLayout.LayoutParams(0, WRAP, 1f))
        compactView.addView(iconButton(R.drawable.ic_minimize, "접기") { minimize() })
        compactView.setOnClickListener { setCompact(false) }
        compactView.setOnTouchListener(DragListener())
    }

    private fun candidateRow(c: Candidate, durationSec: Int, onClick: () -> Unit): TextView {
        val details = mutableListOf(c.source)
        when {
            c.synced != null -> details += "싱크"
            c.instrumental -> details += "연주곡"
            c.plain != null -> details += "일반"
        }
        if (c.durationSec >= 0) {
            val len = c.durationSec.roundToInt()
            val diff = if (durationSec > 0) " (%+d초)".format(len - durationSec) else ""
            details += "${len / 60}:${(len % 60).toString().padStart(2, '0')}$diff"
        }
        if (c.albumName.isNotBlank()) details += c.albumName
        return text(14f, Color.WHITE).apply {
            text = SpannableStringBuilder("${c.trackName} — ${c.artistName}\n").apply {
                val start = length
                append(details.joinToString(" · "))
                setSpan(ForegroundColorSpan(Palette.LYRIC_DIM), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(RelativeSizeSpan(0.85f), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = ripple(rounded(Palette.CHIP, 12))
            layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { setMargins(dp(10), dp(3), dp(10), dp(3)) }
            setOnClickListener { onClick() }
        }
    }

    fun closePicker() {
        picking = false
        showContentView()
        applyMode()
    }

    private fun showContentView() {
        body.removeAllViews()
        body.addView(if (content is Content.Synced) linesView else lyricsView)
    }

    /** 여러 줄 ↔ 얇은 띠. 창 크기를 새 모드의 크기로 부드럽게 바꾸면서 내용을 바꿔 끼운다. */
    private fun setCompact(on: Boolean) {
        if (anim != null) return
        prefs.compact = on
        compact = on
        hidePanel(animated = false)
        if (!attached || minimized || picking) {
            applyMode()
            return
        }
        val from = if (on) full else compactView
        val to = if (on) compactView else full
        val target = targetBounds(on)
        if (target[3] == WRAP) {
            compactView.measure(
                View.MeasureSpec.makeMeasureSpec(target[2], View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            target[3] = compactView.measuredHeight
        }
        if (params.height <= 0) params.height = root.height
        val startRadius = background.cornerRadius
        val endRadius = dp(if (on) RADIUS_COMPACT_DP else RADIUS_FULL_DP).toFloat()
        from.animate().alpha(0f).setDuration(90).start()
        animateWindow(target, 240, DecelerateInterpolator(), onFrame = { t ->
            background.cornerRadius = startRadius + (endRadius - startRadius) * t
        }) {
            from.animate().cancel()
            from.alpha = 1f
            applyMode()
            to.alpha = 0f
            to.animate().alpha(1f).setDuration(150).start()
        }
    }

    /** 현재 모드에 맞게 보일 영역과 창 크기를 정하고 내용을 다시 그린다. */
    private fun applyMode() {
        if (minimized) {
            render()
            return
        }
        val asCompact = compact && !picking
        full.visibility = if (asCompact) View.GONE else View.VISIBLE
        compactView.visibility = if (asCompact) View.VISIBLE else View.GONE
        background.cornerRadius = dp(if (asCompact) RADIUS_COMPACT_DP else RADIUS_FULL_DP).toFloat()

        val (x, y, w, h) = targetBounds(asCompact)
        params.x = x
        params.y = y
        params.width = w
        params.height = h
        clampToScreen()
        render()
        update()
    }

    /** 저장된 위치·크기. 저장된 적 없으면 기본값. 얇은 모드의 높이는 내용에 맞춘다(WRAP). */
    private fun targetBounds(asCompact: Boolean): IntArray {
        val (sw, _) = screenSize()
        val (x, y, w, h) = prefs.bounds(asCompact, landscape)
        val defaultW = min(sw - dp(32), dp(DEFAULT_MAX_W_DP))
        return intArrayOf(
            if (x >= 0) x else (sw - (if (w > 0) w else defaultW)) / 2,
            if (y >= 0) y else dp(if (asCompact) 80 else 120),
            if (w > 0) w else defaultW,
            if (asCompact) WRAP else if (h > 0) h else dp(280),
        )
    }

    private fun setContent(c: Content) {
        content = c
        index = -1
        if (c is Content.Synced) {
            linesView.removeAllViews()
            lineViews.clear()
            val font = prefs.fontSp.toFloat()
            for (l in c.lines) {
                val v = text(font, Color.WHITE).apply {
                    text = l.text.ifBlank { "♪" }
                    setLineSpacing(0f, 1.15f)
                    alpha = LINE_ALPHA_FAR
                }
                linesView.addView(v, LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(12) })
                lineViews += v
            }
        }
        if (!picking) showContentView()
        render()
        scrollView.scrollTo(0, 0)
    }

    private fun render() {
        if (picking) return
        if (content !is Content.Synced) {
            stripLines.animate().cancel()
            stripLines.alpha = 1f
            stripLines.translationY = 0f
        }
        when (val c = content) {
            is Content.Message -> {
                lyricsView.text = c.text
                currentLine.setTextColor(Color.WHITE)
                currentLine.text = c.text
                nextLine.text = ""
            }
            is Content.Plain -> {
                lyricsView.text = c.text
                currentLine.setTextColor(Color.WHITE)
                currentLine.text = "싱크 없는 가사예요"
                nextLine.text = "탭하면 펼쳐서 볼 수 있어요"
            }
            is Content.Synced -> renderSynced()
        }
    }

    private fun renderSynced() {
        val lines = (content as? Content.Synced)?.lines ?: return
        if (picking) return
        fun label(i: Int) = lines.getOrNull(i)?.text?.ifBlank { "♪" } ?: ""
        fun fillStrip() {
            currentLine.setTextColor(Palette.ACCENT)
            currentLine.text = if (index < 0) "♪" else label(index)
            nextLine.text = label(index + 1)
        }
        if (compact && attached && !minimized && currentLine.text.isNotEmpty()) {
            // 끝날 때의 index 로 채우므로, 줄이 빨리 바뀌어 앞 애니메이션이 끊겨도 마지막 줄이 남는다.
            stripLines.animate().alpha(0f).translationY(-dp(4).toFloat()).setDuration(110).withEndAction {
                fillStrip()
                stripLines.translationY = dp(4).toFloat()
                stripLines.animate().alpha(1f).translationY(0f).setDuration(160).withEndAction(null).start()
            }.start()
        } else {
            fillStrip()
        }
        if (compact) return

        // 글자 크기와 굵기는 그대로 두고 색과 밝기만 바꿔서, 줄이 바뀔 때 아래 줄이 출렁이지 않게 한다.
        for ((i, v) in lineViews.withIndex()) {
            val d = abs(i - index)
            val color = if (d == 0) Palette.ACCENT else Color.WHITE
            if (v.currentTextColor != color) v.setTextColor(color)
            val a = when (d) {
                0 -> 1f
                1 -> 0.55f
                2 -> 0.4f
                else -> LINE_ALPHA_FAR
            }
            if (v.alpha != a) v.animate().alpha(a).setDuration(250).start()
        }
        linesView.post {
            val v = lineViews.getOrNull(index) ?: return@post
            scrollView.smoothScrollTo(0, max(0, v.top - scrollView.height / 3))
        }
    }

    // ---------- 창 위치·크기 ----------

    private fun screenSize(): Pair<Int, Int> {
        val m = ctx.resources.displayMetrics
        return m.widthPixels to m.heightPixels
    }

    private fun isLandscape(): Boolean {
        val (sw, sh) = screenSize()
        return sw > sh
    }

    private fun clampToScreen() {
        val (sw, sh) = screenSize()
        if (!minimized) {
            params.width = params.width.coerceIn(dp(MIN_W_DP).coerceAtMost(sw), sw)
            if (params.height > 0) params.height = params.height.coerceIn(dp(MIN_H_DP).coerceAtMost(sh), sh)
        }
        val h = if (params.height > 0) params.height else max(root.height, dp(56))
        params.x = params.x.coerceIn(0, max(0, sw - params.width))
        params.y = params.y.coerceIn(0, max(0, sh - h))
    }

    private fun update() {
        if (attached) wm.updateViewLayout(root, params)
    }

    private fun saveBounds() {
        val asCompact = compact && !picking
        // 판 때문에 잠시 늘린 크기는 기억하지 않는다.
        val (h, dy) = panelRestore ?: intArrayOf(params.height, 0)
        prefs.saveBounds(asCompact, landscape, params.x, params.y + dy, params.width, if (asCompact) -1 else h)
    }

    /** 끌면 창을 옮기고, 거의 움직이지 않고 떼면 그 뷰의 클릭으로 처리한다. */
    private inner class DragListener : View.OnTouchListener {
        private var startX = 0
        private var startY = 0
        private var downX = 0f
        private var downY = 0f
        private var moved = false

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x; startY = params.y
                    downX = e.rawX; downY = e.rawY
                    moved = false
                    // 터치를 직접 처리하므로 눌림 물결은 손으로 켜고 끈다.
                    v.drawableHotspotChanged(e.x, e.y)
                    v.isPressed = true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!moved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        moved = true
                        v.isPressed = false
                    }
                    if (moved) {
                        params.x = startX + dx.toInt()
                        params.y = startY + dy.toInt()
                        clampToScreen()
                        update()
                    }
                }
                MotionEvent.ACTION_UP -> {
                    v.isPressed = false
                    when {
                        !moved -> v.performClick()
                        minimized -> snapToEdge()
                        else -> saveBounds()
                    }
                }
                MotionEvent.ACTION_CANCEL -> v.isPressed = false
            }
            return true
        }
    }

    private inner class ResizeListener : View.OnTouchListener {
        private var startW = 0
        private var startH = 0
        private var downX = 0f
        private var downY = 0f

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startW = params.width; startH = params.height
                    downX = e.rawX; downY = e.rawY
                }
                MotionEvent.ACTION_MOVE -> {
                    params.width = startW + (e.rawX - downX).toInt()
                    params.height = startH + (e.rawY - downY).toInt()
                    clampToScreen()
                    update()
                }
                MotionEvent.ACTION_UP -> saveBounds()
            }
            return true
        }
    }

    // ---------- 작은 도우미 ----------

    private fun dp(v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

    private fun text(sp: Float, color: Int) = TextView(ctx).apply {
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
    }

    private fun rounded(color: Int, radiusDp: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun glass(alpha: Int) = Color.argb(alpha, Palette.GLASS_R, Palette.GLASS_G, Palette.GLASS_B)

    /** 누르면 물결이 퍼지는 바탕. content 가 없으면 뷰 크기의 사각형 안에서 퍼진다. */
    private fun ripple(content: GradientDrawable?) =
        RippleDrawable(ColorStateList.valueOf(Palette.RIPPLE), content, if (content == null) rounded(Color.WHITE, 0) else null)

    private fun iconButton(res: Int, label: String, activeBg: GradientDrawable? = null, onClick: () -> Unit) =
        ImageView(ctx).apply {
            setImageResource(res)
            imageTintList = ColorStateList.valueOf(Palette.GLASS_ICON)
            contentDescription = label
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = RippleDrawable(ColorStateList.valueOf(Palette.RIPPLE), activeBg, ShapeDrawable(OvalShape()))
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            setOnClickListener { onClick() }
        }

    private fun chip(label: String, onClick: () -> Unit) = text(13f, Color.WHITE).apply {
        text = label
        setPadding(dp(12), dp(6), dp(12), dp(6))
        background = ripple(rounded(Palette.CHIP, 99))
        layoutParams = LinearLayout.LayoutParams(WRAP, WRAP).apply { marginEnd = dp(6) }
        setOnClickListener { onClick() }
    }

    private fun stepButton(label: String, description: String, onClick: () -> Unit) = text(22f, Color.WHITE).apply {
        text = label
        gravity = Gravity.CENTER
        contentDescription = description
        background = ripple(null)
        layoutParams = LinearLayout.LayoutParams(dp(52), MATCH)
        setOnClickListener { onClick() }
    }

    private fun divider() = View(ctx).apply {
        setBackgroundColor(Palette.PANEL_FIELD)
        layoutParams = LinearLayout.LayoutParams(dp(1), MATCH)
    }

    private fun tile(res: Int, label: String, color: Int, onClick: () -> Unit) = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(2), dp(9), dp(2), dp(7))
        background = ripple(rounded(Palette.PANEL_TILE, 12))
        layoutParams = LinearLayout.LayoutParams(0, WRAP, 1f).apply { setMargins(dp(3), 0, dp(3), 0) }
        addView(ImageView(ctx).apply {
            setImageResource(res)
            imageTintList = ColorStateList.valueOf(color)
        }, LinearLayout.LayoutParams(dp(24), dp(24)))
        addView(text(12f, color).apply {
            text = label
            gravity = Gravity.CENTER
            maxLines = 1
            setPadding(0, dp(4), 0, 0)
        })
        setOnClickListener { onClick() }
    }

    private fun panelButton(label: String, bg: Int, fg: Int, onClick: () -> Unit) = text(14f, fg).apply {
        text = label
        gravity = Gravity.CENTER
        background = ripple(rounded(bg, 10))
        layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply { setMargins(dp(3), 0, dp(3), 0) }
        setOnClickListener { onClick() }
    }

    companion object {
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
        private const val MIN_W_DP = 160
        private const val MIN_H_DP = 120
        private const val DEFAULT_MAX_W_DP = 480
        private const val OFFSET_STEP_MS = 500L
        private const val BUBBLE_DP = 48
        private const val RADIUS_FULL_DP = 18
        private const val RADIUS_COMPACT_DP = 22
        private const val LINE_ALPHA_FAR = 0.28f
    }
}
