package io.github.spysyweeb.beamline.app.online

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * 0.1.43, audit F73 and F77: the form changes only what it was asked to (an untouched website keeps its form, a
 * value OSM has with a space at its end is no change), and no value goes longer than OSM takes (255 characters:
 * the field says so; a changeset comment is cut at a space). Made-up places only.
 */
class FormFieldsTest {
    private fun changes(base: Map<String, String>, f: FormFields) =
        PlaceEdits.changes(base, EditFields(f.name, f.hoursText(), f.phoneText(), f.websiteText(), null, null), closed = false)

    private fun formOf(base: Map<String, String>): FormFields {
        val s = EditFields.of(base)
        return FormFields(FormValues(s.name, s.hours, s.phone, s.website))
    }

    /** F73: editing only the hours of a place whose website has no scheme changes the hours alone. */
    @Test
    fun anUntouchedWebsiteIsSentAsItWas() {
        val base = mapOf("name" to "Test Cafe", "amenity" to "cafe", "opening_hours" to "Mo-Fr 08:00-18:00", "website" to "example.com")
        val f = formOf(base)
        f.hours = HoursDraft.of("Mo-Fr 08:00-17:00")!!
        assertEquals(mapOf<String, String?>("opening_hours" to "Mo-Fr 08:00-17:00"), changes(base, f))
        // a website the user typed still gets its scheme
        f.website = "example.org"
        assertEquals("https://example.org", changes(base, f)["website"])
        // undone: as it was again
        f.undoWebsite()
        assertFalse("website" in changes(base, f))
        // a new place's website gets its scheme
        val fresh = FormFields()
        fresh.startFresh(true)
        fresh.website = "example.com"
        assertEquals("https://example.com", fresh.websiteText())
    }

    /** F73: a value OSM has with a space at its end, left as it is in the form, is no change (the name too). */
    @Test
    fun aBaseValueWithASpaceAtItsEndIsNoChange() {
        val base = mapOf("name" to "Test Cafe ", "amenity" to "cafe", "phone" to "+1-814-555-0100 ", "website" to "https://example.com ")
        val f = formOf(base)
        assertEquals(emptyMap<String, String?>(), changes(base, f))
        f.name = "Test Cafe Two"
        assertEquals(mapOf<String, String?>("name" to "Test Cafe Two"), changes(base, f))
    }

    /** F77: a value longer than OSM takes is the field's problem, and Next does not go on. */
    @Test
    fun aValueLongerThan255CharactersIsAProblem(@TempDir dir: File) = runBlocking {
        assertEquals("At most 255 characters.", Checks.TOO_LONG)
        val f = FormFields()
        f.name = "N".repeat(300)
        assertEquals(Checks.TOO_LONG, f.nameProblem)
        f.name = "N".repeat(255)
        assertNull(f.nameProblem)
        // the scheme the app adds counts too
        f.website = "example.com/" + "a".repeat(240)
        assertEquals(Checks.TOO_LONG, f.websiteProblem)
        f.website = "example.com"
        assertNull(f.websiteProblem)
        // twenty numbers, each written in OSM's form
        f.phone = (1..20).joinToString(";") { "814-555-01" + it.toString().padStart(2, '0') }
        assertEquals(Checks.TOO_LONG, f.phoneProblem)
        // a character outside the basic plane counts once, as OSM counts it
        f.name = "🍕".repeat(255)
        assertNull(f.nameProblem)
        // the add form: Next stays on the form with the problem
        val local = OsmServer("http://127.0.0.1:9", "https://web.test", local = true)
        val http = OsmHttp(local, "0.1.43", { false })
        val store = OutboxStore(File(dir, "o.json"))
        val s = AddSession(42.1, -80.1, null, http, store, OutboxSender(store, http, local, { false }, Dispatchers.IO), this, Dispatchers.IO,
            packNear = { emptyList() })
        s.f.type = PlaceTypes.byCode("pizza")
        s.f.name = "Joe's " + "Pizza ".repeat(50)
        s.next { }
        assertEquals(AddPhase.FORM, s.phase)
        assertEquals(Checks.TOO_LONG, s.problem)
    }

    /** F77: a changeset comment is cut to 255 characters at its last space, ending "…". */
    @Test
    fun aLongCommentIsCutAtASpace() {
        val c = OnlineTexts.replaceComment("Old Name ".repeat(40).trim(), mapOf("amenity" to "cafe", "name" to "New Cafe"))
        assertTrue(c.length <= 255, "${c.length}")
        assertTrue(c.endsWith("…"), c)
        assertTrue(c.startsWith("Replaced Old Name Old Name"), c)
        assertFalse(c.dropLast(1).endsWith(" "), "cut at a space, the space dropped")
        assertTrue(c.dropLast(1).endsWith("Name"), "whole words only")
        val added = OnlineTexts.addComment(PlaceTypes.byCode("pizza")!!, "Joe's " + "Pizza ".repeat(60))
        assertTrue(added.length <= 255 && added.endsWith("…"), added)
        // a short one stays as it was
        assertEquals("Added pizza Joe's Pizza", OnlineTexts.addComment(PlaceTypes.byCode("pizza")!!, "Joe's Pizza"))
        // whatever comment an edit kept (one made by an older version), the changeset's is at most 255
        val tags = PlaceEdits.changesetTags("x".repeat(300), "0.1.43")
        assertEquals(255, tags["comment"]!!.length)
        assertTrue(tags["comment"]!!.endsWith("…"))
        val item = OutboxItem("e", 42.1, -80.1, "t", "Test Cafe", 1L,
            edit = EditData("n42", 3, emptyMap(), mapOf("name" to "x"), "Updated " + "name and more ".repeat(30)))
        val sent = EditPlans.sendComment(item, OsmElement(OsmRef(OsmType.NODE, 42), 3, mapOf("name" to "Test Cafe"), 42.1, -80.1, emptyList()))
        assertTrue(sent.length <= 255 && sent.endsWith("…"), sent)
    }
}
