package app.hermesandroid.voice

import java.io.File
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.RequestBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SpoolBodyTest {
    @get:Rule val folder = TemporaryFolder()
    @Test fun streamsExactDashboardJsonForMoreThanTwoMinutesOfPcm() {
        val file = folder.newFile()
        val frame = ByteArray(32_000) { (it % 127).toByte() }
        file.outputStream().use { out -> repeat(125) { out.write(frame) } }
        val body = SpoolBody(file)
        val sink = Buffer(); body.writeTo(sink)
        assertEquals(sink.size, body.contentLength())
        val obj = Json.parseToJsonElement(sink.readUtf8()).jsonObject
        assertEquals("audio/wav", obj.getValue("mime_type").jsonPrimitive.content)
        val data = obj.getValue("data_url").jsonPrimitive.content
        assertTrue(data.startsWith("data:audio/wav;base64,"))
        assertArrayEquals(wav(file.readBytes()), Base64.getDecoder().decode(data.substringAfter(',')))
    }
}
