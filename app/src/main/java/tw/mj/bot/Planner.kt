package tw.mj.bot

import kotlin.math.abs

/**
 * 托盤規則（Vita 麻將「托盤」關卡，已由 log 驗證）：點一張可點的牌 → 進托盤；托盤裡有「同一種」牌就一起消掉。
 * 托盤 4 格，第 4 格被不同的牌塞滿就輸（Out of space），所以同時最多只能放 3 張單牌。
 * 一張牌可點 = 沒有被壓住，而且左右至少一邊沒有相鄰的牌。
 *
 * v2.0 的「沒有步可走」分成四種，只有第一種才可能導致重開：
 *  1. [Status.NO_SAFE_MOVE]：托盤已有 3 張單牌，而所有可點的牌都「確定」辨識、且沒有一張能配托盤
 *     → 規則上已經沒有不輸的步（再點任何一張都會塞滿）。這個判斷不靠搜尋，是直接由規則推得的。
 *  2. 搜尋深度／節點／時間用完：搜尋只用來「挑哪一步比較好」，用完時仍回傳目前最好的一步（[Plan.truncated]），
 *     絕不會因此宣告死局。
 *  3. [Status.RECHECK] / [Status.PROBE]：有可點的牌辨識不確定 → 先重新截圖辨識；托盤 ≤ 2 張時點一張不確定的
 *     牌是安全的（最多變 3 張），可藉此讓它進托盤、從托盤再辨識一次。
 *  4. 規劃本身出錯（例外）：BotService 記錄並重試，不當成死局。
 *
 * 舊版（v1.x）把「圖庫還沒學到」「同一張牌被拆成兩種」「漏偵測上層牌」都變成「沒有不會塞滿托盤的步」，
 * 連續 3 次就重開；log 中 200 多次重開大多屬於這類。
 */
enum class Status { MATCH, PAIR, PLACE, PROBE, RECHECK, NO_SAFE_MOVE, NO_TILES }

class Plan(
    val status: Status,
    val tile: Tile?,
    val type: Int,
    val why: String,
    val detail: String,
    val nodes: Int = 0,
    val truncated: Boolean = false,
    /** 規劃採用的托盤內容（已和 bot 自己的記錄核對） */
    val tray: List<Int> = emptyList()
) {
    val isTap: Boolean get() = tile != null
}

object Planner {
    /** 預設托盤容量；實際容量由畫面量測（[Analysis.trayCap]），單牌最多 容量−1 張 */
    const val SLOTS = 4
    private const val DEPTH = 8
    private const val NODE_CAP = 200_000
    const val TIME_MS = 300L
    /**
     * v2.1 評估（模擬器量測，見 更新-v2.1.md）：托盤每張單牌依「另一半多難拿到」扣分
     * （可點 0、被壓幾張扣幾分、夾住 +1、盤面上看不到 [UNKNOWN_COST]），並獎勵「拿掉後會露出未知牌」的步（[W_UNCOVER]/張）。
     * 主關卡 600 局：過關 14.8% → 19.0%。
     */
    const val UNKNOWN_COST = 3f
    const val W_UNCOVER = 2f
    /** 連續幾次不確定後才「探測」（點一張不確定的牌） */
    const val RECHECKS_BEFORE_PROBE = 2
    /** 最後手段：到托盤某種的距離上限，以及最多比最佳猜測差多少 */
    const val PLAUSIBLE_D = 28f
    const val PLAUSIBLE_GAP = 8f

    class TrayRead(val types: List<Int>, val unknown: Int, val note: String)

