// Networks (ADR-0023): every container but `--network host` has its own loopback address
// 127.x.y.z (LAMPARA_IP: the runtime binds its "any" and loopback addresses there), so
// services in different containers may use the same port. A network is a set of containers
// that know each other's names: each container's /etc/hosts lists the containers on its
// networks with their aliases. Published TCP ports: a proxy in the engine from the system's
// port to the container's address (as docker-proxy), relaying with splice.
#define _GNU_SOURCE
#include "engine.h"

#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

#define NETS_FILE DATA "/networks.json"
#define MAX_NETS 256

struct network {
    char id[65], name[256], driver[32], created[64], subnet[32], gateway[32];
    char *labels, *options;  // JSON text
    int internal, attachable, builtin;
};

static struct network nets[MAX_NETS];
static int nnets;
static pthread_mutex_t net_lock = PTHREAD_MUTEX_INITIALIZER;
static void network_event(const char *name, const char *id, const char *action, struct container *c);

static void nets_save(void) {
    struct buf b = {0};
    buf_puts(&b, "[");
    int k = 0;
    for (int i = 0; i < nnets; i++) {
        struct network *n = &nets[i];
        if (n->builtin) continue;
        if (k++) buf_puts(&b, ",");
        buf_printf(&b, "{\"Id\":\"%s\",\"Name\":", n->id);
        json_quote(&b, n->name);
        buf_printf(&b, ",\"Driver\":\"%s\",\"Created\":\"%s\",\"Subnet\":\"%s\",\"Gateway\":\"%s\",\"Internal\":%d,\"Attachable\":%d,\"Labels\":%s,\"Options\":%s}",
                   n->driver, n->created, n->subnet, n->gateway, n->internal, n->attachable, n->labels, n->options);
    }
    buf_puts(&b, "]\n");
    mkdirs(DATA);
    write_all_file(NETS_FILE, b.p, b.len);
    buf_free(&b);
}

static char *json_text(const struct json *j, const char *dflt) {
    if (!j || j->type != J_OBJ) return strdup(dflt);
    struct buf b = {0};
    json_write(&b, j);
    return b.p;
}

static void add_builtin(const char *name, const char *driver, const char *subnet, const char *gateway) {
    struct network *n = &nets[nnets++];
    memset(n, 0, sizeof *n);
    // Stable ids: the name's hash, as the networks exist on every engine.
    sha256_text(name, strlen(name), n->id);
    snprintf(n->name, sizeof n->name, "%s", name);
    snprintf(n->driver, sizeof n->driver, "%s", driver);
    snprintf(n->subnet, sizeof n->subnet, "%s", subnet);
    snprintf(n->gateway, sizeof n->gateway, "%s", gateway);
    iso_time(time(NULL), n->created, sizeof n->created);
    n->labels = strdup("{}");
    n->options = strdup("{}");
    n->builtin = 1;
}

void networks_load(void) {
    pthread_mutex_lock(&net_lock);
    nnets = 0;
    add_builtin("bridge", "bridge", "127.17.0.0/16", "127.17.0.1");
    add_builtin("host", "host", "", "");
    add_builtin("none", "null", "", "");
    char *text = read_all(NETS_FILE, NULL);
    struct json *arr = json_parse(text);
    free(text);
    for (int i = 0; i < json_len(arr) && nnets < MAX_NETS; i++) {
        struct json *e = json_at(arr, i);
        if (!json_str(e, "Id") || !json_str(e, "Name")) continue;
        struct network *n = &nets[nnets++];
        memset(n, 0, sizeof *n);
        snprintf(n->id, sizeof n->id, "%s", json_str(e, "Id"));
        snprintf(n->name, sizeof n->name, "%s", json_str(e, "Name"));
        snprintf(n->driver, sizeof n->driver, "%s", json_str(e, "Driver") ? json_str(e, "Driver") : "bridge");
        snprintf(n->created, sizeof n->created, "%s", json_str(e, "Created") ? json_str(e, "Created") : "");
        snprintf(n->subnet, sizeof n->subnet, "%s", json_str(e, "Subnet") ? json_str(e, "Subnet") : "");
        snprintf(n->gateway, sizeof n->gateway, "%s", json_str(e, "Gateway") ? json_str(e, "Gateway") : "");
        n->internal = (int)json_num(e, "Internal", 0);
        n->attachable = (int)json_num(e, "Attachable", 0);
        n->labels = json_text(json_get(e, "Labels"), "{}");
        n->options = json_text(json_get(e, "Options"), "{}");
    }
    json_free(arr);
    pthread_mutex_unlock(&net_lock);
}

