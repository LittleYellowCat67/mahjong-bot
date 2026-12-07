package com.mujie.jellybot

import kotlin.math.roundToInt

/**
 * Template-matching reader for the white numbers printed on jellies and on the belt counter.
 * ML Kit is poor at single digits ("0", "3"), so ammo is read here instead.
 * Templates were built from real Jelly Busters screenshots (9 = 6 rotated by 180°).
 * Feature: white-pixel coverage on a 14x10 grid of each digit's bounding box + aspect ratio.
 */
object Digits {
    private val T: List<Pair<String, Pair<FloatArray, Float>>> = listOf(
        "0" to (floatArrayOf(0.00f, 0.00f, 0.34f, 0.76f, 0.96f, 0.92f, 0.73f, 0.25f, 0.00f, 0.00f, 0.00f, 0.54f, 0.99f, 1.00f, 1.00f, 1.00f, 1.00f, 0.99f, 0.37f, 0.00f, 0.23f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.95f, 0.09f, 0.61f, 1.00f, 1.00f, 0.78f, 0.22f, 0.26f, 0.88f, 1.00f, 1.00f, 0.48f, 0.82f, 1.00f, 0.98f, 0.11f, 0.00f, 0.00f, 0.30f, 1.00f, 1.00f, 0.80f, 0.99f, 1.00f, 0.76f, 0.00f, 0.00f, 0.00f, 0.05f, 1.00f, 1.00f, 0.97f, 1.00f, 1.00f, 0.70f, 0.00f, 0.00f, 0.00f, 0.00f, 0.93f, 1.00f, 1.00f, 1.00f, 1.00f, 0.70f, 0.00f, 0.00f, 0.00f, 0.00f, 0.96f, 1.00f, 1.00f, 0.98f, 1.00f, 0.80f, 0.00f, 0.00f, 0.00f, 0.07f, 1.00f, 1.00f, 0.96f, 0.80f, 1.00f, 0.98f, 0.14f, 0.00f, 0.00f, 0.41f, 1.00f, 1.00f, 0.74f, 0.56f, 1.00f, 1.00f, 0.88f, 0.37f, 0.40f, 0.92f, 1.00f, 1.00f, 0.42f, 0.14f, 0.98f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.87f, 0.02f, 0.00f, 0.34f, 0.95f, 1.00f, 1.00f, 1.00f, 1.00f, 0.94f, 0.21f, 0.00f, 0.00f, 0.00f, 0.21f, 0.82f, 0.99f, 0.98f, 0.72f, 0.13f, 0.00f, 0.00f) to 0.854f),
        "1" to (floatArrayOf(0.47f, 0.90f, 0.97f, 1.00f, 1.00f, 1.00f, 0.97f, 0.93f, 0.80f, 0.33f, 0.97f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.73f, 0.27f, 0.67f, 0.90f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.93f, 0.00f, 0.00f, 0.00f, 0.77f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.00f, 0.00f, 0.00f, 0.60f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.00f, 0.00f, 0.00f, 0.60f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.00f, 0.00f, 0.00f, 0.60f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.00f, 0.00f, 0.00f, 0.60f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.00f, 0.00f, 0.00f, 0.60f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.00f, 0.00f, 0.00f, 0.60f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.00f, 0.00f, 0.00f, 0.60f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.00f, 0.00f, 0.00f, 0.60f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.00f, 0.00f, 0.00f, 0.47f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.73f, 0.00f, 0.00f, 0.00f, 0.00f, 0.60f, 0.95f, 1.00f, 0.95f, 0.60f, 0.10f) to 0.437f),
        "2" to (floatArrayOf(0.00f, 0.28f, 0.69f, 0.83f, 0.97f, 0.92f, 0.75f, 0.36f, 0.03f, 0.00f, 0.50f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.69f, 0.03f, 0.92f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.36f, 0.81f, 0.69f, 0.28f, 0.17f, 0.25f, 0.78f, 1.00f, 1.00f, 1.00f, 0.50f, 0.08f, 0.03f, 0.00f, 0.00f, 0.00f, 0.22f, 1.00f, 1.00f, 1.00f, 0.50f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.39f, 1.00f, 1.00f, 1.00f, 0.17f, 0.00f, 0.00f, 0.00f, 0.00f, 0.07f, 0.89f, 1.00f, 1.00f, 0.62f, 0.00f, 0.00f, 0.00f, 0.00f, 0.14f, 0.78f, 1.00f, 1.00f, 0.75f, 0.06f, 0.00f, 0.00f, 0.00f, 0.22f, 0.89f, 1.00f, 1.00f, 0.72f, 0.03f, 0.00f, 0.00f, 0.00f, 0.35f, 0.94f, 1.00f, 1.00f, 0.51f, 0.00f, 0.00f, 0.00f, 0.00f, 0.31f, 1.00f, 1.00f, 1.00f, 0.83f, 0.25f, 0.25f, 0.25f, 0.14f, 0.00f, 0.90f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.78f, 0.92f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.94f, 0.29f, 0.92f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.96f, 0.54f) to 0.761f),
        "3" to (floatArrayOf(0.00f, 0.28f, 0.67f, 0.89f, 1.00f, 0.96f, 0.72f, 0.33f, 0.00f, 0.00f, 0.29f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.67f, 0.00f, 0.62f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.22f, 0.42f, 0.83f, 0.33f, 0.06f, 0.00f, 0.54f, 1.00f, 1.00f, 1.00f, 0.33f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 1.00f, 1.00f, 1.00f, 0.22f, 0.00f, 0.00f, 0.00f, 0.17f, 0.17f, 0.50f, 1.00f, 1.00f, 0.67f, 0.00f, 0.00f, 0.00f, 0.42f, 1.00f, 1.00f, 1.00f, 1.00f, 0.72f, 0.00f, 0.00f, 0.00f, 0.00f, 0.39f, 0.83f, 0.89f, 1.00f, 1.00f, 1.00f, 0.67f, 0.06f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.21f, 0.94f, 1.00f, 1.00f, 0.61f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.72f, 1.00f, 1.00f, 1.00f, 0.71f, 0.61f, 0.33f, 0.17f, 0.17f, 0.42f, 1.00f, 1.00f, 1.00f, 0.89f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.44f, 0.58f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.94f, 0.44f, 0.00f, 0.06f, 0.42f, 0.75f, 0.75f, 0.83f, 0.75f, 0.50f, 0.17f, 0.00f, 0.00f) to 0.790f),
        "4" to (floatArrayOf(0.00f, 0.00f, 0.00f, 0.00f, 0.36f, 0.87f, 1.00f, 0.75f, 0.06f, 0.00f, 0.00f, 0.00f, 0.00f, 0.29f, 1.00f, 1.00f, 1.00f, 1.00f, 0.38f, 0.00f, 0.00f, 0.00f, 0.00f, 0.85f, 1.00f, 1.00f, 1.00f, 1.00f, 0.50f, 0.00f, 0.00f, 0.00f, 0.47f, 1.00f, 1.00f, 0.81f, 1.00f, 1.00f, 0.50f, 0.00f, 0.00f, 0.14f, 0.97f, 1.00f, 0.79f, 0.25f, 1.00f, 1.00f, 0.50f, 0.00f, 0.00f, 0.56f, 1.00f, 1.00f, 0.19f, 0.25f, 1.00f, 1.00f, 0.50f, 0.00f, 0.09f, 1.00f, 1.00f, 0.72f, 0.00f, 0.25f, 1.00f, 1.00f, 0.50f, 0.00f, 0.62f, 1.00f, 1.00f, 0.33f, 0.00f, 0.25f, 1.00f, 1.00f, 0.50f, 0.00f, 0.96f, 1.00f, 1.00f, 0.88f, 0.83f, 0.92f, 1.00f, 1.00f, 0.94f, 0.64f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.42f, 0.87f, 0.92f, 0.92f, 0.92f, 0.96f, 1.00f, 1.00f, 0.98f, 0.67f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.44f, 1.00f, 1.00f, 0.50f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.31f, 1.00f, 1.00f, 0.46f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.06f, 0.94f, 1.00f, 0.12f, 0.00f) to 0.895f),
        "5" to (floatArrayOf(0.19f, 0.94f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.94f, 0.39f, 0.31f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.75f, 0.31f, 1.00f, 1.00f, 1.00f, 0.86f, 0.83f, 0.83f, 0.83f, 0.78f, 0.33f, 0.31f, 1.00f, 1.00f, 0.69f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.38f, 1.00f, 1.00f, 0.58f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.44f, 1.00f, 1.00f, 0.83f, 0.64f, 0.67f, 0.64f, 0.50f, 0.08f, 0.00f, 0.34f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.88f, 0.08f, 0.08f, 0.56f, 0.64f, 0.53f, 0.58f, 0.81f, 1.00f, 1.00f, 1.00f, 0.61f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.81f, 1.00f, 1.00f, 0.89f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.69f, 1.00f, 1.00f, 0.94f, 0.73f, 0.47f, 0.25f, 0.00f, 0.08f, 0.53f, 1.00f, 1.00f, 1.00f, 0.78f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.22f, 0.65f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.89f, 0.33f, 0.00f, 0.06f, 0.54f, 0.83f, 0.96f, 0.92f, 0.83f, 0.50f, 0.04f, 0.00f, 0.00f) to 0.770f),
        "6" to (floatArrayOf(0.00f, 0.00f, 0.11f, 0.56f, 0.89f, 1.00f, 1.00f, 0.67f, 0.22f, 0.00f, 0.00f, 0.33f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.22f, 0.17f, 1.00f, 1.00f, 1.00f, 0.89f, 0.67f, 0.67f, 0.89f, 1.00f, 0.22f, 0.50f, 1.00f, 1.00f, 0.67f, 0.00f, 0.00f, 0.00f, 0.00f, 0.33f, 0.00f, 0.75f, 1.00f, 1.00f, 0.17f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.92f, 1.00f, 1.00f, 0.00f, 0.00f, 0.33f, 0.33f, 0.22f, 0.00f, 0.00f, 1.00f, 1.00f, 0.89f, 0.67f, 0.89f, 0.83f, 1.00f, 1.00f, 0.89f, 0.11f, 1.00f, 1.00f, 1.00f, 0.67f, 0.00f, 0.00f, 0.67f, 1.00f, 1.00f, 0.67f, 1.00f, 1.00f, 1.00f, 0.00f, 0.00f, 0.00f, 0.00f, 1.00f, 1.00f, 1.00f, 0.88f, 1.00f, 1.00f, 0.00f, 0.00f, 0.00f, 0.00f, 1.00f, 1.00f, 1.00f, 0.67f, 1.00f, 1.00f, 0.44f, 0.00f, 0.00f, 0.44f, 1.00f, 1.00f, 0.89f, 0.33f, 1.00f, 1.00f, 1.00f, 0.67f, 0.67f, 1.00f, 1.00f, 1.00f, 0.44f, 0.00f, 0.56f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.67f, 0.00f, 0.00f, 0.00f, 0.33f, 1.00f, 1.00f, 1.00f, 1.00f, 0.33f, 0.00f, 0.00f) to 0.821f),
        "7" to (floatArrayOf(0.42f, 0.89f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.89f, 0.67f, 0.56f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.67f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.89f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.33f, 1.00f, 1.00f, 1.00f, 0.56f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.78f, 1.00f, 1.00f, 1.00f, 0.11f, 0.00f, 0.00f, 0.00f, 0.00f, 0.22f, 1.00f, 1.00f, 1.00f, 0.56f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.67f, 1.00f, 1.00f, 1.00f, 0.33f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.89f, 1.00f, 1.00f, 0.89f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.44f, 1.00f, 1.00f, 1.00f, 0.44f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.89f, 1.00f, 1.00f, 0.89f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.44f, 1.00f, 1.00f, 1.00f, 0.56f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.89f, 1.00f, 1.00f, 1.00f, 0.11f, 0.00f, 0.00f, 0.00f, 0.00f, 0.22f, 1.00f, 1.00f, 1.00f, 0.33f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.67f, 1.00f, 0.33f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f) to 0.775f),
        "8" to (floatArrayOf(0.00f, 0.22f, 0.78f, 1.00f, 1.00f, 1.00f, 1.00f, 0.56f, 0.11f, 0.00f, 0.25f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.89f, 0.11f, 0.67f, 1.00f, 1.00f, 0.67f, 0.00f, 0.08f, 0.89f, 1.00f, 1.00f, 0.56f, 0.75f, 1.00f, 1.00f, 0.00f, 0.00f, 0.00f, 0.33f, 1.00f, 1.00f, 0.67f, 0.58f, 1.00f, 1.00f, 0.11f, 0.00f, 0.00f, 0.44f, 1.00f, 1.00f, 0.44f, 0.08f, 0.89f, 1.00f, 0.89f, 0.44f, 0.50f, 1.00f, 1.00f, 0.67f, 0.00f, 0.00f, 0.33f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.00f, 0.00f, 0.25f, 0.89f, 1.00f, 1.00f, 0.67f, 0.75f, 1.00f, 1.00f, 0.78f, 0.11f, 0.75f, 1.00f, 1.00f, 0.11f, 0.00f, 0.00f, 0.44f, 1.00f, 1.00f, 0.67f, 1.00f, 1.00f, 0.67f, 0.00f, 0.00f, 0.00f, 0.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.11f, 0.00f, 0.00f, 0.44f, 1.00f, 1.00f, 1.00f, 0.67f, 1.00f, 1.00f, 0.89f, 0.67f, 0.75f, 1.00f, 1.00f, 1.00f, 0.56f, 0.08f, 0.78f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.56f, 0.00f, 0.00f, 0.00f, 0.33f, 0.50f, 0.83f, 0.75f, 0.50f, 0.17f, 0.00f, 0.00f) to 0.800f),
        "9" to (floatArrayOf(0.00f, 0.00f, 0.33f, 1.00f, 1.00f, 1.00f, 1.00f, 0.33f, 0.00f, 0.00f, 0.00f, 0.67f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.56f, 0.00f, 0.44f, 1.00f, 1.00f, 1.00f, 0.67f, 0.67f, 1.00f, 1.00f, 1.00f, 0.33f, 0.89f, 1.00f, 1.00f, 0.44f, 0.00f, 0.00f, 0.44f, 1.00f, 1.00f, 0.67f, 1.00f, 1.00f, 1.00f, 0.00f, 0.00f, 0.00f, 0.00f, 1.00f, 1.00f, 0.88f, 1.00f, 1.00f, 1.00f, 0.00f, 0.00f, 0.00f, 0.00f, 1.00f, 1.00f, 1.00f, 0.67f, 1.00f, 1.00f, 0.67f, 0.00f, 0.00f, 0.67f, 1.00f, 1.00f, 1.00f, 0.11f, 0.89f, 1.00f, 1.00f, 0.83f, 0.89f, 0.67f, 0.89f, 1.00f, 1.00f, 0.00f, 0.00f, 0.22f, 0.33f, 0.33f, 0.00f, 0.00f, 1.00f, 1.00f, 0.92f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.17f, 1.00f, 1.00f, 0.75f, 0.00f, 0.33f, 0.00f, 0.00f, 0.00f, 0.00f, 0.67f, 1.00f, 1.00f, 0.50f, 0.22f, 1.00f, 0.89f, 0.67f, 0.67f, 0.89f, 1.00f, 1.00f, 1.00f, 0.17f, 0.22f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 1.00f, 0.33f, 0.00f, 0.00f, 0.22f, 0.67f, 1.00f, 1.00f, 0.89f, 0.56f, 0.11f, 0.00f, 0.00f) to 0.821f),
    )

