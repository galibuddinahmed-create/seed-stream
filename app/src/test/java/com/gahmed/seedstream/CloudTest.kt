package com.gahmed.seedstream

import com.gahmed.seedstream.cloud.CloudFiles
import com.gahmed.seedstream.cloud.TorBoxApi
import com.gahmed.seedstream.cloud.TorBoxException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TorBoxApiTest {

    @Test
    fun unwrapsData() {
        val data = TorBoxApi.parseEnvelope(
            200, """{"success":true,"error":null,"detail":"Added.","data":{"torrent_id":42,"hash":"abc"}}"""
        ) as JSONObject
        assertEquals(42, data.getInt("torrent_id"))
        assertEquals(
            "https://cdn.example/file.mkv",
            TorBoxApi.parseEnvelope(200, """{"success":true,"error":null,"detail":"","data":"https://cdn.example/file.mkv"}"""),
        )
        assertNull(TorBoxApi.parseEnvelope(200, """{"success":true,"error":null,"detail":"Nothing cached","data":null}"""))
    }

    @Test
    fun errorsCarryTorBoxsOwnMessage() {
        try {
            TorBoxApi.parseEnvelope(403, """{"success":false,"error":"BAD_TOKEN","detail":"Your API key is invalid.","data":null}""")
            fail("should have thrown")
        } catch (e: TorBoxException) {
            assertEquals("BAD_TOKEN", e.code)
            assertEquals("Your API key is invalid.", e.detail)
            assertTrue(e.isBadKey)
        }
        // Plan limits come back as HTTP 500 with a normal error code
        try {
            TorBoxApi.parseEnvelope(500, """{"success":false,"error":"MONTHLY_LIMIT","detail":"You've used your 10 downloads this month.","data":{}}""")
            fail("should have thrown")
        } catch (e: TorBoxException) {
            assertEquals("MONTHLY_LIMIT", e.code)
            assertEquals(500, e.httpStatus)
            assertFalse(e.isBadKey)
        }
    }

    @Test
    fun nonJsonMeansTorBoxIsDown() {
        for (body in listOf("<html>502 Bad Gateway</html>", "")) {
            try {
                TorBoxApi.parseEnvelope(502, body)
                fail("should have thrown")
            } catch (e: TorBoxException) {
                assertEquals("SERVER_DOWN", e.code)
            }
        }
        try {
            TorBoxApi.parseEnvelope(429, "")
            fail("should have thrown")
        } catch (e: TorBoxException) {
            assertEquals("RATE_LIMITED", e.code)
        }
    }

    @Test
    fun cacheCheckOnlyListsCachedHashes() {
        val list = JSONArray("""[{"name":"Sintel","size":1,"hash":"08ada5a7a6183aae1e09d831df6748d566095a10"}]""")
        assertTrue(TorBoxApi.parseIsCached(list, "08ADA5A7A6183AAE1E09D831DF6748D566095A10"))
        assertFalse(TorBoxApi.parseIsCached(list, "ffff"))
        val obj = JSONObject("""{"abc":{"name":"x","size":1,"hash":"abc"}}""")
        assertTrue(TorBoxApi.parseIsCached(obj, "abc"))
        assertFalse(TorBoxApi.parseIsCached(null, "abc"))
        assertFalse(TorBoxApi.parseIsCached(JSONArray(), "abc"))
    }

    @Test
    fun parsesATorrent() {
        val item = TorBoxApi.parseItem(JSONObject(SHOW_JSON))
        assertEquals(7, item.id)
        assertEquals("Show S01", item.name)
        assertTrue(item.ready)
        assertFalse(item.stalled)
        assertEquals(4, item.files.size)
        assertEquals("Show.S01E10.mkv", item.files[0].shortName)
        assertEquals(1_000L, item.files[0].size)

        val fetching = TorBoxApi.parseItem(
            JSONObject("""{"id":8,"hash":"h","name":"n","size":5,"download_finished":false,"download_present":false,"progress":0.35,"download_speed":80000000,"eta":120,"seeds":0,"download_state":"stalled (no seeds)","files":[]}""")
        )
        assertFalse(fetching.ready)
        assertTrue(fetching.stalled)
        assertEquals(0.35, fetching.progress, 0.0001)
        assertEquals(120L, fetching.etaSeconds)
    }

    @Test
    fun buildsAMultipartForm() {
        val body = String(
            TorBoxApi.multipart(
                "B0UND",
                listOf("allow_zip" to "false", "magnet" to "magnet:?xt=urn:btih:abc"),
                Triple("file", "x.torrent", byteArrayOf(1, 2, 3)),
            ),
            Charsets.UTF_8,
        )
        assertTrue(body.startsWith("--B0UND\r\nContent-Disposition: form-data; name=\"allow_zip\"\r\n\r\nfalse\r\n"))
        assertTrue(body.contains("name=\"magnet\"\r\n\r\nmagnet:?xt=urn:btih:abc\r\n"))
        assertTrue(body.contains("name=\"file\"; filename=\"x.torrent\"\r\nContent-Type: application/x-bittorrent\r\n\r\n"))
        assertTrue(body.endsWith("\r\n--B0UND--\r\n"))
    }

    @Test
    fun linksCarryTheKeyOnlyInTheQuery() {
        val link = TorBoxApi("my key").permalink(7, 3)
        assertEquals("https://api.torbox.app/v1/api/torrents/requestdl?token=my+key&torrent_id=7&file_id=3&redirect=true", link)
    }

    companion object {
        const val SHOW_JSON = """{"id":7,"hash":"ABC","name":"Show S01","size":3000,"download_finished":true,
            "download_present":true,"progress":1,"download_speed":0,"eta":0,"seeds":12,"download_state":"cached",
            "files":[
              {"id":0,"name":"Show S01/Show.S01E10.mkv","short_name":"Show.S01E10.mkv","size":1000},
              {"id":1,"name":"Show S01/Show.S01E02.mkv","short_name":"Show.S01E02.mkv","size":1000},
              {"id":2,"name":"Show S01/Show.S01E02.en.srt","short_name":"Show.S01E02.en.srt","size":10},
              {"id":3,"name":"Show S01/Sample/sample.mkv","short_name":"sample.mkv","size":5}
            ]}"""
    }
}

