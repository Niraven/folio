package dev.kiri.session

/** Equality, not ordering: control sequence numbers wrap. One latest request per connection. */
internal class WindowResponseGate {
    private var pending: Int? = null
    private var clientSeq = 0
    fun requested(seq: Int, originalSeq: Int = seq) { pending = seq; clientSeq = originalSeq }
    fun accept(seq: Int): Int? {
        if (pending != seq) return null
        pending = null
        return clientSeq
    }
    fun reset() { pending = null }
}