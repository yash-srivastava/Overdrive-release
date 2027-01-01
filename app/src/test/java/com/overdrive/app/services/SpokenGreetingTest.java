package com.overdrive.app.services;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class SpokenGreetingTest {

    @Test
    public void greetingReplacesByHeadUnitHour() {
        assertEquals("Good morning, Alex", SpokenGreeting.apply("${greeting}, Alex", 4, "Good morning", "Good afternoon", "Good evening"));
        assertEquals("Good morning, Alex", SpokenGreeting.apply("${greeting}, Alex", 11, "Good morning", "Good afternoon", "Good evening"));
        assertEquals("Good afternoon, Alex", SpokenGreeting.apply("${greeting}, Alex", 12, "Good morning", "Good afternoon", "Good evening"));
        assertEquals("Good afternoon, Alex", SpokenGreeting.apply("${greeting}, Alex", 17, "Good morning", "Good afternoon", "Good evening"));
        assertEquals("Good evening, Alex", SpokenGreeting.apply("${greeting}, Alex", 18, "Good morning", "Good afternoon", "Good evening"));
        assertEquals("Good evening, Alex", SpokenGreeting.apply("${greeting}, Alex", 3, "Good morning", "Good afternoon", "Good evening"));
    }

    @Test
    public void otherTokensAndTextUntouched() {
        assertEquals("Good morning stays, ${signal:x} stays", SpokenGreeting.apply("${greeting} stays, ${signal:x} stays", 9, "Good morning", "Good afternoon", "Good evening"));
        assertEquals("Charging complete", SpokenGreeting.apply("Charging complete", 9, "Good morning", "Good afternoon", "Good evening"));
        assertEquals("${Greeting}, Alex", SpokenGreeting.apply("${Greeting}, Alex", 9, "Good morning", "Good afternoon", "Good evening"));
        assertNull(SpokenGreeting.apply(null, 9, "Good morning", "Good afternoon", "Good evening"));
    }

    @Test
    public void translatedTrailingPunctuationTrimmed() {
        assertEquals("Guten Morgen, Alex", SpokenGreeting.apply("${greeting}, Alex", 9, "Guten Morgen.", "Guten Tag.", "Guten Abend."));
        assertEquals("Good morning, Alex", SpokenGreeting.apply("${greeting}, Alex", 9, "Good morning!", "Good afternoon!", "Good evening!"));
    }

    @Test
    public void everyOccurrenceReplaced() {
        assertEquals("Good morning and Good morning", SpokenGreeting.apply("${greeting} and ${greeting}", 9, "Good morning", "Good afternoon", "Good evening"));
    }
}
