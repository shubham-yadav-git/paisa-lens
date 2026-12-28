package com.shubhamy.paisalens.ui

import com.google.android.play.core.install.model.UpdateAvailability
import org.junit.Assert.assertEquals
import org.junit.Test

class UpdatesTest {
    @Test fun playAnswersBecomeStates() {
        assertEquals(Updates.State.Available(102), Updates.stateOf(UpdateAvailability.UPDATE_AVAILABLE, 102))
        assertEquals(Updates.State.Available(102), Updates.stateOf(UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS, 102))
        assertEquals(Updates.State.UpToDate, Updates.stateOf(UpdateAvailability.UPDATE_NOT_AVAILABLE, 0))
        assertEquals(Updates.State.Unknown, Updates.stateOf(UpdateAvailability.UNKNOWN, 0))
        assertEquals(Updates.State.Unknown, Updates.stateOf(null, 0))
    }
}
