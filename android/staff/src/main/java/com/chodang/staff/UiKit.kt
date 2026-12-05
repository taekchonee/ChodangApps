package com.chodang.staff

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.Window
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView

/**
 * 상용 제품급 Zero-Dependency Pure Android SDK(API 24+) UI 컴포넌트 킷.
 * 통합 디자인 시스템(Light Theme · Deep Emerald 시그니처) 토큰을 구현한다.
 */
object UiColors {
    val BG_CANVAS = Color.parseColor("#F4F6F9")
    val BG_SURFACE = Color.parseColor("#FFFFFF")
    val BG_SUBTLE = Color.parseColor("#EEF2F6")
    val BG_INPUT = Color.parseColor("#F8FAFC")
    val BORDER_SUBTLE = Color.parseColor("#E2E8F0")
    val BORDER_STRONG = Color.parseColor("#CBD5E1")

    val TEXT_PRIMARY = Color.parseColor("#0F172A")
    val TEXT_SECONDARY = Color.parseColor("#475569")
    val TEXT_MUTED = Color.parseColor("#94A3B8")

    val PRIMARY = Color.parseColor("#0D9488")
    val PRIMARY_PRESSED = Color.parseColor("#0F766E")
    val PRIMARY_LIGHT = Color.parseColor("#CCFBF1")
    val PRIMARY_SOFT_BG = Color.parseColor("#F0FDFA")

    val SUCCESS = Color.parseColor("#10B981")
    val SUCCESS_SOFT_BG = Color.parseColor("#ECFDF5")
    val SUCCESS_TEXT = Color.parseColor("#047857")

    val WARNING = Color.parseColor("#F59E0B")
    val WARNING_SOFT_BG = Color.parseColor("#FFFBEB")
    val WARNING_TEXT = Color.parseColor("#B45309")
    val WARNING_BORDER = Color.parseColor("#FDE68A")

    val DANGER = Color.parseColor("#EF4444")
    val DANGER_SOFT_BG = Color.parseColor("#FEF2F2")
    val DANGER_TEXT = Color.parseColor("#B91C1C")
    val DANGER_BORDER = Color.parseColor("#FECACA")

    val INFO = Color.parseColor("#2563EB")
    val INFO_SOFT_BG = Color.parseColor("#EFF6FF")
    val INFO_TEXT = Color.parseColor("#1D4ED8")
    val INFO_BORDER = Color.parseColor("#BFDBFE")

    val LTE_DOT = Color.parseColor("#0284C7")
    val LTE_SOFT_BG = Color.parseColor("#E0F2FE")
    val LTE_TEXT = Color.parseColor("#0369A1")

    val DARK_SURFACE = Color.parseColor("#0F172A")
    val ACCENT_EMERALD_LIGHT = Color.parseColor("#34D399")
    val RIPPLE_LIGHT = Color.parseColor("#1A0F172A")
    val RIPPLE_DARK = Color.parseColor("#33FFFFFF")
}

object UiKit {

    fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()
    fun dpF(ctx: Context, v: Float): Float = v * ctx.resources.displayMetrics.density