// Under net_lock.
static struct network *find_locked(const char *key) {
    for (int i = 0; i < nnets; i++)
        if (!strcmp(nets[i].name, key) || !strcmp(nets[i].id, key)) return &nets[i];
    size_t l = strlen(key);
    struct network *hit = NULL;
    int hits = 0;
    for (int i = 0; l >= 3 && i < nnets; i++) {
        if (!strncmp(nets[i].id, key, l)) {
            hit = &nets[i];
            hits++;
        }
    }
    return hits == 1 ? hit : NULL;
}

// The network's name for a name or id ("" if none).
int network_name(const char *key, char *out, size_t n) {
    pthread_mutex_lock(&net_lock);
    struct network *net = find_locked(key);
    snprintf(out, n, "%s", net ? net->name : "");
    pthread_mutex_unlock(&net_lock);
    return net != NULL;
}

static void network_id(const char *name, char out[65]) {
    pthread_mutex_lock(&net_lock);
    struct network *net = find_locked(name);
    snprintf(out, 65, "%s", net ? net->id : "");
    pthread_mutex_unlock(&net_lock);
}

// A free address in the network's subnet (127.A.B.C/16: from .0.2), unique among containers.
// Under big_lock.
void network_allocate_ip(const char *netname, char out[16]) {
    char subnet[32] = "127.17.0.0/16";
    pthread_mutex_lock(&net_lock);
    struct network *net = find_locked(netname);
    if (net && net->subnet[0]) snprintf(subnet, sizeof subnet, "%s", net->subnet);
    pthread_mutex_unlock(&net_lock);
    int a = 127, b = 17;
    sscanf(subnet, "%d.%d", &a, &b);
    for (int host = 2; host < 65534; host++) {
        char ip[16];
        snprintf(ip, sizeof ip, "127.%d.%d.%d", b, host >> 8, host & 255);
        if ((host & 255) == 0 || (host & 255) == 255) continue;
        int used = 0;
        for (struct container *c = containers_head(); c && !used; c = c->next) used = !c->removing && !strcmp(c->ip, ip);
        if (!used) {
            snprintf(out, 16, "%s", ip);
            return;
        }
    }
    out[0] = 0;
}

// The aliases a container has on network `name` (a JSON array or NULL); `nets` is its record.
static struct json *aliases_on(struct json *cnets, const char *name) {
    return json_get(json_get(cnets, name), "Aliases");
}

// Under big_lock: number of containers attached to the network.
static int network_users(const char *name) {
    int n = 0;
    for (struct container *c = containers_head(); c; c = c->next) {
        if (c->removing || !c->nets) continue;
        struct json *cn = json_parse(c->nets);
        n += json_get(cn, name) != NULL;
        json_free(cn);
    }
    return n;
}

static void network_json(struct network *n, int with_containers, struct buf *out) {
    buf_puts(out, "{\"Name\":");
    json_quote(out, n->name);
    buf_printf(out, ",\"Id\":\"%s\",\"Created\":\"%s\",\"Scope\":\"local\",\"Driver\":\"%s\",\"EnableIPv6\":false,\"IPAM\":{\"Driver\":\"default\",\"Options\":null,\"Config\":",
               n->id, n->created, n->driver);
    if (n->subnet[0]) buf_printf(out, "[{\"Subnet\":\"%s\",\"Gateway\":\"%s\"}]", n->subnet, n->gateway);
    else buf_puts(out, "[]");
    buf_printf(out, "},\"Internal\":%s,\"Attachable\":%s,\"Ingress\":false,\"ConfigFrom\":{\"Network\":\"\"},\"ConfigOnly\":false,\"Containers\":{",
               n->internal ? "true" : "false", n->attachable ? "true" : "false");
    if (with_containers) {
        int k = 0;
        for (struct container *c = containers_head(); c; c = c->next) {
            if (c->removing || !c->nets) continue;
            struct json *cn = json_parse(c->nets);
            if (json_get(cn, n->name)) {
                if (k++) buf_puts(out, ",");
                buf_printf(out, "\"%s\":{\"Name\":", c->id);
                json_quote(out, c->name);
                buf_printf(out, ",\"EndpointID\":\"%.64s\",\"MacAddress\":\"\",\"IPv4Address\":\"%s%s\",\"IPv6Address\":\"\"}", c->id, c->ip,
                           c->ip[0] ? "/16" : "");
            }
            json_free(cn);
        }
    }
    buf_printf(out, "},\"Options\":%s,\"Labels\":%s}", n->options, n->labels);
}

