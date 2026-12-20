package com.legitimateapps.dulcet.server.media

import java.util.concurrent.Executors

internal fun joinedWorkers(n: Int, work: (Int) -> Int): Int {
    val pool = Executors.newFixedThreadPool(n)
    try {
        // Wait for every sibling before propagating a failure to the pass coordinator.
        return pool.invokeAll(List(n) { i -> java.util.concurrent.Callable { work(i) } }).sumOf { it.get() }
    } finally {
        pool.shutdownNow()
        while (!pool.isTerminated) pool.awaitTermination(1, java.util.concurrent.TimeUnit.SECONDS)
    }
}
