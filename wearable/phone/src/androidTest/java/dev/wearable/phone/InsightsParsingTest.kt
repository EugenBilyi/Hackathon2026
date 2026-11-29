package dev.wearable.phone

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.OffsetDateTime
import java.util.UUID

/** Recap, automations, suggested actions and recording time on the phone (ADR 0046). */
@RunWith(AndroidJUnit4::class)
class InsightsParsingTest {
    private val id = "f1e1d000-0000-4000-8000-000000000001"

    @Test
    fun summaryKeepsUsableSuggestedActionsAndOldResultsStillParse() {
        val summary = Summary.parse(
            """{"summary":"s","action_items":[],"topics":[],"suggested_actions":[
              {"type":"calendar_event","title":"Tyres","items":[],"start":"2026-11-28T09:00:00+01:00","end":null,
               "due":null,"rrule":null,"location":"Pneuservis","reason":"r"},
              {"type":"webhook","title":"Unknown","items":[],"start":null,"end":null,"due":null,"rrule":null,"location":null,"reason":""},
              {"type":"list","title":"Shopping","items":["Milk"," "],"start":null,"end":null,"due":null,"rrule":null,"location":null,"reason":""}]}""",
        )!!
        assertEquals(listOf("Tyres", "Shopping"), summary.suggestedActions.map { it.title })
        assertEquals(listOf("Milk"), summary.suggestedActions[1].items)
        assertEquals("Pneuservis", summary.suggestedActions[0].location)
        assertTrue(Summary.parse("""{"summary":"s","action_items":[],"topics":[]}""")!!.suggestedActions.isEmpty())
    }

    @Test
    fun recapAndAutomationsParse() {
        val recap = parseRecap(JSONObject("""{"period":"week","session_count":1,
            "sessions":[{"session_id":"$id","recorded_at":"2026-11-26T08:00:00+01:00","duration_ms":120000,"summary":"S","tags":["a"]}],
            "recap":{"headline":"H","highlights":["x"],"decisions":[],"open_items":[{"text":"Call","owner":null,"due":"2026-12-01","session_id":"$id"}],
            "upcoming":[{"title":"Visit","when":"2026-12-10T08:00:00+01:00","session_id":"bad"}]}}"""))
        assertEquals("H", recap.recap!!.headline)
        assertEquals(UUID.fromString(id), recap.recap!!.openItems.single().sessionId)
        assertNull(recap.recap!!.upcoming.single().sessionId)
        assertEquals(1, recap.sessions.size)
        assertNull(parseRecap(JSONObject("""{"period":"today","sessions":[],"recap":null}""")).recap)

        val automations = parseAutomations(JSONObject("""{"suggestions":[{"kind":"recurring_event","title":"Briefing",
            "rrule":"FREQ=WEEKLY;BYDAY=MO","time":"07:45","duration_minutes":15,"items":[],"reason":"r",
            "next_start":"2026-11-30T07:45:00+01:00","match":1.0,
            "evidence":[{"session_id":"$id","recorded_at":"2026-11-23T07:45:00+01:00","duration_ms":90000,"summary":null,"tags":[]}]}]}"""))
        assertEquals(OffsetDateTime.parse("2026-11-30T07:45:00+01:00"), automations.single().nextStart)
        assertEquals(15, automations.single().durationMinutes)
    }

    @Test
    fun memorySessionMapsSeedActionItems() {
        val session = parseMemorySession(JSONObject("""{"session_id":"$id","recorded_at":"2026-11-24T09:00:00+01:00",
            "duration_ms":120000,"language":"sk","summary":"Inspection.","tags":["kotol"],"is_test_data":true,
            "action_items":[{"task":"Send contract","owner":"Ľubomír","due":"2026-12-05"}],
            "segments":[{"start_ms":0,"end_ms":5000,"text":"Dobrý deň."}]}"""))!!
        assertEquals("Send contract", session.summary!!.actionItems.single().text)
        assertEquals("2026-12-05", session.summary!!.actionItems.single().dueDate)
        assertEquals(listOf(0L to "Dobrý deň."), session.segments)
    }

    @Test
    fun startTimesAndListText() {
        assertTrue(ActionLauncher.parseStart("2026-12-10")!!.second)
        assertTrue(ActionLauncher.parseStart("2026-10-20T00:00:00+02:00")!!.second)
        val (moment, allDay) = ActionLauncher.parseStart("2026-11-28T09:00:00+01:00")!!
        assertTrue(!allDay && moment.toInstant() == OffsetDateTime.parse("2026-11-28T09:00:00+01:00").toInstant())
        assertNull(ActionLauncher.parseStart("в пятницу"))
        val text = ActionLauncher.listText(SuggestedAction("list", "Shopping", listOf("Milk", "Bread"), null, null, null, null, null, ""))
        assertEquals("Shopping\n☐ Milk\n☐ Bread", text)
    }

    @Test
    fun recordedAtIsManifestTimeMinusAudio() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext.createDeviceProtectedStorageContext()
        context.deleteDatabase("pending-audio.db")
        context.getDatabasePath("pending-audio.db").parentFile?.mkdirs()
        val session = UUID.randomUUID()
        val directory = File(context.filesDir, "pending-audio/$session").apply { deleteRecursively(); mkdirs() }
        val manifest = File(directory, "manifest.json")
        manifest.writeText("""{"segments":[{"duration_ms":10000},{"duration_ms":5000}]}""")
        val arrived = OffsetDateTime.parse("2026-11-26T18:15:15+01:00")
        manifest.setLastModified(arrived.toInstant().toEpochMilli())
        val store = PhoneQueueStore(context)
        try {
            assertNotNull(store.recordedAt(session))
            val recorded = OffsetDateTime.parse(store.recordedAt(session)!!)
            assertEquals(arrived.minusSeconds(15).toInstant(), recorded.toInstant())
            assertNull(store.recordedAt(UUID.randomUUID()))
        } finally {
            store.close()
            directory.deleteRecursively()
        }
    }
}