    /** 상단 상태바·하단 제스처 바 Edge-to-Edge 대응 (API 24~35+) */
    fun setupLightStatusBar(act: Activity) {
        val w = act.window
        w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false)
            w.statusBarColor = Color.TRANSPARENT
            w.navigationBarColor = Color.TRANSPARENT
            w.insetsController?.setSystemBarsAppearance(
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            )
        } else {
            w.statusBarColor = UiColors.BG_SURFACE
            if (Build.VERSION.SDK_INT >= 26) {
                w.navigationBarColor = UiColors.BG_CANVAS
            }
            @Suppress("DEPRECATION")
            var flags = w.decorView.systemUiVisibility or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            if (Build.VERSION.SDK_INT >= 26) {
                @Suppress("DEPRECATION")
                flags = flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            }
            @Suppress("DEPRECATION")
            w.decorView.systemUiVisibility = flags
        }
    }

    /** Android 15+ Edge-to-Edge 인셋을 상단 앱바(배경 확장)와 본문 하단(제스처 바·키보드)에 안전 반영 */
    fun applyEdgeToEdgeInsets(
        root: View,
        topViews: List<View>,
        bottomViews: List<View>,
        onTop: ((Int) -> Unit)? = null,
        onBottom: ((Int, Boolean) -> Unit)? = null
    ) {
        if (Build.VERSION.SDK_INT < 30) return
        val topBases = topViews.map { intArrayOf(it.paddingLeft, it.paddingTop, it.paddingRight, it.paddingBottom) }
        val botBases = bottomViews.map { intArrayOf(it.paddingLeft, it.paddingTop, it.paddingRight, it.paddingBottom) }
        val imeThreshold = dp(root.context, 80)
        root.setOnApplyWindowInsetsListener { _, insets ->
            val sys = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val ime = insets.getInsets(WindowInsets.Type.ime())
            val bottom = maxOf(sys.bottom, ime.bottom)
            val imeVisible = ime.bottom > sys.bottom + imeThreshold
            onTop?.invoke(sys.top)
            onBottom?.invoke(bottom, imeVisible)
            topViews.forEachIndexed { i, v ->
                val b = topBases[i]
                v.setPadding(b[0] + sys.left, b[1] + sys.top, b[2] + sys.right, b[3])
            }
            bottomViews.forEachIndexed { i, v ->
                val b = botBases[i]
                v.setPadding(b[0] + sys.left, b[1], b[2] + sys.right, b[3] + bottom)
            }
            insets
        }
        root.requestApplyInsets()
    }

    fun roundedBg(
        fill: Int,
        stroke: Int = Color.TRANSPARENT,
        strokePx: Int = 0,
        radiusPx: Float = 0f
    ): GradientDrawable = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = radiusPx
        if (strokePx > 0 && stroke != Color.TRANSPARENT) {
            setStroke(strokePx, stroke)
        }
    }

    fun topRoundedBg(fill: Int, topRadiusPx: Float): GradientDrawable = GradientDrawable().apply {
        setColor(fill)
        cornerRadii = floatArrayOf(
            topRadiusPx, topRadiusPx,
            topRadiusPx, topRadiusPx,
            0f, 0f, 0f, 0f
        )
    }

    fun rippleBg(
        fill: Int,
        stroke: Int = Color.TRANSPARENT,
        strokePx: Int = 0,
        radiusPx: Float = 0f,
        rippleColor: Int = UiColors.RIPPLE_LIGHT
    ): RippleDrawable {
        val content = roundedBg(fill, stroke, strokePx, radiusPx)
        val mask = roundedBg(Color.WHITE, radiusPx = radiusPx)
        return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
    }

    fun tintedIcon(ctx: Context, resId: Int, color: Int): Drawable? {
        val d = ctx.getDrawable(resId)?.mutate()
        d?.setTint(color)
        return d
    }

    fun iconView(ctx: Context, resId: Int, sizeDp: Int, color: Int, desc: String? = null): ImageView {
        val px = dp(ctx, sizeDp)
        return ImageView(ctx).apply {
            setImageDrawable(tintedIcon(ctx, resId, color))
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = desc
            layoutParams = LinearLayout.LayoutParams(px, px)
        }
    }

    fun text(
        ctx: Context,
        str: String,
        sizeSp: Float,
        color: Int = UiColors.TEXT_PRIMARY,
        bold: Boolean = false
    ): TextView = TextView(ctx).apply {
        text = str
        textSize = sizeSp
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    /** 20dp 라운드 · 소프트 보더 · 2dp 입체감 카드 */
    fun card(
        ctx: Context,
        fill: Int = UiColors.BG_SURFACE,
        stroke: Int = UiColors.BORDER_SUBTLE,
        strokeDp: Float = 1f,
        radiusDp: Int = 20,
        elevationDp: Float = 2f,
        padH: Int = 18,
        padV: Int = 16
    ): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(ctx, padH), dp(ctx, padV), dp(ctx, padH), dp(ctx, padV))
        background = roundedBg(fill, stroke, dpF(ctx, strokeDp).toInt().coerceAtLeast(1), dpF(ctx, radiusDp.toFloat()))
        elevation = dpF(ctx, elevationDp)
        outlineProvider = ViewOutlineProvider.BACKGROUND
        clipToPadding = false
    }

    /** 알약형 상태 배지 (단순 텍스트) */
    fun badge(
        ctx: Context,
        str: String,
        bgColor: Int,
        textColor: Int,
        borderColor: Int = Color.TRANSPARENT
    ): TextView = TextView(ctx).apply {
        text = str
        textSize = 12f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(textColor)
        gravity = Gravity.CENTER
        setPadding(dp(ctx, 10), dp(ctx, 4), dp(ctx, 10), dp(ctx, 4))
        background = roundedBg(bgColor, borderColor, if (borderColor != Color.TRANSPARENT) dp(ctx, 1) else 0, dpF(ctx, 999f))
    }

    /** 실시간 연결 상태 필 (6dp 컬러 도트 + 텍스트) */
    class StatusPill(ctx: Context) : LinearLayout(ctx) {
        private val dot: View
        private val label: TextView

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(ctx, 9), dp(ctx, 4), dp(ctx, 10), dp(ctx, 4))
            dot = View(ctx).apply {
                val sz = dp(ctx, 7)
                layoutParams = LayoutParams(sz, sz).apply { rightMargin = dp(ctx, 5) }
            }
            label = TextView(ctx).apply {
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                includeFontPadding = false
            }
            addView(dot)
            addView(label)
        }

        fun setState(text: String, dotColor: Int, bgColor: Int, textColor: Int) {
            label.text = text
            label.setTextColor(textColor)
            dot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(dotColor)
            }
            background = roundedBg(bgColor, radiusPx = dpF(context, 999f))
        }
    }

    enum class ButtonStyle { PRIMARY, SECONDARY, TONAL_PRIMARY, OUTLINE, DANGER, DANGER_SOFT, GHOST }

    /** 명확한 위계의 RippleDrawable 버튼 (선택적 선행 벡터 아이콘 포함) */
    fun button(
        ctx: Context,
        label: String,
        style: ButtonStyle = ButtonStyle.SECONDARY,
        iconRes: Int? = null,
        minHeightDp: Int = if (style == ButtonStyle.PRIMARY || style == ButtonStyle.DANGER) 50 else 48,
        textSizeSp: Float = if (style == ButtonStyle.PRIMARY || style == ButtonStyle.DANGER) 15.5f else 14.5f,
        onClick: () -> Unit
    ): LinearLayout {
        val fill: Int
        val stroke: Int
        val strokeDp: Float
        val textColor: Int
        val ripple: Int
        val radiusDp: Int

        when (style) {
            ButtonStyle.PRIMARY -> {
                fill = UiColors.PRIMARY; stroke = Color.TRANSPARENT; strokeDp = 0f
                textColor = Color.WHITE; ripple = UiColors.RIPPLE_DARK; radiusDp = 14
            }
            ButtonStyle.SECONDARY -> {
                fill = UiColors.BG_SUBTLE; stroke = Color.TRANSPARENT; strokeDp = 0f
                textColor = UiColors.TEXT_PRIMARY; ripple = UiColors.RIPPLE_LIGHT; radiusDp = 14
            }
            ButtonStyle.TONAL_PRIMARY -> {
                fill = UiColors.PRIMARY_SOFT_BG; stroke = UiColors.PRIMARY_LIGHT; strokeDp = 1f
                textColor = UiColors.PRIMARY_PRESSED; ripple = UiColors.RIPPLE_LIGHT; radiusDp = 14
            }
            ButtonStyle.OUTLINE -> {
                fill = UiColors.BG_SURFACE; stroke = UiColors.BORDER_STRONG; strokeDp = 1f
                textColor = UiColors.TEXT_PRIMARY; ripple = UiColors.RIPPLE_LIGHT; radiusDp = 12
            }
            ButtonStyle.DANGER -> {
                fill = UiColors.DANGER; stroke = Color.TRANSPARENT; strokeDp = 0f
                textColor = Color.WHITE; ripple = UiColors.RIPPLE_DARK; radiusDp = 14
            }
            ButtonStyle.DANGER_SOFT -> {
                fill = UiColors.DANGER_SOFT_BG; stroke = UiColors.DANGER_BORDER; strokeDp = 1f
                textColor = UiColors.DANGER_TEXT; ripple = UiColors.RIPPLE_LIGHT; radiusDp = 14
            }
            ButtonStyle.GHOST -> {
                fill = Color.TRANSPARENT; stroke = Color.TRANSPARENT; strokeDp = 0f
                textColor = UiColors.TEXT_SECONDARY; ripple = UiColors.RIPPLE_LIGHT; radiusDp = 12
            }
        }

        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            minimumHeight = dp(ctx, minHeightDp)
            setPadding(dp(ctx, 14), dp(ctx, 10), dp(ctx, 14), dp(ctx, 10))
            background = rippleBg(
                fill = fill,
                stroke = stroke,
                strokePx = if (strokeDp > 0f) dpF(ctx, strokeDp).toInt().coerceAtLeast(1) else 0,
                radiusPx = dpF(ctx, radiusDp.toFloat()),
                rippleColor = ripple
            )
            isClickable = true
            isFocusable = true
            if (iconRes != null) {
                addView(iconView(ctx, iconRes, 18, textColor).apply {
                    (layoutParams as? LinearLayout.LayoutParams)?.rightMargin = dp(ctx, 7)
                })
            }
            addView(TextView(ctx).apply {
                text = label
                textSize = textSizeSp
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(textColor)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            setOnClickListener { onClick() }
        }
    }

    /** 상단 앱바용 48×48dp 벡터 아이콘 버튼 (접근성 최소 터치 타깃 충족) */
    fun iconButton(
        ctx: Context,
        iconRes: Int,
        desc: String,
        iconColor: Int = UiColors.TEXT_PRIMARY,
        bgColor: Int = Color.TRANSPARENT,
        borderColor: Int = Color.TRANSPARENT,
        onClick: () -> Unit
    ): FrameLayout {
        val sz = dp(ctx, 48)
        return FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(sz, sz)
            background = rippleBg(
                fill = bgColor,
                stroke = borderColor,
                strokePx = if (borderColor != Color.TRANSPARENT) dp(ctx, 1) else 0,
                radiusPx = dpF(ctx, 14f),
                rippleColor = UiColors.RIPPLE_LIGHT
            )
            contentDescription = desc
            isClickable = true
            isFocusable = true
            val iv = ImageView(ctx).apply {
                val ic = dp(ctx, 21)
                layoutParams = FrameLayout.LayoutParams(ic, ic, Gravity.CENTER)
                setImageDrawable(tintedIcon(ctx, iconRes, iconColor))
                scaleType = ImageView.ScaleType.FIT_CENTER
                tag = "icon"
            }
            addView(iv)
            setOnClickListener { onClick() }
        }
    }

    fun updateIconButton(btn: FrameLayout, iconRes: Int, iconColor: Int, bgColor: Int, borderColor: Int = Color.TRANSPARENT, desc: String? = null) {
        val ctx = btn.context
        btn.background = rippleBg(
            fill = bgColor,
            stroke = borderColor,
            strokePx = if (borderColor != Color.TRANSPARENT) dp(ctx, 1) else 0,
            radiusPx = dpF(ctx, 12f),
            rippleColor = UiColors.RIPPLE_LIGHT
        )
        if (desc != null) btn.contentDescription = desc
        (btn.findViewWithTag<ImageView>("icon"))?.setImageDrawable(tintedIcon(ctx, iconRes, iconColor))
    }

    /** 모던 Pill 세그먼트 탭 컨트롤 (메인 탭 & 방송 대상 선택 공용) */
    class SegmentedControl(
        ctx: Context,
        labels: List<String>,
        initialIndex: Int = 0,
        private val heightDp: Int = 48,
        private val onSelect: (Int) -> Unit
    ) : LinearLayout(ctx) {

        var selectedIndex: Int = initialIndex
            private set

        private val items = mutableListOf<TextView>()

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val pad = dp(ctx, 4)
            setPadding(pad, pad, pad, pad)
            minimumHeight = dp(ctx, heightDp)
            background = roundedBg(UiColors.BORDER_SUBTLE, radiusPx = dpF(ctx, 14f))

            labels.forEachIndexed { idx, title ->
                val tv = TextView(ctx).apply {
                    text = title
                    textSize = if (labels.size >= 3) 14f else 15f
                    gravity = Gravity.CENTER
                    setPadding(dp(ctx, 8), dp(ctx, 8), dp(ctx, 8), dp(ctx, 8))
                    isClickable = true
                    isFocusable = true
                    outlineProvider = ViewOutlineProvider.BACKGROUND
                    setOnClickListener {
                        if (selectedIndex != idx) {
                            setSelected(idx)
                            onSelect(idx)
                        }
                    }
                }
                items += tv
                addView(tv, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
            }
            render()
        }

        fun setSelected(index: Int) {
            selectedIndex = index.coerceIn(0, (items.size - 1).coerceAtLeast(0))
            render()
        }

        fun setTabVisible(index: Int, visible: Boolean) {
            if (index !in items.indices) return
            items[index].visibility = if (visible) View.VISIBLE else View.GONE
            val visibleCount = items.count { it.visibility == View.VISIBLE }
            val sp = if (visibleCount >= 3) 14f else 15f
            items.forEach { it.textSize = sp }
            if (!visible && selectedIndex == index) {
                val firstVisible = items.indexOfFirst { it.visibility == View.VISIBLE }.coerceAtLeast(0)
                setSelected(firstVisible)
            }
        }

        private fun render() {
            items.forEachIndexed { idx, tv ->
                val active = idx == selectedIndex
                if (active) {
                    tv.setTextColor(UiColors.TEXT_PRIMARY)
                    tv.typeface = Typeface.DEFAULT_BOLD
                    tv.background = roundedBg(UiColors.BG_SURFACE, radiusPx = dpF(context, 10f))
                    tv.elevation = dpF(context, 2f)
                } else {
                    tv.setTextColor(UiColors.TEXT_SECONDARY)
                    tv.typeface = Typeface.DEFAULT
                    tv.background = null
                    tv.elevation = 0f
                }
            }
        }
    }

    /** 스타일링된 입력창 (포커스 시 에메랄드 테두리 전환) */
    fun inputField(
        ctx: Context,
        hintStr: String = "",
        initial: String = "",
        singleLine: Boolean = true,
        minLinesCount: Int = 1,
        inputTypeFlags: Int? = null
    ): EditText = EditText(ctx).apply {
        hint = hintStr
        setHintTextColor(UiColors.TEXT_MUTED)
        setText(initial)
        setTextColor(UiColors.TEXT_PRIMARY)
        textSize = 15.5f
        setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12))
        setSingleLine(singleLine)
        if (!singleLine) {
            minLines = minLinesCount
            gravity = Gravity.TOP or Gravity.START
        }
        if (inputTypeFlags != null) inputType = inputTypeFlags

        fun style(focused: Boolean) {
            background = roundedBg(
                fill = if (focused) UiColors.BG_SURFACE else UiColors.BG_INPUT,
                stroke = if (focused) UiColors.PRIMARY else UiColors.BORDER_STRONG,
                strokePx = dpF(ctx, if (focused) 1.5f else 1f).toInt().coerceAtLeast(1),
                radiusPx = dpF(ctx, 12f)
            )
        }
        style(false)
        setOnFocusChangeListener { _, hasFocus -> style(hasFocus) }
    }

    /** 깔끔한 에메랄드 토글 스위치 */
    fun styledSwitch(ctx: Context): Switch = Switch(ctx).apply {
        val trackOn = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(ctx, 999f)
            setColor(UiColors.PRIMARY)
            setSize(dp(ctx, 48), dp(ctx, 28))
        }
        val trackOff = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(ctx, 999f)
            setColor(UiColors.BORDER_STRONG)
            setSize(dp(ctx, 48), dp(ctx, 28))
        }
        val track = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_checked), trackOn)
            addState(intArrayOf(), trackOff)
        }
        val thumb = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.WHITE)
            setStroke(dp(ctx, 2), Color.TRANSPARENT)
            setSize(dp(ctx, 24), dp(ctx, 24))
        }
        trackDrawable = track
        thumbDrawable = thumb
        showText = false
    }

    /** 에메랄드 틴트 적용 SeekBar */
    fun styledSeekBar(ctx: Context, maxVal: Int, initialProgress: Int = 0): SeekBar = SeekBar(ctx).apply {
        max = maxVal
        progress = initialProgress.coerceIn(0, maxVal)
        progressTintList = ColorStateList.valueOf(UiColors.PRIMARY)
        thumbTintList = ColorStateList.valueOf(UiColors.PRIMARY)
        progressBackgroundTintList = ColorStateList.valueOf(UiColors.BORDER_SUBTLE)
    }

    /** 설정 카드 내부 1dp 헤어라인 구분선 */
    fun divider(ctx: Context, marginV: Int = 12): View = View(ctx).apply {
        setBackgroundColor(UiColors.BORDER_SUBTLE)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 1).coerceAtLeast(1)).apply {
            topMargin = dp(ctx, marginV)
            bottomMargin = dp(ctx, marginV)
        }
    }

    /** 클릭 가능한 설정 리스트 행 (우측 chevron 아이콘) */
    fun actionRow(ctx: Context, title: String, subtitle: String? = null, onClick: () -> Unit): LinearLayout {
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(ctx, 48)
            setPadding(dp(ctx, 4), dp(ctx, 8), dp(ctx, 2), dp(ctx, 8))
            background = rippleBg(Color.TRANSPARENT, radiusPx = dpF(ctx, 10f), rippleColor = UiColors.RIPPLE_LIGHT)
            isClickable = true
            isFocusable = true

            val textCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            textCol.addView(text(ctx, title, 15f, UiColors.TEXT_PRIMARY, bold = true))
            if (!subtitle.isNullOrEmpty()) {
                textCol.addView(text(ctx, subtitle, 12.5f, UiColors.TEXT_SECONDARY).apply {
                    setPadding(0, dp(ctx, 2), 0, 0)
                })
            }
            addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(iconView(ctx, R.drawable.ic_chevron_right, 18, UiColors.TEXT_MUTED))
            setOnClickListener { onClick() }
        }
    }

    /** 접기/펼치기 아코디언 섹션 (Tier 3 기본 접힘 용도) */
    fun accordionSection(
        ctx: Context,
        title: String,
        subtitle: String? = null,
        iconRes: Int = R.drawable.ic_settings,
        initiallyExpanded: Boolean = false,
        buildBody: (LinearLayout) -> Unit
    ): LinearLayout {
        val wrapper = card(ctx, fill = UiColors.BG_SURFACE, stroke = UiColors.BORDER_SUBTLE, radiusDp = 20, elevationDp = 1.5f, padH = 0, padV = 0)
        var expanded = initiallyExpanded

        val chevron = iconView(ctx, R.drawable.ic_chevron_down, 20, UiColors.TEXT_SECONDARY).apply {
            rotation = if (expanded) 180f else 0f
        }
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(ctx, 54)
            setPadding(dp(ctx, 18), dp(ctx, 14), dp(ctx, 16), dp(ctx, 14))
            background = rippleBg(Color.TRANSPARENT, radiusPx = dpF(ctx, 20f), rippleColor = UiColors.RIPPLE_LIGHT)
            isClickable = true
            isFocusable = true

            addView(iconView(ctx, iconRes, 19, UiColors.TEXT_SECONDARY).apply {
                (layoutParams as? LinearLayout.LayoutParams)?.rightMargin = dp(ctx, 10)
            })
            val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            col.addView(text(ctx, title, 15f, UiColors.TEXT_PRIMARY, bold = true))
            if (!subtitle.isNullOrEmpty()) {
                col.addView(text(ctx, subtitle, 12f, UiColors.TEXT_MUTED).apply {
                    setPadding(0, dp(ctx, 2), 0, 0)
                })
            }
            addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(chevron)
        }

        val body = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 18), dp(ctx, 4), dp(ctx, 18), dp(ctx, 18))
            visibility = if (expanded) View.VISIBLE else View.GONE
        }
        body.addView(divider(ctx, marginV = 0).apply {
            (layoutParams as? LinearLayout.LayoutParams)?.bottomMargin = dp(ctx, 14)
        })
        buildBody(body)

        header.setOnClickListener {
            expanded = !expanded
            body.visibility = if (expanded) View.VISIBLE else View.GONE
            chevron.animate().rotation(if (expanded) 180f else 0f).setDuration(180).start()
        }

        wrapper.addView(header)
        wrapper.addView(body)
        return wrapper
    }

    /**
     * 모던 바텀시트 Dialog (상단 24dp 라운드 + 드래그 핸들 + 부드러운 슬라이드 진입).
     * 반환된 Dialog는 취소 가능하며, buildContent에 (bodyLayout, dialog)를 넘겨준다.
     */
    fun showBottomSheet(
        act: Activity,
        title: String,
        subtitle: String? = null,
        scrollable: Boolean = false,
        buildContent: (LinearLayout, Dialog) -> Unit
    ): Dialog? {
        if (act.isFinishing || act.isDestroyed) return null
        val dialog = Dialog(act)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(true)

        val sheet = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            background = topRoundedBg(UiColors.BG_SURFACE, dpF(act, 24f))
            setPadding(dp(act, 20), dp(act, 10), dp(act, 20), dp(act, 24))
        }

        // 드래그 핸들
        val handle = View(act).apply {
            background = roundedBg(UiColors.BORDER_STRONG, radiusPx = dpF(act, 999f))
            layoutParams = LinearLayout.LayoutParams(dp(act, 38), dp(act, 4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(act, 16)
            }
        }
        sheet.addView(handle)

        // 헤더
        sheet.addView(text(act, title, 18.5f, UiColors.TEXT_PRIMARY, bold = true))
        if (!subtitle.isNullOrEmpty()) {
            sheet.addView(text(act, subtitle, 13f, UiColors.TEXT_SECONDARY).apply {
                setPadding(0, dp(act, 4), 0, 0)
            })
        }

        val content = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(act, 14), 0, 0)
        }
        buildContent(content, dialog)

        if (scrollable) {
            val maxH = (act.resources.displayMetrics.heightPixels * 0.62f).toInt()
            val scroller = ScrollView(act).apply {
                addView(content)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            // 높이가 과도하게 커지지 않도록 최대 높이 래퍼
            val holder = object : FrameLayout(act) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    val hSpec = MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST)
                    super.onMeasure(widthMeasureSpec, hSpec)
                }
            }
            holder.addView(scroller)
            sheet.addView(holder)
        } else {
            sheet.addView(content)
        }

        dialog.setContentView(sheet)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.45f)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            if (Build.VERSION.SDK_INT >= 30) {
                val baseBottom = dp(act, 24)
                sheet.setOnApplyWindowInsetsListener { v, insets ->
                    val nav = insets.getInsets(WindowInsets.Type.navigationBars() or WindowInsets.Type.ime())
                    v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, baseBottom + nav.bottom)
                    insets
                }
            }
        }

        sheet.translationY = dpF(act, 70f)
        sheet.alpha = 0f
        dialog.show()
        sheet.animate().translationY(0f).alpha(1f).setDuration(200).start()
        return dialog
    }
}
