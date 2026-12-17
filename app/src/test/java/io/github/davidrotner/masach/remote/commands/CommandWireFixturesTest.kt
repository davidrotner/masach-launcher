package io.github.davidrotner.masach.remote.commands

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CommandWireFixturesTest {
    private fun expectFailure(expected: CommandParseFailure, block: () -> Unit) {
        try {
            block()
            fail("Expected CommandParseFailure.$expected")
        } catch (error: CommandParseException) {
            assertEquals(expected, error.reason)
            assertFalse(error.toString().contains("https://"))
            assertFalse(error.toString().contains("com.example"))
        }
    }

    @Test
    fun validServerCommandFixturesParseIntoClosedTypedCommands() {
        val nav = CommandWireParser.parseServerMessage(
            contractFixture("valid/ws-server-command-nav.json"),
        ) as ServerMessage.Command
        assertEquals(CommandAction.NAV_LEFT, nav.action)
        assertEquals(CommandParams.Empty, nav.params)
        assertEquals(1, nav.sequence)
        assertEquals(CONNECTION_ID, nav.connectionId)
        assertEquals(INSTANCE_ID, nav.targetInstanceId)
        assertEquals("req_synthetic_cmd_0001", nav.requestId)
        assertEquals(CommandRole.ROOM_OWNER, nav.role)
        assertTrue(CommandContract.isOpaqueId(nav.grantId))

        val openApp = CommandWireParser.parseServerMessage(
            contractFixture("valid/ws-server-command-openapp.json"),
        ) as ServerMessage.Command
        assertEquals(CommandAction.OPEN_APP, openApp.action)
        assertEquals(CommandParams.OpenApp(APPROVED_PACKAGE), openApp.params)
        assertEquals(CommandRole.ROOM_OWNER, openApp.role)
        assertTrue(CommandContract.isOpaqueId(openApp.grantId))

        val ownerLink = CommandWireParser.parseServerMessage(
            contractFixture("valid/ws-server-command-openlink-owner.json"),
        ) as ServerMessage.Command
        assertEquals(CommandAction.OPEN_LINK, ownerLink.action)
        assertEquals(CommandRole.ROOM_OWNER, ownerLink.role)
        assertTrue(CommandContract.isOpaqueId(ownerLink.grantId))
        val ownerParams = ownerLink.params as CommandParams.OpenLink
        assertEquals(LinkMode.AUTO, ownerParams.openMode)
        assertEquals(LinkApprovalMode.NONE, ownerParams.approvalMode)
        assertEquals("https://media.example.com/videos/synthetic.mp4", ownerParams.link.forDispatch())

        val guestLink = CommandWireParser.parseServerMessage(
            contractFixture("valid/ws-server-command-openlink-guest.json"),
        ) as ServerMessage.Command
        assertEquals(CommandRole.GUEST_SHARE, guestLink.role)
        assertTrue(CommandContract.isOpaqueId(guestLink.grantId))
        val guestParams = guestLink.params as CommandParams.OpenLink
        assertEquals(LinkApprovalMode.TV_PHYSICAL_PER_ITEM, guestParams.approvalMode)

        val stop = CommandWireParser.parseServerMessage(
            contractFixture("valid/ws-server-command-stop.json"),
        ) as ServerMessage.Command
        assertEquals(CommandAction.STOP_PLAYBACK, stop.action)
        assertEquals(CommandParams.Empty, stop.params)
        assertEquals(CommandRole.ROOM_OWNER, stop.role)

        val cancelFixture = contractFixture("valid/ws-server-command-cancel.json")
        val cancel = CommandWireParser.parseServerMessage(cancelFixture) as ServerMessage.Cancel
        assertEquals("req_synthetic_cmd_0003", cancel.requestId)
        assertEquals(6, cancel.sequence)
        assertEquals(CommandCancelReason.LOCAL_APPROVAL_MODAL, cancel.reason)
        val cancelParsed = CommandWireParser.parseServerMessage(cancelFixture) as ServerMessage.Cancel
        assertEquals("conn_synthetic_0001", cancelParsed.connectionId)

        val updateCheck = CommandWireParser.parseServerMessage(
            contractFixture("valid/ws-server-update-command-check.json"),
        ) as ServerMessage.UpdateCommand
        assertEquals(UpdateAction.CHECK, updateCheck.action)
        assertEquals(null, updateCheck.mode)
        assertEquals(CommandRole.ROOM_OWNER, updateCheck.role)
        assertTrue(CommandContract.isOpaqueId(updateCheck.grantId))

        val updateSetMode = CommandWireParser.parseServerMessage(
            contractFixture("valid/ws-server-update-command-setmode.json"),
        ) as ServerMessage.UpdateCommand
        assertEquals(UpdateAction.SET_MODE, updateSetMode.action)
        assertEquals(UpdateMode.CHECK_AUTO_DOWNLOAD, updateSetMode.mode)
        assertEquals(CommandRole.ROOM_OWNER, updateSetMode.role)
    }

    @Test
    fun validHttpCommandAndUpdateRequestFixturesParse() {
        val nav = CommandWireParser.parseCommandRequest(contractFixture("valid/command-request-nav.json"))
        assertEquals(CommandAction.NAV_LEFT, nav.action)
        assertEquals(CommandParams.Empty, nav.params)

        val openApp = CommandWireParser.parseCommandRequest(contractFixture("valid/command-request-openapp.json"))
        assertEquals(CommandParams.OpenApp(APPROVED_PACKAGE), openApp.params)
        assertEquals(APPROVED_PACKAGE, (openApp.params as CommandParams.OpenApp).packageId)

        val openLink = CommandWireParser.parseCommandRequest(contractFixture("valid/command-request-openlink.json"))
        val linkParams = openLink.params as CommandParams.OpenLink
        assertEquals(null, linkParams.approvalMode)
        assertTrue(linkParams.link.forDispatch().startsWith("https://media.example.com/"))

        val stop = CommandWireParser.parseCommandRequest(contractFixture("valid/command-request-stop.json"))
        assertEquals(CommandAction.STOP_PLAYBACK, stop.action)

        val check = CommandWireParser.parseUpdateCommandRequest(
            contractFixture("valid/update-command-request-check.json"),
        )
        assertEquals(UpdateAction.CHECK, check.action)
        assertEquals(null, check.mode)

        val setMode = CommandWireParser.parseUpdateCommandRequest(
            contractFixture("valid/update-command-request-setmode.json"),
        )
        assertEquals(UpdateAction.SET_MODE, setMode.action)
        assertEquals(UpdateMode.CHECK_AUTO_DOWNLOAD, setMode.mode)

        val download = CommandWireParser.parseUpdateCommandRequest(
            contractFixture("valid/update-command-request-download.json"),
        )
        assertEquals(UpdateAction.REQUEST_DOWNLOAD, download.action)
    }

    @Test
    fun everyInvalidServerCommandFixtureIsRejectedByClosedParser() {
        val expected = mapOf(
            "ws-server-command-click-too-long-expiry.json" to CommandParseFailure.EXPIRY_TOO_LONG,
            "ws-server-command-nav-with-params.json" to CommandParseFailure.INVALID_PARAMS,
            "ws-server-command-openlink-missing-approval.json" to CommandParseFailure.INVALID_PARAMS,
            "ws-server-command-openlink-private-url.json" to CommandParseFailure.FORBIDDEN_LINK_TARGET,
            "ws-server-command-openlink-too-long-expiry.json" to CommandParseFailure.EXPIRY_TOO_LONG,
            "ws-server-command-sequence-zero.json" to CommandParseFailure.INVALID_FIELD,
            "ws-server-command-shell.json" to CommandParseFailure.INVALID_ACTION,
        )
        for ((name, failure) in expected) {
            expectFailure(failure) {
                CommandWireParser.parseServerMessage(contractFixture("invalid/$name"))
            }
        }
    }

    @Test
    fun everyInvalidHttpCommandRequestFixtureIsRejected() {
        val expected = mapOf(
            "command-request-openapp-extra-param.json" to CommandParseFailure.INVALID_PARAMS,
            "command-request-openlink-http.json" to CommandParseFailure.INVALID_LINK,
            "command-request-openlink-userinfo.json" to CommandParseFailure.INVALID_LINK,
            "command-request-openlink-nonstandard-port.json" to CommandParseFailure.INVALID_LINK,
            "command-request-openlink-private-ip.json" to CommandParseFailure.FORBIDDEN_LINK_TARGET,
            "command-request-openlink-javascript.json" to CommandParseFailure.INVALID_LINK,
            "command-request-unknown-action.json" to CommandParseFailure.INVALID_ACTION,
        )
        for ((name, failure) in expected) {
            expectFailure(failure) {
                CommandWireParser.parseCommandRequest(contractFixture("invalid/$name"))
            }
        }
        expectFailure(CommandParseFailure.INVALID_ACTION) {
            CommandWireParser.parseUpdateCommandRequest(
                contractFixture("invalid/update-command-request-install.json"),
            )
        }
    }

    @Test
    fun topLevelEnvelopeRequiresAuthenticatedRoleAndGrantIdAndNestedParamsCannotOverride() {
        fun commandJson(extraTop: String = "", params: String = "{}"): String =
            """{"type":"command","protocolVersion":"1.0","connectionId":"$CONNECTION_ID",""" +
                """"targetInstanceId":"$INSTANCE_ID","requestId":"req_synthetic_ident_001",""" +
                """"sequence":1,"issuedAt":"2026-12-16T10:00:00Z","expiresAt":"2026-12-16T10:00:02Z",""" +
                """"action":"nav.left","params":$params$extraTop}"""

        val valid = CommandWireParser.parseServerMessage(
            commandJson(
                extraTop = ""","role":"family_remote","grantId":"grant_synthetic_family_0001"""",
            ),
        ) as ServerMessage.Command
        assertEquals(CommandRole.FAMILY_REMOTE, valid.role)
        assertEquals("grant_synthetic_family_0001", valid.grantId)

        for (json in listOf(
            commandJson(),
            commandJson(extraTop = ""","role":"room_owner""""),
            commandJson(extraTop = ""","grantId":"grant_synthetic_owner_0001""""),
            commandJson(extraTop = ""","role":"owner","grantId":"grant_synthetic_owner_0001""""),
            commandJson(extraTop = ""","role":"room_owner","grantId":"short""""),
            commandJson(extraTop = ""","role":"room_owner","grantId":"bad grant id 0001""""),
        )) {
            expectFailure(CommandParseFailure.INVALID_FIELD) {
                CommandWireParser.parseServerMessage(json)
            }
        }
        expectFailure(CommandParseFailure.INVALID_PARAMS) {
            CommandWireParser.parseServerMessage(
                commandJson(
                    extraTop = ""","role":"room_owner","grantId":"grant_synthetic_owner_0001"""",
                    params = """{"role":"room_owner","grantId":"grant_synthetic_owner_0001"}""",
                ),
            )
        }

        // A phone-supplied params object can never override or smuggle identity,
        // including on openLink/update envelopes whose params are non-empty.
        val openLinkWithNestedIdentity =
            """{"type":"command","protocolVersion":"1.0","connectionId":"$CONNECTION_ID",""" +
                """"targetInstanceId":"$INSTANCE_ID","requestId":"req_synthetic_ident_002",""" +
                """"sequence":1,"issuedAt":"2026-12-16T10:00:00Z","expiresAt":"2026-12-16T10:00:10Z",""" +
                """"role":"room_owner","grantId":"grant_synthetic_owner_0001","action":"openLink",""" +
                """"params":{"url":"https://media.example.com/videos/synthetic.mp4","openMode":"auto",""" +
                """"approvalMode":"none","role":"guest_share","grantId":"grant_synthetic_guest_0001"}}"""
        expectFailure(CommandParseFailure.INVALID_PARAMS) {
            CommandWireParser.parseServerMessage(openLinkWithNestedIdentity)
        }

        fun updateJson(extraTop: String = "", params: String = "{}"): String =
            """{"type":"update.command","protocolVersion":"1.0","connectionId":"$CONNECTION_ID",""" +
                """"targetInstanceId":"$INSTANCE_ID","requestId":"req_synthetic_upd_ident_001",""" +
                """"sequence":1,"issuedAt":"2026-12-16T10:00:00Z","expiresAt":"2026-12-16T10:00:05Z",""" +
                """"action":"check","params":$params$extraTop}"""

        for (json in listOf(
            updateJson(),
            updateJson(extraTop = ""","role":"room_owner""""),
            updateJson(extraTop = ""","grantId":"grant_synthetic_owner_0001""""),
            updateJson(extraTop = ""","role":"owner","grantId":"grant_synthetic_owner_0001""""),
            updateJson(extraTop = ""","role":"room_owner","grantId":"bad grant id 0001""""),
        )) {
            expectFailure(CommandParseFailure.INVALID_FIELD) {
                CommandWireParser.parseServerMessage(json)
            }
        }

        val setModeNestedIdentity =
            """{"type":"update.command","protocolVersion":"1.0","connectionId":"$CONNECTION_ID",""" +
                """"targetInstanceId":"$INSTANCE_ID","requestId":"req_synthetic_upd_ident_002",""" +
                """"sequence":1,"issuedAt":"2026-12-16T10:00:00Z","expiresAt":"2026-12-16T10:00:05Z",""" +
                """"role":"room_owner","grantId":"grant_synthetic_owner_0001","action":"setMode",""" +
                """"params":{"mode":"manual","role":"guest_share","grantId":"grant_synthetic_guest_0001"}}"""
        expectFailure(CommandParseFailure.INVALID_PARAMS) {
            CommandWireParser.parseServerMessage(setModeNestedIdentity)
        }
    }

    @Test
    fun updateInstallIsNeverARemoteAction() {
        val installJson = contractFixture("invalid/update-command-request-install.json")
        expectFailure(CommandParseFailure.INVALID_ACTION) {
            CommandWireParser.parseUpdateCommandRequest(installJson)
        }
        val wsInstall = """
            {"type":"update.command","protocolVersion":"1.0","connectionId":"$CONNECTION_ID",
             "targetInstanceId":"$INSTANCE_ID","issuedAt":"2026-12-16T10:00:00Z",
             "expiresAt":"2026-12-16T10:00:05Z","requestId":"req_synthetic_upd_install_1",
             "sequence":1,"role":"room_owner","grantId":"grant_synthetic_owner_0001",
             "action":"install","params":{}}
        """.trimIndent()
        expectFailure(CommandParseFailure.INVALID_ACTION) {
            CommandWireParser.parseServerMessage(wsInstall)
        }
        val publicMethods = UpdateCommandPort::class.java.declaredMethods.map { it.name }.toSet()
        assertEquals(setOf("check", "setMode", "requestDownload"), publicMethods)
    }

    @Test
    fun strictJsonRejectsDuplicateKeysTrailingDataAndUnsafeShapes() {
        val base = contractFixture("valid/ws-server-command-nav.json")
        expectFailure(CommandParseFailure.INVALID_JSON) {
            CommandWireParser.parseServerMessage(base.replace("{", """{"sequence":1,"""))
        }
        expectFailure(CommandParseFailure.INVALID_JSON) {
            CommandWireParser.parseServerMessage("$base garbage")
        }
        expectFailure(CommandParseFailure.UNSUPPORTED_PROTOCOL) {
            CommandWireParser.parseServerMessage(base.replace("\"1.0\"", "\"2.0\""))
        }
        expectFailure(CommandParseFailure.UNSUPPORTED_MESSAGE) {
            CommandWireParser.parseServerMessage(base.replace("\"command\"", "\"pairing.pending\""))
        }
        expectFailure(CommandParseFailure.INVALID_FIELD) {
            CommandWireParser.parseServerMessage(
                base.replace("\"sequence\": 1", "\"sequence\": 1.5"),
            )
        }
        expectFailure(CommandParseFailure.EXPIRY_INVALID) {
            CommandWireParser.parseServerMessage(
                base.replace("2026-12-16T10:00:02Z", "2026-12-16T10:00:00Z"),
            )
        }
    }
}
