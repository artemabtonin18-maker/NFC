package com.example.nfcshare

import android.nfc.Tag
import android.nfc.tech.IsoDep
import java.io.IOException

object NfcReader {

    /** Возвращает строку "MAC|токен" или null, если чтение не удалось. */
    fun readPayload(tag: Tag): String? {
        val isoDep = IsoDep.get(tag) ?: return null
        return try {
            isoDep.use { dep ->
                dep.connect()
                dep.timeout = 3000
                val resp = dep.transceive(TransferHceService.SELECT_AID_APDU)
                if (resp.size < 2) return null
                val sw = resp.copyOfRange(resp.size - 2, resp.size)
                if (!sw.contentEquals(TransferHceService.SW_OK)) {
                    null
                } else {
                    String(resp, 0, resp.size - 2, Charsets.UTF_8)
                }
            }
        } catch (e: IOException) {
            null
        }
    }
}
