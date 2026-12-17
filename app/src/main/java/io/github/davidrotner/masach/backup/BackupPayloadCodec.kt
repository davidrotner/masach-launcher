package io.github.davidrotner.masach.backup

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.time.Instant

/**
 * Strict canonical encoding of the encrypted payload.
 *
 * Layout is documented in docs/spec/BACKUP-FORMAT.md. Every string is
 * strictly decoded UTF-8/ASCII with explicit bounds; unknown fields, trailing
 * bytes, duplicates, out-of-range values, and non-canonical selected-package
 * ordering are rejected.
 */
internal object BackupPayloadCodec {
    private const val MAX_SCHEMA_BYTES = 64
    private const val MAX_NICKNAME_BYTES = BackupFormat.MAX_NICKNAME_CODE_POINTS * 4

    // 1970-01-01T00:00:00Z through 9999-12-31T23:59:59Z, whole seconds only.
    internal const val MIN_EXPORTED_AT_SECONDS = 0L
    internal const val MAX_EXPORTED_AT_SECONDS = 253_402_300_799L

    private val PACKAGE_NAME = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)*$")
    private val WALLPAPER_ID = Regex("^[a-z0-9][a-z0-9._-]{0,63}$")
    private val VERSION_NAME = Regex(
        "^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)" +
            "(?:-[0-9A-Za-z.-]+)?(?:\\+[0-9A-Za-z.-]+)?$"
    )

    fun encode(document: BackupDocument): ByteArray {
        validateDocument(document)
        val profile = document.profile
        val selected: List<String> = when (val selection = profile.selection) {
            BackupAppSelection.All -> emptyList()
            is BackupAppSelection.Selected -> selection.packages.sorted()
        }
        val estimatedSize = 512 +
            (profile.personalWallpaper?.size ?: 0) +
            selected.sumOf { it.length + 2 } +
            profile.order.sumOf { it.length + 2 }

        val writer = BinaryWriter(estimatedSize)
        val schema = strictUtf8Bytes(BackupFormat.SCHEMA_ID, MAX_SCHEMA_BYTES)
        writer.writeU8(schema.size)
        writer.writeBytes(schema)
        writer.writeU16(BackupFormat.SCHEMA_VERSION)
        writer.writeI64(document.exportedAt.epochSecond)
        writer.writeStringU8(document.sourceVersionName, BackupFormat.MAX_VERSION_NAME_LENGTH)
        writer.writeU32(document.sourceVersionCode.toLong())
        writer.writeStringU8(profile.wallpaperId, BackupFormat.MAX_WALLPAPER_ID_LENGTH)
        writer.writeU8(if (profile.motionEnabled) 1 else 0)
        writer.writeStringU16(profile.nickname, MAX_NICKNAME_BYTES)

        when (profile.selection) {
            BackupAppSelection.All -> {
                writer.writeU8(MODE_ALL)
                writer.writeU16(0)
            }
            is BackupAppSelection.Selected -> {
                writer.writeU8(MODE_SELECTED)
                writer.writeU16(selected.size)
                selected.forEach { writer.writeStringU16(it, BackupFormat.MAX_PACKAGE_NAME_BYTES) }
            }
        }

        writer.writeU16(profile.order.size)
        profile.order.forEach { writer.writeStringU16(it, BackupFormat.MAX_PACKAGE_NAME_BYTES) }

        val wallpaper = profile.personalWallpaper
        if (wallpaper == null) {
            writer.writeU8(0)
        } else {
            writer.writeU8(1)
            writer.writeU32(wallpaper.size.toLong())
            writer.writeBytes(wallpaper)
        }
        return writer.toByteArray()
    }

    fun decode(payload: ByteArray): BackupDocument {
        val reader = BinaryReader(payload)
        val schema = reader.readStringU8(MAX_SCHEMA_BYTES)
        if (schema != BackupFormat.SCHEMA_ID) {
            fail(BackupFailure.UNKNOWN_SCHEMA, "Unknown backup schema")
        }
        val schemaVersion = reader.readU16()
        if (schemaVersion != BackupFormat.SCHEMA_VERSION) {
            fail(BackupFailure.UNSUPPORTED_SCHEMA_VERSION, "Unsupported backup schema version")
        }

        val exportedAtSeconds = reader.readI64()
        if (exportedAtSeconds !in MIN_EXPORTED_AT_SECONDS..MAX_EXPORTED_AT_SECONDS) {
            fail(BackupFailure.INVALID_FIELD, "Export timestamp is out of range")
        }
        val exportedAt = Instant.ofEpochSecond(exportedAtSeconds)

        val sourceVersionName = reader.readStringU8(BackupFormat.MAX_VERSION_NAME_LENGTH)
        validateVersionName(sourceVersionName)
        val sourceVersionCode = reader.readU32()
        if (sourceVersionCode !in 1L..BackupFormat.MAX_SOURCE_VERSION_CODE.toLong()) {
            fail(BackupFailure.INVALID_FIELD, "Source version code is out of range")
        }

        val wallpaperId = reader.readStringU8(BackupFormat.MAX_WALLPAPER_ID_LENGTH)
        validateWallpaperId(wallpaperId)
        val motionFlag = reader.readU8()
        if (motionFlag != 0 && motionFlag != 1) {
            fail(BackupFailure.INVALID_FIELD, "Invalid motion flag")
        }

        val nickname = reader.readStringU16(MAX_NICKNAME_BYTES)
        validateNickname(nickname)

        val mode = reader.readU8()
        val selectedCount = reader.readU16()
        if (selectedCount > BackupFormat.MAX_SELECTED_PACKAGES) {
            fail(BackupFailure.UNSUPPORTED_SIZE, "Too many selected packages")
        }
        val selection = when (mode) {
            MODE_ALL -> {
                if (selectedCount != 0) {
                    fail(BackupFailure.INVALID_FIELD, "All selection must not contain packages")
                }
                BackupAppSelection.All
            }
            MODE_SELECTED -> {
                val seen = LinkedHashSet<String>(selectedCount)
                var previous: String? = null
                repeat(selectedCount) {
                    val packageName = reader.readPackageName()
                    if (previous != null && previous.compareTo(packageName) >= 0) {
                        fail(BackupFailure.INVALID_FIELD, "Selected packages must be sorted and unique")
                    }
                    seen.add(packageName)
                    previous = packageName
                }
                BackupAppSelection.Selected(seen)
            }
            else -> fail(BackupFailure.INVALID_FIELD, "Invalid selection mode")
        }

        val orderCount = reader.readU16()
        if (orderCount > BackupFormat.MAX_ORDER_ENTRIES) {
            fail(BackupFailure.UNSUPPORTED_SIZE, "Too many order entries")
        }
        val order = ArrayList<String>(orderCount)
        val seenOrder = HashSet<String>(orderCount)
        repeat(orderCount) {
            val packageName = reader.readPackageName()
            if (!seenOrder.add(packageName)) {
                fail(BackupFailure.INVALID_FIELD, "Duplicate package in order")
            }
            order.add(packageName)
        }

        val personalWallpaperFlag = reader.readU8()
        val personalWallpaper = when (personalWallpaperFlag) {
            0 -> null
            1 -> {
                val length = reader.readU32()
                if (length == 0L) {
                    fail(BackupFailure.INVALID_FIELD, "Personal wallpaper must not be empty")
                }
                if (length > BackupFormat.MAX_PERSONAL_WALLPAPER_BYTES.toLong()) {
                    fail(BackupFailure.UNSUPPORTED_SIZE, "Personal wallpaper exceeds size limit")
                }
                if (length > reader.remaining.toLong()) {
                    fail(BackupFailure.INVALID_FORMAT, "Truncated personal wallpaper")
                }
                reader.readBytes(length.toInt())
            }
            else -> fail(BackupFailure.INVALID_FORMAT, "Invalid personal wallpaper flag")
        }

        if (reader.remaining != 0) {
            fail(BackupFailure.INVALID_FORMAT, "Trailing data in backup payload")
        }

        return BackupDocument(
            exportedAt = exportedAt,
            sourceVersionName = sourceVersionName,
            sourceVersionCode = sourceVersionCode.toInt(),
            profile = BackupProfile(
                wallpaperId = wallpaperId,
                motionEnabled = motionFlag == 1,
                nickname = nickname,
                selection = selection,
                order = order,
                personalWallpaper = personalWallpaper,
            ),
            schemaVersion = schemaVersion,
        )
    }

    private fun validateDocument(document: BackupDocument) {
        if (document.schemaVersion != BackupFormat.SCHEMA_VERSION) {
            fail(BackupFailure.UNSUPPORTED_SCHEMA_VERSION, "Unsupported backup schema version")
        }
        if (document.exportedAt.nano != 0) {
            fail(BackupFailure.INVALID_FIELD, "Export timestamp must use whole seconds")
        }
        if (document.exportedAt.epochSecond !in MIN_EXPORTED_AT_SECONDS..MAX_EXPORTED_AT_SECONDS) {
            fail(BackupFailure.INVALID_FIELD, "Export timestamp is out of range")
        }
        validateVersionName(document.sourceVersionName)
        if (document.sourceVersionCode !in 1..BackupFormat.MAX_SOURCE_VERSION_CODE) {
            fail(BackupFailure.INVALID_FIELD, "Source version code is out of range")
        }
        validateProfile(document.profile)
    }

    private fun validateProfile(profile: BackupProfile) {
        validateWallpaperId(profile.wallpaperId)
        validateNickname(profile.nickname)

        when (val selection = profile.selection) {
            BackupAppSelection.All -> Unit
            is BackupAppSelection.Selected -> {
                if (selection.packages.size > BackupFormat.MAX_SELECTED_PACKAGES) {
                    fail(BackupFailure.UNSUPPORTED_SIZE, "Too many selected packages")
                }
                selection.packages.forEach(::validatePackageName)
            }
        }

        if (profile.order.size > BackupFormat.MAX_ORDER_ENTRIES) {
            fail(BackupFailure.UNSUPPORTED_SIZE, "Too many order entries")
        }
        val seenOrder = HashSet<String>(profile.order.size)
        profile.order.forEach { packageName ->
            validatePackageName(packageName)
            if (!seenOrder.add(packageName)) {
                fail(BackupFailure.INVALID_FIELD, "Duplicate package in order")
            }
        }

        val wallpaper = profile.personalWallpaper
        if (wallpaper != null) {
            if (wallpaper.isEmpty()) {
                fail(BackupFailure.INVALID_FIELD, "Personal wallpaper must not be empty")
            }
            if (wallpaper.size > BackupFormat.MAX_PERSONAL_WALLPAPER_BYTES) {
                fail(BackupFailure.UNSUPPORTED_SIZE, "Personal wallpaper exceeds size limit")
            }
        }
    }

    private fun validateWallpaperId(value: String) {
        if (value.length !in 1..BackupFormat.MAX_WALLPAPER_ID_LENGTH || !WALLPAPER_ID.matches(value)) {
            fail(BackupFailure.INVALID_FIELD, "Invalid wallpaper id")
        }
    }

    private fun validateNickname(value: String) {
        if (!isWellFormedUtf16(value)) {
            fail(BackupFailure.INVALID_FIELD, "Nickname contains invalid Unicode")
        }
        if (value.any { it.isISOControl() }) {
            fail(BackupFailure.INVALID_FIELD, "Nickname contains a control character")
        }
        if (value != value.trim()) {
            fail(BackupFailure.INVALID_FIELD, "Nickname must not have leading or trailing whitespace")
        }
        if (value.codePointCount(0, value.length) > BackupFormat.MAX_NICKNAME_CODE_POINTS) {
            fail(BackupFailure.INVALID_FIELD, "Nickname is too long")
        }
        if (strictUtf8BytesLength(value) > MAX_NICKNAME_BYTES) {
            fail(BackupFailure.INVALID_FIELD, "Nickname is too long")
        }
    }

    private fun validateVersionName(value: String) {
        if (value.length !in 1..BackupFormat.MAX_VERSION_NAME_LENGTH || !VERSION_NAME.matches(value)) {
            fail(BackupFailure.INVALID_FIELD, "Invalid source version name")
        }
    }

    private fun validatePackageName(value: String) {
        if (value.length !in 1..BackupFormat.MAX_PACKAGE_NAME_BYTES || !PACKAGE_NAME.matches(value)) {
            fail(BackupFailure.INVALID_FIELD, "Invalid package name")
        }
    }

    private fun BinaryReader.readPackageName(): String {
        val value = readStringU16(BackupFormat.MAX_PACKAGE_NAME_BYTES)
        validatePackageName(value)
        return value
    }

    private fun strictUtf8BytesLength(value: String): Int {
        if (!isWellFormedUtf16(value)) {
            fail(BackupFailure.INVALID_FIELD, "Text contains invalid Unicode")
        }
        return value.toByteArray(StandardCharsets.UTF_8).size
    }

    private fun strictUtf8Bytes(value: String, maxBytes: Int): ByteArray {
        if (!isWellFormedUtf16(value)) {
            fail(BackupFailure.INVALID_FIELD, "Text contains invalid Unicode")
        }
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        if (bytes.size > maxBytes) {
            fail(BackupFailure.INVALID_FIELD, "Text field exceeds maximum length")
        }
        return bytes
    }

    internal fun isWellFormedUtf16(value: String): Boolean {
        var index = 0
        while (index < value.length) {
            val c = value[index]
            if (Character.isHighSurrogate(c)) {
                if (index + 1 >= value.length || !Character.isLowSurrogate(value[index + 1])) {
                    return false
                }
                index += 2
            } else if (Character.isLowSurrogate(c)) {
                return false
            } else {
                index++
            }
        }
        return true
    }

    internal fun isWellFormedUtf16(value: CharArray): Boolean {
        var index = 0
        while (index < value.size) {
            val c = value[index]
            if (Character.isHighSurrogate(c)) {
                if (index + 1 >= value.size || !Character.isLowSurrogate(value[index + 1])) {
                    return false
                }
                index += 2
            } else if (Character.isLowSurrogate(c)) {
                return false
            } else {
                index++
            }
        }
        return true
    }

    private fun decodeUtf8(bytes: ByteArray): String {
        return try {
            val decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            fail(BackupFailure.INVALID_FORMAT, "Invalid UTF-8 in backup payload")
        }
    }

    private fun fail(failure: BackupFailure, message: String): Nothing =
        throw BackupFormatException(failure, message)

    private const val MODE_ALL = 0
    private const val MODE_SELECTED = 1

    private class BinaryWriter(initialCapacity: Int) {
        private val output = ByteArrayOutputStream(initialCapacity.coerceAtLeast(0))

        fun writeU8(value: Int) {
            output.write(value and 0xFF)
        }

        fun writeU16(value: Int) {
            output.write((value ushr 8) and 0xFF)
            output.write(value and 0xFF)
        }

        fun writeU32(value: Long) {
            output.write(((value ushr 24) and 0xFF).toInt())
            output.write(((value ushr 16) and 0xFF).toInt())
            output.write(((value ushr 8) and 0xFF).toInt())
            output.write((value and 0xFF).toInt())
        }

        fun writeI64(value: Long) {
            for (shift in 56 downTo 0 step 8) {
                output.write(((value ushr shift) and 0xFF).toInt())
            }
        }

        fun writeStringU8(value: String, maxBytes: Int) {
            val bytes = strictUtf8Bytes(value, maxBytes)
            writeU8(bytes.size)
            writeBytes(bytes)
        }

        fun writeStringU16(value: String, maxBytes: Int) {
            val bytes = strictUtf8Bytes(value, maxBytes)
            if (bytes.size > 0xFFFF) {
                fail(BackupFailure.INVALID_FIELD, "Text field exceeds maximum length")
            }
            writeU16(bytes.size)
            writeBytes(bytes)
        }

        fun writeBytes(bytes: ByteArray) {
            output.write(bytes, 0, bytes.size)
        }

        fun toByteArray(): ByteArray = output.toByteArray()
    }

    private class BinaryReader(private val bytes: ByteArray) {
        private var offset = 0
        val remaining: Int
            get() = bytes.size - offset

        private fun requireBytes(count: Int) {
            if (count < 0 || count > remaining) {
                fail(BackupFailure.INVALID_FORMAT, "Truncated backup payload")
            }
        }

        fun readU8(): Int {
            requireBytes(1)
            return bytes[offset++].toInt() and 0xFF
        }

        fun readU16(): Int {
            requireBytes(2)
            val value = ((bytes[offset].toInt() and 0xFF) shl 8) or
                (bytes[offset + 1].toInt() and 0xFF)
            offset += 2
            return value
        }

        fun readU32(): Long {
            requireBytes(4)
            val value = ((bytes[offset].toLong() and 0xFF) shl 24) or
                ((bytes[offset + 1].toLong() and 0xFF) shl 16) or
                ((bytes[offset + 2].toLong() and 0xFF) shl 8) or
                (bytes[offset + 3].toLong() and 0xFF)
            offset += 4
            return value
        }

        fun readI64(): Long {
            val high = readU32()
            val low = readU32()
            return (high shl 32) or low
        }

        fun readBytes(count: Int): ByteArray {
            requireBytes(count)
            val value = bytes.copyOfRange(offset, offset + count)
            offset += count
            return value
        }

        fun readStringU8(maxBytes: Int): String {
            val length = readU8()
            if (length > maxBytes) {
                fail(BackupFailure.INVALID_FIELD, "Text field exceeds maximum length")
            }
            return decodeUtf8(readBytes(length))
        }

        fun readStringU16(maxBytes: Int): String {
            val length = readU16()
            if (length > maxBytes) {
                fail(BackupFailure.INVALID_FIELD, "Text field exceeds maximum length")
            }
            return decodeUtf8(readBytes(length))
        }
    }
}
