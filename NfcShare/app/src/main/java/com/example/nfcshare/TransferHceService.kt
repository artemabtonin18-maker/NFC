package com.example.nfcshare

import android.nfc.cardemulation.HostApduService
import android.os.Bundle

object TransferSession {
    @Volatile
    var payload: ByteArray? = null
}

class TransferHceService : HostApduService() {

    override fun processCommandApdu(commandApdu: ByteArray, extras: Bundle?): ByteArray {
        val payload = TransferSession.payload
        return if (payload != null && commandApdu.contentEquals(SELECT_AID_APDU)) {
            payload + SW_OK
        } else {
            SW_FILE_NOT_FOUND
        }
    }

    override fun onDeactivated(reason: Int) {}

    companion object {
        private val AID = byteArrayOf(0xF0.toByte(), 0x01, 0x02, 0x03, 0x04, 0x05, 0x06)
        val SELECT_AID_APDU = byteArrayOf(0x00, 0xA4.toByte(), 0x04, 0x00, AID.size.toByte()) + AID + byteArrayOf(0x00)
        val SW_OK = byteArrayOf(0x90.toByte(), 0x00)
        val SW_FILE_NOT_FOUND = byteArrayOf(0x6A.toByte(), 0x82.toByte())
    }
}
