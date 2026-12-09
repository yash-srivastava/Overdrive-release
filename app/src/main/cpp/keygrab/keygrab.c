// Exclusive steering-wheel key capture for the daemon (UID 2000).
//
// BYD's PhoneWindowManager acts on some wheel keys (Phone, Mode, Mute, Voice long)
// in interceptKeyBeforeQueueing, which runs before the accessibility key filter, so
// the a11y path can consume those keys but never stop the car's own action. This
// grabs the evdev source (EVIOCGRAB) so Android sees nothing from it, and clones it
// as a uinput device (same name, ids and key bits, so Android loads the same .kl).
// Java decides per key whether to forward it through the clone or swallow it.
//
// One instance per process. The kernel releases the grab and destroys the clone when
// the process exits, also on a crash, so the wheel keys cannot stay dead.
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <linux/input.h>
#include <linux/uinput.h>
#include <poll.h>
#include <pthread.h>
#include <stdio.h>
#include <string.h>
#include <sys/ioctl.h>
#include <unistd.h>

#define BITS(n) (((n) + 7) / 8)
#define TEST(b, i) ((b)[(i) / 8] & (1 << ((i) % 8)))

// Tags the clone so the app's accessibility service can tell forwarded keys apart.
#define CLONE_PHYS "overdrive-keygrab"

static int src_fd = -1;
static int out_fd = -1;
static pthread_mutex_t out_lock = PTHREAD_MUTEX_INITIALIZER;

static void close_all(void) {
    if (src_fd >= 0) { ioctl(src_fd, EVIOCGRAB, (void *)0); close(src_fd); src_fd = -1; }
    pthread_mutex_lock(&out_lock);
    if (out_fd >= 0) { ioctl(out_fd, UI_DEV_DESTROY); close(out_fd); out_fd = -1; }
    pthread_mutex_unlock(&out_lock);
}

// "name|phys" of an evdev node, or null when it can't be opened. Used to find the source
// device: SELinux denies the shell domain the sysfs name files, but the device node itself
// is readable (group input) and answers EVIOCGNAME / EVIOCGPHYS.
JNIEXPORT jstring JNICALL
Java_com_overdrive_app_keygrab_KeyGrabNative_nativeDeviceInfo(JNIEnv *env, jclass cls, jstring jdev) {
    (void)cls;
    const char *dev = (*env)->GetStringUTFChars(env, jdev, NULL);
    int fd = open(dev, O_RDONLY | O_CLOEXEC | O_NONBLOCK);
    (*env)->ReleaseStringUTFChars(env, jdev, dev);
    if (fd < 0) return NULL;
    char name[128] = {0}, phys[128] = {0}, out[260];
    ioctl(fd, EVIOCGNAME(sizeof name - 1), name);
    ioctl(fd, EVIOCGPHYS(sizeof phys - 1), phys);
    close(fd);
    snprintf(out, sizeof out, "%s|%s", name, phys);
    return (*env)->NewStringUTF(env, out);
}