static int network_matches(struct network *n, const struct json *f) {
    if (!f) return 1;
    const char *v[32];
    if (!filter_regex(f, "name", n->name)) return 0;
    int k = filter_values(f, "id", v, 32), hit = !k;
    for (int i = 0; i < k; i++) hit |= !strncmp(n->id, v[i], strlen(v[i]));
    if (!hit) return 0;
    if (!filter_match(f, "driver", n->driver)) return 0;
    if (!filter_match(f, "type", n->builtin ? "builtin" : "custom")) return 0;
    k = filter_values(f, "dangling", v, 32);
    if (k) {
        int dangling = !n->builtin && !network_users(n->name), want = !strcmp(v[0], "true") || !strcmp(v[0], "1");
        if (dangling != want) return 0;
    }
    struct json *labels = json_parse(n->labels);
    int ok = labels_match(f, labels);
    json_free(labels);
    return ok;
}

// Under big_lock.
void network_list(const struct json *filters, struct buf *out) {
    pthread_mutex_lock(&net_lock);
    buf_puts(out, "[");
    int k = 0;
    for (int i = 0; i < nnets; i++) {
        if (!network_matches(&nets[i], filters)) continue;
        if (k++) buf_puts(out, ",");
        network_json(&nets[i], 0, out);
    }
    buf_puts(out, "]");
    pthread_mutex_unlock(&net_lock);
}

// Under big_lock. 0 if there is no such network.
int network_inspect(const char *key, struct buf *out) {
    pthread_mutex_lock(&net_lock);
    struct network *n = find_locked(key);
    if (n) network_json(n, 1, out);
    pthread_mutex_unlock(&net_lock);
    return n != NULL;
}

int network_create(struct json *body, struct buf *out, char *err, size_t errn) {
    const char *name = json_str(body, "Name"), *driver = json_str(body, "Driver");
    if (!name || !*name) {
        snprintf(err, errn, "network name must not be empty");
        return 400;
    }
    if (driver && *driver && strcmp(driver, "bridge")) {
        snprintf(err, errn, "network driver \"%s\" is not supported by Lampara's engine (only \"bridge\")", driver);
        return 400;
    }
    pthread_mutex_lock(&net_lock);
    if (find_locked(name) && !strcmp(find_locked(name)->name, name)) {
        pthread_mutex_unlock(&net_lock);
        snprintf(err, errn, "network with name %s already exists", name);
        return 409;
    }
    if (nnets == MAX_NETS) {
        pthread_mutex_unlock(&net_lock);
        snprintf(err, errn, "too many networks");
        return 500;
    }
    // A /16 of its own: 127.18.0.0 upward, the first not taken.
    int b = 18;
    for (;; b++) {
        char s[32];
        snprintf(s, sizeof s, "127.%d.0.0/16", b);
        int taken = 0;
        for (int i = 0; i < nnets; i++) taken |= !strcmp(nets[i].subnet, s);
        if (!taken || b == 254) break;
    }
    struct network *n = &nets[nnets++];
    memset(n, 0, sizeof *n);
    random_hex(n->id, 64);
    snprintf(n->name, sizeof n->name, "%s", name);
    snprintf(n->driver, sizeof n->driver, "bridge");
    iso_time(time(NULL), n->created, sizeof n->created);
    snprintf(n->subnet, sizeof n->subnet, "127.%d.0.0/16", b);
    snprintf(n->gateway, sizeof n->gateway, "127.%d.0.1", b);
    n->internal = json_bool(body, "Internal", 0);
    n->attachable = json_bool(body, "Attachable", 0);
    n->labels = json_text(json_get(body, "Labels"), "{}");
    n->options = json_text(json_get(body, "Options"), "{}");
    nets_save();
    buf_printf(out, "{\"Id\":\"%s\",\"Warning\":\"\"}", n->id);
    pthread_mutex_unlock(&net_lock);
    log_engine("network %s created", name);
    {
        char id[65];
        network_id(name, id);
        network_event(name, id, "create", NULL);
    }
    return 201;
}