    class Comp(val x: Int, val y: Int, val w: Int, val h: Int, val px: List<Int>)

    /** connected white components inside the box, sorted left→right */
    fun components(img: Img, x0: Int, y0: Int, x1: Int, y1: Int, dim: Boolean, s: Float, outline: Boolean = false, pred: ((Int) -> Boolean)? = null): List<Comp> {
        val W = x1 - x0; val H = y1 - y0
        if (W <= 0 || H <= 0) return emptyList()
        val m = BooleanArray(W * H)
        if (pred != null) {
            for (y in 0 until H) for (x in 0 until W) m[y * W + x] = pred(img.c(x0 + x, y0 + y))
        } else if (dim) {
            // second-row digits are a light tint of the jelly colour: pick pixels much whiter than the body
            val mn = IntArray(W * H)
            for (y in 0 until H) for (x in 0 until W) { val c = img.c(x0 + x, y0 + y); mn[y * W + x] = minOf((c shr 16) and 255, (c shr 8) and 255, c and 255) }
            val sorted = mn.sorted()
            val med = sorted[sorted.size / 2]; val hi = sorted[(sorted.size * 0.99).toInt().coerceAtMost(sorted.size - 1)]
            if (hi - med < 40) return emptyList()
            val t = med + 0.6f * (hi - med)
            for (i in m.indices) m[i] = mn[i] > t
        } else {
            for (y in 0 until H) for (x in 0 until W) {
                val c = img.c(x0 + x, y0 + y); val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
                m[y * W + x] = minOf(r, g, b) > 200 && maxOf(r, g, b) - minOf(r, g, b) < 40
            }
        }
        // light jelly (grey/white body): sample the body just under the number
        val bodyMin = run {
            val v = IntArray(9); var k = 0
            for (dx in -1..1) for (dy in -1..1) { val c = img.c(x0 + W / 2 + dx * 6, y1 - 4 + dy * 2); v[k++] = minOf((c shr 16) and 255, (c shr 8) and 255, c and 255) }
            v.sorted()[4]
        }
        if (pred == null && !dim && (bodyMin > 170 || m.count { it } > m.size * 0.30)) {
            // light jelly (grey/white): body is nearly as bright as the digits -> only near-pure white counts
            for (y in 0 until H) for (x in 0 until W) {
                val c = img.c(x0 + x, y0 + y)
                m[y * W + x] = minOf((c shr 16) and 255, (c shr 8) and 255, c and 255) > 243
            }
            // a digit stroke is boxed in by its dark outline (left+right or above+below);
            // the white body glow is not -> drop it so it can't bridge digits together
            val bc = img.c(x0 + W / 2, y1 - 4)
            val grey = maxOf((bc shr 16) and 255, (bc shr 8) and 255, bc and 255) - minOf((bc shr 16) and 255, (bc shr 8) and 255, bc and 255) < 30
            if (grey && outline) {
            val dark = BooleanArray(W * H)
            for (y in 0 until H) for (x in 0 until W) { val c = img.c(x0 + x, y0 + y); dark[y * W + x] = maxOf((c shr 16) and 255, (c shr 8) and 255, c and 255) < 140 }
            val R = (16 * s).toInt().coerceAtLeast(4)
            fun hit(x: Int, y: Int, dx: Int, dy: Int): Boolean {
                for (k in 1..R) { val xx = x + dx * k; val yy = y + dy * k; if (xx !in 0 until W || yy !in 0 until H) return false; if (dark[yy * W + xx]) return true }
                return false
            }
            val keep = BooleanArray(W * H)
            for (y in 0 until H) for (x in 0 until W) if (m[y * W + x])
                keep[y * W + x] = (hit(x, y, -1, 0) && hit(x, y, 1, 0)) || (hit(x, y, 0, -1) && hit(x, y, 0, 1))
            for (i in m.indices) m[i] = keep[i]
            }
        }
        val seen = BooleanArray(m.size); val q = IntArray(m.size); val out = ArrayList<Comp>()
        val minPx = (60 * s * s).toInt(); val minH = (25 * s).toInt()
        for (i in m.indices) {
            if (!m[i] || seen[i]) continue
            var h = 0; var t = 0; q[t++] = i; seen[i] = true
            var ax = W; var bx = -1; var ay = H; var by = -1
            while (h < t) {
                val k = q[h++]; val kx = k % W; val ky = k / W
                if (kx < ax) ax = kx; if (kx > bx) bx = kx; if (ky < ay) ay = ky; if (ky > by) by = ky
                if (kx > 0 && m[k - 1] && !seen[k - 1]) { seen[k - 1] = true; q[t++] = k - 1 }
                if (kx < W - 1 && m[k + 1] && !seen[k + 1]) { seen[k + 1] = true; q[t++] = k + 1 }
                if (ky > 0 && m[k - W] && !seen[k - W]) { seen[k - W] = true; q[t++] = k - W }
                if (ky < H - 1 && m[k + W] && !seen[k + W]) { seen[k + W] = true; q[t++] = k + W }
            }
            val touchesEdge = ax == 0 || bx == W - 1 || ay == 0 || by == H - 1
            val touchesSide = ax <= (10 * s).toInt() || bx >= W - 1 - (10 * s).toInt()
            if (t >= minPx && by - ay + 1 >= minH && !(dim && touchesEdge) && !touchesSide) out += Comp(ax, ay, bx - ax + 1, by - ay + 1, q.copyOf(t).map { (it % W) + (it / W) * 100000 })
        }
        return out.sortedBy { it.x }
    }

