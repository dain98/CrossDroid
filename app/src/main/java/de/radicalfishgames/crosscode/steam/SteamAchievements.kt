package de.radicalfishgames.crosscode.steam

import com.google.protobuf.CodedInputStream
import `in`.dragonbra.javasteam.base.AClientMsgProtobuf
import `in`.dragonbra.javasteam.base.ClientMsgProtobuf
import `in`.dragonbra.javasteam.base.IPacketMsg
import `in`.dragonbra.javasteam.base.PacketClientMsgProtobuf
import `in`.dragonbra.javasteam.enums.EMsg
import `in`.dragonbra.javasteam.enums.EResult
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesClientserverUserstats.CMsgClientGetUserStats as GetStats
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesClientserverUserstats.CMsgClientGetUserStatsResponse as Stats
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesClientserverUserstats.CMsgClientStoreUserStats2 as StoreStats
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesClientserverUserstats.CMsgClientStoreUserStatsResponse as Stored
import `in`.dragonbra.javasteam.steam.handlers.ClientMsgHandler
import `in`.dragonbra.javasteam.steam.steamclient.SteamClient
import `in`.dragonbra.javasteam.steam.steamclient.callbackmgr.CallbackMsg
import `in`.dragonbra.javasteam.types.AsyncJobSingle
import `in`.dragonbra.javasteam.types.JobID
import `in`.dragonbra.javasteam.types.KeyValue
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val GAME_ID = SteamCloudSync.APP_ID.toLong()
private const val TIMEOUT_MS = 30_000L

internal class SteamAchievements(private val client: SteamClient) {
    // Register before connecting: JavaSteam iterates the handler map on its network thread.
    private val handler = StatsHandler().also(client::addHandler)

    fun sync(names: Set<String>): AchievementResult {
        val user = client.steamID?.convertToUInt64() ?: throw IOException("Steam is not logged in")
        return syncAchievements(names, read = {
            val request = ClientMsgProtobuf<GetStats.Builder>(GetStats::class.java, EMsg.ClientGetUserStats)
            request.body.setGameId(GAME_ID).setSteamIdForUser(user).setCrcStats(0).setSchemaLocalVersion(-1)
            Stats.parseFrom(exchange(user, request, EMsg.ClientGetUserStatsResponse))
        }, store = { crc, changes ->
            val request = ClientMsgProtobuf<StoreStats.Builder>(StoreStats::class.java, EMsg.ClientStoreUserStats2)
            request.body.setGameId(GAME_ID).setSettorSteamId(user).setSetteeSteamId(user)
                .setCrcStats(crc).setExplicitReset(false)
            for ((id, value) in changes) {
                request.body.addStatsBuilder().setStatId(id).setStatValue(value)
            }
            Stored.parseFrom(exchange(user, request, EMsg.ClientStoreUserStatsResponse))
        })
    }

    private fun exchange(user: Long, request: AClientMsgProtobuf, expected: EMsg): CodedInputStream {
        if (!client.isConnected || client.steamID?.convertToUInt64() != user) {
            throw IOException("Steam session ended")
        }
        val id = client.getNextJobID()
        request.sourceJobID = id
        val job = AsyncJobSingle<Reply>(client, id).apply { timeout = TIMEOUT_MS }
        handler.waiting = expected to id
        val packet = try {
            client.send(request)
            job.toFuture().get(TIMEOUT_MS, TimeUnit.MILLISECONDS).packet
        } finally {
            handler.waiting = null
        }
        if (packet !is PacketClientMsgProtobuf) {
            throw IOException("Unexpected Steam stats response")
        }
        // ClientMsgProtobuf swallows decode errors. Parse strictly after EMsg, length and header.
        val offset = 8 + packet.header.headerLength
        return CodedInputStream.newInstance(packet.data, offset, packet.data.size - offset)
    }

    private class Reply(val packet: IPacketMsg, id: JobID) : CallbackMsg() {
        init { jobID = id }
    }

    private class StatsHandler : ClientMsgHandler() {
        // Steam can omit the target job on stats replies. This connection has exactly one
        // stats operation in flight, and is closed rather than reused after a timeout.
        @Volatile var waiting: Pair<EMsg, JobID>? = null

        override fun handleMsg(packetMsg: IPacketMsg) {
            val (expected, id) = waiting ?: return
            if (packetMsg.msgType != expected) return
            val target = packetMsg.targetJobID
            if (target == id.value || target == JobID.INVALID.value) {
                client.postCallback(Reply(packetMsg, id))
            }
        }
    }
}

