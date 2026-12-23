#define _GNU_SOURCE
#include "harness.h"

#include <spawn.h>
#include <sys/ipc.h>
#include <sys/sem.h>
#include <sys/shm.h>
#include <sys/stat.h>
#include <sys/utsname.h>
#include <sys/wait.h>

extern char **environ;

struct bench_result {
    const char *name;
    const char *category;
    int iters;
    double total_ms;
    double ns_per_op;
    double ops_per_sec;
};

static struct bench_result make_result(const char *name, const char *category,
                                       int iters, int64_t elapsed_ns) {
    struct bench_result r;
    r.name = name;
    r.category = category;
    r.iters = iters;
    if (elapsed_ns < 1) elapsed_ns = 1;
    r.total_ms = (double)elapsed_ns / 1e6;
    r.ns_per_op = (double)elapsed_ns / (double)iters;
    r.ops_per_sec = ((double)iters * 1e9) / (double)elapsed_ns;
    return r;
}

static struct bench_result bench_getpid(int iters) {
    volatile pid_t sink = 0;
    /* Warmup */
    for (int i = 0; i < 1000; i++) sink = getpid();
    int64_t t0 = test_now_ns();
    for (int i = 0; i < iters; i++) sink = getpid();
    int64_t dt = test_now_ns() - t0;
    (void)sink;
    return make_result("getpid", "untrapped_hot", iters, dt);
}

static struct bench_result bench_pipe_rw(int iters) {
    int pfd[2];
    TEST_ASSERT(pipe(pfd) == 0);
    char b = 'x';
    for (int i = 0; i < 200; i++) {
        TEST_ASSERT(write(pfd[1], &b, 1) == 1 && read(pfd[0], &b, 1) == 1);
    }
    int64_t t0 = test_now_ns();
    for (int i = 0; i < iters; i++) {
        TEST_ASSERT(write(pfd[1], &b, 1) == 1);
        TEST_ASSERT(read(pfd[0], &b, 1) == 1);
    }
    int64_t dt = test_now_ns() - t0;
    close(pfd[0]);
    close(pfd[1]);
    return make_result("pipe_rw", "untrapped_hot", iters, dt);
}

static struct bench_result bench_stat(int iters) {
    struct stat st;
    TEST_ASSERT(stat("/etc/os-release", &st) == 0);
    int64_t t0 = test_now_ns();
    for (int i = 0; i < iters; i++) {
        TEST_ASSERT(stat("/etc/os-release", &st) == 0);
    }
    int64_t dt = test_now_ns() - t0;
    return make_result("stat", "path_trapped", iters, dt);
}

static struct bench_result bench_access(int iters) {
    TEST_ASSERT(access("/etc/os-release", F_OK) == 0);
    int64_t t0 = test_now_ns();
    for (int i = 0; i < iters; i++) {
        TEST_ASSERT(access("/etc/os-release", F_OK) == 0);
    }
    int64_t dt = test_now_ns() - t0;
    return make_result("access", "path_trapped", iters, dt);
}

static struct bench_result bench_open_close(int iters) {
    int fd = open("/etc/os-release", O_RDONLY);
    TEST_ASSERT(fd >= 0);
    close(fd);
    int64_t t0 = test_now_ns();
    for (int i = 0; i < iters; i++) {
        fd = open("/etc/os-release", O_RDONLY);
        TEST_ASSERT(fd >= 0);
        close(fd);
    }
    int64_t dt = test_now_ns() - t0;
    return make_result("open_close", "path_trapped", iters, dt);
}

static struct bench_result bench_stat_deep(int iters) {
    struct stat st;
    TEST_ASSERT(stat("/usr/share/d1/d2/d3/d4/deep.txt", &st) == 0);
    int64_t t0 = test_now_ns();
    for (int i = 0; i < iters; i++) {
        TEST_ASSERT(stat("/usr/share/d1/d2/d3/d4/deep.txt", &st) == 0);
    }
    int64_t dt = test_now_ns() - t0;
    return make_result("stat_deep", "path_trapped", iters, dt);
}