// Under big_lock.
int network_remove(const char *key, char *err, size_t errn) {
    pthread_mutex_lock(&net_lock);
    struct network *n = find_locked(key);
    if (!n) {
        pthread_mutex_unlock(&net_lock);
        snprintf(err, errn, "network %s not found", key);
        return 404;
    }
    if (n->builtin) {
        pthread_mutex_unlock(&net_lock);
        snprintf(err, errn, "%s is a pre-defined network and cannot be removed", n->name);
        return 403;
    }
    if (network_users(n->name)) {
        snprintf(err, errn, "error while removing network: network %s id %s has active endpoints", n->name, n->id);
        pthread_mutex_unlock(&net_lock);
        return 403;
    }
    log_engine("network %s removed", n->name);
    network_event(n->name, n->id, "destroy", NULL);
    free(n->labels);
    free(n->options);
    int i = (int)(n - nets);
    memmove(&nets[i], &nets[i + 1], (size_t)(nnets - i - 1) * sizeof *n);
    nnets--;
    nets_save();
    pthread_mutex_unlock(&net_lock);
    return 204;
}

// Under big_lock.
void network_prune(const struct json *filters, struct buf *out) {
    buf_puts(out, "{\"NetworksDeleted\":[");
    int k = 0;
    for (int again = 1; again;) {
        again = 0;
        char name[256] = "";
        pthread_mutex_lock(&net_lock);
        for (int i = 0; i < nnets; i++) {
            struct json *labels = json_parse(nets[i].labels);
            int ok = !nets[i].builtin && !network_users(nets[i].name) && labels_match(filters, labels);
            json_free(labels);
            if (ok) {
                snprintf(name, sizeof name, "%s", nets[i].name);
                break;
            }
        }
        pthread_mutex_unlock(&net_lock);
        char err[512];
        if (name[0] && network_remove(name, err, sizeof err) == 204) {
            if (k++) buf_puts(out, ",");
            json_quote(out, name);
            again = 1;
        }
    }
    buf_puts(out, "]}");
}

static void network_event(const char *name, const char *id, const char *action, struct container *c) {
    struct buf a = {0};
    if (c) buf_printf(&a, "\"container\":\"%s\",", c->id);
    buf_puts(&a, "\"name\":");
    json_quote(&a, name);
    buf_puts(&a, ",\"type\":\"bridge\"");
    event_emit("network", action, id, NULL, a.p);
    buf_free(&a);
}

// Attaches a container (under big_lock): its record gains the network with its aliases.
int network_connect(struct container *c, const char *key, const struct json *endpoint, char *err, size_t errn) {
    char name[256], id[65];
    if (!network_name(key, name, sizeof name)) {
        snprintf(err, errn, "network %s not found", key);
        return 404;
    }
    if (!c->ip[0] || !strcmp(name, "host") || !strcmp(name, "none")) {
        snprintf(err, errn, "container sharing network namespace with another container or host cannot be connected to any other network");
        return 400;
    }
    network_id(name, id);
    struct json *cn = json_parse(c->nets && *c->nets ? c->nets : "{}");
    if (json_get(cn, name)) {
        json_free(cn);
        snprintf(err, errn, "endpoint with name %s already exists in network %s", c->name, name);
        return 403;
    }
    struct buf b = {0};
    buf_puts(&b, "{");
    int k = 0;
    for (struct json *e = cn ? cn->child : NULL; e; e = e->next) {
        if (k++) buf_puts(&b, ",");
        json_quote(&b, e->key);
        buf_puts(&b, ":");
        json_write(&b, e);
    }
    if (k) buf_puts(&b, ",");
    json_quote(&b, name);
    buf_printf(&b, ":{\"NetworkID\":\"%s\",\"Aliases\":", id);
    struct json *al = json_get(endpoint, "Aliases");
    if (al && al->type == J_ARR) json_write(&b, al);
    else buf_puts(&b, "[]");
    buf_puts(&b, "}}");
    json_free(cn);
    free(c->nets);
    c->nets = b.p;
    network_event(name, id, "connect", c);
    return 200;
}

