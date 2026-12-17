package com.rustedwarfare.reforge.core.sim.checkpoint

import kotlin.random.Random

/** XORWOW with the seeded Kotlin stream's initial state and a six-word resume point. */
internal class SeatRandom private constructor(
    private val words: IntArray,
    private var weyl: Int,
) : Random() {
    constructor(seed: Long) : this(
        intArrayOf(seed.toInt(), (seed ushr 32).toInt(), 0, 0, seed.toInt().inv()),
        (seed.toInt() shl 10) xor (seed ushr 36).toInt(),
    ) {
        repeat(64) { nextInt() }
    }

    override fun nextInt(): Int {
        val tail = words[4]
        val mixed = words[0] xor (words[0] ushr 2)
        for (i in 0..3) words[i] = words[i + 1]
        words[4] = (tail xor (tail shl 4)) xor (mixed xor (mixed shl 1))
        weyl += 362437
        return words[4] + weyl
    }

    override fun nextBits(bitCount: Int): Int {
        require(bitCount in 0..32)
        val value = nextInt()
        return if (bitCount == 0) 0 else value ushr (32 - bitCount)
    }

    internal fun resumeFrom(saved: SeatRandom) {
        saved.words.copyInto(words)
        weyl = saved.weyl
    }

    fun writeTo(output: CheckpointWriter) {
        for (word in words) output.int(word)
        output.int(weyl)
    }

    companion object {
        fun readFrom(input: CheckpointReader): SeatRandom {
            val words = IntArray(5) { input.int() }
            require(words.any { it != 0 })
            return SeatRandom(words, input.int())
        }
    }
}
