// Lampara's pseudo-terminal: the one piece of the console Java cannot do itself. Opens a
// pty pair, starts a program on the slave side as a session leader with that terminal as its
// controlling terminal (so job control, Ctrl-C, window size and full-screen programs work as
// in any Linux terminal), and hands Java the master descriptor.
//
// JNI surface (dev.lampara.spike.Pty):
//   int[] start(String path, String[] argv, String[] env, String cwd, int rows, int cols)
//         -> {pid, masterFd}; throws IOException on failure
//   void  resize(int fd, int rows, int cols)
//   int   waitFor(int pid)            -> exit status (128 + signal when killed)
//   void  close(int fd)
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <signal.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

static void throw_io(JNIEnv *env, const char *what, int err) {
    char msg[256];
    snprintf(msg, sizeof msg, "%s: %s", what, strerror(err));
    jclass c = (*env)->FindClass(env, "java/io/IOException");
    if (c) (*env)->ThrowNew(env, c, msg);
}

// Copies a Java String[] into a NULL-terminated C array (strings malloc'd; freed by the
// caller only in the parent, the child execs or exits).
static char **strings(JNIEnv *env, jobjectArray arr) {
    if (!arr) return NULL;
    jsize n = (*env)->GetArrayLength(env, arr);
    char **out = calloc((size_t)n + 1, sizeof(char *));
    if (!out) return NULL;
    for (jsize i = 0; i < n; i++) {
        jstring s = (jstring)(*env)->GetObjectArrayElement(env, arr, i);
        const char *u = (*env)->GetStringUTFChars(env, s, NULL);
        out[i] = strdup(u);
        (*env)->ReleaseStringUTFChars(env, s, u);
        (*env)->DeleteLocalRef(env, s);
    }
    return out;
}

static void free_strings(char **v) {
    if (!v) return;
    for (char **p = v; *p; p++) free(*p);
    free(v);
}

JNIEXPORT jintArray JNICALL Java_dev_lampara_spike_Pty_start(JNIEnv *env, jclass cls, jstring jpath,
        jobjectArray jargv, jobjectArray jenv, jstring jcwd, jint rows, jint cols) {
    (void)cls;
    int master = open("/dev/ptmx", O_RDWR | O_CLOEXEC | O_NOCTTY);
    if (master < 0) { throw_io(env, "open /dev/ptmx", errno); return NULL; }
    char slave_name[64];
    if (grantpt(master) || unlockpt(master) || ptsname_r(master, slave_name, sizeof slave_name)) {
        int e = errno; close(master); throw_io(env, "pty setup", e); return NULL;
    }
    // UTF-8 input, so backspace over multi-byte characters erases whole characters.
    struct termios tio;
    if (tcgetattr(master, &tio) == 0) {
        tio.c_iflag |= IUTF8;
        tcsetattr(master, TCSANOW, &tio);
    }
    struct winsize ws = {.ws_row = (unsigned short)rows, .ws_col = (unsigned short)cols};
    ioctl(master, TIOCSWINSZ, &ws);

    const char *path_u = (*env)->GetStringUTFChars(env, jpath, NULL);
    const char *cwd_u = jcwd ? (*env)->GetStringUTFChars(env, jcwd, NULL) : NULL;
    char *path = strdup(path_u), *cwd = cwd_u ? strdup(cwd_u) : NULL;
    (*env)->ReleaseStringUTFChars(env, jpath, path_u);
    if (cwd_u) (*env)->ReleaseStringUTFChars(env, jcwd, cwd_u);
    char **argv = strings(env, jargv);
    char **envp = strings(env, jenv);

    pid_t pid = fork();
    if (pid < 0) {
        int e = errno;
        close(master); free(path); free(cwd); free_strings(argv); free_strings(envp);
        throw_io(env, "fork", e);
        return NULL;
    }
    if (pid == 0) {
        // Child: only async-signal-safe calls from here until exec.
        sigset_t none;
        sigemptyset(&none);
        sigprocmask(SIG_SETMASK, &none, NULL); // the app's threads block some signals
        for (int s = 1; s < 32; s++) signal(s, SIG_DFL);
        setsid();
        int slave = open(slave_name, O_RDWR);
        if (slave < 0) _exit(126);
        ioctl(slave, TIOCSCTTY, 0);
        dup2(slave, 0);
        dup2(slave, 1);
        dup2(slave, 2);
        // Nothing of the app's leaks into the shell.
        int maxfd = (int)sysconf(_SC_OPEN_MAX);
        for (int fd = 3; fd < maxfd && fd < 65536; fd++) close(fd);
        if (cwd && chdir(cwd) != 0) { /* stay where we are: the shell still starts */ }
        execve(path, argv, envp);
        _exit(127);
    }
    free(path); free(cwd); free_strings(argv); free_strings(envp);
    jintArray out = (*env)->NewIntArray(env, 2);
    jint vals[2] = {pid, master};
    (*env)->SetIntArrayRegion(env, out, 0, 2, vals);
    return out;
}

JNIEXPORT void JNICALL Java_dev_lampara_spike_Pty_resize(JNIEnv *env, jclass cls, jint fd, jint rows, jint cols) {
    (void)env; (void)cls;
    struct winsize ws = {.ws_row = (unsigned short)rows, .ws_col = (unsigned short)cols};
    ioctl(fd, TIOCSWINSZ, &ws); // the kernel sends SIGWINCH to the foreground process group
}

JNIEXPORT jint JNICALL Java_dev_lampara_spike_Pty_waitFor(JNIEnv *env, jclass cls, jint pid) {
    (void)env; (void)cls;
    int status = 0;
    while (waitpid(pid, &status, 0) < 0) {
        if (errno != EINTR) return -1;
    }
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return -1;
}

JNIEXPORT void JNICALL Java_dev_lampara_spike_Pty_close(JNIEnv *env, jclass cls, jint fd) {
    (void)env; (void)cls;
    close(fd);
}
