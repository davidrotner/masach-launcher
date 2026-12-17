package io.github.davidrotner.masach.ui

internal enum class NavDirection { Left, Right, Up, Down }

/**
 * D-pad movement in a grid whose rows are ordered by visual direction.
 * [rtl] is true when lower indexes are on the physical right (Hebrew UI), so
 * pressing Left moves to the next index. Edges clamp instead of wrapping.
 */
internal fun moveGridIndex(
    index: Int,
    count: Int,
    columns: Int,
    direction: NavDirection,
    rtl: Boolean = true,
): Int {
    if (count <= 0 || columns <= 0 || index !in 0 until count) return 0
    val row = index / columns
    val col = index % columns
    fun rowSize(targetRow: Int): Int {
        val start = targetRow * columns
        return (count - start).coerceIn(0, columns)
    }
    return when (direction) {
        NavDirection.Left -> {
            val targetCol = if (rtl) col + 1 else col - 1
            if (targetCol in 0 until rowSize(row)) row * columns + targetCol else index
        }
        NavDirection.Right -> {
            val targetCol = if (rtl) col - 1 else col + 1
            if (targetCol in 0 until rowSize(row)) row * columns + targetCol else index
        }
        NavDirection.Up -> if (row > 0) {
            val targetRow = row - 1
            targetRow * columns + col.coerceAtMost(rowSize(targetRow) - 1)
        } else index
        NavDirection.Down -> if (row < (count - 1) / columns) {
            val targetRow = row + 1
            targetRow * columns + col.coerceAtMost(rowSize(targetRow) - 1)
        } else index
    }
}

internal data class GridFocus(val row: Int, val col: Int)

/**
 * Pure D-pad scroll target for a vertically scrollable region such as long
 * release notes. [step] is a signed step count (+1 down, -1 up) and the result
 * is always clamped to `0..maxValue`.
 */
internal fun dpadScrollTarget(
    current: Int,
    maxValue: Int,
    stepPx: Int,
    step: Int,
): Int {
    if (maxValue <= 0) return 0
    val safeCurrent = current.coerceIn(0, maxValue)
    val safeStep = stepPx.coerceAtLeast(0).toLong() * step.toLong()
    return (safeCurrent.toLong() + safeStep)
        .coerceIn(0L, maxValue.toLong())
        .toInt()
}

/** D-pad movement for grids with a different number of keys in each row. */
internal fun moveGridFocus(
    focus: GridFocus,
    rowSizes: List<Int>,
    direction: NavDirection,
    rtl: Boolean = true,
): GridFocus {
    if (rowSizes.isEmpty()) return GridFocus(0, 0)
    val row = focus.row.coerceIn(0, rowSizes.lastIndex)
    val size = rowSizes[row].coerceAtLeast(1)
    val col = focus.col.coerceIn(0, size - 1)
    fun clampToRow(targetRow: Int, targetCol: Int): GridFocus {
        val targetSize = rowSizes[targetRow].coerceAtLeast(1)
        return GridFocus(targetRow, targetCol.coerceIn(0, targetSize - 1))
    }
    return when (direction) {
        NavDirection.Left -> clampToRow(row, if (rtl) col + 1 else col - 1)
        NavDirection.Right -> clampToRow(row, if (rtl) col - 1 else col + 1)
        NavDirection.Up -> if (row > 0) clampToRow(row - 1, col) else GridFocus(row, col)
        NavDirection.Down -> if (row < rowSizes.lastIndex) clampToRow(row + 1, col) else GridFocus(row, col)
    }
}
