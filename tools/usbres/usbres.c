/*
 * usbres — read / reset one port of an internal USB hub through Linux usbfs, as root.
 *
 * Why: E01 (Geely head unit, Android 5.1 / kernel 3.10) has an internal hub 1-1 (0424:4715) whose port 2 (usb2
 * connector, shared with an internal 346d:5678 device) and port 4 (usb1 connector) are behind an over-current
 * protection. After the MCU cuts VBUS and restores it, the kernel sometimes leaves the port disabled and nothing
 * enumerates again (2026-12-01: 20 minutes of re-plugging, "charge only"). The kernel log is unreadable on this
 * unit, so the only way to know what the hub thinks about the port is to ask the hub itself: GET_STATUS on the port
 * (wPortStatus / wPortChange: CONNECTION, ENABLE, OVER_CURRENT ...). This is what uhubctl does.
 *
 * Commands (all need root; <hub> is a sysfs device name such as 1-1):
 *   usbres <hub> status [port...]      print decoded port status
 *   usbres <hub> reset <port>          clear C_OVER_CURRENT, then PORT_RESET on that port
 *   usbres <hub> disable <port>        CLEAR_FEATURE(PORT_ENABLE)
 *   usbres <hub> clear <port>          clear C_CONNECTION / C_ENABLE / C_OVER_CURRENT / C_RESET
 *   usbres <hub> power <port> on|off   SET/CLEAR_FEATURE(PORT_POWER) (only hubs with per-port power switching)
 * Output is one line per action, human readable and grep-friendly; exit code 0 on success, 1 on failure.
 */
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <unistd.h>
#include <linux/usbdevice_fs.h>

#define REQ_GET_STATUS 0x00
#define REQ_CLEAR_FEATURE 0x01
#define REQ_SET_FEATURE 0x03
#define RT_PORT_IN 0xA3   /* class, other (port), device-to-host */
#define RT_PORT_OUT 0x23  /* class, other (port), host-to-device */

#define F_CONNECTION 0
#define F_ENABLE 1
#define F_SUSPEND 2
#define F_OVER_CURRENT 3
#define F_RESET 4
#define F_POWER 8
#define F_C_CONNECTION 16
#define F_C_ENABLE 17
#define F_C_SUSPEND 18
#define F_C_OVER_CURRENT 19
#define F_C_RESET 20

static int open_hub(const char *dev, char *path, size_t n) {
    char f[160], buf[64];
    int bus = 0, devn = 0;
    FILE *fp;
    snprintf(f, sizeof f, "/sys/bus/usb/devices/%s/busnum", dev);
    fp = fopen(f, "r");
    if (!fp) { printf("open %s: %s\n", f, strerror(errno)); return -1; }
    if (fgets(buf, sizeof buf, fp)) bus = atoi(buf);
    fclose(fp);
    snprintf(f, sizeof f, "/sys/bus/usb/devices/%s/devnum", dev);
    fp = fopen(f, "r");
    if (!fp) { printf("open %s: %s\n", f, strerror(errno)); return -1; }
    if (fgets(buf, sizeof buf, fp)) devn = atoi(buf);
    fclose(fp);
    if (bus <= 0 || devn <= 0) { printf("bad busnum/devnum for %s\n", dev); return -1; }
    snprintf(path, n, "/dev/bus/usb/%03d/%03d", bus, devn);
    int fd = open(path, O_RDWR);
    if (fd < 0) printf("open %s: %s\n", path, strerror(errno));
    return fd;
}

static int ctrl(int fd, unsigned rt, unsigned req, unsigned val, unsigned idx, unsigned len, void *data) {
    struct usbdevfs_ctrltransfer t;
    memset(&t, 0, sizeof t);
    t.bRequestType = (unsigned char) rt;
    t.bRequest = (unsigned char) req;
    t.wValue = (unsigned short) val;
    t.wIndex = (unsigned short) idx;
    t.wLength = (unsigned short) len;
    t.timeout = 1000;
    t.data = data;
    return ioctl(fd, USBDEVFS_CONTROL, &t);
}

static int get_status(int fd, int port, unsigned *st, unsigned *ch) {
    unsigned char d[4] = {0, 0, 0, 0};
    int r = ctrl(fd, RT_PORT_IN, REQ_GET_STATUS, 0, port, 4, d);
    if (r < 0) return -1;
    *st = d[0] | (d[1] << 8);
    *ch = d[2] | (d[3] << 8);
    return 0;
}

static int feature(int fd, int port, int set, int feat) {
    return ctrl(fd, RT_PORT_OUT, set ? REQ_SET_FEATURE : REQ_CLEAR_FEATURE, feat, port, 0, NULL);
}

static int read_devnum(const char *dev) {
    char f[160], buf[64];
    FILE *fp;
    snprintf(f, sizeof f, "/sys/bus/usb/devices/%s/devnum", dev);
    fp = fopen(f, "r");
    if (!fp) return -1;
    int n = -1;
    if (fgets(buf, sizeof buf, fp)) n = atoi(buf);
    fclose(fp);
    return n;
}

/* Unbind and re-bind the hub's interface (1-1:1.0) so the kernel hub driver re-probes every port with something
 * connected. Children (TBox 1-1.1, RNDIS 1-1.3 ...) drop for a few seconds. Verified by the child devnum changing.
 * Doing it here (not through `echo > unbind` on the root channel) because on 2026-12-01 that returned rc=1 silently. */
