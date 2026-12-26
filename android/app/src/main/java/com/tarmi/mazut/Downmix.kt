package com.tarmi.mazut

/**
 * Višekanalni zvuk (5.1 iz videa) → stereo. Uzeti samo prva dva kanala nije
 * dovoljno: glavni vokal je po pravilu u centralnom, pa bi nestao bez greške.
 */
class Downmix(channels: Int, mask: Int = 0) {

    /** Udeo svakog ulaznog kanala u levom, odnosno desnom. */
    val left = FloatArray(channels)
    val right = FloatArray(channels)

    init {
        // Kanali u baferu idu redom bitova maske (kao WAVE). Maska koja se ne
        // slaže sa brojem kanala ne govori ništa — tada uobičajen raspored.
        val m = if (Integer.bitCount(mask) == channels) mask else defaultMask(channels)
        var bits = m
        for (ch in 0 until channels) {
            val bit = Integer.lowestOneBit(bits)
            bits = bits and bit.inv()
            when {
                bit == FRONT_LEFT -> left[ch] = 1f
                bit == FRONT_RIGHT -> right[ch] = 1f
                bit == LFE -> {}   // dopuna basa koji je već u ostalima
                bit and LEFT_SIDE != 0 -> left[ch] = SIDE
                bit and RIGHT_SIDE != 0 -> right[ch] = SIDE
                else -> { left[ch] = SIDE; right[ch] = SIDE }   // centralni i nepoznati
            }
        }
    }

    companion object {
        private const val SIDE = 0.70710677f   // −3 dB, ITU-R BS.775

        // Vrednosti `AudioFormat.CHANNEL_OUT_*`.
        const val FRONT_LEFT = 0x4
        const val FRONT_RIGHT = 0x8
        const val CENTER = 0x10
        const val LFE = 0x20
        const val BACK_LEFT = 0x40
        const val BACK_RIGHT = 0x80
        const val BACK_CENTER = 0x400
        const val SIDE_LEFT = 0x800
        const val SIDE_RIGHT = 0x1000
        private const val LEFT_SIDE = BACK_LEFT or SIDE_LEFT or 0x100    // + levo od centra
        private const val RIGHT_SIDE = BACK_RIGHT or SIDE_RIGHT or 0x200

        private fun defaultMask(channels: Int): Int {
            val front = FRONT_LEFT or FRONT_RIGHT
            val back = BACK_LEFT or BACK_RIGHT
            return when (channels) {
                3 -> front or CENTER
                4 -> front or back
                5 -> front or CENTER or back
                6 -> front or CENTER or LFE or back
                7 -> front or CENTER or LFE or BACK_CENTER or SIDE_LEFT or SIDE_RIGHT
                8 -> front or CENTER or LFE or back or SIDE_LEFT or SIDE_RIGHT
                else -> front
            }
        }
    }
}
