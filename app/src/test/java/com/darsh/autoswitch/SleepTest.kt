package com.darsh.autoswitch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

class SleepTest {
    private val night = Settings(enabled = true, sleepEnabled = true, sleepStartMin = 23 * 60, sleepEndMin = 7 * 60)
    private val nap = night.copy(sleepStartMin = 13 * 60, sleepEndMin = 15 * 60)
    private val zone = ZoneId.of("Asia/Kolkata")

    @Test
    fun overnightWindow() {
        assertTrue(Sleep.inWindow(night, LocalTime.of(23, 0)))
        assertTrue(Sleep.inWindow(night, LocalTime.of(2, 30)))
        assertTrue(Sleep.inWindow(night, LocalTime.of(6, 59)))
        assertFalse(Sleep.inWindow(night, LocalTime.of(7, 0)))
        assertFalse(Sleep.inWindow(night, LocalTime.of(12, 0)))
        assertFalse(Sleep.inWindow(night, LocalTime.of(22, 59)))
    }

    @Test
    fun sameDayWindow() {
        assertTrue(Sleep.inWindow(nap, LocalTime.of(13, 0)))
        assertTrue(Sleep.inWindow(nap, LocalTime.of(14, 59)))
        assertFalse(Sleep.inWindow(nap, LocalTime.of(15, 0)))
        assertFalse(Sleep.inWindow(nap, LocalTime.of(12, 59)))
    }

    @Test
    fun offOrEmptyNeverSleeps() {
        assertFalse(Sleep.inWindow(night.copy(sleepEnabled = false), LocalTime.of(2, 0)))
        assertFalse(Sleep.inWindow(night.copy(enabled = false), LocalTime.of(2, 0)))
        assertFalse(Sleep.inWindow(night.copy(sleepEndMin = 23 * 60), LocalTime.of(23, 0)))
    }

    @Test
    fun nextChange() {
        fun at(d: Int, h: Int, m: Int) = ZonedDateTime.of(2026, 12, d, h, m, 0, 0, zone)
        // Awake in the afternoon: next change is tonight's start.
        assertEquals(at(20, 23, 0), Sleep.nextChange(night, at(20, 15, 0)))
        // Asleep before midnight: next change is tomorrow morning's end.
        assertEquals(at(21, 7, 0), Sleep.nextChange(night, at(20, 23, 30)))
        // Asleep after midnight: next change is this morning's end.
        assertEquals(at(21, 7, 0), Sleep.nextChange(night, at(21, 3, 0)))
        // Exactly at the end: awake, so next change is tonight's start.
        assertEquals(at(21, 23, 0), Sleep.nextChange(night, at(21, 7, 0)))
    }
}
