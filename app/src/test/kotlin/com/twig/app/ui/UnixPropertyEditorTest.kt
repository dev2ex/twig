package com.twig.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UnixPropertyEditorTest {
    @Test fun `IDs support unsigned values below the unchanged sentinel`() {
        assertEquals(0L, UnixPropertyEditor.parseId("0"))
        assertEquals(2147483648L, UnixPropertyEditor.parseId("2147483648"))
        assertEquals(4294967294L, UnixPropertyEditor.parseId("4294967294"))
        assertNull(UnixPropertyEditor.parseId("4294967295"))
    }

    @Test fun `invalid IDs cannot be submitted as ownership changes`() {
        listOf("", "-1", "+1", "1.0", "root", "9223372036854775808").forEach {
            assertNull(it, UnixPropertyEditor.parseId(it))
        }
    }
}
