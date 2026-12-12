package ru.rim.dd.feature.network

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import ru.rim.dd.core.model.LineVoltages
import ru.rim.dd.core.model.PhaseValues
import ru.rim.dd.core.model.RelaySource
import ru.rim.dd.ui.components.DataCard
import ru.rim.dd.ui.components.Divider
import ru.rim.dd.ui.components.MonoText
import ru.rim.dd.ui.components.RimShapes
import ru.rim.dd.ui.components.ScreenHeader
import ru.rim.dd.ui.components.SectionLabel
import ru.rim.dd.ui.components.StatusChip
import ru.rim.dd.ui.components.formatNumber
import androidx.compose.foundation.clickable
import ru.rim.dd.ui.theme.RimError
import ru.rim.dd.ui.theme.RimFonts
import ru.rim.dd.ui.theme.RimSuccess
import ru.rim.dd.ui.theme.RimTheme
import ru.rim.dd.ui.theme.RimWarn

private const val NO_DATA = "Нет данных"

@Composable
fun NetworkScreen(showObis: Boolean, viewModel: NetworkViewModel = hiltViewModel()) {
    val params by viewModel.networkParams.collectAsState() // null — прибор не прислал параметров сети
    val relay by viewModel.relayState.collectAsState()
    val countdown by viewModel.turnOnCountdown.collectAsState()
    val isSending by viewModel.isSendingCommand.collectAsState()
    val p = RimTheme.palette
    var refreshing by remember { mutableStateOf(false) }
    var showTurnOnConfirmDialog by remember { mutableStateOf(false) }

    if (showTurnOnConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showTurnOnConfirmDialog = false },
            containerColor = p.cardSurface,
            shape = RimShapes.card,
            title = { Text("Включение реле", color = p.textPrimary, fontFamily = RimFonts.Raleway, fontWeight = FontWeight.Bold) },
            text = { Text("Вы уверены, что хотите включить реле?", color = p.textSecondary, fontSize = 16.sp) },
            confirmButton = {
                TextButton(onClick = {
                    showTurnOnConfirmDialog = false
                    viewModel.turnRelayOn()
                }) { Text("Да", color = p.accentText, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = {
                TextButton(onClick = { showTurnOnConfirmDialog = false }) { Text("Нет", color = p.textSecondary) }
            },
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(p.background)
            .verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 24.dp),
    ) {
        LaunchedEffect(refreshing) { if (refreshing) { kotlinx.coroutines.delay(900); refreshing = false } }
        ScreenHeader("Параметры сети", onRefresh = { refreshing = true; viewModel.refresh() }, refreshing = refreshing)

        // Нет ни напряжения, ни тока, ни мощности (например, в буфере прибора убраны все индикаторы):
        // лучше честное «Нет данных» в карточках, чем экран из нулей.
        val data = params
        if (data != null) {
            val phaseColors = listOf(p.accent, p.accent, p.accent)
            // Трёхфазный ПУ узнаём по тому, что пришла хоть одна фазная величина; фазы, по которым
            // данных нет, остаются карточками с надписью «Нет данных».
            val threePhase = (data.hasVoltage && data.voltage.hasAnyPhase) ||
                    (data.hasCurrent && data.current.hasAnyPhase) ||
                    (data.hasPower && data.power.hasAnyPhase)
            if (threePhase) {
                Row(Modifier.fillMaxWidth().padding(bottom = 20.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("A", "B", "C").forEachIndexed { i, ph ->
                        PhaseCard(
                            ph = ph,
                            voltage = if (data.hasVoltage) phaseValue(data.voltage, i) else null,
                            current = if (data.hasCurrent) phaseValue(data.current, i) else null,
                            voltageObis = listOf("1.0.32.7.0.255", "1.0.52.7.0.255", "1.0.72.7.0.255")[i],
                            currentObis = listOf("1.0.31.7.0.255", "1.0.51.7.0.255", "1.0.71.7.0.255")[i],
                            showObis = showObis,
                            color = phaseColors[i],
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
            else {
                Row(Modifier.fillMaxWidth().padding(bottom = 20.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SingleMetric(
                        "Напряжение",
                        if (data.hasVoltage) formatNumber(data.voltage.total, 2) else NO_DATA,
                        "В",
                        "1.0.12.7.0.255",
                        showObis,
                        p.accent,
                        data.hasVoltage && data.voltage.total < 50 && data.voltage.total > 0,
                        Modifier.weight(1f)
                    )
                    SingleMetric(
                        "Ток",
                        if (data.hasCurrent) formatNumber(data.current.total, 3) else NO_DATA,
                        "А",
                        "1.0.11.7.0.255",
                        showObis,
                        p.accent,
                        false,
                        Modifier.weight(1f)
                    )
                }
            }

            SectionLabel("Мощность")
            DataCard {
                PowerRow("Активная", if (data.hasPower) formatNumber(data.power.total, 3) else "—", "кВт", "1.0.1.7.0.255", showObis)
                RowDivider()
                PowerRow("Реактивная", data.reactivePowerKvar?.let { formatNumber(it, 3) } ?: "—", "квар", "1.0.3.7.0.255", showObis)
                // Полная мощность: строки нет, пока прибор не прислал 1.0.9.7.0.255.
                data.apparentPowerKva?.let {
                    RowDivider()
                    PowerRow("Полная", formatNumber(it, 3), "кВА", "1.0.9.7.0.255", showObis)
                }
                if (threePhase) {
                    if (data.hasPower && data.power.hasAnyPhase) {
                        RowDivider()
                        PhasePowerBlock("Активная по фазам, кВт", "1.0.21/41/61.7.0.255", data.power, showObis)
                    }
                    data.reactivePowerPhases?.takeIf { it.hasAnyPhase }?.let {
                        RowDivider()
                        PhasePowerBlock("Реактивная по фазам, квар", "1.0.23/43/63.7.0.255", it, showObis)
                    }
                    data.apparentPowerPhases?.takeIf { it.hasAnyPhase }?.let {
                        RowDivider()
                        PhasePowerBlock("Полная по фазам, кВА", "1.0.29/49/69.7.0.255", it, showObis)
                    }
                }
            }
        } else {
            // Прибор параметров сети не прислал: в карточках «Нет данных», в мощности прочерки.
            Row(Modifier.fillMaxWidth().padding(bottom = 20.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SingleMetric("Напряжение", NO_DATA, "В", "1.0.12.7.0.255", showObis, p.accent, false, Modifier.weight(1f))
                SingleMetric("Ток", NO_DATA, "А", "1.0.11.7.0.255", showObis, p.accent, false, Modifier.weight(1f))
            }

            SectionLabel("Мощность")
            DataCard {
                PowerRow("Активная", "—", "кВт", "1.0.1.7.0.255", showObis)
                RowDivider()
                PowerRow("Реактивная", "—", "квар", "1.0.3.7.0.255", showObis)
                RowDivider()
                PowerRow("Полная", "—", "кВА", "1.0.9.7.0.255", showObis)
            }
        }

        Box(Modifier.padding(top = 4.dp))
        SectionLabel("Дополнительно")
        DataCard {
            if (data != null) {
                data.neutralCurrentA?.let {
                    ExtraRow("Ток нейтрали", "${formatNumber(it, 3)} А", "1.0.91.7.0.255", showObis)
                    RowDivider()
                }
                // cos φ и линейные напряжения: строк нет, пока прибор не прислал значения.
                data.cosPhi?.let { cp ->
                    ExtraRow("cos φ", formatNumber(cp.total, 3), "1.0.13.7.0.255", showObis)
                    RowDivider()
                    if (cp.isThreePhase) {
                        ExtraRow("cos φ A / B / C", "${formatNumber(cp.l1 ?: 0.0, 3)} / ${formatNumber(cp.l2 ?: 0.0, 3)} / ${formatNumber(cp.l3 ?: 0.0, 3)}", "1.0.33/53/73.7.0.255", showObis)
                        RowDivider()
                    }
                }
                data.lineVoltages?.let { lv ->
                    if (lv.l12 != null || lv.l23 != null || lv.l13 != null) {
                        LineVoltagesBlock(lv, if (lv.legacyCodes) "1.0.12.7.1/2/3.255" else "1.0.124/125/126.7.0.255", showObis)
                        RowDivider()
                    }
                }
                data.frequencyHz?.let {
                    ExtraRow("Частота", "${formatNumber(it, 2)} Гц", "1.0.14.7.0.255", showObis)
                    RowDivider()
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                LabelWithObis("Реле", "0.0.96.3.10.255", showObis)
                when {
                    relay.source == RelaySource.UNKNOWN -> StatusChip("НЕИЗВЕСТНО", p.textSecondary)
                    relay.isOn -> StatusChip("ВКЛЮЧЕНО", RimSuccess)
                    relay.remoteTurnOnAllowed -> StatusChip("ГОТОВ К ВКЛЮЧЕНИЮ", RimWarn)
                    else -> StatusChip("ОТКЛЮЧЕНО", RimError)
                }
            }
            RowDivider()
            val isReady = !relay.isOn && relay.remoteTurnOnAllowed
            val isCountingDown = countdown != null
            val buttonEnabled = isReady && !isCountingDown && !isSending

            val buttonText = when {
                isCountingDown -> "Включение ($countdown с)"
                isSending -> "Включение..."
                else -> "Включить реле"
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RimShapes.card)
                    .background(
                        if (buttonEnabled) p.accent
                        else if (p.dark) Color.White.copy(alpha = 0.08f)
                        else Color.Black.copy(alpha = 0.07f)
                    )
                    .clickable(enabled = buttonEnabled) { showTurnOnConfirmDialog = true }
                    .padding(vertical = 14.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = buttonText,
                    color = if (buttonEnabled) Color.White else p.textFaint,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            if (isCountingDown) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp)
                        .clip(RimShapes.card)
                        .border(1.dp, RimError, RimShapes.card)
                        .clickable { viewModel.cancelTurnOn() }
                        .padding(vertical = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "Отменить",
                        color = RimError,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}

/** Значение фазы; null — по этой фазе данных нет (в карточке будет «Нет данных»). */
private fun phaseValue(pv: PhaseValues, index: Int): Double? = when (index) {
    0 -> pv.l1
    1 -> pv.l2
    else -> pv.l3
}

/** Карточка фазы/метрики: тонкая рамка и фирменная полоса сверху, скругление 4 dp. */
private fun Modifier.accentCard(color: Color, surface: Color, border: Color): Modifier = this
    .clip(RimShapes.card)
    .background(surface)
    .border(1.dp, border, RimShapes.card)
    .drawBehind { drawRect(color, size = androidx.compose.ui.geometry.Size(size.width, 4.dp.toPx())) }


@Composable
private fun PhaseCard(
    ph: String, voltage: Double?, current: Double?,
    voltageObis: String, currentObis: String, showObis: Boolean,
    color: Color, modifier: Modifier,
) {
    val p = RimTheme.palette
    Column(
        modifier = modifier
            .accentCard(color, p.cardSurface, p.border)
            .padding(start = 4.dp, end = 4.dp, top = 14.dp, bottom = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text("Фаза $ph", color = p.accentText, fontSize = 17.sp, fontWeight = FontWeight.ExtraBold, fontFamily = RimFonts.Raleway)
        Text("U, В", color = p.textSecondary, fontSize = 14.sp, modifier = Modifier.padding(top = 6.dp))
        if (voltage == null) PhaseNoData()
        else MonoText(formatNumber(voltage, 1), color = if (voltage in 0.001..50.0) RimError else p.textPrimary, fontSize = 30.sp, weight = FontWeight.SemiBold)
        if (showObis) ObisCaption(voltageObis)
        Text("I, А", color = p.textSecondary, fontSize = 14.sp, modifier = Modifier.padding(top = 6.dp))
        if (current == null) PhaseNoData()
        else MonoText(formatNumber(current, 3), color = p.textPrimary, fontSize = 23.sp, weight = FontWeight.SemiBold)
        if (showObis) ObisCaption(currentObis)
    }
}

/** «Нет данных» в узкой карточке фазы. */
@Composable
private fun PhaseNoData() {
    Text("Нет данных", color = RimTheme.palette.textSecondary, fontSize = 14.sp, modifier = Modifier.padding(vertical = 8.dp))
}

@Composable
private fun SingleMetric(label: String, value: String, unit: String, obis: String, showObis: Boolean, color: Color, warn: Boolean, modifier: Modifier) {
    val p = RimTheme.palette
    Column(
        modifier = modifier
            .accentCard(color, p.cardSurface, p.border)
            .padding(start = 16.dp, end = 16.dp, top = 18.dp, bottom = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("$label, $unit", color = p.textSecondary, fontSize = 15.sp)
        MonoText(
            value,
            color = if (warn) RimError else if (value == NO_DATA) p.textSecondary else p.textPrimary,
            fontSize = if (value == NO_DATA) 20.sp else 34.sp,
            weight = FontWeight.SemiBold,
            modifier = Modifier.padding(top = if (value == NO_DATA) 14.dp else 4.dp, bottom = if (value == NO_DATA) 10.dp else 0.dp),
        )
        if (showObis) MonoText(obis, color = p.textFaint, fontSize = 12.sp, weight = FontWeight.Normal)
    }
}

@Composable
private fun RowDivider() {
    Divider(Modifier.padding(vertical = 10.dp))
}

@Composable
private fun LabelWithObis(label: String, obis: String, showObis: Boolean) {
    Column {
        Text(label, color = RimTheme.palette.textSecondary, fontSize = 16.sp)
        if (showObis) MonoText(obis, color = RimTheme.palette.textFaint, fontSize = 12.sp, weight = FontWeight.Normal)
    }
}

@Composable
private fun PowerRow(label: String, value: String, unit: String, obis: String, showObis: Boolean) {
    val p = RimTheme.palette
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        LabelWithObis(label, obis, showObis)
        Row(verticalAlignment = Alignment.Bottom) {
            MonoText(value, color = p.textPrimary, fontSize = 24.sp, weight = FontWeight.SemiBold)
            Text(" $unit", color = p.textSecondary, fontSize = 15.sp, modifier = Modifier.padding(bottom = 3.dp))
        }
    }
}

/**
 * Строка «название — значение». Название занимает остаток ширины (weight), поэтому слово не
 * «ломается» по буквам, когда значение длинное; длинное значение (cos φ по трём фазам) мельче.
 */
@Composable
private fun ExtraRow(label: String, value: String, obis: String, showObis: Boolean) {
    val p = RimTheme.palette
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f).padding(end = 8.dp)) { LabelWithObis(label, obis, showObis) }
        MonoText(value, color = p.textPrimary, fontSize = if (value.length > 12) 17.sp else 22.sp, weight = FontWeight.SemiBold)
    }
}

/** Мощность по фазам A / B / C: три колонки; фаза без данных остаётся колонкой с «Нет данных». */
@Composable
private fun PhasePowerBlock(label: String, obis: String, values: PhaseValues, showObis: Boolean) {
    val p = RimTheme.palette
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        LabelWithObis(label, obis, showObis)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("A", "B", "C").forEachIndexed { i, name ->
                val v = phaseValue(values, i)
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(name, color = p.textSecondary, fontSize = 14.sp)
                    if (v == null) {
                        Text("Нет данных", color = p.textFaint, fontSize = 13.sp, modifier = Modifier.padding(top = 3.dp))
                    } else {
                        MonoText(formatNumber(v, 3), color = p.textPrimary, fontSize = 20.sp, weight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

/** Линейные напряжения трёхфазного ПУ: три колонки L1–L2 / L2–L3 / L1–L3 вместо трёх длинных строк. */
@Composable
private fun LineVoltagesBlock(lv: LineVoltages, obis: String, showObis: Boolean) {
    val p = RimTheme.palette
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        LabelWithObis("Линейные напряжения, В", obis, showObis)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("L1–L2" to lv.l12, "L2–L3" to lv.l23, "L1–L3" to lv.l13).forEach { (name, value) ->
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(name, color = p.textSecondary, fontSize = 14.sp)
                    MonoText(value?.let { formatNumber(it, 1) } ?: "—", color = p.textPrimary, fontSize = 22.sp, weight = FontWeight.SemiBold)
                }
            }
        }
    }
}
//костылечек
@Composable
private fun ObisCaption(obis: String) {
    Text(
        text = obis,
        color = RimTheme.palette.textFaint,
        fontSize = 9.sp,
        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
        maxLines = 1,
        softWrap = false,
    )
}