static struct bench_result bench_access_deep(int iters) {
    TEST_ASSERT(access("/usr/share/d1/d2/d3/d4/deep.txt", F_OK) == 0);
    int64_t t0 = test_now_ns();
    for (int i = 0; i < iters; i++) {
        TEST_ASSERT(access("/usr/share/d1/d2/d3/d4/deep.txt", F_OK) == 0);
    }
    int64_t dt = test_now_ns() - t0;
    return make_result("access_deep", "path_trapped", iters, dt);
}

static struct bench_result bench_open_deep(int iters) {
    int fd = open("/usr/share/d1/d2/d3/d4/deep.txt", O_RDONLY);
    TEST_ASSERT(fd >= 0);
    close(fd);
    int64_t t0 = test_now_ns();
    for (int i = 0; i < iters; i++) {
        fd = open("/usr/share/d1/d2/d3/d4/deep.txt", O_RDONLY);
        TEST_ASSERT(fd >= 0);
        close(fd);
    }
    int64_t dt = test_now_ns() - t0;
    return make_result("open_deep", "path_trapped", iters, dt);
}

static struct bench_result bench_nix_cache_hit(int iters) {
    /* Prime immutable /nix/store/ro-pkg cache */
    TEST_ASSERT(access("/nix/store/ro-pkg/share/icons/ok.txt", F_OK) == 0);
    TEST_ASSERT(access("/nix/store/ro-pkg/share/icons/ok.txt", F_OK) == 0);
    int64_t t0 = test_now_ns();
    for (int i = 0; i < iters; i++) {
        TEST_ASSERT(access("/nix/store/ro-pkg/share/icons/ok.txt", F_OK) == 0);
    }
    int64_t dt = test_now_ns() - t0;
    return make_result("nix_store_hit", "nix_cache", iters, dt);
}

static struct bench_result bench_nix_cache_enoent_hit(int iters) {
    /* Prime immutable negative ENOENT cache */
    TEST_ASSERT_ERRNO(access("/nix/store/ro-pkg/share/icons/missing/a/b.png", F_OK), ENOENT);
    TEST_ASSERT_ERRNO(access("/nix/store/ro-pkg/share/icons/missing/a/b.png", F_OK), ENOENT);
    int64_t t0 = test_now_ns();
    for (int i = 0; i < iters; i++) {
        TEST_ASSERT(access("/nix/store/ro-pkg/share/icons/missing/a/b.png", F_OK) == -1);
    }
    int64_t dt = test_now_ns() - t0;
    return make_result("nix_store_enoent_hit", "nix_cache", iters, dt);
}

static struct bench_result bench_nix_cache_miss(int iters) {
    /* Writable /nix/store/rw-pkg is intentionally never marked immutable -> full uncached resolution */
    char paths[64][64];
    for (int i = 0; i < 64; i++) {
        snprintf(paths[i], sizeof(paths[i]), "/nix/store/rw-pkg/uncached_%d.txt", i);
    }
    int64_t t0 = test_now_ns();
    for (int i = 0; i < iters; i++) {
        TEST_ASSERT(access(paths[i & 63], F_OK) == -1);
    }
    int64_t dt = test_now_ns() - t0;
    return make_result("nix_store_miss", "nix_cache", iters, dt);
}

static struct bench_result bench_posix_spawn(int iters) {
    char *argv_true[] = { "/bin/bench", "--true", NULL };
    /* Warmup */
    for (int i = 0; i < 5; i++) {
        pid_t p = -1;
        int st = 0;
        TEST_ASSERT(posix_spawn(&p, "/bin/bench", NULL, NULL, argv_true, environ) == 0);
        TEST_ASSERT(waitpid(p, &st, 0) == p && WIFEXITED(st) && WEXITSTATUS(st) == 0);
    }
    int64_t t0 = test_now_ns();
    for (int i = 0; i < iters; i++) {
        pid_t p = -1;
        int st = 0;
        TEST_ASSERT(posix_spawn(&p, "/bin/bench", NULL, NULL, argv_true, environ) == 0);
        TEST_ASSERT(waitpid(p, &st, 0) == p && WIFEXITED(st) && WEXITSTATUS(st) == 0);
    }
    int64_t dt = test_now_ns() - t0;
    return make_result("posix_spawn_true", "spawn", iters, dt);
}

