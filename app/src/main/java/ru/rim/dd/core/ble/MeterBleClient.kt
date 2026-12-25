package ru.rim.dd.core.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import no.nordicsemi.android.ble.exception.RequestFailedException
import no.nordicsemi.android.ble.observer.ConnectionObserver
import ru.rim.dd.core.coroutines.DispatcherProvider
import ru.rim.dd.core.log.AppLog
import ru.rim.dd.core.model.ConnectionState
import ru.rim.dd.core.model.MeterDeviceName
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Транспортный слой BLE: состояние связи, подключение к прибору, автопереподключение. Байты
 * передаёт [MeterGattManager] через сервис FFE0/ABF0 (см. GattUuids), поиск эфира делает
 * [BleScanner], восстановление «битого» сопряжения — [BondRecovery], паузы переподключения —
 * [reconnectWithBackoff]. О DLMS/СПОДЭС клиент не знает — разбор делает SpodesClientBridge.
 *
 * Для остальной части приложения это [MeterTransport]: сеанс и репозитории с самим клиентом
 * не работают.
 */
@Singleton
class MeterBleClient @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dispatchers: DispatcherProvider,
) : MeterTransport {

    private val adapter: BluetoothAdapter? by lazy {
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager)?.adapter
    }

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Idle)
    override val connectionState: StateFlow<ConnectionState> = _connectionState

    // RSSI активного соединения (BleDevice.rssi — это RSSI со сканирования, после connect он неактуален).
    // Сбрасывается в null при disconnect().
    private val _signalStrengthDbm = MutableStateFlow<Int?>(null)
    override val signalStrengthDbm: StateFlow<Int?> = _signalStrengthDbm

    // Эмитит при каждом НЕОЖИДАННОМ разрыве (не при явном disconnect()): репозиторий должен
    // остановить протокольный обмен и пересобрать сеанс, когда состояние снова станет Connected.
    // Переподключение сделано своим циклом (handleDisconnected()), а не через useAutoConnect Nordic:
    // с ним устройство после разрыва находилось нестабильно, а версия 2.7.4 всё равно шлёт первую
    // попытку нового ConnectRequest с auto=false.
    private val _unexpectedDisconnects = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    override val unexpectedDisconnects: SharedFlow<Unit> = _unexpectedDisconnects.asSharedFlow()

    /**
     * Отличает своё disconnect() от неожиданного разрыва (оба приходят в onDeviceDisconnected()).
     * Ставится до gattManager.disconnect(), сбрасывается в начале каждого connect().
     */
    private var userInitiatedDisconnect = false

    private val bondRecovery = BondRecovery()

    private val scanner = BleScanner(
        adapter = { adapter },
        onStarting = { _connectionState.value = ConnectionState.Scanning },
        onStartFailed = { _connectionState.value = ConnectionState.Idle },
        // Поиск остановлен (кнопка «Стоп» или найден нужный прибор): не оставляем «Scanning»,
        // но и не затираем Connecting, если подключение уже началось.
        onStopped = { if (_connectionState.value is ConnectionState.Scanning) _connectionState.value = ConnectionState.Idle },
    )

    private var gattManager: MeterGattManager? = null

    /**
     * Пауза перед первой попыткой следующего цикла переподключения (см. forceReconnect(cold)).
     * После нескольких неудачных циклов быстрый GATT-реконнект не помогает: пульту нужно время,
     * чтобы пересобрать свою радиосессию со счётчиком — это отдельный канал, не наш BLE.
     */
    private var nextReconnectExtraDelayMs: Long = 0

    /** Идёт первое подключение: обрывы внутри него обрабатывает [awaitConnectWatchingBond], а не цикл. */
    @Volatile
    private var initialConnect = false

    /** Сколько раз подряд автопереподключение поднимало связь, но шифрованный обмен не начинался. */
    private var staleDrops = 0

    /** Скоуп цикла переподключения; живёт всё время жизни клиента. */
    private val clientScope = CoroutineScope(SupervisorJob() + dispatchers.default)
    private var reconnectJob: Job? = null

    /** Сканирование (UC-01). Разрешения запрашивает PairingScreen до вызова. */
    override fun scan(): Flow<BleDevice> = scanner.scan()

    /** Прибор, похоже, не принимает сохранённые ключи: связь есть, но обмен не начался. */
    private class StaleBondException(message: String, cause: Throwable) : IllegalStateException(message, cause)

    /**
     * Подключение с восстановлением сопряжения без участия пользователя:
     * 1) обычная попытка; если обмен не начался, сопряжение пока НЕ трогаем — сразу после включения
     *    питания прибор может оборвать связь и с исправными ключами;
     * 2) вторая попытка с теми же ключами; не вышло и она — ключи устарели, удаляем их;
     * 3) подключение с запросом PIN.
     * Если прибор прямо отказал по ключам, они удаляются сразу и шаг 2 пропускается.
     */
    @SuppressLint("MissingPermission")
    private suspend fun connectOrRepair(device: BluetoothDevice, nameHint: String?) {
        try {
            connect(device, nameHint, keepBond = true)
            return
        } catch (ex: StaleBondException) {
            AppLog.w("MeterBleClient", "Обмен не начался, сопряжение: ${bondStateName(device.bondState)} — пробуем ещё раз")
        }
        delay(REPAIR_DELAY_MS)
        if (device.bondState == BluetoothDevice.BOND_BONDED) {
            try {
                connect(device, nameHint, keepBond = false)
                AppLog.i("MeterBleClient", "Вторая попытка удалась с прежними ключами — прибор их не терял")
                return
            } catch (ex: StaleBondException) {
                // Ключи удалить не удалось — PIN система не спросит, повтор бесполезен.
                if (device.bondState != BluetoothDevice.BOND_NONE) throw ex
                AppLog.w("MeterBleClient", "Прибор не принимает прежние ключи — они удалены, запрашиваем PIN")
            }
            delay(REPAIR_DELAY_MS)
        }
        connect(device, nameHint, keepBond = false)
    }

    /** Подключение к устройству (UC-01/UC-02). BLUETOOTH_CONNECT запрашивает PairingScreen. */
    @SuppressLint("MissingPermission")
    private suspend fun connect(device: BluetoothDevice, nameHint: String?, keepBond: Boolean) {
        reconnectJob?.cancel()
        // Прошлое соединение (если его не закрыли) держало бы прибор занятым.
        gattManager?.let { releaseManager(it) }
        gattManager = null
        userInitiatedDisconnect = false
        staleDrops = 0
        bondRecovery.reset()
        _connectionState.value = ConnectionState.Connecting(device.address)
        AppLog.d("MeterBleClient", "Подключение к ${device.address}, состояние сопряжения в системе: ${bondStateName(device.bondState)}")
        // Запоздавшие события закрытого соединения не должны менять состояние нового, поэтому
        // каждое событие проверяет, что его менеджер всё ещё текущий.
        lateinit var manager: MeterGattManager
        fun ifCurrent(action: () -> Unit) {
            if (gattManager === manager) action()
        }
        manager = MeterGattManager(
            context,
            onStateChanged = { state ->
                ifCurrent {
                    // «Готово» от библиотеки без включённого notify — ещё не подключение: состояние
                    // выставит ensureExchangeReady(), когда обмен действительно станет возможен.
                    val premature = state is ConnectionState.Connected && !manager.exchangeReady
                    if (!premature) {
                        if (state is ConnectionState.Connected) staleDrops = 0
                        _connectionState.value = state
                    }
                }
            },
            onRssiRead = { rssi -> ifCurrent { _signalStrengthDbm.value = rssi } },
            onDisconnected = { reason -> ifCurrent { handleDisconnected(device, reason) } },
            onEncryptionFailure = { ifCurrent { handleStaleBond(device) } },
            nameHint = nameHint,
        )
        gattManager = manager
        initialConnect = true
        try {
            awaitConnectWatchingBond(manager, device, keepBond)
        } catch (ex: Throwable) {
            // Любая неудача, в том числе отмена: соединение закрываем всегда. Иначе оно жило в фоне,
            // прибор считал себя занятым и пропадал из поиска, пока его не удалят из Bluetooth.
            // Закрываем быстро: библиотека могла продолжать свои повторы и начать ещё одно сопряжение,
            // которое мешало следующей попытке (окно PIN закрывалось во время ввода).
            if (gattManager === manager) gattManager = null
            releaseManager(manager, FAILED_CLOSE_GUARD_MS)
            _connectionState.value = ConnectionState.Idle
            _signalStrengthDbm.value = null
            throw ex
        } finally {
            initialConnect = false
        }
    }

    /**
     * Разрывает связь и гарантированно освобождает GATT-клиент. Одного disconnect() мало: он встаёт
     * в очередь Nordic и ждёт, пока закончится текущая попытка подключения, а незакрытый клиент
     * удерживает соединение — прибор не рекламируется, и поиск его не видит.
     */
    @SuppressLint("MissingPermission")
    private fun releaseManager(manager: MeterGattManager, closeAfterMs: Long = CLOSE_GUARD_MS) {
        manager.disconnect().enqueue()
        clientScope.launch {
            delay(closeAfterMs)
            runCatching { manager.close() }
                .onFailure { AppLog.w("MeterBleClient", "Не удалось закрыть GATT: ${it.message}") }
        }
    }

    /**
     * Проверяет, что обмен действительно возможен, и при необходимости дожидается ввода PIN.
     * Раньше подключение считалось успешным и без включённого notify: приложение слало запросы,
     * не получало ответа и рвало связь, пока пользователь ещё вводил PIN — окно закрывалось само.
     */
    @SuppressLint("MissingPermission")
    private suspend fun ensureExchangeReady(manager: MeterGattManager, device: BluetoothDevice): Boolean {
        // Событие о включении notify приходит через главный поток и может чуть отстать.
        withTimeoutOrNull(READY_GRACE_MS) {
            while (!manager.exchangeReady && device.bondState != BluetoothDevice.BOND_BONDING) delay(50)
        }
        if (!manager.exchangeReady) {
            AppLog.d("MeterBleClient", "Обмен ещё не готов, сопряжение: ${bondStateName(device.bondState)} — ждём")
            withTimeoutOrNull(PAIRING_TIMEOUT_MS) {
                while (device.bondState == BluetoothDevice.BOND_BONDING) delay(200)
            }
            if (device.bondState != BluetoothDevice.BOND_BONDED) return false
            if (!withContext(dispatchers.io) { manager.enableNotifyBlocking() }) return false
        }
        if (gattManager !== manager) return false
        staleDrops = 0
        _connectionState.value = ConnectionState.Connected(device.address)
        return true
    }

    /**
     * Подключение с контролем сопряжения. Если пользователь нажал «Отмена» в системном окне PIN
     * (или ввёл неверный PIN), Android шлёт переход BONDING → NONE. Очередь Nordic при этом может
     * дойти до «готово» или перезапускать попытки (retry) — приложение тогда делало вид, что
     * подключилось, и снова просило PIN. Поэтому отказ от сопряжения ловим сами и сразу рвём
     * соединение без повторов.
     */
    @SuppressLint("MissingPermission")
    private suspend fun awaitConnectWatchingBond(manager: MeterGattManager, device: BluetoothDevice, keepBond: Boolean) {
        val bondRejected = CompletableDeferred<Unit>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
                val changed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                }
                if (changed?.address != device.address) return
                val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)
                val previous = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.ERROR)
                AppLog.d("MeterBleClient", "Сопряжение ${device.address}: $previous → $state")
                if (state == BluetoothDevice.BOND_NONE && previous == BluetoothDevice.BOND_BONDING) {
                    bondRejected.complete(Unit)
                }
            }
        }
        context.registerReceiver(receiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED))
        // await() у Nordic — блокирующий вызов, поэтому его гоним в отдельной корутине на IO и не
        // делаем дочерней: при отказе от сопряжения ждать его завершения нельзя, сначала рвём связь.
        // Прибор уже сопряжён — PIN не понадобится, долго ждать незачем. Иначе даём время ввести PIN.
        val connectTimeoutMs =
            if (device.bondState == BluetoothDevice.BOND_BONDED) CONNECT_TIMEOUT_MS else PAIRING_TIMEOUT_MS
        val connecting = clientScope.async(dispatchers.io) {
            manager.connect(device)
                .retry(3, 200)
                .useAutoConnect(false)
                // Без предела зависшее подключение держало прибор бесконечно.
                .timeout(connectTimeoutMs)
                .await()
        }
        try {
            try {
                select<Unit> {
                    connecting.onAwait { }
                    bondRejected.onAwait { throw BondRejectedException() }
                }
            } catch (ex: CancellationException) {
                connecting.cancel()
                throw ex
            }
            // Подключение могло завершиться раньше, чем дошла рассылка об отказе.
            if (bondRejected.isCompleted) throw BondRejectedException()
            if (!ensureExchangeReady(manager, device)) {
                if (bondRejected.isCompleted) throw BondRejectedException()
                throw IllegalStateException("Связь есть, но обмен с прибором не включился")
            }
        } catch (ex: BondRejectedException) {
            AppLog.w("MeterBleClient", "Сопряжение с ${device.address} отменено или не удалось — разрываем соединение")
            // Флаг ставим до disconnect(): иначе разрыв сочтётся неожиданным и запустит переподключение.
            userInitiatedDisconnect = true
            reconnectJob?.cancel()
            connecting.cancel()
            throw IllegalStateException(
                "Сопряжение не выполнено: окно ввода PIN-кода закрыто или PIN неверный. " +
                        "Повторите подключение и введите PIN-код прибора" +
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                            ". Если окно не появляется, выключите и включите Bluetooth"
                        } else {
                            ""
                        },
            )
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            val hint = bondRecovery.hint
            if (hint != null) {
                userInitiatedDisconnect = true
                throw IllegalStateException(hint)
            }
            // Nordic бросает RequestFailedException / DeviceDisconnectedException с техническим текстом
            // («Request failed with status 19»). Пользователю — понятная причина.
            val status = (ex as? RequestFailedException)?.status
            AppLog.w("MeterBleClient", "Подключение к ${device.address} не удалось: ${ex.javaClass.simpleName}: ${ex.message}, status=$status")
            userInitiatedDisconnect = true
            reconnectJob?.cancel()
            // Неверный PIN: прибор (19) или телефон (22) рвёт связь посреди сопряжения, либо шифрование
            // отклонено (5, 15). Ненастоящая связь после такой попытки остаётся в системе: следующее
            // подключение шло бы без запроса PIN и не работало — поэтому удаляем её, чтобы PIN спросили снова.
            val pairingFailed = status in PAIRING_FAILURE_STATUSES
            // Предел вышел, а окно PIN ещё открыто: прибор исправен, просто не успели ввести код.
            val pinTimedOut = !pairingFailed && device.bondState == BluetoothDevice.BOND_BONDING
            // Обрыв при исправном на вид сопряжении ещё не доказывает, что ключи устарели: сначала
            // проверяем второй попыткой (см. connectOrRepair), чтобы не спрашивать PIN зря.
            val keysRejected = bondRecovery.triggered || status in KEY_REJECTED_STATUSES
            if (keepBond && !keysRejected && device.bondState == BluetoothDevice.BOND_BONDED &&
                (manager.linkUpWithoutNotify || pairingFailed)
            ) {
                throw StaleBondException(STALE_BOND_MESSAGE, ex)
            }
            // Связь поднялась, но шифрованный обмен не состоялся, а система считает прибор сопряжённым:
            // на приборе сменили PIN / сбросили связь, ключи на телефоне устарели. Android 15 сам
            // не пересопрягает такой прибор, поэтому стираем связь сами и ЖДЁМ, пока система её
            // действительно удалит — иначе повтор (retry) успеет раньше и снова «увидит» старую связь.
            val staleBond = bondRecovery.triggered ||
                    (device.bondState == BluetoothDevice.BOND_BONDED && (manager.linkUpWithoutNotify || pairingFailed))
            if (staleBond) AppLog.w("MeterBleClient", "Прибор сопряжён, но обмен не состоялся — связь устарела, удаляем её")
            if (pairingFailed || staleBond) {
                if (removeBondQuietly(device)) awaitBondNone(device)
            }
            if (staleBond) throw StaleBondException(STALE_BOND_MESSAGE, ex)
            if (pinTimedOut) throw IllegalStateException(PIN_TIMEOUT_MESSAGE, ex)
            throw IllegalStateException(if (pairingFailed) WRONG_PIN_MESSAGE else CONNECT_FAILED_MESSAGE, ex)
        } finally {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    private class BondRejectedException : Exception()

    /** Удаляет сопряжение с прибором (скрытый метод removeBond); ошибки только пишет в лог. */
    @SuppressLint("MissingPermission")
    private fun removeBondQuietly(device: BluetoothDevice): Boolean = try {
        val removed = device.javaClass.getMethod("removeBond").invoke(device) as? Boolean ?: false
        AppLog.d("MeterBleClient", "removeBond(${device.address}): $removed")
        removed
    } catch (ex: Exception) {
        AppLog.w("MeterBleClient", "removeBond недоступен: ${ex.message}")
        false
    }

    /**
     * removeBond() только ставит удаление в очередь: система переходит в «не сопряжён» с задержкой.
     * Ждём этого (до [BOND_REMOVE_TIMEOUT_MS]), чтобы следующее подключение увидело BOND_NONE и само
     * запросило сопряжение (окно PIN).
     */
    @SuppressLint("MissingPermission")
    private suspend fun awaitBondNone(device: BluetoothDevice) {
        val done = withTimeoutOrNull(BOND_REMOVE_TIMEOUT_MS) {
            while (device.bondState != BluetoothDevice.BOND_NONE) delay(100)
            true
        } == true
        AppLog.d("MeterBleClient", "Ожидание удаления связи ${device.address}: ${if (done) "удалена" else "не дождались, состояние ${bondStateName(device.bondState)}"}")
    }

    private companion object {
        /**
         * Коды GATT, которыми заканчивается неудачное сопряжение: 19 (0x13) — прибор оборвал связь,
         * 22 (0x16) — оборвал телефон, 5 — недостаточно аутентификации, 15 (0x0F) — недостаточно шифрования.
         */
        val PAIRING_FAILURE_STATUSES = setOf(19, 22, 5, 15)

        /** Прямой отказ по ключам: 5 — нет аутентификации, 15 — нет шифрования. */
        val KEY_REJECTED_STATUSES = setOf(5, 15)

        /** Предел подключения к уже сопряжённому прибору. */
        const val CONNECT_TIMEOUT_MS = 15_000L

        /** Предел первого подключения вместе с вводом PIN в системном окне. */
        const val PAIRING_TIMEOUT_MS = 20_000L

        /** Через сколько после disconnect() GATT закрывается принудительно. */
        const val CLOSE_GUARD_MS = 2_000L

        /** То же после неудачного подключения: ждать нечего, а повторы библиотеки мешают новой попытке. */
        const val FAILED_CLOSE_GUARD_MS = 300L

        /** Сколько ждать события о включении notify после «готово» от библиотеки. */
        const val READY_GRACE_MS = 1_500L

        /** Пауза перед повторным подключением с PIN: прошлое соединение должно успеть закрыться. */
        const val REPAIR_DELAY_MS = 2_500L

        /** Столько обрывов подряд до начала шифрованного обмена считаем признаком устаревших ключей. */
        const val STALE_DROPS_LIMIT = 2

        /** Сколько ждать, пока система реально удалит связь после removeBond(). */
        const val BOND_REMOVE_TIMEOUT_MS = 3_000L

        const val STALE_BOND_MESSAGE =
            "Прибор не принял сохранённое сопряжение (возможно, на нём сменили PIN-код). " +
                    "Повторите подключение и введите актуальный PIN-код"

        const val WRONG_PIN_MESSAGE =
            "Не удалось выполнить сопряжение: неверный PIN-код. Проверьте PIN прибора и повторите подключение"

        const val PIN_TIMEOUT_MESSAGE =
            "Время ввода PIN-кода истекло. Повторите подключение и введите PIN-код прибора"

        const val CONNECT_FAILED_MESSAGE =
            "Не удалось подключиться к прибору. Проверьте, что он включён и находится рядом"
    }

    private fun bondStateName(state: Int): String = when (state) {
        BluetoothDevice.BOND_NONE -> "не сопряжён"
        BluetoothDevice.BOND_BONDING -> "идёт сопряжение"
        BluetoothDevice.BOND_BONDED -> "сопряжён"
        else -> "неизвестно ($state)"
    }

    /**
     * Прибор числится сопряжённым, но шифрованный обмен не состоялся — связь «битая». Порядок и
     * «один раз за подключение» — в [BondRecovery]; здесь только то, что требует Android:
     * удалить связь (скрытый метод removeBond: публичного аналога у Android нет) и разорвать GATT.
     */
    @SuppressLint("MissingPermission")
    private fun handleStaleBond(device: BluetoothDevice) {
        // Во время работы (не при первом подключении) PIN на лету не спросить: попытка
        // переподключения ограничена 10 с. Закрываем сеанс, PIN запросит следующее подключение.
        if (!initialConnect) {
            closeStaleSession(device)
            return
        }
        bondRecovery.onEncryptionFailure(
            removeBond = {
                try {
                    device.javaClass.getMethod("removeBond").invoke(device) as? Boolean ?: false
                } catch (ex: Exception) {
                    AppLog.w("MeterBleClient", "removeBond недоступен: ${ex.message}")
                    false
                }
            },
            // Разрываем GATT только после реального удаления связи (иначе повтор Nordic успеет раньше).
            dropConnection = {
                clientScope.launch {
                    awaitBondNone(device)
                    gattManager?.disconnect()?.enqueue()
                }
            },
        )
    }

    /**
     * Сопряжение устарело во время работы: закрывает связь без переподключений и удаляет ключи.
     * Состояние WrongPin видит ConnectionWatcherViewModel — он завершает сеанс и объясняет причину.
     */
    private fun closeStaleSession(device: BluetoothDevice) {
        userInitiatedDisconnect = true
        reconnectJob?.cancel()
        gattManager?.let { releaseManager(it) }
        gattManager = null
        _signalStrengthDbm.value = null
        _unexpectedDisconnects.tryEmit(Unit)
        _connectionState.value = ConnectionState.Error.WrongPin
        clientScope.launch { if (removeBondQuietly(device)) awaitBondNone(device) }
    }

    /**
     * Реакция на любой разрыв GATT. Решение «сам отключился или связь пропала» принимается здесь,
     * т.к. флаг userInitiatedDisconnect известен только клиенту. При неожиданном разрыве —
     * цикл прямого connect() к тому же устройству с растущей паузой (см. [reconnectWithBackoff]),
     * пока не получится или пользователь не нажмёт «Отключиться».
     */
    @SuppressLint("MissingPermission")
    private fun handleDisconnected(device: BluetoothDevice, reason: Int) {
        if (userInitiatedDisconnect) {
            _connectionState.value = ConnectionState.Idle
            return
        }
        // REASON_NOT_SUPPORTED — не разрыв, а отказ нашего isRequiredServiceSupported():
        // повтор ничего не изменит (раньше цикл бесконечно переподключался к такому прибору).
        if (reason == ConnectionObserver.REASON_NOT_SUPPORTED) {
            AppLog.e(
                "MeterBleClient",
                "Прибор $device не поддерживается: ни один известный профиль обмена не найден " +
                        "(см. isRequiredServiceSupported). Переподключение НЕ запускаем — оно ничего не изменит",
            )
            reconnectJob?.cancel()
            _connectionState.value = ConnectionState.Error.Other(
                "Прибор не поддерживается: на нём нет ожидаемого сервиса обмена данными"
            )
            return
        }
        // Первое подключение: повторы и ошибку обрабатывает awaitConnectWatchingBond. Второй цикл
        // параллельно ему только мешал бы.
        if (initialConnect) return
        // Связь поднимается, но прибор рвёт её до включения notify, хотя система считает его
        // сопряжённым. Один раз — обычная помеха; несколько подряд — ключи устарели (на приборе сменили
        // PIN). Дальше переподключаться бесполезно: закрываем сеанс, удаляем связь, и следующее
        // подключение запросит PIN.
        val suspicious = gattManager?.linkUpWithoutNotify == true && device.bondState == BluetoothDevice.BOND_BONDED
        staleDrops = if (suspicious) staleDrops + 1 else 0
        if (staleDrops >= STALE_DROPS_LIMIT) {
            AppLog.w("MeterBleClient", "Обмен не начинается $staleDrops раза подряд — сопряжение устарело")
            closeStaleSession(device)
            return
        }
        AppLog.w(
            "MeterBleClient",
            "Неожиданный разрыв связи (устройство вне радиуса действия/выключено?) — " +
                    "переходим в Reconnecting и переподключаемся к $device своим циклом",
        )
        _connectionState.value = ConnectionState.Reconnecting
        _unexpectedDisconnects.tryEmit(Unit)
        reconnectJob?.cancel()
        reconnectJob = clientScope.launch {
            // Забираем и обнуляем: пауза нужна один раз, перед первой попыткой этого цикла.
            val extraDelay = nextReconnectExtraDelayMs
            nextReconnectExtraDelayMs = 0
            reconnectWithBackoff(
                deviceLabel = device.toString(),
                extraDelayMs = extraDelay,
                isStopped = { userInitiatedDisconnect },
            ) {
                // gattManager == null: клиент уже отключён, цикл не нужен
                val manager = gattManager
                if (manager == null) {
                    false
                } else {
                    manager.connect(device)
                        .useAutoConnect(false)
                        .timeout(ReconnectTiming.ATTEMPT_TIMEOUT_MS)
                        .await()
                    val ready = ensureExchangeReady(manager, device)
                    // Без обмена связь бесполезна: рвём её, следующую попытку начнёт handleDisconnected().
                    if (!ready) manager.disconnect().enqueue()
                    ready
                }
            }
        }
    }

    /**
     * Принудительный разрыв GATT, когда протокольный уровень считает DLMS-сессию мёртвой
     * (DM-кадр, ответ без LLC-заголовка), а Android считает соединение рабочим — сам
     * onDeviceDisconnected() тогда не наступит. userInitiatedDisconnect не трогаем: разрыв идёт
     * по ветке «неожиданный» (Reconnecting + переподключение). [cold] — добавить паузу
     * [ReconnectTiming.COLD_COOLDOWN_MS] перед первой попыткой (см. nextReconnectExtraDelayMs).
     */
    @SuppressLint("MissingPermission")
    override fun forceReconnect(cold: Boolean) {
        if (cold) {
            AppLog.w(
                "MeterBleClient",
                "Принудительное «холодное» переподключение — несколько подряд циклов без данных, " +
                        "даём пульту паузу ${ReconnectTiming.COLD_COOLDOWN_MS}мс перед следующей попыткой",
            )
            nextReconnectExtraDelayMs = ReconnectTiming.COLD_COOLDOWN_MS
        } else {
            AppLog.w("MeterBleClient", "Принудительное переподключение — протокольный уровень счёл DLMS-сессию мёртвой при формально рабочем GATT")
        }
        gattManager?.disconnect()?.enqueue()
    }

    /** Подключение по MAC-адресу без сканирования; присутствие в эфире проверит уже connect(). */
    override suspend fun connectByAddress(address: String, nameHint: String?) {
        connectOrRepair(remoteDevice(address), nameHint)
    }

    private fun remoteDevice(address: String): BluetoothDevice =
        adapter?.getRemoteDevice(address)
            ?: throw IllegalStateException("Bluetooth недоступен на этом устройстве")

    /**
     * Подключение к прибору с ТОЧНО совпадающим серийным номером в имени (UC-02; см.
     * MeterDeviceName.matches). Если такого нет в эфире — ошибка: подключение к чужому прибору
     * недопустимо (команды уйдут на силовое оборудование). Возвращает найденный [BleDevice].
     */
    override suspend fun connectBySerialNumber(serialNumber: String, timeoutMs: Long): BleDevice {
        val wanted = MeterDeviceName.normalizeSerial(serialNumber)
            ?: throw IllegalArgumentException(
                "\"$serialNumber\" не похож на номер прибора учёта — ожидается до " +
                        "${MeterDeviceName.SERIAL_DIGITS} цифр (номер со счётчика) либо 13 цифр из имени устройства"
            )
        AppLog.d("MeterBleClient", "Поиск прибора учёта № $wanted в эфире (таймаут ${timeoutMs}мс)")
        val found = withTimeoutOrNull(timeoutMs) {
            scan().first { MeterDeviceName.matches(it.name, wanted) }
        } ?: throw IllegalStateException(
            "Прибор учёта № $wanted не найден за ${timeoutMs / 1000} с. Проверьте номер и " +
                    "убедитесь, что прибор включён и находится рядом"
        )
        AppLog.i("MeterBleClient", "Найден прибор учёта № $wanted: \"${found.name}\" (${found.address})")
        connectOrRepair(remoteDevice(found.address), found.name)
        return found
    }

    @SuppressLint("MissingPermission")
    override fun writeBytes(bytes: ByteArray) {
        gattManager?.writeRxCharacteristic(bytes)
    }

    /** Входящие кадры (notify TX-характеристики). */
    override fun incomingBytes(): Flow<ByteArray> = gattManager?.incomingBytes
        ?: throw IllegalStateException("Not connected — call connect() first")

    /** Асинхронно запрашивает RSSI активного соединения; без соединения ничего не делает. */
    @SuppressLint("MissingPermission")
    override fun requestRssiRead() {
        // readRssi() у BleManager protected — вызываем через обёртку внутри MeterGattManager.
        gattManager?.requestRssi()
    }

    /**
     * Явное отключение пользователем: автопереподключение не запускается. Флаг ставится до
     * disconnect(), т.к. onDeviceDisconnected() придёт асинхронно.
     */
    @SuppressLint("MissingPermission")
    override fun disconnect() {
        userInitiatedDisconnect = true
        reconnectJob?.cancel()
        gattManager?.let { releaseManager(it) }
        gattManager = null
        _connectionState.value = ConnectionState.Idle
        _signalStrengthDbm.value = null
    }
}