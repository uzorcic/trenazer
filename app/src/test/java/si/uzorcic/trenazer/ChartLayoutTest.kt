package si.uzorcic.trenazer

import org.junit.Assert.*
import org.junit.Test
import si.uzorcic.trenazer.core.ChartLayout

class ChartLayoutTest {
    @Test fun phoneIsNotTablet() {
        assertFalse(ChartLayout.isTablet(360)) // Redmi Note 4
        assertFalse(ChartLayout.isTablet(599))
    }

    @Test fun tabletBySmallestWidth() {
        assertTrue(ChartLayout.isTablet(600))
        assertTrue(ChartLayout.isTablet(800)) // Galaxy Tab 3 10.1
    }

    @Test fun trainingKindFollowsScreenWidthNotOrientation() {
        assertEquals(ChartLayout.KIND_COMBINED, ChartLayout.trainingKind(360))
        assertEquals(ChartLayout.KIND_COMBINED, ChartLayout.trainingKind(411))
        assertEquals(ChartLayout.KIND_SPLIT, ChartLayout.trainingKind(600))
        assertEquals(ChartLayout.KIND_SPLIT, ChartLayout.trainingKind(800))
    }

    @Test fun phoneLandscapeLeavesChartBelowEqualButtons() {
        // Redmi Note 4 landscape short side is 360 dp. Tiles, cue, cadence bar and a 44 dp
        // button row sit above the chart, so the graph cannot overlap the buttons.
        val chart = ChartLayout.chartHeightDp(360)
        assertTrue("chart should have at least 80 dp, was $chart", chart >= 80)
    }
}
