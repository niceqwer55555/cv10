// JNI V4L2 frame source for the 6DoF kit stereo camera.
// Reads /dev/video3 (YUYV 640x481, 615680 bytes incl. metadata row) and
// delivers frames to Java via a callback, bypassing Camera2 HAL.
#include <jni.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <errno.h>
#include <fcntl.h>
#include <unistd.h>
#include <pthread.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <linux/videodev2.h>

#define TAG "V4l2Jni"
#define WIDTH 640
#define HEIGHT 481

static JavaVM *g_vm = NULL;
static jobject g_callback = NULL;
static jmethodID g_onFrame = NULL;
static pthread_t g_thread;
static volatile int g_running = 0;
static int g_fd = -1;
static void *g_bufs[4];
static size_t g_lens[4];
static unsigned g_nbufs = 0;

static void logi(JNIEnv *env, const char *msg) {
    jclass cls = (*env)->FindClass(env, "android/util/Log");
    if (!cls) return;
    jmethodID m = (*env)->GetStaticMethodID(env, cls, "i", "(Ljava/lang/String;Ljava/lang/String;)I");
    if (!m) return;
    jstring t = (*env)->NewStringUTF(env, TAG);
    jstring s = (*env)->NewStringUTF(env, msg);
    (*env)->CallStaticIntMethod(env, cls, m, t, s);
    (*env)->DeleteLocalRef(env, t);
    (*env)->DeleteLocalRef(env, s);
    (*env)->DeleteLocalRef(env, cls);
}

static void *reader_thread(void *arg) {
    (void)arg;
    JNIEnv *env = NULL;
    if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) != JNI_OK) return NULL;

    enum v4l2_buf_type type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
    char msg[128];

    while (g_running) {
        struct v4l2_buffer b;
        memset(&b, 0, sizeof(b));
        b.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
        b.memory = V4L2_MEMORY_MMAP;
        if (ioctl(g_fd, VIDIOC_DQBUF, &b) < 0) {
            if (errno == EINTR) continue;
            snprintf(msg, sizeof(msg), "DQBUF failed: %s", strerror(errno));
            logi(env, msg);
            break;
        }
        if (g_callback && g_onFrame && b.bytesused >= (unsigned)(WIDTH * HEIGHT)) {
            jbyteArray arr = (*env)->NewByteArray(env, (jsize)b.bytesused);
            (*env)->SetByteArrayRegion(env, arr, 0, (jsize)b.bytesused,
                                       (const jbyte *)g_bufs[b.index]);
            (*env)->CallVoidMethod(env, g_callback, g_onFrame, arr);
            (*env)->DeleteLocalRef(env, arr);
        }
        if (ioctl(g_fd, VIDIOC_QBUF, &b) < 0) { logi(env, "re-QBUF failed"); break; }
    }
    ioctl(g_fd, VIDIOC_STREAMOFF, &type);
    (*g_vm)->DetachCurrentThread(g_vm);
    return NULL;
}

JNIEXPORT jint JNICALL Java_org_freedesktop_monado_openxr_1runtime_V4l2Source_nativeStart
        (JNIEnv *env, jclass cls, jobject callback) {
    (void)cls;
    if (g_running) return 0;
    (*env)->GetJavaVM(env, &g_vm);

    g_fd = open("/dev/video3", O_RDWR | O_NONBLOCK);
    if (g_fd < 0) { logi(env, "open /dev/video3 failed"); return -1; }

    struct v4l2_format fmt;
    memset(&fmt, 0, sizeof(fmt));
    fmt.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
    fmt.fmt.pix.width = WIDTH;
    fmt.fmt.pix.height = HEIGHT;
    fmt.fmt.pix.pixelformat = V4L2_PIX_FMT_YUYV;
    fmt.fmt.pix.field = V4L2_FIELD_ANY;
    if (ioctl(g_fd, VIDIOC_S_FMT, &fmt) < 0) { logi(env, "S_FMT failed"); close(g_fd); g_fd = -1; return -2; }

    struct v4l2_requestbuffers req;
    memset(&req, 0, sizeof(req));
    req.count = 4; req.type = V4L2_BUF_TYPE_VIDEO_CAPTURE; req.memory = V4L2_MEMORY_MMAP;
    if (ioctl(g_fd, VIDIOC_REQBUFS, &req) < 0) { logi(env, "REQBUFS failed"); close(g_fd); g_fd = -1; return -3; }
    g_nbufs = req.count;
    for (unsigned i = 0; i < g_nbufs; i++) {
        struct v4l2_buffer b; memset(&b, 0, sizeof(b));
        b.type = V4L2_BUF_TYPE_VIDEO_CAPTURE; b.memory = V4L2_MEMORY_MMAP; b.index = i;
        if (ioctl(g_fd, VIDIOC_QUERYBUF, &b) < 0) continue;
        g_bufs[i] = mmap(NULL, b.length, PROT_READ | PROT_WRITE, MAP_SHARED, g_fd, b.m.offset);
        g_lens[i] = b.length;
        if (g_bufs[i] == MAP_FAILED) { g_bufs[i] = NULL; continue; }
        ioctl(g_fd, VIDIOC_QBUF, &b);
    }

    g_callback = (*env)->NewGlobalRef(env, callback);
    jclass cbcls = (*env)->GetObjectClass(env, callback);
    g_onFrame = (*env)->GetMethodID(env, cbcls, "onFrame", "([B)V");
    if (!g_onFrame) { logi(env, "onFrame callback not found"); return -4; }

    enum v4l2_buf_type type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
    if (ioctl(g_fd, VIDIOC_STREAMON, &type) < 0) { logi(env, "STREAMON failed"); return -5; }

    g_running = 1;
    pthread_create(&g_thread, NULL, reader_thread, NULL);
    logi(env, "V4L2 stream started");
    return 0;
}

JNIEXPORT void JNICALL Java_org_freedesktop_monado_openxr_1runtime_V4l2Source_nativeStop
        (JNIEnv *env, jclass cls) {
    (void)cls;
    if (!g_running) return;
    g_running = 0;
    pthread_join(g_thread, NULL);
    if (g_callback && g_vm) {
        JNIEnv *e = NULL;
        if ((*g_vm)->GetEnv(g_vm, (void **)&e, JNI_VERSION_1_6) == JNI_OK) {
            (*e)->DeleteGlobalRef(e, g_callback);
        }
    }
    g_callback = NULL;
    for (unsigned i = 0; i < g_nbufs; i++) if (g_bufs[i]) munmap(g_bufs[i], g_lens[i]);
    if (g_fd >= 0) close(g_fd);
    g_fd = -1;
    logi(env, "V4L2 stream stopped");
}
