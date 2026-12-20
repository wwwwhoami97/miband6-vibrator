package com.miband6.vibrator.auth

import org.junit.Assert.assertEquals
import org.junit.Test

class MiCryptoTest {
    private val ssec = "MDEyMzQ1Njc4OWFiY2RlZg=="
    private val nonce = "YWJjZGVmMDEyMzQ1Njc4OQ=="

    @Test
    fun encryptParamsMatchesPythonVector() {
        val enc = MiCrypto.encryptParams(
            method = "POST",
            signingPath = "/app/v1/source/get_source_list",
            params = mapOf("data" to """{"page_size":50,"status":1}"""),
            nonceB64 = nonce,
            ssecurityB64 = ssec,
        )
        assertEquals(nonce, enc["_nonce"])
        assertEquals("N78l2btm37lDIUuGubIGWWRqCXbn6Z2/c4Nv", enc["data"])
        assertEquals("QVi4UMKvr3pTUbZSgvUPSewKSxtYZxl1So7vmw==", enc["rc4_hash__"])
        assertEquals("NadQHxwaVot8RCx0DX+8k6JEAPw=", enc["signature"])
    }

    @Test
    fun decryptResponseMatchesPythonVector() {
        assertEquals("hello world", MiCrypto.decryptResponse("JPg51LMj96VYN0o=", nonce, ssec))
    }

    @Test
    fun clientSignMatchesPythonVector() {
        assertEquals("32BiHWO/qWOyb3A10/lHFIIqoyU=", MiCrypto.clientSign(123456L, ssec))
    }

    @Test
    fun deviceIdUsesMd5OfAccount() {
        assertEquals("an_" + MiCrypto.md5Hex("13800138000"), MiCrypto.generateDeviceId("13800138000"))
    }
}
