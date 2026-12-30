package dev.unison.server.video

import kotlin.test.Test
import kotlin.test.assertEquals

class PreviewGpuTest {
    @Test fun parsesNvidiaSmiCsvValues() {
        assertEquals(
            PreviewGpuStats(12, 34, 512, 8192, 61),
            PreviewGpu.parse("12, 34, 512, 8192, 61"), // --format=csv,noheader,nounits
        )
    }

    @Test fun clampsOutOfRangeValues() {
        assertEquals(
            PreviewGpuStats(100, 100, 1_048_576, 1_048_576, 150),
            PreviewGpu.parse("120, 101, 9999999, 9999999, 200"),
        )
    }

    @Test fun malformedOrUnavailableValuesAreUnknown() {
        assertEquals(PreviewGpuStats(), PreviewGpu.parse("0, 1, N/A, 8192, 60"))
        assertEquals(PreviewGpuStats(), PreviewGpu.parse("0, 1, 2, 3"))
        assertEquals(PreviewGpuStats(), PreviewGpu.parse("0, 1, 2, 3, -1"))
    }
}
