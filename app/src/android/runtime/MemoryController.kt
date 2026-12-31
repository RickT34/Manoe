package io.manoe.agent

import android.os.Handler
import java.util.concurrent.Executor

internal class MemoryController(
    private val memory: MemoryStore,
    private val io: Executor,
    private val main: Handler
) {
    val version get() = memory.version

    fun <T> memoryWork(work: (MemoryStore) -> T, done: (Result<T>) -> Unit) {
        io.execute {
            val result = runCatching { work(memory) }
            main.post { done(result) }
        }
    }
}
