package com.mrboombastic.buwudzik.utils

import org.junit.Assert.*
import org.junit.Test

class TimerInputTest {
    private fun type(s: String, from: TimerInput = TimerInput()) = s.fold(from) { t, c -> when (c) { 'b' -> t.back(); 'c' -> t.clear(); 'H' -> t.select(0); 'M' -> t.select(1); 'S' -> t.select(2); else -> t.digit(c - '0') } }

    @Test fun startsAtMinutesAndMovesOn() {
        assertEquals(5 * 60, type("5").total); assertEquals(25 * 60, type("25").total)
        assertEquals(25 * 60 + 30, type("2530").total); assertEquals(2, type("25").at)
        assertEquals(3600 + 5 * 60, type("H0105").total); assertEquals(3600, type("H1").total)
    }
    @Test fun aTapStartsTheBoxAnew() { assertEquals(7 * 60, type("25M7").total); assertEquals(90 * 60, type("M90").total); assertEquals(45, type("S304").let { type("5", it) }.total) }
    @Test fun takingBack() {
        assertEquals(2 * 60, type("25bb".dropLast(1)).total); assertEquals(0, type("25bb").total); assertEquals(0, type("25bbbbb").total)
        assertEquals(27 * 60, type("25b7").total); assertEquals(TimerInput(), type("2530c"))
    }
    @Test fun limits() { assertFalse(TimerInput().ok); assertFalse(type("S09").ok); assertTrue(type("S10").ok); assertTrue(type("H2359").ok); assertFalse(type("H24").ok) }
    @Test fun withoutSeconds() { val t = TimerInput(last = 1); assertEquals(1, type("25", t).at); assertEquals(3 * 60, type("253", t).total); assertEquals(t, t.select(2)) }
}