    /**
     * 托盤內容：畫面辨識（SURE 的格子）與 bot 自己的記錄互相核對。
     * - 記錄張數 = 畫面張數，且每個畫面 SURE 的格子都與記錄一致 → 用記錄（也補上畫面不確定的格子）。
     * - 有 SURE 的格子與記錄不一致 → 以畫面為準（記錄出錯，例如點擊結果判讀錯）。
     * - 沒有可用記錄 → 畫面；不確定的格子記為未知（佔一格、不能配）。
     */
    fun readTray(tray: List<TileBank.Recog>, model: List<Int>?): TrayRead {
        val vis = tray.map { if (it.sure) TileBank.canonical(it.cls) else -1 }
        if (model != null && model.size == tray.size) {
            val m = model.map { TileBank.canonical(it) }
            // 托盤依放入順序排列，但同種消除後會往左補，因此用多重集合比較
            val left = m.toMutableList()
            val agreed = vis.map { v -> if (v >= 0 && left.remove(v)) v else -1 }
            if (agreed.none { it < 0 } || vis.none { it >= 0 && it !in m }) {
                // 沒有矛盾：記錄為準（也補上畫面看不清的格子）
                return TrayRead(m, 0, "記錄")
            }
            // 有 SURE 的格子與記錄矛盾：以畫面為準（記錄出錯，例如點擊結果判讀錯）。
            // v2.1 修正圖庫標註（log 083726 的托盤 6 條曾被標成 9 條）後，畫面 SURE 在全部 log 的交叉驗證為 0 錯。
            return TrayRead(vis, vis.count { it < 0 }, "畫面（記錄 ${m.map { TileBank.name(it) }} 與畫面不符）")
        }
        return TrayRead(vis, vis.count { it < 0 }, if (model == null) "畫面" else "畫面（記錄 ${model.size} 張≠畫面 ${tray.size} 張）")
    }

