package iondrive.nop.agent

import kotlinx.serialization.json.Json
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class CodexResetsTest {
    @Test
    fun `distinguishes count-only availability from an empty detail list`() {
        fun resets(summary: String) = CodexResets.resets(Json.parseToJsonElement(
            """{"rateLimitResetCredits":$summary}""",
        ).obj()!!)
        val countOnly = resets("""{"availableCount":2,"credits":null}""")!!.offers.single()
        assertEquals("", countOnly.id)
        assertEquals(2, countOnly.left)
        assertEquals(LimitResets(none = "No resets available"), resets("""{"availableCount":2,"credits":[]}"""))
        assertNull(resets("null"))
    }

    @Test
    fun `shows the first usable credit to expire and omits expired and spent credits`() {
        val result = Json.parseToJsonElement("""{
            "rateLimitResetCredits":{"availableCount":2,"credits":[
                {"id":"later","status":"available","title":"Full reset (Weekly + 5 hr)"},
                {"id":"first","status":"available","title":"Full reset (Weekly + 5 hr)","expiresAt":1900000600,"description":"Refills active windows"},
                {"id":"expired","status":"available","title":"Full reset","expiresAt":1900000000},
                {"id":"spent","status":"redeemed","title":"Full reset"},
                {"id":"pending","status":"redeeming","title":"Full reset"}
            ]}
        }""").obj()!!
        val resets = CodexResets.resets(result, Instant.ofEpochSecond(1900000000))!!
        val offer = resets.offers.single()
        assertEquals("first", offer.id)
        assertEquals("2 full resets (Weekly + 5 hr)", offer.count())
        assertEquals(Instant.ofEpochSecond(1900000600), offer.until)
        assertEquals("Refills active windows", offer.effect)
        assertEquals(listOf("Full reset · being used now"), resets.blocked)
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun `reads and uses a credit under the selected Codex home`(@TempDir temp: Path) {
        val binary = temp.resolve("codex-stub")
        Files.writeString(binary, """#!/bin/sh
            set -eu
            [ "${'$'}1" = app-server ]
            printf '%s\n' "${'$'}CODEX_HOME" > "${'$'}HOME/codex-home"
            IFS= read -r init
            printf '%s\n' '{"id":1,"result":{}}'
            IFS= read -r ready
            IFS= read -r request
            printf '%s\n' "${'$'}init" "${'$'}ready" "${'$'}request" >> "${'$'}HOME/requests"
            case "${'$'}request" in
                *rateLimits/read*)
                    printf '{"id":2,"result":{"rateLimitResetCredits":{"availableCount":1,"credits":[{"id":"credit-%s","status":"available"}]}}}\n' "${'$'}{HOME##*/}" ;;
                *rateLimitResetCredit/consume*) printf '%s\n' '{"id":2,"result":{"outcome":"reset"}}' ;;
            esac
            if IFS= read -r unexpected; then printf '%s\n' "${'$'}unexpected" >> "${'$'}HOME/requests"; fi
        """.trimIndent())
        check(binary.toFile().setExecutable(true))

        val keys = listOf("alpha", "bravo").map { name ->
            val home = Files.createDirectory(temp.resolve(name))
            val account = Account(name, Provider.OpenAI, home.toString())
            val offer = CodexResets.read(account, binary)!!.offers.single()
            assertEquals("credit-$name", offer.id)
            assertEquals(ResetOutcome(true, "Usage reset · no usage resets left"), CodexResets.consume(account, offer, binary))
            assertEquals(home.resolve(".codex").toString(), Files.readString(home.resolve("codex-home")).trim())
            val requests = Files.readAllLines(home.resolve("requests")).map { Json.parseToJsonElement(it).obj()!! }
            assertEquals(listOf("initialize", "initialized", CodexResets.READ,
                "initialize", "initialized", CodexResets.CONSUME), requests.map { it["method"].str() })
            val params = requests.last()["params"].obj()!!
            assertEquals(offer.id, params["creditId"].str())
            UUID.fromString(params["idempotencyKey"].str())
        }
        assertEquals(2, keys.distinct().size)
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun `a rate-limited Codex account keeps its last credits and bars, and a used credit is not offered again`(
        @TempDir temp: Path,
    ) {
        // Lists one credit on its first read and refuses every read after; spends whatever it is asked to.
        val binary = temp.resolve("codex-stub")
        Files.writeString(binary, """#!/bin/sh
            set -eu
            IFS= read -r init
            printf '%s\n' '{"id":1,"result":{}}'
            IFS= read -r ready
            IFS= read -r request
            case "${'$'}request" in
                *rateLimits/read*)
                    if [ -e "${'$'}HOME/listed" ]; then
                        printf '%s\n' '{"id":2,"error":{"code":-32000,"message":"usage limited"}}'
                    else
                        : > "${'$'}HOME/listed"
                        printf '%s\n' '{"id":2,"result":{"rateLimitResetCredits":{"availableCount":1,"credits":[{"id":"credit-1","status":"available"}]}}}'
                    fi ;;
                *rateLimitResetCredit/consume*)
                    printf '%s\n' "${'$'}request" >> "${'$'}HOME/consumed"
                    printf '%s\n' '{"id":2,"result":{"outcome":"reset"}}' ;;
            esac
            if IFS= read -r unexpected; then :; fi
        """.trimIndent())
        check(binary.toFile().setExecutable(true))

        val reads = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/wham/usage") { exchange ->
            exchange.use {
                if (reads.incrementAndGet() == 1) {
                    val body = """{"rate_limit":{
                        "primary_window":{"used_percent":20.0,"limit_window_seconds":18000,"reset_at":${Instant.now().epochSecond + 3_600}},
                        "secondary_window":{"used_percent":100.0,"limit_window_seconds":604800,"reset_at":${Instant.now().epochSecond + 3 * 86_400}}
                    }}""".toByteArray()
                    it.sendResponseHeaders(200, body.size.toLong())
                    it.responseBody.write(body)
                } else {
                    it.responseHeaders.set("Retry-After", "120")
                    it.sendResponseHeaders(429, -1)
                }
            }
        }
        val home = Files.createDirectory(temp.resolve("sample"))
        val account = Account("sample", Provider.OpenAI, home.toString())
        Files.createDirectories(account.credentialFile.parent)
        Files.writeString(account.credentialFile, """{"tokens":{"access_token":"sample-token"}}""")
        server.start()
        try {
            Usage.codexUsageUrl = "http://127.0.0.1:${server.address.port}/wham/usage"
            Usage.codexBinary = { binary }
            val fresh = Usage.read(account)
            assertEquals(true, fresh.looksSpent())
            val offer = Usage.refreshCodexResets(account)!!.offers.single()
            assertEquals("credit-1", offer.id)

            // Opening the accounts dialog again: usage is rate-limited and the CLI will not list credits.
            Usage.invalidate(account)
            val kept = Usage.refreshCodexResets(account)!!
            assertEquals(listOf(offer), kept.offers)
            assertTrue(kept.stale)
            val limited = Usage.read(account)
            assertEquals("usage API rate-limited", limited.note)
            assertEquals(fresh.session, limited.session)
            assertEquals(fresh.weekly, limited.weekly)
            assertEquals(listOf(offer), limited.resets!!.offers)

            assertEquals(ResetOutcome(true, "Usage reset · no usage resets left"), Usage.claimCodexReset(account, offer))
            assertNull(Usage.refreshCodexResets(account)!!.offers.singleOrNull())
            // The bars drop the spent week the reset cleared rather than showing it until the next answer.
            val afterClaim = Usage.read(account)
            assertNull(afterClaim.session)
            assertNull(afterClaim.weekly)
            assertNull(afterClaim.looksSpent())
            assertEquals("waiting for updated usage", afterClaim.note)
            assertEquals("Waiting for updated resets", afterClaim.resets!!.none)

            assertFalse(Usage.claimCodexReset(account, offer).ok)
            assertEquals(1, Files.readAllLines(home.resolve("consumed")).size)
            assertEquals(2, reads.get())
        } finally {
            Usage.clearAuthCache()
            server.stop(0)
        }
    }
}
