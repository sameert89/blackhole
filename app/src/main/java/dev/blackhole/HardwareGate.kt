package dev.blackhole

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex

/** Allow parallel exports, but retry failures after other hardware exports finish. */
class HardwareGate {
    private val state = Any()
    private val retry = Mutex()
    private var active = 0
    private var exclusive = false

    suspend fun <T> shared(check: () -> Unit, block: suspend () -> T): T {
        while (true) {
            check()
            val entered = synchronized(state) {
                if (exclusive) false else { active++; true }
            }
            if (entered) break
            delay(250)
        }
        return try { block() } finally { synchronized(state) { active-- } }
    }

    suspend fun <T> alone(check: () -> Unit, block: suspend () -> T): T {
        while (!retry.tryLock()) { check(); delay(250) }
        try {
            synchronized(state) { exclusive = true }
            while (true) {
                check()
                if (synchronized(state) { active == 0 }) break
                delay(250)
            }
            return block()
        } finally {
            synchronized(state) { exclusive = false }
            retry.unlock()
        }
    }
}