static int reprobe(const char *dev) {
    char f[192], child[192], iface[64];
    snprintf(iface, sizeof iface, "%s:1.0", dev);
    snprintf(child, sizeof child, "%s.1", dev); /* TBox modem, always present on E01: its devnum proves re-enumeration */
    int before = read_devnum(child);
    snprintf(f, sizeof f, "/sys/bus/usb/drivers/usb/unbind");
    FILE *fp = fopen(f, "w");
    if (!fp) { printf("reprobe: open unbind: %s\n", strerror(errno)); return -1; }
    size_t w = fwrite(iface, 1, strlen(iface), fp);
    int e1 = ferror(fp) ? errno : 0;
    fclose(fp);
    if (w != strlen(iface)) { printf("reprobe: unbind %s failed: %s\n", iface, e1 ? strerror(e1) : "short write"); return -1; }
    printf("reprobe: unbind %s ok (child %s devnum %d)\n", iface, child, before);
    sleep(1);
    snprintf(f, sizeof f, "/sys/bus/usb/drivers/usb/bind");
    fp = fopen(f, "w");
    if (!fp) { printf("reprobe: open bind: %s\n", strerror(errno)); return -1; }
    w = fwrite(iface, 1, strlen(iface), fp);
    e1 = ferror(fp) ? errno : 0;
    fclose(fp);
    if (w != strlen(iface)) { printf("reprobe: bind %s failed: %s\n", iface, e1 ? strerror(e1) : "short write"); return -1; }
    sleep(2);
    int after = read_devnum(child);
    printf("reprobe: bind %s ok, child %s devnum %d -> %d (%s)\n", iface, child, before, after, after > before && after > 0 ? "re-enumerated" : "NOT re-enumerated");
    return (after > before && after > 0) ? 0 : -1;
}

static void print_status(int fd, int port) {
    unsigned st = 0, ch = 0;
    if (get_status(fd, port, &st, &ch) < 0) {
        printf("port %d status=ERROR(%s)\n", port, strerror(errno));
        return;
    }
    printf("port %d status=0x%04x change=0x%04x connect=%u enable=%u suspend=%u over_current=%u resetting=%u",
           port, st, ch, (st >> 0) & 1, (st >> 1) & 1, (st >> 2) & 1, (st >> 3) & 1, (st >> 4) & 1);
    if (st & 0x0200) printf(" high_speed");
    if (ch) {
        printf(" change:");
        if (ch & 0x0001) printf(" connect");
        if (ch & 0x0002) printf(" enable");
        if (ch & 0x0004) printf(" suspend");
        if (ch & 0x0008) printf(" over_current");
        if (ch & 0x0010) printf(" reset");
    }
    printf("\n");
}

int main(int argc, char **argv) {
    char path[96];
    int fd, port, rc = 0;
    if (argc < 3) {
        printf("usage: usbres <hub> status [port...] | reset <port> | disable <port> | clear <port> | power <port> on|off | reprobe\n");
        return 1;
    }
    if (!strcmp(argv[2], "reprobe")) return reprobe(argv[1]) ? 1 : 0;
    fd = open_hub(argv[1], path, sizeof path);
    if (fd < 0) return 1;
    if (!strcmp(argv[2], "status")) {
        if (argc == 3) {
            printf("usage: usbres <hub> status <port>...\n");
            close(fd);
            return 1;
        }
        for (int i = 3; i < argc; i++) print_status(fd, atoi(argv[i]));
    } else if (argc >= 4 && !strcmp(argv[2], "reset")) {
        port = atoi(argv[3]);
        feature(fd, port, 0, F_C_OVER_CURRENT);
        if (feature(fd, port, 1, F_RESET) < 0) {
            printf("port %d reset: %s\n", port, strerror(errno));
            rc = 1;
        } else {
            printf("port %d reset: ok\n", port);
        }
    } else if (argc >= 4 && !strcmp(argv[2], "disable")) {
        port = atoi(argv[3]);
        if (feature(fd, port, 0, F_ENABLE) < 0) { printf("port %d disable: %s\n", port, strerror(errno)); rc = 1; }
        else printf("port %d disable: ok\n", port);
    } else if (argc >= 4 && !strcmp(argv[2], "clear")) {
        port = atoi(argv[3]);
        int feats[] = {F_C_CONNECTION, F_C_ENABLE, F_C_OVER_CURRENT, F_C_RESET};
        for (unsigned i = 0; i < sizeof feats / sizeof feats[0]; i++) {
            if (feature(fd, port, 0, feats[i]) < 0) { printf("port %d clear feature %d: %s\n", port, feats[i], strerror(errno)); rc = 1; }
        }
        if (!rc) printf("port %d clear: ok\n", port);
    } else if (argc >= 5 && !strcmp(argv[2], "power")) {
        port = atoi(argv[3]);
        int on = !strcmp(argv[4], "on");
        if (feature(fd, port, on, F_POWER) < 0) { printf("port %d power %s: %s\n", port, on ? "on" : "off", strerror(errno)); rc = 1; }
        else printf("port %d power %s: ok\n", port, on ? "on" : "off");
    } else {
        printf("unknown command %s\n", argv[2]);
        rc = 1;
    }
    close(fd);
    return rc;
}