// Opens the source and creates the clone. Does NOT grab yet: the caller waits for
// Android to pick up the clone first. Returns 0, or a negative errno.
JNIEXPORT jint JNICALL
Java_com_overdrive_app_keygrab_KeyGrabNative_nativeOpen(JNIEnv *env, jclass cls, jstring jdev) {
    (void)cls;
    if (src_fd >= 0 || out_fd >= 0) return -EBUSY;
    const char *dev = (*env)->GetStringUTFChars(env, jdev, NULL);
    src_fd = open(dev, O_RDONLY | O_CLOEXEC | O_NONBLOCK);
    int err = errno;
    (*env)->ReleaseStringUTFChars(env, jdev, dev);
    if (src_fd < 0) return -err;

    char name[UINPUT_MAX_NAME_SIZE] = {0};
    struct input_id id = {0};
    unsigned char evbits[BITS(EV_CNT)] = {0}, keybits[BITS(KEY_CNT)] = {0};
    ioctl(src_fd, EVIOCGNAME(sizeof name - 1), name);
    ioctl(src_fd, EVIOCGID, &id);
    ioctl(src_fd, EVIOCGBIT(0, sizeof evbits), evbits);
    ioctl(src_fd, EVIOCGBIT(EV_KEY, sizeof keybits), keybits);

    int fd = open("/dev/uinput", O_WRONLY | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0) { err = errno; close_all(); return -err; }
    ioctl(fd, UI_SET_EVBIT, EV_SYN);
    ioctl(fd, UI_SET_EVBIT, EV_KEY);
    for (int k = 0; k < KEY_CNT; k++) if (TEST(keybits, k)) ioctl(fd, UI_SET_KEYBIT, k);
    ioctl(fd, UI_SET_PHYS, CLONE_PHYS);
    struct uinput_setup us;
    memset(&us, 0, sizeof us);
    us.id = id;
    strncpy(us.name, name, sizeof us.name - 1);
    if (ioctl(fd, UI_DEV_SETUP, &us) < 0 || ioctl(fd, UI_DEV_CREATE) < 0) {
        err = errno; close(fd); close_all(); return -err;
    }
    pthread_mutex_lock(&out_lock);
    out_fd = fd;
    pthread_mutex_unlock(&out_lock);
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_overdrive_app_keygrab_KeyGrabNative_nativeGrab(JNIEnv *env, jclass cls, jboolean on) {
    (void)env; (void)cls;
    if (src_fd < 0) return -EBADF;
    return ioctl(src_fd, EVIOCGRAB, (void *)(long)(on ? 1 : 0)) < 0 ? -errno : 0;
}

// Waits up to timeoutMs for the next key event. Returns 1 and fills out[0]=raw code,
// out[1]=value (1 down, 0 up, 2 repeat), out[2]=event time seconds, out[3]=microseconds
// (CLOCK_REALTIME, the evdev default for this fd); 0 on timeout; a negative errno on error.
JNIEXPORT jint JNICALL
Java_com_overdrive_app_keygrab_KeyGrabNative_nativeRead(JNIEnv *env, jclass cls,
                                                        jintArray jout, jint timeoutMs) {
    (void)cls;
    if (src_fd < 0) return -EBADF;
    for (;;) {
        struct input_event ev;
        ssize_t r = read(src_fd, &ev, sizeof ev);
        if (r == (ssize_t)sizeof ev) {
            if (ev.type != EV_KEY) continue;  // SYN/MSC: the clone gets its own SYN
            jint out[4] = { (jint)ev.code, (jint)ev.value, (jint)ev.time.tv_sec, (jint)ev.time.tv_usec };
            (*env)->SetIntArrayRegion(env, jout, 0, 4, out);
            return 1;
        }
        if (r < 0 && errno != EAGAIN) return -errno;
        struct pollfd p = { .fd = src_fd, .events = POLLIN };
        int n = poll(&p, 1, timeoutMs);
        if (n == 0) return 0;
        if (n < 0) return errno == EINTR ? 0 : -errno;
        if (p.revents & (POLLERR | POLLHUP | POLLNVAL)) return -EIO;
    }
}

// Writes one key event plus SYN to the clone. Thread-safe (the read loop and the
// inject endpoint both forward). Returns 0, or a negative errno.
JNIEXPORT jint JNICALL
Java_com_overdrive_app_keygrab_KeyGrabNative_nativeForward(JNIEnv *env, jclass cls,
                                                           jint code, jint value) {
    (void)env; (void)cls;
    struct input_event ev[2];
    memset(ev, 0, sizeof ev);
    ev[0].type = EV_KEY; ev[0].code = (unsigned short)code; ev[0].value = value;
    ev[1].type = EV_SYN; ev[1].code = SYN_REPORT;
    pthread_mutex_lock(&out_lock);
    int rc = 0;
    if (out_fd < 0) rc = -EBADF;
    else if (write(out_fd, ev, sizeof ev) != (ssize_t)sizeof ev) rc = -errno;
    pthread_mutex_unlock(&out_lock);
    return rc;
}

JNIEXPORT void JNICALL
Java_com_overdrive_app_keygrab_KeyGrabNative_nativeClose(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    close_all();
}

// ── Passive key observer (every car, no grab) ───────────────────────────────────────────
// Reads key events from a set of input devices WITHOUT grabbing them, so Android keeps
// getting every key unchanged. Used to learn which buttons a car has and what they send.
// A grabbed device delivers nothing to these fds, so the grab loop records its own keys.
// Only the observer thread calls these.

#define OBS_MAX 16
static int obs_fd[OBS_MAX];
static int obs_n = 0;

static void obs_close_all(void) {
    for (int i = 0; i < obs_n; i++) if (obs_fd[i] >= 0) close(obs_fd[i]);
    obs_n = 0;
}

// "name|phys|bus|vendor|product|version|flags" (ids in hex, flags: k=keys a=abs r=rel) of an
// evdev node, or null when it can't be opened.
JNIEXPORT jstring JNICALL
Java_com_overdrive_app_keygrab_KeyGrabNative_nativeDescribe(JNIEnv *env, jclass cls, jstring jdev) {
    (void)cls;
    const char *dev = (*env)->GetStringUTFChars(env, jdev, NULL);
    int fd = open(dev, O_RDONLY | O_CLOEXEC | O_NONBLOCK);
    (*env)->ReleaseStringUTFChars(env, jdev, dev);
    if (fd < 0) return NULL;
    char name[128] = {0}, phys[128] = {0}, flags[4] = {0}, out[400];
    struct input_id id = {0};
    unsigned char evbits[BITS(EV_CNT)] = {0};
    ioctl(fd, EVIOCGNAME(sizeof name - 1), name);
    ioctl(fd, EVIOCGPHYS(sizeof phys - 1), phys);
    ioctl(fd, EVIOCGID, &id);
    ioctl(fd, EVIOCGBIT(0, sizeof evbits), evbits);
    close(fd);
    int f = 0;
    if (TEST(evbits, EV_KEY)) flags[f++] = 'k';
    if (TEST(evbits, EV_ABS)) flags[f++] = 'a';
    if (TEST(evbits, EV_REL)) flags[f++] = 'r';
    snprintf(out, sizeof out, "%s|%s|%04x|%04x|%04x|%04x|%s",
             name, phys, id.bustype, id.vendor, id.product, id.version, flags);
    return (*env)->NewStringUTF(env, out);
}

// Replaces the observed set with these device paths (read-only, never grabbed). Returns how
// many opened.
JNIEXPORT jint JNICALL
Java_com_overdrive_app_keygrab_KeyGrabNative_nativeObserveSet(JNIEnv *env, jclass cls, jobjectArray jpaths) {
    (void)cls;
    obs_close_all();
    jsize n = jpaths == NULL ? 0 : (*env)->GetArrayLength(env, jpaths);
    int opened = 0;
    for (jsize i = 0; i < n && obs_n < OBS_MAX; i++) {
        jstring js = (jstring)(*env)->GetObjectArrayElement(env, jpaths, i);
        const char *p = (*env)->GetStringUTFChars(env, js, NULL);
        int fd = open(p, O_RDONLY | O_CLOEXEC | O_NONBLOCK);
        (*env)->ReleaseStringUTFChars(env, js, p);
        (*env)->DeleteLocalRef(env, js);
        obs_fd[obs_n++] = fd;   // keep the slot even when -1, so indexes match the paths
        if (fd >= 0) opened++;
    }
    return opened;
}

// Next key event from any observed device: out[0]=device index, out[1]=raw code,
// out[2]=value, out[3]/out[4]=event time sec/usec. 1 event, 0 timeout, <0 errno.
JNIEXPORT jint JNICALL
Java_com_overdrive_app_keygrab_KeyGrabNative_nativeObserveRead(JNIEnv *env, jclass cls,
                                                               jintArray jout, jint timeoutMs) {
    (void)cls;
    if (obs_n == 0) { usleep((useconds_t)timeoutMs * 1000); return 0; }
    for (;;) {
        for (int i = 0; i < obs_n; i++) {
            if (obs_fd[i] < 0) continue;
            struct input_event ev;
            ssize_t r;
            while ((r = read(obs_fd[i], &ev, sizeof ev)) == (ssize_t)sizeof ev) {
                if (ev.type != EV_KEY) continue;
                jint out[5] = { i, (jint)ev.code, (jint)ev.value, (jint)ev.time.tv_sec, (jint)ev.time.tv_usec };
                (*env)->SetIntArrayRegion(env, jout, 0, 5, out);
                return 1;
            }
            if (r < 0 && errno != EAGAIN) { close(obs_fd[i]); obs_fd[i] = -1; }  // device gone
        }
        struct pollfd p[OBS_MAX];
        int m = 0;
        for (int i = 0; i < obs_n; i++) if (obs_fd[i] >= 0) { p[m].fd = obs_fd[i]; p[m].events = POLLIN; p[m].revents = 0; m++; }
        if (m == 0) { usleep((useconds_t)timeoutMs * 1000); return 0; }
        int k = poll(p, m, timeoutMs);
        if (k == 0) return 0;
        if (k < 0) return errno == EINTR ? 0 : -errno;
    }
}

JNIEXPORT void JNICALL
Java_com_overdrive_app_keygrab_KeyGrabNative_nativeObserveClose(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    obs_close_all();
}
