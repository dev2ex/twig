package com.twig.app.index

import java.util.BitSet

/** Sparse pages keep directory scan flags compact even after IDs develop large gaps. */
internal class DirectoryIds : Iterable<Long> {
    private val pages = HashMap<Long, BitSet>()
    fun add(id: Long): Boolean {
        require(id >= 0)
        val bits = pages.getOrPut(id ushr 12) { BitSet() }
        val offset = (id and 4095).toInt()
        val fresh = !bits[offset]
        bits.set(offset)
        return fresh
    }
    operator fun contains(id: Long) = pages[id ushr 12]?.get((id and 4095).toInt()) == true
    fun remove(id: Long) { pages[id ushr 12]?.let { it.clear((id and 4095).toInt()); if (it.isEmpty) pages.remove(id ushr 12) } }
    override fun iterator(): Iterator<Long> = sequence {
        for ((page, bits) in pages) {
            var offset = bits.nextSetBit(0)
            while (offset >= 0) {
                yield((page shl 12) + offset)
                offset = bits.nextSetBit(offset + 1)
            }
        }
    }.iterator()
}
