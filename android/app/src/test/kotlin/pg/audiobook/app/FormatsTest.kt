package pg.audiobook.app

import kotlin.test.Test
import kotlin.test.assertEquals
import pg.audiobook.app.ui.percentText
import pg.audiobook.domain.TrackPosition

class FormatsTest {
    @Test
    fun `there is no percent while a length is missing`() {
        val place = TrackPosition(1, 30_000)
        assertEquals("50%", percentText(listOf(60_000, 120_000), place))
        assertEquals(null, percentText(listOf(60_000, null), place))
        assertEquals(null, percentText(listOf(null, 120_000), place))
    }
}
