// Copyright 2026, AsteriskMETA contributors
// SPDX-License-Identifier: GPL-3.0

package engine.mihomo.runtime

import app.AppState
import engine.mihomo.BundledCore
import engine.mihomo.MihomoControlConfig
import engine.mihomo.MihomoCoreId
import features.tailscale.TailscaleManager
import features.tailscale.TailscalePeer
import features.tailscale.TailscalePing
import features.tailscale.TailscaleStatus
import java.io.IOException
import kotlin.math.roundToLong
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import utils.arrayValue
import utils.intValue
import utils.jsonObjectOrNull
import utils.jsonPrimitiveOrNull
import utils.longValue
import utils.objectValue
import utils.stringValue

private const val FirstStatusTimeoutMillis = 5_000L

// The local controller resolves named top-level outbounds, not provider or group members.
private fun MihomoProxiesState.isTailscale(id: MihomoProxyNodeId): Boolean =
    id.providerName == null && id.fallbackGroupName == null && id in topLevelProxyIds &&
        nodeById[id]?.type.equals("Tailscale", ignoreCase = true)

internal fun StateFlow<MihomoRuntimeState>.tailscaleTags(sessionId: Long? = null): Flow<List<String>> =
    distinctUntilChanged { old, new ->
        old.running == new.running && old.runtimeEpoch == new.runtimeEpoch &&
            old.proxySnapshotEpoch == new.proxySnapshotEpoch && old.proxies === new.proxies
    }.map { snapshot ->
        if (!snapshot.running || snapshot.proxySnapshotEpoch != snapshot.runtimeEpoch ||
            sessionId != null && sessionId != snapshot.runtimeEpoch
        ) {
            emptyList()
        } else {
            snapshot.proxies.topLevelProxyIds.filter(snapshot.proxies::isTailscale).map(MihomoProxyNodeId::name)
        }
    }.distinctUntilChanged()

