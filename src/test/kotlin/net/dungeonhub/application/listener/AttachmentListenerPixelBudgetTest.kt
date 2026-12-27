package net.dungeonhub.application.listener

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AttachmentListenerPixelBudgetTest {
    @Test
    fun `dimensions at the budget boundary are allowed`() {
        assertFalse(AttachmentListener.isPixelBudgetExceeded(2, 3, maxPixels = 6))
    }

    @Test
    fun `dimensions above the budget are rejected`() {
        assertTrue(AttachmentListener.isPixelBudgetExceeded(10_000, 10_000, maxPixels = 50_000_000))
    }

    @Test
    fun `missing dimensions do not trigger rejection`() {
        assertFalse(AttachmentListener.isPixelBudgetExceeded(null, 3, maxPixels = 1))
        assertFalse(AttachmentListener.isPixelBudgetExceeded(2, null, maxPixels = 1))
    }

    @Test
    fun `pixel multiplication does not overflow Int`() {
        assertTrue(AttachmentListener.isPixelBudgetExceeded(Int.MAX_VALUE, Int.MAX_VALUE, maxPixels = 1))
    }
}
