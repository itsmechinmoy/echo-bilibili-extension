package dev.brahmkshatriya.echo.extension

import dev.brahmkshatriya.echo.extension.bilibili.Md5
import dev.brahmkshatriya.echo.models.StandardFeedItem
import dev.brahmkshatriya.echo.testing.jsonResponse
import dev.brahmkshatriya.echo.testing.test
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest

class BilibiliExtensionTest {

    @Test
    fun computesStandardMd5Vectors() {
        assertEquals("d41d8cd98f00b204e9800998ecf8427e", Md5.hex("".encodeToByteArray()))
        assertEquals("900150983cd24fb0d6963f7d28e17f72", Md5.hex("abc".encodeToByteArray()))
        assertEquals("f96b697d7cb7938d525a2f31aaf161d0", Md5.hex("message digest".encodeToByteArray()))
    }

    @Test
    fun searchParsesVideoResults() = runTest {
        bilibili.test(
            start = true,
            configure = {
                id = "bilibili"
                packageId = "dev.brahmkshatriya.echo.extension.bilibili"
                name = "Bilibili"
                version = "1.0.0"
                permissions {
                    http("*")
                    credentials()
                }
                http { request ->
                    val reqUrl = request.url.toString()
                    when {
                        "finger/spi" in reqUrl -> jsonResponse("""{"code":0,"data":{"b_3":"b3","b_4":"b4"}}""")
                        "web-interface/nav" in reqUrl -> jsonResponse(
                            """{"code":0,"data":{"wbi_img":{"img_url":"https://i0.hdslb.com/bfs/wbi/7cd084941338484aae1ad9425b84077c.png","sub_url":"https://i0.hdslb.com/bfs/wbi/4932caff0ff746eab6f01bf08b70ac45.png"}}}"""
                        )
                        else -> jsonResponse(
                            """{"code":0,"data":{"result":[{"type":"video","bvid":"BV1test","title":"<em>Test</em> Song","author":"Artist","mid":1,"duration":"3:20"}]}}"""
                        )
                    }
                }
            },
        ) {
            val items = extension.searchResults("Test").items
                .filterIsInstance<StandardFeedItem.Media>()
                .map { it.item.title }

            assertEquals(listOf("Test Song"), items)
        }
    }
}
