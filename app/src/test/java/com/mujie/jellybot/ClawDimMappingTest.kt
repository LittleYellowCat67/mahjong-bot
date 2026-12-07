package com.mujie.jellybot

import org.junit.Test

/**
 * v2.32 evidence (log 20261207): the same 20 deck jellies read by a settled Claw view (14:20:21.269, x=0.65) and, 3 s later at
 * the same deck position, by one still opening (14:20:24.548, x=0.47). Prints which board colour each read is matched to.
 */
class ClawDimMappingTest {
    private fun rgb(h: String) = Rgb(h.substring(1, 3).toInt(16), h.substring(3, 5).toInt(16), h.substring(5, 7).toInt(16))
    private val clusters = listOf("#272f33", "#fb8405", "#fdee05", "#f2b982", "#6a4149", "#fdf3a8", "#0fba62", "#ebebeb", "#8f0209", "#ef0604").map { rgb(it) }
    private val names = listOf("black", "orange", "yellow", "tan", "mauve", "cream", "green", "white", "darkred", "red")
    val settled = listOf("#4ab3cd", "#7d5057", "#7c5057", "#313d47", "#313c47", "#ffff2f", "#323d48", "#a80402", "#a70403", "#ff9e1a",
        "#a60502", "#323d48", "#10cd72", "#313d47", "#ff9e1a", "#ffa11c", "#4eb7d0", "#ffa01b", "#ffc785", "#313c47")
    val opening = listOf("#b2e4ee", "#593036", "#593037", "#1b242a", "#1c242b", "#e3a50d", "#1b2329", "#750005", "#760005", "#e06a02",
        "#750005", "#1b2329", "#048d49", "#1b242a", "#e06a02", "#de6802", "#bbe9f2", "#df6802", "#cb8d50", "#1c242b")

    @Test fun mapping() {
        var wrong = 0; var jellies = 0
        for (i in settled.indices) {
            val a = Analyzer().matchCluster(rgb(settled[i]), clusters); val b = Analyzer().matchCluster(rgb(opening[i]), clusters)
            val na = names.getOrElse(a) { "none" }; val nb = names.getOrElse(b) { "none" }
            val ice = settled[i] == "#4ab3cd" || settled[i] == "#4eb7d0"
            if (!ice) { jellies++; if (na != nb) wrong++ }
            println("%-8s %-8s -> %-8s | %-8s -> %-8s %s".format(settled[i], opening[i], na, nb, if (ice) "(ice)" else "", if (!ice && na != nb) "<< DIFFERENT" else ""))
        }
        println("jellies whose matched colour changes when read mid-opening: $wrong of $jellies")
    }
}
