package iondrive.nop.ui

import kotlin.test.Test
import kotlin.test.assertEquals

class X11WindowMoveTest {
    @Test
    fun clientMessageUsesTheLp64XClientMessageEventLayout() {
        val event = X11WindowMove.clientMessage(0x1234L, 0x56L, longArrayOf(10, 20, 8, 1, 1))
        assertEquals(33, event.getInt(0), "type is ClientMessage")
        assertEquals(1, event.getInt(16), "send_event")
        assertEquals(0x1234L, event.getLong(32), "window")
        assertEquals(0x56L, event.getLong(40), "message_type")
        assertEquals(32, event.getInt(48), "format")
        assertEquals(listOf(10L, 20L, 8L, 1L, 1L), (0 until 5).map { event.getLong(56L + 8L * it) })
    }
}
