package com.twig.fs.cloud.drive

import org.junit.Assert.assertEquals
import org.junit.Test

class DriveErrorTest {
    @Test fun reportsOnlyTheReasonAndOperation() {
        val body = """{"error":{"message":"private","errors":[{"reason":"userRateLimitExceeded"}]}}"""
        assertEquals(" (files, userRateLimitExceeded)", driveForbiddenDetail("files", body))
        assertEquals(" (download)", driveForbiddenDetail("download", "<html>Forbidden</html>"))
    }
}
