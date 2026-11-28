// /proc/self/exe names the program with every symlink resolved, as the kernel's does.
// Programs find their files relative to it ($ORIGIN in library paths): Java run as
// /usr/bin/javac (a symlink) looked for libjli.so in /usr/lib instead of the JDK's.
// usage: self_exe   -> prints its /proc/self/exe
#include <stdio.h>
#include <unistd.h>
int main(void) {
    char b[4096];
    ssize_t n = readlink("/proc/self/exe", b, sizeof b - 1);
    if (n < 0) return 1;
    b[n] = 0;
    puts(b);
    return 0;
}
