// A blocked signal must stay blocked. The runtime traps rt_sigprocmask; it used to change the
// mask inside its SIGSYS handler, which sigreturn then undid, so every block was lost. bash's
// jobs then got SIGTTOU while taking the terminal and stopped ("[1]+ Stopped id").
// usage: sigmask   -> prints "mask-ok" (exit 0), or what went wrong
#include <signal.h>
#include <stdio.h>

int main(void) {
    sigset_t s, now, pending;
    sigemptyset(&s);
    sigaddset(&s, SIGUSR1);
    sigaddset(&s, SIGTTOU);
    if (sigprocmask(SIG_BLOCK, &s, NULL) != 0) { puts("sigprocmask failed"); return 1; }
    sigprocmask(SIG_SETMASK, NULL, &now);
    if (!sigismember(&now, SIGUSR1) || !sigismember(&now, SIGTTOU)) { puts("block did not stick"); return 1; }
    raise(SIGUSR1); // blocked: stays pending instead of killing us
    sigpending(&pending);
    if (!sigismember(&pending, SIGUSR1)) { puts("SIGUSR1 not pending"); return 1; }
    sigset_t u;
    sigemptyset(&u);
    sigaddset(&u, SIGTTOU);
    sigprocmask(SIG_UNBLOCK, &u, NULL);
    sigprocmask(SIG_SETMASK, NULL, &now);
    if (sigismember(&now, SIGTTOU) || !sigismember(&now, SIGUSR1)) { puts("unblock wrong"); return 1; }
    puts("mask-ok");
    return 0;
}
