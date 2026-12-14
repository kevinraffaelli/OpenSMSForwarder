package dev.smsforwarder.ui

import dev.smsforwarder.persistence.ConfigItem
import dev.smsforwarder.telegram.MiniAppUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Config screens' status, landing screen and wording (Specification §2, §4, §6 step 2, §12.1, §13.6). */
class SetupStatusTest {

    private val all = ConfigItem.entries.toSet()

    @Test
    fun ready_followsTheSwitch() {
        assertEquals(ForwardingStatus.Forwarding, ForwardingStatus.of(storedOn = true, missing = emptySet()))
        assertEquals(ForwardingStatus.Paused, ForwardingStatus.of(storedOn = false, missing = emptySet()))
    }

    @Test
    fun notReady_isBlockedWhenStoredOn_elseNotSetUp() {
        val missing = setOf(ConfigItem.KEY, ConfigItem.MINIAPP_URL)
        assertEquals(
            ForwardingStatus.Blocked(listOf(ConfigItem.MINIAPP_URL, ConfigItem.KEY)),
            ForwardingStatus.of(storedOn = true, missing = missing),
        )
        assertEquals(
            ForwardingStatus.NotSetUp(listOf(ConfigItem.MINIAPP_URL, ConfigItem.KEY)),
            ForwardingStatus.of(storedOn = false, missing = missing),
        )
    }

    @Test
    fun switch_canTurnOnOnlyWhenReady_andOffWhenBlocked() {
        val notSetUp = ForwardingStatus.of(false, all)
        assertFalse(notSetUp.switchOn)
        assertFalse(notSetUp.switchEnabled)

        val blocked = ForwardingStatus.of(true, all)
        assertTrue(blocked.switchOn)
        assertTrue(blocked.switchEnabled) // so it can be turned off

        val paused = ForwardingStatus.of(false, emptySet())
        assertFalse(paused.switchOn)
        assertTrue(paused.switchEnabled)

        val forwarding = ForwardingStatus.of(true, emptySet())
        assertTrue(forwarding.switchOn)
        assertTrue(forwarding.switchEnabled)
    }

    // Specification §2: the screen a launch opens on.
    private val checklistDone = SetupChecklist(
        smsPermission = true,
        batteryUnrestricted = true,
        unusedAppRestrictionsOff = true,
    )

    @Test
    fun landing_isRulesWhenSetupIsComplete() {
        assertEquals(Screen.RULES, landingScreen(emptySet(), checklistDone))
    }

    @Test
    fun landing_isSetupForEachMissingItem() {
        for (item in ConfigItem.entries) {
            assertEquals(item.name, Screen.SETUP, landingScreen(setOf(item), checklistDone))
        }
        assertEquals(Screen.SETUP, landingScreen(all, checklistDone))
    }

    @Test
    fun landing_isSetupForEachFailingChecklistRow() {
        assertEquals(Screen.SETUP, landingScreen(emptySet(), checklistDone.copy(smsPermission = false)))
        assertEquals(Screen.SETUP, landingScreen(emptySet(), checklistDone.copy(batteryUnrestricted = false)))
        assertEquals(Screen.SETUP, landingScreen(emptySet(), checklistDone.copy(unusedAppRestrictionsOff = false)))
        assertEquals(Screen.SETUP, landingScreen(emptySet(), SetupChecklist())) // nothing checked yet
    }

    @Test
    fun landing_countsAMissingUnusedAppSettingAsFine() {
        assertEquals(Screen.RULES, landingScreen(emptySet(), checklistDone.copy(unusedAppRestrictionsOff = null)))
    }

    @Test
    fun landing_ignoresNotificationAccess() {
        // The notification reader is optional (Specification §14.5).
        for (access in listOf(false, true)) {
            for (sensitive in listOf(null, false, true)) {
                val checklist = checklistDone.copy(notificationAccess = access, sensitiveNotificationsAllowed = sensitive)
                assertEquals(Screen.RULES, landingScreen(emptySet(), checklist))
            }
        }
    }

    @Test
    fun landing_ignoresContactsAndTheRestrictedSettingsHint() {
        // Contacts are only for senderName rules; the hint is shown, not checked.
        for (contacts in listOf(false, true)) {
            for (hint in listOf(false, true)) {
                val checklist = checklistDone.copy(contactsPermission = contacts, showRestrictedSettingsHint = hint)
                assertEquals(Screen.RULES, landingScreen(emptySet(), checklist))
            }
        }
    }

    @Test
    fun missing_isInSetupFlowOrder() {
        assertEquals(
            listOf(ConfigItem.TOKEN, ConfigItem.CHAT, ConfigItem.MINIAPP_URL, ConfigItem.KEY),
            SetupText.ordered(all),
        )
        assertEquals("bot token, chat, Mini App URL, encryption key", SetupText.describeMissing(all))
        assertEquals("chat, encryption key", SetupText.describeMissing(setOf(ConfigItem.KEY, ConfigItem.CHAT)))
    }

    @Test
    fun everyItemAndReason_hasDistinctText() {
        val items = ConfigItem.entries.map { SetupText.describe(it) }
        assertEquals(items.size, items.toSet().size)
        assertTrue(items.all { it.isNotBlank() })
        val reasons = MiniAppUrl.Reason.entries.map { SetupText.describe(it) }
        assertEquals(reasons.size, reasons.toSet().size)
        assertTrue(reasons.all { it.isNotBlank() })
    }

    @Test
    fun reasonText_matchesTheValidator() {
        fun reasonOf(url: String) = (MiniAppUrl.validate(url) as MiniAppUrl.Validation.Invalid).reason
        assertEquals("The URL needs a path: add / after the host name.", SetupText.describe(reasonOf("https://example.com")))
        assertEquals("The URL must start with https:// (lowercase).", SetupText.describe(reasonOf("http://example.com/")))
    }
}
