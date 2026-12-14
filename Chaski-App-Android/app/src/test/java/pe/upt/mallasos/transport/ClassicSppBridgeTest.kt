package pe.upt.mallasos.transport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClassicSppBridgeTest {
    @Test
    fun reportsNodeTransmissionAndErrorSeparatelyFromAcknowledgment() {
        assertEquals("Nodo A transmitió ABC123 por LoRa", statusForNodeLine("TX,ABC123"))
        assertEquals("Error en Nodo A: LORA_TX", statusForNodeLine("ERR,LORA_TX"))
        assertEquals("Central: ayuda en camino (0F3E9A110001)", statusForNodeLine("ACK,0F3E9A110001"))
        assertNull(statusForNodeLine("otra línea"))
    }

    @Test
    fun formatsPingSummaryFromNodeA() {
        assertEquals(
            "Enlace LoRa: 9/10 respuestas · RSSI ida -62 dBm / vuelta -64 dBm",
            statusForNodeLine("PINGS,9,10,-62,-64"),
        )
        assertEquals("Enlace LoRa: 0/10 respuestas · sin alcance", statusForNodeLine("PINGS,0,10,0,0"))
        assertNull(statusForNodeLine("PINGS,x,10,0,0"))
    }

    @Test
    fun rejectsFramesLargerThanNodeRadioLimit() {
        assertTrue(fitsLoraPacket(ByteArray(255)))
        assertFalse(fitsLoraPacket(ByteArray(256)))
    }

    @Test
    fun acceptsOnlyValidCentralUpdates() {
        assertEquals(CentralUpdate("ACK", "0F3E9A110001", 1), parseCentralUpdate("ACK,0f3e9a110001"))
        assertEquals(CentralUpdate("DONE", "0F3E9A110001", 2), parseCentralUpdate("DONE,0F3E9A110001"))
        assertNull(parseCentralUpdate("ACK,ABC123"))
        assertNull(parseCentralUpdate("DONE,0F3E9A110001,extra"))
    }
}
