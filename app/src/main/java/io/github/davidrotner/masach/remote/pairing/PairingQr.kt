package io.github.davidrotner.masach.remote.pairing

/**
 * Pairing QR: the fixed pair URL with the one-time code in the fragment.
 * The fragment never reaches the server or its logs; the phone page reads it,
 * removes it from history and starts pairing, so the owner only confirms.
 */
fun pairingQrUrl(fixedUrl: String, code: String): String? {
    if (!Regex("^[0-9]{8}$").matches(code)) return null
    if (!fixedUrl.startsWith("https://") || fixedUrl.contains('#') || fixedUrl.contains('?')) return null
    return "$fixedUrl#c=$code"
}

/**
 * Minimal QR encoder (byte mode, error correction M, versions 1-10, auto mask).
 * Returns a square module matrix (true = dark), without the quiet zone.
 */
object QrEncoder {
    private val ECC_PER_BLOCK = intArrayOf(10, 16, 26, 18, 24, 16, 18, 22, 22, 26)
    private val NUM_BLOCKS = intArrayOf(1, 1, 1, 2, 2, 4, 4, 4, 5, 5)

    fun encode(text: String): Array<BooleanArray> {
        val data = text.toByteArray(Charsets.ISO_8859_1).takeIf { String(it, Charsets.ISO_8859_1) == text }
            ?: text.toByteArray(Charsets.UTF_8)
        var version = 1
        while (version <= 10) {
            val capBits = dataCodewords(version) * 8
            val need = 4 + (if (version < 10) 8 else 16) + data.size * 8
            if (need <= capBits) break
            version++
        }
        require(version <= 10) { "too long for QR" }
        val bits = ArrayList<Boolean>()
        fun put(v: Int, n: Int) { for (i in n - 1 downTo 0) bits.add((v ushr i) and 1 == 1) }
        put(4, 4)
        put(data.size, if (version < 10) 8 else 16)
        data.forEach { put(it.toInt() and 0xFF, 8) }
        val capBits = dataCodewords(version) * 8
        put(0, minOf(4, capBits - bits.size))
        put(0, (8 - bits.size % 8) % 8)
        var pad = 0xEC
        while (bits.size < capBits) { put(pad, 8); pad = pad xor 0xEC xor 0x11 }
        val codewords = IntArray(bits.size / 8) { i -> (0 until 8).fold(0) { a, b -> (a shl 1) or (if (bits[i * 8 + b]) 1 else 0) } }
        val all = interleave(version, codewords)
        return place(version, all)
    }

    private fun rawModules(v: Int): Int {
        var r = (16 * v + 128) * v + 64
        if (v >= 2) { val n = v / 7 + 2; r -= (25 * n - 10) * n - 55; if (v >= 7) r -= 36 }
        return r
    }

    private fun dataCodewords(v: Int) = rawModules(v) / 8 - ECC_PER_BLOCK[v - 1] * NUM_BLOCKS[v - 1]

    private fun interleave(v: Int, data: IntArray): IntArray {
        val nb = NUM_BLOCKS[v - 1]; val ecl = ECC_PER_BLOCK[v - 1]
        val raw = rawModules(v) / 8
        val shortLen = raw / nb; val numShort = nb - raw % nb
        val gen = generator(ecl)
        val blocks = ArrayList<IntArray>(); val eccs = ArrayList<IntArray>()
        var k = 0
        for (i in 0 until nb) {
            val len = shortLen - ecl + (if (i < numShort) 0 else 1)
            val d = data.copyOfRange(k, k + len); k += len
            blocks.add(d); eccs.add(remainder(d, gen))
        }
        val out = ArrayList<Int>()
        for (i in 0 until blocks.maxOf { it.size }) blocks.forEach { if (i < it.size) out.add(it[i]) }
        for (i in 0 until ecl) eccs.forEach { out.add(it[i]) }
        return out.toIntArray()
    }

    private fun mul(x: Int, y: Int): Int {
        var z = 0
        for (i in 7 downTo 0) { z = (z shl 1) xor ((z ushr 7) * 0x11D); z = z xor (((y ushr i) and 1) * x) }
        return z
    }

    private fun generator(degree: Int): IntArray {
        val r = IntArray(degree); r[degree - 1] = 1
        var root = 1
        repeat(degree) {
            for (j in 0 until degree) { r[j] = mul(r[j], root); if (j + 1 < degree) r[j] = r[j] xor r[j + 1] }
            root = mul(root, 0x02)
        }
        return r
    }

    private fun remainder(data: IntArray, gen: IntArray): IntArray {
        val r = IntArray(gen.size)
        for (b in data) {
            val f = b xor r[0]
            System.arraycopy(r, 1, r, 0, r.size - 1); r[r.size - 1] = 0
            for (i in r.indices) r[i] = r[i] xor mul(gen[i], f)
        }
        return r
    }