static struct bench_result bench_sysv_shm(int iters) {
    int64_t t0 = test_now_ns();
    for (int i = 0; i < iters; i++) {
        int id = shmget(IPC_PRIVATE, 4096, IPC_CREAT | 0600);
        TEST_ASSERT(id >= 0);
        char *p = shmat(id, NULL, 0);
        TEST_ASSERT(p != (void *)-1);
        p[0] = (char)(i & 0x7f);
        TEST_ASSERT(shmdt(p) == 0);
        TEST_ASSERT(shmctl(id, IPC_RMID, NULL) == 0);
    }
    int64_t dt = test_now_ns() - t0;
    return make_result("sysv_shm_cycle", "sysv_ipc", iters, dt);
}

static struct bench_result bench_sysv_sem(int iters) {
    int semid = semget(IPC_PRIVATE, 1, IPC_CREAT | 0600);
    TEST_ASSERT(semid >= 0);
    struct sembuf inc = { 0, 1, 0 };
    struct sembuf dec = { 0, -1, 0 };
    int64_t t0 = test_now_ns();
    for (int i = 0; i < iters; i++) {
        TEST_ASSERT(semop(semid, &inc, 1) == 0);
        TEST_ASSERT(semop(semid, &dec, 1) == 0);
    }
    int64_t dt = test_now_ns() - t0;
    TEST_ASSERT(semctl(semid, 0, IPC_RMID) == 0);
    return make_result("sysv_sem_op_pair", "sysv_ipc", iters, dt);
}

static struct bench_result bench_execmod(int iters) {
    size_t pgsz = (size_t)sysconf(_SC_PAGESIZE);
    int fd = open("/tmp/bench_execmod.bin", O_RDWR | O_CREAT | O_TRUNC, 0644);
    TEST_ASSERT(fd >= 0 && ftruncate(fd, (off_t)pgsz) == 0);

    /* Warmup */
    for (int i = 0; i < 5; i++) {
        unsigned char *p = mmap(NULL, pgsz, PROT_READ | PROT_WRITE, MAP_PRIVATE, fd, 0);
        TEST_ASSERT(p != MAP_FAILED);
        write_ret_imm32_code(p, (uint32_t)i);
        TEST_ASSERT(mprotect(p, pgsz, PROT_READ | PROT_EXEC) == 0);
        TEST_ASSERT(call_ret_imm32(p) == i);
        TEST_ASSERT(munmap(p, pgsz) == 0);
    }

    int64_t total_ns = 0;
    for (int i = 0; i < iters; i++) {
        unsigned char *p = mmap(NULL, pgsz, PROT_READ | PROT_WRITE, MAP_PRIVATE, fd, 0);
        TEST_ASSERT(p != MAP_FAILED);
        write_ret_imm32_code(p, (uint32_t)(100 + i));
        int64_t t0 = test_now_ns();
        TEST_ASSERT(mprotect(p, pgsz, PROT_READ | PROT_EXEC) == 0);
        total_ns += test_now_ns() - t0;
        TEST_ASSERT(call_ret_imm32(p) == 100 + i);
        TEST_ASSERT(munmap(p, pgsz) == 0);
    }

    close(fd);
    unlink("/tmp/bench_execmod.bin");
    return make_result("execmod_fallback", "execmod", iters, total_ns);
}

enum output_fmt { FMT_TEXT = 0, FMT_MARKDOWN = 1, FMT_JSON = 2 };

