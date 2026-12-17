package io.github.davidrotner.masach.backup

import java.time.Instant
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class BackupCodecTest {
    private val fixedDate = Instant.parse("2026-12-16T12:34:56Z")

    private fun password(): CharArray = "סיסמה-בדיקה-123".toCharArray()

    private fun validProfile(
        wallpaperId: String = "mountains",
        motionEnabled: Boolean = false,
        nickname: String = "דנה",
        selection: BackupAppSelection = BackupAppSelection.Selected(setOf("com.example.app")),
        order: List<String> = listOf("com.example.app"),
        personalWallpaper: ByteArray? = null,
    ) = BackupProfile(
        wallpaperId = wallpaperId,
        motionEnabled = motionEnabled,
        nickname = nickname,
        selection = selection,
        order = order,
        personalWallpaper = personalWallpaper,
    )

    private fun validDocument(
        profile: BackupProfile = validProfile(),
        exportedAt: Instant = fixedDate,
        sourceVersionName: String = "1.1.0",
        sourceVersionCode: Int = 2,
        schemaVersion: Int = BackupFormat.SCHEMA_VERSION,
    ) = BackupDocument(
        exportedAt = exportedAt,
        sourceVersionName = sourceVersionName,
        sourceVersionCode = sourceVersionCode,
        profile = profile,
        schemaVersion = schemaVersion,
    )

    private fun assertFailure(expected: BackupFailure, block: () -> Unit) {
        try {
            block()
            fail("Expected BackupFormatException($expected)")
        } catch (e: BackupFormatException) {
            assertEquals(expected, e.failure)
        }
    }

    private fun ByteArray.hex(): String = joinToString("") {
        val value = it.toInt() and 0xFF
        value.toString(16).padStart(2, '0')
    }

    private fun ByteArray.containsSubarray(needle: ByteArray): Boolean {
        if (needle.isEmpty()) return true
        if (needle.size > size) return false
        for (start in 0..size - needle.size) {
            var match = true
            for (i in needle.indices) {
                if (this[start + i] != needle[i]) {
                    match = false
                    break
                }
            }
            if (match) return true
        }
        return false
    }

    private fun ByteArray.indexOfSubarray(needle: ByteArray): Int {
        if (needle.isEmpty()) return 0
        for (start in 0..size - needle.size) {
            var match = true
            for (i in needle.indices) {
                if (this[start + i] != needle[i]) {
                    match = false
                    break
                }
            }
            if (match) return start
        }
        return -1
    }

    private fun getU32(bytes: ByteArray, offset: Int): Long =
        ((bytes[offset].toLong() and 0xFF) shl 24) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 8) or
            (bytes[offset + 3].toLong() and 0xFF)

    private fun putU32(bytes: ByteArray, offset: Int, value: Long) {
        bytes[offset] = ((value ushr 24) and 0xFF).toByte()
        bytes[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        bytes[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        bytes[offset + 3] = (value and 0xFF).toByte()
    }

    private fun mutated(bytes: ByteArray, block: (ByteArray) -> Unit): ByteArray =
        bytes.copyOf().also(block)

    @Test
    fun roundTripPreservesExplicitAllowlistedProfile() {
        val wallpaper = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
            0x11, 0x22, 0x33, 0x44, 0x55, 0x66,
        )
        val profile = BackupProfile(
            wallpaperId = "mountains",
            motionEnabled = true,
            nickname = "דנה 😀",
            selection = BackupAppSelection.Selected(
                setOf("com.example.beta", "com.android.tv"),
            ),
            order = listOf("com.android.tv", "com.example.hidden", "com.example.beta"),
            personalWallpaper = wallpaper,
        )
        val document = validDocument(profile = profile, sourceVersionCode = 2)

        val file = BackupCodec.encrypt(document, password())
        val decoded = BackupCodec.decrypt(file, password())

        assertEquals(document, decoded)
        assertEquals("mountains", decoded.profile.wallpaperId)
        assertTrue(decoded.profile.motionEnabled)
        assertEquals("דנה 😀", decoded.profile.nickname)
        assertEquals(
            BackupAppSelection.Selected(setOf("com.example.beta", "com.android.tv")),
            decoded.profile.selection,
        )
        assertEquals(
            listOf("com.android.tv", "com.example.hidden", "com.example.beta"),
            decoded.profile.order,
        )
        assertArrayEquals(wallpaper, decoded.profile.personalWallpaper)
        assertEquals(fixedDate, decoded.exportedAt)
        assertEquals("1.1.0", decoded.sourceVersionName)
        assertEquals(2, decoded.sourceVersionCode)
        assertEquals(BackupFormat.SCHEMA_VERSION, decoded.schemaVersion)
    }

    @Test
    fun roundTripSupportsAllSelectionAndEmptySelectedSelection() {
        val allProfile = BackupProfile(
            wallpaperId = "horizon",
            motionEnabled = false,
            nickname = "",
            selection = BackupAppSelection.All,
            order = emptyList(),
            personalWallpaper = null,
        )
        val allDocument = validDocument(profile = allProfile)
        assertEquals(allDocument, BackupCodec.decrypt(BackupCodec.encrypt(allDocument, password()), password()))

        val emptySelected = validProfile(
            wallpaperId = "leaf",
            selection = BackupAppSelection.Selected(emptySet()),
            order = emptyList(),
            personalWallpaper = null,
        )
        val emptySelectedDocument = validDocument(profile = emptySelected)
        val decoded = BackupCodec.decrypt(
            BackupCodec.encrypt(emptySelectedDocument, password()),
            password(),
        )
        assertEquals(emptySelected, decoded.profile)
        assertEquals(emptySelected.selection, decoded.profile.selection)
    }

    @Test
    fun headerMatchesDocumentedEnvelopeAndFreshRandomValuesAreUsed() {
        val document = validDocument()
        val first = BackupCodec.encrypt(document, password())
        val second = BackupCodec.encrypt(document, password())

        assertFalse(first.contentEquals(second))
        assertEquals("MSCHBAK\u0000", String(first.copyOfRange(0, 8), Charsets.US_ASCII))
        assertEquals(1, first[8].toInt() and 0xFF)
        assertEquals(1, first[9].toInt() and 0xFF)
        assertEquals(1, first[10].toInt() and 0xFF)
        assertEquals(BackupFormat.PBKDF2_ITERATIONS.toLong(), getU32(first, 11))
        assertEquals(16, first[15].toInt() and 0xFF)
        assertEquals(12, first[32].toInt() and 0xFF)
        assertEquals((first.size - 49).toLong(), getU32(first, 45))
        assertFalse(first.copyOfRange(16, 32).contentEquals(second.copyOfRange(16, 32)))
        assertFalse(first.copyOfRange(33, 45).contentEquals(second.copyOfRange(33, 45)))

        assertEquals(document, BackupCodec.decrypt(first, password()))
        assertEquals(document, BackupCodec.decrypt(second, password()))
    }

    @Test
    fun wrongPasswordAndTamperingFailClosed() {
        val file = BackupCodec.encrypt(validDocument(), password())

        assertFailure(BackupFailure.AUTHENTICATION_FAILED) {
            BackupCodec.decrypt(file, "סיסמה-אחרת".toCharArray())
        }
        val authenticatedPositions = listOf(
            16, // salt
            33, // nonce
            14, // iteration count (still in accepted range: 210000 -> 210001)
            49, // first ciphertext byte
            file.size - 17, // last ciphertext byte before tag
            file.size - 1, // authentication tag
        )
        authenticatedPositions.forEach { index ->
            val tampered = mutated(file) { bytes ->
                bytes[index] = (bytes[index].toInt() xor 0x01).toByte()
            }
            assertFailure(BackupFailure.AUTHENTICATION_FAILED) {
                BackupCodec.decrypt(tampered, password())
            }
        }
    }

    @Test
    fun invalidEnvelopeHeaderAndUnsupportedAlgorithmsAreRejected() {
        val file = BackupCodec.encrypt(validDocument(), password())

        assertFailure(BackupFailure.INVALID_FORMAT) {
            BackupCodec.decrypt(mutated(file) { it[0] = 0x00 }, password())
        }
        assertFailure(BackupFailure.UNSUPPORTED_FORMAT_VERSION) {
            BackupCodec.decrypt(mutated(file) { it[8] = 2 }, password())
        }
        assertFailure(BackupFailure.UNSUPPORTED_ALGORITHM) {
            BackupCodec.decrypt(mutated(file) { it[9] = 2 }, password())
        }
        assertFailure(BackupFailure.UNSUPPORTED_ALGORITHM) {
            BackupCodec.decrypt(mutated(file) { it[10] = 2 }, password())
        }
        assertFailure(BackupFailure.INVALID_FIELD) {
            BackupCodec.decrypt(
                mutated(file) { putU32(it, 11, BackupFormat.MIN_PBKDF2_ITERATIONS - 1L) },
                password(),
            )
        }
        assertFailure(BackupFailure.INVALID_FIELD) {
            BackupCodec.decrypt(
                mutated(file) { putU32(it, 11, BackupFormat.MAX_PBKDF2_ITERATIONS + 1L) },
                password(),
            )
        }
        assertFailure(BackupFailure.INVALID_FORMAT) {
            BackupCodec.decrypt(mutated(file) { it[15] = 15 }, password())
        }
        assertFailure(BackupFailure.INVALID_FORMAT) {
            BackupCodec.decrypt(mutated(file) { it[32] = 11 }, password())
        }
        assertFailure(BackupFailure.INVALID_FORMAT) {
            BackupCodec.decrypt(file.copyOfRange(0, 48), password())
        }
        assertFailure(BackupFailure.INVALID_FORMAT) {
            BackupCodec.decrypt(ByteArray(0), password())
        }
    }

    @Test
    fun unsupportedFileSizesAndLengthMismatchesFailClosed() {
        val file = BackupCodec.encrypt(validDocument(), password())

        assertFailure(BackupFailure.UNSUPPORTED_SIZE) {
            BackupCodec.decrypt(ByteArray(BackupFormat.MAX_FILE_BYTES + 1), password())
        }
        assertFailure(BackupFailure.UNSUPPORTED_SIZE) {
            BackupCodec.decrypt(file.copyOf(file.size - 1), password())
        }
        assertFailure(BackupFailure.UNSUPPORTED_SIZE) {
            BackupCodec.decrypt(file + byteArrayOf(0), password())
        }
        assertFailure(BackupFailure.UNSUPPORTED_SIZE) {
            BackupCodec.decrypt(mutated(file) { putU32(it, 45, 15) }, password())
        }
        assertFailure(BackupFailure.UNSUPPORTED_SIZE) {
            BackupCodec.decrypt(
                mutated(file) { putU32(it, 45, (file.size - 49L) + 1L) },
                password(),
            )
        }
        assertFailure(BackupFailure.UNSUPPORTED_SIZE) {
            BackupCodec.decrypt(
                mutated(file) { putU32(it, 45, (BackupFormat.MAX_FILE_BYTES - 49L) + 1L) },
                password(),
            )
        }
    }

    @Test
    fun unknownSchemaAndSchemaVersionFailClosedAfterAuthentication() {
        val payload = BackupPayloadCodec.encode(validDocument())
        val schemaLength = payload[0].toInt() and 0xFF
        assertEquals(BackupFormat.SCHEMA_ID.length, schemaLength)
        val versionOffset = 1 + schemaLength
        assertEquals(BackupFormat.SCHEMA_VERSION, ((payload[versionOffset].toInt() and 0xFF) shl 8) or
            (payload[versionOffset + 1].toInt() and 0xFF))

        val unknownSchema = payload.copyOf().also { it[1] = 'X'.code.toByte() }
        val unknownSchemaFile = BackupContainer.seal(unknownSchema, password())
        assertFailure(BackupFailure.UNKNOWN_SCHEMA) {
            BackupCodec.decrypt(unknownSchemaFile, password())
        }

        val unsupportedSchemaVersion = payload.copyOf().also {
            it[versionOffset] = 0
            it[versionOffset + 1] = 2
        }
        val unsupportedVersionFile = BackupContainer.seal(unsupportedSchemaVersion, password())
        assertFailure(BackupFailure.UNSUPPORTED_SCHEMA_VERSION) {
            BackupCodec.decrypt(unsupportedVersionFile, password())
        }
    }

    @Test
    fun invalidDocumentFieldsAreRejectedBeforeEncryption() {
        val empty = password()
        val invalidProfiles = listOf(
            validProfile(wallpaperId = ""),
            validProfile(wallpaperId = "Mountains"),
            validProfile(wallpaperId = "bad id"),
            validProfile(wallpaperId = "a".repeat(65)),
            validProfile(wallpaperId = "mountains!"),
            validProfile(nickname = " דנה"),
            validProfile(nickname = "דנה "),
            validProfile(nickname = "ד\u0000נה"),
            validProfile(nickname = "דנה\u007F"),
            validProfile(nickname = "א".repeat(33)),
            validProfile(nickname = "\uD800"),
            validProfile(nickname = "\uDC00"),
            validProfile(selection = BackupAppSelection.Selected(setOf(""))),
            validProfile(selection = BackupAppSelection.Selected(setOf(".com.example"))),
            validProfile(selection = BackupAppSelection.Selected(setOf("com..example"))),
            validProfile(selection = BackupAppSelection.Selected(setOf("com.1example"))),
            validProfile(selection = BackupAppSelection.Selected(setOf("com.example app"))),
            validProfile(selection = BackupAppSelection.Selected(setOf("com.דוגמה"))),
            validProfile(selection = BackupAppSelection.Selected(setOf("a".repeat(256)))),
            validProfile(order = listOf("com.example.app", "com.example.app")),
            validProfile(order = listOf("bad package")),
            validProfile(personalWallpaper = ByteArray(0)),
        )
        invalidProfiles.forEach { profile ->
            assertFailure(BackupFailure.INVALID_FIELD) {
                BackupCodec.encrypt(validDocument(profile = profile), empty)
            }
        }

        assertFailure(BackupFailure.INVALID_FIELD) {
            BackupCodec.encrypt(
                validDocument(sourceVersionName = "1.1"),
                empty,
            )
        }
        assertFailure(BackupFailure.INVALID_FIELD) {
            BackupCodec.encrypt(
                validDocument(sourceVersionName = "01.1.0"),
                empty,
            )
        }
        assertFailure(BackupFailure.INVALID_FIELD) {
            BackupCodec.encrypt(
                validDocument(sourceVersionName = "1.1.0 extra"),
                empty,
            )
        }
        assertFailure(BackupFailure.INVALID_FIELD) {
            BackupCodec.encrypt(
                validDocument(sourceVersionName = "1.1.0+" + "a".repeat(60)),
                empty,
            )
        }
        listOf(0, -1, BackupFormat.MAX_SOURCE_VERSION_CODE + 1).forEach { code ->
            assertFailure(BackupFailure.INVALID_FIELD) {
                BackupCodec.encrypt(validDocument(sourceVersionCode = code), empty)
            }
        }
        listOf(
            Instant.ofEpochSecond(-1),
            Instant.parse("2026-12-16T12:34:56.500Z"),
            Instant.ofEpochSecond(253_402_300_800L),
        ).forEach { date ->
            assertFailure(BackupFailure.INVALID_FIELD) {
                BackupCodec.encrypt(validDocument(exportedAt = date), empty)
            }
        }
        assertFailure(BackupFailure.UNSUPPORTED_SCHEMA_VERSION) {
            BackupCodec.encrypt(validDocument(schemaVersion = 2), empty)
        }
        assertFailure(BackupFailure.UNSUPPORTED_SIZE) {
            BackupCodec.encrypt(
                validDocument(
                    profile = validProfile(
                        selection = BackupAppSelection.Selected(
                            (0..BackupFormat.MAX_SELECTED_PACKAGES).map { "com.example.p$it" }.toSet(),
                        ),
                    ),
                ),
                empty,
            )
        }
        assertFailure(BackupFailure.UNSUPPORTED_SIZE) {
            BackupCodec.encrypt(
                validDocument(
                    profile = validProfile(
                        order = (0..BackupFormat.MAX_ORDER_ENTRIES).map { "com.example.p$it" },
                    ),
                ),
                empty,
            )
        }
        assertFailure(BackupFailure.UNSUPPORTED_SIZE) {
            BackupCodec.encrypt(
                validDocument(
                    profile = validProfile(
                        personalWallpaper = ByteArray(BackupFormat.MAX_PERSONAL_WALLPAPER_BYTES + 1),
                    ),
                ),
                empty,
            )
        }
    }

    @Test
    fun invalidAuthenticatedPayloadFieldsAndTrailingDataAreRejected() {
        val validPayload = BackupPayloadCodec.encode(
            validDocument(profile = validProfile(nickname = "AAAA")),
        )
        val nicknameOffset = validPayload.indexOfSubarray("AAAA".toByteArray(Charsets.UTF_8))
        assertTrue(nicknameOffset > 0)

        val controlNickname = validPayload.copyOf().also { it[nicknameOffset + 2] = 0x00 }
        assertFailure(BackupFailure.INVALID_FIELD) {
            BackupCodec.decrypt(BackupContainer.seal(controlNickname, password()), password())
        }

        val badUtf8Nickname = validPayload.copyOf().also { it[nicknameOffset] = 0xFF.toByte() }
        assertFailure(BackupFailure.INVALID_FORMAT) {
            BackupCodec.decrypt(BackupContainer.seal(badUtf8Nickname, password()), password())
        }

        val selectedPayload = BackupPayloadCodec.encode(
            validDocument(
                profile = validProfile(
                    selection = BackupAppSelection.Selected(setOf("com.a", "com.b")),
                    order = emptyList(),
                ),
            ),
        )
        val duplicateOffset = selectedPayload.indexOfSubarray("com.b".toByteArray(Charsets.UTF_8))
        assertTrue(duplicateOffset > 0)
        val duplicateSelected = selectedPayload.copyOf().also {
            it[duplicateOffset + 4] = 'a'.code.toByte()
        }
        assertFailure(BackupFailure.INVALID_FIELD) {
            BackupCodec.decrypt(BackupContainer.seal(duplicateSelected, password()), password())
        }

        val trailingPayload = validPayload + byteArrayOf(0)
        assertFailure(BackupFailure.INVALID_FORMAT) {
            BackupCodec.decrypt(BackupContainer.seal(trailingPayload, password()), password())
        }
    }

    @Test
    fun canonicalPayloadDoesNotDependOnSelectedSetIterationOrder() {
        val first = BackupPayloadCodec.encode(
            validDocument(
                profile = validProfile(
                    selection = BackupAppSelection.Selected(linkedSetOf("com.z", "com.a", "com.m")),
                    order = listOf("com.m", "com.a", "com.z"),
                ),
            ),
        )
        val second = BackupPayloadCodec.encode(
            validDocument(
                profile = validProfile(
                    selection = BackupAppSelection.Selected(linkedSetOf("com.a", "com.m", "com.z")),
                    order = listOf("com.m", "com.a", "com.z"),
                ),
            ),
        )
        assertArrayEquals(first, second)
        assertEquals(
            BackupAppSelection.Selected(setOf("com.a", "com.m", "com.z")),
            BackupPayloadCodec.decode(first).profile.selection,
        )
        assertEquals(
            listOf("com.m", "com.a", "com.z"),
            BackupPayloadCodec.decode(first).profile.order,
        )
    }

    @Test
    fun kdfMatchesStandardPbkdf2HmacSha256Utf8Vectors() {
        val salt = ByteArray(16) { ((it * 7 + 3) and 0xFF).toByte() }
        assertEquals(
            "002d20ea2e12ae6288dfd5beea433de9463a9c351c9e53d5ae368e54a5bceb0b",
            BackupContainer.deriveKey("AAAA".toCharArray(), salt, 1000).hex(),
        )
        assertEquals(
            "45eda8b4f6d74ca7e9f55fb5100ab3aa3019b950b47aab237d75de80fe0a7c9e",
            BackupContainer.deriveKey("סיסמה-123".toCharArray(), salt, 1000).hex(),
        )
    }

    @Test
    fun passwordsAndPlaintextAreNotPersistedOrLeakedAndPasswordInputIsValidated() {
        val secretPassword = "סיסמה-בדיקה-123".toCharArray()
        val passwordCopy = secretPassword.copyOf()
        val secretNickname = "דנה-פרטית"
        val wallpaperMarker = byteArrayOf(
            0x42, 0x13, 0x37, 0x7F, 0x00, 0x5A, 0x66, 0x21, 0x09, 0x0C, 0x44, 0x55,
        )
        val document = validDocument(
            profile = validProfile(
                nickname = secretNickname,
                selection = BackupAppSelection.Selected(setOf("com.example.secretpkg")),
                order = listOf("com.example.secretpkg"),
                personalWallpaper = wallpaperMarker,
            ),
        )

        val file = BackupCodec.encrypt(document, secretPassword)
        assertFalse(file.containsSubarray("סיסמה-בדיקה-123".toByteArray(Charsets.UTF_8)))
        assertFalse(file.containsSubarray(secretNickname.toByteArray(Charsets.UTF_8)))
        assertFalse(file.containsSubarray(wallpaperMarker))
        assertArrayEquals(passwordCopy, secretPassword)
        assertEquals(document, BackupCodec.decrypt(file, secretPassword))
        assertArrayEquals(passwordCopy, secretPassword)

        val wrong = "סיסמה-שגויה".toCharArray()
        try {
            BackupCodec.decrypt(file, wrong)
            fail("Expected authentication failure")
        } catch (e: BackupFormatException) {
            assertEquals(BackupFailure.AUTHENTICATION_FAILED, e.failure)
            assertFalse(e.message.orEmpty().contains("סיסמה-שגויה"))
            assertFalse(e.message.orEmpty().contains("דנה-פרטית"))
        }
        assertFalse(document.toString().contains(secretNickname))
        assertFalse(document.profile.toString().contains(secretNickname))
        assertFalse(document.profile.toString().contains("com.example.secretpkg"))

        val dtoFields = BackupDocument::class.java.declaredFields.map { it.name } +
            BackupProfile::class.java.declaredFields.map { it.name }
        assertTrue(dtoFields.none { it.contains("password", ignoreCase = true) })

        assertFailure(BackupFailure.INVALID_FIELD) {
            BackupCodec.encrypt(document, CharArray(0))
        }
        assertFailure(BackupFailure.INVALID_FIELD) {
            BackupCodec.encrypt(document, CharArray(BackupFormat.MAX_PASSWORD_UTF8_BYTES + 1) { 'a' })
        }
        assertFailure(BackupFailure.INVALID_FIELD) {
            BackupCodec.encrypt(document, charArrayOf('\uD800'))
        }
    }

    @Test
    fun boundaryNicknameAndPackageListsRoundTrip() {
        val emoji = "😀"
        val nickname = "א".repeat(31) + emoji
        assertEquals(32, nickname.codePointCount(0, nickname.length))
        val profile = validProfile(
            nickname = nickname,
            selection = BackupAppSelection.Selected(
                (0 until BackupFormat.MAX_SELECTED_PACKAGES).map { "com.example.p$it" }.toSet(),
            ),
            order = (0 until BackupFormat.MAX_ORDER_ENTRIES).map { "com.example.o$it" },
        )
        val document = validDocument(profile = profile)
        assertEquals(document, BackupCodec.decrypt(BackupCodec.encrypt(document, password()), password()))
    }
}