int network_disconnect(struct container *c, const char *key, char *err, size_t errn) {
    char name[256];
    if (!network_name(key, name, sizeof name)) {
        snprintf(err, errn, "network %s not found", key);
        return 404;
    }
    struct json *cn = json_parse(c->nets && *c->nets ? c->nets : "{}");
    if (!json_get(cn, name)) {
        json_free(cn);
        snprintf(err, errn, "container %s is not connected to network %s", c->name, name);
        return 400;
    }
    struct buf b = {0};
    buf_puts(&b, "{");
    int k = 0;
    for (struct json *e = cn->child; e; e = e->next) {
        if (!strcmp(e->key, name)) continue;
        if (k++) buf_puts(&b, ",");
        json_quote(&b, e->key);
        buf_puts(&b, ":");
        json_write(&b, e);
    }
    buf_puts(&b, "}");
    json_free(cn);
    free(c->nets);
    c->nets = b.p;
    char id[65];
    network_id(name, id);
    network_event(name, id, "disconnect", c);
    return 200;
}

// NetworkSettings.Networks of a container.
void network_endpoints_json(struct container *c, struct buf *out) {
    struct json *cn = json_parse(c->nets && *c->nets ? c->nets : "{}");
    buf_puts(out, "{");
    int k = 0;
    for (struct json *e = cn ? cn->child : NULL; e; e = e->next) {
        char gw[32] = "", id[65];
        network_id(e->key, id);
        pthread_mutex_lock(&net_lock);
        struct network *n = find_locked(e->key);
        if (n) snprintf(gw, sizeof gw, "%s", n->gateway);
        pthread_mutex_unlock(&net_lock);
        if (k++) buf_puts(out, ",");
        json_quote(out, e->key);
        buf_puts(out, ":{\"IPAMConfig\":null,\"Links\":null,\"Aliases\":");
        struct json *al = json_get(e, "Aliases");
        if (al) json_write(out, al);
        else buf_puts(out, "null");
        buf_printf(out, ",\"MacAddress\":\"\",\"NetworkID\":\"%s\",\"EndpointID\":\"%.64s\",\"Gateway\":\"%s\",\"IPAddress\":\"%s\",\"IPPrefixLen\":%d,"
                        "\"IPv6Gateway\":\"\",\"GlobalIPv6Address\":\"\",\"GlobalIPv6PrefixLen\":0,\"DNSNames\":[",
                   id, c->id, c->ip[0] ? gw : "", c->ip, c->ip[0] ? 16 : 0);
        json_quote(out, c->name);
        for (int i = 0; i < json_len(al); i++) {
            if (json_at(al, i)->str) {
                buf_puts(out, ",");
                json_quote(out, json_at(al, i)->str);
            }
        }
        buf_printf(out, ",\"%.12s\"]}", c->id);
    }
    buf_puts(out, "}");
    json_free(cn);
}

// ------------------------------------------------------------------ /etc/hosts

static void hosts_line(struct buf *b, const char *ip, const char *first, struct json *aliases, const char *id, const char *more) {
    buf_printf(b, "%s\t%s", ip, first);
    for (int i = 0; i < json_len(aliases); i++) {
        const char *a = json_at(aliases, i)->str;
        if (a && strcmp(a, first)) buf_printf(b, " %s", a);
    }
    if (more && *more && strcmp(more, first)) buf_printf(b, " %s", more);
    if (id) buf_printf(b, " %.12s", id);
    buf_puts(b, "\n");
}

