package kr.jbscale.ci200weighbridge

import java.math.BigDecimal
import java.math.RoundingMode

data class NetResult(
    val base: Double,
    val lossWeight: Double,
    val lossPct: Double,
    val netWeight: Double
)

/** 계량 계산 (순수 Kotlin — JVM 단위 테스트에서 그대로 검증한다). */
object WeighMath {
    private val UNIT_TO_KG: Map<String, BigDecimal> = mapOf(
        "kg" to BigDecimal("1"),
        "t" to BigDecimal("1000"),
        "g" to BigDecimal("0.001"),
        "lb" to BigDecimal("0.45359237")
    )

    fun convertWeight(value: Double, fromUnit: String, toUnit: String): Double {
        val from = fromUnit.lowercase().ifEmpty { "kg" }
        val to = toUnit.lowercase().ifEmpty { "kg" }
        if (from == to) return value
        val f = UNIT_TO_KG[from] ?: throw IllegalArgumentException("unsupported unit: $from")
        val t = UNIT_TO_KG[to] ?: throw IllegalArgumentException("unsupported unit: $to")
        val kg = BigDecimal.valueOf(value).multiply(f)
        return kg.divide(t, 9, RoundingMode.HALF_UP).toDouble()
    }

    /** |1차 - 2차| (소수 3자리 반올림). */
    fun calcBaseWeight(firstWeight: Double, secondWeight: Double): Double {
        val diff = BigDecimal.valueOf(firstWeight).subtract(BigDecimal.valueOf(secondWeight)).abs()
        return diff.setScale(3, RoundingMode.HALF_UP).toDouble()
    }

    /**
     * 실중량 계산.
     *  base = |1차 - 2차|
     *  lossKg > 0 이면 그 kg 을 감량으로 우선 적용(최대 base)하고 감량%를 자동 계산한다.
     *  아니면 감량% * base / 100.
     *  net = max(0, base - loss)  (소수 3자리)
     */
    fun calcNet(
        firstWeight: Double,
        secondWeight: Double,
        lossPct: Double = 0.0,
        lossKg: Double = 0.0
    ): NetResult {
        val base = BigDecimal.valueOf(calcBaseWeight(firstWeight, secondWeight))
        var loss: BigDecimal
        var pctOut: Double
        if (lossKg > 0.0) {
            loss = BigDecimal.valueOf(lossKg)
            if (loss > base) loss = base
            loss = loss.setScale(3, RoundingMode.HALF_UP)
            pctOut = if (base.compareTo(BigDecimal.ZERO) > 0) {
                loss.multiply(BigDecimal(100)).divide(base, 4, RoundingMode.HALF_UP).toDouble()
            } else {
                0.0
            }
        } else {
            val pct = lossPct.coerceIn(0.0, 100.0)
            pctOut = pct
            loss = base.multiply(BigDecimal.valueOf(pct)).divide(BigDecimal(100), 3, RoundingMode.HALF_UP)
        }
        var net = base.subtract(loss)
        if (net < BigDecimal.ZERO) net = BigDecimal.ZERO
        net = net.setScale(3, RoundingMode.HALF_UP)
        return NetResult(
            base = base.toDouble(),
            lossWeight = loss.toDouble(),
            lossPct = pctOut,
            netWeight = net.toDouble()
        )
    }

    /** 금액 = 실중량(단가 단위로 환산) x 단가 (원 단위 반올림). 단가 0이면 0. */
    fun calcAmount(netWeight: Double, unit: String, priceUnit: String, unitPrice: Double): Long {
        if (unitPrice == 0.0) return 0L
        val u = unit.ifEmpty { "kg" }
        val pu = priceUnit.ifEmpty { u }
        val priced = convertWeight(netWeight, u, pu)
        return BigDecimal.valueOf(priced)
            .multiply(BigDecimal.valueOf(unitPrice))
            .setScale(0, RoundingMode.HALF_UP)
            .toLong()
    }
}
