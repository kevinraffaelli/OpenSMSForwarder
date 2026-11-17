package dev.smsforwarder.persistence

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.smsforwarder.domain.Predicate
import dev.smsforwarder.domain.Rule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule as JUnitRule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RuleRepositoryTest {

    @get:JUnitRule
    val tmp = TemporaryFolder()

    private val rulesKey = stringPreferencesKey("rules_json")

    // One DataStore per file. It must run in backgroundScope: the test's own
    // scope would wait for the store's actor forever.
    private fun newStore(scope: CoroutineScope): DataStore<Preferences> =
        PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { tmp.newFile("rules.preferences_pb").also { it.delete() } },
        )

    private fun rule(i: Int) = Rule(id = "r$i", name = "Rule $i", enabled = true, predicates = listOf(Predicate.ForwardAll()))

    @Test
    fun emptyStore_isLoadedAndEmpty() = runTest {
        val repo = RuleRepository(newStore(backgroundScope))
        assertEquals(RulesState.Loaded(emptyList()), repo.state.first())
        assertEquals(emptyList<Rule>(), repo.currentForEvaluation())
    }

    @Test
    fun update_persistsTheTransform() = runTest {
        val repo = RuleRepository(newStore(backgroundScope))
        assertTrue(repo.update { it + rule(1) })
        assertTrue(repo.update { list -> list.map { it.copy(enabled = false) } })
        assertEquals(RulesState.Loaded(listOf(rule(1).copy(enabled = false))), repo.state.first())
    }

    @Test
    fun concurrentUpdates_areNotLost() = runTest {
        val repo = RuleRepository(newStore(backgroundScope))
        (1..50).map { i -> async { repo.update { it + rule(i) } } }.awaitAll()
        val loaded = repo.state.first() as RulesState.Loaded
        assertEquals((1..50).map { "r$it" }.toSet(), loaded.rules.map { it.id }.toSet())
        assertEquals(50, loaded.rules.size)
    }

    @Test
    fun corruptJson_isUnreadable_untilReset() = runTest {
        val store = newStore(backgroundScope)
        val repo = RuleRepository(store)
        val corrupt = """[{"id":"r","predicates":"""
        store.edit { it[rulesKey] = corrupt }

        assertEquals(RulesState.Unreadable, repo.state.first())
        assertEquals(emptyList<Rule>(), repo.currentForEvaluation())

        assertFalse(repo.update { it + rule(1) })
        assertEquals(corrupt, store.data.first()[rulesKey])

        repo.reset()
        assertEquals(RulesState.Loaded(emptyList()), repo.state.first())
        assertTrue(repo.update { it + rule(1) })
        assertEquals(RulesState.Loaded(listOf(rule(1))), repo.state.first())
    }

    @Test
    fun ruleWithoutPredicates_isUnreadable() = runTest {
        // Rule's init check (Specification §5.1: ≥1 predicate) fails during decoding.
        val store = newStore(backgroundScope)
        val repo = RuleRepository(store)
        store.edit { it[rulesKey] = """[{"id":"r","name":"n","enabled":true,"predicates":[]}]""" }
        assertEquals(RulesState.Unreadable, repo.state.first())
    }
}
