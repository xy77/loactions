package com.yuan.appmdm.guard

import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object EscapeCodeGenerator {
    fun currentHourSalt(date: Date = Date()): String {
        val fmt = SimpleDateFormat("yyyyMMddHH", Locale.US)
        return fmt.format(date)
    }

    fun generate(deviceSecret: String, hourSalt: String = currentHourSalt()): String {
        val raw = "${deviceSecret.trim()}$hourSalt"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02X".format(it) }
        return hex.take(6)
    }

    fun verify(inputCode: String, deviceSecret: String): Boolean {
        val cleanInput = inputCode.trim().uppercase(Locale.US)
        if (cleanInput.length != 6) return false
        val now = System.currentTimeMillis()
        val currentCode = generate(deviceSecret, currentHourSalt(Date(now)))
        val prevHourCode = generate(deviceSecret, currentHourSalt(Date(now - 3600_000L)))
        return cleanInput == currentCode || cleanInput == prevHourCode
    }
}
