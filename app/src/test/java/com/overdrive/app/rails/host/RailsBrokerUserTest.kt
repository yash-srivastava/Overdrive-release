package com.overdrive.app.rails.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The main app running in two Android users (user 0 at boot, the driver's user 10): core registers its rails with the
 * app in the head unit's user, where the OverDrive Launcher binds, not with whichever /proc lists first.
 */
class RailsBrokerUserTest {
    private val user0 = 10_126
    private val user10 = 1_010_126

    @Test
    fun theHeadUnitsUserWinsOverTheFirstProcessFound() {
        assertEquals(user10, RailsBrokerLink.pick(intArrayOf(user0, user10), 10))
        assertEquals(user0, RailsBrokerLink.pick(intArrayOf(user10, user0), 0))
    }

    @Test
    fun withoutTheAppInTheHeadUnitsUserTheFirstKnownOneIsUsed() {
        assertEquals(user0, RailsBrokerLink.pick(intArrayOf(user0), 10))
        assertEquals(user0, RailsBrokerLink.pick(intArrayOf(user0, user10), -1))
        assertEquals(user10, RailsBrokerLink.pick(intArrayOf(-2, user10), 0))
        assertEquals(-2, RailsBrokerLink.pick(intArrayOf(-2), 0))
    }

    @Test
    fun theAppIsFoundInAUser() {
        assertEquals(user10, RailsBrokerLink.inUser(intArrayOf(user0, user10), 10))
        assertEquals(-1, RailsBrokerLink.inUser(intArrayOf(user0), 10))
        assertEquals(-1, RailsBrokerLink.inUser(intArrayOf(user0), -1))
        assertEquals(-1, RailsBrokerLink.inUser(intArrayOf(-2), 0))
    }

    @Test
    fun twoUsersAreLoggedWithTheHeadUnitsUser() {
        assertEquals("The main app runs in users 0 and 10 (the head unit's user is 10); registering with user 10",
            RailsBrokerLink.usersLine(intArrayOf(user0, user10), 10, user10))
        assertEquals("The main app runs in users 0, 10 and ? (the head unit's user is unknown); registering with user 0",
            RailsBrokerLink.usersLine(intArrayOf(user0, user10, -2), -1, user0))
        assertNull("one process needs no line of its own", RailsBrokerLink.usersLine(intArrayOf(user0), 10, user0))
    }
}
