package com.chodang.unified.pos

import android.content.Context
import com.chodang.unified.core.PosLedgerDb
import org.json.JSONArray
import org.json.JSONObject

/**
 * 포스(메인) 역할에서 허브 서버(PosHubServer)와 접근성 서비스(ServeAccessibilityService)가
 * 함께 쓰는 단일 런타임 컨테이너.
 */
class PosCoreRuntime private constructor(context: Context) {
    val app: Context = context.applicationContext
    val db: PosLedgerDb = PosLedgerDb.get(app)
    val marks: MarksStore = MarksStore(app)
    val kitchen: KitchenEngine = KitchenEngine(app)
    val announcer: Announcer = Announcer(app)
    val posTts: PosTts = PosTts(app)

    @Volatile
    var orderRunner: VoiceOrderRunner? = null

    val tabletHub: TabletHub = TabletHub(
        context = app,
        kitchen = kitchen,
        announcer = announcer,
        runner = { orderRunner },
        onVisualChange = { ServeAccessibilityService.instance?.refreshOverlays() }
    )

    @Volatile
    var floorStateJson: String = """{"tables":{}}"""

    var onPushStateChanged: (() -> Unit)? = null

    init {
        kitchen.announce = { msg -> announcer.event(msg, isMenuShort = false, kind = "order") }
        kitchen.announceMenuPart = { msg -> announcer.event(msg, isMenuShort = true, kind = "order") }
        kitchen.onChanged = { onPushStateChanged?.invoke() }
        tabletHub.onChanged = { onPushStateChanged?.invoke() }
    }

    fun getFloorLayout(): JSONObject {
        val raw = db.getKv(PosLedgerDb.KV_FLOOR_LAYOUT)
        return runCatching { if (raw.isNotBlank()) JSONObject(raw) else JSONObject().put("tables", JSONArray()) }
            .getOrElse { JSONObject().put("tables", JSONArray()) }
    }

    fun saveFloorLayout(layoutJson: String) {
        db.putKv(PosLedgerDb.KV_FLOOR_LAYOUT, layoutJson)
        onPushStateChanged?.invoke()
    }

    companion object {
        @Volatile
        private var instance: PosCoreRuntime? = null

        fun get(context: Context): PosCoreRuntime =
            instance ?: synchronized(this) {
                instance ?: PosCoreRuntime(context).also { instance = it }
            }
    }
}
