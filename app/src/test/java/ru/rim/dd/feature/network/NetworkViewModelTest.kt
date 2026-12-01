package ru.rim.dd.feature.network

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import ru.rim.dd.core.model.MeterInfo
import ru.rim.dd.core.model.NetworkParams
import ru.rim.dd.core.model.Reading
import ru.rim.dd.core.model.RelaySource
import ru.rim.dd.core.model.RelayState
import ru.rim.dd.core.model.TamperState
import ru.rim.dd.data.repository.MeterDataRepository
import ru.rim.dd.data.repository.RelayRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before

class NetworkViewModelTest {

    private val relayStateFlow = MutableStateFlow(
        RelayState(isOn = false, powerLimitKw = 0.0, source = RelaySource.METER_READ, remoteTurnOnAllowed = true)
    )

    private val fakeRelayRepository = object : RelayRepository {
        override fun relayState(): Flow<RelayState> = relayStateFlow
        override suspend fun turnRelayOn() {}
        override suspend fun turnRelayOff() {}
    }

    private val fakeMeterDataRepository = object : MeterDataRepository {
        override fun readings(): Flow<List<Reading>> = emptyFlow()
        override fun networkParams(): Flow<NetworkParams> = emptyFlow()
        override fun meterInfo(): Flow<MeterInfo> = emptyFlow()
        override fun tamperState(): Flow<TamperState> = emptyFlow()
        override suspend fun refreshReadings() {}
    }

    @Test
    fun turnOnCountdown_initialValueIsNull() {
        val viewModel = NetworkViewModel(fakeMeterDataRepository, fakeRelayRepository)
        assertNull(viewModel.turnOnCountdown.value)
    }

    @Test
    fun relayState_initialStateIsUnknown() {
        val viewModel = NetworkViewModel(fakeMeterDataRepository, fakeRelayRepository)
        assertEquals(RelaySource.UNKNOWN, viewModel.relayState.value.source)
    }

    //доп
    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun turnRelayOn_starts_countdown_from_60_and_sends_command() = runTest(testDispatcher) {
        var turnOnCalled = false
        val relayRepo = object : RelayRepository {
            override fun relayState(): Flow<RelayState> = emptyFlow()
            override suspend fun turnRelayOn() { turnOnCalled = true }
            override suspend fun turnRelayOff() {}
        }
        val vm = NetworkViewModel(fakeMeterDataRepository, relayRepo)

        vm.turnRelayOn()

        // Продвигаем время на 1 секунду - проверяем отсчет
        advanceTimeBy(1001)
        assertEquals(59, vm.turnOnCountdown.value)

        // Продвигаем на 59 секунд вперед
        advanceTimeBy(59_000+1)
        assertNull(vm.turnOnCountdown.value) // Отсчет закончился
        assertTrue(turnOnCalled) // Команда ушла
    }

    @Test
    fun cancelTurnOn_stops_countdown_and_does_not_send_command() = runTest(testDispatcher) {
        var turnOnCalled = false
        val relayRepo = object : RelayRepository {
            override fun relayState(): Flow<RelayState> = emptyFlow()
            override suspend fun turnRelayOn() { turnOnCalled = true }
            override suspend fun turnRelayOff() {}
        }
        val vm = NetworkViewModel(fakeMeterDataRepository, relayRepo)

        vm.turnRelayOn()
        advanceTimeBy(10_000) // Прошло 10 секунд

        vm.cancelTurnOn()

        assertNull(vm.turnOnCountdown.value)
        advanceTimeBy(50_000) // Ждем еще 50 секунд
        assertFalse("Команда не должна быть отправлена после отмены", turnOnCalled)
    }

    @Test
    fun turnRelayOff_delegates_to_repository() = runTest(testDispatcher) {
        var turnOffCalled = false
        val relayRepo = object : RelayRepository {
            override fun relayState(): Flow<RelayState> = emptyFlow()
            override suspend fun turnRelayOn() {}
            override suspend fun turnRelayOff() { turnOffCalled = true }
        }
        val vm = NetworkViewModel(fakeMeterDataRepository, relayRepo)

        vm.turnRelayOff()
        advanceUntilIdle() // Ждем выполнения корутины

        assertTrue(turnOffCalled)
    }

    // Мусор/ошибки:
    @Test
    fun double_turnRelayOn_restarts_countdown() = runTest(testDispatcher) {
        val vm = NetworkViewModel(fakeMeterDataRepository, fakeRelayRepository)

        vm.turnRelayOn()
        advanceTimeBy(10_001) // Прошло 10 сек

        vm.turnRelayOn() // Нажали еще раз
        advanceTimeBy(1_001)

        // Отсчет должен начаться заново с 59
        assertEquals(59, vm.turnOnCountdown.value)
    }
}
