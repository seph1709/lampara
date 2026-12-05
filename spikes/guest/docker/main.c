// lampara-docker: listens on /run/docker.sock (and /var/run/docker.sock), one thread per
// connection. Started by `systemctl start docker` (lampara-svc), or by hand.
#define _GNU_SOURCE
#include "engine.h"

#include <errno.h>
#include <poll.h>
#include <signal.h>
#include <sys/wait.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

// containerd's own socket (dockerd connects there; see run_dockerd), and its dockerd.
#define ENGINE_SOCK "/run/lampara-containerd.sock"
static volatile pid_t dockerd_pid;
extern int engine_stopping;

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
    cgroup_stop();
    if (dockerd_pid > 0) kill(dockerd_pid, SIGTERM);
    unlink(SOCKET_PATH);
    unlink(ENGINE_SOCK);
    _exit(0);
}

// A group's id from /etc/group (getgrnam needs NSS, which a static program lacks), or -1.
static int group_id(const char *name) {
    FILE *f = fopen("/etc/group", "re");
    if (!f) return -1;
    char line[1024];
    int id = -1;
    size_t n = strlen(name);
    while (fgets(line, sizeof line, f)) {
        if (!strncmp(line, name, n) && line[n] == ':') {
            char *p = strchr(line + n + 1, ':');
            if (p) id = atoi(p + 1);
            break;
        }
    }
    fclose(f);
    return id;
}

// ------------------------------------------------------------------ dockerd and containerd
//
// As Docker's own engine, two processes: `dockerd` answers the API on /run/docker.sock and
// passes each connection to `containerd`, the engine itself, which runs and supervises every
// container (their parent, reaper and memory controller). The engine starts dockerd (this
// program again, with --dockerd) and starts it again if it ends; dockerd ends with the engine.

static int listen_on(const char *path) {
    int s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    struct sockaddr_un a = {.sun_family = AF_UNIX};
    snprintf(a.sun_path, sizeof a.sun_path, "%s", path);
    unlink(path);
    if (s < 0 || bind(s, (struct sockaddr *)&a, sizeof a) != 0 || listen(s, 64) != 0) {
        log_engine("cannot listen on %s: %s", path, strerror(errno));
        if (s >= 0) close(s);
        return -1;
    }
    return s;
}

static int connect_to(const char *path) {
    int s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    struct sockaddr_un a = {.sun_family = AF_UNIX};
    snprintf(a.sun_path, sizeof a.sun_path, "%s", path);
    if (s >= 0 && connect(s, (struct sockaddr *)&a, sizeof a) == 0) return s;
    if (s >= 0) close(s);
    return -1;
}

// One API connection, both ways until both ends are done (attach and exec streams included).
static void *pass_through(void *arg) {
    int client = (int)(long)arg;
    int engine = connect_to(ENGINE_SOCK);
    if (engine < 0) {
        close(client);
        return NULL;
    }
    int open_in = 1, open_out = 1;
    char buf[65536];
    while (open_in || open_out) {
        struct pollfd p[2] = {{open_in ? client : -1, POLLIN, 0}, {open_out ? engine : -1, POLLIN, 0}};
        if (poll(p, 2, -1) < 0) {
            if (errno == EINTR) continue;
            break;
        }
        for (int i = 0; i < 2; i++) {
            if (!(p[i].revents & (POLLIN | POLLHUP | POLLERR))) continue;
            int from = i ? engine : client, to = i ? client : engine;
            ssize_t n = read(from, buf, sizeof buf);
            if (n <= 0 || write_full(to, buf, (size_t)n) != 0) {
                shutdown(to, SHUT_WR);  // the other side reads the end, as through one socket
                if (i) open_out = 0;
                else open_in = 0;
            }
        }
    }
    close(engine);
    close(client);
    return NULL;
}

static void start_thread_for(void *(*fn)(void *), long arg) {
    pthread_t t;
    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
    pthread_attr_setstacksize(&attr, 1 << 20);
    if (pthread_create(&t, &attr, fn, (void *)arg) != 0) close((int)arg);
    pthread_attr_destroy(&attr);
}

// dockerd: /run/docker.sock, root:docker 0660 as Docker leaves it, every connection to the engine.
static int run_dockerd(void) {
    prctl(PR_SET_NAME, "dockerd", 0, 0, 0);
    prctl(PR_SET_PDEATHSIG, SIGTERM, 0, 0, 0);  // ends with the engine
    signal(SIGPIPE, SIG_IGN);
    int s = listen_on(SOCKET_PATH);
    if (s < 0) return 1;
    chmod(SOCKET_PATH, 0660);
    // root:docker: members of the docker group use docker without sudo.
    int docker_gid = group_id("docker");
    if (docker_gid >= 0 && chown(SOCKET_PATH, 0, (gid_t)docker_gid) != 0) log_engine("cannot give %s to the docker group", SOCKET_PATH);
    // /var/run is /run on most systems; where it is a directory of its own, a link.
    struct stat st;
    if (lstat("/var/run", &st) == 0 && S_ISDIR(st.st_mode)) {
        unlink("/var/run/docker.sock");
        if (symlink(SOCKET_PATH, "/var/run/docker.sock") != 0) log_engine("cannot link /var/run/docker.sock");
    }
    log_engine("dockerd: listening on %s", SOCKET_PATH);
    for (;;) {
        int fd = accept4(s, NULL, NULL, SOCK_CLOEXEC);
        if (fd < 0) {
            if (errno == EINTR) continue;
            log_engine("dockerd: accept: %s", strerror(errno));
            continue;
        }
        start_thread_for(pass_through, fd);
    }
}

// The engine keeps dockerd running: started once its own socket listens, again if it ends.
static void *keep_dockerd(void *arg) {
    (void)arg;
    for (;;) {
        pid_t pid = fork();
        if (pid == 0) {
            sigset_t none;
            sigemptyset(&none);
            sigprocmask(SIG_SETMASK, &none, NULL);
            execl("/proc/self/exe", "dockerd", "--dockerd", (char *)NULL);
            _exit(127);
        }
        if (pid < 0) {
            sleep(1);
            continue;
        }
        dockerd_pid = pid;
        int st;
        while (waitpid(pid, &st, 0) < 0 && errno == EINTR) {}
        if (engine_stopping) return NULL;
        log_engine("dockerd ended (%d): starting it again", WIFEXITED(st) ? WEXITSTATUS(st) : 128 + WTERMSIG(st));
        sleep(1);
    }
}

int main(int argc, char **argv) {
    if (argc > 1 && (!strcmp(argv[1], "--version") || !strcmp(argv[1], "-v"))) {
        printf("Docker version " ENGINE_VERSION " (Lampara engine, API " API_VERSION ")\n");
        return 0;
    }
    if (argc > 1 && !strcmp(argv[1], "--dockerd")) return run_dockerd();
    // The engine is containerd (see above); its dockerd answers the API.
    prctl(PR_SET_NAME, "containerd", 0, 0, 0);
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
    int s = listen_on(ENGINE_SOCK);
    if (s < 0) return 1;
    chmod(ENGINE_SOCK, 0600);  // dockerd (root) is its only client
    cgroup_start();  // the memory controller (cgroup.c)
    log_engine("Lampara Docker engine " ENGINE_VERSION " (API " API_VERSION "): containerd on %s", ENGINE_SOCK);
    networks_load();
    containers_load();
    pthread_t keeper;
    pthread_create(&keeper, NULL, keep_dockerd, NULL);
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
