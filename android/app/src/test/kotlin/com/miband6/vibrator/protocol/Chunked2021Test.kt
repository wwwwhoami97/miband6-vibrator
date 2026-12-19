package com.miband6.vibrator.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Chunked2021Test {
    private val key = ByteArray(16) { it.toByte() }

    @Test
    fun encryptedShortEncodingMatchesPython() {
        val encoder = Chunked2021Encoder(23)
        encoder.setEncryption(0x11223344, key)
        val chunks = encoder.encode(
            0x0090,
            hexToBytes("2009432c01c800"),
            extendedFlags = true,
            encrypt = true,
        )
        assertEquals(
            listOf(
                "0309000100070000009000d615466a5aecf1e9e9",
                "030e0001011dd4999b3add20",
            ),
            chunks.map { bytesToHex(it) },
        )
        assertEquals(0x11223345, encoder.seq)
    }

    @Test
    fun plainLongEncodingMatchesPython() {
        val encoder = Chunked2021Encoder(23)
        encoder.setEncryption(0, key)
        val payload = hexToBytes("04020002" + "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f202122232425262728292a2b2c2d2e2f")
        val chunks = encoder.encode(0x0082, payload, extendedFlags = true, encrypt = false)
        assertEquals(
            listOf(
                "0301000100340000008200040200020001020304",
                "030000010105060708090a0b0c0d0e0f10111213",
                "03000001021415161718191a1b1c1d1e1f202122",
                "0306000103232425262728292a2b2c2d2e2f",
            ),
            chunks.map { bytesToHex(it) },
        )
    }

    @Test
    fun encryptedMtu50EncodingMatchesPython() {
        val encoder = Chunked2021Encoder(50)
        encoder.setEncryption(0x00000005, key)
        val payload = ByteArray(60) { it.toByte() }
        val chunks = encoder.encode(0x0090, payload, extendedFlags = true, encrypt = true)
        assertEquals(
            listOf(
                "03090001003c000000900033c8a99ded06a1439b5f654efeae3307d9227937e8877ee5dbd816825dedb972405a4e8b",
                "0308000101e5ea07f2a1d480687a5fe9deb928388f81981b7ad170d7672247baedb686511d33a5a5e43dc3b9e298f4",
                "030e0001025aec",
            ),
            chunks.map { bytesToHex(it) },
        )
    }

    @Test
    fun decoderParsesPythonEncodedResponseChunks() {
        val chunks = listOf(
            "0309000100430000000400417094a7fac9cdde9f",
            "0308000101d12d9d2a8015cbf0679428d52a7a5c",
            "030800010285049855f53b5eb04dd3349bfcd8b1",
            "030800010366d6f3a02bc4a3b82e8fe59aabc220",
            "0308000104dac48777268e1b43f7fdcd5c6903a3",
            "030e00010576195c718f4b006eb1c9cd",
        ).map { hexToBytes(it) }
        val decoder = Chunked2021Decoder()
        decoder.setSessionKey(key)

        val decoded = ArrayList<Pair<Int, ByteArray>>()
        chunks.forEachIndexed { index, chunk ->
            val result = decoder.decode(chunk)
            if (index < chunks.lastIndex) {
                assertFalse(result.needsAck)
                assertTrue(result.payloads.isEmpty())
            } else {
                assertTrue(result.needsAck)
                decoded.addAll(result.payloads)
            }
        }
        assertEquals(1, decoded.size)
        assertEquals(0x0004, decoded[0].first)
        assertEquals(
            "100401000102030405060708090a0b0c0d0e0f303132333435363738393a3b3c3d3e3f404142434445464748494a4b4c4d4e4f505152535455565758595a5b5c5d5e5f",
            bytesToHex(decoded[0].second),
        )
    }

    @Test
    fun encoderDecoderRoundTrip() {
        val encoder = Chunked2021Encoder(23)
        encoder.setEncryption(0x00000009, key)
        val payload = ByteArray(70) { (it * 3 + 1).toByte() }
        val chunks = encoder.encode(0x0090, payload, extendedFlags = true, encrypt = true)

        val decoder = Chunked2021Decoder()
        decoder.setSessionKey(key)
        var result = DecodedChunk(false, emptyList())
        chunks.forEach { result = decoder.decode(it) }
        assertTrue(result.needsAck)
        assertEquals(1, result.payloads.size)
        assertEquals(0x0090, result.payloads[0].first)
        assertArrayEquals(payload, result.payloads[0].second)
    }
}