int main(int argc, char **argv) {
    if (argc >= 2 && strcmp(argv[1], "--true") == 0) {
        return 0;
    }

    if (argc >= 2 && strcmp(argv[1], "--execmod-probe") == 0) {
        struct bench_result r = bench_execmod(200);
        printf("%d,%.6f,%.3f,%.3f\n", r.iters, r.total_ms, r.ns_per_op, r.ops_per_sec);
        return 0;
    }

    enum output_fmt fmt = FMT_TEXT;
    int has_ext_execmod = 0;
    struct bench_result ext_execmod;
    memset(&ext_execmod, 0, sizeof(ext_execmod));

    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--json") == 0) {
            fmt = FMT_JSON;
        } else if (strcmp(argv[i], "--markdown") == 0) {
            fmt = FMT_MARKDOWN;
        } else if (strncmp(argv[i], "--execmod-result=", 17) == 0) {
            int it = 0;
            double ms = 0.0, ns = 0.0, ops = 0.0;
            if (sscanf(argv[i] + 17, "%d,%lf,%lf,%lf", &it, &ms, &ns, &ops) == 4 && it > 0) {
                ext_execmod.name = "execmod_fallback";
                ext_execmod.category = "execmod";
                ext_execmod.iters = it;
                ext_execmod.total_ms = ms;
                ext_execmod.ns_per_op = ns;
                ext_execmod.ops_per_sec = ops;
                has_ext_execmod = 1;
            }
        }
    }

    struct bench_result res[16];
    int nres = 0;
    res[nres++] = bench_getpid(200000);
    res[nres++] = bench_pipe_rw(100000);
    res[nres++] = bench_stat(20000);
    res[nres++] = bench_access(20000);
    res[nres++] = bench_open_close(10000);
    res[nres++] = bench_stat_deep(20000);
    res[nres++] = bench_access_deep(20000);
    res[nres++] = bench_open_deep(10000);
    res[nres++] = bench_nix_cache_hit(20000);
    res[nres++] = bench_nix_cache_enoent_hit(20000);
    res[nres++] = bench_nix_cache_miss(10000);
    res[nres++] = bench_posix_spawn(100);
    res[nres++] = bench_sysv_shm(500);
    res[nres++] = bench_sysv_sem(5000);
    res[nres++] = has_ext_execmod ? ext_execmod : bench_execmod(200);

    struct utsname u;
    memset(&u, 0, sizeof(u));
    (void)uname(&u);
    const char *arch = u.machine[0] ? u.machine : "unknown";
    const char *kern = u.release[0] ? u.release : "unknown";

    if (fmt == FMT_JSON) {
        printf("{\n");
        printf("  \"arch\": \"%s\",\n", arch);
        printf("  \"kernel\": \"%s\",\n", kern);
        printf("  \"benchmarks\": [\n");
        for (int i = 0; i < nres; i++) {
            printf("    {\"name\": \"%s\", \"category\": \"%s\", \"iters\": %d, "
                   "\"total_ms\": %.3f, \"ns_per_op\": %.1f, \"ops_per_sec\": %.1f}%s\n",
                   res[i].name, res[i].category, res[i].iters,
                   res[i].total_ms, res[i].ns_per_op, res[i].ops_per_sec,
                   (i + 1 < nres) ? "," : "");
        }
        printf("  ]\n");
        printf("}\n");
    } else if (fmt == FMT_MARKDOWN) {
        printf("### janux Microbenchmark (`%s`, Linux `%s`)\n\n", arch, kern);
        printf("| Benchmark | Category | Iterations | Total (ms) | ns / op | ops / sec |\n");
        printf("| :--- | :--- | ---: | ---: | ---: | ---: |\n");
        for (int i = 0; i < nres; i++) {
            printf("| `%s` | `%s` | %d | %.2f | %.1f | %.0f |\n",
                   res[i].name, res[i].category, res[i].iters,
                   res[i].total_ms, res[i].ns_per_op, res[i].ops_per_sec);
        }
    } else {
        printf("janux Microbenchmark (%s, Linux %s)\n", arch, kern);
        printf("%-22s %-14s %10s %10s %11s %12s\n",
               "Benchmark", "Category", "Iters", "Total(ms)", "ns/op", "ops/sec");
        printf("%-22s %-14s %10s %10s %11s %12s\n",
               "----------------------", "--------------", "----------", "----------", "-----------", "------------");
        for (int i = 0; i < nres; i++) {
            printf("%-22s %-14s %10d %10.2f %11.1f %12.0f\n",
                   res[i].name, res[i].category, res[i].iters,
                   res[i].total_ms, res[i].ns_per_op, res[i].ops_per_sec);
        }
    }
    return 0;
}