internal class MihomoTailscaleManager(
    private val runtime: StateFlow<MihomoRuntimeState>,
    private val client: MihomoControlClient,
    private val localControl: (AppState) -> MihomoControlConfig?,
    private val probeToken: () -> String,
) : TailscaleManager {
    override val sessionId: Flow<Long?> = runtime
        .map { current -> current.runtimeEpoch.takeIf { current.running } }
        .distinctUntilChanged()

    override fun observe(state: AppState, sessionId: Long): Flow<List<TailscaleStatus>> = channelFlow {
        runtime.tailscaleTags(sessionId).collectLatest { tags ->
            if (tags.isEmpty()) {
                send(emptyList())
                return@collectLatest
            }
            val [config, token] = session(state, sessionId)
            val streams = tags.map { tag -> observeNode(config, token, sessionId, tag) }
            combine(streams) { statuses -> statuses.toList() }.collect {
                if (isCurrent(sessionId)) send(it)
            }
        }
    }.flowOn(Dispatchers.IO)

    private fun observeNode(
        config: MihomoControlConfig,
        token: String,
        sessionId: Long,
        tag: String,
    ): Flow<TailscaleStatus> = channelFlow {
        // Seed combine immediately. A slow or failed subscription must not hide the other nodes.
        send(TailscaleStatus(tag, "Starting"))
        var consecutiveFailures = 0
        while (isCurrent(sessionId)) {
            consecutiveFailures++
            var unavailable = false
            try {
                coroutineScope {
                    // An initialized stream may legitimately be silent indefinitely.
                    val handshake = launch(Dispatchers.Default) {
                        delay(FirstStatusTimeoutMillis.milliseconds)
                        throw IOException("Missing initial Tailscale status")
                    }
                    try {
                        client.tailscaleEvents(config, token, tag).collect { status ->
                            handshake.cancel()
                            consecutiveFailures = 0
                            unavailable = status.state == "Unavailable"
                            send(status)
                        }
                    } finally {
                        handshake.cancel()
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // Never expose controller responses or peer data in diagnostics.
            }
            if (unavailable) return@channelFlow
            send(TailscaleStatus(tag, "Unavailable"))
            if (consecutiveFailures >= 3) return@channelFlow
            delay(StreamReconnectDelayMillis.milliseconds)
        }
    }.distinctUntilChanged()

    override suspend fun setExitNode(state: AppState, sessionId: Long, tag: String, peerId: String) {
        request(state, sessionId, tag, "exit", peerId)
    }

    override suspend fun ping(state: AppState, sessionId: Long, tag: String, peer: TailscalePeer): TailscalePing =
        decodeTailscalePing(request(state, sessionId, tag, "ping", peer.id))

    private suspend fun request(
        state: AppState,
        sessionId: Long,
        tag: String,
        action: String,
        peerId: String,
    ): String = withContext(Dispatchers.IO) {
        val [config, token] = session(state, sessionId)
        check(runtime.value.proxies.isTailscale(MihomoProxyNodeId(tag)))
        val result = client.postTailscale(config, token, tag, action, peerId)
        check(isCurrent(sessionId))
        result
    }

    private fun isCurrent(sessionId: Long): Boolean = runtime.value.run {
        running && runtimeEpoch == sessionId && proxySnapshotEpoch == sessionId
    }

    private fun session(state: AppState, sessionId: Long): Pair<MihomoControlConfig, String> {
        check(BundledCore.id == MihomoCoreId && isCurrent(sessionId))
        val config = checkNotNull(localControl(state))
        val token = probeToken()
        check(isCurrent(sessionId))
        return config to token
    }
}

internal fun decodeTailscaleStatus(line: String, tag: String): TailscaleStatus {
    val value = line.tailscaleJson()
    if (value.stringValue("name") != tag) throw IOException("Unexpected Tailscale node")
    return TailscaleStatus(
        tag = tag,
        state = value.stringValue("state") ?: throw IOException("Missing Tailscale state"),
        networkName = value.stringValue("networkName") ?: value.stringValue("magicDnsSuffix").orEmpty(),
        self = value.objectValue("self")?.toPeer(),
        peers = value.arrayValue("peers").orEmpty().mapNotNull { it.jsonObjectOrNull()?.toPeer() },
        exitNodeId = value.stringValue("exitNodeId").orEmpty(),
    )
}

private fun JsonObject.toPeer(): TailscalePeer? {
    val id = stringValue("id") ?: return null
    val dnsName = stringValue("dnsName").orEmpty().trimEnd('.')
    val ips = arrayValue("ips").orEmpty().mapNotNull { it.jsonPrimitiveOrNull()?.contentOrNull }
    return TailscalePeer(
        id = id,
        name = dnsName.substringBefore('.').ifBlank { stringValue("hostName") ?: ips.firstOrNull() ?: id },
        dnsName = dnsName,
        ips = ips,
        os = stringValue("os").orEmpty(),
        online = this["online"].jsonPrimitiveOrNull()?.booleanOrNull == true,
        exitNodeOption = this["exitNodeOption"].jsonPrimitiveOrNull()?.booleanOrNull == true,
        lastSeenMillis = (longValue("lastSeen") ?: 0L) * 1_000L,
        keyExpiryMillis = (longValue("keyExpiry") ?: 0L) * 1_000L,
    )
}

private fun decodeTailscalePing(body: String): TailscalePing {
    val value = body.tailscaleJson()
    val latency = value["latencyMs"].jsonPrimitiveOrNull()?.doubleOrNull ?: throw IOException("Missing latency")
    return TailscalePing(
        latencyMillis = latency.roundToLong(),
        direct = value.stringValue("endpoint") != null,
        relay = value.stringValue("peerRelay") ?: value.stringValue("derpRegionCode")
            ?: value.intValue("derpRegionId")?.takeIf { it > 0 }?.let { "DERP $it" }.orEmpty(),
    )
}

private fun String.tailscaleJson(): JsonObject =
    // Parser errors may include private network and peer data.
    runCatching { Json.parseToJsonElement(this).jsonObjectOrNull() }.getOrNull()
        ?: throw IOException("Invalid Tailscale response")
