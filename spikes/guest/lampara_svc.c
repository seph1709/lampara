// lampara-svc: systemctl, journalctl and service for systems without a running systemd.
//
// No systemd runs under Lampara: the phone is booted by Android, whose init is process 1, and
// systemd needs to be process 1 with kernel powers an app never has. Guides and packages still
// say `systemctl start nginx`. This program reads the same unit files systemd would (the ones
// packages install), starts what they name, supervises it (Restart=), logs it, and stops it as
// systemd would (ExecStop, SIGTERM, SIGKILL after a timeout). `enable` means "start when the
// system opens" (the app runs `systemctl --lampara-boot`).
//
// Systems without unit files fall back to /etc/init.d/<name> (sysvinit, OpenRC) or runit's
// /etc/sv/<name>/run.
//
// One static binary, called by its name: systemctl, journalctl, service (links in
// /.lampara/override, first in PATH). State lives in /run/lampara-units, logs in
// /var/log/lampara, the enabled list in /etc/lampara/enabled.
#define _GNU_SOURCE
#include <ctype.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <grp.h>
#include <signal.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#define STATE "/run/lampara-units"
#define LOGS "/var/log/lampara"
#define ENABLED "/etc/lampara/enabled"
#define MAXV 32

static const char *UNIT_DIRS[] = {"/etc/systemd/system", "/run/systemd/system", "/usr/local/lib/systemd/system",
                                  "/usr/lib/systemd/system", "/lib/systemd/system", NULL};

// UTC calendar fields of `t`, computed here (H. Hinnant's civil_from_days): Android's C library
// loads time zone data even for gmtime_r, and a distribution has none to give it.
static void utc_fields(time_t t, struct tm *tm) {
    long long s = (long long)t, days = s >= 0 ? s / 86400 : -((-s + 86399) / 86400);
    long long rem = s - days * 86400;
    tm->tm_hour = (int)(rem / 3600);
    tm->tm_min = (int)(rem % 3600 / 60);
    tm->tm_sec = (int)(rem % 60);
    tm->tm_wday = (int)((days % 7 + 11) % 7); // 1970-01-01 was a Thursday
    long long z = days + 719468, era = (z >= 0 ? z : z - 146096) / 146097;
    long long doe = z - era * 146097, yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
    long long doy = doe - (365 * yoe + yoe / 4 - yoe / 100), mp = (5 * doy + 2) / 153;
    tm->tm_mday = (int)(doy - (153 * mp + 2) / 5 + 1);
    tm->tm_mon = (int)(mp < 10 ? mp + 2 : mp - 10);
    tm->tm_year = (int)(yoe + era * 400 + (tm->tm_mon <= 1)) - 1900;
}

// ------------------------------------------------------------------ small helpers

static char *xstrdup(const char *s) {
    char *p = strdup(s ? s : "");
    if (!p) exit(70);
    return p;
}

static char *trim(char *s) {
    while (isspace((unsigned char)*s)) s++;
    char *e = s + strlen(s);
    while (e > s && isspace((unsigned char)e[-1])) *--e = 0;
    return s;
}

static int exists(const char *p) {
    struct stat st;
    return stat(p, &st) == 0;
}

static void mkdirs(const char *path, mode_t mode) {
    char buf[1024];
    snprintf(buf, sizeof buf, "%s", path);
    for (char *p = buf + 1; *p; p++) {
        if (*p == '/') {
            *p = 0;
            mkdir(buf, mode);
            *p = '/';
        }
    }
    mkdir(buf, mode);
}

static int read_file(const char *path, char *buf, size_t n) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    ssize_t r = read(fd, buf, n - 1);
    close(fd);
    if (r < 0) return -1;
    buf[r] = 0;
    return (int)r;
}

