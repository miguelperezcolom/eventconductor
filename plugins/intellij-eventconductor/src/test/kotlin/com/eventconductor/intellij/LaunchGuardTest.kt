package com.eventconductor.intellij

import junit.framework.TestCase

/** One click, one run: a second start of the same definition while one is starting is dropped. */
class LaunchGuardTest : TestCase() {

    private var now = 1_000_000L
    private val guard = LaunchGuard(windowMillis = 3_000) { now }

    fun testASecondStartOfTheSameDefinitionWhileTheFirstIsStartingIsDropped() {
        assertTrue(guard.shouldStart("/p/greet.ec.yaml"))
        now += 10
        assertFalse(guard.shouldStart("/p/greet.ec.yaml"))
        now += 500
        assertFalse(guard.shouldStart("/p/greet.ec.yaml"))
    }

    fun testOnceItHadTimeToStartTheSameDefinitionRunsAgain() {
        assertTrue(guard.shouldStart("/p/greet.ec.yaml"))
        now += 3_000
        assertTrue(guard.shouldStart("/p/greet.ec.yaml"))
    }

    fun testAnotherDefinitionStartsAtOnce() {
        assertTrue(guard.shouldStart("/p/greet.ec.yaml"))
        assertTrue(guard.shouldStart("/p/order.ec.yaml"))
    }
}
