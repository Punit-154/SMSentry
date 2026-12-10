package com.smssentry.mms

import androidx.test.core.app.ApplicationProvider
import com.smssentry.mms.lib.pdu.CharacterSets
import com.smssentry.mms.lib.pdu.EncodedStringValue
import com.smssentry.mms.lib.pdu.PduBody
import com.smssentry.mms.lib.pdu.PduComposer
import com.smssentry.mms.lib.pdu.PduParser
import com.smssentry.mms.lib.pdu.PduPart
import com.smssentry.mms.lib.pdu.SendReq
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Guards the vendored AOSP PDU code: what we compose must parse back intact. */
@RunWith(RobolectricTestRunner::class)
class PduRoundTripTest {

    @Test
    fun sendReqWithTextAndImageRoundTrips() {
        val image = ByteArray(2048) { (it * 31).toByte() }
        val text = "Is this parcel link real? ₹ 👍"
        val body = PduBody().apply {
            addPart(PduPart().apply {
                contentType = "image/jpeg".toByteArray()
                contentId = "<image0>".toByteArray()
                contentLocation = "image0.jpg".toByteArray()
                data = image
            })
            addPart(PduPart().apply {
                contentType = "text/plain".toByteArray()
                contentId = "<text0>".toByteArray()
                contentLocation = "text0.txt".toByteArray()
                charset = CharacterSets.UTF_8
                data = text.toByteArray()
            })
        }
        val req = SendReq().apply {
            setTo(arrayOf(EncodedStringValue("+911234567890")))
            date = 1_700_000_000L
            setBody(body)
        }

        val bytes = PduComposer(ApplicationProvider.getApplicationContext(), req).make()
        assertNotNull("composer produced nothing", bytes)

        val parsed = PduParser(bytes, true).parse() as SendReq
        assertEquals("+911234567890", parsed.to.single().string)
        assertEquals(1_700_000_000L, parsed.date)
        assertEquals(2, parsed.body.partsNum)
        assertArrayEquals(image, parsed.body.getPart(0).data)
        assertEquals(text, MmsStore.textOf(parsed.body))
    }
}
