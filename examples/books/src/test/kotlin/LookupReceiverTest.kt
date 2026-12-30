package com.example.books

import com.kylinos.ai.capability.contract.ErrorCodes
import com.kylinos.ai.capability.contract.RuntimeResponse
import org.junit.Assert.assertEquals
import org.junit.Test

class LookupReceiverTest {
    @Test fun unavailableAndDeniedAreNotEmptySearchResults() {
        val missing = RuntimeResponse.notStarted("1", ErrorCodes.CAPABILITY_UNAVAILABLE, "missing")
        val denied = RuntimeResponse.notStarted("2", ErrorCodes.PERMISSION_DENIED, "denied")
        assertEquals("未找到可用的书架，请检查安装和授权", formatReply(missing))
        assertEquals("应用没有使用书架的权限", formatReply(denied))
    }

    @Test fun lostReplyIsNotReportedAsFailureToExecute() {
        val lost = RuntimeResponse.unknown("3", ErrorCodes.CONNECTION_LOST, "lost")
        assertEquals("查询结果未知，可以重新查询", formatReply(lost))
    }
}
