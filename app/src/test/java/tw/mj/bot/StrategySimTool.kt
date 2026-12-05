package tw.mj.bot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.random.Random

/**
 * 策略模擬器（v2.1）。盤面幾何來自 log：同一關 32 次嘗試合併出的版面（tools/sim_world_level.txt：
 * 每張牌的位置、壓住它的牌、拿掉後才露出它的牌）。牌種每局隨機成對洗牌（遊戲重開也會重新洗牌）。
 * 規則 = Vita 托盤版：4 格、同種成對消除、4 張單牌 = Out of space；可點 = 沒被壓且左右至少一邊空。
 *
 * bot 看到的資訊照實機：只看得到「露出來」的牌（開局 19 張，與實機開局畫面相同）；沒被壓的牌知道種類；
 * 被壓住但看得到的牌依實機 log 的比例（約 70%）猜得出種類。辨識在模擬裡是完美的。
 *
 * 一般測試只跑 [memoryPlannerSmoke]（幾局、檢查不會點到不能點的牌）。完整比較（約 10 分鐘）：
 *   ./gradlew :app:testDebugUnitTest --tests '*StrategySimTool*' -DsimSessions=75 -DsimAttempts=8 -i
 * 75 段 × 每段同一關重開 8 次 = 600 局；三種規劃器用同一組洗牌。
 */
class StrategySimTool {
    class World(val unit: Float, val L: IntArray, val T: IntArray, val R: IntArray, val B: IntArray, val cov: Array<IntArray>, val hid: Array<IntArray>,
                /** v2.5：同一層的左右鄰（由 Vision 的立體格點得到）；null = 用像素距離猜 */
                val sideL: Array<IntArray>? = null, val sideR: Array<IntArray>? = null) {
        val n get() = L.size
    }

    class Result(val win: Boolean, val cleared: Int, val total: Int, val end: String, val moves: Int, val planMsMax: Long, val planMsSum: Long)

