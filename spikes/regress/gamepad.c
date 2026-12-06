// The game controller device (ADR-0025): /dev/input/event200 under the runtime.
// The test plays the display server itself (its socket in the rootfs's
// /tmp/.lampara-display/gamepad), then opens the device the way SDL's Linux joystick driver
// does: stat, open, the capability and range requests, non-blocking reads of input_event
// records. Prints "ok" or what differs; exit 0 only when all hold.
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <sys/un.h>
#include <termios.h>
#include <unistd.h>

static int failed;
#define CHECK(c, ...) do { if (!(c)) { printf("FAIL %s: ", #c); printf(__VA_ARGS__); printf("\n"); failed = 1; } } while (0)
#define TEST_BIT(b, a) ((a)[(b) / 8] & (1 << ((b) % 8)))

int main(void) {
    mkdir("/tmp/.lampara-display", 0700);
    unlink("/tmp/.lampara-display/gamepad");
    int srv = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    struct sockaddr_un sa = {.sun_family = AF_UNIX};
    strcpy(sa.sun_path, "/tmp/.lampara-display/gamepad");
    if (bind(srv, (struct sockaddr *)&sa, sizeof sa) || listen(srv, 4)) {
        printf("FAIL server: %s\n", strerror(errno));
        return 1;
    }

    struct stat st;
    CHECK(stat("/dev/input/event200", &st) == 0, "stat: %s", strerror(errno));
    CHECK(S_ISCHR(st.st_mode), "mode %o", st.st_mode);
    CHECK(major(st.st_rdev) == 13 && minor(st.st_rdev) == 264, "rdev %u:%u", major(st.st_rdev), minor(st.st_rdev));
    CHECK(access("/dev/input/event200", R_OK | W_OK) == 0, "access: %s", strerror(errno));

    int fd = open("/dev/input/event200", O_RDWR | O_CLOEXEC);
    CHECK(fd >= 0, "open: %s", strerror(errno));
    if (fd < 0) return 1;
    int peer = accept(srv, NULL, NULL);
    CHECK(peer >= 0, "accept: %s", strerror(errno));

    unsigned char ev[8] = {0}, key[96] = {0}, abs[8] = {0};
    CHECK(ioctl(fd, EVIOCGBIT(0, sizeof ev), ev) >= 0, "EVIOCGBIT(0): %s", strerror(errno));
    CHECK(TEST_BIT(EV_KEY, ev) && TEST_BIT(EV_ABS, ev), "event types %02x", ev[0]);
    CHECK(ioctl(fd, EVIOCGBIT(EV_KEY, sizeof key), key) >= 0, "EVIOCGBIT(EV_KEY)");
    CHECK(TEST_BIT(BTN_A, key) && TEST_BIT(BTN_START, key) && TEST_BIT(BTN_THUMBR, key) && !TEST_BIT(BTN_C, key), "buttons");
    CHECK(ioctl(fd, EVIOCGBIT(EV_ABS, sizeof abs), abs) >= 0, "EVIOCGBIT(EV_ABS)");
    CHECK(TEST_BIT(ABS_X, abs) && TEST_BIT(ABS_RZ, abs) && TEST_BIT(ABS_HAT0Y, abs), "axes");
    char name[64] = "";
    CHECK(ioctl(fd, EVIOCGNAME(sizeof name), name) > 0 && !strcmp(name, "Lampara Gamepad"), "name '%s'", name);
    struct input_id id;
    CHECK(ioctl(fd, EVIOCGID, &id) == 0 && id.vendor == 0x045e && id.product == 0x028e, "id %04x:%04x", id.vendor, id.product);
    struct input_absinfo ai;
    CHECK(ioctl(fd, EVIOCGABS(ABS_X), &ai) == 0 && ai.minimum == -32768 && ai.maximum == 32767, "ABS_X %d..%d", ai.minimum, ai.maximum);
    CHECK(ioctl(fd, EVIOCGABS(ABS_Z), &ai) == 0 && ai.minimum == 0 && ai.maximum == 255, "ABS_Z %d..%d", ai.minimum, ai.maximum);
    CHECK(ioctl(fd, EVIOCGABS(ABS_MISC), &ai) < 0 && errno == EINVAL, "an axis it has not");
    int ver = 0;
    CHECK(ioctl(fd, EVIOCGVERSION, &ver) == 0 && ver == 0x010001, "version %x", ver);
    CHECK(fcntl(fd, F_SETFL, O_NONBLOCK) == 0, "O_NONBLOCK");

    struct input_event in[32];
    CHECK(read(fd, in, sizeof in) < 0 && errno == EAGAIN, "empty read: %s", strerror(errno));
    struct input_event out[3] = {
        {.type = EV_KEY, .code = BTN_A, .value = 1},
        {.type = EV_ABS, .code = ABS_X, .value = -32768},
        {.type = EV_SYN, .code = SYN_REPORT, .value = 0},
    };
    CHECK(write(peer, out, sizeof out) == sizeof out, "server write");
    ssize_t n = read(fd, in, sizeof in);
    CHECK(n == (ssize_t)sizeof out, "read %zd", n);
    CHECK(in[0].type == EV_KEY && in[0].code == BTN_A && in[0].value == 1 && in[1].value == -32768 && in[2].type == EV_SYN, "events");

    // Requests that are not the input device's: the socket's own (FIONREAD), and terminal
    // requests on other descriptors keep their rule.
    int avail = -1;
    CHECK(ioctl(fd, FIONREAD, &avail) == 0 && avail == 0, "FIONREAD %d", avail);
    int p[2];
    pipe(p);
    struct termios t;
    CHECK(tcgetattr(p[0], &t) < 0 && errno == ENOTTY, "TCGETS on a pipe: %s", strerror(errno));

    close(fd);
    close(peer);
    close(srv);
    unlink("/tmp/.lampara-display/gamepad");
    // Without the display server there is no device.
    CHECK(open("/dev/input/event200", O_RDONLY) < 0 && errno == ENOENT, "no server: %s", strerror(errno));
    if (!failed) printf("ok\n");
    return failed;
}
