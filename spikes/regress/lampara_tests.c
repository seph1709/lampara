// The on-device conformance programs (health check) as one static binary, busybox-style:
// started as /.lampara/<test> (a symlink to this file) it runs that test. Nine separate
// static programs carried nine copies of the C library: ~20 MB per ABI in the APK; one
// binary is ~2.5 MB. Each test is compiled with its main renamed to lt_<name>.
#include <stdio.h>
#include <string.h>

#define TESTS(X) X(path_coverage) X(renameat_garbage) X(dontneed_image) X(sigmask) \
    X(spawn_stack) X(io_uring_refused) X(small_stack) X(altstack_nested)
#define DECLARE(n) int lt_##n(int, char **);
TESTS(DECLARE)

int main(int argc, char **argv) {
    const char *name = strrchr(argv[0], '/');
    name = name ? name + 1 : argv[0];
    if (strcmp(name, "lampara-tests") == 0 && argc > 1) {  // lampara-tests <test> [args]
        argv++;
        argc--;
        name = argv[0];
    }
#define RUN(n) if (strcmp(name, #n) == 0) return lt_##n(argc, argv);
    TESTS(RUN)
    fprintf(stderr, "lampara-tests: no test named %s\n", name);
    return 127;
}
