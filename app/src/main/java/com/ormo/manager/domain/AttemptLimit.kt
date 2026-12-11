package com.ormo.manager.domain

/** 로그인과 2차 비밀번호가 같이 쓰는 규칙: 5번째 틀릴 때부터 틀릴 때마다 30초 기다린다. */
const val MAX_FREE_TRIES = 5
const val RETRY_LOCK_SECONDS = 30

private const val RETRY_LOCK_MILLIS = RETRY_LOCK_SECONDS * 1_000L

/** @param lockedUntil 대기가 끝나는 시각. 0이면 대기가 없다. */
data class Attempts(val failures: Int = 0, val lockedUntil: Long = 0)

/** 틀린 횟수를 두는 곳. 앱을 껐다 켜서 대기를 피하지 못하게 앱은 태블릿에 저장하는 구현을 쓴다. */
interface AttemptStore {
    fun read(): Attempts

    fun write(attempts: Attempts)
}

class MemoryAttemptStore : AttemptStore {
    private var attempts = Attempts()

    override fun read(): Attempts = attempts

    override fun write(attempts: Attempts) {
        this.attempts = attempts
    }
}

class AttemptLimit(private val store: AttemptStore, private val clock: () -> Long) {

    /** 지금 기다려야 하면 끝나는 시각, 아니면 null */
    fun lockedUntil(): Long? {
        val saved = store.read()
        val now = clock()
        if (saved.lockedUntil <= now) return null
        // 태블릿 시계를 뒤로 돌려도 30초보다 오래 막지 않는다.
        val latest = now + RETRY_LOCK_MILLIS
        if (saved.lockedUntil <= latest) return saved.lockedUntil
        store.write(saved.copy(lockedUntil = latest))
        return latest
    }

    /** 한 번 틀렸다. @return 이번 실패로 기다려야 하면 끝나는 시각 */
    fun fail(): Long? {
        val failures = store.read().failures + 1
        val until = if (failures >= MAX_FREE_TRIES) clock() + RETRY_LOCK_MILLIS else 0L
        store.write(Attempts(failures, until))
        return until.takeIf { it > 0 }
    }

    /** 서버가 기다리라고 했다. @return 끝나는 시각 */
    fun lock(seconds: Int): Long {
        val until = clock() + seconds * 1_000L
        store.write(Attempts(maxOf(store.read().failures, MAX_FREE_TRIES), until))
        return until
    }

    /** 맞혔거나 새로 시작한다. */
    fun clear() = store.write(Attempts())
}
