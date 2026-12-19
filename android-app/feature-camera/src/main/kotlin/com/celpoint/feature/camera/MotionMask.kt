package com.celpoint.feature.camera

/**
 * Representa e serializa a máscara de zonas ignoradas (ROI invertida) na detecção de movimento.
 * Baseada no algoritmo MIT do Simple-Motion-Cam, operando em Kotlin/JVM puro.
 *
 * Formato serializado: `g<cols>x<rows>:<hex>`, MSB-first dentro de cada byte.
 */
object MotionMask {
    const val COARSE_COLS = 16
    const val COARSE_ROWS = 12
    const val FINE_COLS = 32
    const val FINE_ROWS = 24

    class Mask(val cols: Int, val rows: Int, val cells: BooleanArray) {
        init {
            require(cols > 0 && rows > 0) { "Dimensoes invalidas da mascara." }
            require(cells.size == cols * rows) { "Tamanho da mascara inconsistente." }
        }

        operator fun get(col: Int, row: Int): Boolean = cells[row * cols + col]

        fun withCell(col: Int, row: Int, ignored: Boolean): Mask {
            require(col in 0 until cols && row in 0 until rows) { "Celula fora da grade." }
            val copy = cells.copyOf()
            copy[row * cols + col] = ignored
            return Mask(cols, rows, copy)
        }

        fun count(): Int = cells.count { it }
        fun isEmpty(): Boolean = cells.none { it }
    }

    class DetectorMask(val cols: Int, val rows: Int, val cells: Set<Int>)

    fun empty(cols: Int = COARSE_COLS, rows: Int = COARSE_ROWS): Mask =
        Mask(cols, rows, BooleanArray(cols * rows))

    fun encode(mask: Mask): String {
        val total = mask.cols * mask.rows
        val bytes = ByteArray((total + 7) / 8)
        for (i in 0 until total) {
            if (mask.cells[i]) {
                val b = i ushr 3
                val bit = 7 - (i and 7)
                bytes[b] = (bytes[b].toInt() or (1 shl bit)).toByte()
            }
        }
        val hex = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        return "g${mask.cols}x${mask.rows}:$hex"
    }

    fun parseStrict(spec: String): Mask {
        val trimmed = spec.trim()
        val match = Regex("""^g(\d+)x(\d+):([0-9a-fA-F]+)$""").matchEntire(trimmed)
            ?: throw IllegalArgumentException("Formato de mascara invalido (esperado g<cols>x<rows>:<hex>).")
        val cols = match.groupValues[1].toIntOrNull()
            ?: throw IllegalArgumentException("Colunas invalidas.")
        val rows = match.groupValues[2].toIntOrNull()
            ?: throw IllegalArgumentException("Linhas invalidas.")
        require((cols == COARSE_COLS && rows == COARSE_ROWS) || (cols == FINE_COLS && rows == FINE_ROWS)) {
            "Grade suportada apenas em 16x12 ou 32x24."
        }
        val hex = match.groupValues[3]
        val expectedBytes = (cols * rows + 7) / 8
        require(hex.length == expectedBytes * 2) {
            "Comprimento hexadecimal da mascara incorreto."
        }
        val cells = BooleanArray(cols * rows)
        for (i in cells.indices) {
            val byteIdx = i ushr 3
            val b = hex.substring(byteIdx * 2, byteIdx * 2 + 2).toInt(16)
            val bit = 7 - (i and 7)
            cells[i] = (b and (1 shl bit)) != 0
        }
        return Mask(cols, rows, cells)
    }

    fun parseOrEmpty(spec: String): Mask =
        runCatching { parseStrict(spec) }.getOrElse { empty() }

    fun resample(mask: Mask, targetCols: Int, targetRows: Int): Mask {
        require((targetCols == COARSE_COLS && targetRows == COARSE_ROWS) ||
            (targetCols == FINE_COLS && targetRows == FINE_ROWS)) {
            "Grade destino deve ser 16x12 ou 32x24."
        }
        val out = BooleanArray(targetCols * targetRows)
        for (r in 0 until targetRows) {
            val sr = (r.toLong() * mask.rows / targetRows).toInt().coerceIn(0, mask.rows - 1)
            for (c in 0 until targetCols) {
                val sc = (c.toLong() * mask.cols / targetCols).toInt().coerceIn(0, mask.cols - 1)
                out[r * targetCols + c] = mask[sc, sr]
            }
        }
        return Mask(targetCols, targetRows, out)
    }

    /**
     * Converte a máscara da orientação de tela (o que o usuário vê) para a orientação
     * do buffer bruto do sensor (`ImageProxy.imageInfo.rotationDegrees`).
     */
    fun toDetectorCells(mask: Mask, rotationDegrees: Int): DetectorMask {
        val rot = normalizeRotation(rotationDegrees)
        val c = mask.cols
        val r = mask.rows
        val (dCols, dRows) = if (rot == 90 || rot == 270) r to c else c to r
        val out = HashSet<Int>()
        for (dr in 0 until dRows) {
            for (dc in 0 until dCols) {
                val (sc, sr) = when (rot) {
                    90 -> (c - 1 - dr) to dc
                    180 -> (c - 1 - dc) to (r - 1 - dr)
                    270 -> dr to (r - 1 - dc)
                    else -> dc to dr
                }
                if (mask[sc, sr]) out.add(dr * dCols + dc)
            }
        }
        return DetectorMask(dCols, dRows, out)
    }

    fun normalizeRotation(rotation: Int): Int {
        val r = ((rotation % 360) + 360) % 360
        return ((r + 45) / 90 % 4) * 90
    }
}
