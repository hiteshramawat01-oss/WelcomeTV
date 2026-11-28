package com.guestexperience.shared.cloud

import com.guestexperience.shared.model.PropertyContent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class CloudClientTest {
    private val config = CloudConfig.of("https://demo.supabase.co/", "sb_publishable_test")

    /** Answers by URL suffix; records every request. */
    private class FakeTransport(val routes: MutableMap<String, ArrayDeque<HttpReply>> = mutableMapOf()) : CloudTransport {
        val calls = mutableListOf<Triple<String, Map<String, String>, String>>()
        var offline = false
        fun on(suffix: String, vararg replies: HttpReply) { routes[suffix] = ArrayDeque(replies.toList()) }
        override fun post(url: String, headers: Map<String, String>, body: String): HttpReply {
            if (offline) throw IOException("no network")
            calls += Triple(url, headers, body)
            val key = routes.keys.firstOrNull { url.endsWith(it) } ?: error("No route for $url")
            val queue = routes.getValue(key)
            return if (queue.size > 1) queue.removeFirst() else queue.first()
        }
    }

    private class MemorySessions(var session: AuthSession? = null) : SessionStore {
        override suspend fun load() = session
        override suspend fun save(session: AuthSession?) { this.session = session }
    }

    @Test fun `config trims trailing slash and requires https`() {
        assertEquals("https://demo.supabase.co", config.url)
        assertFalse(CloudConfig.of("http://x", "k").isConfigured)
        assertFalse(CloudConfig.of("https://x", " ").isConfigured)
    }

    @Test fun `not configured fails without network`() = runTest {
        val t = FakeTransport()
        val r = TvCloudClient(SupabaseApi(CloudConfig.of("", ""), t)).register("s".repeat(43), "1")
        assertEquals(CloudResult.Failed(CloudError.NOT_CONFIGURED), r)
        assertTrue(t.calls.isEmpty())
    }

    @Test fun `register parses reply and publishable key is not sent as bearer`() = runTest {
        val t = FakeTransport().apply { on("/rpc/tv_register", HttpReply(200, """{"tvId":"abc","claimCode":"042133","claimExpiresAt":"2026-11-29T10:00:00+00:00"}""")) }
        val r = TvCloudClient(SupabaseApi(config, t)).register("s".repeat(43), "1.3.0")
        assertEquals("042133", (r as CloudResult.Ok).value.claimCode)
        val headers = t.calls.single().second
        assertEquals("sb_publishable_test", headers["apikey"])
        assertNull(headers["Authorization"])
        assertTrue(t.calls.single().third.contains("\"p_secret\""))
    }

    @Test fun `legacy anon key is also sent as bearer`() = runTest {
        val t = FakeTransport().apply { on("/rpc/ping", HttpReply(200, "{\"ok\":true}")) }
        SupabaseApi(CloudConfig.of("https://d.supabase.co", "eyJhbGciOi.legacy"), t).rpc("ping", kotlinx.serialization.json.JsonObject(emptyMap()))
        assertEquals("Bearer eyJhbGciOi.legacy", t.calls.single().second["Authorization"])
    }

    @Test fun `sync decodes claimed content and ignores unknown fields`() = runTest {
        val body = """{"status":"claimed","name":"Living room","version":3,"needsSeed":false,"extra":1,
            "content":{"guestName":"Asha","propertyName":"Lake View","futureField":true}}"""
        val t = FakeTransport().apply { on("/rpc/tv_sync", HttpReply(200, body)) }
        val reply = (TvCloudClient(SupabaseApi(config, t)).sync("abc", "s".repeat(43), 2, "1") as CloudResult.Ok).value
        assertTrue(reply.isClaimed)
        assertEquals(3, reply.version)
        assertEquals("Asha", reply.decodedContent()?.guestName)
    }

    @Test fun `offline becomes OFFLINE`() = runTest {
        val t = FakeTransport().apply { offline = true }
        val r = TvCloudClient(SupabaseApi(config, t)).sync("abc", "s", 0, null)
        assertEquals(CloudError.OFFLINE, (r as CloudResult.Failed).error)
    }

    @Test fun `function errors map to CloudError`() = runTest {
        val sessions = MemorySessions(AuthSession("at", "rt", Long.MAX_VALUE, "u1"))
        val t = FakeTransport().apply { on("/rpc/host_claim_tv", HttpReply(200, """{"error":"wrong_code"}""")) }
        val r = HostCloudClient(SupabaseApi(config, t), sessions).claimTv("123456", "Flat")
        assertEquals(CloudError.WRONG_CODE, (r as CloudResult.Failed).error)
        assertEquals("Bearer at", t.calls.single().second["Authorization"])
    }

    @Test fun `verify stores session`() = runTest {
        val sessions = MemorySessions()
        val t = FakeTransport().apply {
            on("/auth/v1/verify", HttpReply(200, """{"access_token":"at","refresh_token":"rt","expires_in":3600,"expires_at":2000000000,"user":{"id":"u1","email":"h@x.com"}}"""))
        }
        val r = HostCloudClient(SupabaseApi(config, t), sessions).verifyCode(" h@x.com ", " 123456 ")
        assertTrue(r is CloudResult.Ok)
        assertEquals(AuthSession("at", "rt", 2_000_000_000_000L, "u1", "h@x.com"), sessions.session)
        assertTrue(t.calls.single().third.contains("\"token\":\"123456\""))
    }

    @Test fun `wrong email code`() = runTest {
        val t = FakeTransport().apply { on("/auth/v1/verify", HttpReply(403, """{"code":"otp_expired"}""")) }
        val r = HostCloudClient(SupabaseApi(config, t), MemorySessions()).verifyCode("h@x.com", "000000")
        assertEquals(CloudError.WRONG_CODE, (r as CloudResult.Failed).error)
    }

    @Test fun `expired token is refreshed before the call`() = runTest {
        val sessions = MemorySessions(AuthSession("old", "rt1", expiresAt = 0, userId = "u1", email = "h@x.com"))
        val t = FakeTransport().apply {
            on("/auth/v1/token?grant_type=refresh_token", HttpReply(200, """{"access_token":"new","refresh_token":"rt2","expires_in":3600,"user":{"id":"u1"}}"""))
            on("/rpc/host_list_tvs", HttpReply(200, """[{"id":"t1","name":"Flat","version":2}]"""))
        }
        val r = HostCloudClient(SupabaseApi(config, t), sessions, clock = { 1_000L }).listTvs()
        assertEquals("Flat", (r as CloudResult.Ok).value.single().name)
        assertEquals("new", sessions.session?.accessToken)
        assertEquals("h@x.com", sessions.session?.email)
        assertEquals("Bearer new", t.calls.last().second["Authorization"])
    }

    @Test fun `401 triggers one refresh and retry`() = runTest {
        val sessions = MemorySessions(AuthSession("revoked", "rt1", Long.MAX_VALUE, "u1"))
        val t = FakeTransport().apply {
            on("/rpc/host_list_tvs", HttpReply(401, """{"code":"PGRST301"}"""), HttpReply(200, "[]"))
            on("/auth/v1/token?grant_type=refresh_token", HttpReply(200, """{"access_token":"new","refresh_token":"rt2","expires_in":3600,"user":{"id":"u1"}}"""))
        }
        val r = HostCloudClient(SupabaseApi(config, t), sessions).listTvs()
        assertEquals(emptyList<CloudTv>(), (r as CloudResult.Ok).value)
    }

    @Test fun `rejected refresh signs out`() = runTest {
        val sessions = MemorySessions(AuthSession("old", "bad", 0, "u1"))
        val t = FakeTransport().apply { on("/auth/v1/token?grant_type=refresh_token", HttpReply(400, """{"error":"invalid_grant"}""")) }
        val r = HostCloudClient(SupabaseApi(config, t), sessions).listTvs()
        assertEquals(CloudError.SIGNED_OUT, (r as CloudResult.Failed).error)
        assertNull(sessions.session)
    }

    @Test fun `save sends content and base version`() = runTest {
        val sessions = MemorySessions(AuthSession("at", "rt", Long.MAX_VALUE, "u1"))
        val t = FakeTransport().apply { on("/rpc/host_save_content", HttpReply(200, """{"id":"t1","version":5}""")) }
        val r = HostCloudClient(SupabaseApi(config, t), sessions).saveContent("t1", PropertyContent(guestName = "Ravi"), 4)
        assertEquals(5, (r as CloudResult.Ok).value.version)
        val body = t.calls.single().third
        assertTrue(body.contains("\"p_base_version\":4"))
        assertTrue(body.contains("\"guestName\":\"Ravi\""))
    }

    @Test fun `new secret is long enough for the database`() {
        val s = TvCloudClient.newSecret()
        assertEquals(43, s.length)
        assertFalse(s == TvCloudClient.newSecret())
    }

    @Test fun `tv push returns new version and maps conflict`() = runTest {
        val t = FakeTransport().apply {
            on("/rpc/tv_push_content", HttpReply(200, """{"version":4}"""), HttpReply(200, """{"error":"conflict","version":5}"""))
        }
        val client = TvCloudClient(SupabaseApi(config, t))
        assertEquals(CloudResult.Ok(4L), client.push("t1", "s".repeat(43), PropertyContent(), 3))
        assertEquals(CloudError.CONFLICT, (client.push("t1", "s".repeat(43), PropertyContent(), 3) as CloudResult.Failed).error)
    }
}
