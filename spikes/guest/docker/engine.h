// lampara-docker: a Docker engine for systems under the Lampara runtime (ADR-0023).
//
// The official `docker` and `docker compose` clients talk to it on /run/docker.sock through
// Docker's HTTP API. Images come from registries (layers checked by SHA-256), containers are
// copies of their image's root, and their programs run in them through the runtime's chroot,
// with their own loopback address (LAMPARA_IP), volumes and bind mounts (LAMPARA_BINDS),
// published ports relayed by the engine, and the classic builder for `docker build`.
#pragma once
#include <pthread.h>
#include <stddef.h>
#include <sys/types.h>
#include <time.h>

#include "json.h"

#define ENGINE_VERSION "27.5.0-lampara"
#define API_VERSION "1.45"
#define API_MIN "1.24"
#define DATA "/var/lib/lampara-docker"
#define SOCKET_PATH "/run/docker.sock"
#define BUSYBOX "/.lampara/busybox"

// ------------------------------------------------------------------ util.c
int run(const char *const argv[], const char *out_path);  // waits; exit status (or 128+signal)
int run_capture(const char *const argv[], struct buf *out);  // stdout into `out`
char *read_all(const char *path, size_t *len);  // NULL if unreadable; NUL-terminated
int write_all_file(const char *path, const char *data, size_t len);
void mkdirs(const char *path);
void remove_tree(const char *path);
int file_exists(const char *path);
void random_hex(char *out, int n);  // n hex digits, NUL-terminated
void sha256_file(const char *path, char out[65]);
void sha256_text(const char *data, size_t len, char out[65]);
const char *platform_arch(void);  // "arm64" or "amd64"
void iso_time(time_t t, char *out, size_t n);
long iso_to_epoch(const char *iso);  // UTC
void human_ago(time_t t, char *out, size_t n);  // "5 minutes"
void log_engine(const char *fmt, ...) __attribute__((format(printf, 1, 2)));
// Docker's filters ({"key":{"value":true}} or {"key":["value"]}): the values given for `key`.
int filter_values(const struct json *filters, const char *key, const char **out, int max);
int filter_match(const struct json *filters, const char *key, const char *value);  // 1 when none given
int filter_regex(const struct json *filters, const char *key, const char *value);
int labels_match(const struct json *filters, const struct json *labels);

// ------------------------------------------------------------------ http.c
struct req {
    int fd;
    char method[16];
    char path[2048];   // without the /v1.xx prefix and the query
    char query[4096];
    char *body;
    size_t body_len;
    int keep_alive;
    char registry_auth[4096];  // X-Registry-Auth (base64 JSON), if sent
};
int http_read(int fd, struct req *r);  // 1 when a request was read, 0 at the end
void http_reply(int fd, int code, const char *type, const char *body, size_t len);
void http_json(int fd, int code, struct buf *b);
void http_error(int fd, int code, const char *fmt, ...) __attribute__((format(printf, 3, 4)));
void http_no_content(int fd);
void http_stream_begin(int fd, const char *type);   // chunked
void http_stream_begin_with(int fd, const char *type, const char *extra);
void http_reply_with(int fd, int code, const char *type, const char *extra, const char *body, size_t len);
void http_chunk(int fd, const char *data, size_t len);
void http_stream_end(int fd);
void http_hijack(int fd, int multiplexed);          // 101 UPGRADED
int query_get(const struct req *r, const char *key, char *out, size_t n);
int query_true(const struct req *r, const char *key);
int query_nth(const struct req *r, const char *key, int nth, char *out, size_t n);  // the nth value of a repeated key
int write_full(int fd, const void *data, size_t len);

// ------------------------------------------------------------------ registry.c
struct image_ref {
    char registry[256];  // registry-1.docker.io
    char repo[512];      // library/nginx
    char tag[128];       // latest (or empty with a digest)
    char digest[80];     // sha256:... or empty
    char display[700];   // nginx:latest, as the user sees it
};
int parse_ref(const char *text, struct image_ref *ref);
int unzstd_file(const char *in_path, const char *out_path, char *err, size_t errn);
int unpack_layer(const char *blob, const char *root, const char *media, char *err, size_t errn);  // OCI whiteouts applied
int untar_fd(int fd, const char *root, char *err, size_t errn);  // untar.c: a tar stream, whiteouts applied
void registry_use_auth(const char *x_registry_auth);  // for this thread's pulls
int registry_search(const char *term, int limit, struct buf *out, char *err, size_t errn);
int registry_login(const char *user, const char *pass, const char *server, char *err, size_t errn);
// Pulls into the store; progress as Docker's JSON lines through `progress(ctx, line)`.
int pull(const struct image_ref *ref, void (*progress)(void *ctx, const char *line), void *ctx, char *err, size_t errn);

