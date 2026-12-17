package io.github.davidrotner.masach.update.runtime

import android.content.Context
import io.github.davidrotner.masach.update.verification.UpdateTrustAnchor
import java.io.InputStream
import java.util.Base64

/**
 * Loads the owner-approved update metadata trust anchor from a dedicated,
 * non-secret packaged asset.
 *
 * Asset path: [ASSET_PATH] (`assets/update/metadata-trust-anchor.txt`).
 * Expected exact ASCII content (two lines, either order):
 *
 * ```
 * keyId=<approved key id>
 * spkiDerBase64=<Base64 of the approved RSA public key X.509 SPKI DER>
 * ```
 *
 * There is deliberately no fallback/default key in code. A missing, malformed,
 * weak or non-RSA anchor returns null; the update engine then fails closed
 * (`trustAnchorConfigured=false`) with no network check, download or install.
 */
object UpdateRuntimeTrustAnchor {
    const val ASSET_PATH = "update/metadata-trust-anchor.txt"
    const val MAX_CONFIG_BYTES = 8 * 1024

    private const val KEY_ID = "keyId"
    private const val SPKI_DER_BASE64 = "spkiDerBase64"

    fun load(context: Context): UpdateTrustAnchor? {
        return try {
            val assets = context.applicationContext.assets
            assets.open(ASSET_PATH).use { input ->
                val bytes = readBounded(input) ?: return null
                parse(bytes)
            }
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }
    }

    /**
     * Parses and validates the dedicated anchor asset bytes. Returns null on
     * any unknown, duplicate, missing, non-ASCII or invalid field.
     */
    fun parse(bytes: ByteArray): UpdateTrustAnchor? {
        if (bytes.isEmpty() || bytes.size > MAX_CONFIG_BYTES) return null
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            val allowed = value in 0x20..0x7E || value == '\n'.code || value == '\r'.code
            if (!allowed) return null
        }
        val lines = String(bytes, Charsets.US_ASCII).split('\n').map { line ->
            if (line.endsWith('\r')) line.dropLast(1) else line
        }
        var lineCount = lines.size
        if (lineCount > 0 && lines[lineCount - 1].isEmpty()) lineCount--
        if (lineCount != 2) return null

        val values = HashMap<String, String>(2)
        for (index in 0 until lineCount) {
            val line = lines[index]
            if (line.isEmpty()) return null
            val separator = line.indexOf('=')
            if (separator <= 0 || separator == line.length - 1) return null
            val key = line.substring(0, separator)
            val value = line.substring(separator + 1)
            if (key != KEY_ID && key != SPKI_DER_BASE64) return null
            if (value.any { it == ' ' || it == '\t' }) return null
            if (values.containsKey(key)) return null
            values[key] = value
        }

        val keyId = values[KEY_ID] ?: return null
        val encodedSpki = values[SPKI_DER_BASE64] ?: return null
        val spkiDer = try {
            Base64.getDecoder().decode(encodedSpki)
        } catch (_: IllegalArgumentException) {
            null
        } ?: return null
        if (spkiDer.isEmpty() || spkiDer.size > UpdateTrustAnchor.MAX_SPKI_DER_BYTES) {
            return null
        }
        return UpdateTrustAnchor.fromSpkiDer(keyId, spkiDer)
    }

    private fun readBounded(input: InputStream): ByteArray? {
        val buffer = ByteArray(1024)
        val output = java.io.ByteArrayOutputStream()
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            if (count == 0) continue
            if (output.size() + count > MAX_CONFIG_BYTES) return null
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }
}
