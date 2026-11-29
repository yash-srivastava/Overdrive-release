package com.overdrive.app.launcher

import org.junit.Assert.assertEquals
import org.junit.Test

class ClusterTaskSnapshotTest {
    /** Field-for-field stand-in for Android 10's ActivityManager.StackInfo. */
    class StackInfo(
        @JvmField var displayId: Int,
        @JvmField var taskIds: IntArray,
        @JvmField var taskNames: Array<String?>,
        @JvmField var visible: Boolean,
    )

    /** Android 12's ActivityTaskManager.RootTaskInfo renames the task arrays. */
    class RootTaskInfo(
        @JvmField var displayId: Int,
        @JvmField var childTaskIds: IntArray,
        @JvmField var childTaskNames: Array<String?>,
        @JvmField var visible: Boolean,
    )

    @Test fun readsAndroid10StacksPerDisplay() {
        val tasks = ClusterTaskSnapshot.fromRootTasks(listOf(
            StackInfo(0, intArrayOf(12), arrayOf("com.android.launcher3/.Launcher"), true),
            StackInfo(1, intArrayOf(40, 41), arrayOf(
                "com.google.android.apps.maps/com.google.android.maps.MapsActivity",
                "com.overdrive.app/com.overdrive.app.customlayouts.cluster.CustomLayoutsClusterActivity"), false),
        ))
        assertEquals(listOf(
            ClusterTask(12, 0, "com.android.launcher3", true),
            ClusterTask(40, 1, "com.google.android.apps.maps", false),
            ClusterTask(41, 1, "com.overdrive.app", false),
        ), tasks)
    }

    @Test fun readsAndroid12RootTasks() {
        val tasks = ClusterTaskSnapshot.fromRootTasks(listOf(
            RootTaskInfo(4, intArrayOf(7), arrayOf("com.waze/com.waze.FreeMapAppActivity"), true),
        ))
        assertEquals(listOf(ClusterTask(7, 4, "com.waze", true)), tasks)
    }

    @Test fun unknownOrMissingNamesKeepTheTaskWithoutAPackage() {
        val tasks = ClusterTaskSnapshot.fromRootTasks(listOf(
            StackInfo(1, intArrayOf(5, 6, 0), arrayOf("unknown", null, "com.foo/.A"), false),
            null,
            "not a stack",
        ))
        assertEquals(listOf(ClusterTask(5, 1, "", false), ClusterTask(6, 1, "", false)), tasks)
    }

    @Test fun packageNamesAreValidatedBeforeUse() {
        assertEquals("com.foo", ClusterTaskSnapshot.packageOf("com.foo"))
        assertEquals("com.foo_bar.x1", ClusterTaskSnapshot.packageOf("com.foo_bar.x1/.Main"))
        assertEquals("", ClusterTaskSnapshot.packageOf("nodots/.Main"))
        assertEquals("", ClusterTaskSnapshot.packageOf("com.foo;rm -rf/.Main"))
        assertEquals("", ClusterTaskSnapshot.packageOf(""))
        assertEquals("", ClusterTaskSnapshot.packageOf(null))
    }

    @Test fun describesOnlyTheRequestedDisplays() {
        val tasks = listOf(
            ClusterTask(12, 0, "com.android.launcher3", true),
            ClusterTask(40, 1, "com.google.android.apps.maps", false),
            ClusterTask(41, 1, "", true),
            ClusterTask(50, 3, "com.other", true),
        )
        assertEquals("d0[12 com.android.launcher3 v] d1[40 com.google.android.apps.maps, 41 ? v]",
            ClusterTaskSnapshot.describe(tasks, intArrayOf(0, 1)))
        assertEquals("d1[]", ClusterTaskSnapshot.describe(emptyList(), intArrayOf(1)))
        assertEquals("unavailable", ClusterTaskSnapshot.describe(null, intArrayOf(0, 1)))
    }
}
