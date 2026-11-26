package com.getaktar.jetbrains.core

object Hex {
    private const val DIGITS = "0123456789abcdef"

    /** Lowercase hex, like `bytesToHex` in the TypeScript apps. */
    fun encode(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xff
            out.append(DIGITS[v shr 4]).append(DIGITS[v and 0x0f])
        }
        return out.toString()
    }
}