    companion object {
        fun loadWorld(path: String = "../tools/sim_world_level.txt"): World {
            var rows = File(path).readLines().filter { it.isNotBlank() && !it.startsWith("#") && !it.startsWith("W ") }.map { it.trim().split(' ') }
            val unit = File(path).readLines().first { it.startsWith("W ") }.split(' ')[3].toFloat()
            fun ints(f: String) = if (f == "-") IntArray(0) else f.split(',').map { it.toInt() }.toIntArray()
            // 牌數要偶數：拿掉一張不壓、不擋任何牌的（合併時漏看的那一張多半在最底層）
            fun side(r: List<String>, tag: String) = r.firstOrNull { it.startsWith(tag) }?.removePrefix(tag) ?: "-"
            if (rows.size % 2 == 1) {
                val dep = HashSet<Int>(); rows.forEach { r -> ints(r[4]).forEach { dep.add(it) }; ints(r[5]).forEach { dep.add(it) } }
                val drop = rows.indices.last { it !in dep }
                fun fix(f: String): String { val c = ints(f).filter { it != drop }.map { if (it > drop) it - 1 else it }; return if (c.isEmpty()) "-" else c.joinToString(",") }
                rows = rows.filterIndexed { i, _ -> i != drop }.map { r -> r.take(4) + fix(r[4]) + fix(r[5]) + r.drop(6).take(1) +
                    r.drop(7).map { c -> if (c.startsWith("L:")) "L:" + fix(c.removePrefix("L:")) else if (c.startsWith("R:")) "R:" + fix(c.removePrefix("R:")) else c } }
            }
            val hasSides = rows.all { r -> r.any { it.startsWith("L:") } }
            return World(unit, IntArray(rows.size) { rows[it][0].toInt() }, IntArray(rows.size) { rows[it][1].toInt() },
                IntArray(rows.size) { rows[it][2].toInt() }, IntArray(rows.size) { rows[it][3].toInt() },
                Array(rows.size) { ints(rows[it][4]) }, Array(rows.size) { ints(rows[it][5]) },
                if (hasSides) Array(rows.size) { ints(side(rows[it], "L:")) } else null,
                if (hasSides) Array(rows.size) { ints(side(rows[it], "R:")) } else null)
        }

        /** v2.5：模擬時的規劃時間上限（手機約比 JVM 慢 3~5 倍：JVM 80 ms ≈ 手機 300 ms） */
        val SIM_PLAN_MS: Long = System.getProperty("simPlanMs")?.toLong() ?: Planner.TIME_MS
        val SIM_PIMC_MS: Long = System.getProperty("simPimcMs")?.toLong() ?: Planner.PIMC_BUDGET_MS

        /** v2.5：固定牌種的位置（-DsimFixed=13,19,20,21）與是否「看不懂」（-DsimBlind=1） */
        val FIXED: Set<Int> = (System.getProperty("simFixed") ?: "").split(',').filter { it.isNotEmpty() }.map { it.toInt() }.toSet()
        const val FIXED_TYPE = 35
        val BLIND_FIXED: Boolean = System.getProperty("simBlind") == "1"

        /** 最近一局開局時看得到／可點的張數（檢查版面用） */
        var lastVisible = 0; var lastFree = 0

        /** mode: "v20" = v2.0 搜尋；"v21" = v2.1 評估；"mem" = v2.1 + 版面記憶（[mem] 跨嘗試沿用） */
        /**
         * 發牌方式（每局的 n/2 對各是哪一種）：
         * - uniform：每一對從 36 種中獨立抽（可重複）。
         * - cap2：同上，但每種最多 2 對（4 張）。
         * - half4：抽 2/3 × 對數 種不同的牌，其中一半各 2 對（4 張）、其餘各 1 對。
         *   log 中最完整的一次嘗試（66 張看到 65 張）是 22 種、11 種 4 張 + 約 11 種 2 張，其他嘗試的部分張數分布也符合。
         */
        fun deal(n: Int, rnd: Random, mode: String = System.getProperty("simDeal") ?: "uniform"): IntArray {
            val pairs = n / 2
            if (mode == "half4") {
                val kinds = (pairs * 2 + 2) / 3
                val types = (0 until 36).shuffled(rnd).take(kinds)
                return (types + types.take(pairs - kinds)).toIntArray()
            }
            val cnt = IntArray(36)
            return IntArray(pairs) {
                var t = rnd.nextInt(36)
                if (mode == "cap2") while (cnt[t] >= 2) t = rnd.nextInt(36)
                cnt[t]++; t
            }
        }

        fun play(w: World, seed: Int, mode: String, mem: LayoutMemory?, pGuess: Double = 0.7, maxMoves: Int = 400,
                 /** v2.5：嘗試經驗圖（需要 [mem] 提供位置編號）；同一副牌重玩時排除已知死邊 */
                 exp: Experience? = null): Result {
            val rnd = Random(seed)
            val n = w.n
            val ty: IntArray
            if (FIXED.isEmpty()) {
                val pairs = deal(n, rnd)
                ty = (pairs.toList() + pairs.toList()).shuffled(rnd).toIntArray()
            } else {
                // v2.5：固定位置的圖片牌（例如 Lv.6 的 4 張企鵝，每次重開都在同樣位置）：牌種固定為 FIXED_TYPE，
                // 其餘位置照常成對洗牌（不用 FIXED_TYPE）；[BLIND_FIXED] = true 時規劃器看不懂它們（v2.4 實機的情形）
                val fx = FIXED.filter { it < n }
                val pairs = deal(n - fx.size, rnd).map { it % FIXED_TYPE }
                val rest = (pairs + pairs).shuffled(rnd)
                var k = 0
                ty = IntArray(n) { i -> if (i in fx) FIXED_TYPE else rest[k++] }
            }
            val guessable = BooleanArray(n) { rnd.nextDouble() < pGuess }
            val rem = BooleanArray(n) { true }
            val tray = ArrayList<Int>()
            val u = w.unit
            val pitch = Vision.PITCH * u
            val anc = Array(n) { HashSet<Int>() }
            fun collect(i: Int, acc: HashSet<Int>) { for (c in w.cov[i]) if (acc.add(c)) collect(c, acc) }
            for (i in 0 until n) collect(i, anc[i])
            fun covered(i: Int) = w.cov[i].any { rem[it] }
            fun hasSide(i: Int, dir: Int): Boolean {
                val sides = if (dir < 0) w.sideL else w.sideR
                if (sides != null) return sides[i].any { rem[it] }
                val sl = w.L[i] + dir * pitch
                return (0 until n).any { j -> j != i && rem[j] && abs(w.T[j] - w.T[i]) <= 0.15f * u && abs(w.L[j] - sl) <= 0.2f * u }
            }
            fun free(i: Int) = rem[i] && !covered(i) && !(hasSide(i, -1) && hasSide(i, +1))
            fun visible(i: Int): Boolean {
                if (!rem[i] || w.hid[i].any { rem[it] }) return false
                val over = anc[i].filter { rem[it] }
                if (over.isEmpty()) return true
                var vis = 0
                for (gy in 0 until 6) for (gx in 0 until 6) {
                    val x = w.L[i] + (w.R[i] - w.L[i]) * (0.05f + 0.9f * gx / 5f)
                    val y = w.T[i] + (w.B[i] - w.T[i]) * (0.05f + 0.9f * gy / 5f)
                    if (over.none { o -> x > w.L[o] && x < w.R[o] && y > w.T[o] && y < w.B[o] }) vis++
                }
                return vis >= 11
            }
            lastVisible = (0 until n).count { visible(it) }; lastFree = (0 until n).count { visible(it) && free(it) }
            var moves = 0; var maxMs = 0L; var sumMs = 0L; var rechecks = 0
            var lastTap: Tile? = null; var first = true
            while (moves < maxMoves) {
                if (rem.none { it }) return Result(tray.isEmpty(), n, n, "win", moves, maxMs, sumMs)
                val vis = (0 until n).filter { visible(it) }
                val idx = HashMap<Int, Int>(); vis.forEachIndexed { k, i -> idx[i] = k }
                val tiles = vis.map { i -> Tile(w.L[i], w.T[i], w.R[i], w.B[i], hasSide(i, -1), hasSide(i, +1)) }
                val known = BooleanArray(vis.size)
                for ((k, i) in vis.withIndex()) {
                    val t = tiles[k]
                    t.covered = covered(i)
                    w.cov[i].filter { rem[it] }.forEach { c -> idx[c]?.let { t.coverers.add(it) } }
                    if (t.covered && t.coverers.isEmpty()) t.coverUnknown = true
                    known[k] = (!t.covered || guessable[i]) && !(BLIND_FIXED && i in FIXED)
                }
                val rec = Array<TileBank.Recog?>(vis.size) { k -> if (known[k]) TileBank.Recog(ty[vis[k]], 0f, -1, 99f, TileBank.Conf.SURE, listOf(ty[vis[k]] to 0f)) else null }
                val type = IntArray(vis.size) { k -> if (known[k]) ty[vis[k]] else -1 }
                val guessed = BooleanArray(vis.size) { k -> known[k] && tiles[k].covered }
                val trayRec = tray.map { TileBank.Recog(it, 0f, -1, 99f, TileBank.Conf.SURE, listOf(it to 0f)) }
                val a = Analysis(720, 1600, u, tiles, emptyList(), 4)
                val rf = RecFrame(a, rec, type, guessed, trayRec)
                val starting = first
                if (mem != null) { if (first) mem.startAttempt(a) else mem.observe(a, lastTap, lastTap != null); first = false; lastTap = null }
                var guide: PlanGuide? = null
                var state = 0L
                val ids = mem?.lastIds?.copyOf() ?: IntArray(0)
                if (exp != null && mem != null) {
                    if (starting) exp.startAttempt(DealIdentity.of(a, rf, "sim"))
                    state = Experience.key(mem.removedIds, tray, 4)
                    exp.observe(state)
                    val dead = exp.deadActions(state)
                    if (dead.isNotEmpty()) guide = PlanGuide { i -> if (i < ids.size && ids[i] in dead) "已知失敗分支" else null }
                }
                val t0 = System.nanoTime()
                val plan = when (mode) {
                    "v20" -> PlannerV20Search.plan(rf, emptyList(), tray.toList(), 0)
                    "mem" -> Planner.planWithMemory(rf, emptyList(), tray.toList(), 0, mem?.view(a), seed * 31L + moves, SIM_PIMC_MS, SIM_PLAN_MS)
                    else -> Planner.plan(rf, emptyList(), tray.toList(), 0, SIM_PLAN_MS, guide)
                }
                val ms = (System.nanoTime() - t0) / 1_000_000
                maxMs = maxOf(maxMs, ms); sumMs += ms
                val cleared = rem.count { !it } - tray.size
                val pt = plan.tile
                if (pt == null) {
                    if (exp != null && mem != null && plan.status == Status.NO_SAFE_MOVE) exp.confirmDead(state, true)
                    if (plan.status == Status.RECHECK && rechecks++ < 3) continue
                    return Result(false, cleared, n, plan.status.name, moves, maxMs, sumMs)
                }
                rechecks = 0
                val k = tiles.indexOfFirst { it === pt || (it.l == pt.l && it.t == pt.t) }
                val i = vis[k]
                if (!free(i)) return Result(false, cleared, n, "illegal", moves, maxMs, sumMs)
                lastTap = tiles[k]
                if (exp != null && mem != null && k < ids.size)
                    exp.recordTap(state, ids[k], plan.candidates.filter { it != k && it < ids.size }.map { ids[it] }.toIntArray(), true)
                moves++
                rem[i] = false
                val j = tray.indexOf(ty[i])
                if (j >= 0) tray.removeAt(j) else tray.add(ty[i])
                if (tray.size >= 4) return Result(false, rem.count { !it } - tray.size, n, "outofspace", moves, maxMs, sumMs)
            }
            return Result(false, rem.count { !it } - tray.size, n, "maxmoves", moves, maxMs, sumMs)
        }
    }

