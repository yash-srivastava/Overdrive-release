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
#include <time.h>
#include <unistd.h>

#define BITS(n) (((n) + 7) / 8)
#define TEST(b, i) ((b)[(i) / 8] & (1 << ((i) % 8)))

// Tags the clone so the app's accessibility service can tell forwarded keys apart.
#define CLONE_PHYS "overdrive-keygrab"

static int src_fd = -1;
static int out_fd = -1;
static pthread_mutex_t out_lock = PTHREAD_MUTEX_INITIALIZER;
// Keys this reader saw go down and not up yet, for the SYN_DROPPED resync. Read thread only.
static unsigned char down_bits[BITS(KEY_CNT)];
// UPs owed after an overflow: keys seen down that the kernel now reports up. Read thread only.
static int owed_up[KEY_CNT];
static int owed_n = 0;

static void close_all(void) {
    if (src_fd >= 0) { ioctl(src_fd, EVIOCGRAB, (void *)0); close(src_fd); src_fd = -1; }
    pthread_mutex_lock(&out_lock);
    if (out_fd >= 0) { ioctl(out_fd, UI_DEV_DESTROY); close(out_fd); out_fd = -1; }
    pthread_mutex_unlock(&out_lock);
}

// "name|phys|vendor|product|version" of an evdev node, or null when it can't be opened. Used to find the source
// device: SELinux denies the shell domain the sysfs name files, but the device node itself
// is readable (group input) and answers EVIOCGNAME / EVIOCGPHYS.
JNIEXPORT jstring JNICALL
Java_com_overdrive_app_keygrab_KeyGrabNative_nativeDeviceInfo(JNIEnv *env, jclass cls, jstring jdev) {
    (void)cls;
    const char *dev = (*env)->GetStringUTFChars(env, jdev, NULL);
    int fd = open(dev, O_RDONLY | O_CLOEXEC | O_NONBLOCK);
    (*env)->ReleaseStringUTFChars(env, jdev, dev);
    if (fd < 0) return NULL;
    char name[128] = {0}, phys[128] = {0}, out[300];
    struct input_id id = {0};
    ioctl(fd, EVIOCGNAME(sizeof name - 1), name);
    ioctl(fd, EVIOCGPHYS(sizeof phys - 1), phys);
    ioctl(fd, EVIOCGID, &id);
    close(fd);
    snprintf(out, sizeof out, "%s|%s|%d|%d|%d", name, phys, id.vendor, id.product, id.version);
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
    // The clone replays keys only: a device that also reports a dial or wheel would lose
    // those events while grabbed, so refuse it.
    if (TEST(evbits, EV_REL) || TEST(evbits, EV_ABS)) { close_all(); return -EOPNOTSUPP; }
    // Monotonic event times, so Java can age events against SystemClock.uptimeMillis().
    int clk = CLOCK_MONOTONIC;
    ioctl(src_fd, EVIOCSCLOCKID, &clk);
    memset(down_bits, 0, sizeof down_bits);
    owed_n = 0;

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

// Number of keys the source device reports as down right now (EVIOCGKEY), or a negative
// errno. Checked right after the grab: a key held across the grab start would be left down in
// Android, since its UP would only reach the clone.
JNIEXPORT jint JNICALL
Java_com_overdrive_app_keygrab_KeyGrabNative_nativeKeysDown(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    if (src_fd < 0) return -EBADF;
    unsigned char bits[BITS(KEY_CNT)];
    memset(bits, 0, sizeof bits);
    if (ioctl(src_fd, EVIOCGKEY(sizeof bits), bits) < 0) return -errno;
    int n = 0;
    for (int k = 0; k < KEY_CNT; k++) if (TEST(bits, k)) n++;
    return n;
}

// Waits up to timeoutMs for the next key event. Returns 1 and fills out[0]=raw code,
// out[1]=value (1 down, 0 up, 2 repeat), out[2]=event time seconds, out[3]=microseconds
// (CLOCK_MONOTONIC, set at open); 0 on timeout; a negative errno on error. After SYN_DROPPED
// (the kernel buffer overflowed) the key state is read back with EVIOCGKEY, and every key seen
// down that is now up comes back as an UP, so an overflow can't leave a key stuck down.
JNIEXPORT jint JNICALL
Java_com_overdrive_app_keygrab_KeyGrabNative_nativeRead(JNIEnv *env, jclass cls,
                                                        jintArray jout, jint timeoutMs) {
    (void)cls;
    if (src_fd < 0) return -EBADF;
    for (;;) {
        if (owed_n > 0) {
            struct timespec now;
            clock_gettime(CLOCK_MONOTONIC, &now);
            jint out[4] = { (jint)owed_up[--owed_n], 0, (jint)now.tv_sec, (jint)(now.tv_nsec / 1000) };
            (*env)->SetIntArrayRegion(env, jout, 0, 4, out);
            return 1;
        }
        struct input_event ev;
        ssize_t r = read(src_fd, &ev, sizeof ev);
        if (r == (ssize_t)sizeof ev) {
            if (ev.type == EV_SYN && ev.code == SYN_DROPPED) {
                // Discard the rest of the broken packet, then resync from the device state.
                struct input_event skip;
                while (read(src_fd, &skip, sizeof skip) == (ssize_t)sizeof skip) {
                    if (skip.type == EV_SYN && skip.code == SYN_REPORT) break;
                }
                unsigned char now_bits[BITS(KEY_CNT)];
                memset(now_bits, 0, sizeof now_bits);
                if (ioctl(src_fd, EVIOCGKEY(sizeof now_bits), now_bits) >= 0) {
                    for (int k = 0; k < KEY_CNT && owed_n < KEY_CNT; k++) {
                        if (TEST(down_bits, k) && !TEST(now_bits, k)) {
                            owed_up[owed_n++] = k;
                            down_bits[k / 8] &= (unsigned char)~(1 << (k % 8));
                        }
                    }
                }
                continue;
            }
            if (ev.type != EV_KEY || ev.code >= KEY_CNT) continue;  // SYN/MSC: the clone gets its own SYN
            if (ev.value == 1) down_bits[ev.code / 8] |= (unsigned char)(1 << (ev.code % 8));
            else if (ev.value == 0) down_bits[ev.code / 8] &= (unsigned char)~(1 << (ev.code % 8));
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
