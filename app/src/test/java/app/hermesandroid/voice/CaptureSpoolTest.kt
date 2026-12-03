package app.hermesandroid.voice

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CaptureSpoolTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun cutsAtQuietSamplesAndReservesSpaceWithoutScanningEachFrame() {
        var probes = 0
        val a = CaptureSpool(folder.root) { probes++; Long.MAX_VALUE }
        val b = CaptureSpool(folder.root)
        val loud = ByteArray(1280) { 127 }; val quiet = ByteArray(1280)
        val neighbor = folder.root.resolve("manual-voice/unrelated.pcm").apply { writeText("keep") }
        try {
            b.append(loud, loud.size); b.sealPart()
            val target = MAX_PART_PCM - 24_000
            while (a.bytes < target) a.append(loud, minOf(loud.size, target - a.bytes.toInt()))
            repeat(3) { a.append(quiet, quiet.size) }; a.append(loud, loud.size); a.sealPart()
            assertEquals(2L, a.count)
            assertEquals(44L + target + 1920L, a.part(0).length())
            assertEquals(44L + 3200L, a.part(1).length()); assertTrue(probes in 1..25)
        } finally { a.discard() }
        try { assertArrayEquals(wav(loud), b.part(0).readBytes()); assertEquals("keep", neighbor.readText()) }
        finally { b.discard() }
    }
}
