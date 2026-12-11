package com.ormo.manager.data

import android.content.Context
import com.ormo.manager.domain.AttemptStore
import com.ormo.manager.domain.Attempts

/** 틀린 횟수와 대기 시각만 저장한다. 비밀번호는 저장하지 않는다. */
class PrefsAttemptStore(context: Context, private val name: String) : AttemptStore {

    private val prefs by lazy { context.getSharedPreferences("attempts", Context.MODE_PRIVATE) }

    override fun read(): Attempts =
        Attempts(prefs.getInt("$name.failures", 0), prefs.getLong("$name.lockedUntil", 0L))

    override fun write(attempts: Attempts) {
        prefs.edit()
            .putInt("$name.failures", attempts.failures)
            .putLong("$name.lockedUntil", attempts.lockedUntil)
            .apply()
    }
}