    private fun place(v: Int, cw: IntArray): Array<BooleanArray> {
        val size = v * 4 + 17
        val m = Array(size) { BooleanArray(size) }
        val fn = Array(size) { BooleanArray(size) }
        fun set(x: Int, y: Int, d: Boolean) { m[y][x] = d; fn[y][x] = true }
        for (i in 0 until size) { set(6, i, i % 2 == 0); set(i, 6, i % 2 == 0) }
        fun finder(cx: Int, cy: Int) {
            for (dy in -4..4) for (dx in -4..4) {
                val x = cx + dx; val y = cy + dy
                if (x in 0 until size && y in 0 until size) {
                    val d = maxOf(Math.abs(dx), Math.abs(dy)); set(x, y, d != 2 && d != 4)
                }
            }
        }
        finder(3, 3); finder(size - 4, 3); finder(3, size - 4)
        if (v > 1) {
            val n = v / 7 + 2
            val step = (v * 4 + n * 2 + 1) / (n * 2 - 2) * 2
            val pos = IntArray(n); pos[0] = 6
            for (i in n - 1 downTo 1) pos[i] = size - 7 - (n - 1 - i) * step
            for (i in 0 until n) for (j in 0 until n) {
                if ((i == 0 && j == 0) || (i == 0 && j == n - 1) || (i == n - 1 && j == 0)) continue
                for (dy in -2..2) for (dx in -2..2) set(pos[i] + dx, pos[j] + dy, maxOf(Math.abs(dx), Math.abs(dy)) != 1)
            }
        }
        format(m, fn, size, 0)
        if (v >= 7) {
            var rem = v
            repeat(12) { rem = (rem shl 1) xor ((rem ushr 11) * 0x1F25) }
            val bits = (v shl 12) or rem
            for (i in 0 until 18) {
                val bit = (bits ushr i) and 1 == 1
                val a = size - 11 + i % 3; val b = i / 3
                set(a, b, bit); set(b, a, bit)
            }
        }
        var i = 0
        var right = size - 1
        while (right >= 1) {
            if (right == 6) right = 5
            for (vert in 0 until size) for (j in 0..1) {
                val x = right - j
                val upward = ((right + 1) and 2) == 0
                val y = if (upward) size - 1 - vert else vert
                if (!fn[y][x] && i < cw.size * 8) {
                    m[y][x] = (cw[i ushr 3] ushr (7 - (i and 7))) and 1 == 1; i++
                }
            }
            right -= 2
        }
        var best = 0; var bestScore = Int.MAX_VALUE
        for (mask in 0..7) {
            applyMask(m, fn, mask); format(m, fn, size, mask)
            val s = penalty(m)
            if (s < bestScore) { bestScore = s; best = mask }
            applyMask(m, fn, mask)
        }
        applyMask(m, fn, best); format(m, fn, size, best)
        return m
    }

    private fun applyMask(m: Array<BooleanArray>, fn: Array<BooleanArray>, mask: Int) {
        for (y in m.indices) for (x in m.indices) {
            if (fn[y][x]) continue
            val inv = when (mask) {
                0 -> (x + y) % 2 == 0
                1 -> y % 2 == 0
                2 -> x % 3 == 0
                3 -> (x + y) % 3 == 0
                4 -> (x / 3 + y / 2) % 2 == 0
                5 -> x * y % 2 + x * y % 3 == 0
                6 -> (x * y % 2 + x * y % 3) % 2 == 0
                else -> ((x + y) % 2 + x * y % 3) % 2 == 0
            }
            if (inv) m[y][x] = !m[y][x]
        }
    }

    private fun format(m: Array<BooleanArray>, fn: Array<BooleanArray>, size: Int, mask: Int) {
        val data = (0 shl 3) or mask // ECC level M = 0b00
        var rem = data
        repeat(10) { rem = (rem shl 1) xor ((rem ushr 9) * 0x537) }
        val bits = ((data shl 10) or rem) xor 0x5412
        fun set(x: Int, y: Int, d: Boolean) { m[y][x] = d; fn[y][x] = true }
        fun b(i: Int) = (bits ushr i) and 1 == 1
        for (i in 0..5) set(8, i, b(i))
        set(8, 7, b(6)); set(8, 8, b(7)); set(7, 8, b(8))
        for (i in 9 until 15) set(14 - i, 8, b(i))
        for (i in 0 until 8) set(size - 1 - i, 8, b(i))
        for (i in 8 until 15) set(8, size - 15 + i, b(i))
        set(8, size - 8, true)
    }

    private fun penalty(m: Array<BooleanArray>): Int {
        val n = m.size
        var score = 0
        for (pass in 0..1) for (a in 0 until n) {
            var run = 1
            for (b in 1 until n) {
                val cur = if (pass == 0) m[a][b] else m[b][a]
                val prev = if (pass == 0) m[a][b - 1] else m[b - 1][a]
                if (cur == prev) { run++; if (run == 5) score += 3 else if (run > 5) score++ } else run = 1
            }
        }
        for (y in 0 until n - 1) for (x in 0 until n - 1) {
            val c = m[y][x]
            if (c == m[y][x + 1] && c == m[y + 1][x] && c == m[y + 1][x + 1]) score += 3
        }
        val pat = booleanArrayOf(true, false, true, true, true, false, true)
        for (pass in 0..1) for (a in 0 until n) for (b in 0..n - 7) {
            var hit = true
            for (k in 0 until 7) { val c = if (pass == 0) m[a][b + k] else m[b + k][a]; if (c != pat[k]) { hit = false; break } }
            if (hit) score += 40
        }
        val dark = m.sumOf { r -> r.count { it } }
        score += Math.abs(dark * 20 - n * n * 10) / (n * n) * 10
        return score
    }
}
