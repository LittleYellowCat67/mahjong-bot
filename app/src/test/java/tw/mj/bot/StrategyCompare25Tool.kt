package tw.mj.bot

import org.junit.Test

/**
 * v2.5 策略比較（-DsimCompare25=sessions 時才跑）：同一組洗牌，v2.4（死局只扣托盤分）與 v2.5（死局重扣）。
 *   -DsimWorld=../tools/sim_world_level.txt（預設）或 ../tools/sim_world_lv6.txt
 */
class StrategyCompare25Tool {
    @Test fun compare() {
        val sessions = System.getProperty("simCompare25")?.toInt() ?: return
        val attempts = System.getProperty("simAttempts")?.toInt() ?: 4
        val w = StrategySimTool.loadWorld(System.getProperty("simWorld") ?: "../tools/sim_world_level.txt")
        val modes = (System.getProperty("simModes") ?: "v24,v25,mem24,mem25").split(',')
        for (mode in modes) {
            Planner.deadAware = mode.endsWith("25")
            val useMem = mode.startsWith("mem")
            var wins = 0; var cleared = 0L; var total = 0L; var maxMs = 0L; var sumMs = 0L; var moves = 0
            val ends = HashMap<String, Int>()
            for (ss in 0 until sessions) {
                val mem = if (useMem) LayoutMemory() else null
                for (at in 0 until attempts) {
                    val r = StrategySimTool.play(w, 1000 + ss * attempts + at, if (useMem) "mem" else "v21", mem)
                    if (r.win) wins++
                    ends[r.end] = (ends[r.end] ?: 0) + 1
                    cleared += r.cleared; total += r.total; maxMs = maxOf(maxMs, r.planMsMax); sumMs += r.planMsSum; moves += r.moves
                }
            }
            val g = sessions * attempts
            println("%-6s 過關 %d/%d (%.1f%%) 平均消除 %.1f%% 結束 %s 規劃 平均 %.1fms 最大 %dms".format(mode, wins, g,
                100.0 * wins / g, 100.0 * cleared / total, ends, sumMs.toDouble() / maxOf(1, moves), maxMs))
        }
        Planner.deadAware = true
    }
}

/**
 * v2.5 B 的模擬驗證（-DsimSameDeal=sessions 時才跑）：每一段都重玩「同一副牌」（遊戲若重開不洗牌就是這種情形），
 * 比較有／沒有經驗圖：同一副牌第幾次嘗試過關、會不會一直死在同一個地方。
 */
class SameDealExperienceTool {
    @Test fun compare() {
        val sessions = System.getProperty("simSameDeal")?.toInt() ?: return
        val attempts = System.getProperty("simAttempts")?.toInt() ?: 6
        val w = StrategySimTool.loadWorld(System.getProperty("simWorld") ?: "../tools/sim_world_level.txt")
        for (useExp in listOf(false, true)) {
            val winsAt = IntArray(attempts); var solved = 0; var repeatsSameDeath = 0
            for (ss in 0 until sessions) {
                val mem = LayoutMemory(); val exp = if (useExp) Experience() else null
                var lastCleared = -1; var won = false
                for (at in 0 until attempts) {
                    val r = StrategySimTool.play(w, 5000 + ss, "v21", mem, exp = exp)
                    if (r.win) { winsAt[at]++; won = true; break }
                    if (r.cleared == lastCleared) repeatsSameDeath++
                    lastCleared = r.cleared
                }
                if (won) solved++
            }
            println("%-8s 同一副牌 %d 段 × 最多 %d 次：過關的段 %d（%.0f%%），依第幾次過關 %s，和上一次死在同樣進度的次數 %d".format(
                if (useExp) "經驗圖" else "無經驗圖", sessions, attempts, solved, 100.0 * solved / sessions, winsAt.joinToString(","), repeatsSameDeath))
        }
    }
}