static void write_file(const char *path, const char *fmt, ...) {
    char tmp[1100], data[2048];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(data, sizeof data, fmt, ap);
    va_end(ap);
    snprintf(tmp, sizeof tmp, "%s.new", path);
    int fd = open(tmp, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (fd < 0) return;
    if (write(fd, data, strlen(data)) < 0) { /* nothing more to do */ }
    close(fd);
    rename(tmp, path);
}

static long read_long(const char *path) {
    char b[64];
    if (read_file(path, b, sizeof b) <= 0) return 0;
    return strtol(b, NULL, 10);
}

static int alive(pid_t pid) {
    return pid > 0 && (kill(pid, 0) == 0 || errno == EPERM);
}

static void stamp(char *out, size_t n, time_t t) {
    struct tm tm;
    utc_fields(t, &tm);
    // Formatted here: Android's strftime looks for time zone data, which a distribution lacks.
    static const char *days[] = {"Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"};
    snprintf(out, n, "%s %04d-%02d-%02d %02d:%02d:%02d UTC", days[tm.tm_wday % 7], tm.tm_year + 1900, tm.tm_mon + 1, tm.tm_mday,
             tm.tm_hour, tm.tm_min, tm.tm_sec);
}


// ------------------------------------------------------------------ units

struct unit {
    char name[256];      // nginx.service, getty@tty1.service
    char path[512];      // the unit file, or the init script
    char kind;           // 'u' unit file, 'i' init.d script, 'r' runit service
    char description[256];
    char type[16];
    char *start[MAXV], *pre[MAXV], *post[MAXV], *stop[MAXV], *reload[MAXV];
    int nstart, npre, npost, nstop, nreload;
    char *env[64];
    int nenv;
    char *envfiles[8];
    int nenvfiles;
    char workdir[512], user[64], group[64], pidfile[512], restart[24];
    double restart_sec, stop_timeout;
    int remain;          // RemainAfterExit
    mode_t umask_v;
    int has_umask;
    char *dirs[4][8];    // Runtime, State, Cache, Logs directories
    int ndirs[4];
    char *deps[MAXV];    // Requires= and Wants= services
    int ndeps;
};

static void unit_name(const char *arg, char *out, size_t n) {
    const char *slash = strrchr(arg, '/');
    if (slash) arg = slash + 1;
    if (strchr(arg, '.')) snprintf(out, n, "%s", arg);
    else snprintf(out, n, "%s.service", arg);
}

// The instance of a template unit: getty@tty1.service -> "tty1"; "" otherwise.
static void instance_of(const char *name, char *out, size_t n) {
    const char *at = strchr(name, '@'), *dot = strrchr(name, '.');
    if (!at || !dot || dot < at) {
        out[0] = 0;
        return;
    }
    snprintf(out, n, "%.*s", (int)(dot - at - 1), at + 1);
}

static int find_unit_file(const char *name, char *out, size_t n) {
    char tmpl[256] = "";
    const char *at = strchr(name, '@'), *dot = strrchr(name, '.');
    if (at && dot && dot > at) snprintf(tmpl, sizeof tmpl, "%.*s%s", (int)(at - name + 1), name, dot);
    for (int i = 0; UNIT_DIRS[i]; i++) {
        snprintf(out, n, "%s/%s", UNIT_DIRS[i], name);
        if (exists(out)) return 1;
        if (tmpl[0]) {
            snprintf(out, n, "%s/%s", UNIT_DIRS[i], tmpl);
            if (exists(out)) return 1;
        }
    }
    return 0;
}

// systemd specifiers in a value: %n %N %p %i %I %t %S %C %L %h %u %%.
static void specifiers(const struct unit *u, const char *in, char *out, size_t n) {
    char inst[128], prefix[256], base[256];
    instance_of(u->name, inst, sizeof inst);
    snprintf(base, sizeof base, "%s", u->name);
    char *dot = strrchr(base, '.');
    if (dot) *dot = 0;
    snprintf(prefix, sizeof prefix, "%s", base);
    char *at = strchr(prefix, '@');
    if (at) *at = 0;
    size_t o = 0;
    for (const char *p = in; *p && o + 1 < n; p++) {
        if (*p != '%' || !p[1]) {
            out[o++] = *p;
            continue;
        }
        const char *rep = NULL;
        char one[2] = {0, 0};
        switch (*++p) {
        case 'n': rep = u->name; break;
        case 'N': rep = base; break;
        case 'p': rep = prefix; break;
        case 'i': case 'I': rep = inst; break;
        case 't': rep = "/run"; break;
        case 'S': rep = "/var/lib"; break;
        case 'C': rep = "/var/cache"; break;
        case 'L': rep = "/var/log"; break;
        case 'h': rep = "/root"; break;
        case 'u': rep = u->user[0] ? u->user : "root"; break;
        case '%': one[0] = '%'; rep = one; break;
        default: one[0] = *p; rep = one; break;
        }
        for (const char *r = rep; *r && o + 1 < n; r++) out[o++] = *r;
    }
    out[o] = 0;
}

static void add(char **list, int *n, int max, const char *v) {
    if (*n < max) list[(*n)++] = xstrdup(v);
}

static void clear(char **list, int *n) {
    for (int i = 0; i < *n; i++) free(list[i]);
    *n = 0;
}

// Environment="A=1" "B=two words" C=3
static void add_env(struct unit *u, const char *v) {
    const char *p = v;
    while (*p) {
        while (isspace((unsigned char)*p)) p++;
        if (!*p) break;
        char item[1024];
        size_t o = 0;
        if (*p == '"') {
            p++;
            while (*p && *p != '"' && o + 1 < sizeof item) item[o++] = *p++;
            if (*p == '"') p++;
        } else {
            while (*p && !isspace((unsigned char)*p) && o + 1 < sizeof item) item[o++] = *p++;
        }
        item[o] = 0;
        if (strchr(item, '=')) add(u->env, &u->nenv, 64, item);
    }
}

static void parse_file(struct unit *u, const char *path) {
    FILE *f = fopen(path, "re");
    if (!f) return;
    char line[4096], section[64] = "";
    while (fgets(line, sizeof line, f)) {
        // Continuation lines end with a backslash.
        size_t len = strlen(line);
        while (len >= 2 && line[len - 2] == '\\' && len + 1 < sizeof line) {
            line[len - 2] = ' ';
            line[len - 1] = 0;
            if (!fgets(line + len - 1, (int)(sizeof line - len + 1), f)) break;
            len = strlen(line);
        }
        char *s = trim(line);
        if (!*s || *s == '#' || *s == ';') continue;
        if (*s == '[') {
            snprintf(section, sizeof section, "%s", s);
            continue;
        }
        char *eq = strchr(s, '=');
        if (!eq) continue;
        *eq = 0;
        char *key = trim(s), raw[4096];
        specifiers(u, trim(eq + 1), raw, sizeof raw);
        char *val = raw;
        if (!strcmp(section, "[Unit]")) {
            if (!strcmp(key, "Description")) snprintf(u->description, sizeof u->description, "%s", val);
            else if (!strcmp(key, "Requires") || !strcmp(key, "Wants") || !strcmp(key, "BindsTo")) {
                char *save, *w = strtok_r(val, " \t", &save);
                for (; w; w = strtok_r(NULL, " \t", &save)) {
                    size_t wl = strlen(w);
                    if (wl > 8 && !strcmp(w + wl - 8, ".service")) add(u->deps, &u->ndeps, MAXV, w);
                }
            }
        } else if (!strcmp(section, "[Service]")) {
            struct { const char *k; char **list; int *n; } execs[] = {
                {"ExecStart", u->start, &u->nstart}, {"ExecStartPre", u->pre, &u->npre},
                {"ExecStartPost", u->post, &u->npost}, {"ExecStop", u->stop, &u->nstop},
                {"ExecReload", u->reload, &u->nreload},
            };
            int done = 0;
            for (size_t i = 0; i < sizeof execs / sizeof execs[0]; i++) {
                if (!strcmp(key, execs[i].k)) {
                    if (!*val) clear(execs[i].list, execs[i].n); // an empty value resets the list
                    else add(execs[i].list, execs[i].n, MAXV, val);
                    done = 1;
                }
            }
            if (done) continue;
            if (!strcmp(key, "Type")) snprintf(u->type, sizeof u->type, "%s", val);
            else if (!strcmp(key, "Environment")) add_env(u, val);
            else if (!strcmp(key, "EnvironmentFile")) add(u->envfiles, &u->nenvfiles, 8, val);
            else if (!strcmp(key, "WorkingDirectory")) snprintf(u->workdir, sizeof u->workdir, "%s", val);
            else if (!strcmp(key, "User")) snprintf(u->user, sizeof u->user, "%s", val);
            else if (!strcmp(key, "Group")) snprintf(u->group, sizeof u->group, "%s", val);
            else if (!strcmp(key, "PIDFile")) snprintf(u->pidfile, sizeof u->pidfile, "%s", val);
            else if (!strcmp(key, "Restart")) snprintf(u->restart, sizeof u->restart, "%s", val);
            else if (!strcmp(key, "RestartSec") || !strcmp(key, "RestartUSec")) u->restart_sec = atof(val);
            else if (!strcmp(key, "TimeoutStopSec") || !strcmp(key, "TimeoutSec")) u->stop_timeout = atof(val);
            else if (!strcmp(key, "RemainAfterExit")) u->remain = !strcmp(val, "yes") || !strcmp(val, "true") || !strcmp(val, "1");
            else if (!strcmp(key, "UMask")) {
                u->umask_v = (mode_t)strtol(val, NULL, 8);
                u->has_umask = 1;
            } else {
                const char *names[4] = {"RuntimeDirectory", "StateDirectory", "CacheDirectory", "LogsDirectory"};
                for (int k = 0; k < 4; k++) {
                    if (!strcmp(key, names[k])) {
                        char *save, *w = strtok_r(val, " \t", &save);
                        for (; w; w = strtok_r(NULL, " \t", &save)) add(u->dirs[k], &u->ndirs[k], 8, w);
                    }
                }
            }
        }
    }
    fclose(f);
}

// Docker's engine is Lampara's (ADR-0023): docker.service and docker.socket run it, whatever
// unit the docker package installed; containerd has nothing to do.
static int lampara_unit(struct unit *u) {
    if (!strcmp(u->name, "docker.service") || !strcmp(u->name, "docker.socket")) {
        snprintf(u->name, sizeof u->name, "docker.service");
        snprintf(u->path, sizeof u->path, "/.lampara/lampara-docker");
        snprintf(u->description, sizeof u->description, "Docker Application Container Engine (Lampara)");
        add(u->start, &u->nstart, MAXV, "/.lampara/lampara-docker");
        snprintf(u->restart, sizeof u->restart, "on-failure");
        u->restart_sec = 2;
        u->kind = 'u';
        return 1;
    }
    if (!strcmp(u->name, "containerd.service")) {
        snprintf(u->path, sizeof u->path, "/.lampara/lampara-docker");
        snprintf(u->description, sizeof u->description, "containerd (not needed under Lampara)");
        snprintf(u->type, sizeof u->type, "oneshot");
        u->remain = 1;
        u->kind = 'u';
        return 1;
    }
    return 0;
}

// Loads a unit (file and drop-ins), or an init.d / runit fallback. 0 if none exists.
static int load(const char *arg, struct unit *u) {
    memset(u, 0, sizeof *u);
    unit_name(arg, u->name, sizeof u->name);
    snprintf(u->type, sizeof u->type, "simple");
    snprintf(u->restart, sizeof u->restart, "no");
    u->restart_sec = 0.1;
    u->stop_timeout = 10;
    if (lampara_unit(u)) return 1;
    if (find_unit_file(u->name, u->path, sizeof u->path)) {
        u->kind = 'u';
        parse_file(u, u->path);
        // Drop-ins: <dir>/<name>.d/*.conf in every unit directory, in name order.
        for (int i = 0; UNIT_DIRS[i]; i++) {
            char d[600];
            snprintf(d, sizeof d, "%s/%s.d", UNIT_DIRS[i], u->name);
            struct dirent **list;
            int n = scandir(d, &list, NULL, alphasort);
            for (int k = 0; k < n; k++) {
                size_t l = strlen(list[k]->d_name);
                if (l > 5 && !strcmp(list[k]->d_name + l - 5, ".conf")) {
                    char p[1200];
                    snprintf(p, sizeof p, "%s/%s", d, list[k]->d_name);
                    parse_file(u, p);
                }
                free(list[k]);
            }
            if (n >= 0) free(list);
        }
        if (!u->nstart && !strcmp(u->type, "simple")) snprintf(u->type, sizeof u->type, "oneshot");
        return 1;
    }
    char base[256];
    snprintf(base, sizeof base, "%s", u->name);
    char *dot = strrchr(base, '.');
    if (dot) *dot = 0;
    snprintf(u->path, sizeof u->path, "/etc/init.d/%s", base);
    if (access(u->path, X_OK) == 0) {
        u->kind = 'i';
        snprintf(u->description, sizeof u->description, "%s (init script)", base);
        return 1;
    }
    snprintf(u->path, sizeof u->path, "/etc/sv/%s/run", base);
    if (access(u->path, X_OK) == 0) {
        u->kind = 'r';
        snprintf(u->description, sizeof u->description, "%s (runit service)", base);
        add(u->start, &u->nstart, MAXV, u->path);
        snprintf(u->restart, sizeof u->restart, "always");
        u->restart_sec = 1;
        return 1;
    }
    return 0;
}

// ------------------------------------------------------------------ state

static void state_path(const struct unit *u, const char *what, char *out, size_t n) {
    snprintf(out, n, STATE "/%s.%s", u->name, what);
}

// A process's start time (field 22 of /proc/PID/stat): with the pid, it names one process,
// not a later one that reused the pid (after the app was closed and opened again).
static unsigned long long start_time(pid_t pid) {
    char path[64], buf[1024];
    snprintf(path, sizeof path, "/proc/%d/stat", pid);
    if (read_file(path, buf, sizeof buf) <= 0) return 0;
    char *p = strrchr(buf, ')'); // the name may hold spaces; the fields follow its ')'
    if (!p) return 0;
    for (int field = 2; field < 22 && *p; p++) {
        if (*p == ' ') field++;
    }
    return strtoull(p, NULL, 10);
}

static pid_t monitor_pid(const struct unit *u) {
    char p[600], b[128];
    state_path(u, "monitor", p, sizeof p);
    if (read_file(p, b, sizeof b) <= 0) return 0;
    pid_t pid = 0;
    unsigned long long since = 0;
    sscanf(b, "%d %llu", &pid, &since);
    if (!alive(pid) || start_time(pid) != since) return 0;
    return pid;
}

// "active", "activating", "deactivating", "failed", "inactive"
static void state_of(const struct unit *u, char *out, size_t n) {
    char p[600], s[64] = "";
    state_path(u, "state", p, sizeof p);
    read_file(p, s, sizeof s);
    char *t = trim(s);
    if (monitor_pid(u)) {
        snprintf(out, n, "%s", *t ? t : "active");
        return;
    }
    if (!strcmp(t, "exited") || !strcmp(t, "failed")) snprintf(out, n, "%s", t);
    else snprintf(out, n, "inactive");
}

static int is_active(const struct unit *u) {
    char s[64];
    state_of(u, s, sizeof s);
    return !strcmp(s, "active") || !strcmp(s, "activating") || !strcmp(s, "exited") || !strcmp(s, "reloading");
}

static void logline(const struct unit *u, const char *fmt, ...) {
    char path[600], msg[1024], when[64];
    snprintf(path, sizeof path, LOGS "/%s.log", u->name);
    int fd = open(path, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0644);
    if (fd < 0) return;
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(msg, sizeof msg, fmt, ap);
    va_end(ap);
    time_t t = time(NULL);
    struct tm tm;
    utc_fields(t, &tm);
    static const char *months[] = {"Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"};
    snprintf(when, sizeof when, "%s %02d %02d:%02d:%02d", months[tm.tm_mon % 12], tm.tm_mday, tm.tm_hour, tm.tm_min, tm.tm_sec);
    dprintf(fd, "%s lampara-svc[%d]: %s\n", when, getpid(), msg);
    close(fd);
}

// ------------------------------------------------------------------ running commands

// /etc/passwd and /etc/group of this system (Android's C library has its own databases).
static int lookup_user(const char *name, uid_t *uid, gid_t *gid, char *home, size_t hn) {
    FILE *f = fopen("/etc/passwd", "re");
    if (!f) return 0;
    char line[1024];
    int found = 0;
    while (fgets(line, sizeof line, f)) {
        char *fields[7] = {0};
        int k = 0;
        for (char *p = line, *s; k < 7 && (s = strsep(&p, ":")); ) fields[k++] = s;
        if (k >= 6 && !strcmp(fields[0], name)) {
            *uid = (uid_t)atol(fields[2]);
            *gid = (gid_t)atol(fields[3]);
            snprintf(home, hn, "%s", fields[5]);
            found = 1;
            break;
        }
    }
    fclose(f);
    if (!found && isdigit((unsigned char)name[0])) {
        *uid = (uid_t)atol(name);
        *gid = (gid_t)atol(name);
        snprintf(home, hn, "/");
        found = 1;
    }
    return found;
}

static int lookup_group(const char *name, gid_t *gid) {
    FILE *f = fopen("/etc/group", "re");
    if (!f) return 0;
    char line[4096];
    int found = 0;
    while (fgets(line, sizeof line, f)) {
        char *n = strtok(line, ":");
        strtok(NULL, ":");
        char *g = strtok(NULL, ":");
        if (n && g && !strcmp(n, name)) {
            *gid = (gid_t)atol(g);
            found = 1;
            break;
        }
    }
    fclose(f);
    return found;
}

// Splits an Exec line into argv, as systemd does: quotes, backslash escapes, ${VAR} inside a
// word, $VAR alone split into words. Prefixes (- @ + ! :) are returned in *flags.
static int split_exec(const char *line, char **argv, int max, char *flags, size_t fn) {
    const char *p = line;
    size_t f = 0;
    while (*p && strchr("-@+!:", *p)) {
        if (f + 1 < fn) flags[f++] = *p;
        p++;
    }
    flags[f] = 0;
    int argc = 0;
    while (*p && argc < max - 1) {
        while (isspace((unsigned char)*p)) p++;
        if (!*p) break;
        char word[4096];
        size_t o = 0;
        int whole_var = p[0] == '$' && p[1] != '{';
        while (*p && !isspace((unsigned char)*p) && o + 1 < sizeof word) {
            if (*p == '"' || *p == '\'') {
                char q = *p++;
                while (*p && *p != q && o + 1 < sizeof word) {
                    if (*p == '\\' && p[1] && q == '"') p++;
                    word[o++] = *p++;
                }
                if (*p == q) p++;
            } else if (*p == '\\' && p[1]) {
                p++;
                word[o++] = *p++;
            } else if (*p == '$' && p[1] == '{') {
                const char *end = strchr(p, '}');
                if (!end) {
                    word[o++] = *p++;
                    continue;
                }
                char var[256];
                snprintf(var, sizeof var, "%.*s", (int)(end - p - 2), p + 2);
                const char *v = getenv(var);
                for (; v && *v && o + 1 < sizeof word; v++) word[o++] = *v;
                p = end + 1;
            } else if (*p == '$' && (isalpha((unsigned char)p[1]) || p[1] == '_')) {
                const char *s = ++p;
                while (isalnum((unsigned char)*p) || *p == '_') p++;
                char var[256];
                snprintf(var, sizeof var, "%.*s", (int)(p - s), s);
                const char *v = getenv(var);
                for (; v && *v && o + 1 < sizeof word; v++) word[o++] = *v;
            } else {
                word[o++] = *p++;
            }
        }
        word[o] = 0;
        if (whole_var) {
            // $VAR alone: one argument per word of its value (none if empty).
            char *save, *w = strtok_r(word, " \t", &save);
            for (; w && argc < max - 1; w = strtok_r(NULL, " \t", &save)) argv[argc++] = xstrdup(w);
        } else {
            argv[argc++] = xstrdup(word);
        }
    }
    argv[argc] = NULL;
    return argc;
}

// Applies the unit's environment, directory, umask and user to this (child) process.
static void child_setup(const struct unit *u, int logfd) {
    setsid();
    if (logfd >= 0) {
        dup2(logfd, 1);
        dup2(logfd, 2);
    }
    int null = open("/dev/null", O_RDONLY);
    if (null >= 0) {
        dup2(null, 0);
        if (null > 2) close(null);
    }
    for (int i = 0; i < u->nenvfiles; i++) {
        const char *path = u->envfiles[i];
        if (*path == '-') path++;
        FILE *f = fopen(path, "re");
        if (!f) continue;
        char line[2048];
        while (fgets(line, sizeof line, f)) {
            char *s = trim(line);
            if (!*s || *s == '#' || *s == ';') continue;
            if (!strncmp(s, "export ", 7)) s = trim(s + 7);
            char *eq = strchr(s, '=');
            if (!eq) continue;
            *eq = 0;
            char *v = trim(eq + 1);
            size_t vl = strlen(v);
            if (vl >= 2 && (v[0] == '"' || v[0] == '\'') && v[vl - 1] == v[0]) {
                v[vl - 1] = 0;
                v++;
            }
            setenv(trim(s), v, 1);
        }
        fclose(f);
    }
    for (int i = 0; i < u->nenv; i++) putenv(xstrdup(u->env[i]));
    if (u->has_umask) umask(u->umask_v);
    uid_t uid = 0;
    gid_t gid = 0;
    char home[512] = "/root";
    if (u->user[0] && strcmp(u->user, "root") && lookup_user(u->user, &uid, &gid, home, sizeof home)) {
        if (u->group[0]) lookup_group(u->group, &gid);
        setenv("USER", u->user, 1);
        setenv("LOGNAME", u->user, 1);
        setenv("HOME", home, 1);
        setgroups(1, &gid);
        if (setgid(gid) != 0 || setuid(uid) != 0) {
            dprintf(2, "lampara-svc: cannot switch to user %s\n", u->user);
            _exit(217);
        }
    } else if (u->group[0]) {
        if (lookup_group(u->group, &gid) && setgid(gid) != 0) dprintf(2, "lampara-svc: cannot switch to group %s\n", u->group);
    }
    const char *wd = u->workdir[0] ? u->workdir : (u->user[0] ? home : "/");
    if (*wd == '-') wd++;
    if (!strcmp(wd, "~")) wd = home;
    if (chdir(wd) != 0) {
        if (chdir("/") != 0) { /* stays where it is */ }
    }
}

// Runs one Exec line to completion. Returns its exit status (0 on success).
static int run_wait(const struct unit *u, const char *line, int logfd) {
    char *argv[128], flags[8];
    if (split_exec(line, argv, 128, flags, sizeof flags) == 0) return 0;
    pid_t pid = fork();
    if (pid == 0) {
        child_setup(u, logfd);
        execvp(argv[0], argv);
        dprintf(2, "lampara-svc: cannot run %s: %s\n", argv[0], strerror(errno));
        _exit(203);
    }
    int st = 0;
    while (pid > 0 && waitpid(pid, &st, 0) < 0 && errno == EINTR) {}
    int code = pid < 0 ? 1 : WIFEXITED(st) ? WEXITSTATUS(st) : 128 + WTERMSIG(st);
    for (int i = 0; argv[i]; i++) free(argv[i]);
    return strchr(flags, '-') ? 0 : code;
}

static pid_t spawn(const struct unit *u, const char *line, int logfd) {
    char *argv[128], flags[8];
    if (split_exec(line, argv, 128, flags, sizeof flags) == 0) return -1;
    pid_t pid = fork();
    if (pid == 0) {
        child_setup(u, logfd);
        execvp(argv[0], argv);
        dprintf(2, "lampara-svc: cannot run %s: %s\n", argv[0], strerror(errno));
        _exit(203);
    }
    for (int i = 0; argv[i]; i++) free(argv[i]);
    return pid;
}

static void make_dirs(const struct unit *u) {
    const char *bases[4] = {"/run", "/var/lib", "/var/cache", "/var/log"};
    uid_t uid = 0;
    gid_t gid = 0;
    char home[512];
    int other = u->user[0] && strcmp(u->user, "root") && lookup_user(u->user, &uid, &gid, home, sizeof home);
    for (int k = 0; k < 4; k++) {
        for (int i = 0; i < u->ndirs[k]; i++) {
            char p[1024];
            snprintf(p, sizeof p, "%s/%s", bases[k], u->dirs[k][i]);
            mkdirs(p, 0755);
            if (other && chown(p, uid, gid) != 0) { /* ownership is shown, not enforced */ }
        }
    }
}

// ------------------------------------------------------------------ the supervisor

static volatile sig_atomic_t stopping, reloading;
static void on_term(int s) { (void)s; stopping = 1; }
static void on_hup(int s) { (void)s; reloading = 1; }

static void set_state(const struct unit *u, const char *s) {
    char p[600];
    state_path(u, "state", p, sizeof p);
    write_file(p, "%s\n", s);
}

static void set_main(const struct unit *u, pid_t pid) {
    char p[600];
    state_path(u, "main", p, sizeof p);
    write_file(p, "%d\n", pid);
    char m[32];
    snprintf(m, sizeof m, "%d", pid);
    setenv("MAINPID", m, 1);
}

static void stop_main(const struct unit *u, pid_t main, int logfd) {
    for (int i = 0; i < u->nstop; i++) run_wait(u, u->stop[i], logfd);
    if (alive(main)) {
        kill(-main, SIGTERM);
        kill(main, SIGTERM);
        for (int t = 0; t < (int)(u->stop_timeout * 10) && alive(main); t++) {
            waitpid(main, NULL, WNOHANG);
            usleep(100000);
        }
        if (alive(main)) {
            kill(-main, SIGKILL);
            kill(main, SIGKILL);
            logline(u, "%s: killed after %.0f s", u->name, u->stop_timeout);
        }
        waitpid(main, NULL, WNOHANG);
    }
}

// Starts the unit and keeps it running per Restart=. Runs in its own session, detached.
// Tells the caller through `ready` (one byte: 0 started, 1 failed) when it is up.
static int supervise(struct unit *u, int ready) {
    signal(SIGTERM, on_term);
    signal(SIGINT, on_term);
    signal(SIGHUP, on_hup);
    char logp[600];
    snprintf(logp, sizeof logp, LOGS "/%s.log", u->name);
    int logfd = open(logp, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0644);
    char p[600];
    state_path(u, "since", p, sizeof p);
    write_file(p, "%ld\n", (long)time(NULL));
    set_state(u, "activating");
    make_dirs(u);
    int starts = 0;
    time_t window = time(NULL);
    int told = 0;
    for (;;) {
        if (time(NULL) - window > 10) {
            window = time(NULL);
            starts = 0;
        }
        if (++starts > 5) {
            logline(u, "%s: started too often, giving up", u->name);
            set_state(u, "failed");
            break;
        }
        int failed = 0;
        for (int i = 0; i < u->npre && !failed; i++) failed = run_wait(u, u->pre[i], logfd) != 0;
        if (failed) {
            logline(u, "%s: ExecStartPre failed", u->name);
            set_state(u, "failed");
            break;
        }
        pid_t main = 0;
        int code = 0;
        if (!strcmp(u->type, "oneshot")) {
            for (int i = 0; i < u->nstart && !code; i++) code = run_wait(u, u->start[i], logfd);
            for (int i = 0; i < u->npost && !code; i++) code = run_wait(u, u->post[i], logfd);
            logline(u, "%s: %s", u->name, code ? "failed" : "finished");
            set_state(u, code ? "failed" : u->remain ? "exited" : "inactive");
            if (!told) {
                char b = code ? 1 : 0;
                if (write(ready, &b, 1) < 0) { /* the caller left */ }
                told = 1;
            }
            break;
        }
        if (!strcmp(u->type, "forking")) {
            code = u->nstart ? run_wait(u, u->start[0], logfd) : 1;
            if (code == 0) {
                for (int t = 0; t < 50 && !main; t++) {
                    if (u->pidfile[0]) main = (pid_t)read_long(u->pidfile);
                    if (!main) usleep(100000);
                }
                if (!u->pidfile[0]) main = 0; // no PIDFile=: the daemon is not tracked
            }
        } else {
            main = u->nstart ? spawn(u, u->start[0], logfd) : -1;
            code = main > 0 ? 0 : 1;
        }
        if (code != 0) {
            logline(u, "%s: failed to start (status %d)", u->name, code);
            set_state(u, "failed");
            if (!told) {
                char b = 1;
                if (write(ready, &b, 1) < 0) { /* the caller left */ }
                told = 1;
            }
            if (strcmp(u->restart, "always") && strcmp(u->restart, "on-failure")) break;
        } else {
            set_main(u, main);
            for (int i = 0; i < u->npost; i++) run_wait(u, u->post[i], logfd);
            set_state(u, "active");
            if (main > 0) logline(u, "Started %s (main pid %d).", u->description[0] ? u->description : u->name, main);
            else logline(u, "Started %s.", u->description[0] ? u->description : u->name);
            if (!told) {
                char b = 0;
                if (write(ready, &b, 1) < 0) { /* the caller left */ }
                told = 1;
            }
            // Wait for the main process (or, with no tracked pid, for a stop).
            int st = 0, exited = 0;
            while (!stopping) {
                if (reloading) {
                    reloading = 0;
                    if (u->nreload) for (int i = 0; i < u->nreload; i++) run_wait(u, u->reload[i], logfd);
                    else if (main > 0) kill(main, SIGHUP);
                }
                if (main > 0) {
                    pid_t r = waitpid(main, &st, WNOHANG);
                    if (r == main || (r < 0 && errno == ECHILD && !alive(main))) {
                        exited = 1;
                        break;
                    }
                }
                usleep(200000);
            }
            if (stopping) {
                set_state(u, "deactivating");
                stop_main(u, main, logfd);
                logline(u, "Stopped %s.", u->description[0] ? u->description : u->name);
                set_state(u, "inactive");
                break;
            }
            code = exited && WIFEXITED(st) ? WEXITSTATUS(st) : exited && WIFSIGNALED(st) ? 128 + WTERMSIG(st) : 0;
            logline(u, "%s: main process exited, status %d", u->name, code);
            int again = !strcmp(u->restart, "always") ||
                        (!strcmp(u->restart, "on-failure") && code != 0) ||
                        (!strcmp(u->restart, "on-abnormal") && exited && WIFSIGNALED(st)) ||
                        (!strcmp(u->restart, "on-success") && code == 0);
            if (!again) {
                set_state(u, code ? "failed" : "inactive");
                break;
            }
        }
        set_state(u, "activating");
        for (int t = 0; t < (int)(u->restart_sec * 10) + 1 && !stopping; t++) usleep(100000);
        if (stopping) {
            set_state(u, "inactive");
            break;
        }
    }
    if (!told) {
        char b = 1;
        if (write(ready, &b, 1) < 0) { /* the caller left */ }
    }
    state_path(u, "monitor", p, sizeof p);
    unlink(p);
    state_path(u, "main", p, sizeof p);
    unlink(p);
    return 0;
}

// ------------------------------------------------------------------ verbs

static int start_unit(const char *arg, int depth);

static int init_script(const struct unit *u, const char *verb) {
    pid_t pid = fork();
    if (pid == 0) {
        execl(u->path, u->path, verb, (char *)NULL);
        _exit(203);
    }
    int st = 0;
    waitpid(pid, &st, 0);
    return WIFEXITED(st) ? WEXITSTATUS(st) : 1;
}

static int start_unit(const char *arg, int depth) {
    struct unit u;
    if (!load(arg, &u)) {
        fprintf(stderr, "Failed to start %s: Unit %s not found.\n", arg, u.name);
        return 5;
    }
    if (u.kind == 'i') return init_script(&u, "start");
    if (is_active(&u)) return 0;
    if (depth < 8) {
        for (int i = 0; i < u.ndeps; i++) {
            struct unit d;
            if (load(u.deps[i], &d) && d.kind == 'u') start_unit(u.deps[i], depth + 1);
        }
    }
    mkdirs(STATE, 0755);
    mkdirs(LOGS, 0755);
    int fds[2];
    if (pipe(fds) != 0) return 1;
    pid_t pid = fork();
    if (pid < 0) return 1;
    if (pid == 0) {
        close(fds[0]);
        setsid();
        if (fork() != 0) _exit(0); // the supervisor is no one's child: it outlives the shell
        char p[600];
        state_path(&u, "monitor", p, sizeof p);
        write_file(p, "%d %llu\n", getpid(), start_time(getpid()));
        int null = open("/dev/null", O_RDWR);
        if (null >= 0) {
            dup2(null, 0);
            dup2(null, 1);
            dup2(null, 2);
            if (null > 2) close(null);
        }
        _exit(supervise(&u, fds[1]));
    }
    close(fds[1]);
    waitpid(pid, NULL, 0);
    char b = 1;
    ssize_t r = read(fds[0], &b, 1);
    close(fds[0]);
    if (r != 1 || b != 0) {
        fprintf(stderr, "Job for %s failed. See \"journalctl -u %s\" for details.\n", u.name, u.name);
        return 1;
    }
    return 0;
}

static int stop_unit(const char *arg) {
    struct unit u;
    if (!load(arg, &u)) {
        fprintf(stderr, "Failed to stop %s: Unit %s not loaded.\n", arg, u.name);
        return 5;
    }
    if (u.kind == 'i') return init_script(&u, "stop");
    pid_t mon = monitor_pid(&u);
    if (!mon) {
        char s[64];
        state_of(&u, s, sizeof s);
        if (!strcmp(s, "exited")) set_state(&u, "inactive");
        return 0;
    }
    kill(mon, SIGTERM);
    for (int t = 0; t < (int)(u.stop_timeout * 10) + 50 && alive(mon); t++) usleep(100000);
    return 0;
}

static int reload_unit(const char *arg) {
    struct unit u;
    if (!load(arg, &u)) return 5;
    if (u.kind == 'i') return init_script(&u, "reload");
    pid_t mon = monitor_pid(&u);
    if (!mon) {
        fprintf(stderr, "Failed to reload %s: unit is not active.\n", u.name);
        return 7;
    }
    kill(mon, SIGHUP);
    return 0;
}

static int listed(const char *file, const char *name) {
    FILE *f = fopen(file, "re");
    if (!f) return 0;
    char line[512];
    int yes = 0;
    while (fgets(line, sizeof line, f)) yes |= !strcmp(trim(line), name);
    fclose(f);
    return yes;
}

// Docker is enabled once its client is installed, as its packages enable it on other systems,
// unless the user disabled it.
static int docker_by_default(const char *name) {
    return !strcmp(name, "docker.service") && (access("/usr/bin/docker", X_OK) == 0 || access("/bin/docker", X_OK) == 0) &&
           !listed("/etc/lampara/disabled", name);
}

static int enabled(const char *name) {
    return listed(ENABLED, name) || docker_by_default(name);
}

static int set_enabled(const char *name, int on) {
    mkdirs("/etc/lampara", 0755);
    char lines[256][256];
    int n = 0;
    FILE *f = fopen(ENABLED, "re");
    if (f) {
        char line[512];
        while (n < 256 && fgets(line, sizeof line, f)) {
            char *s = trim(line);
            if (*s && strcmp(s, name)) snprintf(lines[n++], sizeof lines[0], "%s", s);
        }
        fclose(f);
    }
    if (on && n < 256) snprintf(lines[n++], sizeof lines[0], "%s", name);
    f = fopen(ENABLED ".new", "we");
    if (!f) return 1;
    for (int i = 0; i < n; i++) fprintf(f, "%s\n", lines[i]);
    fclose(f);
    // A unit enabled by default (docker) remembers being disabled.
    FILE *d = fopen("/etc/lampara/disabled", "ae");
    if (d && !on && !listed("/etc/lampara/disabled", name)) fprintf(d, "%s\n", name);
    if (d) fclose(d);
    if (on && listed("/etc/lampara/disabled", name)) {
        const char *argv[] = {"/.lampara/busybox", "sed", "-i", "", "/etc/lampara/disabled", NULL};
        char expr[300];
        snprintf(expr, sizeof expr, "/^%s$/d", name);
        argv[3] = expr;
        pid_t p = fork();
        if (p == 0) {
            execv(argv[0], (char *const *)argv);
            _exit(127);
        }
        if (p > 0) waitpid(p, NULL, 0);
    }
    return rename(ENABLED ".new", ENABLED) != 0;
}

static void print_tail(const char *path, int lines) {
    FILE *f = fopen(path, "re");
    if (!f) return;
    char *ring[200] = {0};
    char line[2048];
    int count = 0;
    if (lines > 200) lines = 200;
    while (fgets(line, sizeof line, f)) {
        free(ring[count % lines]);
        ring[count % lines] = xstrdup(line);
        count++;
    }
    fclose(f);
    int first = count > lines ? count - lines : 0;
    for (int i = first; i < count; i++) fputs(ring[i % lines], stdout);
    for (int i = 0; i < lines; i++) free(ring[i]);
}

static int status_unit(const char *arg) {
    struct unit u;
    if (!load(arg, &u)) {
        char n[256];
        unit_name(arg, n, sizeof n);
        fprintf(stderr, "Unit %s could not be found.\n", n);
        return 4;
    }
    if (u.kind == 'i') return init_script(&u, "status");
    char s[64], since[64] = "";
    state_of(&u, s, sizeof s);
    char p[600];
    state_path(&u, "since", p, sizeof p);
    long t = read_long(p);
    if (t) stamp(since, sizeof since, (time_t)t);
    int on = !strcmp(s, "active") || !strcmp(s, "exited");
    printf("%s %s - %s\n", on ? "\033[0;1;32m●\033[0m" : !strcmp(s, "failed") ? "\033[0;1;31m×\033[0m" : "○", u.name,
           u.description[0] ? u.description : u.name);
    printf("     Loaded: loaded (%s; %s)\n", u.path, enabled(u.name) ? "enabled" : "disabled");
    const char *sub = !strcmp(s, "active") ? "running" : !strcmp(s, "exited") ? "exited" : !strcmp(s, "failed") ? "failed" : "dead";
    printf("     Active: %s (%s)%s%s\n", !strcmp(s, "exited") ? "active" : s, sub, t && on ? " since " : "", t && on ? since : "");
    state_path(&u, "main", p, sizeof p);
    pid_t main = (pid_t)read_long(p);
    if (on && main > 0 && alive(main)) {
        char comm[128] = "", proc[64];
        snprintf(proc, sizeof proc, "/proc/%d/comm", main);
        read_file(proc, comm, sizeof comm);
        printf("   Main PID: %d (%s)\n", main, trim(comm));
    }
    printf("\n");
    char logp[600];
    snprintf(logp, sizeof logp, LOGS "/%s.log", u.name);
    print_tail(logp, 10);
    return on ? 0 : 3;
}

static int list(int files) {
    if (files) {
        printf("%-48s %s\n", "UNIT FILE", "STATE");
        for (int i = 0; UNIT_DIRS[i]; i++) {
            DIR *d = opendir(UNIT_DIRS[i]);
            if (!d) continue;
            struct dirent *e;
            while ((e = readdir(d))) {
                size_t l = strlen(e->d_name);
                if (l > 8 && !strcmp(e->d_name + l - 8, ".service"))
                    printf("%-48s %s\n", e->d_name, enabled(e->d_name) ? "enabled" : "disabled");
            }
            closedir(d);
        }
        return 0;
    }
    printf("%-40s %-10s %-10s %s\n", "UNIT", "ACTIVE", "SUB", "DESCRIPTION");
    DIR *d = opendir(STATE);
    if (!d) return 0;
    struct dirent *e;
    while ((e = readdir(d))) {
        size_t l = strlen(e->d_name);
        if (l <= 6 || strcmp(e->d_name + l - 6, ".state")) continue;
        char name[256];
        snprintf(name, sizeof name, "%.*s", (int)(l - 6), e->d_name);
        struct unit u;
        if (!load(name, &u)) continue;
        char s[64];
        state_of(&u, s, sizeof s);
        if (!strcmp(s, "inactive")) continue;
        printf("%-40s %-10s %-10s %s\n", u.name, !strcmp(s, "exited") ? "active" : s,
               !strcmp(s, "active") ? "running" : s, u.description);
    }
    closedir(d);
    return 0;
}

static int cat_unit(const char *arg) {
    struct unit u;
    if (!load(arg, &u)) return 1;
    printf("# %s\n", u.path);
    FILE *f = fopen(u.path, "re");
    if (!f) return 1;
    char line[4096];
    while (fgets(line, sizeof line, f)) fputs(line, stdout);
    fclose(f);
    return 0;
}

static int boot(void) {
    if (docker_by_default("docker.service")) start_unit("docker.service", 0);
    FILE *f = fopen(ENABLED, "re");
    if (!f) return 0;
    char line[512];
    while (fgets(line, sizeof line, f)) {
        char *s = trim(line);
        if (*s) start_unit(s, 0);
    }
    fclose(f);
    return 0;
}

static int systemctl(int argc, char **argv) {
    const char *verb = NULL;
    char *units[64];
    int n = 0, now = 0, quiet = 0;
    for (int i = 1; i < argc; i++) {
        const char *a = argv[i];
        if (!strcmp(a, "--now")) now = 1;
        else if (!strcmp(a, "-q") || !strcmp(a, "--quiet")) quiet = 1;
        else if (!strcmp(a, "--lampara-boot")) return boot();
        else if (!strcmp(a, "--user")) {
            fprintf(stderr, "systemctl: user services are not available under Lampara; system services are.\n");
            return 1;
        } else if (a[0] == '-') continue; // --no-pager, -l, --full, --system, ...
        else if (!verb) verb = a;
        else if (n < 64) units[n++] = (char *)a;
    }
    if (!verb || !strcmp(verb, "list-units")) return list(0);
    if (!strcmp(verb, "list-unit-files")) return list(1);
    if (!strcmp(verb, "daemon-reload") || !strcmp(verb, "daemon-reexec") || !strcmp(verb, "reset-failed")) return 0;
    if (!strcmp(verb, "is-system-running")) {
        puts("running");
        return 0;
    }
    int rc = 0;
    for (int i = 0; i < n; i++) {
        char name[256];
        unit_name(units[i], name, sizeof name);
        if (!strcmp(verb, "start")) rc |= start_unit(units[i], 0);
        else if (!strcmp(verb, "stop")) rc |= stop_unit(units[i]);
        else if (!strcmp(verb, "restart") || !strcmp(verb, "try-restart") || !strcmp(verb, "reload-or-restart")) {
            stop_unit(units[i]);
            rc |= start_unit(units[i], 0);
        } else if (!strcmp(verb, "reload")) rc |= reload_unit(units[i]);
        else if (!strcmp(verb, "status")) {
            rc |= status_unit(units[i]);
            if (i + 1 < n) printf("\n");
        } else if (!strcmp(verb, "enable") || !strcmp(verb, "disable")) {
            struct unit u;
            if (!load(units[i], &u)) {
                fprintf(stderr, "Failed to %s unit: Unit %s does not exist\n", verb, name);
                rc |= 1;
                continue;
            }
            int on = verb[0] == 'e';
            set_enabled(name, on);
            if (!quiet) printf("%s %s (starts when Lampara opens this system).\n", on ? "Enabled" : "Disabled", name);
            if (now) rc |= on ? start_unit(units[i], 0) : stop_unit(units[i]);
        } else if (!strcmp(verb, "is-active")) {
            struct unit u;
            char s[64] = "inactive";
            if (load(units[i], &u)) state_of(&u, s, sizeof s);
            int on = is_active(&u);
            if (!quiet) puts(!strcmp(s, "exited") ? "active" : s);
            rc |= on ? 0 : 3;
        } else if (!strcmp(verb, "is-enabled")) {
            int on = enabled(name);
            if (!quiet) puts(on ? "enabled" : "disabled");
            rc |= on ? 0 : 1;
        } else if (!strcmp(verb, "is-failed")) {
            struct unit u;
            char s[64] = "inactive";
            if (load(units[i], &u)) state_of(&u, s, sizeof s);
            if (!quiet) puts(s);
            rc |= strcmp(s, "failed") ? 1 : 0;
        } else if (!strcmp(verb, "kill")) {
            struct unit u;
            char p[600];
            if (!load(units[i], &u)) continue;
            state_path(&u, "main", p, sizeof p);
            pid_t m = (pid_t)read_long(p);
            if (m > 0) kill(m, SIGTERM);
        } else if (!strcmp(verb, "cat")) {
            rc |= cat_unit(units[i]);
        } else if (!strcmp(verb, "mask") || !strcmp(verb, "unmask")) {
            set_enabled(name, 0);
        } else {
            fprintf(stderr, "systemctl: \"%s\" is not supported under Lampara.\n", verb);
            return 1;
        }
    }
    return rc;
}

static int journalctl(int argc, char **argv) {
    char *units[16];
    int n = 0, follow = 0, lines = 100;
    for (int i = 1; i < argc; i++) {
        const char *a = argv[i];
        if ((!strcmp(a, "-u") || !strcmp(a, "--unit")) && i + 1 < argc) units[n < 16 ? n++ : n] = argv[++i];
        else if (!strncmp(a, "-u", 2) && a[2]) units[n < 16 ? n++ : n] = (char *)a + 2;
        else if (!strncmp(a, "--unit=", 7)) units[n < 16 ? n++ : n] = (char *)a + 7;
        else if (!strcmp(a, "-f") || !strcmp(a, "--follow")) follow = 1;
        else if ((!strcmp(a, "-n") || !strcmp(a, "--lines")) && i + 1 < argc) lines = atoi(argv[++i]);
        else if (!strncmp(a, "-n", 2) && a[2]) lines = atoi(a + 2);
        else if (!strncmp(a, "--lines=", 8)) lines = atoi(a + 8);
        else if (!strcmp(a, "-e")) lines = 100;
    }
    if (lines <= 0) lines = 100;
    char paths[16][600];
    int np = 0;
    if (n == 0) {
        DIR *d = opendir(LOGS);
        if (!d) {
            puts("-- No entries --");
            return 0;
        }
        struct dirent *e;
        while ((e = readdir(d)) && np < 16) {
            if (e->d_name[0] != '.') snprintf(paths[np++], sizeof paths[0], LOGS "/%s", e->d_name);
        }
        closedir(d);
    } else {
        for (int i = 0; i < n; i++) {
            char name[256];
            unit_name(units[i], name, sizeof name);
            snprintf(paths[np++], sizeof paths[0], LOGS "/%s.log", name);
        }
    }
    for (int i = 0; i < np; i++) {
        if (np > 1) printf("-- %s --\n", strrchr(paths[i], '/') + 1);
        if (!exists(paths[i])) puts("-- No entries --");
        else print_tail(paths[i], lines);
    }
    if (!follow) return 0;
    // Follow: print what is appended to each log.
    off_t pos[16];
    for (int i = 0; i < np; i++) {
        struct stat st;
        pos[i] = stat(paths[i], &st) == 0 ? st.st_size : 0;
    }
    fflush(stdout);
    for (;;) {
        for (int i = 0; i < np; i++) {
            int fd = open(paths[i], O_RDONLY | O_CLOEXEC);
            if (fd < 0) continue;
            struct stat st;
            if (fstat(fd, &st) == 0 && st.st_size < pos[i]) pos[i] = 0; // rotated
            lseek(fd, pos[i], SEEK_SET);
            char buf[4096];
            ssize_t r;
            while ((r = read(fd, buf, sizeof buf)) > 0) {
                fwrite(buf, 1, (size_t)r, stdout);
                pos[i] += r;
            }
            close(fd);
        }
        fflush(stdout);
        usleep(300000);
    }
}

// service NAME start|stop|restart|reload|status ; service --status-all
static int service(int argc, char **argv) {
    if (argc >= 2 && !strcmp(argv[1], "--status-all")) return list(0);
    if (argc < 3) {
        fprintf(stderr, "usage: service NAME start|stop|restart|reload|status\n");
        return 2;
    }
    struct unit u;
    if (load(argv[1], &u) && u.kind == 'i') {
        // An init script is the service's own tool: give it the verb as is.
        return init_script(&u, argv[2]);
    }
    char *sargv[] = {"systemctl", argv[2], argv[1], NULL};
    return systemctl(3, sargv);
}

int main(int argc, char **argv) {
    const char *me = strrchr(argv[0], '/');
    me = me ? me + 1 : argv[0];
    if (!strcmp(me, "journalctl")) return journalctl(argc, argv);
    if (!strcmp(me, "service")) return service(argc, argv);
    // By any other name (lampara-svc itself): the first argument may name the tool.
    if (strcmp(me, "systemctl") && argc > 1 && !strcmp(argv[1], "journalctl")) return journalctl(argc - 1, argv + 1);
    if (strcmp(me, "systemctl") && argc > 1 && !strcmp(argv[1], "service")) return service(argc - 1, argv + 1);
    return systemctl(argc, argv);
}
