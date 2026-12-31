package dev.kiri.protocol

data class VideoFrame(
    val bytes: ByteArray,
    val rev: Int,
    val seq: Int,
    val timestampUs: Long,
    val flags: Int,
    val recovered: Boolean
) {
    val keyframe get() = flags and MediaFlags.KEYFRAME != 0
    val hevc get() = flags and MediaFlags.HEVC != 0
}

/** One UDP reader per connection. Swift increments sequence across layout changes. */
class VideoAssembler {
    private class StripeParity(
        val groupStart: Int,
        val groupCount: Int,
        val origLen: Int,
        val stride: Int,
        val payload: ByteArray
    )

    private class Bucket {
        var seq = 0
        var layoutRev = 0
        var sliceCount = 0
        var flags = 0
        var timestampUs = 0L
        var stride = 0
        var receivedCount = 0
        var missingIdxSum = 0
        var totalSliceBytes = 0
        var parity: ByteArray? = null
        var hadStripeRecovery = false
        val stripeParities = HashMap<Int, StripeParity>()
        var slices: Array<ByteArray?> = arrayOfNulls(INITIAL_SLICE_CAPACITY)

        fun init(packet: MediaPacket) {
            val count = packet.sliceCount
            if (slices.size < count) {
                var newCap = slices.size
                while (newCap < count) newCap = newCap shl 1
                slices = arrayOfNulls(minOf(newCap, KiriFec.MAX_SLICES))
            }
            seq = packet.frameSeq
            layoutRev = packet.layoutRev
            sliceCount = count
            flags = packet.flags
            timestampUs = packet.timestampUs
            stride = 0
            receivedCount = 0
            missingIdxSum = count * (count - 1) / 2
            totalSliceBytes = 0
            parity = null
            hadStripeRecovery = false
            stripeParities.clear()
        }

        fun clear() {
            val count = sliceCount
            if (slices.size > MAX_RETAINED_SLICE_CAPACITY) {
                slices = arrayOfNulls(INITIAL_SLICE_CAPACITY)
            } else if (count > 0) {
                slices.fill(null, 0, count)
            }
            parity = null
            hadStripeRecovery = false
            stripeParities.clear()
            sliceCount = 0
            stride = 0
            receivedCount = 0
            missingIdxSum = 0
            totalSliceBytes = 0
        }
    }

    private val buckets = Array(MAX_PENDING) { Bucket() }
    private var activeCount = 0
    private var hasDelivered = false
    private var deliveredSeq = 0
    private var deliveredLayoutRev = -1
    // Delayed parity and duplicates must not wake a rendered, static desktop.
    var framesStarted = 0L
        private set
    var lost = 0
        private set

