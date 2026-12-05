package tw.mj.bot

/**
 * v2.5 B. 嘗試經驗圖：記住「同一副牌」裡哪一步走進了死局，下一次在同一個分岔改走別條。
 *
 * - 狀態（[key]）＝ 這次嘗試已經拿走的位置（[LayoutMemory] 的位置編號）＋ 托盤裡的牌種（多重集合）＋ 托盤容量。
 *   同一副牌時，拿走同一批位置、托盤相同 ⇒ 盤面相同。
 * - 只記「確認成功」的點擊（牌或托盤真的變了，見 BotService）；每一步也記下當時其他「規則上安全」的候選。
 * - 死局：同一畫面兩次獨立分析都是 NO_SAFE_MOVE，而且托盤和記錄一致、可點的牌全部確定 → [confirmDead]。
 *   低信心（托盤不一致、有不確定的牌、點擊沒有確認）一律不寫。
 * - 往回找原因（backward credit）：從死局往前，找最近一個「當時還有別的安全候選」的分岔，只把那一步記成死邊；
 *   沒有別的選擇的步驟視為「必經」，那個狀態也算死，再往前找。遇到低信心的步驟就停（不往前亂推），
 *   絕不把整條路徑判錯。
 * - 只有 [DealMatch.SAME_DEAL]（[active]）時才用來排除候選；同版面但重新洗牌、或無法確認時，經驗圖清空、不剪枝。
 *   在 SAME_DEAL 以外仍照常記錄（萬一下一次重開真的是同一副牌，才有東西可用）。
 *
 * 純 Kotlin，可在 JVM 測試。上限：[MAX_STATES] 個狀態，超過時清掉最舊的嘗試（每關重設）。
 */
class Experience {
    class Step(val state: Long, val action: Int, val safe: IntArray, val confident: Boolean, var next: Long? = null)

    /** 一次死局往回推的結果（log 用） */
    class Credit(val deadState: Long, val edgeState: Long?, val edgeAction: Int?, val forcedSteps: Int, val note: String)

    companion object {
        const val MAX_STATES = 5000

        /** 狀態鍵：位置編號、托盤牌種都與順序無關 */
        fun key(removed: Collection<Int>, tray: List<Int>, cap: Int): Long {
            var h = 1469598103934665603L
            fun mix(v: Long) { h = (h xor v) * 1099511628211L }
            for (r in removed.sorted()) mix(r.toLong() + 1)
            mix(-7L)
            for (t in tray.map { TileBank.canonical(it) }.sorted()) mix(t.toLong() + 100_003L)
            mix(cap.toLong() * 7919)
            return h
        }
    }

    /** 目前這副牌可以套用死邊（只在 SAME_DEAL） */
    var active = false; private set
    var match: DealMatch = DealMatch.NEW_OR_UNCERTAIN; private set
    var lastVerdict: DealIdentity.Verdict? = null; private set
    /** 同一副牌第幾次嘗試（新牌局 = 1） */
    var attempt = 0; private set
    private var dealFp: DealFingerprint? = null

    private val deadStates = HashSet<Long>()
    private val deadEdges = HashMap<Long, HashSet<Int>>()
    private val trajectory = ArrayList<Step>()
    /** 跨嘗試保留的轉移：(狀態, 動作) → 下一個狀態 */
    private val transitions = HashMap<Long, HashMap<Int, Long>>()
    /** 往回推出死邊的次數 */
    var credits = 0; private set

    val deadStateCount: Int get() = deadStates.size
    val deadEdgeCount: Int get() = deadEdges.values.sumOf { it.size }
    val steps: Int get() = trajectory.size

    fun reset() { active = false; match = DealMatch.NEW_OR_UNCERTAIN; lastVerdict = null; attempt = 0; dealFp = null; clearGraph() }
    private fun clearGraph() { deadStates.clear(); deadEdges.clear(); trajectory.clear(); transitions.clear(); credits = 0 }

    /**
     * 一次嘗試的開局（托盤空）：和上一副牌比對。SAME_DEAL → 沿用經驗圖並啟用；否則清空、停用（但開始記錄這一副）。
     */
    fun startAttempt(fp: DealFingerprint): DealIdentity.Verdict {
        val v = DealIdentity.compare(dealFp, fp)
        lastVerdict = v; match = v.match
        if (v.match == DealMatch.SAME_DEAL) {
            attempt++
            active = true
        } else {
            clearGraph()
            dealFp = fp
            attempt = 1
            active = false
        }
        trajectory.clear()
        if (deadStates.size > MAX_STATES) clearGraph()
        return v
    }

    /** 這次嘗試不再記錄（Revive、從關卡中途開始、版面記憶停用）。 */
    fun suspend() { active = false; trajectory.add(Step(0L, -1, IntArray(0), false)) }

