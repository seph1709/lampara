// lampara-docker: listens on /run/docker.sock (and /var/run/docker.sock), one thread per
// connection. Started by `systemctl start docker` (lampara-svc), or by hand.
#define _GNU_SOURCE
#include "engine.h"

#include <errno.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

static void *connection(void *arg) {
    int fd = (int)(long)arg;
    serve_connection(fd);
    return NULL;
}

static void *stop_waiter(void *arg) {
    (void)arg;
    sigset_t stop;
    sigemptyset(&stop);
    sigaddset(&stop, SIGTERM);
    sigaddset(&stop, SIGINT);
    sigaddset(&stop, SIGHUP);
    int sig = 0;
    sigwait(&stop, &sig);
    log_engine("signal %d: stopping", sig);
    containers_shutdown();
    unlink(SOCKET_PATH);
    _exit(0);
}

int main(int argc, char **argv) {
    if (argc > 1 && (!strcmp(argv[1], "--version") || !strcmp(argv[1], "-v"))) {
        printf("Docker version " ENGINE_VERSION " (Lampara engine, API " API_VERSION ")\n");
        return 0;
    }
    signal(SIGPIPE, SIG_IGN);
    // SIGTERM, SIGINT, SIGHUP: handled by one thread (stopping the containers first); every
    // other thread, and so every container (launch() clears its mask), inherits them blocked.
    sigset_t stop;
    sigemptyset(&stop);
    sigaddset(&stop, SIGTERM);
    sigaddset(&stop, SIGINT);
    sigaddset(&stop, SIGHUP);
    pthread_sigmask(SIG_BLOCK, &stop, NULL);
    pthread_t waiter;
    pthread_create(&waiter, NULL, stop_waiter, NULL);
    mkdirs(DATA "/images");
    mkdirs(DATA "/containers");
    mkdirs(DATA "/tmp");
    mkdirs("/run");
    int s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    struct sockaddr_un a = {.sun_family = AF_UNIX};
    snprintf(a.sun_path, sizeof a.sun_path, "%s", SOCKET_PATH);
    unlink(SOCKET_PATH);
    if (s < 0 || bind(s, (struct sockaddr *)&a, sizeof a) != 0 || listen(s, 64) != 0) {
        log_engine("cannot listen on %s: %s", SOCKET_PATH, strerror(errno));
        return 1;
    }
    chmod(SOCKET_PATH, 0660);
    // /var/run is /run on most systems; where it is a directory of its own, a link.
    struct stat st;
    if (lstat("/var/run", &st) == 0 && S_ISDIR(st.st_mode)) {
        unlink("/var/run/docker.sock");
        if (symlink(SOCKET_PATH, "/var/run/docker.sock") != 0) log_engine("cannot link /var/run/docker.sock");
    }
    log_engine("Lampara Docker engine " ENGINE_VERSION " (API " API_VERSION ") listening on %s", SOCKET_PATH);
    networks_load();
    containers_load();
    for (;;) {
        int fd = accept4(s, NULL, NULL, SOCK_CLOEXEC);
        if (fd < 0) {
            if (errno == EINTR) continue;
            log_engine("accept: %s", strerror(errno));
            continue;
        }
        pthread_t t;
        pthread_attr_t attr;
        pthread_attr_init(&attr);
        pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
        pthread_attr_setstacksize(&attr, 1 << 20);
        if (pthread_create(&t, &attr, connection, (void *)(long)fd) != 0) close(fd);
        pthread_attr_destroy(&attr);
    }
}
