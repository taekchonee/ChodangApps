package com.chodang.servemark

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView

/**
 * 서빙 매니저 공통 UI 토큰 및 순수 Android SDK (API 24+) 컴포넌트 빌더.
 * 외부 라이브러리 없이 상용 등급 카드·리플 버튼·벡터 아이콘·스위치를 구성한다.
 */
object UiKit {

    object C {
        val bgCanvas = Color.parseColor("#F4F6F9")
        val bgSurface = Color.parseColor("#FFFFFF")
        val bgSubtle = Color.parseColor("#EEF2F6")
        val bgInset = Color.parseColor("#F8FAFC")
        val borderSubtle = Color.parseColor("#E2E8F0")
        val borderStrong = Color.parseColor("#CBD5E1")

        val textPrimary = Color.parseColor("#0F172A")
        val textSecondary = Color.parseColor("#475569")
        val textMuted = Color.parseColor("#94A3B8")

        val primary = Color.parseColor("#0D9488")
        val primaryPressed = Color.parseColor("#0F766E")
        val primaryLight = Color.parseColor("#CCFBF1")
        val primarySoftBg = Color.parseColor("#F0FDFA")
        val primarySoftBorder = Color.parseColor("#99F6E4")

        val success = Color.parseColor("#10B981")
        val successSoftBg = Color.parseColor("#ECFDF5")
        val successText = Color.parseColor("#047857")

        val warning = Color.parseColor("#F59E0B")
        val warningSoftBg = Color.parseColor("#FFFBEB")
        val warningText = Color.parseColor("#B45309")

        val danger = Color.parseColor("#EF4444")
        val dangerSoftBg = Color.parseColor("#FEF2F2")
        val dangerIconBg = Color.parseColor("#FEE2E2")
        val dangerBorder = Color.parseColor("#FECACA")
        val dangerText = Color.parseColor("#B91C1C")
        val dangerTitle = Color.parseColor("#991B1B")

        val darkSurface = Color.parseColor("#0F172A")
        val darkText = Color.parseColor("#E2E8F0")

        val rippleLight = Color.parseColor("#1A0F172A")
        val rippleDark = Color.parseColor("#33FFFFFF")
    }

    fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()
    fun dpF(ctx: Context, v: Float): Float = v * ctx.resources.displayMetrics.density