    private fun feature(c: Comp): FloatArray {
        val g = FloatArray(140); val cnt = FloatArray(140)
        val set = HashSet<Int>(c.px)
        for (yy in 0 until c.h) for (xx in 0 until c.w) {
            val gi = minOf(13, yy * 14 / c.h); val gj = minOf(9, xx * 10 / c.w)
            cnt[gi * 10 + gj] += 1f
            if ((c.x + xx) + (c.y + yy) * 100000 in set) g[gi * 10 + gj] += 1f
        }
        for (i in g.indices) g[i] = g[i] / maxOf(cnt[i], 1f)
        return g
    }

    /** best digit and its distance */
    fun classify(c: Comp): Pair<Char, Float> {
        val f = feature(c); val ar = c.w.toFloat() / c.h
        var best = '?'; var bd = Float.MAX_VALUE
        for ((ch, t) in T) {
            var d = 8f * (ar - t.second) * (ar - t.second)
            val tf = t.first
            for (i in f.indices) { val e = f[i] - tf[i]; d += e * e }
            if (d < bd) { bd = d; best = ch[0] }
        }
        return best to bd
    }

    /** Ammo number on a jelly centred at (cx, cy). Returns value or null; appends a debug note. */
    /** [k]: jelly size relative to a normal one (v1.75: the smaller jellies in the revive row, k ≈ 0.77) */
    fun readJelly(img: Img, cx: Int, cy: Int, dim: Boolean, log: StringBuilder? = null, k: Float = 1f): Int? =
        readJelly1(img, cx, cy, dim, false, log, k) ?: if (!dim) readJelly1(img, cx, cy, false, true, log, k) else null

