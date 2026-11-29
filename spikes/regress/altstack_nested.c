// A thread with an alternate signal stack (Bun, Go, Rust) makes a call that is refused inside
// the runtime's handler (close_range on a kernel or filter without it), so a second SIGSYS
// nests inside the handler. With SA_ONSTACK both frames went to the top of the alternate
// stack, the nested one over the first, and returning looped forever (Claude Code hung under
// the phone profile). The handler now disables the alternate stack while it works.
// usage: altstack_nested   -> prints "altstack-ok"
#define _GNU_SOURCE
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/syscall.h>
#include <unistd.h>

int main(void) {
    stack_t ss = {.ss_sp = malloc(64 * 1024), .ss_size = 64 * 1024, .ss_flags = 0};
    if (sigaltstack(&ss, NULL) != 0) { perror("sigaltstack"); return 1; }
    for (int i = 0; i < 100; i++) syscall(436 /* close_range */, 1000, 1000, 4 /* CLOEXEC */);
    stack_t now;
    sigaltstack(NULL, &now);
    if (now.ss_flags != 0 || now.ss_sp != ss.ss_sp) { puts("alternate stack not restored"); return 1; }
    puts("altstack-ok");
    return 0;
}