// CrossCode assigns Steam IDs to some trophies that Valve doesn't list for this app.
// Distinguish those from both verified unlocks and supported names still awaiting confirmation.
internal class AchievementResult(val confirmed: Set<String>, val unsupported: Set<String> = emptySet())

internal fun syncAchievements(
    names: Set<String>,
    read: () -> Stats,
    store: (Int, Map<Int, Int>) -> Stored,
): AchievementResult {
    val before = read()
    val plan = before.plan(names)
    if (plan.changes.isEmpty()) return plan.result

    val result = store(before.crcStats, plan.changes)
    if (result.statsOutOfDate) throw IOException("Steam stats changed during sync")
    if (result.gameId != GAME_ID || result.eresult != EResult.OK.code() || result.statsFailedValidationCount != 0) {
        throw IOException("Steam rejected the achievement update")
    }
    return read().plan(names).result
}

private class Plan(val changes: Map<Int, Int>, val result: AchievementResult)

private fun Stats.plan(names: Set<String>): Plan {
    if (gameId != GAME_ID || eresult != EResult.OK.code() || !hasCrcStats()) {
        throw IOException("Steam did not return current CrossCode stats")
    }
    val values = HashMap<Int, Int>()
    for (row in statsList) {
        if (!row.hasStatId() || !row.hasStatValue() || values.put(row.statId, row.statValue) != null) {
            throw IOException("Incomplete or duplicate Steam stat")
        }
    }

    val root = KeyValue()
    val input = schema.newInput()
    if (!root.tryReadAsBinary(input) || input.available() != 0) invalidSchema()
    val app = GAME_ID.toString()
    if (root.name?.toLongOrNull() != null && root.name != app) invalidSchema()
    val stats = (root.child(app) ?: root).child("stats") ?: invalidSchema()
    val seenIds = HashSet<Int>()
    val seenNames = HashSet<String>()
    val changes = mutableMapOf<Int, Int>()
    val confirmed = mutableSetOf<String>()
    for (stat in stats.children) {
        val id = stat.name?.toIntOrNull() ?: invalidSchema()
        if (id < 0 || !seenIds.add(id)) invalidSchema()
        val bits = stat.child("bits") ?: continue
        val type = stat.field("type")
        val typeId = stat.field("type_int")
        if (type != null && type != "4" && !type.equals("ACHIEVEMENTS", ignoreCase = true)) invalidSchema()
        if (typeId != null && typeId != "4") invalidSchema()
        if (type == null && typeId == null) invalidSchema()

        // Steam omits untouched rows. Start with the entire word, including bits unknown to this client.
        val original = values[id] ?: 0
        var updated = original
        var defined = 0
        for (entry in bits.children) {
            val index = entry.name?.toIntOrNull() ?: invalidSchema()
            if (index !in 0..31) invalidSchema()
            entry.field("bit")?.let { if (it.toIntOrNull() != index) invalidSchema() }
            val mask = 1 shl index
            val name = entry.field("name") ?: invalidSchema()
            if (defined and mask != 0 || name.isBlank() || !seenNames.add(name)) invalidSchema()
            defined = defined or mask
            if (name !in names) continue
            if (original and mask != 0) confirmed.add(name)
            updated = updated or mask
        }
        if (updated != original) changes[id] = updated
    }
    if (seenNames.isEmpty()) invalidSchema()
    for (block in achievementBlocksList) {
        if (block.achievementId in changes && block.achievementId !in values &&
            (0 until block.unlockTimeCount).any { block.getUnlockTime(it) != 0 }) {
            throw IOException("Steam omitted an unlocked achievement block")
        }
    }
    return Plan(changes, AchievementResult(confirmed, names - seenNames))
}

// KeyValue's normal lookup silently chooses the first of several conflicting fields.
private fun KeyValue.child(key: String): KeyValue? {
    var match: KeyValue? = null
    for (node in children) {
        if (!key.equals(node.name, ignoreCase = true)) continue
        if (match != null) invalidSchema()
        match = node
    }
    return match
}

private fun KeyValue.field(key: String): String? = child(key)?.let { it.value ?: invalidSchema() }

private fun invalidSchema(): Nothing = throw IOException("Invalid Steam achievement schema")
