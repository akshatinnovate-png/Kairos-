package com.kairos.assistant

import com.kairos.assistant.intel.Extractors
import com.kairos.assistant.intel.Extractors.Cls
import com.kairos.assistant.intel.Extractors.Ship
import com.kairos.assistant.rules.RuleEngine
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

class ExtractorsTest {
    // ── OTP
    @Test fun otpBasic() = assertEquals("482913", Extractors.otp("482913 is your OTP for login. Do not share it with anyone."))
    @Test fun otpGooglePrefix() = assertEquals("123456", Extractors.otp("G-123456 is your Google verification code."))
    @Test fun otpPrefersSixDigits() = assertEquals("774411", Extractors.otp("Use code 774411 to verify. Ref 2024"))
    @Test fun otpIgnoresAmounts() = assertEquals("5521", Extractors.otp("OTP 5521 for txn of Rs.2500 at Amazon"))
    @Test fun otpNeedsKeyword() = assertNull(Extractors.otp("Your order 123456 has shipped"))
    @Test fun otpHindi() = assertEquals("908172", Extractors.otp("आपका ओटीपी 908172 है"))

    // ── Money
    @Test fun debit() {
        val t = Extractors.transaction("Rs.1,250.00 debited from A/c XX1234 on 02-12-26 to SWIGGY via UPI. Avl bal Rs 10,000")!!
        assertEquals(1250.0, t.amount, 0.001); assertTrue(t.debit)
    }
    @Test fun credit() {
        val t = Extractors.transaction("INR 5,000 credited to your account XX9988 by NEFT from RAHUL")!!
        assertEquals(5000.0, t.amount, 0.001); assertFalse(t.debit)
    }
    @Test fun dueIsNotTxn() = assertNull(Extractors.transaction("Your credit card bill of Rs 4,500 is due on 15 Dec. Minimum due Rs 225"))
    @Test fun bill() { val b = Extractors.bill("Electricity bill of Rs 1,820 is due on 12 Dec 2026")!!; assertEquals(1820.0, b.amount!!, 0.001); assertNotNull(b.dueText) }
    @Test fun billPaidIgnored() = assertNull(Extractors.bill("Thank you for your payment of Rs 1820 towards bill"))

    // ── Deliveries
    @Test fun outForDelivery() = assertEquals(Ship.OUT_FOR_DELIVERY, Extractors.delivery("Your Amazon package is out for delivery"))
    @Test fun delivered() = assertEquals(Ship.DELIVERED, Extractors.delivery("Your order was delivered. Enjoy!"))
    @Test fun shipped() = assertEquals(Ship.SHIPPED, Extractors.delivery("Good news! Your item has been shipped"))

    // ── Flights
    @Test fun flightText() {
        val f = Extractors.flight("Your flight 6E 2134 DEL-BOM departs at 18:40. Gate 32. PNR: ABC12X. Web check-in is now open")!!
        assertEquals("6E2134", f.flight); assertEquals("ABC12X", f.pnr); assertEquals("32", f.gate); assertEquals("DEL", f.from); assertEquals("BOM", f.to); assertEquals("Check-in open", f.status)
    }
    @Test fun flightDelay() = assertEquals("Delayed", Extractors.flight("Flight AI 101 is delayed. New departure 21:10")!!.status)
    @Test fun notAFlight() = assertNull(Extractors.flight("Your Uber is arriving in 3 minutes"))

    @Test fun bcbp() {
        val day = LocalDate.now().plusDays(3)
        val julian = "%03d".format(day.dayOfYear)
        val raw = "M1" + "SHARMA/AKSHAT".padEnd(20) + "E" + "ABC123".padEnd(7) + "DEL" + "BOM" + "6E".padEnd(3) + "2134".padEnd(5) + julian + "Y" + "012A" + "0042 " + "1"
        val p = Extractors.parseBcbp(raw)!!
        assertEquals("ABC123", p.pnr); assertEquals("DEL", p.from); assertEquals("BOM", p.to); assertEquals("6E", p.carrier)
        assertEquals("2134", p.flight); assertEquals("12A", p.seat); assertEquals(day, p.date)
    }
    @Test fun bcbpRejectsJunk() = assertNull(Extractors.parseBcbp("https://example.com/qr"))

    // ── Scam shield
    @Test fun scamKyc() = assertTrue(Extractors.scam("Dear customer your SBI account will be blocked today. Update your KYC immediately: http://sbi-kyc.xyz/u", false).isScam)
    @Test fun scamJob() = assertTrue(Extractors.scam("Part time job! Earn Rs 5000 daily by liking YouTube videos. Join t.me/earnfast", false).isScam)
    @Test fun scamShareOtp() = assertTrue(Extractors.scam("Sir I sent you money by mistake, please share the OTP you received urgently", false).isScam)
    @Test fun normalMessage() = assertFalse(Extractors.scam("Hey, are we still on for dinner tonight? Here's the place https://maps.app.goo.gl/abc", true).isScam)

    // ── Triage
    @Test fun triageCode() = assertEquals(Cls.CODE, Extractors.classify("com.google.android.apps.messaging", "AX-HDFCBK", "123456 is your OTP", "msg"))
    @Test fun triageMessage() = assertEquals(Cls.NEEDS_YOU, Extractors.classify("com.whatsapp", "Mom", "Call me when free", "msg"))
    @Test fun triagePromo() = assertEquals(Cls.NOISE, Extractors.classify("com.myntra.android", "Mega sale!", "Flat 70% off on top brands. Shop now", null))
    @Test fun triageFyi() = assertEquals(Cls.FYI, Extractors.classify("com.android.vending", "Updated", "3 apps updated", null))

    // ── Requests & links
    @Test fun request() = assertEquals("send the deck before 5", Extractors.request("Hey can you send the deck before 5?"))
    @Test fun meetLink() = assertEquals("https://meet.google.com/abc-defg-hij", Extractors.meetingLink("Join: https://meet.google.com/abc-defg-hij\nThanks"))

    // ── Time rules
    @Test fun nextFireDaily() {
        val from = ZonedDateTime.of(2026, 12, 2, 21, 0, 0, 0, ZoneId.systemDefault())
        val t = RuleEngine.nextFire(JSONObject().put("type", "time").put("time", "22:00"), from)!!
        assertEquals(from.withHour(22).toInstant().toEpochMilli(), t)
    }
    @Test fun nextFireRollsToTomorrow() {
        val from = ZonedDateTime.of(2026, 12, 2, 23, 0, 0, 0, ZoneId.systemDefault())
        val t = RuleEngine.nextFire(JSONObject().put("type", "time").put("time", "07:30"), from)!!
        assertEquals(from.plusDays(1).withHour(7).withMinute(30).toInstant().toEpochMilli(), t)
    }
    @Test fun nextFireWeekdaysOnly() {
        val sat = ZonedDateTime.of(2026, 12, 5, 9, 0, 0, 0, ZoneId.systemDefault()) // Saturday
        val t = RuleEngine.nextFire(JSONObject().put("type", "time").put("time", "08:00").put("days", JSONArray(listOf(1, 2, 3, 4, 5))), sat)!!
        assertEquals(DayOfWeek.MONDAY, Instant.ofEpochMilli(t).atZone(ZoneId.systemDefault()).dayOfWeek)
    }
}