// Rewrites every container's /etc/hosts: itself, the system (host.docker.internal), its extra
// hosts and links, and every container sharing a user-made network with it. Under big_lock.
void hosts_refresh(void) {
    for (struct container *c = containers_head(); c; c = c->next) {
        if (c->removing) continue;
        struct buf b = {0};
        buf_puts(&b, "127.0.0.1\tlocalhost\n::1\tlocalhost ip6-localhost ip6-loopback\n");
        const char *hn = c->hostname[0] ? c->hostname : c->id;
        if (c->ip[0]) buf_printf(&b, "%s\t%.63s %s\n", c->ip, hn, c->name);
        else buf_printf(&b, "127.0.1.1\t%.63s %s\n", hn, c->name);
        buf_puts(&b, "127.255.255.254\thost.docker.internal host-gateway\n");
        struct json *hc = json_get(c->config, "HostConfig");
        struct json *extra = json_get(hc, "ExtraHosts");
        for (int i = 0; i < json_len(extra); i++) {
            const char *e = json_at(extra, i)->str;
            const char *colon = e ? strchr(e, ':') : NULL;
            if (!colon) continue;
            const char *ip = colon + 1;
            if (!strcmp(ip, "host-gateway")) ip = "127.255.255.254";
            buf_printf(&b, "%s\t%.*s\n", ip, (int)(colon - e), e);
        }
        struct json *mine = json_parse(c->nets && *c->nets ? c->nets : "{}");
        struct json *links = json_get(hc, "Links");
        for (struct container *o = containers_head(); o; o = o->next) {
            if (o == c || o->removing || !o->ip[0]) continue;
            // Legacy links: "name:alias" (or "/name:/me/alias").
            for (int i = 0; i < json_len(links); i++) {
                const char *l = json_at(links, i)->str;
                if (!l) continue;
                char nm[256], alias[256] = "";
                snprintf(nm, sizeof nm, "%s", l[0] == '/' ? l + 1 : l);
                char *colon = strchr(nm, ':');
                if (colon) {
                    *colon = 0;
                    const char *s = strrchr(colon + 1, '/');
                    snprintf(alias, sizeof alias, "%s", s ? s + 1 : colon + 1);
                }
                if (!strcmp(nm, o->name) || !strncmp(o->id, nm, strlen(nm))) hosts_line(&b, o->ip, o->name, NULL, o->id, alias);
            }
            struct json *theirs = json_parse(o->nets && *o->nets ? o->nets : "{}");
            for (struct json *e = mine ? mine->child : NULL; e; e = e->next) {
                if (!strcmp(e->key, "bridge") || !strcmp(e->key, "none") || !json_get(theirs, e->key)) continue;
                hosts_line(&b, o->ip, o->name, aliases_on(theirs, e->key), o->id, o->hostname);
            }
            json_free(theirs);
        }
        json_free(mine);
        char p[400];
        snprintf(p, sizeof p, DATA "/containers/%s/rootfs/etc/hosts", c->id);
        write_all_file(p, b.p, b.len);
        buf_free(&b);
    }
}

// ------------------------------------------------------------------ published ports

struct proxy {
    int lfd, port, outside; // listening; the container's port; the system's
    char ip[16];            // the container's address
    pthread_t thread;
    struct proxy *next;
};

struct relay {
    int a, b;
    int refs;
    pthread_mutex_t lock;
};

static void relay_drop(struct relay *r) {
    pthread_mutex_lock(&r->lock);
    int left = --r->refs;
    pthread_mutex_unlock(&r->lock);
    if (!left) {
        close(r->a);
        close(r->b);
        pthread_mutex_destroy(&r->lock);
        free(r);
    }
}

struct pump {
    struct relay *r;
    int from, to;
};

// One direction: splice through a pipe (no copy through the engine), read/write if refused.
static void *pump(void *arg) {
    struct pump *p = arg;
    int pp[2];
    int spliced = pipe2(pp, O_CLOEXEC) == 0;
    for (;;) {
        if (spliced) {
            ssize_t n = splice(p->from, NULL, pp[1], NULL, 1 << 16, SPLICE_F_MOVE | SPLICE_F_MORE);
            if (n < 0 && errno == EINTR) continue;
            if (n < 0 && (errno == EINVAL || errno == ENOSYS || errno == EPERM)) {
                close(pp[0]);
                close(pp[1]);
                spliced = 0;
                continue;
            }
            if (n < 0) log_engine("port relay: splice in: %s", strerror(errno));
            if (n <= 0) break;
            while (n > 0) {
                ssize_t w = splice(pp[0], NULL, p->to, NULL, (size_t)n, SPLICE_F_MOVE | SPLICE_F_MORE);
                if (w < 0 && errno == EINTR) continue;
                if (w <= 0) {
                    if (w < 0) log_engine("port relay: splice out: %s", strerror(errno));
                    goto done;
                }
                n -= w;
            }
        } else {
            char buf[1 << 15];
            ssize_t n = read(p->from, buf, sizeof buf);
            if (n < 0 && errno == EINTR) continue;
            if (n <= 0 || write_full(p->to, buf, (size_t)n) != 0) break;
        }
    }
done:
    if (spliced) {
        close(pp[0]);
        close(pp[1]);
    }
    shutdown(p->to, SHUT_WR);
    shutdown(p->from, SHUT_RD);
    relay_drop(p->r);
    free(p);
    return NULL;
}

