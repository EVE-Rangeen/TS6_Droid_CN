package dev.tsdroid.stream

/** Result of fitting a video frame into a container; both values use the container's unit. */
internal data class FittedStreamSize(val width: Float, val height: Float)

/**
 * Largest size with [videoAspect] that fits entirely inside the container.
 *
 * This is the "contain" layout used by mainstream players by default: a 16:9
 * screen share on a 20:9 landscape phone fits the height and gets pillarboxed,
 * and on a portrait phone it fits the width and gets letterboxed. It never
 * crops and never stretches. When the frame aspect is not known yet (0), the
 * container is returned unchanged.
 */
internal fun fittedStreamSize(containerWidth: Float, containerHeight: Float, videoAspect: Float): FittedStreamSize {
    if (containerWidth <= 0f || containerHeight <= 0f || videoAspect <= 0f) {
        return FittedStreamSize(containerWidth.coerceAtLeast(0f), containerHeight.coerceAtLeast(0f))
    }
    val containerAspect = containerWidth / containerHeight
    return if (videoAspect >= containerAspect) {
        // Wider than the container: width-limited.
        FittedStreamSize(containerWidth, containerWidth / videoAspect)
    } else {
        // Taller than the container: height-limited.
        FittedStreamSize(containerHeight * videoAspect, containerHeight)
    }
}

/**
 * Smallest size with [videoAspect] that covers the whole container.
 *
 * This is the "cover" / center-crop layout some players offer as "fill".
 * One dimension matches the container and the other overflows; the caller
 * centers the surface so only the middle is visible. Never stretches.
 */
internal fun coveredStreamSize(containerWidth: Float, containerHeight: Float, videoAspect: Float): FittedStreamSize {
    if (containerWidth <= 0f || containerHeight <= 0f || videoAspect <= 0f) {
        return FittedStreamSize(containerWidth.coerceAtLeast(0f), containerHeight.coerceAtLeast(0f))
    }
    val containerAspect = containerWidth / containerHeight
    return if (videoAspect >= containerAspect) {
        // Wider than the container: match height and crop the sides.
        FittedStreamSize(containerHeight * videoAspect, containerHeight)
    } else {
        // Taller/narrower than the container: match width and crop top/bottom.
        FittedStreamSize(containerWidth, containerWidth / videoAspect)
    }
}
