package com.chodang.staff

import android.content.Context
import java.security.MessageDigest
import java.security.SecureRandom

/** 사장님 모드 PIN (4자리 숫자). 기기 안에 해시로만 저장하고, 원래 숫자는 저장하지 않는다. */
object OwnerPin {
    private fun sp(ctx: Context) = ctx.getSharedPreferences("staff_pin", Context.MODE_PRIVATE)

    fun isSet(ctx: Context) = sp(ctx).getString("hash", "").orEmpty().isNotEmpty()

    private fun hash(pin: String, salt: String): String =
        MessageDigest.getInstance("SHA-256").digest((salt + ":" + pin).toByteArray()).joinToString("") { "%02x".format(it) }

    fun set(ctx: Context, pin: String) {
        val salt = ByteArray(8).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        sp(ctx).edit().putString("salt", salt).putString("hash", hash(pin, salt)).putInt("fails", 0).putLong("lockUntil", 0L).apply()
    }

    /** 맞으면 true. 5번 틀리면 1분 잠금. */
    fun verify(ctx: Context, pin: String): Boolean {
        val s = sp(ctx)
        if (System.currentTimeMillis() < s.getLong("lockUntil", 0L)) return false
        val ok = hash(pin, s.getString("salt", "").orEmpty()) == s.getString("hash", "")
        if (ok) s.edit().putInt("fails", 0).apply()
        else {
            val f = s.getInt("fails", 0) + 1
            s.edit().putInt("fails", if (f >= 5) 0 else f).putLong("lockUntil", if (f >= 5) System.currentTimeMillis() + 60_000L else 0L).apply()
        }
        return ok
    }

    fun lockedSeconds(ctx: Context): Int = ((sp(ctx).getLong("lockUntil", 0L) - System.currentTimeMillis()) / 1000L).toInt().coerceAtLeast(0)
}
