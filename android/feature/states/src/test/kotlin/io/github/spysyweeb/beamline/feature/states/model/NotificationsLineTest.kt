package io.github.spysyweeb.beamline.feature.states.model

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** docs/architecture-downloads.md 1.1 step 5: the "Notifications are off" line comes after a refusal only. */
class NotificationsLineTest {

    private fun shown(enabled: Boolean, askable: Boolean, asked: Boolean, open: Boolean) =
        StatesPresenter.notificationsOffShown(enabled, askable, asked, open)

    @Test
    fun `not before the question is asked, nor while it is on screen`() {
        // the first Download on Android 13+: the progress view comes before the system's question
        assertFalse(shown(enabled = false, askable = true, asked = false, open = false), "before the question")
        assertFalse(shown(enabled = false, askable = true, asked = true, open = true), "the question on screen")
    }

    @Test
    fun `after a refusal, and when notifications are off in the system settings`() {
        assertTrue(shown(enabled = false, askable = true, asked = true, open = false), "refused")
        assertTrue(shown(enabled = false, askable = false, asked = false, open = false), "granted but switched off, or Android 12 and older")
    }

    /**
     * F93 part 4 (docs/architecture-downloads.md 1.1 step 5): a question refused at Start (Android then says to show a rationale) is not asked again by a
     * download; the line shows at once instead (the download marks the question as asked, with none on screen).
     */
    @Test
    fun aQuestionRefusedAtStartIsNotAskedAgainByADownload() {
        assertFalse(StatesPresenter.asksNotifications(askable = true, askedHere = false, refusedOnce = true), "refused at Start")
        assertTrue(StatesPresenter.asksNotifications(askable = true, askedHere = false, refusedOnce = false), "never asked")
        assertFalse(StatesPresenter.asksNotifications(askable = true, askedHere = true, refusedOnce = false), "asked by a download already")
        assertFalse(StatesPresenter.asksNotifications(askable = false, askedHere = false, refusedOnce = false), "granted, or Android 12 and older")
        assertTrue(shown(enabled = false, askable = true, asked = true, open = false), "the line at once")
    }

    @Test
    fun `never while notifications can be shown`() {
        assertFalse(shown(enabled = true, askable = false, asked = true, open = false))
        assertFalse(shown(enabled = true, askable = false, asked = false, open = false))
    }
}
