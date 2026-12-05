package com.chodang.servemark

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/**
 * 서빙 매니저 대시보드.
 * - Tier 1: 서비스 가동 상태 히어로, 3열 KPI(직원 폰·서빙 대기·주방 화면 주소), 실시간 대기열 필
 * - Tier 2: 주방 음성 방송·메뉴 축약 읽기 스위치, 방송 시험·서빙 표시 초기화
 * - Tier 3: 고급 · 개발자 진단 (기본 접힘 — 원시 로그·패키지 목록·화면 구조 격리)
 */
class MainActivity : Activity() {

    private lateinit var marks: Marks
    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 1500)
        }
    }

    // Top bar
    private lateinit var versionPill: TextView
    private lateinit var updatePill: TextView

    // Hero status card
    private lateinit var heroCard: LinearLayout
    private lateinit var heroIconCircle: FrameLayout
    private lateinit var heroIcon: ImageView
    private lateinit var heroTitle: TextView
    private lateinit var heroSub: TextView
    private lateinit var heroCta: LinearLayout

    // 3-column KPI strip
    private lateinit var kpiPhonesVal: TextView
    private var kpiPhonesCard: View? = null
    private lateinit var kpiQueueVal: TextView
    private lateinit var kpiKdsAddr: TextView
    private lateinit var kpiKdsHint: TextView

    // Live serving queue strip
    private lateinit var queueServedBadge: TextView
    private lateinit var queueRow: LinearLayout
    private var lastQueueSnapshot: String? = null

    // Tier 2 switches & settings
    private lateinit var switchAnnounce: Switch
    private lateinit var switchMenu: Switch
    private lateinit var receiptSkipValText: TextView
    private var syncingSwitches = false

    // Tier 3 collapsible developer diagnostics (COLLAPSED by default)
    private var diagExpanded = false
    private lateinit var diagChevron: ImageView
    private lateinit var diagBody: LinearLayout
    private lateinit var diagOverlayBtn: LinearLayout
    private lateinit var diagOverlayBtnText: TextView
    private lateinit var diagInfo: TextView
    private lateinit var diagLog: TextView

    private fun dp(v: Int) = UiKit.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        marks = Marks(this)
        UiKit.applyLightStatusBar(this, UiKit.C.bgSurface)
        setContentView(buildRoot())
        refresh()
        checkUpdateSilently()
    }

    override fun onResume() {
        super.onResume()
        handler.post(tick)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(tick)
    }

    // =========================================================================
    // UI 조립
    // =========================================================================

    private fun buildRoot(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.C.bgCanvas)
        }
        val appBar = buildAppBar()
        root.addView(appBar, UiKit.matchWrap())
        root.addView(View(this).apply { setBackgroundColor(UiKit.C.borderSubtle) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1)))

        val wide = resources.configuration.screenWidthDp >= 700
        val padH = if (wide) 20 else 16

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(padH), dp(16), dp(padH), dp(28))
        }
        content.addView(buildHeroCard(), UiKit.matchWrap())
        content.addView(buildKpiStrip(), UiKit.matchWrap().apply { topMargin = dp(12) })
        content.addView(buildQueueCard(), UiKit.matchWrap().apply { topMargin = dp(12) })
        content.addView(buildSwitchCard(), UiKit.matchWrap().apply { topMargin = dp(12) })
        content.addView(buildQuickActions(), UiKit.matchWrap().apply { topMargin = dp(12) })
        content.addView(buildDiagnosticsAccordion(), UiKit.matchWrap().apply { topMargin = dp(16) })

        val centeredHolder = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val maxW = if (wide) minOf(dp(760), resources.displayMetrics.widthPixels) else ViewGroup.LayoutParams.MATCH_PARENT
            addView(content, LinearLayout.LayoutParams(maxW, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            addView(centeredHolder, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        UiKit.applyEdgeToEdgeInsets(root, appBar, scroll)
        return root
    }

    private fun buildAppBar(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(UiKit.C.bgSurface)
        minimumHeight = dp(56)
        setPadding(dp(16), dp(10), dp(16), dp(10))

        // 미니 브랜드 엠블럼
        val badge = FrameLayout(this@MainActivity).apply {
            background = UiKit.rounded(this@MainActivity, UiKit.C.primary, 10)
            addView(
                UiKit.vectorIcon(this@MainActivity, R.drawable.ic_check_circle, 18, Color.WHITE, "서빙 매니저"),
                FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER),
            )
        }
        addView(badge, LinearLayout.LayoutParams(dp(30), dp(30)).apply { rightMargin = dp(10) })

        addView(TextView(this@MainActivity).apply {
            text = "서빙 매니저"
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiKit.C.textPrimary)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        updatePill = TextView(this@MainActivity).apply {
            text = "업데이트"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = UiKit.ripple(this@MainActivity, UiKit.C.primary, 999, darkSurface = true)
            visibility = View.GONE
            setOnClickListener { runUpdate() }
        }
        addView(updatePill, UiKit.wrapWrap().apply { rightMargin = dp(8) })

        val curVer = runCatching { Updater(this@MainActivity, "serve-mark.apk").currentCode() }.getOrDefault(0L)
        versionPill = UiKit.pill(this@MainActivity, "v1.$curVer", UiKit.C.bgSubtle, UiKit.C.textSecondary)
        addView(versionPill, UiKit.wrapWrap())
    }

    private fun buildHeroCard(): View {
        heroCard = UiKit.card(
            this,
            bg = UiKit.C.primarySoftBg,
            border = UiKit.C.success,
            borderWidthDp = 1.5f,
            radiusDp = 20,
            padH = 18,
            padV = 18,
            elevationDp = 2f,
        )

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        heroIcon = UiKit.vectorIcon(this, R.drawable.ic_check_circle, 24, UiKit.C.primary, "서비스 상태")
        heroIconCircle = FrameLayout(this).apply {
            background = UiKit.rounded(this@MainActivity, UiKit.C.primaryLight, 999)
            addView(heroIcon, FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER))
        }
        topRow.addView(heroIconCircle, LinearLayout.LayoutParams(dp(44), dp(44)).apply { rightMargin = dp(14) })

        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        heroTitle = TextView(this).apply {
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiKit.C.textPrimary)
        }
        heroSub = TextView(this).apply {
            textSize = 13f
            setTextColor(UiKit.C.textSecondary)
            setPadding(0, dp(3), 0, 0)
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        texts.addView(heroTitle)
        texts.addView(heroSub)
        topRow.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        heroCard.addView(topRow, UiKit.matchWrap())

        heroCta = UiKit.actionButton(
            this,
            label = "접근성 켜기",
            iconRes = R.drawable.ic_settings,
            fill = UiKit.C.danger,
            textColor = Color.WHITE,
            radiusDp = 14,
            heightDp = 50,
            textSp = 15f,
            darkSurface = true,
        ) {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        heroCard.addView(heroCta, UiKit.matchWrap().apply { topMargin = dp(14) })
        return heroCard
    }

    private fun buildKpiStrip(): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

        // KPI 1: 직원 폰 연결
        val c1 = UiKit.card(this, radiusDp = 18, padH = 14, padV = 14, elevationDp = 2f) {
            background = UiKit.ripple(this@MainActivity, UiKit.C.bgSurface, 18, UiKit.C.borderSubtle, 1f)
            isClickable = true
            isFocusable = true
            addView(TextView(this@MainActivity).apply {
                text = "직원 폰 연결"
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(UiKit.C.textSecondary)
                maxLines = 1
            })
            kpiPhonesVal = TextView(this@MainActivity).apply {
                text = "0대"
                textSize = 24f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(UiKit.C.textMuted)
                setPadding(0, dp(6), 0, 0)
                maxLines = 1
            }
            addView(kpiPhonesVal)
            addView(TextView(this@MainActivity).apply {
                text = "눌러서 보기"
                textSize = 12.5f
                setTextColor(UiKit.C.primary)
                setPadding(0, dp(2), 0, 0)
                maxLines = 1
            })
            setOnClickListener { showPhoneList() }
        }

        // KPI 2: 서빙 대기
        val c2 = UiKit.card(this, radiusDp = 18, padH = 14, padV = 14, elevationDp = 2f) {
            addView(TextView(this@MainActivity).apply {
                text = "서빙 대기"
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(UiKit.C.textSecondary)
                maxLines = 1
            })
            kpiQueueVal = TextView(this@MainActivity).apply {
                text = "0건"
                textSize = 24f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(UiKit.C.success)
                setPadding(0, dp(6), 0, 0)
                maxLines = 1
            }
            addView(kpiQueueVal)
        }

        // KPI 3: 주방 화면 주소 (원탭 복사)
        val c3 = UiKit.card(this, radiusDp = 18, padH = 14, padV = 14, elevationDp = 2f) {
            background = UiKit.ripple(this@MainActivity, UiKit.C.bgSurface, 18, UiKit.C.borderSubtle, 1f)
            isClickable = true
            isFocusable = true
            val headerRow = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            headerRow.addView(TextView(this@MainActivity).apply {
                text = "주방 화면"
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(UiKit.C.textSecondary)
                maxLines = 1
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            headerRow.addView(UiKit.vectorIcon(this@MainActivity, R.drawable.ic_copy, 15, UiKit.C.primary, "주소 복사"))
            addView(headerRow, UiKit.matchWrap())

            kpiKdsAddr = TextView(this@MainActivity).apply {
                text = "-"
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(UiKit.C.textPrimary)
                setPadding(0, dp(8), 0, 0)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            addView(kpiKdsAddr)

            kpiKdsHint = TextView(this@MainActivity).apply {
                text = "눌러서 복사"
                textSize = 12.5f
                setTextColor(UiKit.C.primary)
                setPadding(0, dp(2), 0, 0)
                maxLines = 1
            }
            addView(kpiKdsHint)

            setOnClickListener { copyKdsAddress() }
        }

        val lp = { left: Int ->
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                if (left > 0) leftMargin = dp(left)
            }
        }
        kpiPhonesCard = c1
        row.addView(c1, lp(0))
        row.addView(c2, lp(10))
        row.addView(c3, lp(10))
        return row
    }

    private fun buildQueueCard(): View = UiKit.card(this, radiusDp = 20, padH = 18, padV = 16, elevationDp = 2f) {
        val top = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        top.addView(TextView(this@MainActivity).apply {
            text = "서빙 대기 순서"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiKit.C.textPrimary)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        queueServedBadge = UiKit.pill(this@MainActivity, "", UiKit.C.successSoftBg, UiKit.C.successText)
        queueServedBadge.visibility = View.GONE
        top.addView(queueServedBadge, UiKit.wrapWrap())
        addView(top, UiKit.matchWrap())

        queueRow = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(2))
        }
        val hScroll = HorizontalScrollView(this@MainActivity).apply {
            isHorizontalScrollBarEnabled = false
            addView(queueRow, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        addView(hScroll, UiKit.matchWrap())
    }

    private fun buildSwitchCard(): View = UiKit.card(this, radiusDp = 20, padH = 18, padV = 16, elevationDp = 2f) {
        addView(TextView(this@MainActivity).apply {
            text = "운영 설정"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiKit.C.textPrimary)
            setPadding(0, 0, 0, dp(10))
        })

        // Switch 1: 주방 음성 방송
        switchAnnounce = UiKit.styledSwitch(this@MainActivity).apply {
            setOnCheckedChangeListener { _, isChecked ->
                if (syncingSwitches) return@setOnCheckedChangeListener
                val s = ServeService.instance
                if (s == null) {
                    toast("먼저 접근성에서 '서빙매니저(서빙 표시)'를 켜 주세요")
                    syncingSwitches = true
                    this.isChecked = !isChecked
                    syncingSwitches = false
                    return@setOnCheckedChangeListener
                }
                s.announcer.enabled = isChecked
            }
        }
        addView(buildSwitchRow(
            title = "주방 음성 방송",
            sub = "새 주문·추가 주문을 주방 스피커와 직원 폰으로 안내",
            sw = switchAnnounce,
        ))

        addView(UiKit.divider(this@MainActivity, 12, 12))

        // Switch 2: 신규주문 메뉴 축약 읽기
        switchMenu = UiKit.styledSwitch(this@MainActivity).apply {
            setOnCheckedChangeListener { _, isChecked ->
                if (syncingSwitches) return@setOnCheckedChangeListener
                marks.announceMenu = isChecked
                Diag.add("신규주문 메뉴 읽기: ${if (isChecked) "켬" else "끔"}")
            }
        }
        addView(buildSwitchRow(
            title = "신규주문 메뉴 축약 읽기",
            sub = "긴 메뉴명을 짧은 약어로 빠르게 안내",
            sw = switchMenu,
        ))

        addView(UiKit.divider(this@MainActivity, 12, 12))

        val shortsRow = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            isClickable = true
            isFocusable = true
            val texts = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(TextView(this@MainActivity).apply {
                text = "메뉴 축약어 설정"
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(UiKit.C.textPrimary)
            })
            texts.addView(TextView(this@MainActivity).apply {
                text = "메뉴명=축약어 (예: 한우미역국=한미)"
                textSize = 12.5f
                setTextColor(UiKit.C.textSecondary)
                setPadding(0, dp(2), 0, 0)
            })
            addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(12) })
            addView(TextView(this@MainActivity).apply {
                text = "설정 >"
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(UiKit.C.primary)
            })
            setOnClickListener { showMenuShortsDialog() }
        }
        addView(shortsRow)

        addView(UiKit.divider(this@MainActivity, 12, 12))

        val receiptSkipRow = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            isClickable = true
            isFocusable = true
            val texts = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(TextView(this@MainActivity).apply {
                text = "영수증 자동 닫기 대기초"
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(UiKit.C.textPrimary)
            })
            texts.addView(TextView(this@MainActivity).apply {
                text = "조리완료 뒤 주문창 자동 닫기 지연 (0이면 끔)"
                textSize = 12.5f
                setTextColor(UiKit.C.textSecondary)
                setPadding(0, dp(2), 0, 0)
            })
            addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(12) })
            receiptSkipValText = TextView(this@MainActivity).apply {
                text = if (marks.receiptSkipSec > 0) "${marks.receiptSkipSec}초 >" else "끔 >"
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(UiKit.C.primary)
            }
            addView(receiptSkipValText)
            setOnClickListener { showReceiptSkipDialog() }
        }
        addView(receiptSkipRow)
    }

    private fun showReceiptSkipDialog() {
        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            textSize = 16f
            setTextColor(UiKit.C.textPrimary)
            setText(marks.receiptSkipSec.toString())
            setSelection(text.length)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        AlertDialog.Builder(this)
            .setTitle("영수증 자동 닫기 대기초")
            .setMessage("0~30초 사이 숫자를 입력해 주세요. (0이면 자동 닫기 끔)")
            .setView(input)
            .setPositiveButton("저장") { _, _ ->
                val v = (input.text.toString().trim().toIntOrNull() ?: marks.receiptSkipSec).coerceIn(0, 30)
                marks.receiptSkipSec = v
                receiptSkipValText.text = if (v > 0) "${v}초 >" else "끔 >"
                Diag.add("영수증 자동 닫기 대기초: ${v}초")
                toast(if (v > 0) "${v}초 뒤 자동 닫기로 저장했어요" else "자동 닫기를 껐어요")
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun showMenuShortsDialog() {
        val current = LinkedHashMap(RemoteConfig.defaultMenuShorts())
        runCatching {
            val raw = marks.menuShortsJson
            if (raw.isNotBlank()) {
                val o = org.json.JSONObject(raw)
                o.keys().forEach { k -> current[k] = o.optString(k) }
            }
        }
        val input = EditText(this).apply {
            minLines = 5
            maxLines = 10
            textSize = 14f
            setTextColor(UiKit.C.textPrimary)
            setText(current.entries.joinToString("\n") { "${it.key}=${it.value}" })
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        AlertDialog.Builder(this)
            .setTitle("메뉴 축약어 설정")
            .setMessage("한 줄에 하나씩 '메뉴명=축약어' 형식으로 입력해 주세요.")
            .setView(input)
            .setPositiveButton("저장") { _, _ ->
                val obj = org.json.JSONObject()
                input.text.toString().lines().forEach { line ->
                    val idx = line.indexOf('=')
                    if (idx > 0) {
                        val k = line.substring(0, idx).trim()
                        val v = line.substring(idx + 1).trim()
                        if (k.isNotEmpty() && v.isNotEmpty()) obj.put(k, v)
                    }
                }
                marks.menuShortsJson = obj.toString()
                Diag.add("메뉴 축약어 저장 (${obj.length()}개)")
                toast("저장됐어요 (${obj.length()}개)")
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun buildSwitchRow(title: String, sub: String, sw: Switch): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(48)
        val texts = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this@MainActivity).apply {
            text = title
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiKit.C.textPrimary)
        })
        texts.addView(TextView(this@MainActivity).apply {
            text = sub
            textSize = 12.5f
            setTextColor(UiKit.C.textSecondary)
            setPadding(0, dp(2), 0, 0)
        })
        addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = dp(12)
        })
        addView(sw, UiKit.wrapWrap())
        setOnClickListener { sw.toggle() }
    }

    private fun buildQuickActions(): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

        val testBtn = UiKit.actionButton(
            this,
            label = "방송 시험",
            iconRes = R.drawable.ic_volume,
            fill = UiKit.C.bgSurface,
            textColor = UiKit.C.textPrimary,
            strokeColor = UiKit.C.borderStrong,
            radiusDp = 14,
            heightDp = 48,
            textSp = 14f,
        ) {
            val s = ServeService.instance ?: return@actionButton toast("먼저 접근성에서 '서빙매니저(서빙 표시)'를 켜 주세요")
            s.announcer.say("주방 방송 시험입니다")
            toast("주방 스피커에서 안내 음성이 나오는지 확인해 주세요")
        }

        val clearBtn = UiKit.actionButton(
            this,
            label = "서빙완료 초기화",
            iconRes = R.drawable.ic_trash,
            fill = UiKit.C.dangerSoftBg,
            textColor = UiKit.C.dangerText,
            strokeColor = UiKit.C.dangerBorder,
            radiusDp = 14,
            heightDp = 48,
            textSp = 14f,
        ) {
            AlertDialog.Builder(this)
                .setTitle("서빙완료 초기화")
                .setMessage("모든 테이블의 '서빙완료' 표시를 지울까요?")
                .setPositiveButton("지우기") { _, _ ->
                    marks.clear()
                    ServeService.instance?.refresh()
                    refresh()
                }
                .setNegativeButton("취소", null)
                .show()
        }

        row.addView(testBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(6) })
        row.addView(clearBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(6) })
        return row
    }

    private fun buildDiagnosticsAccordion(): View {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.rounded(this@MainActivity, UiKit.C.bgSurface, 18, UiKit.C.borderSubtle, 1f)
            outlineProvider = ViewOutlineProvider.BACKGROUND
            elevation = UiKit.dpF(this@MainActivity, 1f)
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(52)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = UiKit.ripple(this@MainActivity, UiKit.C.bgSurface, 18)
            isClickable = true
            isFocusable = true
        }
        header.addView(UiKit.vectorIcon(this, R.drawable.ic_sliders, 18, UiKit.C.textSecondary, "고급 진단").apply {
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { rightMargin = dp(10) }
        })
        header.addView(TextView(this).apply {
            text = "고급 · 개발자 진단"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiKit.C.textSecondary)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        diagChevron = UiKit.vectorIcon(this, R.drawable.ic_chevron_down, 20, UiKit.C.textSecondary, "펼치기")
        header.addView(diagChevron)

        diagBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), dp(16))
            visibility = View.GONE
        }

        diagBody.addView(UiKit.divider(this, 0, 12))

        // 진단 도구 버튼 2x2 그리드
        val toolRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val dumpBtn = UiKit.actionButton(
            this,
            label = "화면 구조 기록",
            fill = UiKit.C.bgSubtle,
            textColor = UiKit.C.textPrimary,
            radiusDp = 12,
            heightDp = 48,
            textSp = 13f,
        ) {
            val s = ServeService.instance ?: return@actionButton toast("먼저 접근성에서 '서빙매니저(서빙 표시)'를 켜 주세요")
            toast("5초 안에 이지포스 화면으로 가 주세요")
            handler.postDelayed({ s.dumpTree() }, 5000)
        }

        diagOverlayBtnText = TextView(this).apply {
            text = "진단 오버레이: 끔"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiKit.C.textPrimary)
            maxLines = 1
        }
        diagOverlayBtn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            minimumHeight = dp(48)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = UiKit.ripple(this@MainActivity, UiKit.C.bgSubtle, 12)
            isClickable = true
            isFocusable = true
            addView(diagOverlayBtnText)
            setOnClickListener {
                marks.diagOverlay = !marks.diagOverlay
                ServeService.instance?.refresh()
                refresh()
            }
        }
        toolRow1.addView(dumpBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(5) })
        toolRow1.addView(diagOverlayBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(5) })
        diagBody.addView(toolRow1, UiKit.matchWrap())

        val toolRow2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val updBtn = UiKit.actionButton(
            this,
            label = "앱 업데이트",
            iconRes = R.drawable.ic_refresh,
            fill = UiKit.C.bgSubtle,
            textColor = UiKit.C.textPrimary,
            radiusDp = 12,
            heightDp = 48,
            textSp = 13f,
        ) { runUpdate() }
        val accBtn = UiKit.actionButton(
            this,
            label = "접근성 설정",
            iconRes = R.drawable.ic_settings,
            fill = UiKit.C.bgSubtle,
            textColor = UiKit.C.textPrimary,
            radiusDp = 12,
            heightDp = 48,
            textSp = 13f,
        ) { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        toolRow2.addView(updBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(5) })
        toolRow2.addView(accBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(5) })
        diagBody.addView(toolRow2, UiKit.matchWrap().apply { topMargin = dp(8) })

        val pinResetBtn = UiKit.actionButton(
            this,
            label = "사장님 PIN 초기화",
            fill = UiKit.C.dangerSoftBg,
            textColor = UiKit.C.dangerText,
            strokeColor = UiKit.C.dangerBorder,
            radiusDp = 12,
            heightDp = 48,
            textSp = 13f,
        ) {
            AlertDialog.Builder(this)
                .setTitle("사장님 PIN 초기화")
                .setMessage("저장된 사장님 비밀번호(4자리)를 지울까요?\n지운 뒤 사장님 폰에서 새 PIN을 다시 정할 수 있어요.")
                .setPositiveButton("초기화") { _, _ ->
                    PinStore(this).clear()
                    Diag.add("사장님 PIN 초기화")
                    toast("사장님 PIN을 초기화했어요")
                }
                .setNegativeButton("취소", null)
                .show()
        }
        diagBody.addView(pinResetBtn, UiKit.matchWrap().apply { topMargin = dp(8) })

        // 시스템 메타 정보 박스
        diagInfo = TextView(this).apply {
            textSize = 12.5f
            setTextColor(UiKit.C.textSecondary)
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = UiKit.rounded(this@MainActivity, UiKit.C.bgInset, 12, UiKit.C.borderSubtle, 1f)
        }
        diagBody.addView(diagInfo, UiKit.matchWrap().apply { topMargin = dp(12) })

        // 다크 모노스페이스 로그 박스
        diagLog = TextView(this).apply {
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            setTextColor(UiKit.C.darkText)
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = UiKit.rounded(this@MainActivity, UiKit.C.darkSurface, 12)
            setTextIsSelectable(true)
        }
        diagBody.addView(diagLog, UiKit.matchWrap().apply { topMargin = dp(10) })

        header.setOnClickListener {
            diagExpanded = !diagExpanded
            diagBody.visibility = if (diagExpanded) View.VISIBLE else View.GONE
            diagChevron.animate().rotation(if (diagExpanded) 180f else 0f).setDuration(180).start()
            if (diagExpanded) refreshDiagnostics()
        }

        container.addView(header, UiKit.matchWrap())
        container.addView(diagBody, UiKit.matchWrap())
        return container
    }

    // =========================================================================
    // 상태 갱신
    // =========================================================================

    private fun refresh() {
        val svc = ServeService.instance
        val on = svc != null

        // Hero card
        if (on) {
            heroCard.background = UiKit.rounded(this, UiKit.C.primarySoftBg, 20, UiKit.C.success, 1.5f)
            heroIconCircle.background = UiKit.rounded(this, UiKit.C.primaryLight, 999)
            val d = getDrawable(R.drawable.ic_check_circle)?.mutate()
            d?.setTint(UiKit.C.primary)
            heroIcon.setImageDrawable(d)
            heroTitle.text = "서빙매니저 작동 중"
            heroTitle.setTextColor(UiKit.C.textPrimary)
            heroSub.text = "이지포스 테이블 화면에 서빙 순서와 완료 표시가 자동 표시됩니다."
            heroSub.setTextColor(UiKit.C.textSecondary)
            heroCta.visibility = View.GONE
        } else {
            heroCard.background = UiKit.rounded(this, UiKit.C.dangerSoftBg, 20, UiKit.C.danger, 1.5f)
            heroIconCircle.background = UiKit.rounded(this, UiKit.C.dangerIconBg, 999)
            val d = getDrawable(R.drawable.ic_alert_circle)?.mutate()
            d?.setTint(UiKit.C.danger)
            heroIcon.setImageDrawable(d)
            heroTitle.text = "접근성 서비스가 꺼져 있어요"
            heroTitle.setTextColor(UiKit.C.dangerTitle)
            heroSub.text = "이지포스 화면 위 서빙 표시를 켜려면 접근성에서 '서빙매니저(서빙 표시)'를 허용해 주세요."
            heroSub.setTextColor(UiKit.C.dangerText)
            heroCta.visibility = View.VISIBLE
        }

        // 3-Column KPI
        val phones = svc?.announcer?.phonesOnline() ?: 0
        kpiPhonesVal.text = "${phones}대"
        kpiPhonesVal.setTextColor(if (phones > 0) UiKit.C.primary else UiKit.C.textMuted)

        val queue = svc?.queue ?: emptyList()
        kpiQueueVal.text = "${queue.size}건"
        kpiQueueVal.setTextColor(if (queue.isNotEmpty()) UiKit.C.danger else UiKit.C.success)

        val fullAddr = kdsAddress()
        val compactAddr = fullAddr.removePrefix("http://")
        kpiKdsAddr.text = compactAddr
        kpiKdsHint.text = if (fullAddr.startsWith("http")) "눌러서 복사" else "Wi-Fi 확인"
        kpiKdsHint.setTextColor(if (fullAddr.startsWith("http")) UiKit.C.primary else UiKit.C.textMuted)

        // Live Serving Queue Pills
        val marked = marks.all().sorted()
        val snap = queue.joinToString(",") + "|" + marked.joinToString(",")
        if (snap != lastQueueSnapshot) {
            lastQueueSnapshot = snap
            rebuildQueueChips(queue, marked)
        }

        // Switches
        syncingSwitches = true
        switchAnnounce.isChecked = svc?.announcer?.enabled ?: false
        switchMenu.isChecked = marks.announceMenu
        receiptSkipValText.text = if (marks.receiptSkipSec > 0) "${marks.receiptSkipSec}초 >" else "끔 >"
        syncingSwitches = false

        // Tier 3 diagnostics (only update when expanded)
        if (diagExpanded) refreshDiagnostics()
    }

    private fun rebuildQueueChips(queue: List<String>, marked: List<String>) {
        queueRow.removeAllViews()
        if (marked.isNotEmpty()) {
            queueServedBadge.text = "서빙완료 ${marked.size}"
            queueServedBadge.visibility = View.VISIBLE
        } else {
            queueServedBadge.visibility = View.GONE
        }

        if (queue.isEmpty() && marked.isEmpty()) {
            queueRow.addView(TextView(this).apply {
                text = "현재 대기 중인 서빙이 없어요"
                textSize = 14f
                setTextColor(UiKit.C.textMuted)
                setPadding(0, dp(4), 0, dp(4))
            })
            return
        }

        queue.forEachIndexed { idx, label ->
            val isFirst = idx == 0
            val chip = UiKit.pill(
                this,
                label = "${idx + 1}순위 · ${formatTableName(label)}",
                bg = if (isFirst) UiKit.C.dangerSoftBg else UiKit.C.bgSubtle,
                textColor = if (isFirst) UiKit.C.dangerText else UiKit.C.textPrimary,
                strokeColor = if (isFirst) UiKit.C.dangerBorder else null,
                textSp = 13f,
                padH = 12,
                padV = 7,
            )
            queueRow.addView(chip, UiKit.wrapWrap().apply { rightMargin = dp(8) })
        }

        marked.forEach { label ->
            val chip = UiKit.pill(
                this,
                label = "완료 · ${formatTableName(label)}",
                bg = UiKit.C.primarySoftBg,
                textColor = UiKit.C.primaryPressed,
                strokeColor = UiKit.C.primarySoftBorder,
                textSp = 13f,
                padH = 12,
                padV = 7,
            )
            queueRow.addView(chip, UiKit.wrapWrap().apply { rightMargin = dp(8) })
        }
    }

    private fun formatTableName(label: String): String =
        if (label.all(Char::isDigit)) "${label}번" else label

    private fun refreshDiagnostics() {
        val diagOn = marks.diagOverlay
        diagOverlayBtnText.text = if (diagOn) "진단 오버레이: 켜짐" else "진단 오버레이: 꺼짐"
        diagOverlayBtnText.setTextColor(if (diagOn) UiKit.C.primaryPressed else UiKit.C.textPrimary)
        diagOverlayBtn.background = UiKit.ripple(
            this,
            fill = if (diagOn) UiKit.C.primarySoftBg else UiKit.C.bgSubtle,
            radiusDp = 12,
            strokeColor = if (diagOn) UiKit.C.primary else null,
            strokeWidthDp = 1f,
        )

        val ver = runCatching { Updater(this, "serve-mark.apk").currentCode() }.getOrDefault(0L)
        diagInfo.text = buildString {
            append("앱 버전: ").append(ver).append("  ·  원격 설정: ").append(RemoteConfig.status).append('\n')
            append("이지포스 앱: ").append(marks.targetPackage.ifEmpty { "(감지 대기 중 — 이지포스를 한 번 눌러 주세요)" }).append('\n')
            append("마지막 화면 읽기: ").append(Diag.lastScan).append('\n')
            append("신호가 온 앱: ").append(
                Diag.packages.entries.joinToString(", ") { "${it.key}(${it.value})" }.ifEmpty { "없음" }
            )
        }
        diagLog.text = "── 최근 신호 (60줄) ──\n" +
            Diag.recent(60).reversed().joinToString("\n").ifEmpty { "(기록 없음)" } +
            "\n\n── 마지막 화면 구조 ──\n" + Diag.lastTree
    }

    // =========================================================================
    // 보조 동작
    // =========================================================================

    private fun copyKdsAddress() {
        val addr = kdsAddress()
        if (!addr.startsWith("http")) {
            toast("매장 Wi-Fi 연결을 확인해 주세요")
            return
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("주방 화면 주소", addr))
        toast("주방 화면 주소를 복사했어요 ($addr)")
    }

    /** 이 포스기의 매장 내 주소 (주방 태블릿 크롬에 입력) */
    private fun kdsAddress(): String = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is java.net.Inet4Address && !it.isLoopbackAddress }
            ?.let { "http://${it.hostAddress}:${KdsServer.PORT}" }
    }.getOrNull() ?: "(네트워크 없음)"

    private fun checkUpdateSilently() {
        Updater(this, "serve-mark.apk").check { latest, cur ->
            if (!isFinishing && latest != null && latest > cur) {
                updatePill.visibility = View.VISIBLE
            }
        }
    }

    /** 앱 업데이트 버튼 */
    private fun runUpdate() {
        val u = Updater(this, "serve-mark.apk")
        toast("새 버전 확인 중…")
        u.check { latest, cur ->
            if (latest == null) toast("업데이트 확인 실패 (인터넷 연결을 확인해 주세요)")
            else if (latest <= cur) toast("최신 버전입니다 (버전 $cur)")
            else u.install { toast(it) }
        }
    }

    /** 직원 폰 목록 펼쳐 보기 (보기만 가능. 이름 정하기·삭제는 사장님 폰에서) */
    private fun showPhoneList() {
        val lines = ServeService.instance?.announcer?.phoneLines().orEmpty()
        val msg = if (lines.isEmpty()) "아직 연결된 직원 폰이 없어요" else lines.joinToString("\n")
        AlertDialog.Builder(this)
            .setTitle("직원 폰 목록")
            .setMessage(msg + "\n\n이름 정하기·삭제는 사장님 폰에서 해요.")
            .setPositiveButton("닫기", null)
            .show()
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_LONG).show()
}
