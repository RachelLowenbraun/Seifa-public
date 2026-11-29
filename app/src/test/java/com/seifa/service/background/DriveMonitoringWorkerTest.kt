package com.seifa.service.background

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import com.seifa.journey.JourneySample
import com.seifa.motion.DriveDetectionEngine
import com.seifa.safety.SafetyCoordinator
import com.seifa.safety.SafetyUiState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner

/**
 * The worker is now a thin pump: start the engine, feed every sample and a
 * 1-second tick into [SafetyCoordinator], stop the sensors on the way out.
 * The journey and safety logic it hands off to is covered by
 * JourneyTrackerTest, SafetyMonitorTest and SafetyCoordinatorTest.
 */
@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalCoroutinesApi::class)
class DriveMonitoringWorkerTest {

    private lateinit var engine: DriveDetectionEngine
    private lateinit var coordinator: SafetyCoordinator
    private lateinit var samples: MutableSharedFlow<JourneySample>
    private lateinit var worker: DriveMonitoringWorker

    @Before
    fun setUp() {
        engine = mock()
        coordinator = mock()
        samples = MutableSharedFlow(extraBufferCapacity = 8)
        whenever(engine.samples).thenReturn(samples)
        whenever(coordinator.uiState).thenReturn(MutableStateFlow(SafetyUiState()))

        val context = ApplicationProvider.getApplicationContext<Context>()
        worker = TestListenableWorkerBuilder<DriveMonitoringWorker>(context)
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters
                ): ListenableWorker = DriveMonitoringWorker(appContext, workerParameters, engine, coordinator)
            })
            .build()
    }

    private fun sample(t: Long) = JourneySample(t, null, null, false, null)

    @Test
    fun `starting restores and switches on the safety coordinator`() = runTest(UnconfinedTestDispatcher()) {
        val job = launch { worker.doWork() }
        verify(coordinator).startMonitoring()
        verify(coordinator, atLeastOnce()).onTick(any())
        job.cancelAndJoin()
    }

    @Test
    fun `every engine sample is forwarded to the coordinator`() = runTest(UnconfinedTestDispatcher()) {
        val job = launch { worker.doWork() }
        samples.emit(sample(1_000L))
        samples.emit(sample(1_500L))
        verify(coordinator).onSample(sample(1_000L))
        verify(coordinator).onSample(sample(1_500L))
        job.cancelAndJoin()
    }

    @Test
    fun `a failure restarts the monitoring loop instead of giving up`() = runTest(UnconfinedTestDispatcher()) {
        var calls = 0
        whenever(engine.samples).thenAnswer {
            calls++
            if (calls == 1) flow<JourneySample> { throw RuntimeException("boom") } else samples
        }
        val job = launch { worker.doWork() }
        advanceTimeBy(RESTART_DELAY_MS + 1)
        // Sensors were stopped after the failure and started again.
        verify(engine, atLeastOnce()).stop()
        verify(engine, times(2)).start(any())
        assertTrue(job.isActive)
        job.cancelAndJoin()
    }

    @Test
    fun `cancellation stops the sensors but leaves the safety check running`() = runTest(UnconfinedTestDispatcher()) {
        val job = launch { worker.doWork() }
        job.cancelAndJoin()
        verify(engine).stop()
        // An open check must survive the worker being restarted.
        verify(coordinator, never()).stopMonitoring()
    }
}