    /**
     * 一次「確認成功」的點擊：在狀態 [state] 點了位置 [action]，當時其他規則上安全的候選是 [safe]。
     * [confident] = false（托盤和記錄不一致、點的是不確定的牌…）時仍記下這一步，但死局不會往它之前推。
     */
    fun recordTap(state: Long, action: Int, safe: IntArray, confident: Boolean) {
        observe(state)
        trajectory.add(Step(state, action, safe, confident))
    }

    /** 下一個盤面的狀態（讓最後一步知道它通往哪裡） */
    fun observe(state: Long) {
        val last = trajectory.lastOrNull() ?: return
        if (last.next != null || last.action < 0) return
        last.next = state
        if (last.confident) transitions.getOrPut(last.state) { HashMap() }[last.action] = state
    }

    /**
     * 確認 [state] 是死局（兩次獨立分析）。[confident] = false 時什麼都不寫，回傳 null。
     */
    fun confirmDead(state: Long, confident: Boolean): Credit? {
        if (!confident) return null
        observe(state)
        deadStates.add(state)
        var forced = 0
        for (k in trajectory.indices.reversed()) {
            val s = trajectory[k]
            if (!s.confident || s.action < 0) {
                return Credit(state, null, null, forced, "死局之前有低信心的步驟，不往前推（只記死局本身）")
            }
            val dead = deadEdges[s.state] ?: emptySet<Int>()
            val alternatives = s.safe.filter { it != s.action && it !in dead }
            if (alternatives.isNotEmpty()) {
                deadEdges.getOrPut(s.state) { HashSet() }.add(s.action)
                credits++
                return Credit(state, s.state, s.action, forced,
                    "往回 ${forced + 1} 步：那一步還有 ${alternatives.size} 個別的安全候選，記成死邊")
            }
            // 沒有別的選擇：這個狀態本身也必死
            deadStates.add(s.state)
            forced++
        }
        return Credit(state, null, null, forced, "一路往回都沒有別的選擇（開局就決定了），只記死局狀態")
    }

    /** 在 [state] 已知會走進死局的動作（位置編號）；只有 [active] 時才回傳。 */
    fun deadActions(state: Long): Set<Int> {
        if (!active) return emptySet()
        val out = HashSet<Int>(deadEdges[state] ?: emptySet())
        // 也排除「以前走過、而且通往已知死局」的動作
        transitions[state]?.forEach { (a, nx) -> if (nx in deadStates) out.add(a) }
        return out
    }

    /** 這個狀態本身是不是已知的死局（只有 [active] 時） */
    fun isDead(state: Long): Boolean = active && state in deadStates

    fun summary(): String = "經驗圖：$match，同一副第 $attempt 次，死局 $deadStateCount、死邊 $deadEdgeCount" + if (active) "（啟用）" else "（不剪枝）"
}

/**
 * v2.5 D. 什麼時候可以把觀察寫進經驗圖（BotService 用；抽出來才能在 JVM 測試）。
 */
object ExperiencePolicy {
    enum class TapOutcome {
        /** 牌被拿走、托盤張數和預期一樣 */
        SUCCESS,
        /** 牌還在、托盤沒變（被夾住／被壓住、手勢沒送達） */
        NO_RESPONSE,
        /** 牌不見了，但托盤張數和預期不同（辨識錯、意外配對、動畫中判讀） */
        UNEXPECTED
    }

    /**
     * 這次點擊要不要寫進軌跡：null = 不寫（盤面沒變，狀態也沒變）；true = 寫入（高信心）；false = 寫入但低信心
     * （死局不會往這一步之前推）。
     */
    fun record(outcome: TapOutcome, status: Status, trayConfident: Boolean, memoryActive: Boolean): Boolean? = when {
        !memoryActive -> null
        outcome == TapOutcome.NO_RESPONSE -> null
        outcome == TapOutcome.UNEXPECTED -> false
        status == Status.PROBE -> false          // 點的是不確定的牌：之後的狀態鍵可能不準
        else -> trayConfident
    }

    /**
     * 確認的死局能不能寫進經驗圖：兩次獨立分析都是 NO_SAFE_MOVE、托盤和記錄一致、可點的牌全部確定、版面記憶在用。
     */
    fun deadConfident(plan: Plan, rf: RecFrame, streak: Int, memoryActive: Boolean): Boolean =
        memoryActive && streak >= 2 && plan.status == Status.NO_SAFE_MOVE && plan.trayConfident && plan.tray.none { it < 0 } &&
            rf.a.tiles.indices.all { !rf.a.tiles[it].free || rf.type[it] >= 0 }

    /** 托盤和記錄不一致時，判死局前多看幾次（不一致不能直接當成死局） */
    fun deadStreakNeeded(plan: Plan): Int = if (plan.trayConfident) 2 else 3
}
