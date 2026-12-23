package com.example.navigation

/**
 * A conservative, model-independent policy for future on-device YOLO detections.
 *
 * Detections use normalized camera-image X coordinates in [0, 1].
 * This class cannot estimate depth, detect every hazard or identify a safe route.
 * Call evaluate() with a monotonic timestamp (SystemClock.elapsedRealtime()).
 *
 * This is not connected to live inference yet.
 */
data class NavigationDetection(
    val label: String,
    val confidence: Float,
    val left: Float,
    val right: Float
)

class NavigationAlertPolicy(
    private val minConfidence: Float = 0.50f,
    private val confirmationFrames: Int = 2,
    private val cooldownMillis: Long = 5_000L
) {
    init {
        require(minConfidence in 0f..1f)
        require(confirmationFrames > 0)
        require(cooldownMillis >= 0)
    }

    // Only common classes supported by standard pretrained COCO detection.
    private val observableClasses = setOf(
        "person", "chair", "couch", "bed", "dining table",
        "car", "truck", "bus", "motorcycle", "bicycle",
        "dog", "cat", "suitcase", "backpack", "refrigerator",
        "tv", "laptop", "book", "bottle", "bench", "potted plant", "toilet", "cell phone"
    )

    private var pendingMessage: String? = null
    private var consecutiveFrames: Int = 0
    private var lastAlert: String? = null
    private var lastAlertTimeMillis: Long? = null

    /**
     * Returns a camera-relative observation only after repeated detection.
     * null means no new spoken alert (not "path is clear").
     */
    fun evaluate(detections: List<NavigationDetection>, nowMillis: Long): String? {
        val best = detections
            .asSequence()
            .filter { detection ->
                detection.label.trim().lowercase() in observableClasses &&
                    detection.confidence.isFinite() &&
                    detection.confidence >= minConfidence &&
                    detection.left.isFinite() && detection.right.isFinite() &&
                    detection.left >= 0f && detection.right <= 1f &&
                    detection.left < detection.right
            }
            .maxByOrNull { it.confidence }

        if (best == null) {
            pendingMessage = null
            consecutiveFrames = 0
            return null
        }

        val centerX = (best.left + best.right) / 2f
        val relativePosition = when {
            centerX < 0.35f -> "on the left side of the camera view"
            centerX > 0.65f -> "on the right side of the camera view"
            else -> "in the center of the camera view"
        }

        val label = best.label.trim().lowercase()
        val message = label.replaceFirstChar { it.uppercaseChar() } +
            " visible " + relativePosition + "."

        consecutiveFrames = if (message == pendingMessage) {
            consecutiveFrames + 1
        } else {
            pendingMessage = message
            1
        }

        if (consecutiveFrames < confirmationFrames) return null

        val lastTime = lastAlertTimeMillis
        if (
            message == lastAlert &&
            lastTime != null &&
            nowMillis >= lastTime &&
            nowMillis - lastTime < cooldownMillis
        ) return null

        lastAlert = message
        lastAlertTimeMillis = nowMillis
        return message
    }

    // Separate multi-zone state. Announce up to one prominent object per
    // left/centre/right zone after two consecutive frames; avoid constant repeats.
    private val multiSeenFrames = mutableMapOf<String, Int>()
    private val multiLastSpokenMillis = mutableMapOf<String, Long>()

    fun evaluateAll(detections: List<NavigationDetection>, nowMillis: Long): List<String> {
        val visible = detections.filter { d ->
            d.label.trim().lowercase() in observableClasses &&
                d.confidence.isFinite() && d.confidence >= minConfidence &&
                d.left.isFinite() && d.right.isFinite() &&
                d.left >= 0f && d.right <= 1f && d.left < d.right
        }
        val current = linkedMapOf<String, String>()
        for (zone in listOf("left", "centre", "right")) {
            val match = visible
                .filter { d ->
                    val midpoint = (d.left + d.right) / 2f
                    when (zone) {
                        "left" -> midpoint < 0.35f
                        "right" -> midpoint > 0.65f
                        else -> midpoint in 0.35f..0.65f
                    }
                }
                .maxByOrNull { it.confidence }
            if (match != null) {
                val key = match.label.trim().lowercase() + ":" + zone
                val text = match.label.replaceFirstChar { it.uppercaseChar() } +
                    " visible on the " + zone + " side of the camera view."
                current[key] = text
            }
        }

        multiSeenFrames.keys.retainAll(current.keys)
        val announcements = mutableListOf<String>()
        for ((key, message) in current) {
            val consecutive = (multiSeenFrames[key] ?: 0) + 1
            multiSeenFrames[key] = consecutive
            val last = multiLastSpokenMillis[key]
            if (consecutive >= confirmationFrames &&
                (last == null || nowMillis - last >= cooldownMillis)) {
                announcements.add(message)
                multiLastSpokenMillis[key] = nowMillis
            }
        }
        return announcements
    }

    fun reset() {
        pendingMessage = null
        consecutiveFrames = 0
        lastAlert = null
        lastAlertTimeMillis = null
        multiSeenFrames.clear()
        multiLastSpokenMillis.clear()
    }
}