class PcTest {

    @Test
    fun addressesAreTidied() {
        assertEquals("192.168.1.20:8710", com.gahmed.seedstream.cloud.PcLink.normalise("192.168.1.20"))
        assertEquals("192.168.1.20:8710", com.gahmed.seedstream.cloud.PcLink.normalise(" http://192.168.1.20:8710/ "))
        assertEquals("my-pc.tailnet.ts.net:9000", com.gahmed.seedstream.cloud.PcLink.normalise("my-pc.tailnet.ts.net:9000"))
        assertNull(com.gahmed.seedstream.cloud.PcLink.normalise(""))
        assertNull(com.gahmed.seedstream.cloud.PcLink.normalise("192.168.1.20:99999"))
        assertNull(com.gahmed.seedstream.cloud.PcLink.normalise("user@evil:8710"))
        assertNull(com.gahmed.seedstream.cloud.PcLink.normalise("two words"))
    }

    @Test
    fun aPcPlaysWhileItDownloads() {
        val downloading = TorBoxApi.parseItem(
            JSONObject("""{"id":3,"hash":"h","name":"n","size":10,"download_finished":false,"download_present":false,
            "progress":0.4,"download_state":"downloading","active":true,"streamable":true,"files":[]}""")
        )
        assertFalse(downloading.ready)
        assertTrue(downloading.playable)
        assertTrue(downloading.fetching)
        // TorBox items never say "streamable": they only play when ready, as before.
        val torBox = TorBoxApi.parseItem(JSONObject("""{"id":4,"hash":"h","name":"n","download_finished":false,"download_present":false,"files":[]}"""))
        assertFalse(torBox.playable)
        assertEquals(downloading, TorBoxApi.parseItem(JSONObject(downloading.toJson().toString())))
    }
}

class CloudFilesTest {

    private val item = TorBoxApi.parseItem(JSONObject(TorBoxApiTest.SHOW_JSON))

    @Test
    fun videosInEpisodeOrderWithoutSamples() {
        assertEquals(listOf(1, 0), CloudFiles.videos(item).map { it.id })
    }

    @Test
    fun nextEpisode() {
        val e02 = item.files.first { it.id == 1 }
        val e10 = item.files.first { it.id == 0 }
        assertEquals(0, CloudFiles.next(e02, item)?.id)
        assertNull(CloudFiles.next(e10, item))
    }

    @Test
    fun subtitlesForTheEpisode() {
        val e02 = item.files.first { it.id == 1 }
        assertEquals(listOf(2), CloudFiles.subtitlesFor(e02, item).map { it.id })
    }

    @Test
    fun historyNumbers() {
        assertEquals(1_000_003, CloudFiles.historyIndex(null, 3))
        assertEquals(4, CloudFiles.historyIndex(4, 3)) // already watched from peers: same row
        assertEquals(1, CloudFiles.fileFor(item, 1_000_001, null, null)?.id)
        assertEquals(0, CloudFiles.fileFor(item, 5, "Show.S01E10.mkv", 1_000L)?.id) // a peer-made row, matched by name
        assertNull(CloudFiles.fileFor(item, 5, "Other.mkv", 1_000L))
    }
}
