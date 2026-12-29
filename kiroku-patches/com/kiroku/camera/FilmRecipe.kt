package com.kiroku.camera

/** Film-inspired creative profiles; these are original approximations, not proprietary stock emulations. */
data class FilmRecipe(
    val name: String,
    val saturation: Float,
    val contrast: Float,
    val warmth: Float = 0f,
    val greenBias: Float = 0f,
    val grain: Float = 0f,
    val halation: Float = 0f
) {
    companion object {
        val presets = listOf(
            FilmRecipe("Provia · Standard", 1.02f, 1.01f, grain = .018f),
            FilmRecipe("Velvia · Vivid", 1.28f, 1.12f, warmth = .012f, greenBias = -.004f, grain = .020f),
            FilmRecipe("Astia · Soft", 1.06f, .91f, warmth = .018f, greenBias = .004f, grain = .026f),
            FilmRecipe("Classic Chrome · inspired", .78f, 1.12f, warmth = -.018f, greenBias = .014f, grain = .034f, halation = .19f),
            FilmRecipe("Classic Negative · inspired", .98f, 1.14f, warmth = .028f, greenBias = -.012f, grain = .042f, halation = .25f),
            FilmRecipe("Acros · Mono", 0f, 1.12f, grain = .048f),
            FilmRecipe("Eterna · Soft Cinema", .76f, .88f, warmth = .012f, greenBias = .006f, grain = .030f, halation = .29f)
        )
    }
}