    /** 一般測試：幾局版面記憶模式，不可點到不能點的牌、不可塞滿托盤（規劃器只會在確認沒有安全的步時停下）。 */
    @Test fun memoryPlannerSmoke() {
        val w = loadWorld()
        assertEquals("合併版面 67 張（去掉一張成偶數）", 66, w.n.toLong())
        val mem = LayoutMemory()
        for (at in 0 until 3) {
            val r = play(w, 4242 + at, "mem", mem)
            assertTrue("第 ${at + 1} 局結束原因 ${r.end}", r.end == "win" || r.end == Status.NO_SAFE_MOVE.name)
        }
        assertTrue("三局後記住的位置數 ${mem.entries.size}", mem.entries.size >= 19)
    }

    /** 完整比較（-DsimSessions=… 時才跑）：同一組洗牌，v2.0 搜尋／v2.1 評估／v2.1 + 版面記憶。 */
    @Test fun compare() {
        val sessions = System.getProperty("simSessions")?.toInt() ?: return
        val attempts = System.getProperty("simAttempts")?.toInt() ?: 8
        val w = loadWorld()
        for (mode in listOf("v20", "v21", "mem")) {
            val winsAt = IntArray(attempts); var cleared = 0L; var total = 0L; var maxMs = 0L; var sumMs = 0L; var moves = 0
            val ends = HashMap<String, Int>()
            for (ss in 0 until sessions) {
                val mem = if (mode == "mem") LayoutMemory() else null
                for (at in 0 until attempts) {
                    val r = play(w, 1000 + ss * attempts + at, mode, mem)
                    if (r.win) winsAt[at]++
                    ends[r.end] = (ends[r.end] ?: 0) + 1
                    cleared += r.cleared; total += r.total; maxMs = maxOf(maxMs, r.planMsMax); sumMs += r.planMsSum; moves += r.moves
                }
            }
            val g = sessions * attempts
            println("%-4s 過關 %d/%d (%.1f%%) 平均消除 %.1f%% 依嘗試次序 %s 結束 %s 規劃 平均 %.1fms 最大 %dms".format(mode, winsAt.sum(), g,
                100.0 * winsAt.sum() / g, 100.0 * cleared / total, winsAt.joinToString(","), ends, sumMs.toDouble() / maxOf(1, moves), maxMs))
        }
    }
}
