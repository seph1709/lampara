// Lists interfaces as glibc's getifaddrs sees them (Node's os.networkInterfaces(), psutil):
// RTM_GETLINK gives the AF_PACKET entries, RTM_GETADDR the addresses. Android 11+ refuses
// apps bind() on route sockets and RTM_GETLINK; the runtime answers both (netlink.rs). Run
// with LAMPARA_NETLINK_LIKE_ANDROID=1, the output must equal a native run's.
#include <ifaddrs.h>
#include <net/if.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>

int main(void) {
    struct ifaddrs *list;
    if (getifaddrs(&list) != 0) { perror("getifaddrs"); return 1; }
    for (struct ifaddrs *i = list; i; i = i->ifa_next) {
        if (!i->ifa_addr || i->ifa_addr->sa_family != AF_PACKET) continue;
        printf("%s:%s%s ", i->ifa_name, i->ifa_flags & IFF_UP ? "up" : "down",
               i->ifa_flags & IFF_LOOPBACK ? ",loopback" : "");
    }
    int inet = 0;
    for (struct ifaddrs *i = list; i; i = i->ifa_next)
        if (i->ifa_addr && i->ifa_addr->sa_family == AF_INET) inet++;
    printf("inet=%d\n", inet);
    freeifaddrs(list);
    return 0;
}