    private fun readJelly1(img: Img, cx: Int, cy: Int, dim: Boolean, outline: Boolean, log: StringBuilder?, k: Float = 1f): Int? {
        val s = img.w / 1080f * k
        val raw = components(img, cx - (80 * s).roundToInt(), cy - (50 * s).roundToInt(), cx + (80 * s).roundToInt(), cy + (42 * s).roundToInt(), dim, s, outline)
        // keep only blobs on the same text line as the biggest one (drops white ears / highlights)
        val big = raw.maxByOrNull { it.px.size }
        val cs = if (big == null) raw else raw.filter { c ->
            c.h >= big.h * 0.75f && kotlin.math.abs((c.y + c.h / 2f) - (big.y + big.h / 2f)) < big.h * 0.3f && c.px.size >= big.px.size * 0.3f }
        if (cs.isEmpty() || cs.size > 3) { log?.append("digits($cx,$cy${if (outline) ",o" else ""}): ${cs.size} comps\n"); return null }
        val limit = if (dim) 14f else 25f
        val sb = StringBuilder(); var worst = 0f
        for (c in cs) { val (ch, d) = classify(c); sb.append(ch); if (d > worst) worst = d }
        if (worst > limit) { log?.append("digits($cx,$cy${if (outline) ",o" else ""}): '$sb' rejected d=%.1f\n".format(worst)); return null }
        return sb.toString().toIntOrNull()
    }

