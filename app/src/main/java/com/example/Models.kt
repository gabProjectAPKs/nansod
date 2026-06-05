package com.example

data class SudokuSolution(
    val originalGrid: Array<IntArray>,  // [9][9], 0 = blank cell
    val solvedGrid:   Array<IntArray>   // [9][9], all filled
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false

        other as SudokuSolution

        if (!originalGrid.contentDeepEquals(other.originalGrid)) return false
        if (!solvedGrid.contentDeepEquals(other.solvedGrid)) return false

        return true
    }

    override fun hashCode(): Int {
        var result = originalGrid.contentDeepHashCode()
        result = 31 * result + solvedGrid.contentDeepHashCode()
        return result
    }
}

data class CellSolution(
    val row: Int,   // 1-indexed
    val col: Int,   // 1-indexed
    val digit: Int  // 1–9
)
