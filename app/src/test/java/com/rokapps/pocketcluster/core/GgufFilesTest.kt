package com.rokapps.pocketcluster.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GgufFilesTest {
    @Test fun `split parts share one group and display name`() {
        val a = "Q4_K_M/Qwen3-235B-A22B-Q4_K_M-00001-of-00003.gguf"
        val c = "Q4_K_M/Qwen3-235B-A22B-Q4_K_M-00003-of-00003.gguf"
        assertEquals(GgufFiles.groupKey(a), GgufFiles.groupKey(c))
        assertEquals("Qwen3-235B-A22B-Q4_K_M.gguf", GgufFiles.displayName(a.substringAfterLast('/')))
        assertEquals(1, GgufFiles.partIndex(a))
        assertEquals(3, GgufFiles.expectedParts(c))
    }

    @Test fun `single files are their own group`() {
        assertEquals("Qwen3-0.6B-Q8_0.gguf", GgufFiles.groupKey("Qwen3-0.6B-Q8_0.gguf"))
        assertNull(GgufFiles.partIndex("Qwen3-0.6B-Q8_0.gguf"))
    }

    @Test fun `side files are not offered as models`() {
        org.junit.Assert.assertTrue(HuggingFace.isSideFile("MTP/mtp-Qwen3.8-27B-Q4_0.gguf"))
        org.junit.Assert.assertTrue(HuggingFace.isSideFile("mmproj-F16.gguf"))
        org.junit.Assert.assertTrue(HuggingFace.isSideFile("imatrix_unsloth.gguf"))
        org.junit.Assert.assertFalse(HuggingFace.isSideFile("Qwen3.8-27B-UD-Q4_K_XL.gguf"))
        org.junit.Assert.assertFalse(HuggingFace.isSideFile("BF16/Qwen3.8-27B-BF16-00001-of-00002.gguf"))
    }
}
