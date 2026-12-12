package com.example.meowmba.ui.companion

import org.junit.Assert.*
import org.junit.Test

class LocalModelMemoryAdviceTest {
    @Test fun preservesTheExistingLargeFileWarning() {
        assertTrue(LocalModelMemoryAdvice.warning(46, 100)!!.contains("may run out of memory"))
    }
    @Test fun thresholdRemainsAdvisoryAndDoesNotInventASafeBudget() {
        assertNull(LocalModelMemoryAdvice.warning(45, 100))
        assertNull(LocalModelMemoryAdvice.warning(1, 100))
    }
    @Test fun unavailableMeasurementsDoNotInventWarnings() {
        assertNull(LocalModelMemoryAdvice.warning(100, 0))
        assertNull(LocalModelMemoryAdvice.warning(0, 100))
    }
}
