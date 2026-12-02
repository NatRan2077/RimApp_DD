package ru.rim.dd.core.model

import java.time.Instant
enum class EnergyCategory { ACTIVE_IMPORT, ACTIVE_EXPORT, REACTIVE_Q1, REACTIVE_Q4, OTHER }

data class Reading(
    val obisId: String,
    val tariff: Int? = null,       // null — суммарное показание, 1..8 — номер тарифа (Т1..Т8)
    val valueKwh: Double,          // кВт·ч для ACTIVE_*, квар·ч для REACTIVE_* — см. category
    val timestamp: Instant,
    val unitLabel: String? = null,
    val isRdch: Boolean = false,
) {
    val category: EnergyCategory
        get() {
            val parts = obisId.split(".")
            if (parts.size != 6) return EnergyCategory.OTHER
            val n = parts.map { it.toIntOrNull() ?: return EnergyCategory.OTHER }
            if (n.any { it !in 0..255 }) return EnergyCategory.OTHER
            if (n[0] != 1) return EnergyCategory.OTHER   // группа A: 1 = электричество
            return when (n[2]) {
                1 -> EnergyCategory.ACTIVE_IMPORT
                2 -> EnergyCategory.ACTIVE_EXPORT
                3 -> EnergyCategory.REACTIVE_Q1
                4 -> EnergyCategory.REACTIVE_Q4
                else -> EnergyCategory.OTHER
            }
        }
}
