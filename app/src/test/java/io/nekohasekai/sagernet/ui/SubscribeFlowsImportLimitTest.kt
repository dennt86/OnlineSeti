package app.qthrone.mobile.ui

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream

class SubscribeFlowsImportLimitTest {
    @Test
    fun boundedArchiveEntryAcceptsExactLimit() {
        val input = byteArrayOf(1, 2, 3, 4)
        assertArrayEquals(input, SubscribeFlows.readBoundedImport(ByteArrayInputStream(input), 4, 10))
    }

    @Test
    fun rejectsEntryLargerThanEntryLimit() {
        assertThrows(Exception::class.java) {
            SubscribeFlows.readBoundedImport(ByteArrayInputStream(ByteArray(5)), 4, 10)
        }
    }

    @Test
    fun rejectsEntryThatExceedsRemainingArchiveBudget() {
        assertThrows(Exception::class.java) {
            SubscribeFlows.readBoundedImport(ByteArrayInputStream(ByteArray(5)), 10, 4)
        }
    }
}
