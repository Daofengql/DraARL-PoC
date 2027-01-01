package cn.silverdragon.draarl.poc.ui

/**
 * Pure Kotlin ISO/IEC 18004 QR Code encoder (Byte mode, ECC Level M, Versions 1-6).
 * Zero external dependencies so DraARL-PoC stays tiny on low-spec radios.
 */
data class QrMatrix(
    val version: Int,
    val size: Int,
    val modules: Array<BooleanArray>
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is QrMatrix) return false
        if (version != other.version || size != other.size) return false
        return modules.indices.all { r -> modules[r].contentEquals(other.modules[r]) }
    }

    override fun hashCode(): Int {
        var result = version
        result = 31 * result + size
        for (row in modules) result = 31 * result + row.contentHashCode()
        return result
    }
}

object QrCodeGenerator {
    private data class VersionSpec(
        val version: Int,
        val ecPerBlock: Int,
        val group1Blocks: Int,
        val group1Data: Int,
        val alignCenters: IntArray,
        val remainderBits: Int
    )

    private val VERSION_SPECS_M = arrayOf(
        VersionSpec(1, 10, 1, 16, intArrayOf(), 0),
        VersionSpec(2, 16, 1, 28, intArrayOf(6, 18), 7),
        VersionSpec(3, 26, 1, 44, intArrayOf(6, 22), 7),
        VersionSpec(4, 18, 2, 32, intArrayOf(6, 26), 7),
        VersionSpec(5, 24, 2, 43, intArrayOf(6, 30), 7),
        VersionSpec(6, 16, 4, 27, intArrayOf(6, 34), 7)
    )

