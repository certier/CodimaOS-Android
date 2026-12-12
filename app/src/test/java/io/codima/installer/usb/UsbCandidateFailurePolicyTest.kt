package io.codima.installer.usb

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbCandidateFailurePolicyTest {
    @Test
    fun identityFilteredScanContinuesWhenOneCandidateStillAppearsConnected() {
        assertTrue(
            UsbCandidateFailurePolicy.shouldRetry(
                identityFiltering = true,
                deviceStillListed = true,
            )
        )
    }

    @Test
    fun identityFilteredScanContinuesWhenCandidateDetached() {
        assertTrue(
            UsbCandidateFailurePolicy.shouldRetry(
                identityFiltering = true,
                deviceStillListed = false,
            )
        )
    }

    @Test
    fun unfilteredScanOnlyRetriesWhenCandidateDetached() {
        assertTrue(
            UsbCandidateFailurePolicy.shouldRetry(
                identityFiltering = false,
                deviceStillListed = false,
            )
        )
        assertFalse(
            UsbCandidateFailurePolicy.shouldRetry(
                identityFiltering = false,
                deviceStillListed = true,
            )
        )
    }
}
