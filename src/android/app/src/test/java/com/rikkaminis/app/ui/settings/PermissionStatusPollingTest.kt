package com.rikkaminis.app.ui.settings

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.rikkaminis.app.ui.components.pollWhileStarted
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PermissionStatusPollingTest {
    @Test
    fun onlyPollsWhileVisibleAndRefreshesImmediatelyOnReturn() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val owner = object : LifecycleOwner {
                override val lifecycle = LifecycleRegistry.createUnsafe(this)
            }
            val lifecycle = owner.lifecycle
            lifecycle.currentState = Lifecycle.State.CREATED
            var probes = 0
            val job = launch { lifecycle.pollWhileStarted { probes++ } }
            runCurrent()
            assertEquals(0, probes)

            lifecycle.currentState = Lifecycle.State.STARTED
            runCurrent()
            assertEquals(1, probes)
            advanceTimeBy(1000L)
            runCurrent()
            assertEquals(2, probes)

            lifecycle.currentState = Lifecycle.State.CREATED
            advanceTimeBy(60_000L)
            runCurrent()
            assertEquals(2, probes)

            lifecycle.currentState = Lifecycle.State.STARTED
            runCurrent()
            assertEquals(3, probes)
            advanceTimeBy(1000L)
            runCurrent()
            assertEquals(4, probes)

            lifecycle.currentState = Lifecycle.State.DESTROYED
            runCurrent()
            assertTrue(job.isCompleted)
        } finally {
            Dispatchers.resetMain()
        }
    }
}
