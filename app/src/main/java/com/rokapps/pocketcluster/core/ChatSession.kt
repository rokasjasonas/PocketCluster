package com.rokapps.pocketcluster.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The Chat tab's conversation. Held by the application (not the screen) so switching tabs, or
 * the activity being recreated, neither loses the history nor cancels a reply mid-stream.
 */
class ChatSession(private val cluster: Cluster) {
    data class Bubble(val role: String, val text: String, val thinking: String = "", val meta: String = "")

    private val _bubbles = MutableStateFlow<List<Bubble>>(emptyList())
    val bubbles: StateFlow<List<Bubble>> = _bubbles.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    /** Tokens the conversation occupied in the server's context after the last reply. */
    private val _contextUsed = MutableStateFlow(0)
    val contextUsed: StateFlow<Int> = _contextUsed.asStateFlow()

    private var job: Job? = null

    fun send(text: String) {
        if (_busy.value || text.isBlank()) return
        _bubbles.update { it + Bubble("user", text) }
        val history = _bubbles.value.filter { it.text.isNotEmpty() }.map { ChatMessage(it.role, it.text) }
        _bubbles.update { it + Bubble("assistant", "") }
        val idx = _bubbles.value.lastIndex
        fun edit(f: (Bubble) -> Bubble) = _bubbles.update { l -> if (idx in l.indices) l.toMutableList().also { it[idx] = f(it[idx]) } else l }
        _busy.value = true
        job = cluster.scope.launch {
            val started = System.currentTimeMillis()
            try {
                val stats = ChatClient("http://127.0.0.1:${cluster.serverPort}", cluster.apiKey).stream(history) { thinking, delta ->
                    edit { b -> if (thinking) b.copy(thinking = b.thinking + delta) else b.copy(text = b.text + delta) }
                }
                stats?.contextUsed?.takeIf { it > 0 }?.let { _contextUsed.value = it }
                val secs = (System.currentTimeMillis() - started) / 1000.0
                edit {
                    it.copy(meta = stats?.let { s ->
                        "%d tokens · %.1f tok/s · prompt %.0f tok/s · %.0fs".format(s.tokens, s.tokensPerSecond, s.promptTokensPerSecond, secs)
                    } ?: "")
                }
            } catch (e: CancellationException) {
                edit { it.copy(meta = "stopped") }
            } catch (e: Exception) {
                edit { it.copy(meta = "error: ${e.message}") }
            } finally {
                _busy.value = false
                job = null
            }
        }
    }

    fun stop() { job?.cancel() }

    fun clear() { if (!_busy.value) { _bubbles.value = emptyList(); _contextUsed.value = 0 } }
}
