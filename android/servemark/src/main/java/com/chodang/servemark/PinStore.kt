package com.chodang.servemark

import android.content.Context
import java.security.MessageDigest
import java.security.SecureRandom

/** 사장님 PIN (4자리). 포스기에만 해시로 저장해서 모든 직원 폰이 같은 PIN 을 쓰게 한다. */
class PinStore(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences("owner_pin", Context.MODE_PRIVATE)

    @Synchronized fun isSet() = sp.getString("hash", "").orEmpty().isNotEmpty()

    private fun hash(pin: String, salt: String): String =
        MessageDigest.getInstance("SHA-256").digest((salt + ":" + pin).toByteArray()).joinToString("") { "%02x".format(it) }

    @Synchronized fun lockedSeconds(): Int =
        ((sp.getLong("lockUntil", 0L) - System.currentTimeMillis()) / 1000L).toInt().coerceAtLeast(0)

    /** 맞으면 true. 5번 틀리면 1분 잠금(모든 기기 공통). */
    @Synchronized fun verify(pin: String): Boolean {
        if (!isSet() || lockedSeconds() > 0) return false
        val ok = hash(pin, sp.getString("salt", "").orEmpty()) == sp.getString("hash", "")
        if (ok) sp.edit().putInt("fails", 0).apply()
        else {
            val f = sp.getInt("fails", 0) + 1
            sp.edit().putInt("fails", if (f >= 5) 0 else f)
                .putLong("lockUntil", if (f >= 5) System.currentTimeMillis() + 60_000L else 0L).apply()
        }
        return ok
    }

    /** PIN 이 아직 없으면 누구나 처음 한 번 정할 수 있고, 있으면 현재 PIN 을 맞혀야 바꿀 수 있다. */
    @Synchronized fun set(newPin: String, oldPin: String): String? {
        if (newPin.length != 4 || !newPin.all { it in '0'..'9' }) return "PIN은 숫자 4자리여야 해요"
        if (isSet()) {
            if (lockedSeconds() > 0) return "PIN을 여러 번 틀렸어요. 잠시 뒤에 다시 시도해 주세요"
            if (!verify(oldPin)) return "현재 PIN이 맞지 않아요"
        }
        val salt = ByteArray(8).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        sp.edit().putString("salt", salt).putString("hash", hash(newPin, salt)).putInt("fails", 0).putLong("lockUntil", 0L).apply()
        return null
    }

    @Synchronized fun clear() {
        sp.edit().clear().apply()
    }
}
