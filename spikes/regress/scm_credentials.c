// sendmsg with SCM_CREDENTIALS carrying the guest's own ids (root to it), as GLib's D-Bus
// authentication sends them. The kernel accepts only the sender's real ids, so the runtime
// sends the app's (handler.rs, send_with_credentials) and restores the guest's buffer.
// XFCE could not reach its settings without it ("Error sending credentials: Operation not
// permitted"). Prints "sent 1, uid field 0" when both hold.
#define _GNU_SOURCE
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

int main(void) {
    int sv[2];
    if (socketpair(AF_UNIX, SOCK_STREAM, 0, sv) != 0) return 1;
    struct ucred cr = {getpid(), getuid(), getgid()};
    char buf[CMSG_SPACE(sizeof cr)];
    char b = 0;
    struct iovec iov = {&b, 1};
    struct msghdr m = {0};
    m.msg_iov = &iov;
    m.msg_iovlen = 1;
    m.msg_control = buf;
    m.msg_controllen = sizeof buf;
    struct cmsghdr *h = CMSG_FIRSTHDR(&m);
    h->cmsg_level = SOL_SOCKET;
    h->cmsg_type = SCM_CREDENTIALS;
    h->cmsg_len = CMSG_LEN(sizeof cr);
    memcpy(CMSG_DATA(h), &cr, sizeof cr);
    ssize_t r = sendmsg(sv[0], &m, 0);
    struct ucred after;
    memcpy(&after, CMSG_DATA(h), sizeof after);
    printf("sent %zd, uid field %u\n", r, after.uid);
    return 0;
}
