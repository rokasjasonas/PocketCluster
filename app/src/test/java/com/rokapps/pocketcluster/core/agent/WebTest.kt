package com.rokapps.pocketcluster.core.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class WebTest {
    @Test fun htmlToTextDropsScriptsAndKeepsStructure() {
        val html = """<html><head><title>x</title><style>p{}</style></head><body>
            <h1>Title &amp; more</h1><script>alert(1)</script><p>Para&nbsp;one</p><ul><li>a</li><li>b</li></ul></body></html>"""
        assertEquals("Title & more\nPara one\n• a\n• b", Web.htmlToText(html))
    }

    @Test fun duckDuckGoLite() {
        val html = """<a rel="nofollow" href="https://github.com/ggml-org/llama.cpp" class='result-link'>llama.cpp <b>RPC</b></a>
            <td class='result-snippet'>Run <b>LLMs</b> across machines</td>"""
        assertEquals(
            listOf(Web.Result("llama.cpp RPC", "https://github.com/ggml-org/llama.cpp", "Run LLMs across machines")),
            Web.duckDuckGo(html),
        )
    }
}
