package tk.glucodata.ui.journal

import org.junit.Assert.*
import org.junit.Test
import tk.glucodata.data.journal.JournalBolusType
import tk.glucodata.data.journal.JournalBuiltInCurveProfile
import tk.glucodata.data.journal.JournalEntry
import tk.glucodata.data.journal.JournalEntrySource
import tk.glucodata.data.journal.JournalEntryType.*
import tk.glucodata.data.journal.JournalInsulinPreset

class JournalInsulinUiTests {
    private val today = 100L..200L

    @Test fun onlyTempBasalsRecordedTodayRestoreCardsWithoutBolusOrIob() {
        val ui = JournalInsulinUi(false, true)
        val basal = JournalEntry(
            id = 1, timestamp = today.first, type = TEMP_BASAL, title = "Basal",
            source = JournalEntrySource.AAPS, durationMinutes = 30, amount = 0.8f,
            sensorSerial = null, note = null, glucoseValueMgDl = null, intensity = null,
            insulinPresetId = null, foodId = null, proteinGrams = null, fatGrams = null,
            sourceRecordId = null, createdAt = 0, updatedAt = 0
        )
        fun visibleAt(timestamp: Long) =
            ui.showMetrics(false, 0f, 0f, listOf(basal.copy(timestamp = timestamp)), today)

        assertFalse(visibleAt(today.first - 1))
        assertTrue(visibleAt(today.first))
        assertTrue(visibleAt(today.last))
        assertFalse(visibleAt(today.last + 1))
    }

    @Test fun disablingOrArchivingLastPresetRemovesOnlyInsulinFromCustomOrder() {
        val order = listOf(NOTE, INSULIN, CARBS, ACTIVITY, FINGERSTICK)
        for (ui in listOf(JournalInsulinUi(false, true), JournalInsulinUi(true, false))) {
            assertEquals(order - INSULIN, ui.actions(order))
            assertEquals(CARBS, ui.initialType(INSULIN))
            assertEquals(NOTE, ui.initialType(NOTE))
        }
        val restored = JournalInsulinUi(true, true)
        assertEquals(order, restored.actions(order))
        assertEquals(INSULIN, restored.initialType(INSULIN))
        assertTrue(restored.showMetrics(false, 0f, 0f, emptyList(), today))
    }

    @Test fun insulinArrivingWhileDisabledRestoresCardsWithoutEnablingEntry() {
        val ui = JournalInsulinUi(false, true)
        assertFalse(ui.showMetrics(false, 0f, 0f, emptyList(), today))
        assertTrue(ui.showMetrics(true, 0f, 0f, emptyList(), today))
        assertTrue(ui.showMetrics(false, 0.1f, 0f, emptyList(), today))
        assertTrue(ui.showMetrics(false, 0f, 0.001f, emptyList(), today))
        assertFalse(ui.canAdd)
    }

    @Test fun bolusTypeDefaultsUnclassifiedAndTracksRetainedBasalClassification() {
        val rapid = JournalInsulinPreset(
            id = 1L, displayName = "Rapid", onsetMinutes = 15, durationMinutes = 240,
            accentColor = 0, curveJson = "", isBuiltIn = true, isArchived = false,
            countsTowardIob = true, sortOrder = 1, curveProfileId = JournalBuiltInCurveProfile.FIASP.storageValue
        )
        val basal = JournalInsulinPreset(
            id = 2L, displayName = "Basal", onsetMinutes = 60, durationMinutes = 1440,
            accentColor = 0, curveJson = "", isBuiltIn = true, isArchived = false,
            countsTowardIob = false, sortOrder = 2, curveProfileId = JournalBuiltInCurveProfile.DEGLUDEC.storageValue
        )
        val customWithoutProfile = rapid.copy(id = 3L, displayName = "Custom", curveProfileId = null, countsTowardIob = true)
        val presets = mapOf(rapid.id to rapid, basal.id to basal, customWithoutProfile.id to customWithoutProfile)

        // New standalone rapid insulin starts unclassified (null).
        val newDraft = buildDraft(
            existingEntry = null, initialType = INSULIN, selectedTimestamp = 1000L, unit = "mmol/L"
        )
        assertNull(newDraft.bolusType)

        // Paired carbs + rapid insulin marks the insulin Meal automatically.
        val pairedDraft = JournalEntryDraft(
            type = CARBS, timestamp = 1000L, title = "Lunch", amountText = "30",
            pairWithDose = true, pairedAmountText = "3", insulinPresetId = rapid.id
        )
        val pairedInputs = pairedDraft.toInputs("mmol/L", null, presets, foodMacrosEnabled = false)
        assertEquals(JournalBolusType.MEAL, pairedInputs.single { it.type == INSULIN }.bolusType)

        // Editing an existing basal entry with a frozen basal snapshot:
        // - Unchanged preset/amount preserves basal classification even when preset has no profile.
        val basalEntry = JournalEntry(
            id = 10L, timestamp = 1000L, sensorSerial = null, type = INSULIN, title = "Custom",
            note = null, amount = 8f, glucoseValueMgDl = null, durationMinutes = null,
            intensity = null, insulinPresetId = customWithoutProfile.id, foodId = null,
            proteinGrams = null, fatGrams = null, source = JournalEntrySource.MANUAL,
            sourceRecordId = null, createdAt = 1000L, updatedAt = 1000L,
            insulinCurveJsonSnapshot = "0:0;60:1;1440:0",
            insulinCurveProfileId = JournalBuiltInCurveProfile.DEGLUDEC.storageValue
        )
        val unchangedBasalDraft = buildDraft(basalEntry, INSULIN, 1000L, "mmol/L")
        assertTrue(unchangedBasalDraft.isSelectedInsulinBasal(customWithoutProfile))
        assertNull(unchangedBasalDraft.copy(bolusType = JournalBolusType.MEAL)
            .toInput("mmol/L", null, presets, foodMacrosEnabled = false)!!.bolusType)

        // - Switching basal -> rapid makes both UI helper and toInput agree on rapid and retain bolusType.
        val switchedToRapid = unchangedBasalDraft.copy(
            insulinPresetId = rapid.id, bolusType = JournalBolusType.MEAL
        )
        assertFalse(switchedToRapid.isSelectedInsulinBasal(rapid))
        assertEquals(
            JournalBolusType.MEAL,
            switchedToRapid.toInput("mmol/L", null, presets, foodMacrosEnabled = false)!!.bolusType
        )

        // - Switching rapid -> basal makes both UI helper and toInput agree on basal and clear bolusType.
        val rapidEntry = basalEntry.copy(
            id = 11L, insulinPresetId = rapid.id, amount = 4f,
            insulinCurveProfileId = JournalBuiltInCurveProfile.FIASP.storageValue,
            bolusType = JournalBolusType.CORRECTION
        )
        val switchedToBasal = buildDraft(rapidEntry, INSULIN, 1000L, "mmol/L")
            .copy(insulinPresetId = basal.id)
        assertTrue(switchedToBasal.isSelectedInsulinBasal(basal))
        assertNull(switchedToBasal.toInput("mmol/L", null, presets, foodMacrosEnabled = false)!!.bolusType)
    }
}
