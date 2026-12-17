package io.github.davidrotner.masach.remote.commands

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkPolicyTest {
    private fun objectValue(text: String): Map<String, CommandJsonValue> =
        (CommandJson.parse(text) as CommandJsonValue.Obj).values

    private fun linkUrlCases(): Pair<List<String>, List<String>> {
        val root = objectValue(contractPolicyCases())
        val linkUrls = (root["linkUrls"] as CommandJsonValue.Obj).values
        val valid = (linkUrls["valid"] as CommandJsonValue.Arr).values.map { (it as CommandJsonValue.Str).value }
        val invalid = (linkUrls["invalid"] as CommandJsonValue.Arr).values.map { (it as CommandJsonValue.Str).value }
        return valid to invalid
    }

    @Test
    fun allContractPolicyValidLinksPassAndStayRedacted() {
        val (valid, _) = linkUrlCases()
        assertEquals(6, valid.size)
        for (raw in valid) {
            val result = LinkPolicy.validate(raw)
            assertTrue("expected valid ${raw.take(40)}", result is LinkValidation.Valid)
            val url = (result as LinkValidation.Valid).url
            assertEquals(raw.length, url.length)
            assertEquals(raw, url.forDispatch())
            assertFalse(url.toString().contains(raw))
            assertFalse(url.toString().contains("media.example.com"))
            assertTrue(url.fingerprint.length == 64)
            assertEquals(url, LinkUrl.fromValidated(raw))
            assertEquals(url.hashCode(), LinkUrl.fromValidated(raw).hashCode())
        }
    }

    @Test
    fun allContractPolicyInvalidLinksAreRejectedWithoutRawUrlInResult() {
        val (_, invalid) = linkUrlCases()
        assertEquals(46, invalid.size)
        for (raw in invalid) {
            val result = LinkPolicy.validate(raw)
            assertTrue("expected rejected: ${raw.take(60)}", result is LinkValidation.Rejected)
            assertFalse(result.toString().contains(raw.take(20).ifEmpty { raw }))
        }
    }

    @Test
    fun invalidAndForbiddenTargetsAreDistinguished() {
        fun failure(raw: String) = (LinkPolicy.validate(raw) as LinkValidation.Rejected).failure

        // Syntax/policy violations.
        for (raw in listOf(
            "http://example.com/",
            "HTTPS://example.com/",
            "https://example.com:8443/",
            "https://example.com:0443/",
            "https://user@example.com/",
            "https://user:pass@example.com/",
            "https://example.com:443@127.0.0.1/",
            "https://example.com:443:443/",
            "https://example.com\\@127.0.0.1/",
            "https://example.com/\nnext",
            "https://example.com/\u0000",
            "https://example.com/%0d%0aSet-Cookie:x",
            "https://example.com/space here",
            "https://example..com/",
            "https://example.com./",
            "https://-bad.example.com/",
            "https:///no-host",
            "javascript:alert(1)",
            "file:///etc/passwd",
            "data:text/html,hello",
            "intent://scan/#Intent;scheme=zxing;end",
            "https://example.com/" + "a".repeat(4096),
        )) {
            assertEquals("expected INVALID for ${raw.take(50)}", LinkValidationFailure.INVALID, failure(raw))
        }

        // Valid public HTTPS syntax but local/private/reserved/obfuscated target.
        for (raw in listOf(
            "https://localhost/",
            "https://app.localhost/",
            "https://printer.local/",
            "https://metadata.google.internal/",
            "https://machine.localdomain/",
            "https://router.lan/",
            "https://127.0.0.1/",
            "https://127.1.2.3/",
            "https://0.0.0.0/",
            "https://10.0.0.1/",
            "https://172.16.0.1/",
            "https://192.168.1.10/",
            "https://169.254.169.254/latest/meta-data/",
            "https://100.64.0.1/",
            "https://224.0.0.1/",
            "https://255.255.255.255/",
            "https://[::1]/",
            "https://[::]/",
            "https://[fe80::1]/",
            "https://[fc00::1]/",
            "https://[ff02::1]/",
            "https://[::ffff:127.0.0.1]/",
            "https://2130706433/",
            "https://0x7f000001/",
        )) {
            assertEquals("expected FORBIDDEN_TARGET for $raw", LinkValidationFailure.FORBIDDEN_TARGET, failure(raw))
        }

        // Public literal addresses are not local targets.
        assertTrue(LinkPolicy.validate("https://93.184.216.34/video.mp4") is LinkValidation.Valid)
        assertTrue(LinkPolicy.validate("https://[2606:4700:4700::1111]/") is LinkValidation.Valid)
    }

    @Test
    fun contractConstantsMatchPolicyFixture() {
        val root = objectValue(contractConstants())
        val wss = (root["wss"] as CommandJsonValue.Obj).values
        fun int(key: String): Long = ((wss[key] as CommandJsonValue.Num).raw).toLong()
        assertEquals(int("dedupeWindowSeconds") * 1000L, CommandContract.DEDUPE_WINDOW.toMillis())
        assertEquals(int("commandExpiryMs"), CommandContract.CLICK_COMMAND_MAX_EXPIRY.toMillis())
        assertEquals(int("openLinkStartExpiryMs"), CommandContract.OPEN_LINK_COMMAND_MAX_EXPIRY.toMillis())
        assertEquals(int("updateCommandExpiryMs"), CommandContract.UPDATE_COMMAND_MAX_EXPIRY.toMillis())
        val policyRoot = objectValue(contractPolicyCases())
        val limits = (policyRoot["limits"] as CommandJsonValue.Obj).values
        assertEquals(
            (limits["maxLinkLengthChars"] as CommandJsonValue.Num).raw.toInt(),
            CommandContract.MAX_LINK_LENGTH,
        )
        val commandTiming = (policyRoot["commandTimingMs"] as CommandJsonValue.Obj).values
        assertEquals(
            (commandTiming["clickMax"] as CommandJsonValue.Num).raw.toLong(),
            CommandContract.CLICK_COMMAND_MAX_EXPIRY.toMillis(),
        )
        assertEquals(
            (commandTiming["openLinkMax"] as CommandJsonValue.Num).raw.toLong(),
            CommandContract.OPEN_LINK_COMMAND_MAX_EXPIRY.toMillis(),
        )
        assertEquals(
            (commandTiming["updateMax"] as CommandJsonValue.Num).raw.toLong(),
            CommandContract.UPDATE_COMMAND_MAX_EXPIRY.toMillis(),
        )
    }
}
