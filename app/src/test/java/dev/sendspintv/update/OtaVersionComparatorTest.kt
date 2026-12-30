package dev.sendspintv.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OtaVersionComparatorTest {

    @Test
    fun semverComparisonHandlesStandardTagsAndEdgeCases() {
        assertTrue(OtaVersionComparator.isNewer("v1.3.0", "1.2.0"))
        assertTrue(OtaVersionComparator.isNewer("v1.10.0", "1.2.9"))
        assertTrue(OtaVersionComparator.isNewer("v2.0.0", "1.99.99"))
        assertTrue(OtaVersionComparator.isNewer("1.2.1", "1.2.0"))

        assertFalse(OtaVersionComparator.isNewer("v1.3.0", "1.3.0"))
        assertFalse(OtaVersionComparator.isNewer("v1.2.0", "1.3.0"))
        assertFalse(OtaVersionComparator.isNewer("v0.9.9", "1.0.0"))
        assertEquals("1.3.0", OtaVersionComparator.normalizeVersion("v1.3.0"))
    }
}
