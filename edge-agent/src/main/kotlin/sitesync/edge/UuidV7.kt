package sitesync.edge

import java.security.SecureRandom
import java.time.Instant
import java.util.UUID

/** RFC 9562 UUID version 7: a 48-bit Unix-millisecond timestamp followed by random bits, so IDs sort by time. */
object UuidV7 {
    private val random = SecureRandom()

    fun generate(at: Instant): UUID {
        val millis = at.toEpochMilli()
        val mostSig = (millis shl 16) or (0x7L shl 12) or random.nextInt(1 shl 12).toLong()
        val leastSig = (random.nextLong() and 0x3FFF_FFFF_FFFF_FFFFL) or Long.MIN_VALUE // variant 0b10
        return UUID(mostSig, leastSig)
    }
}
