// Prints "ruid euid". Copied with mode 4755 it is a set-user-ID program: run by another user
// it must get effective uid 0, as the kernel gives root-owned setuid files (sudo, su, passwd).
#include <stdio.h>
#include <unistd.h>
int main(void) { printf("%d %d\n", (int)getuid(), (int)geteuid()); return 0; }
