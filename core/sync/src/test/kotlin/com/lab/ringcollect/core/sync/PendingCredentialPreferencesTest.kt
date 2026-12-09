package com.lab.ringcollect.core.sync

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test

/** Synthetic preferences model: failed commit updates memory but not the durable map. */
class PendingCredentialPreferencesTest {
    private class Preferences {
        private val memory = HashMap<String, String>()
        private val durable = HashMap<String, String>()
        var failNextCommit = false
        var commits = 0
        val prefs = Proxy.newProxyInstance(SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "getString" -> memory[args!![0] as String] ?: args[1]
                "edit" -> editor()
                else -> error("Unexpected preferences call: ${method.name}")
            }
        } as SharedPreferences
        private fun editor(): SharedPreferences.Editor {
            val changes = LinkedHashMap<String, String?>()
            return Proxy.newProxyInstance(SharedPreferences.Editor::class.java.classLoader,
                arrayOf(SharedPreferences.Editor::class.java)) { proxy, method, args ->
                when (method.name) {
                    "putString" -> { changes[args!![0] as String] = args[1] as String?; proxy }
                    "remove" -> { changes[args!![0] as String] = null; proxy }
                    "commit" -> {
                        commits++
                        changes.forEach { (key, value) -> if (value == null) memory.remove(key) else memory[key] = value }
                        val success = !failNextCommit
                        failNextCommit = false
                        if (success) { durable.clear(); durable.putAll(memory) }
                        success
                    }
                    else -> error("Unexpected editor call: ${method.name}")
                }
            } as SharedPreferences.Editor
        }
        fun restart() { memory.clear(); memory.putAll(durable) }
        fun durableIsEmpty() = durable.isEmpty()
    }
    private val mac = "00:11:22:33:44:55"
    private val otherMac = "00:11:22:33:44:66"
    private fun id(fill: Int) = ByteArray(16) { fill.toByte() }
    private fun assertSameId(expected: ByteArray, actual: ByteArray?) = assertTrue(actual?.contentEquals(expected) == true)

    @Test fun pendingIsNotConfirmedAndPromotionIsOneDurableCommitWithDefensiveCopies() {
        val preferences = Preferences()
        val store = PreferenceXalgoCredentials(preferences.prefs)
        val original = id(11)
        store.savePending(mac, original)
        assertFalse(store.has(mac)); assertNull(store.get(mac))
        store.getPending(mac)!!.fill(0)
        assertSameId(original, store.getPending(mac))
        val before = preferences.commits
        store.save(mac, original)
        assertEquals(before + 1, preferences.commits)
        assertTrue(store.has(mac)); assertNull(store.getPending(mac))
        store.get(mac)!!.fill(0)
        assertSameId(original, store.get(mac))
        preferences.restart()
        val reopened = PreferenceXalgoCredentials(preferences.prefs)
        assertSameId(original, reopened.get(mac)); assertNull(reopened.getPending(mac))
    }

    @Test fun cachedPendingAfterFailedCommitStillNeedsSuccessfulPersistence() {
        val preferences = Preferences()
        val store = PreferenceXalgoCredentials(preferences.prefs)
        preferences.failNextCommit = true
        assertTrue(runCatching { store.savePending(mac, id(12)) }.isFailure)
        assertFalse(store.has(mac))
        assertSameId(id(12), store.getPending(mac))
        assertTrue(preferences.durableIsEmpty())
        store.savePending(mac, store.getPending(mac)!!)
        preferences.restart()
        val reopened = PreferenceXalgoCredentials(preferences.prefs)
        assertFalse(reopened.has(mac)); assertSameId(id(12), reopened.getPending(mac))
    }

    @Test fun failedPromotionCannotBecomeConfirmedThroughALaterCommitForAnotherMac() {
        val preferences = Preferences()
        val store = PreferenceXalgoCredentials(preferences.prefs)
        store.savePending(mac, id(13))
        preferences.failNextCommit = true
        assertTrue(runCatching { store.save(mac, id(13)) }.isFailure)
        assertFalse(store.has(mac)); assertSameId(id(13), store.getPending(mac))
        // A later preferences commit writes its whole memory map, not just this other key.
        store.savePending(otherMac, id(14))
        preferences.restart()
        val reopened = PreferenceXalgoCredentials(preferences.prefs)
        assertFalse(reopened.has(mac)); assertSameId(id(13), reopened.getPending(mac))
        assertFalse(reopened.has(otherMac)); assertSameId(id(14), reopened.getPending(otherMac))
        reopened.savePending(mac, reopened.getPending(mac)!!)
        reopened.save(mac, id(13))
        assertSameId(id(13), reopened.get(mac)); assertNull(reopened.getPending(mac))
    }

    @Test fun explicitRemoveClearsPendingAndConfirmedSlotsDurably() {
        val preferences = Preferences()
        val store = PreferenceXalgoCredentials(preferences.prefs)
        store.savePending(mac, id(15))
        store.save(otherMac, id(16))
        store.remove(mac); store.remove(otherMac)
        preferences.restart()
        val reopened = PreferenceXalgoCredentials(preferences.prefs)
        for (address in listOf(mac, otherMac)) {
            assertFalse(reopened.has(address)); assertNull(reopened.get(address)); assertNull(reopened.getPending(address))
        }
    }

    @Test fun failedRemoveDoesNotLosePendingThroughOtherMacCommit() {
        val preferences = Preferences()
        val store = PreferenceXalgoCredentials(preferences.prefs)
        store.savePending(mac, id(17))
        preferences.failNextCommit = true
        assertTrue(runCatching { store.remove(mac) }.isFailure)
        assertSameId(id(17), store.getPending(mac))
        store.savePending(otherMac, id(18))
        preferences.restart()
        assertSameId(id(17), PreferenceXalgoCredentials(preferences.prefs).getPending(mac))
    }

    @Test fun confirmedCredentialsCannotBeOverwrittenOrTurnedIntoPending() {
        for (store in listOf<XalgoCredentialStore>(InMemoryXalgoCredentialStore(), PreferenceXalgoCredentials(Preferences().prefs))) {
            store.save(mac, id(19))
            assertTrue(runCatching { store.save(mac, id(20)) }.isFailure)
            assertTrue(runCatching { store.savePending(mac, id(20)) }.isFailure)
            assertSameId(id(19), store.get(mac)); assertNull(store.getPending(mac))
        }
    }

    @Test fun inMemoryPendingHasTheSameVisibilityPromotionAndRemovalContract() {
        val store = InMemoryXalgoCredentialStore()
        store.savePending(mac, id(21))
        assertFalse(store.has(mac)); assertNull(store.get(mac))
        store.getPending(mac)!!.fill(0)
        assertSameId(id(21), store.getPending(mac))
        store.save(mac, id(21))
        assertTrue(store.has(mac)); assertNull(store.getPending(mac))
        store.remove(mac)
        assertFalse(store.has(mac)); assertNull(store.getPending(mac))
    }
}
