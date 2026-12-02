package com.kairos.assistant.intel

import java.time.LocalDate

/** Pure, dependency-free text intelligence. Unit-tested in src/test. */
object Extractors {

    // ───────── OTP ─────────
    private val otpKeyword = Regex("(?i)(otp|one[- ]?time|verification|verify|passcode|security code|login code|auth(entication)? code|\\bcode\\b|\\bpin\\b|कोड|ओटीपी)")
    private val otpCandidate = Regex("(?<![\\d₹$.,/:-])(?:[A-Z]-)?(\\d{4,8})(?![\\d.,/:%])")

    fun otp(text: String): String? {
        if (!otpKeyword.containsMatchIn(text)) return null
        val kwPos = otpKeyword.findAll(text).map { it.range.first }.toList()
        val cands = otpCandidate.findAll(text).map { it.groupValues[1] to it.range.first }
            .filterNot { (v, _) -> v.length == 4 && v.toIntOrNull()?.let { it in 1900..2099 } == true && text.contains(Regex("(?i)(19|20)\\d\\d\\s*(year|yr)")) }
            .filterNot { (_, pos) -> amountBefore(text, pos) }
            .toList()
        if (cands.isEmpty()) return null
        // Prefer 6-digit, then closest to a keyword
        return cands.minWithOrNull(compareBy<Pair<String, Int>>({ if (it.first.length == 6) 0 else 1 }, { c -> kwPos.minOf { kotlin.math.abs(it - c.second) } }))?.first
    }

    private fun amountBefore(text: String, pos: Int): Boolean {
        val before = text.substring(maxOf(0, pos - 6), pos)
        return Regex("(?i)(rs\\.?|inr|₹|\\$|usd|aed|eur|£)\\s*$").containsMatchIn(before)
    }

    // ───────── Money ─────────
    private val amountRx = Regex("(?i)(?:rs\\.?|inr|₹|usd|\\$|aed|eur|€|£)\\s?([\\d,]+(?:\\.\\d{1,2})?)")
    fun amount(text: String): Double? = amountRx.find(text)?.groupValues?.get(1)?.replace(",", "")?.toDoubleOrNull()

    data class Txn(val amount: Double, val debit: Boolean, val merchant: String?)
    private val debitRx = Regex("(?i)\\b(debited|spent|paid|withdrawn|purchase|sent|dr\\b|debit)")
    private val creditRx = Regex("(?i)\\b(credited|received|refund(ed)?|deposited|cr\\b|credit(?!\\s*card))")
    fun transaction(text: String): Txn? {
        if (otp(text) != null && !debitRx.containsMatchIn(text)) return null
        val amt = amount(text) ?: return null
        val debit = debitRx.containsMatchIn(text)
        val credit = creditRx.containsMatchIn(text)
        if (!debit && !credit) return null
        if (Regex("(?i)(due|minimum|statement|bill generated|will be debited|request(ed)? money)").containsMatchIn(text)) return null
        val merchant = Regex("(?i)(?:at|to|towards|from|by)\\s+([A-Z][A-Za-z0-9&.' -]{2,30}?)(?:\\s+(?:on|via|ref|upi|txn|using|avl|a/c)|[.,]|$)").find(text)?.groupValues?.get(1)?.trim()
        return Txn(amt, debit && !(credit && text.indexOf(creditRx.find(text)!!.value) < text.indexOf(debitRx.find(text)!!.value)), merchant)
    }

    // ───────── Bills ─────────
    data class Bill(val amount: Double?, val dueText: String?)
    fun bill(text: String): Bill? {
        if (!Regex("(?i)(bill|statement|amount due|payment due|min(imum)? (amount )?due|due (date|on|by)|premium due|emi due|recharge (expires|due))").containsMatchIn(text)) return null
        if (Regex("(?i)(paid successfully|payment (received|successful)|thank you for (your )?payment)").containsMatchIn(text)) return null
        val due = Regex("(?i)due (?:date|on|by)?:?\\s*([0-9]{1,2}[\\s/-][A-Za-z]{3,9}[\\s/-]?[0-9]{0,4}|[0-9]{1,2}/[0-9]{1,2}(?:/[0-9]{2,4})?|[A-Za-z]{3,9} [0-9]{1,2})").find(text)?.groupValues?.get(1)?.trim()
        return Bill(amount(text), due)
    }

    // ───────── Deliveries ─────────
    enum class Ship { ORDERED, SHIPPED, OUT_FOR_DELIVERY, DELIVERED, ARRIVING }
    fun delivery(text: String): Ship? {
        val t = text.lowercase()
        return when {
            Regex("out for delivery|on (its|the) way|arriving (today|in \\d+)|rider (is|has)|is nearby|reaching you").containsMatchIn(t) -> Ship.OUT_FOR_DELIVERY
            Regex("\\bdelivered\\b|has been delivered|was delivered").containsMatchIn(t) -> Ship.DELIVERED
            Regex("arriving (tomorrow|on|by)|expected (delivery|by)|will be delivered").containsMatchIn(t) -> Ship.ARRIVING
            Regex("\\bshipped\\b|dispatched|in transit|handed over to").containsMatchIn(t) -> Ship.SHIPPED
            Regex("order (placed|confirmed|received)|thanks for (your )?order|order (#|no|id)").containsMatchIn(t) -> Ship.ORDERED
            else -> null
        }
    }