static void start_thread(void *(*fn)(void *), void *arg) {
    pthread_attr_t at;
    pthread_attr_init(&at);
    pthread_attr_setdetachstate(&at, PTHREAD_CREATE_DETACHED);
    pthread_t t;
    // A small stack: a relay holds little. A C library whose smallest stack is larger refuses
    // it (glibc, with the minimum it derives from the signal stack size: "Invalid argument",
    // and every connection to a published port was reset): then the default size.
    int e = pthread_attr_setstacksize(&at, 128 * 1024) == 0 ? pthread_create(&t, &at, fn, arg) : EINVAL;
    if (e == EINVAL) {
        pthread_attr_destroy(&at);
        pthread_attr_init(&at);
        pthread_attr_setdetachstate(&at, PTHREAD_CREATE_DETACHED);
        e = pthread_create(&t, &at, fn, arg);
    }
    if (e != 0) {
        log_engine("port relay: cannot start a thread: %s", strerror(e));
        struct pump *p = arg;
        relay_drop(p->r);
        free(p);
    }
    pthread_attr_destroy(&at);
}

static void *accept_loop(void *arg) {
    struct proxy *px = arg;
    for (;;) {
        int cfd = accept4(px->lfd, NULL, NULL, SOCK_CLOEXEC);
        if (cfd < 0) {
            if (errno == EINTR || errno == ECONNABORTED) continue;
            break;  // closed: the container stopped
        }
        int one = 1;
        setsockopt(cfd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof one);
        int ufd = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
        struct sockaddr_in to = {.sin_family = AF_INET, .sin_port = htons((uint16_t)px->port)};
        inet_pton(AF_INET, px->ip, &to.sin_addr);
        // The runtime moves a refused port below 1024 to its +8000, where the container's
        // server went (Android reserves those ports).
        if (ufd < 0 || connect(ufd, (struct sockaddr *)&to, sizeof to) != 0) {
            // Said once in the engine's log: without it a published port only reset its
            // connections, and nothing told why.
            log_engine("port %d: cannot reach the container at %s:%d: %s", px->outside, px->ip, px->port, strerror(errno));
            if (ufd >= 0) close(ufd);
            close(cfd);
            continue;
        }
        setsockopt(ufd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof one);
        struct relay *r = calloc(1, sizeof *r);
        r->a = cfd;
        r->b = ufd;
        r->refs = 2;
        pthread_mutex_init(&r->lock, NULL);
        struct pump *p1 = malloc(sizeof *p1), *p2 = malloc(sizeof *p2);
        *p1 = (struct pump){r, cfd, ufd};
        *p2 = (struct pump){r, ufd, cfd};
        start_thread(pump, p1);
        start_thread(pump, p2);
    }
    return NULL;
}

static int listen_on(const char *host_ip, int port, char *err, size_t errn) {
    int fd;
    int one = 1;
    // Taken by another program? A probe without SO_REUSEPORT on loopback (or the given
    // address) meets any listener there or on every address, and none on a container's own
    // address. Without it, a system server that sets SO_REUSEPORT itself would share the
    // port with the proxy silently, each taking some of the connections.
    {
        int probe = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
        struct sockaddr_in pa = {.sin_family = AF_INET, .sin_port = htons((uint16_t)port)};
        const char *at = host_ip && *host_ip && strcmp(host_ip, "0.0.0.0") && strcmp(host_ip, "::") ? host_ip : "127.0.0.1";
        if (probe >= 0 && inet_pton(AF_INET, at, &pa.sin_addr) == 1 && bind(probe, (struct sockaddr *)&pa, sizeof pa) != 0 && errno == EADDRINUSE) {
            close(probe);
            errno = EADDRINUSE;
            snprintf(err, errn, "driver failed programming external connectivity on endpoint: Bind for %s:%d failed: port is already allocated. "
                                "Lampara: another program holds it. A server in your system on a port below 1024 moves to that port plus "
                                "8000 on Android (80 -> 8080): see `systemctl list-units --type=service` and `curl -sI http://127.0.0.1:%d`, "
                                "or publish on another port.", host_ip && *host_ip ? host_ip : "0.0.0.0", port, port);
            return -1;
        }
        if (probe >= 0) close(probe);
    }
    if (!host_ip || !*host_ip || !strcmp(host_ip, "0.0.0.0") || !strcmp(host_ip, "::")) {
        // Every address, IPv4 and IPv6.
        fd = socket(AF_INET6, SOCK_STREAM | SOCK_CLOEXEC, 0);
        if (fd >= 0) {
            int zero = 0;
            setsockopt(fd, IPPROTO_IPV6, IPV6_V6ONLY, &zero, sizeof zero);
            setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof one);
            // With the container's own socket at its address (the runtime sets it there too).
            setsockopt(fd, SOL_SOCKET, SO_REUSEPORT, &one, sizeof one);
            struct sockaddr_in6 a = {.sin6_family = AF_INET6, .sin6_port = htons((uint16_t)port), .sin6_addr = in6addr_any};
            if (bind(fd, (struct sockaddr *)&a, sizeof a) == 0 && listen(fd, 512) == 0) return fd;
            close(fd);
        }
        host_ip = "0.0.0.0";
    }
    fd = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) {
        snprintf(err, errn, "socket: %s", strerror(errno));
        return -1;
    }
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof one);
    setsockopt(fd, SOL_SOCKET, SO_REUSEPORT, &one, sizeof one);
    struct sockaddr_in a = {.sin_family = AF_INET, .sin_port = htons((uint16_t)port)};
    if (inet_pton(AF_INET, host_ip, &a.sin_addr) != 1 || bind(fd, (struct sockaddr *)&a, sizeof a) != 0 || listen(fd, 512) != 0) {
        int used = errno == EADDRINUSE;
        snprintf(err, errn, "driver failed programming external connectivity on endpoint: Bind for %s:%d failed: %s%s", host_ip, port,
                 used ? "port is already allocated" : strerror(errno),
                 used ? ". Lampara: another program holds it. A server in your system on a port below 1024 moves to that port plus 8000 "
                        "on Android (80 -> 8080): see `systemctl list-units --type=service` and `curl -sI http://127.0.0.1:PORT`, "
                        "or publish on another port." : "");
        close(fd);
        return -1;
    }
    return fd;
}