// ------------------------------------------------------------------ store (images.c)
int image_find(const char *name, char id[65]);   // by tag, id or id prefix
struct json *image_config(const char *id);       // the image's config.json (caller frees)
void image_tag(const char *display, const char *id);
void image_list(const struct json *filters, struct buf *out);
void image_prune(int all, struct buf *out);
int image_remove(const char *name, struct buf *out, char *err, size_t errn);
void image_inspect(const char *id, struct buf *out);
int image_in_use(const char *id);
int image_users(const char *id);  // containers made from it

// ------------------------------------------------------------------ volumes.c
int volume_name_ok(const char *name);
void volume_path(const char *name, char *out, size_t n);  // its _data directory
int volume_exists(const char *name);
int volume_empty(const char *name);
int volume_anonymous(const char *name);
int volume_ensure(const char *name, const struct json *labels, const struct json *options, int anonymous);  // 1 created, 0 existed, -1
void volume_json(const char *name, int with_usage, struct buf *out);
void volume_list(const struct json *filters, struct buf *out);
void volume_usage(struct buf *out);
int volume_remove(const char *name, int force, char *err, size_t errn);
void volume_prune(const struct json *filters, struct buf *out);

// ------------------------------------------------------------------ network.c
struct container;
void networks_load(void);
int network_name(const char *key, char *out, size_t n);     // 0 if no such network
void network_allocate_ip(const char *netname, char out[16]);  // under big_lock
void network_list(const struct json *filters, struct buf *out);  // under big_lock
int network_inspect(const char *key, struct buf *out);          // under big_lock
int network_create(struct json *body, struct buf *out, char *err, size_t errn);
int network_remove(const char *key, char *err, size_t errn);    // under big_lock
void network_prune(const struct json *filters, struct buf *out);  // under big_lock
int network_connect(struct container *c, const char *key, const struct json *endpoint, char *err, size_t errn);
int network_disconnect(struct container *c, const char *key, char *err, size_t errn);
void network_endpoints_json(struct container *c, struct buf *out);
void hosts_refresh(void);  // under big_lock
int proxy_start(struct container *c, char *err, size_t errn);
void proxy_stop(struct container *c);
int free_port(void);

// ------------------------------------------------------------------ archive.c
int stream_command(int fd, const char *const argv[], const char *extra_headers);  // tar output as the response
void archive_head(struct container *c, const char *path, int fd, int head_only);
void archive_put(struct container *c, const char *path, const char *body, size_t len, int fd);
void container_export(struct container *c, int fd);
void container_changes(struct container *c, struct buf *out);
int container_commit(struct container *c, struct json *config, const char *repo, const char *tag, const char *comment,
                     const char *author, char **changes, int nchanges, struct buf *out, char *err, size_t errn);
int image_store(const char *rootfs_dir, struct json *config, char id_out[65]);  // rootfs moved into the store

// ------------------------------------------------------------------ saveload.c
void images_save(struct req *r, char names[][800], int n);
void images_load(struct req *r);
void image_import(struct req *r);

// ------------------------------------------------------------------ build.c
void build(struct req *r);
struct json *apply_changes(struct json *image_cfg, char **changes, int n, char *err, size_t errn);

// ------------------------------------------------------------------ stats.c
void container_top(struct container *c, struct buf *out);  // under big_lock
void container_stats(struct container *c, int fd, int stream, int one_shot);
int container_pause(struct container *c, int pause, char *err, size_t errn);  // under big_lock
int client_gone(int fd);

// ------------------------------------------------------------------ events.c
void event_emit(const char *type, const char *action, const char *id, const char *from, const char *attrs);
void event_container(struct container *c, const char *action, const char *extra);

// cgroup.c: the memory controller and the cgroup v2 files that show it.
void cgroup_start(void);
void cgroup_prepare(struct container *c);
void cgroup_stop(void);
void cgroup_dir(const struct container *c, char *out, size_t n);
long long container_memory_limit(const struct container *c);
void events_stream(int fd, const char *since, const char *until, const struct json *filters);

