package si.uzorcic.trenazer.core

/**
 * Phone vs tablet is decided by the shortest side in dp (smallestScreenWidthDp),
 * which does not change with orientation and is not raw pixel count.
 * 600 dp is Android's usual tablet breakpoint (~7"). Redmi Note 4 is 360 dp; Galaxy Tab 3 is 800 dp.
 */
object ChartLayout {
    const val TABLET_SW_DP = 600
    const val KIND_INTENSITY = 0 // start screen: planned intensity only
    const val KIND_COMBINED = 1  // phone training: one pane, intensity + cad/HR overlays
    const val KIND_SPLIT = 2     // tablet training: two rows

    fun isTablet(smallestWidthDp: Int) = smallestWidthDp >= TABLET_SW_DP
    fun trainingKind(smallestWidthDp: Int) = if (isTablet(smallestWidthDp)) KIND_SPLIT else KIND_COMBINED

    /**
     * Chart height in dp on a landscape training screen after tiles, cue, cadence bar and the 44 dp button row.
     * Buttons sit above the chart, so this is also the space that must stay free of overlap.
     */
    fun chartHeightDp(
        screenH: Int,
        tileH: Int = 80,
        cueH: Int = 22,
        barH: Int = 40,
        btnH: Int = 44,
        padding: Int = 16
    ) = screenH - tileH - cueH - barH - btnH - padding
}
