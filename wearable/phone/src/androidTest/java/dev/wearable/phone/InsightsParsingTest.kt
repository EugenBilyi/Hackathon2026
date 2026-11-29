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

    @Test
    fun ordersParseAndCartLinksFollowEdits() {
        val summary = Summary.parse("""{"summary":"s","action_items":[],"topics":[],"orders":[
          {"store_id":"zoologist","store_name":"Zoologist Perfumes","platform":"shopify","base_url":"https://www.zoologistperfumes.com",
           "currency":"USD","catalog_date":"2026-11-29","intent":"order","cart_url":"x","total":81,"items":[
            {"ref":"43871571443771","title":"Toucan Travel Spray","type":"Travel Spray","price":54,"quantity":1,"spoken":"Toucan",
             "intent":"order","selected":true,"start_ms":14000,"alternatives":[{"ref":"43871565348923","title":"Toucan Sample","price":9}]},
            {"ref":"43201802698811","title":"Elephant Sanctuary Edition Sample","type":"Sample","price":9,"quantity":1,"spoken":"Elephant",
             "intent":"interest","selected":false,"start_ms":null,"alternatives":[]}]},
          {"store_id":"evil","store_name":"Evil","platform":"shopify","base_url":"http://evil.example","items":[{"ref":"1234567","title":"x","quantity":1}]},
          {"store_id":null,"unmatched":["Grundfos pump","H4 bulbs"],"search":[{"name":"Grundfos pump","store_name":"Amazon.de",
           "url":"https://www.amazon.de/s?k=Grundfos+pump"},{"name":"H4 bulbs","store_name":"Evil","url":"http://evil.example"}]}]}""")!!
        val order = summary.orders.single()
        assertEquals(listOf(true, false), order.items.map { it.selected })
        assertEquals(listOf("Grundfos pump", "H4 bulbs"), summary.unmatchedProducts.map { it.name })
        assertEquals("https://www.amazon.de/s?k=Grundfos+pump", summary.unmatchedProducts[0].url)
        assertNull(summary.unmatchedProducts[1].url)
        assertEquals("https://www.zoologistperfumes.com/cart/43871565348923:3",
            CartLinks.build(order, listOf("43871565348923" to 3)))
        val amazon = order.copy(platform = "amazon", baseUrl = "https://www.amazon.de")
        assertEquals("https://www.amazon.de/gp/aws/cart/add.html?ASIN.1=B071X6PC89&Quantity.1=2&ASIN.2=B07Y21GMKQ&Quantity.2=20",
            CartLinks.build(amazon, listOf("B071X6PC89" to 2, "B07Y21GMKQ" to 50)))
        assertNull(CartLinks.build(amazon, listOf("43871565348923" to 1)))
        assertNull(CartLinks.build(order, emptyList()))
    }
}