// ------------------------------------------------------------------ container.c
struct attach;

struct container {
    char id[65];
    char name[128];
    char image[700];     // as given
    char image_id[65];
    struct json *config;  // the create request (Config) merged with HostConfig, as stored
    char **argv;          // entrypoint + command
    char **env;
    char workdir[512];
    char user[128];
    char ports[512];      // LAMPARA_PORTS
    char ports_json[1024];  // for ps / inspect
    char *binds;          // LAMPARA_BINDS: "target=source;..." (never NULL)
    char *ro_paths;       // the mounts as LAMPARA_RO entries: "target=rw;target=ro;..." (never NULL)
    int read_only;        // --read-only (HostConfig.ReadonlyRootfs)
    char *mounts_json;    // Docker's "Mounts" array (never NULL)
    char *volumes;        // "\nname\n..." the volumes it uses (never NULL)
    char ip[16];          // its own loopback address (LAMPARA_IP); "" with --network host
    char hostname[128];
    char netmode[300];    // HostConfig.NetworkMode: bridge, host, none, container:x, a network
    char *nets;           // {"network":{"NetworkID":..,"Aliases":[..]}} (never NULL)
    void *proxies;        // published ports' listeners while running
    char *healthcheck;    // the Healthcheck config (request's, else image's) as JSON, or ""
    char health[16];      // "", starting, healthy, unhealthy
    int failing;
    char *health_log;     // the last checks, a JSON array
    int frozen;           // paused (SIGSTOP)
    char stopsignal[16];  // Config.StopSignal (the request's, else the image's)
    int tty, open_stdin, stdin_once, auto_remove;
    char restart[32];
    time_t created, started, finished;
    int running, paused, exit_code, exits, removing;
    pid_t pid;
    int in_fd, out_fd, err_fd;  // to the container's stdin (or pty), from its stdout/stderr
    struct attach *attachers;
    // The memory controller (cgroup.c): this run killed for its memory, kills in all, peak.
    int oom_killed, oom_killed_now, oom_kills;
    long long mem_peak;
    struct container *next;
};

extern pthread_mutex_t big_lock;
extern pthread_cond_t changed;  // a container started, exited or was removed

void containers_load(void);
void containers_shutdown(void);
struct container *container_find(const char *name);  // under big_lock
struct container *containers_head(void);  // under big_lock
int path_in_root(const char *root, const char *path, char *out, size_t n);  // following root's own symlinks
pid_t container_launch(struct container *c, char **argv, char **env, const char *workdir, const char *user, int tty,
                       int *in, int *out, int *errfd, char *err, size_t errn);
int container_host_path(struct container *c, const char *path, char *out, size_t n);  // under big_lock
void container_rootfs(struct container *c, char *out, size_t n);
void container_save(struct container *c);  // under big_lock
int container_create(const char *name, struct json *body, struct buf *out, char *err, size_t errn);
int container_start(struct container *c, char *err, size_t errn);
int container_stop(struct container *c, int timeout);
int container_kill(struct container *c, int sig);
int container_remove(struct container *c, int force, int volumes, char *err, size_t errn);
int volume_users(const char *name);  // containers using the volume
void container_list(int all, const struct json *filters, struct buf *out);
void container_prune(struct buf *out);
void container_inspect(struct container *c, struct buf *out);
void container_attach(struct container *c, int fd, int want_stdin, int want_stdout, int want_stderr, int logs, int stream);
void container_logs(struct container *c, int fd, int out, int err, int follow, int tail, int timestamps);
int container_wait(struct container *c, const char *condition);
void container_resize(struct container *c, int h, int w);
int sig_number(const char *name);  // "SIGTERM", "TERM", "15"; SIGKILL if empty
int container_rename(struct container *c, const char *name, char *err, size_t errn);  // under big_lock
int exec_create(struct container *c, struct json *body, struct buf *out, char *err, size_t errn);
void exec_start(const char *id, int fd, struct json *body);
void exec_inspect(const char *id, struct buf *out, int *found);
void exec_resize(const char *id, int h, int w);
int containers_count(int running_only);

// ------------------------------------------------------------------ api.c
void serve_connection(int fd);
