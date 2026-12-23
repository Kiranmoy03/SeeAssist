package com.example.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NavigationAlertPolicyTest {
    private val centerChair = NavigationDetection("chair", 0.91f, 0.40f, 0.60f)

    @Test
    fun requiresTwoConsecutiveFrames() {
        val policy = NavigationAlertPolicy()
        assertNull(policy.evaluate(listOf(centerChair), 1_000L))
        assertEquals(
            "Chair visible in the center of the camera view.",
            policy.evaluate(listOf(centerChair), 2_000L)
        )
    }

    @Test
    fun repeatedObservationsRespectCooldown() {
        val policy = NavigationAlertPolicy()
        policy.evaluate(listOf(centerChair), 1_000L)
        policy.evaluate(listOf(centerChair), 2_000L)
        assertNull(policy.evaluate(listOf(centerChair), 3_000L))
        assertEquals(
            "Chair visible in the center of the camera view.",
            policy.evaluate(listOf(centerChair), 7_000L)
        )
    }

    @Test
    fun filtersUncertainDetectionsAndNeverSaysPathIsClear() {
        val policy = NavigationAlertPolicy()
        assertNull(policy.evaluate(listOf(
            NavigationDetection("stairs", 0.99f, 0.30f, 0.50f),
            NavigationDetection("chair", 0.20f, 0.30f, 0.50f)
        ), 1_000L))
        assertNull(policy.evaluate(emptyList(), 2_000L))
    }

    @Test
    fun distinguishesImagePositionWithoutMovementCommands() {
        val policy = NavigationAlertPolicy(confirmationFrames = 1)
        assertEquals(
            "Person visible on the left side of the camera view.",
            policy.evaluate(
                listOf(NavigationDetection("person", 0.90f, 0.05f, 0.25f)),
                1_000L
            )
        )
        assertEquals(
            "Person visible on the right side of the camera view.",
            policy.evaluate(
                listOf(NavigationDetection("person", 0.90f, 0.75f, 0.95f)),
                2_000L
            )
        )
    }
}
