package com.overdrive.app.widgets

import org.junit.Assert.assertEquals
import org.junit.Test

/** The store keeps where each widget came from; a widget a community home design brought in keeps its own source. */
class CustomWidgetStoreSourceTest {

    @Test
    fun aHomeDesignsWidgetKeepsItsSourceAndAnUnknownOneReadsAsLocal() {
        assertEquals("community-layout", CustomWidgetStore.SOURCE_COMMUNITY_LAYOUT)
        assertEquals(CustomWidgetStore.SOURCE_COMMUNITY_LAYOUT, CustomWidgetStore.sourceOf("community-layout"))
        assertEquals(CustomWidgetStore.SOURCE_COMMUNITY, CustomWidgetStore.sourceOf("community"))
        assertEquals(CustomWidgetStore.SOURCE_LOCAL, CustomWidgetStore.sourceOf("local"))
        // A newer build's source, or none at all, reads as a widget made here.
        assertEquals(CustomWidgetStore.SOURCE_LOCAL, CustomWidgetStore.sourceOf("community-dashboard"))
        assertEquals(CustomWidgetStore.SOURCE_LOCAL, CustomWidgetStore.sourceOf("Community"))
        assertEquals(CustomWidgetStore.SOURCE_LOCAL, CustomWidgetStore.sourceOf(""))
        assertEquals(CustomWidgetStore.SOURCE_LOCAL, CustomWidgetStore.sourceOf(null))
    }
}
