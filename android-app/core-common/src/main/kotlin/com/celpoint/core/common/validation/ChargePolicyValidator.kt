package com.celpoint.core.common.validation

import com.celpoint.core.common.model.ChargePolicyConfig

object ChargePolicyValidator {
    const val MIN_FLOOR = 20
    const val MAX_FLOOR = 90
    const val MIN_CEIL = 25
    const val MAX_CEIL = 95
    const val MIN_GAP = 5

    fun validate(config: ChargePolicyConfig): String? {
        if (config.minPercent !in MIN_FLOOR..MAX_FLOOR) {
            return "minPercent deve estar entre $MIN_FLOOR e $MAX_FLOOR."
        }
        if (config.maxPercent !in MIN_CEIL..MAX_CEIL) {
            return "maxPercent deve estar entre $MIN_CEIL e $MAX_CEIL."
        }
        if (config.maxPercent - config.minPercent < MIN_GAP) {
            return "A diferenca entre maxPercent e minPercent deve ser de pelo menos $MIN_GAP%."
        }
        return null
    }
}
