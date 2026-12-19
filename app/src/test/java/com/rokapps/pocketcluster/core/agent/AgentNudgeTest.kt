package com.rokapps.pocketcluster.core.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentNudgeTest {
    @Test fun announcementsAreNudged() {
        assertTrue(Agent.announcesAction("I'll create the file hello.sh now."))
        assertTrue(Agent.announcesAction("Let me list the folder first."))
        assertTrue(Agent.announcesAction("Here is what I will do:"))
        assertTrue(Agent.announcesAction("First, I need to read build.gradle."))
        assertTrue(Agent.announcesAction("Please run the script to see the actual count."))
        assertTrue(Agent.announcesAction("You can run it with sh count.sh."))
        assertTrue(Agent.announcesAction("The file `greet.sh` is located in the project folder, and we can now run it directly with `sh greet.sh`."))
    }

    @Test fun finishedAnswersAreNot() {
        assertFalse(Agent.announcesAction("The folder demo now contains a.txt, b.txt and c.txt."))
        assertFalse(Agent.announcesAction("Done. hello.sh prints Hello from PocketCluster."))
        assertFalse(Agent.announcesAction(""))
    }

    @Test fun fakeSuccessIsCaught() {
        // Verbatim Qwen3-0.6B reply that had called no tool at all.
        val reply = "1. Call `write_file` with path `/scratch/greet.sh` and content `#!/bin/sh echo Hello`.\n\n" +
            "The file `greet.sh` was created and made executable, and it was successfully executed."
        assertTrue(Agent.claimsDone(reply))
        assertTrue(Agent.looksLikeWork(reply))
        assertTrue(Agent.looksLikeWork("1. Create greet.sh:\n```sh\necho hi\n```"))
        assertFalse(Agent.claimsDone("A GGUF file stores the model weights and metadata."))
        assertFalse(Agent.looksLikeWork("A GGUF file stores the model weights and metadata."))
    }

    @Test fun repetitionLoopIsDetected() {
        val loop = "The script `greet.sh` has been created, placed in the project folder, and is now executable. " +
            "You can run it with `./greet.sh`. Lazarus! 💪. ✅. 🎉. "
        assertTrue(AgentClient.repeating("Sure. " + loop.repeat(4)))
        assertFalse(AgentClient.repeating(loop.repeat(2)))
        assertFalse(AgentClient.repeating("Created a.txt with the first line of text.\nCreated b.txt with the second line of text.\n" +
            "Created c.txt with the third line of text.\nCreated d.txt with the fourth line of text."))
    }

    @Test fun failures() {
        assertTrue(Agent.failed("exit 127\nsh: count.sh: not found"))
        assertTrue(Agent.failed("error: path '../x' is outside the workspace"))
        assertFalse(Agent.failed("exit 0\n3"))
        assertFalse(Agent.failed("Wrote 3 lines to count.sh"))
    }

    @Test fun tokenLabels() {
        assertTrue(Agent.tokens(950) == "950")
        assertTrue(Agent.tokens(4096) == "4.1K")
    }
}

class LowBitWarningTest {
    @Test fun flagsOneAndTwoBitQuants() {
        org.junit.Assert.assertNotNull(com.rokapps.pocketcluster.ui.lowBitWarning("Qwen3-0.6B-UD-IQ1_S.gguf"))
        org.junit.Assert.assertNotNull(com.rokapps.pocketcluster.ui.lowBitWarning("model-Q2_K.gguf"))
        org.junit.Assert.assertNull(com.rokapps.pocketcluster.ui.lowBitWarning("Qwen3-0.6B-Q8_0.gguf"))
        org.junit.Assert.assertNull(com.rokapps.pocketcluster.ui.lowBitWarning("Qwen3-30B-A3B-Q4_K_M-00001-of-00002.gguf"))
    }
}
