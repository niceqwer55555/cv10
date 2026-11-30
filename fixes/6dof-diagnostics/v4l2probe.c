// V4L2 diagnostic for the 6DoF kit's UVC stereo camera (/dev/video3).
// Run as root on device. Prints supported formats, sets YUY2 640x481, captures frames.
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <errno.h>
#include <fcntl.h>
#include <unistd.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <linux/videodev2.h>

static const char *DEV = "/dev/video3";

static void print_fmt(const struct v4l2_format *f) {
    printf("  fmt: w=%u h=%u pixfmt=0x%08x (%.4s) field=%d size=%u\n",
           f->fmt.pix.width, f->fmt.pix.height, f->fmt.pix.pixelformat,
           (char *)&f->fmt.pix.pixelformat, f->fmt.pix.field, f->fmt.pix.sizeimage);
}

int main(int argc, char **argv) {
    const char *dev = argc > 1 ? argv[1] : DEV;
    int fd = open(dev, O_RDWR);
    if (fd < 0) { printf("open %s failed: %s\n", dev, strerror(errno)); return 1; }
    printf("opened %s\n", dev);

    struct v4l2_capability cap;
    memset(&cap, 0, sizeof(cap));
    if (ioctl(fd, VIDIOC_QUERYCAP, &cap) < 0) printf("QUERYCAP failed: %s\n", strerror(errno));
    else printf("cap: driver=%.16s card=%.32s ver=%u.%u caps=0x%08x\n",
                cap.driver, cap.card, cap.version >> 16, (cap.version >> 8) & 0xff, cap.capabilities);

    // Enumerate supported pixel formats and frame sizes.
    struct v4l2_fmtdesc fmtd;
    memset(&fmtd, 0, sizeof(fmtd));
    fmtd.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
    printf("supported formats:\n");
    while (ioctl(fd, VIDIOC_ENUM_FMT, &fmtd) == 0) {
        printf("  idx=%u flags=0x%x pixfmt=0x%08x (%.4s) desc=%.32s\n",
               fmtd.index, fmtd.flags, fmtd.pixelformat, (char *)&fmtd.pixelformat, fmtd.description);
        struct v4l2_frmsizeenum frm;
        memset(&frm, 0, sizeof(frm));
        frm.pixel_format = fmtd.pixelformat;
        while (ioctl(fd, VIDIOC_ENUM_FRAMESIZES, &frm) == 0) {
            if (frm.type == V4L2_FRMSIZE_TYPE_DISCRETE)
                printf("    size %ux%u\n", frm.discrete.width, frm.discrete.height);
            else if (frm.type == V4L2_FRMSIZE_TYPE_CONTINUOUS)
                printf("    size continuous %ux%u..%ux%u\n", frm.stepwise.min_width, frm.stepwise.min_height,
                       frm.stepwise.max_width, frm.stepwise.max_height);
            frm.index++;
        }
        fmtd.index++;
    }

    // Set YUYV 640x481 (matches Cv10KitReport FRAME_WIDTH=1280 bytes/row, height=481).
    struct v4l2_format fmt;
    memset(&fmt, 0, sizeof(fmt));
    fmt.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
    fmt.fmt.pix.width = 640;
    fmt.fmt.pix.height = 481;
    fmt.fmt.pix.pixelformat = V4L2_PIX_FMT_YUYV;
    fmt.fmt.pix.field = V4L2_FIELD_ANY;
    if (ioctl(fd, VIDIOC_S_FMT, &fmt) < 0) { printf("S_FMT failed: %s\n", strerror(errno)); }
    else { printf("after S_FMT:\n"); print_fmt(&fmt); }

    // Request mmap buffers.
    struct v4l2_requestbuffers req;
    memset(&req, 0, sizeof(req));
    req.count = 4; req.type = V4L2_BUF_TYPE_VIDEO_CAPTURE; req.memory = V4L2_MEMORY_MMAP;
    if (ioctl(fd, VIDIOC_REQBUFS, &req) < 0) { printf("REQBUFS failed: %s\n", strerror(errno)); close(fd); return 2; }
    printf("REQBUFS count=%u\n", req.count);

    void *bufs[4] = {0}; size_t lens[4] = {0};
    for (unsigned i = 0; i < req.count; i++) {
        struct v4l2_buffer b; memset(&b, 0, sizeof(b));
        b.type = V4L2_BUF_TYPE_VIDEO_CAPTURE; b.memory = V4L2_MEMORY_MMAP; b.index = i;
        if (ioctl(fd, VIDIOC_QUERYBUF, &b) < 0) { printf("QUERYBUF %u failed\n", i); continue; }
        bufs[i] = mmap(NULL, b.length, PROT_READ | PROT_WRITE, MAP_SHARED, fd, b.m.offset);
        lens[i] = b.length;
        if (bufs[i] == MAP_FAILED) { printf("mmap %u failed\n", i); bufs[i] = NULL; continue; }
        if (ioctl(fd, VIDIOC_QBUF, &b) < 0) printf("QBUF %u failed: %s\n", i, strerror(errno));
    }

    enum v4l2_buf_type type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
    if (ioctl(fd, VIDIOC_STREAMON, &type) < 0) { printf("STREAMON failed: %s\n", strerror(errno)); close(fd); return 3; }
    printf("STREAMON ok\n");

    for (int f = 0; f < 5; f++) {
        struct v4l2_buffer b; memset(&b, 0, sizeof(b));
        b.type = V4L2_BUF_TYPE_VIDEO_CAPTURE; b.memory = V4L2_MEMORY_MMAP;
        if (ioctl(fd, VIDIOC_DQBUF, &b) < 0) { printf("DQBUF %d failed: %s\n", f, strerror(errno)); break; }
        unsigned char *p = bufs[b.index];
        printf("frame %d idx=%u bytesused=%u first16=", f, b.index, b.bytesused);
        for (int j = 0; j < 16 && j < (int)b.bytesused; j++) printf("%02x ", p[j]);
        printf("\n");
        printf("  tail64=");
        for (int j = (int)b.bytesused - 64; j < (int)b.bytesused; j++) printf("%02x ", p[j]);
        printf("\n");
        if (f == 0) {
            char path[64]; snprintf(path, sizeof(path), "/data/local/tmp/kitframe0.y8");
            FILE *fp = fopen(path, "wb");
            if (fp) { fwrite(p, 1, b.bytesused, fp); fclose(fp); printf("  saved %s\n", path); }
        }
        if (ioctl(fd, VIDIOC_QBUF, &b) < 0) printf("re-QBUF failed\n");
    }

    ioctl(fd, VIDIOC_STREAMOFF, &type);
    for (unsigned i = 0; i < req.count; i++) if (bufs[i]) munmap(bufs[i], lens[i]);
    close(fd);
    return 0;
}