void proxy_stop(struct container *c) {
    struct proxy *px = c->proxies;
    c->proxies = NULL;
    while (px) {
        struct proxy *next = px->next;
        shutdown(px->lfd, SHUT_RDWR);  // wakes its accept
        pthread_join(px->thread, NULL);
        close(px->lfd);
        free(px);
        px = next;
    }
}

// Listens on the container's published TCP ports (from its PortsJSON). Under big_lock.
int proxy_start(struct container *c, char *err, size_t errn) {
    if (!c->ip[0]) return 0;
    struct json *ports = json_parse(c->ports_json);
    for (int i = 0; i < json_len(ports); i++) {
        struct json *p = json_at(ports, i);
        const char *type = json_str(p, "Type");
        if (type && strcmp(type, "tcp")) continue;
        int inside = (int)json_num(p, "PrivatePort", 0), outside = (int)json_num(p, "PublicPort", 0);
        if (inside <= 0 || outside <= 0) continue;
        // SO_REUSEPORT would let two of the engine's own listeners share a port: published
        // ports are checked against the other running containers first, as Docker's.
        for (struct container *o = containers_head(); o; o = o->next) {
            if (o == c || !o->running || o->removing || !o->proxies) continue;
            for (struct proxy *q = o->proxies; q; q = q->next) {
                if (q->outside == outside) {
                    snprintf(err, errn, "driver failed programming external connectivity on endpoint: Bind for %s:%d failed: port is already allocated",
                             json_str(p, "IP") ? json_str(p, "IP") : "0.0.0.0", outside);
                    json_free(ports);
                    proxy_stop(c);
                    return -1;
                }
            }
        }
        int lfd = listen_on(json_str(p, "IP"), outside, err, errn);
        if (lfd < 0) {
            json_free(ports);
            proxy_stop(c);
            return -1;
        }
        struct proxy *px = calloc(1, sizeof *px);
        px->lfd = lfd;
        px->port = inside;
        px->outside = outside;
        snprintf(px->ip, sizeof px->ip, "%s", c->ip);
        pthread_create(&px->thread, NULL, accept_loop, px);
        px->next = c->proxies;
        c->proxies = px;
    }
    json_free(ports);
    return 0;
}

// A free TCP port of the system (for -P).
int free_port(void) {
    int fd = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    struct sockaddr_in a = {.sin_family = AF_INET};
    socklen_t l = sizeof a;
    int port = 0;
    if (fd >= 0 && bind(fd, (struct sockaddr *)&a, sizeof a) == 0 && getsockname(fd, (struct sockaddr *)&a, &l) == 0) port = ntohs(a.sin_port);
    if (fd >= 0) close(fd);
    return port;
}
