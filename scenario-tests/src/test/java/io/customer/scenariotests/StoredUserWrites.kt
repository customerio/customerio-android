package io.customer.scenariotests

/**
 * The SDK's stored user (`SecureUserStore`) reaches disk on the store's own single-thread executor
 * (`cio-secure-user-store`), which the runner's time passing doesn't count. Before the run's storage
 * snapshot, [settle] waits until every such thread is idle: parked in its queue's `take`, which
 * returns at once while a write is queued, so a parked thread has nothing left to write. Observed
 * from outside; nothing in the store is replaced or reached into.
 *
 * Under Robolectric the stored value is plaintext: no `AndroidKeyStore` provider is registered, so
 * the store's `PreferenceCrypto.encrypt` falls back to the value itself, as the SDK does on a device
 * whose Keystore fails. A Keystore that hangs ([HungKeystore]) keeps a write from ever landing:
 * [settle] gives up after [timeoutMs] and the snapshot shows what the disk holds then.
 *
 * Relies on: the executor's thread name and its idle frame (`LinkedBlockingQueue.take`, as
 * `Executors.newSingleThreadExecutor` runs it). A rename finds no thread, which [settle] reports in
 * the run's log.
 */
internal object StoredUserWrites {
    const val THREAD_NAME = "cio-secure-user-store"
    private const val POLL_MS = 10L

    /** True once every store thread is idle (or none exists); false when one stays busy past [timeoutMs]. */
    fun settle(timeoutMs: Long = 2_000): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val threads = Thread.getAllStackTraces().filterKeys { it.name == THREAD_NAME }
            if (threads.isEmpty()) {
                println("stored user: no $THREAD_NAME thread (no write in this run, or the store's thread was renamed)")
                return true
            }
            if (threads.all { (thread, stack) -> isIdle(thread, stack) }) return true
            if (System.currentTimeMillis() >= deadline) {
                println("stored user: a write was still pending after $timeoutMs ms; the snapshot holds what the disk holds now")
                return false
            }
            Thread.sleep(POLL_MS)
        }
    }

    private fun isIdle(thread: Thread, stack: Array<StackTraceElement>): Boolean =
        thread.state == Thread.State.WAITING && stack.any { it.className == "java.util.concurrent.LinkedBlockingQueue" && it.methodName == "take" }
}
