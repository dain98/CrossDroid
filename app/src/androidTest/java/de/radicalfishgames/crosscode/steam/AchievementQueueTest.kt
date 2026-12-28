package de.radicalfishgames.crosscode.steam

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class AchievementQueueTest {
    private val prefs = InstrumentationRegistry.getInstrumentation().context
        .getSharedPreferences("achievement-queue-test", Context.MODE_PRIVATE)
    private val first = AchievementQueue(prefs, "First")

    @After fun cleanup() {
        prefs.edit().clear().commit()
    }

    @Test fun optInAndPendingUnlocksBelongToOneAccount() {
        first.enqueue("old")
        first.enabled = true
        first.enqueue("kill-boss-crab_1")
        first.enqueue("kill-boss-crab_1")
        first.enqueue("not an ID")
        val second = AchievementQueue(prefs, "Second")
        assertFalse(second.enabled)
        second.enabled = true
        second.flush { error("sent the previous account's trophies") }
        val nextLaunch = AchievementQueue(prefs, "first")
        val sent = mutableSetOf<String>()
        assertTrue(nextLaunch.flush { names ->
            sent.addAll(names)
            AchievementResult(names)
        })
        assertEquals(setOf("kill-boss-crab_1"), sent)
        assertFalse(first.hasPending())
    }

    @Test fun partialAcknowledgementPreservesConcurrentAndUnverifiedUnlocks() {
        first.enabled = true
        first.enqueue("a")
        first.enqueue("b")
        first.enqueue("unique-equip_1")
        assertFalse(first.flush {
            first.enqueue("c")
            AchievementResult(setOf("a"), unsupported = setOf("unique-equip_1"))
        })
        val pending = first.flush { AchievementResult(emptySet()) }
        assertFalse(pending)
        assertTrue(first.hasPending())
        first.flush { names ->
            assertEquals(setOf("b", "c"), names)
            AchievementResult(names)
        }
        assertFalse(first.hasPending())
    }

    @Test fun saveFailureStillFlushesAndPropagatesForLocalFallback() {
        first.enabled = true
        first.enqueue("normal-trees_1")
        val failure = IOException("cloud save unavailable")
        try {
            syncProgress(
                save = { throw failure },
                flushAchievements = {
                    first.flush { names ->
                        assertEquals(setOf("normal-trees_1"), names)
                        AchievementResult(names)
                    }
                },
            )
            error("save failure was swallowed")
        } catch (e: IOException) {
            assertSame(failure, e)
        }
        assertFalse(first.hasPending())
    }

    @Test fun unconfirmedUnlockSurvivesSaveFailureAndRetriesOnNextSync() {
        first.enabled = true
        first.enqueue("normal-trees_1")
        val attempts = mutableListOf<Set<String>>()
        fun flush() = first.flush { names ->
            attempts.add(names)
            AchievementResult(if (attempts.size == 3) names else emptySet())
        }
        try {
            syncProgress({ throw IOException("commit failed") }, ::flush)
            error("save failure was swallowed")
        } catch (_: IOException) {
            assertTrue(first.hasPending())
        }
        assertEquals("Saved. Achievements pending.", syncProgress({ "Saved." }, ::flush))
        assertEquals("Saved.", syncProgress({ "Saved." }, ::flush))
        assertEquals(List(3) { setOf("normal-trees_1") }, attempts)
        assertFalse(first.hasPending())
    }

    @Test fun failedWritesRetryUnlessDisabled() {
        first.enabled = true
        first.enqueue("flawless-apollo")
        try {
            first.flush { throw IOException("disconnected") }
            error("missing failure")
        } catch (_: IOException) {
            assertTrue(first.hasPending())
        }
        first.enabled = false
        first.enabled = true
        first.flush { error("sent discarded unlocks") }
    }
}