    fun applyLightStatusBar(activity: Activity, bgColor: Int = C.bgSurface) {
        val w = activity.window
        w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            w.setDecorFitsSystemWindows(false)
            w.statusBarColor = Color.TRANSPARENT
            w.navigationBarColor = Color.TRANSPARENT
            w.insetsController?.setSystemBarsAppearance(
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
            )
        } else {
            w.statusBarColor = bgColor
            @Suppress("DEPRECATION")
            var flags = w.decorView.systemUiVisibility or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                w.navigationBarColor = C.bgCanvas
                @Suppress("DEPRECATION")
                flags = flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            }
            @Suppress("DEPRECATION")
            w.decorView.systemUiVisibility = flags
        }
    }

    /** Android 15+ Edge-to-Edge 시스템 바 인셋을 상단 바 및 하단 스크롤 영역에 안전하게 반영 */
    fun applyEdgeToEdgeInsets(root: View, topView: View, bottomView: View) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val topBase = intArrayOf(topView.paddingLeft, topView.paddingTop, topView.paddingRight, topView.paddingBottom)
        val botBase = intArrayOf(bottomView.paddingLeft, bottomView.paddingTop, bottomView.paddingRight, bottomView.paddingBottom)
        root.setOnApplyWindowInsetsListener { _, insets ->
            val sys = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            topView.setPadding(topBase[0] + sys.left, topBase[1] + sys.top, topBase[2] + sys.right, topBase[3])
            bottomView.setPadding(botBase[0] + sys.left, botBase[1], botBase[2] + sys.right, botBase[3] + sys.bottom)
            insets
        }
        root.requestApplyInsets()
    }

    fun rounded(
        ctx: Context,
        fill: Int,
        radiusDp: Int,
        strokeColor: Int? = null,
        strokeWidthDp: Float = 1f,
    ): GradientDrawable = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dpF(ctx, radiusDp.toFloat())
        if (strokeColor != null) setStroke(dpF(ctx, strokeWidthDp).toInt().coerceAtLeast(1), strokeColor)
    }

    fun ripple(
        ctx: Context,
        fill: Int,
        radiusDp: Int,
        strokeColor: Int? = null,
        strokeWidthDp: Float = 1f,
        darkSurface: Boolean = false,
    ): RippleDrawable {
        val content = rounded(ctx, fill, radiusDp, strokeColor, strokeWidthDp)
        val mask = rounded(ctx, Color.WHITE, radiusDp)
        return RippleDrawable(
            ColorStateList.valueOf(if (darkSurface) C.rippleDark else C.rippleLight),
            content,
            mask,
        )
    }

    fun vectorIcon(ctx: Context, resId: Int, sizeDp: Int, tint: Int, desc: String? = null): ImageView =
        ImageView(ctx).apply {
            val d = ctx.getDrawable(resId)?.mutate()
            d?.setTint(tint)
            setImageDrawable(d)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = desc
            layoutParams = LinearLayout.LayoutParams(dp(ctx, sizeDp), dp(ctx, sizeDp))
        }

    fun card(
        ctx: Context,
        bg: Int = C.bgSurface,
        border: Int = C.borderSubtle,
        borderWidthDp: Float = 1f,
        radiusDp: Int = 20,
        padH: Int = 18,
        padV: Int = 16,
        elevationDp: Float = 2f,
        body: LinearLayout.() -> Unit = {},
    ): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(ctx, bg, radiusDp, border, borderWidthDp)
        outlineProvider = ViewOutlineProvider.BACKGROUND
        elevation = dpF(ctx, elevationDp)
        setPadding(dp(ctx, padH), dp(ctx, padV), dp(ctx, padH), dp(ctx, padV))
        body()
    }

    fun actionButton(
        ctx: Context,
        label: String,
        iconRes: Int? = null,
        fill: Int = C.bgSubtle,
        textColor: Int = C.textPrimary,
        strokeColor: Int? = null,
        radiusDp: Int = 14,
        heightDp: Int = 48,
        textSp: Float = 14f,
        darkSurface: Boolean = false,
        onClick: () -> Unit,
    ): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        minimumHeight = dp(ctx, heightDp)
        setPadding(dp(ctx, 14), dp(ctx, 10), dp(ctx, 14), dp(ctx, 10))
        background = ripple(ctx, fill, radiusDp, strokeColor, 1f, darkSurface)
        isClickable = true
        isFocusable = true
        if (iconRes != null) {
            addView(vectorIcon(ctx, iconRes, 18, textColor).apply {
                layoutParams = LinearLayout.LayoutParams(dp(ctx, 18), dp(ctx, 18)).apply {
                    rightMargin = dp(ctx, 7)
                }
            })
        }
        addView(TextView(ctx).apply {
            text = label
            textSize = textSp
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textColor)
            maxLines = 1
        })
        setOnClickListener { onClick() }
    }

    fun pill(
        ctx: Context,
        label: String,
        bg: Int,
        textColor: Int,
        strokeColor: Int? = null,
        textSp: Float = 12f,
        padH: Int = 10,
        padV: Int = 5,
    ): TextView = TextView(ctx).apply {
        text = label
        textSize = textSp
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(textColor)
        gravity = Gravity.CENTER
        setPadding(dp(ctx, padH), dp(ctx, padV), dp(ctx, padH), dp(ctx, padV))
        background = rounded(ctx, bg, 999, strokeColor, 1f)
        maxLines = 1
    }

    fun styledSwitch(ctx: Context): Switch = Switch(ctx).apply {
        thumbTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(C.primary, Color.WHITE),
        )
        trackTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(Color.parseColor("#99F6E4"), C.borderStrong),
        )
    }

    fun divider(ctx: Context, topDp: Int = 12, bottomDp: Int = 12): View = View(ctx).apply {
        setBackgroundColor(C.borderSubtle)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 1).coerceAtLeast(1)).apply {
            topMargin = dp(ctx, topDp)
            bottomMargin = dp(ctx, bottomDp)
        }
    }

    fun matchWrap() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    fun wrapWrap() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
}
