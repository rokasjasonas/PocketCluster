package com.rokapps.pocketcluster.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.rokapps.pocketcluster.PocketApp
import com.rokapps.pocketcluster.core.agent.Agent
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Remote control for scripts/e2e.sh: `adb shell am broadcast -a com.rokapps.pocketcluster.TEST
 * -n com.rokapps.pocketcluster/.core.TestControl --es cmd <command> [--es arg <value>]`.
 * The reply (JSON) is the broadcast's result data.
 *
 * Guarded by android.permission.DUMP in the manifest: only the adb shell and the system hold it,
 * so other apps on the phone cannot start servers or agent tasks through it.
 */
class TestControl : BroadcastReceiver() {
    companion object {
        @Volatile private var lastTermux = JSONObject()
    }

    override fun onReceive(ctx: Context, intent: Intent) {
        val app = ctx.applicationContext as PocketApp
        val c = app.cluster
        val arg = intent.getStringExtra("arg").orEmpty()
        val reply = runCatching {
            when (intent.getStringExtra("cmd")) {
                "state" -> state(ctx, c, app.agent)
                "worker-start" -> { c.startWorker(); ok() }
                "worker-stop" -> { c.stopWorker(); ok() }
                "peer-add" -> { c.addManualPeer(arg); ok() }
                "peer-remove" -> { c.discovery.peers.value.values.firstOrNull { it.id == arg }?.let { c.removeManualPeer(it) }; ok() }
                "peer-select" -> { if (arg !in c.selected.value) c.toggleSelected(arg); ok() }
                "peer-deselect" -> { if (arg in c.selected.value) c.toggleSelected(arg); ok() }
                "peer-cap" -> { val (id, mb) = arg.split('=', limit = 2); c.setPeerCap(id, mb.toLong()); ok() }
                "ctx" -> { c.contextSize = arg.toInt(); ok() }
                "kv" -> { c.kvType = KvType.valueOf(arg.uppercase()); ok() }
                "draft" -> { c.draftModel = arg.ifEmpty { null }; ok() }
                "server-start" -> {
                    val m = c.models.local.value.firstOrNull { it.name == arg } ?: error("no model $arg; have ${c.models.local.value.map { it.name }}")
                    c.startServer(m); ok()
                }
                "server-stop" -> { c.stopServer(); ok() }
                "server-restart" -> { c.restartServer(); ok() }
                "speedtest" -> { c.runSpeedTest(); ok() }
                // Lines of the llama-server log containing [arg] (API key scrubbed).
                "server-log" -> JSONObject().put("lines", JSONArray(c.server.log.value.filter { arg in it }.takeLast(60)
                    .map { it.replace(c.apiKey, "[redacted]") }))
                "worker-log" -> JSONObject().put("lines", JSONArray(c.worker.log.value.filter { arg in it }.takeLast(60)))
                "agent-auto" -> { app.agent.autoApprove = arg == "on"; ok() }
                "agent-project" -> { app.agent.project = arg; ok() }
                "agent-send" -> { app.agent.send(arg); ok() }
                "agent-reset" -> { app.agent.reset(); ok() }
                "agent-termux" -> { app.agent.useTermux = arg == "on"; ok() }
                // "url key [model]"; empty = this phone's server.
                "agent-endpoint" -> { arg.split(' ').let { a -> app.agent.endpoint = a.getOrElse(0) { "" }; app.agent.endpointKey = a.getOrElse(1) { "" }; app.agent.endpointModel = a.getOrElse(2) { "" } }; ok() }
                // Fire and poll with termux-last: Android delivers broadcasts to an app one at a time, so
                // holding this one open (goAsync) would queue Termux's reply behind it until it timed out.
                "termux-exec" -> {
                    lastTermux = JSONObject().put("running", true)
                    c.scope.launch {
                        lastTermux = runCatching { app.agent.termux.exec(arg, null, 120) }.fold(
                            { r -> JSONObject().put("exit", r.exitCode).put("stdout", r.stdout).put("stderr", r.stderr).put("error", r.error ?: "") },
                            { JSONObject().put("error", it.message) })
                    }
                    ok()
                }
                "termux-last" -> lastTermux
                else -> error("unknown cmd")
            }
        }.getOrElse { JSONObject().put("error", it.message ?: it.javaClass.simpleName) }
        resultData = reply.toString()
    }

    private fun ok() = JSONObject().put("ok", true)

    private fun state(ctx: Context, c: Cluster, agent: Agent) = JSONObject().apply {
        put("role", c.role.value.name)
        when (val s = c.serverState.value) {
            is Cluster.ServerState.Ready -> put("server", "Ready").put("note", s.note ?: "")
                .put("plan", JSONArray(s.plan.shares.map { sh ->
                    JSONObject().put("device", sh.device.label).put("endpoint", sh.device.endpoint).put("loadMb", s.plan.loadMb(sh))
                        .put("usableMb", sh.usableMb).put("layers", sh.layers?.let { "${it.first}-${it.last}" } ?: "")
                        .put("output", sh.hasOutput).put("weight", sh.weight)
                })).put("tensorSplit", s.plan.tensorSplit).put("exact", s.plan.exact)
                .put("directLocal", s.plan.directLocal).put("ngl", s.plan.gpuLayers)
                .put("serverTensorSplit", s.plan.serverTensorSplit)
            is Cluster.ServerState.Loading -> put("server", "Loading").put("step", s.step)
            is Cluster.ServerState.Failed -> put("server", "Failed").put("reason", s.reason)
            Cluster.ServerState.Off -> put("server", "Off")
        }
        c.workerActivity.value.let { put("workerPhase", it.phase.name).put("workerSummary", it.summary).put("workerWeightsMb", it.weightsMb).put("workerAllocatedMb", it.allocatedMb).put("workerHeldMb", it.heldMb) }
        put("selected", JSONArray(c.selected.value.toList()))
        put("peers", JSONArray(c.discovery.peers.value.values.map { p ->
            JSONObject().put("id", p.id).put("name", p.name).put("online", p.online).put("role", p.role ?: "")
                .put("phase", p.activityPhase ?: "").put("activity", p.activity ?: "").put("health", p.health?.label ?: "").put("version", p.version ?: "")
                .put("heldMb", p.heldMb).put("cpuCores", p.cpuCores)
                .put("cores", p.work?.cores ?: -1.0).put("stepsPerSec", p.work?.stepsPerSec ?: -1.0)
                .put("allocatedMb", p.work?.allocatedMb ?: -1)
        }))
        put("health", DeviceInfo.health(ctx).label)
        put("version", DeviceInfo.appVersion(ctx))
        c.localUsage.value.let { u ->
            put("local", JSONObject().put("phase", u.activity.phase.name).put("heldMb", u.heldMb).put("cores", u.cores)
                .put("serverMb", u.serverMb).put("allocatedMb", u.activity.allocatedMb).put("stepsPerSec", u.activity.stepsPerSec))
        }
        put("pending", JSONArray(c.pendingChanges()))
        put("speed", JSONArray(c.speedTest.history.value.take(3).map { it.toJson() }))
        put("agentRunning", agent.running.value)
        put("agentEvents", JSONArray(agent.events.value.takeLast(12).map { e ->
            when (e) {
                is Agent.Event.User -> "user: ${e.text}"
                is Agent.Event.Assistant -> "assistant: ${e.text.take(300)}"
                is Agent.Event.Tool -> "tool ${e.name} ${e.status}: ${e.args.take(120)} -> ${e.result.take(200)}"
                is Agent.Event.Info -> "info: ${e.text}"
            }
        }))
    }
}
