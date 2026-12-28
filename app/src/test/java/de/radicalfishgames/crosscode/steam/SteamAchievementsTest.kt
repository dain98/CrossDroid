package de.radicalfishgames.crosscode.steam

import com.google.protobuf.ByteString
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesClientserverUserstats.CMsgClientGetUserStatsResponse as Stats
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesClientserverUserstats.CMsgClientStoreUserStatsResponse as Stored
import `in`.dragonbra.javasteam.types.KeyValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class SteamAchievementsTest {
    private fun group(key: String, vararg items: KeyValue) = KeyValue(key).apply { children.addAll(items) }

    private fun block(id: Int, vararg entries: KeyValue) = group(
        id.toString(), KeyValue("type", "ACHIEVEMENTS"), group("bits", *entries),
    )

    private fun bit(index: Int, name: String) = group(index.toString(), KeyValue("name", name))

    private fun schema(vararg blocks: KeyValue): ByteString {
        val out = ByteString.newOutput()
        group("368340", group("stats", *blocks)).saveToStream(out, true)
        return out.toByteString()
    }

    private val standard = schema(
        block(0, bit(0, "first"), group("31", KeyValue("name", "high"), KeyValue("bit", "31"))),
        block(1, bit(2, "old")),
        block(2, bit(4, "new")),
        group("3", KeyValue("type", "INT")),
    )

    private fun snapshot(data: ByteString = standard) = Stats.newBuilder()
        .setGameId(368340).setEresult(1).setCrcStats(-123).setSchema(data)

    private fun stored() = Stored.newBuilder().setGameId(368340).setEresult(1)

    @Test fun preservesUnrelatedBitsAndReturnsOnlyRequestedReadbackUnlocks() {
        val before = snapshot().apply {
            addStatsBuilder().setStatId(0).setStatValue(128)
            addStatsBuilder().setStatId(1).setStatValue(4)
            addStatsBuilder().setStatId(3).setStatValue(12345)
        }.build()
        val after = before.toBuilder().apply {
            getStatsBuilder(0).setStatValue(Int.MIN_VALUE or 128)
            addStatsBuilder().setStatId(2).setStatValue(16)
        }.build()
        val reads = listOf(before, after).iterator()
        val result = syncAchievements(
            setOf("old", "unknown", "first", "high", "new"), read = { reads.next() },
        ) { crc, changes ->
            assertEquals(-123, crc)
            assertEquals(mapOf(0 to (Int.MIN_VALUE or 129), 2 to 16), changes)
            stored().build()
        }
        assertEquals(setOf("old", "high", "new"), result.confirmed)
        assertEquals(setOf("unknown"), result.unsupported)
    }

    @Test fun alreadyUnlockedAndUnknownNamesDoNotCauseAWrite() {
        val current = snapshot().apply { addStatsBuilder().setStatId(0).setStatValue(-1) }.build()
        val result = syncAchievements(setOf("high", "FIRST", "unknown"), { current }) { _, _ ->
            error("Unexpected store")
        }
        assertEquals(setOf("high"), result.confirmed)
        assertEquals(setOf("FIRST", "unknown"), result.unsupported)
    }

    @Test fun rejectsAmbiguousAndOutOfRangeMappingsBeforeWritingAnyStat() {
        val valid = block(0, bit(0, "first"))
        for (bad in listOf(
            block(1, bit(2, "first")),
            block(1, bit(0, "a"), bit(0, "b")),
            block(0, bit(1, "other")),
            block(1, bit(32, "other")),
            block(1, group("1", KeyValue("bit", "2"), KeyValue("name", "other"))),
            block(1, group("1", KeyValue("name", "a"), KeyValue("name", "b"))),
            group("1", KeyValue("type", "INT"), group("bits", bit(0, "other"))),
        )) {
            rejectBeforeStore(snapshot(schema(valid, bad)).build())
        }
    }

    @Test fun rejectsTruncatedSchemaAndUntrustworthyCurrentValues() {
        rejectBeforeStore(snapshot(standard.substring(0, standard.size() - 2)).build())
        rejectBeforeStore(snapshot().clearCrcStats().build())
        rejectBeforeStore(snapshot().setGameId(1).build())
        rejectBeforeStore(snapshot().setEresult(2).build())
        rejectBeforeStore(snapshot().apply { addStatsBuilder().setStatId(0) }.build())
        rejectBeforeStore(snapshot().apply {
            addStatsBuilder().setStatId(0).setStatValue(32)
            addStatsBuilder().setStatId(0).setStatValue(0)
        }.build())
        rejectBeforeStore(snapshot().apply {
            addAchievementBlocksBuilder().setAchievementId(0).addUnlockTime(123)
        }.build())
    }

    private fun rejectBeforeStore(response: Stats) {
        assertThrows(IOException::class.java) {
            syncAchievements(setOf("first"), { response }) { _, _ -> error("Unsafe store") }
        }
    }

    @Test fun staleOrRejectedStoresDoNotAcknowledgeOrResendTheOldWord() {
        for (result in listOf(
            stored().setStatsOutOfDate(true),
            stored().setEresult(2),
            stored().setGameId(1),
            stored().apply { addStatsFailedValidationBuilder().setStatId(0) },
        )) {
            val reads = listOf(snapshot().build()).iterator()
            val replies = listOf(result.build()).iterator()
            assertThrows(IOException::class.java) {
                syncAchievements(setOf("first"), { reads.next() }) { _, _ -> replies.next() }
            }
        }
    }
}