    fun plan(rf: RecFrame, black: List<Tile>, trayModel: List<Int>?, rechecks: Int, timeMs: Long = TIME_MS): Plan {
        val t0 = System.currentTimeMillis()
        val tiles = rf.a.tiles.take(63)
        val n = tiles.size
        val unit = rf.a.unit
        val type = IntArray(n) { rf.type[it] }
        val tr = readTray(rf.tray, trayModel)
        val tray = tr.types
        val cap = rf.a.trayCap.coerceAtLeast(SLOTS)

        // ---- 左右相鄰關係
        val pitch = unit * Vision.PITCH
        val leftN = Array(n) { ArrayList<Int>() }
        val rightN = Array(n) { ArrayList<Int>() }
        for (i in 0 until n) {
            // v2.2：Vision 用立體格點找出的同一層鄰牌（錯開半列的也算、不同層的不算）
            val li = tiles[i].nbrL; val ri = tiles[i].nbrR
            if (li != null && ri != null) { leftN[i].addAll(li.filter { it < n }); rightN[i].addAll(ri.filter { it < n }); continue }
            for (j in 0 until n) {
                if (i == j || abs(tiles[i].t - tiles[j].t) > 0.35f * unit) continue
                val dx = (tiles[i].l - tiles[j].l).toFloat()
                if (abs(dx - pitch) < 0.2f * unit) leftN[i].add(j)
                if (abs(-dx - pitch) < 0.2f * unit) rightN[i].add(j)
            }
        }
        val locked = BooleanArray(n) { i -> black.any { it.near(tiles[i]) } }
        val reveal = IntArray(n) { i -> tiles.indices.count { j -> i in tiles[j].coverers } }
        val coverersIn = Array(n) { i -> tiles[i].coverers.filter { it < n } }
        val coverOk = BooleanArray(n) { i -> !tiles[i].coverUnknown && tiles[i].coverers.all { it < n } }

        fun bit(i: Int) = 1L shl i
        /** 規則上可點（不管認不認得） */
        fun open(i: Int, rem: Long): Boolean {
            val t = tiles[i]
            if (rem and bit(i) != 0L || locked[i]) return false
            if (t.covered) {
                if (!coverOk[i] || coverersIn[i].isEmpty() || coverersIn[i].any { rem and bit(it) == 0L }) return false
            }
            if (!t.sideLocked) return true
            val lOpen = leftN[i].isNotEmpty() && leftN[i].all { rem and bit(it) != 0L }
            val rOpen = rightN[i].isNotEmpty() && rightN[i].all { rem and bit(it) != 0L }
            return lOpen || rOpen
        }
        fun isFree(i: Int, rem: Long) = type[i] >= 0 && open(i, rem)

        // 盤面上每種牌還剩幾張「已知」（可點或猜到的），用來評估托盤單牌的風險
        val knownCount = HashMap<Int, Int>()
        for (i in 0 until n) if (type[i] >= 0) knownCount[type[i]] = (knownCount[type[i]] ?: 0) + 1

        /** 托盤單牌的另一半有多難拿到：可點 0；被壓住加上壓在上面的張數；夾住 +1；看不到 = [UNKNOWN_COST]。 */
        fun partnerCost(ty: Int, rem: Long): Float {
            var best = UNKNOWN_COST
            for (j in 0 until n) if (type[j] == ty && rem and bit(j) == 0L) {
                if (open(j, rem)) return 0f
                var c = 0f
                if (tiles[j].covered) c += if (!coverOk[j]) 3f else coverersIn[j].count { rem and bit(it) == 0L }.toFloat()
                if (tiles[j].sideLocked) c += 1f
                if (c < best) best = c
            }
            return best
        }

        fun trayPenalty(trs: IntArray, rem: Long): Float {
            var p = trs.size * 3f
            if (trs.size >= cap - 1) p += 6f
            for (ty in trs) p += if (ty < 0) UNKNOWN_COST else partnerCost(ty, rem)
            return p
        }

        /** 拿掉 i 之後會「完全露出」幾張目前種類未知的牌（露出來就看得到、多了選擇） */
        fun uncover(i: Int, rem: Long): Int {
            var c = 0
            for (j in 0 until n) if (rem and bit(j) == 0L && type[j] < 0 && tiles[j].covered && coverOk[j] &&
                i in coverersIn[j] && coverersIn[j].all { it == i || rem and bit(it) != 0L }) c++
            return c
        }

        fun trayKey(trs: IntArray): Long {
            val s = trs.sortedArray(); var k = s.size.toLong()
            for (v in s) k = k * 1_000_003L + (v + 7)
            return k
        }

        // ---- 搜尋：V(s,d) = max( -托盤風險(s), max_m [ 得分(m) + V(s',d-1) ] )，以 (已拿走的牌, 托盤, 剩餘深度) 記憶化
        val memo = HashMap<Long, Float>()
        var nodes = 0
        var truncated = false
        fun dfs(rem: Long, trs: IntArray, depth: Int): Float {
            nodes++
            val base = -trayPenalty(trs, rem)
            if (depth == 0) return base
            if (nodes > NODE_CAP || (nodes and 1023) == 0 && System.currentTimeMillis() - t0 > timeMs) { truncated = true; return base }
            val key = (rem * 0x9E3779B97F4A7C15uL.toLong()) xor (trayKey(trs) * 31L) xor depth.toLong()
            memo[key]?.let { return it }
            var best = base
            val triedType = HashSet<Long>()
            for (i in 0 until n) {
                if (!isFree(i, rem)) continue
                // 同種、而且拿掉後解鎖效果相同的牌，結果相同：只試一次
                val sig = type[i].toLong() * 1_000_003L + (if (reveal[i] == 0 && leftN[i].isEmpty() && rightN[i].isEmpty()) 0L else i + 1L)
                if (!triedType.add(sig)) continue
                val idx = trs.indexOf(type[i])
                val v = if (idx >= 0) {
                    val nt = IntArray(trs.size - 1); var k = 0
                    for (q in trs.indices) if (q != idx) nt[k++] = trs[q]
                    10f + 0.5f * reveal[i] + W_UNCOVER * uncover(i, rem) + dfs(rem or bit(i), nt, depth - 1)
                } else {
                    if (trs.size >= cap - 1) continue          // 會塞滿托盤 → 輸
                    0.5f * reveal[i] + W_UNCOVER * uncover(i, rem) + dfs(rem or bit(i), trs + type[i], depth - 1)
                }
                if (v > best) best = v
            }
            memo[key] = best
            return best
        }

        val trayArr = tray.toIntArray()
        val freeSame = IntArray(n)
        for (i in 0 until n) if (isFree(i, 0L)) for (j in 0 until n) if (i != j && type[j] == type[i] && isFree(j, 0L)) freeSame[i]++

        class Cand(val i: Int, val v: Float, val match: Boolean, val pair: Boolean)
        val cands = ArrayList<Cand>()
        for (i in 0 until n) {
            if (!isFree(i, 0L)) continue
            val idx = trayArr.indexOf(type[i])
            val v = if (idx >= 0) {
                val nt = trayArr.filterIndexed { q, _ -> q != idx }.toIntArray()
                10f + 0.5f * reveal[i] + W_UNCOVER * uncover(i, 0L) + dfs(bit(i), nt, DEPTH - 1)
            } else {
                if (trayArr.size >= cap - 1) continue
                // （v2.2 試過把「盤面成對」當成一步計分（第一層或整個搜尋）：模擬 200 局沒有比較好，整個搜尋還慢 7 倍 → 不採用。
                // 托盤有空位時先放一張單牌、晚一點再拿那一對，是搜尋算出來的選擇：那一對不會跑掉。）
                0.5f * reveal[i] + W_UNCOVER * uncover(i, 0L) + dfs(bit(i), trayArr + type[i], DEPTH - 1)
            }
            cands.add(Cand(i, v, idx >= 0, idx < 0 && freeSame[i] > 0))
        }
        // 分數相近時：配托盤 > 盤面成對的第一張 > 放單牌；再比解鎖數
        val best = cands.maxWithOrNull(compareBy<Cand>({ it.v }).thenBy { if (it.match) 2 else if (it.pair) 1 else 0 }.thenBy { reveal[it.i] })
            ?.let { b -> cands.filter { it.v >= b.v - 0.6f }.maxWithOrNull(compareBy<Cand>({ if (it.match) 2 else if (it.pair) 1 else 0 }, { it.v }, { reveal[it.i] })) }

        // ---- log 用的詳細資訊
        val d = StringBuilder()
        d.append("  托盤（${tr.note}）：").append(tray.joinToString(",", "[", "]") { TileBank.name(it) })
            .append(" 畫面：").append(rf.tray.joinToString(" ") { it.toString() }).append('\n')
        d.append("  牌（狀態 種類 座標）：")
        for (i in 0 until n) {
            val t = tiles[i]
            val st = when { locked[i] -> "鎖"; t.covered -> "壓"; t.sideLocked -> "夾"; else -> "可" }
            val r = rf.rec[i]
            val ty = when {
                type[i] >= 0 -> TileBank.name(type[i]) + if (rf.guessed[i]) "猜" else ""
                r == null -> "?"
                else -> "?" + TileBank.name(r.cls) + "/%.0f".format(r.d1)
            }
            d.append(" $st$ty(${t.l},${t.t})")
            if (t.inferred) d.append('*')      // v2.3：格點掃描補上的牌
            if (t.covered && t.coverers.isNotEmpty()) d.append("[壓於").append(t.coverers.joinToString(",") { "${tiles.getOrNull(it)?.l},${tiles.getOrNull(it)?.t}" }).append("]")
            if (t.coverUnknown) d.append("[壓於?]")
        }
        d.append('\n')
        val byType = HashMap<Int, IntArray>()
        for (i in 0 until n) if (type[i] >= 0) { val c = byType.getOrPut(type[i]) { IntArray(2) }; c[0]++; if (isFree(i, 0L)) c[1]++ }
        d.append("  種類統計（種類:看得到/可點）：").append(byType.entries.sortedBy { it.key }.joinToString(" ") { "${TileBank.name(it.key)}:${it.value[0]}/${it.value[1]}" }).append('\n')
        val ms = System.currentTimeMillis() - t0
        d.append("  候選（評分）：").append(cands.sortedByDescending { it.v }.take(5).joinToString(" ") {
            "(${tiles[it.i].l},${tiles[it.i].t})${TileBank.name(type[it.i])}${if (it.match) "配" else if (it.pair) "對" else "放"}=%.1f".format(it.v)
        }).append(" 搜尋節點=$nodes 記憶=${memo.size}${if (truncated) "（達上限，取目前最佳）" else ""} ${ms}ms")

        if (best != null) {
            val i = best.i
            val st = if (best.match) Status.MATCH else if (best.pair) Status.PAIR else Status.PLACE
            val why = when (st) {
                Status.MATCH -> "配托盤 ${TileBank.name(type[i])}"
                Status.PAIR -> "盤面成對（第一張）${TileBank.name(type[i])}"
                else -> "放入托盤 ${TileBank.name(type[i])}"
            } + " 評分=%.1f".format(best.v)
            return Plan(st, tiles[i], type[i], why, d.toString(), nodes, truncated, tray)
        }

        // ---- 沒有「已知且安全」的步：分清楚原因
        val physFree = (0 until n).filter { open(it, 0L) }
        val uncertain = physFree.filter { type[it] < 0 && rf.rec[it] != null && tiles[it].face?.full == true }
        if (physFree.isEmpty()) {
            d.append("\n  沒有偵測到可點的牌（牌=$n）")
            return Plan(if (n == 0) Status.NO_TILES else Status.RECHECK, null, -1, "沒有可點的牌，重新截圖", d.toString(), nodes, truncated, tray)
        }
        if (uncertain.isNotEmpty()) {
            d.append("\n  不確定的可點牌：").append(uncertain.joinToString(" ") { "(${tiles[it].l},${tiles[it].t})${rf.rec[it]}" })
            if (rechecks < RECHECKS_BEFORE_PROBE)
                return Plan(Status.RECHECK, null, -1, "可點的牌辨識不確定，重新辨識（第 ${rechecks + 1} 次）", d.toString(), nodes, truncated, tray)
            if (tray.size <= cap - 2) {
                // 托盤 ≤ 2 張：放入一張未知牌最多變 3 張，不會輸；進托盤後可再辨識一次
                val p = uncertain.minByOrNull { rf.rec[it]!!.d1 }!!
                return Plan(Status.PROBE, tiles[p], -1, "探測：托盤 ${tray.size} 張，安全放入不確定的牌 ${rf.rec[p]}", d.toString(), nodes, truncated, tray)
            }
            // 托盤已 3 張：除了配對以外任何一步都會輸（等同重開）。若有不確定的牌「可能」是托盤裡的某一種，
            // 點它不會比重開更差，而猜對就能繼續。
            // v2.1：「可能」= 到托盤中某一種的距離不比最佳猜測差太多，而且本身不離譜（log 083726 #678 點了一張
            // 最佳猜測是 1 條、只因「第二接近」的百合（距離 43）在托盤裡，結果塞滿）。
            fun plausibility(i: Int): Float {
                val r = rf.rec[i]!!
                return tray.filter { it >= 0 }.minOfOrNull { r.distTo(it) }?.takeIf { it <= PLAUSIBLE_D && it <= r.d1 + PLAUSIBLE_GAP } ?: Float.MAX_VALUE
            }
            val p = uncertain.filter { plausibility(it) < Float.MAX_VALUE }.minByOrNull { plausibility(it) }
            if (p != null) return Plan(Status.PROBE, tiles[p], tray.filter { it >= 0 }.minByOrNull { rf.rec[p]!!.distTo(it) } ?: -1,
                "最後手段：托盤已滿 3 張，點可能配對的不確定牌 ${rf.rec[p]}（不配就等同重開）", d.toString(), nodes, truncated, tray)
            return Plan(Status.NO_SAFE_MOVE, null, -1, "沒有不會塞滿托盤的步（不確定的牌都不像托盤裡的牌）", d.toString(), nodes, truncated, tray)
        }
        if (tr.unknown > 0 && trayArr.size >= cap - 1) {
            // 托盤裡有看不清的牌：它可能和某張可點的牌同種。重新辨識托盤，不要急著重開。
            if (rechecks < RECHECKS_BEFORE_PROBE + 2)
                return Plan(Status.RECHECK, null, -1, "托盤有 ${tr.unknown} 格辨識不確定，重新辨識", d.toString(), nodes, truncated, tray)
        }
        if (trayArr.size < cap - 1) {
            // 托盤還有空間，卻沒有任何可點的牌有可比對的牌面（特效、彈窗遮住…）：不是死局
            return Plan(Status.RECHECK, null, -1, "可點的牌沒有可比對的牌面，重新截圖", d.toString(), nodes, truncated, tray)
        }
        return Plan(Status.NO_SAFE_MOVE, null, -1,
            "沒有不會塞滿托盤的步（托盤 3 張單牌，可點的 ${physFree.size} 張都確定且無法配對）", d.toString(), nodes, truncated, tray)
    }

