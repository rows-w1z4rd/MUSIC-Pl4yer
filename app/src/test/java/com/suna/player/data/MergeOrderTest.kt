package com.suna.player.data

import org.junit.Assert.assertEquals
import org.junit.Test

class MergeOrderTest {
    @Test
    fun noMissingTracksTakesTheNewOrder() {
        assertEquals(listOf(3L, 1L, 2L), mergeOrder(listOf(1L, 2L, 3L), listOf(3L, 1L, 2L)))
    }

    @Test
    fun missingTrackAtTheStartStays() {
        assertEquals(listOf(9L, 3L, 1L, 2L), mergeOrder(listOf(9L, 1L, 2L, 3L), listOf(3L, 1L, 2L)))
    }

    @Test
    fun missingTrackInTheMiddleStays() {
        assertEquals(listOf(2L, 9L, 1L), mergeOrder(listOf(1L, 9L, 2L), listOf(2L, 1L)))
    }

    @Test
    fun missingTrackAtTheEndStays() {
        assertEquals(listOf(2L, 1L, 9L), mergeOrder(listOf(1L, 2L, 9L), listOf(2L, 1L)))
    }

    @Test
    fun emptyListsStayEmpty() {
        assertEquals(emptyList<Long>(), mergeOrder(emptyList(), emptyList()))
        assertEquals(listOf(9L), mergeOrder(listOf(9L), emptyList()))
    }
}