    // ───────── Flights ─────────
    data class Flight(val flight: String?, val pnr: String?, val gate: String?, val seat: String?, val from: String?, val to: String?, val status: String?)
    private val flightKw = Regex("(?i)(flight|boarding|pnr|gate|departure|depart|check-?in|airline|airport|terminal|e-?ticket|itinerary)")
    private val flightNo = Regex("\\b(?!PNR)([A-Z]{2}|[A-Z]\\d|\\d[A-Z])[ -]?(\\d{2,4})\\b")
    fun flight(text: String): Flight? {
        if (!flightKw.containsMatchIn(text)) return null
        val fn = flightNo.findAll(text).map { it.groupValues[1] + it.groupValues[2] }
            .firstOrNull { !it.startsWith("RS") && !it.startsWith("OT") && !it.matches(Regex("\\d+")) }
        val pnr = Regex("(?i)(?:pnr|booking (?:ref(?:erence)?|code|id)|confirmation (?:code|no\\.?|number))[:\\s#-]*([A-Z0-9]{5,8})\\b").find(text)?.groupValues?.get(1)?.uppercase()
        val gate = Regex("(?i)\\bgate[:\\s]*([A-Z]?\\d{1,3}[A-Z]?)\\b").find(text)?.groupValues?.get(1)?.uppercase()
        val seat = Regex("(?i)\\bseat[:\\s]*(\\d{1,2}[A-K])\\b").find(text)?.groupValues?.get(1)?.uppercase()
        val route = Regex("\\b([A-Z]{3})\\s?(?:-|→|->|to|–)\\s?([A-Z]{3})\\b").find(text)
        val status = when {
            Regex("(?i)cancel+ed").containsMatchIn(text) -> "Cancelled"
            Regex("(?i)delay(ed)?|rescheduled|new (departure )?time").containsMatchIn(text) -> "Delayed"
            Regex("(?i)gate (change|changed)").containsMatchIn(text) -> "Gate changed"
            Regex("(?i)boarding (now|started|has begun)").containsMatchIn(text) -> "Boarding"
            Regex("(?i)check-?in (is )?(now )?open").containsMatchIn(text) -> "Check-in open"
            else -> null
        }
        if (fn == null && pnr == null) return null
        return Flight(fn, pnr, gate, seat, route?.groupValues?.get(1), route?.groupValues?.get(2), status)
    }

    /** IATA Resolution 792 Bar-Coded Boarding Pass (BCBP), the payload of PDF417/Aztec/QR on real passes. */
    data class Bcbp(val name: String, val pnr: String, val from: String, val to: String, val carrier: String, val flight: String, val date: LocalDate?, val seat: String, val seq: String)
    fun parseBcbp(raw: String, today: LocalDate = LocalDate.now()): Bcbp? {
        if (raw.length < 58 || raw[0] != 'M') return null
        return try {
            val name = raw.substring(2, 22).trim().replace("/", " ")
            val pnr = raw.substring(23, 30).trim()
            val from = raw.substring(30, 33).trim()
            val to = raw.substring(33, 36).trim()
            val carrier = raw.substring(36, 39).trim()
            val flight = raw.substring(39, 44).trim().trimStart('0')
            val julian = raw.substring(44, 47).trim().toIntOrNull()
            val seat = raw.substring(48, 52).trim().trimStart('0')
            val seq = raw.substring(52, 57).trim().trimStart('0')
            val date = julian?.takeIf { it in 1..366 }?.let { j ->
                listOf(today.year, today.year + 1).map { y -> runCatching { LocalDate.ofYearDay(y, j) }.getOrNull() }
                    .firstOrNull { it != null && !it.isBefore(today.minusDays(2)) }
            }
            if (!from.matches(Regex("[A-Z]{3}")) || !to.matches(Regex("[A-Z]{3}"))) return null
            Bcbp(name, pnr, from, to, carrier, flight, date, seat, seq)
        } catch (_: Exception) { null }
    }