    /** 版面記憶抽樣：最多幾次、總時間上限（手機上搜尋約比 JVM 測試機慢 3~5 倍，見 更新-v2.1.md） */
    const val PIMC_MAX_SAMPLES = 12
    const val PIMC_MIN_SAMPLES = 3
    const val PIMC_BUDGET_MS = 500L

    /**
     * v2.1：有版面記憶（[LayoutMemory.View]）時，看不到的牌位置已知、種類未知。依「每種牌總數是偶數」
     * 抽樣補上未知種類，對每個樣本做完整資訊的搜尋，投票選畫面上的一步（Perfect-Information Monte Carlo）。
     * 模擬器（主關卡 600 局，同一組洗牌）：14.8% → 22.5%（只換這一項；見 更新-v2.1.md）。
     *
     * 安全性：一律先跑一般規劃；只有一般規劃本來就要點牌（配托盤／成對／放入）時才改選，
     * 而且只會選「畫面上、一般規劃也認為可以點」的牌；其餘情況（探測、重新辨識、沒有安全的步）照一般規劃。
     */
    fun planWithMemory(rf: RecFrame, black: List<Tile>, trayModel: List<Int>?, rechecks: Int,
                       view: LayoutMemory.View?, seed: Long, budgetMs: Long = PIMC_BUDGET_MS): Plan {
        val base = plan(rf, black, trayModel, rechecks)
        if (view == null || base.tile == null || base.status == Status.PROBE) return base
        val t0 = System.currentTimeMillis()
        val all = view.tiles
        val v = view.visible
        val nTypes = if (TileBank.bankClasses > 0) TileBank.bankClasses else 36
        val known = IntArray(all.size) { i -> if (i < v) rf.type[i] else -1 }
        // 已知的牌（托盤 + 盤面）每種張數的奇偶：奇數 → 未知的牌裡至少還有一張這一種
        val cnt = HashMap<Int, Int>()
        for (t in base.tray) if (t >= 0) cnt[t] = (cnt[t] ?: 0) + 1
        for (t in known) if (t >= 0) cnt[t] = (cnt[t] ?: 0) + 1
        val odd = cnt.filter { it.value % 2 == 1 }.keys.toList()
        val unknownIdx = all.indices.filter { known[it] < 0 }
        val rnd = kotlin.random.Random(seed)
        val votes = HashMap<Int, Int>()
        var samples = 0
        while (samples < PIMC_MAX_SAMPLES) {
            val left = budgetMs - (System.currentTimeMillis() - t0)
            if (left <= 20 && samples >= PIMC_MIN_SAMPLES) break
            if (left <= 0) break
            val st = known.copyOf()
            val pool = unknownIdx.shuffled(rnd).toMutableList()
            for (t in odd.shuffled(rnd)) { if (pool.isEmpty()) break; st[pool.removeAt(pool.size - 1)] = t }
            while (pool.size >= 2) { val t = rnd.nextInt(nTypes); st[pool.removeAt(pool.size - 1)] = t; st[pool.removeAt(pool.size - 1)] = t }
            if (pool.isNotEmpty()) st[pool.removeAt(0)] = rnd.nextInt(nTypes)
            val rec = Array<TileBank.Recog?>(all.size) { TileBank.Recog(st[it], 0f, -1, 99f, TileBank.Conf.SURE, listOf(st[it] to 0f)) }
            val a2 = Analysis(rf.a.w, rf.a.h, rf.a.unit, all, rf.a.tray, rf.a.trayCap)
            val p = plan(RecFrame(a2, rec, st, BooleanArray(all.size), rf.tray), black, trayModel, 0, minOf(150L, maxOf(20L, left)))
            samples++
            val k = p.tile?.let { pt -> all.indexOfFirst { it === pt } } ?: -1
            if (k in 0 until v) votes[k] = (votes[k] ?: 0) + 1
        }
        val ms = System.currentTimeMillis() - t0
        val baseIdx = rf.a.tiles.indexOf(base.tile)
        val top = votes.entries.sortedWith(compareByDescending<Map.Entry<Int, Int>> { it.value }.thenBy { if (it.key == baseIdx) 0 else 1 })
        val note = "\n  ${view.note}；抽樣 $samples 次 ${ms}ms，票數：" + top.take(4).joinToString(" ") {
            "(${all[it.key].l},${all[it.key].t})${TileBank.name(rf.type[it.key])}=${it.value}"
        }
        val pick = top.firstOrNull()?.key
        if (samples < PIMC_MIN_SAMPLES || pick == null || pick == baseIdx || rf.type[pick] < 0 || !rf.a.tiles[pick].free ||
            black.any { it.near(rf.a.tiles[pick]) }) {
            return Plan(base.status, base.tile, base.type, base.why, base.detail + note, base.nodes, base.truncated, base.tray)
        }
        val ty = rf.type[pick]
        val tray = base.tray
        val cap = rf.a.trayCap.coerceAtLeast(SLOTS)
        val match = tray.contains(ty)
        if (!match && tray.size >= cap - 1) return Plan(base.status, base.tile, base.type, base.why, base.detail + note, base.nodes, base.truncated, base.tray)
        val pairOnBoard = rf.a.tiles.indices.any { it != pick && rf.type[it] == ty && rf.a.tiles[it].free }
        val st = if (match) Status.MATCH else if (pairOnBoard) Status.PAIR else Status.PLACE
        val why = when (st) {
            Status.MATCH -> "配托盤 ${TileBank.name(ty)}"
            Status.PAIR -> "盤面成對（第一張）${TileBank.name(ty)}"
            else -> "放入托盤 ${TileBank.name(ty)}"
        } + "（版面記憶 ${votes[pick]}/$samples 票；一般規劃選 ${base.tile?.let { "(${it.l},${it.t})" }}）"
        return Plan(st, rf.a.tiles[pick], ty, why, base.detail + note, base.nodes, base.truncated, tray)
    }

    /**
     * 確認沒有安全的步、要故意讓托盤滿出來以使用免費 Revive 時點哪一張：
     * 優先「盤面上還有另一張同種可點」（Revive 之後馬上能配），其次種類已知、壓住最多牌（拿掉後露出較多）。
     */
    fun overflowPick(rf: RecFrame, black: List<Tile>): Tile? {
        val tiles = rf.a.tiles
        val cand = tiles.indices.filter { tiles[it].free && black.none { b -> b.near(tiles[it]) } }
        if (cand.isEmpty()) return null
        fun pairOnBoard(i: Int) = rf.type[i] >= 0 && cand.any { it != i && rf.type[it] == rf.type[i] }
        fun reveal(i: Int) = tiles.count { i in it.coverers }
        val best = cand.maxWithOrNull(compareBy<Int>({ if (pairOnBoard(it)) 1 else 0 }, { if (rf.type[it] >= 0) 1 else 0 }, { reveal(it) })) ?: return null
        return tiles[best]
    }
}