    /** ice block counter: dark-teal digits on light ice */
    fun isIceTeal(c: Int): Boolean {
        val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
        return r < 60 && g in 55..130 && b in 85..165 && g - r > 45 && b > g
    }

    fun readIce(img: Img, cx: Int, cy: Int, log: StringBuilder? = null): Int? {
        val s = img.w / 1080f
        val raw = components(img, cx - (70 * s).roundToInt(), cy - (55 * s).roundToInt(), cx + (70 * s).roundToInt(), cy + (40 * s).roundToInt(), false, s, false, ::isIceTeal)
        val big = raw.maxByOrNull { it.px.size } ?: run { log?.append("ice($cx,$cy): no digits\n"); return null }
        val cs = raw.filter { c -> c.h >= big.h * 0.75f && kotlin.math.abs((c.y + c.h / 2f) - (big.y + big.h / 2f)) < big.h * 0.3f && c.px.size >= big.px.size * 0.3f }
        if (cs.size > 2) { log?.append("ice($cx,$cy): ${cs.size} comps\n"); return null }
        val sb = StringBuilder(); var worst = 0f
        for (c in cs) { val (ch, d) = classify(c); sb.append(ch); if (d > worst) worst = d }
        log?.append("ice($cx,$cy): '$sb' d=%.1f\n".format(worst))
        if (worst > 30f) return null
        return sb.toString().toIntOrNull()
    }

    /** "n/5" belt counter: (free, capacity) from the first and last component. */
    fun readCounter(img: Img, box: IntArray, log: StringBuilder? = null): Pair<Int, Int>? {
        val s = img.w / 1080f
        val cs = components(img, box[0], box[1], box[2], box[3], false, s)
        if (cs.size < 2) { log?.append("counter: ${cs.size} comps\n"); return null }
        val (a, da) = classify(cs.first()); val (b, db) = classify(cs.last())
        val free = a.digitToIntOrNull(); val cap = b.digitToIntOrNull()
        log?.append("counter: $a/$b d=%.0f/%.0f\n".format(da, db))
        if (free == null || cap == null || da > 30f || db > 30f || cap !in 3..9 || free > cap) return null
        return free to cap
    }
}