    private val GF_EXP = IntArray(512)
    private val GF_LOG = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            GF_EXP[i] = x
            GF_LOG[x] = i
            x = x shl 1
            if ((x and 0x100) != 0) x = x xor 0x11d
        }
        for (i in 255 until 512) {
            GF_EXP[i] = GF_EXP[i - 255]
        }
    }

    fun encode(text: String): QrMatrix {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val spec = selectSpec(bytes.size)
        val data = buildDataCodewords(bytes, spec)
        val stream = interleaveWithEc(data, spec)
        val totalBits = stream.size * 8 + spec.remainderBits

        val size = 17 + 4 * spec.version
        val base = Array(size) { BooleanArray(size) }
        val isFunc = Array(size) { BooleanArray(size) }
        populateFunctionPatterns(base, isFunc, spec)

        var bitIdx = 0
        var upward = true
        var right = size - 1
        while (right >= 1) {
            if (right == 6) right = 5
            for (step in 0 until size) {
                val r = if (upward) size - 1 - step else step
                for (colOff in 0..1) {
                    val c = right - colOff
                    if (isFunc[r][c]) continue
                    var dark = false
                    if (bitIdx < stream.size * 8) {
                        val b = stream[bitIdx ushr 3].toInt() and 0xff
                        dark = ((b ushr (7 - (bitIdx and 7))) and 1) == 1
                    }
                    if (bitIdx < totalBits) bitIdx++
                    base[r][c] = dark
                }
            }
            upward = !upward
            right -= 2
        }

        var bestPenalty = Int.MAX_VALUE
        var bestModules = base
        for (mask in 0..7) {
            val candidate = Array(size) { r -> base[r].copyOf() }
            for (r in 0 until size) {
                for (c in 0 until size) {
                    if (!isFunc[r][c] && maskBit(mask, r, c)) {
                        candidate[r][c] = !candidate[r][c]
                    }
                }
            }
            drawFormatBits(candidate, mask)
            val p = scorePenalty(candidate)
            if (p < bestPenalty) {
                bestPenalty = p
                bestModules = candidate
            }
        }
        return QrMatrix(spec.version, size, bestModules)
    }

    private fun selectSpec(byteLen: Int): VersionSpec {
        for (spec in VERSION_SPECS_M) {
            val totalData = spec.group1Blocks * spec.group1Data
            val maxBytes = (totalData * 8 - 4 - 8) / 8
            if (byteLen <= maxBytes) return spec
        }
        throw IllegalArgumentException("QR payload too long ($byteLen bytes) for versions 1-6 level M")
    }

    private fun gfMul(a: Int, b: Int): Int {
        if (a == 0 || b == 0) return 0
        return GF_EXP[GF_LOG[a] + GF_LOG[b]]
    }

    private fun polyMul(a: IntArray, b: IntArray): IntArray {
        val res = IntArray(a.size + b.size - 1)
        for (i in a.indices) {
            for (j in b.indices) {
                res[i + j] = res[i + j] xor gfMul(a[i], b[j])
            }
        }
        return res
    }

    private fun rsRemainder(data: ByteArray, ecCount: Int): ByteArray {
        var gen = intArrayOf(1)
        for (i in 0 until ecCount) {
            gen = polyMul(gen, intArrayOf(1, GF_EXP[i]))
        }
        val rem = IntArray(ecCount)
        for (db in data) {
            val factor = (db.toInt() and 0xff) xor rem[0]
            System.arraycopy(rem, 1, rem, 0, ecCount - 1)
            rem[ecCount - 1] = 0
            if (factor != 0) {
                for (j in 0 until ecCount) {
                    rem[j] = rem[j] xor gfMul(gen[j + 1], factor)
                }
            }
        }
        return ByteArray(ecCount) { i -> rem[i].toByte() }
    }

    private fun buildDataCodewords(bytes: ByteArray, spec: VersionSpec): ByteArray {
        val totalData = spec.group1Blocks * spec.group1Data
        val bits = ArrayList<Int>(totalData * 8)
        fun pushBits(value: Int, len: Int) {
            for (i in len - 1 downTo 0) bits.add((value ushr i) and 1)
        }
        pushBits(0b0100, 4)
        pushBits(bytes.size, 8)
        for (b in bytes) pushBits(b.toInt() and 0xff, 8)

        val maxBits = totalData * 8
        val term = minOf(4, maxBits - bits.size)
        repeat(term) { bits.add(0) }
        while (bits.size % 8 != 0) bits.add(0)

        val out = ByteArray(totalData)
        val byteCount = bits.size / 8
        for (i in 0 until byteCount) {
            var v = 0
            for (b in 0..7) v = (v shl 1) or bits[i * 8 + b]
            out[i] = v.toByte()
        }
        val pads = intArrayOf(0xec, 0x11)
        for (i in byteCount until totalData) {
            out[i] = pads[(i - byteCount) and 1].toByte()
        }
        return out
    }

    private fun interleaveWithEc(data: ByteArray, spec: VersionSpec): ByteArray {
        val dataBlocks = ArrayList<ByteArray>(spec.group1Blocks)
        val ecBlocks = ArrayList<ByteArray>(spec.group1Blocks)
        var offset = 0
        for (i in 0 until spec.group1Blocks) {
            val blk = data.copyOfRange(offset, offset + spec.group1Data)
            offset += spec.group1Data
            dataBlocks.add(blk)
            ecBlocks.add(rsRemainder(blk, spec.ecPerBlock))
        }
        val totalData = spec.group1Blocks * spec.group1Data
        val out = ByteArray(totalData + spec.group1Blocks * spec.ecPerBlock)
        var pos = 0
        for (col in 0 until spec.group1Data) {
            for (blk in dataBlocks) out[pos++] = blk[col]
        }
        for (col in 0 until spec.ecPerBlock) {
            for (blk in ecBlocks) out[pos++] = blk[col]
        }
        return out
    }

    private fun populateFunctionPatterns(modules: Array<BooleanArray>, isFunc: Array<BooleanArray>, spec: VersionSpec) {
        val size = modules.size
        fun setFunc(r: Int, c: Int, dark: Boolean) {
            if (r in 0 until size && c in 0 until size) {
                modules[r][c] = dark
                isFunc[r][c] = true
            }
        }
        fun drawFinder(top: Int, left: Int) {
            for (dy in -1..7) {
                for (dx in -1..7) {
                    val r = top + dy
                    val c = left + dx
                    if (r !in 0 until size || c !in 0 until size) continue
                    val inOuter = dy in 0..6 && dx in 0..6
                    val inBorder = inOuter && (dy == 0 || dy == 6 || dx == 0 || dx == 6)
                    val inCenter = dy in 2..4 && dx in 2..4
                    setFunc(r, c, inBorder || inCenter)
                }
            }
        }
        drawFinder(0, 0)
        drawFinder(0, size - 7)
        drawFinder(size - 7, 0)

        for (i in 8 until size - 8) {
            setFunc(6, i, i % 2 == 0)
            setFunc(i, 6, i % 2 == 0)
        }

        val centers = spec.alignCenters
        for (cy in centers) {
            for (cx in centers) {
                val overlapsTL = cy == 6 && cx == 6
                val overlapsTR = cy == 6 && cx == centers.last()
                val overlapsBL = cy == centers.last() && cx == 6
                if (overlapsTL || overlapsTR || overlapsBL) continue
                for (dy in -2..2) {
                    for (dx in -2..2) {
                        val dist = maxOf(kotlin.math.abs(dy), kotlin.math.abs(dx))
                        setFunc(cy + dy, cx + dx, dist != 1)
                    }
                }
            }
        }

        for (i in 0..5) setFunc(8, i, false)
        setFunc(8, 7, false)
        setFunc(8, 8, false)
        setFunc(7, 8, false)
        for (i in 0..5) setFunc(i, 8, false)
        for (i in 0..7) setFunc(8, size - 1 - i, false)
        for (i in 0..6) setFunc(size - 1 - i, 8, false)
        setFunc(4 * spec.version + 9, 8, true)
    }

    private fun computeFormatBits(mask: Int): Int {
        val data = mask and 0b111 // ECC M = 00
        var rem = data shl 10
        for (i in 14 downTo 10) {
            if ((rem and (1 shl i)) != 0) rem = rem xor (0x537 shl (i - 10))
        }
        return ((data shl 10) or rem) xor 0x5412
    }

    private fun drawFormatBits(modules: Array<BooleanArray>, mask: Int) {
        val size = modules.size
        val bits = computeFormatBits(mask)
        for (i in 0..5) modules[8][i] = ((bits ushr (14 - i)) and 1) == 1
        modules[8][7] = ((bits ushr 8) and 1) == 1
        modules[8][8] = ((bits ushr 7) and 1) == 1
        modules[7][8] = ((bits ushr 6) and 1) == 1
        for (i in 9..14) modules[14 - i][8] = ((bits ushr (14 - i)) and 1) == 1

        for (i in 0..6) modules[size - 1 - i][8] = ((bits ushr (14 - i)) and 1) == 1
        for (i in 7..14) modules[8][size - 15 + i] = ((bits ushr (14 - i)) and 1) == 1
    }

    private fun maskBit(mask: Int, r: Int, c: Int): Boolean = when (mask) {
        0 -> (r + c) % 2 == 0
        1 -> r % 2 == 0
        2 -> c % 3 == 0
        3 -> (r + c) % 3 == 0
        4 -> ((r / 2) + (c / 3)) % 2 == 0
        5 -> ((r * c) % 2) + ((r * c) % 3) == 0
        6 -> (((r * c) % 2) + ((r * c) % 3)) % 2 == 0
        7 -> (((r + c) % 2) + ((r * c) % 3)) % 2 == 0
        else -> false
    }

    private fun scorePenalty(modules: Array<BooleanArray>): Int {
        val n = modules.size
        var penalty = 0
        for (i in 0 until n) {
            var runR = 1
            var runC = 1
            for (j in 1 until n) {
                if (modules[i][j] == modules[i][j - 1]) {
                    runR++
                } else {
                    if (runR >= 5) penalty += 3 + (runR - 5)
                    runR = 1
                }
                if (modules[j][i] == modules[j - 1][i]) {
                    runC++
                } else {
                    if (runC >= 5) penalty += 3 + (runC - 5)
                    runC = 1
                }
            }
            if (runR >= 5) penalty += 3 + (runR - 5)
            if (runC >= 5) penalty += 3 + (runC - 5)
        }
        for (r in 0 until n - 1) {
            for (c in 0 until n - 1) {
                val v = modules[r][c]
                if (modules[r][c + 1] == v && modules[r + 1][c] == v && modules[r + 1][c + 1] == v) {
                    penalty += 3
                }
            }
        }
        val p1 = booleanArrayOf(true, false, true, true, true, false, true, false, false, false, false)
        val p2 = booleanArrayOf(false, false, false, false, true, false, true, true, true, false, true)
        for (i in 0 until n) {
            for (j in 0..n - 11) {
                var r1 = true
                var r2 = true
                var c1 = true
                var c2 = true
                for (k in 0 until 11) {
                    val rv = modules[i][j + k]
                    if (rv != p1[k]) r1 = false
                    if (rv != p2[k]) r2 = false
                    val cv = modules[j + k][i]
                    if (cv != p1[k]) c1 = false
                    if (cv != p2[k]) c2 = false
                }
                if (r1 || r2) penalty += 40
                if (c1 || c2) penalty += 40
            }
        }
        var dark = 0
        for (r in 0 until n) for (c in 0 until n) if (modules[r][c]) dark++
        val pct = (dark * 100.0) / (n * n)
        penalty += (kotlin.math.abs(pct - 50.0) / 5.0).toInt() * 10
        return penalty
    }
}
