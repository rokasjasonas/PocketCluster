package com.rokapps.pocketcluster.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HuggingFaceTest {
    @Test fun `Q4_K_M estimate matches a real file within 3 percent`() {
        // unsloth/Qwen3-30B-A3B-GGUF: 30,532,122,624 params; Q4_K_M file is 18,556,686,912 bytes.
        val est = HuggingFace.Repo("x", 0, 0, params = 30_532_122_624).q4Bytes
        assertTrue(kotlin.math.abs(est - 18_556_686_912) < 18_556_686_912 * 0.03)
    }

    @Test fun `parameter counts are formatted compactly`() {
        assertEquals("30.5B", HuggingFace.formatParams(30_532_122_624))
        assertEquals("8B", HuggingFace.formatParams(8_030_000_000))
        assertEquals("596M", HuggingFace.formatParams(596_049_920))
    }

    @Test fun `moe is detected from the architecture`() {
        assertTrue(HuggingFace.Repo("x", 0, 0, architecture = "qwen3moe").isMoe)
    }
}
