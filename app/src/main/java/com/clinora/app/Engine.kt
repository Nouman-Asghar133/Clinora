package com.clinora.app

fun interface TokenListener { fun onText(bytes: ByteArray) }

class Img(val rgb: ByteArray, val w: Int, val h: Int)

object Engine {
    init { System.loadLibrary("clinora") }
    /** The mmproj is only remembered here. It is loaded when the first image arrives. */
    external fun load(fd: Int, mmproj: String, contextSize: Int): Boolean
    external fun stop()
    /** Debug builds only: limits the answer length so tests cannot run for hours. */
    external fun setMaxNew(n: Int)
    /** Each \u0001 in the prompt marks where the next image goes. Empty result means failure. */
    external fun generate(prompt: ByteArray, rgb: Array<ByteArray>, w: IntArray, h: IntArray, listener: TokenListener?): ByteArray
    /** Frees the vision encoder after a question that used images. */
    external fun releaseVision()
    external fun unload()
}
