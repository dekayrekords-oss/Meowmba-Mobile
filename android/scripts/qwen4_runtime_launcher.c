#include <asm/hwcap.h>
#include <errno.h>
#include <limits.h>
#include <stdio.h>
#include <string.h>
#include <sys/auxv.h>
#include <unistd.h>

static void launch_runtime(const char *dir, const char *name, char **argv) {
    char path[PATH_MAX];
    int length = snprintf(path, sizeof(path), "%s/%s", dir, name);
    if (length < 0 || (size_t) length >= sizeof(path)) {
        errno = ENAMETOOLONG;
        return;
    }
    char *previous_name = argv[0];
    argv[0] = path;
    fprintf(stderr, "Meow Qwen 4 runtime: %s\n", name);
    execv(path, argv);
    argv[0] = previous_name;
}

int main(int argc, char **argv) {
    (void) argc;
    char directory[PATH_MAX];
    ssize_t size = readlink("/proc/self/exe", directory, sizeof(directory) - 1);
    if (size < 0 || (size_t) size == sizeof(directory) - 1) {
        fprintf(stderr, "Could not locate the Qwen 4 runtime directory.\n");
        return 126;
    }
    directory[size] = '\0';
    char *last_slash = strrchr(directory, '/');
    if (last_slash == NULL) return 126;
    *last_slash = '\0';

    if (getauxval(AT_HWCAP) & HWCAP_ASIMDDP) {
        if (getauxval(AT_HWCAP2) & HWCAP2_I8MM) {
            launch_runtime(directory, "libbmoe-flow-dotprod-i8mm.so", argv);
        }
        launch_runtime(directory, "libbmoe-flow-dotprod.so", argv);
    }
    launch_runtime(directory, "libbmoe-flow-armv8.so", argv);
    perror("Could not start the Qwen 4 runtime");
    return 126;
}