    // ───────── Scam shield ─────────
    data class ScamVerdict(val score: Int, val reasons: List<String>) { val isScam get() = score >= 4 }
    fun scam(text: String, fromKnownContact: Boolean): ScamVerdict {
        val t = text.lowercase()
        val reasons = mutableListOf<String>()
        var s = 0
        val hasLink = Regex("https?://|www\\.|bit\\.ly|tinyurl|t\\.me/|wa\\.me/|\\.(xyz|top|click|info|link|live|site|online|icu)\\b").containsMatchIn(t)
        if (hasLink) { s += 1; reasons += "contains a link" }
        if (Regex("bit\\.ly|tinyurl|cutt\\.ly|rb\\.gy|is\\.gd|\\.(xyz|top|click|icu|live|site|online)\\b").containsMatchIn(t)) { s += 2; reasons += "shortened or suspicious domain" }
        if (Regex("urgent|immediately|within 24 ?h|last (chance|warning)|will be (blocked|suspended|deactivated|disconnected)|account (blocked|suspended|on hold)|expire[sd]? today").containsMatchIn(t)) { s += 2; reasons += "pressure / urgency" }
        if (Regex("kyc|pan card|aadhaar|update your (details|pan|kyc)|verify your (account|identity)|electricity (bill|connection).*(disconnect|cut)").containsMatchIn(t)) { s += 2; reasons += "asks to update KYC/identity" }
        if (Regex("you (have )?won|lottery|lucky draw|prize|jackpot|reward points (expir|worth)|claim (your|now)|free gift|cashback of").containsMatchIn(t)) { s += 2; reasons += "prize / reward lure" }
        if (Regex("work from home|part[- ]time job|earn (rs|₹|\\$)?\\s?\\d+.*(daily|per day)|like (youtube )?videos|telegram task|investment (plan|scheme)|double your|guaranteed returns|crypto").containsMatchIn(t)) { s += 3; reasons += "job / investment bait" }
        if (Regex("share (the )?(otp|pin|code)|send (me )?(the )?(otp|code)|tell (me )?(the )?otp").containsMatchIn(t)) { s += 3; reasons += "asks you to share a code" }
        if (Regex("refund|customs|parcel (is )?(on hold|held)|delivery failed|reschedule delivery|courier").containsMatchIn(t) && hasLink) { s += 1; reasons += "fake delivery / refund pattern" }
        if (Regex("(?:\\+|00)(?!91)\\d{2,3}[ -]?\\d{6,}").containsMatchIn(t)) { s += 1; reasons += "foreign number" }
        if (fromKnownContact) s -= 2
        return ScamVerdict(s, reasons)
    }

    // ───────── Triage ─────────
    enum class Cls { NEEDS_YOU, CODE, FYI, NOISE }
    private val messagingPkgs = listOf("com.whatsapp", "org.telegram", "com.google.android.apps.messaging", "com.samsung.android.messaging", "org.thoughtcrime.securesms", "com.facebook.orca", "com.instagram.android", "com.discord", "com.slack", "com.microsoft.teams", "com.android.mms", "com.google.android.dialer", "com.android.server.telecom", "com.truecaller")
    private val noiseRx = Regex("(?i)(\\d{1,2}% off|flat \\d+|sale\\b|deal(s)? of|discount|coupon|offer (ends|valid)|limited time|don'?t miss|shop now|buy now|trending|recommended for you|you might like|new arrivals|grab (it|now)|exclusive (offer|deal)|cashback up to|use code|hurry|newsletter|unsubscribe|weekly digest|watch now|new episode|live now|top picks|price drop|back in stock|win big|play now|daily reward|claim your bonus)")
    private val needsRx = Regex("(?i)(\\?\\s*$|can you|could you|please (call|reply|confirm|check|send)|call me|missed call|urgent|asap|meeting (in|at|starts)|invited you|requested|approval|action required|reply|mentioned you)")

    fun classify(pkg: String, title: String, text: String, category: String?): Cls {
        val all = "$title $text"
        if (otp(all) != null) return Cls.CODE
        if (category == "call" || category == "alarm" || category == "reminder") return Cls.NEEDS_YOU
        if (category == "promo" || noiseRx.containsMatchIn(all)) return Cls.NOISE
        if (messagingPkgs.any { pkg.startsWith(it) } || category == "msg") return Cls.NEEDS_YOU
        if (category == "email" && needsRx.containsMatchIn(all)) return Cls.NEEDS_YOU
        if (needsRx.containsMatchIn(all) && !pkg.contains("shop", true)) return Cls.NEEDS_YOU
        return Cls.FYI
    }

    // ───────── Commitments: requests made to you in incoming messages ─────────
    fun request(text: String): String? {
        val m = Regex("(?i)\\b(can you|could you|please|pls|plz|don'?t forget to|remember to|remind (me|you) to)\\s+([^.?!\\n]{4,80})").find(text) ?: return null
        return m.groupValues[3].trim().trimEnd(',', ';')
    }

    // ───────── Meeting links ─────────
    fun meetingLink(text: String): String? =
        Regex("https?://(meet\\.google\\.com/[a-z\\-]+|[\\w.-]*zoom\\.us/[^\\s<>\"]+|teams\\.microsoft\\.com/[^\\s<>\"]+|teams\\.live\\.com/[^\\s<>\"]+|[\\w.-]*webex\\.com/[^\\s<>\"]+)").find(text)?.value
}
