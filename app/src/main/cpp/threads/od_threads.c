// CPU affinity of one of this process's own threads, for DaemonThreads' core placement (CpuAffinity.java).
#define _GNU_SOURCE
#include <errno.h>
#include <jni.h>
#include <sched.h>
#include <sys/types.h>

// Masks are Java longs: cores 0-62.
#define OD_MAX_CPUS 63

JNIEXPORT jint JNICALL
Java_com_overdrive_app_daemon_CpuAffinity_nativeSet(JNIEnv* env, jclass clazz, jint tid, jlong mask) {
    (void) env;
    (void) clazz;
    cpu_set_t set;
    CPU_ZERO(&set);
    for (int cpu = 0; cpu < OD_MAX_CPUS; cpu++) {
        if ((mask >> cpu) & 1) CPU_SET(cpu, &set);
    }
    return sched_setaffinity((pid_t) tid, sizeof(set), &set) == 0 ? 0 : -errno;
}

JNIEXPORT jlong JNICALL
Java_com_overdrive_app_daemon_CpuAffinity_nativeGet(JNIEnv* env, jclass clazz, jint tid) {
    (void) env;
    (void) clazz;
    cpu_set_t set;
    CPU_ZERO(&set);
    if (sched_getaffinity((pid_t) tid, sizeof(set), &set) != 0) return -(jlong) errno;
    jlong mask = 0;
    for (int cpu = 0; cpu < OD_MAX_CPUS; cpu++) {
        if (CPU_ISSET(cpu, &set)) mask |= (jlong) 1 << cpu;
    }
    return mask;
}