    fun accept(packet: MediaPacket): VideoFrame? {
        val seq = packet.frameSeq
        if (hasDelivered && packet.layoutRev < deliveredLayoutRev) return null
        if (hasDelivered && packet.layoutRev > deliveredLayoutRev) {
            for (i in 0 until activeCount) buckets[i].clear()
            activeCount = 0
            hasDelivered = false
        }
        // Signed difference also handles Swift's wrapping UInt32 sequence.
        if (hasDelivered && seq - deliveredSeq <= 0) return null
        val count = packet.sliceCount
        val idx = packet.sliceIdx
        val payload = packet.payload
        val size = payload.size
        val mtu = KiriWire.MAX_UDP_SLICE_PAYLOAD
        if (count !in 1..KiriFec.MAX_SLICES) return null
        when (packet.kind) {
            MediaKind.VIDEO_SLICE -> if (idx !in 0 until count || size !in 1..mtu ||
                (idx < count - 1 && !KiriFec.validStride(size))) return null
            MediaKind.VIDEO_FEC_PARITY -> {
                if (count < 2) return null
                if (idx == count) {
                    if (!KiriFec.validStride(size - 4)) return null
                } else if (idx > count) {
                    if (size < 8) return null
                    val stripeStride = size - 8
                    if (!KiriFec.validStride(stripeStride)) return null
                    val origLen = readIntBE(payload, 0)
                    val tailLong = origLen.toLong() - (count - 1).toLong() * stripeStride
                    if (tailLong !in 1L..stripeStride.toLong()) return null
                    val groupStart = readUShortBE(payload, 4)
                    val groupCount = readUShortBE(payload, 6)
                    if (groupStart !in 0 until count || groupCount !in 2..32 || groupStart + groupCount > count) return null
                } else {
                    return null
                }
            }
            else -> return null
        }

        var slot = -1
        for (i in 0 until activeCount) {
            if (buckets[i].seq == seq) {
                slot = i
                break
            }
        }
        val bucket = if (slot >= 0) {
            buckets[slot]
        } else {
            framesStarted++
            if (activeCount == MAX_PENDING) {
                var minIdx = 0
                for (i in 1 until MAX_PENDING) {
                    if (buckets[i].seq - buckets[minIdx].seq < 0) minIdx = i
                }
                val evicted = buckets[minIdx]
                evicted.clear()
                for (i in minIdx until MAX_PENDING - 1) {
                    buckets[i] = buckets[i + 1]
                }
                buckets[MAX_PENDING - 1] = evicted
                activeCount = MAX_PENDING - 1
                lost++
            }
            slot = activeCount++
            buckets[slot].also { it.init(packet) }
        }
        if (bucket.layoutRev != packet.layoutRev || bucket.sliceCount != count ||
            bucket.flags != packet.flags || bucket.timestampUs != packet.timestampUs) return null
        val stride = when {
            idx > count -> size - 8
            idx == count -> size - 4
            idx == count - 1 -> 0
            else -> size
        }
        if (stride != 0) {
            if (bucket.stride != 0 && bucket.stride != stride) return null
            val tailSlice = bucket.slices[count - 1]
            if (tailSlice != null && tailSlice.size > stride) return null
            bucket.stride = stride
        } else if (bucket.stride != 0 && size > bucket.stride) return null

        if (idx > count) {
            val g = idx - count - 1
            if (!bucket.stripeParities.containsKey(g)) {
                val sp = StripeParity(
                    groupStart = readUShortBE(payload, 4),
                    groupCount = readUShortBE(payload, 6),
                    origLen = readIntBE(payload, 0),
                    stride = size - 8,
                    payload = payload
                )
                if (!tryRecoverStripe(bucket, sp)) {
                    bucket.stripeParities[g] = sp
                }
            }
        } else if (idx == count) {
            bucket.parity = payload
        } else {
            val prev = bucket.slices[idx]
            if (prev == null) {
                bucket.receivedCount++
                bucket.missingIdxSum -= idx
                bucket.totalSliceBytes += size
            } else {
                bucket.totalSliceBytes += size - prev.size
            }
            bucket.slices[idx] = payload
            if (bucket.stripeParities.isNotEmpty() && bucket.receivedCount < count) {
                val it = bucket.stripeParities.values.iterator()
                while (it.hasNext()) {
                    val sp = it.next()
                    if (idx >= sp.groupStart && idx < sp.groupStart + sp.groupCount) {
                        if (tryRecoverStripe(bucket, sp)) {
                            it.remove()
                        }
                    }
                }
            }
        }

        val received = bucket.receivedCount
        val bytes = when {
            received == count -> KiriFec.reassembleCompleteArray(bucket.slices, count, bucket.totalSliceBytes)
            received == count - 1 -> {
                val parity = bucket.parity ?: return null
                KiriFec.reassembleRecoveredArray(bucket.slices, bucket.missingIdxSum, parity, count) ?: return null
            }
            else -> return null
        }

        val recovered = received < count || bucket.hadStripeRecovery
        bucket.clear()
        var writeIdx = 0
        for (i in 0 until activeCount) {
            if (i == slot) continue
            val b = buckets[i]
            if (seq - b.seq > 0) {
                b.clear()
                lost++
            } else {
                if (writeIdx != i) {
                    buckets[i] = buckets[writeIdx]
                    buckets[writeIdx] = b
                }
                writeIdx++
            }
        }
        activeCount = writeIdx
        hasDelivered = true
        deliveredSeq = seq
        deliveredLayoutRev = packet.layoutRev
        return VideoFrame(bytes, packet.layoutRev, seq, packet.timestampUs, packet.flags, recovered)
    }

    private fun tryRecoverStripe(bucket: Bucket, sp: StripeParity): Boolean {
        val count = bucket.sliceCount
        val start = sp.groupStart
        val end = start + sp.groupCount
        val stride = sp.stride
        val tailLong = sp.origLen.toLong() - (count - 1).toLong() * stride
        if (tailLong !in 1L..stride.toLong()) return false
        val tail = tailLong.toInt()

        var missingIdx = -1
        var missingCount = 0
        for (i in start until end) {
            if (bucket.slices[i] == null) {
                missingIdx = i
                missingCount++
                if (missingCount > 1) return false
            }
        }
        if (missingCount == 0) return true

        for (i in start until end) {
            if (i == missingIdx) continue
            val data = bucket.slices[i] ?: return false
            val expected = if (i == count - 1) tail else stride
            if (data.size != expected) return false
        }
        val expectedMissingLen = if (missingIdx == count - 1) tail else stride
        if (expectedMissingLen !in 1..stride) return false

        val recovered = ByteArray(expectedMissingLen)
        System.arraycopy(sp.payload, 8, recovered, 0, expectedMissingLen)
        for (i in start until end) {
            if (i == missingIdx) continue
            val data = bucket.slices[i]!!
            val lim = minOf(data.size, expectedMissingLen)
            for (j in 0 until lim) {
                recovered[j] = (recovered[j].toInt() xor data[j].toInt()).toByte()
            }
        }
        bucket.slices[missingIdx] = recovered
        bucket.receivedCount++
        bucket.missingIdxSum -= missingIdx
        bucket.totalSliceBytes += expectedMissingLen
        bucket.hadStripeRecovery = true
        return true
    }

    private companion object {
        const val MAX_PENDING = 4
        const val INITIAL_SLICE_CAPACITY = 64
        const val MAX_RETAINED_SLICE_CAPACITY = 512
    }
}