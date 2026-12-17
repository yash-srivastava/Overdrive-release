package com.overdrive.app.automation.condition;

import static org.junit.Assert.assertEquals;

import com.overdrive.app.launcher.ClusterTask;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.Test;

public class AppWindowConditionTest {
    private static final Set<Integer> CLUSTER = new HashSet<>(Collections.singletonList(7));

    @Test public void headUnitWins() {
        List<ClusterTask> tasks = Arrays.asList(
                new ClusterTask(2, 7, "com.example.phone", true),
                new ClusterTask(3, 0, "com.example.phone", true));
        assertEquals("head", AppWindowCondition.where(tasks, "com.example.phone", CLUSTER));
    }

    @Test public void clusterDisplayCounts() {
        List<ClusterTask> tasks = Collections.singletonList(new ClusterTask(2, 7, "com.example.phone", true));
        assertEquals("cluster", AppWindowCondition.where(tasks, "com.example.phone", CLUSTER));
    }

    @Test public void otherDisplaysAndHiddenTasksAreNotShown() {
        List<ClusterTask> tasks = Arrays.asList(
                new ClusterTask(2, 12, "com.example.phone", true),
                new ClusterTask(3, 7, "com.example.phone", false),
                new ClusterTask(4, 0, "com.example.other", true));
        assertEquals("none", AppWindowCondition.where(tasks, "com.example.phone", CLUSTER));
    }
}
