#define _GNU_SOURCE
#include "harness.h"

#include <grp.h>
#include <pthread.h>
#include <sched.h>
#include <spawn.h>
#include <sys/auxv.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/wait.h>

extern char **environ;

static void *spawn_worker(void *arg) {
    (void)arg;
    pid_t cp = fork();
    if (cp == 0) {
        char *a[] = { "/bin/test_proc_cred", "--child", NULL };
        execv("/bin/test_proc_cred", a);
        _exit(127);
    }
    int st2 = 0;
    TEST_ASSERT(cp > 0 && waitpid(cp, &st2, 0) == cp);
    TEST_ASSERT(WIFEXITED(st2) && WEXITSTATUS(st2) == 42);
    return (void *)(intptr_t)1;
}

static void *exec_from_worker(void *arg) {
    char **a = (char **)arg;
    execv(a[0], a);
    _exit(127);
}

static int run_proc_identity(int argc, char **argv) {
    /* 1. Initial guest process comm, stat, cmdline */
    char comm[32], scomm[32], cmd[8192];
    read_proc_comm("/proc/self/comm", comm, sizeof(comm));
    read_proc_stat_comm("/proc/self/stat", scomm, sizeof(scomm));
    TEST_ASSERT(strcmp(comm, "test_proc_cred") == 0 && strcmp(scomm, "test_proc_cred") == 0);
    ssize_t cn = read_proc_cmdline("/proc/self/cmdline", cmd, sizeof(cmd));
    assert_cmdline_exact(cmd, cn, (const char *const *)argv, argc);

    /* Prepare helper links */
    (void)unlink("/tmp/child_proc");
    (void)unlink("/tmp/hop1_proc");
    (void)unlink("/tmp/hop2_proc");
    (void)unlink("/tmp/sym_guest");
    TEST_ASSERT(symlink("/usr/bin/test_proc_cred", "/tmp/child_proc") == 0);
    TEST_ASSERT(symlink("/usr/bin/test_proc_cred", "/tmp/hop1_proc") == 0);
    TEST_ASSERT(symlink("/usr/bin/test_proc_cred", "/tmp/hop2_proc") == 0);
    TEST_ASSERT(symlink("/usr/bin/test_proc_cred", "/tmp/sym_guest") == 0);

    /* 2. Post-execve child + parent inspecting /proc/<pid>/{comm,stat,cmdline} + COW check */
    int rp[2], gp[2];
    TEST_ASSERT(pipe(rp) == 0 && pipe(gp) == 0);
    char rfd_s[16], gfd_s[16];
    snprintf(rfd_s, sizeof(rfd_s), "%d", rp[1]);
    snprintf(gfd_s, sizeof(gfd_s), "%d", gp[0]);
    pid_t cp = fork();
    if (cp == 0) {
        close(rp[0]);
        close(gp[1]);
        char *ca[] = { "/tmp/child_proc", "--proc-child", rfd_s, gfd_s, "alpha", "beta", NULL };
        execv("/tmp/child_proc", ca);
        _exit(127);
    }
    TEST_ASSERT(cp > 0);
    close(rp[1]);
    close(gp[0]);
    char rch = 0;
    TEST_ASSERT(read(rp[0], &rch, 1) == 1 && rch == 'R');

    char ppath[64], ccomm[32], cscomm[32], ccmd[8192];
    snprintf(ppath, sizeof(ppath), "/proc/%d/comm", (int)cp);
    read_proc_comm(ppath, ccomm, sizeof(ccomm));
    snprintf(ppath, sizeof(ppath), "/proc/%d/stat", (int)cp);
    read_proc_stat_comm(ppath, cscomm, sizeof(cscomm));
    snprintf(ppath, sizeof(ppath), "/proc/%d/cmdline", (int)cp);
    ssize_t ccn = read_proc_cmdline(ppath, ccmd, sizeof(ccmd));
    TEST_ASSERT(strcmp(ccomm, "child_proc") == 0 && strcmp(cscomm, "child_proc") == 0);
    const char *cwant[] = { "/tmp/child_proc", "--proc-child", rfd_s, gfd_s, "alpha", "beta" };
    assert_cmdline_exact(ccmd, ccn, cwant, 6);

    /* Parent's own comm/cmdline must be unaffected (COW) */
    char pcomm2[32], pcmd2[8192];
    read_proc_comm("/proc/self/comm", pcomm2, sizeof(pcomm2));
    ssize_t pn2 = read_proc_cmdline("/proc/self/cmdline", pcmd2, sizeof(pcmd2));
    TEST_ASSERT(strcmp(pcomm2, comm) == 0 && pn2 == cn && memcmp(pcmd2, cmd, (size_t)cn) == 0);

    TEST_ASSERT(write(gp[1], "G", 1) == 1);
    close(rp[0]);
    close(gp[1]);
    int st = 0;
    TEST_ASSERT(waitpid(cp, &st, 0) == cp && WIFEXITED(st) && WEXITSTATUS(st) == 0);

    /* 3. Multi-hop execve chain (argv page survives repeated unmap_guest_memory) */
    cp = fork();
    if (cp == 0) {
        char *ha[] = { "/tmp/hop1_proc", "--proc-hop2", NULL };
        execv("/tmp/hop1_proc", ha);
        _exit(127);
    }
    TEST_ASSERT(cp > 0 && waitpid(cp, &st, 0) == cp && WIFEXITED(st) && WEXITSTATUS(st) == 0);

    /* 4. Symlink execution comm semantics */
    cp = fork();
    if (cp == 0) {
        char *sa[] = { "/tmp/sym_guest", "--proc-verify", "sym_guest", "symarg", NULL };
        execv("/tmp/sym_guest", sa);
        _exit(127);
    }
    TEST_ASSERT(cp > 0 && waitpid(cp, &st, 0) == cp && WIFEXITED(st) && WEXITSTATUS(st) == 0);

    /* 5. #! script sets comm to script basename (and 15-byte truncation for long names) */
    int sfd = open("/tmp/myscript.sh", O_CREAT | O_WRONLY | O_TRUNC, 0755);
    TEST_ASSERT(sfd >= 0);
    const char *sc1 = "#!/bin/test_proc_cred --proc-script\n";
    TEST_ASSERT(write(sfd, sc1, strlen(sc1)) == (ssize_t)strlen(sc1));
    close(sfd);
    cp = fork();
    if (cp == 0) {
        char *sa[] = { "/tmp/myscript.sh", "extra1", NULL };
        execv("/tmp/myscript.sh", sa);
        _exit(127);
    }
    TEST_ASSERT(cp > 0 && waitpid(cp, &st, 0) == cp && WIFEXITED(st) && WEXITSTATUS(st) == 0);

    sfd = open("/tmp/very_long_script_name_12345.sh", O_CREAT | O_WRONLY | O_TRUNC, 0755);
    TEST_ASSERT(sfd >= 0);
    const char *sc2 = "#!/bin/test_proc_cred --proc-script-long\n";
    TEST_ASSERT(write(sfd, sc2, strlen(sc2)) == (ssize_t)strlen(sc2));
    close(sfd);
    cp = fork();
    if (cp == 0) {
        char *sa[] = { "/tmp/very_long_script_name_12345.sh", NULL };
        execv("/tmp/very_long_script_name_12345.sh", sa);
        _exit(127);
    }
    TEST_ASSERT(cp > 0 && waitpid(cp, &st, 0) == cp && WIFEXITED(st) && WEXITSTATUS(st) == 0);

    /* 6. Failed execve (ENOENT, EACCES on non-exec 0644, ENOEXEC on exec non-ELF) must leave comm/cmdline untouched */
    char *fail1[] = { "/tmp/no_such_bin_xyz", "nope", NULL };
    TEST_ASSERT_ERRNO(execv("/tmp/no_such_bin_xyz", fail1), ENOENT);
    char *fail2[] = { "/etc/os-release", "nope", NULL };
    TEST_ASSERT_ERRNO(execv("/etc/os-release", fail2), EACCES);
    int bfd = open("/tmp/bad_exec_text", O_CREAT | O_WRONLY | O_TRUNC, 0755);
    TEST_ASSERT(bfd >= 0 && write(bfd, "not-an-elf\n", 11) == 11);
    close(bfd);
    char *fail3[] = { "/tmp/bad_exec_text", "nope", NULL };
    TEST_ASSERT_ERRNO(execv("/tmp/bad_exec_text", fail3), ENOEXEC);
    TEST_ASSERT(unlink("/tmp/bad_exec_text") == 0);
    read_proc_comm("/proc/self/comm", pcomm2, sizeof(pcomm2));
    read_proc_stat_comm("/proc/self/stat", cscomm, sizeof(cscomm));
    pn2 = read_proc_cmdline("/proc/self/cmdline", pcmd2, sizeof(pcmd2));
    TEST_ASSERT(strcmp(pcomm2, comm) == 0 && strcmp(cscomm, scomm) == 0);
    TEST_ASSERT(pn2 == cn && memcmp(pcmd2, cmd, (size_t)cn) == 0);

    /* 7. Long argv exceeding initial host argv span truncates cleanly without crashing */
    static char long_a[4097], long_b[4097], long_z[8193];
    memset(long_a, 'A', 4096); long_a[4096] = '\0';
    memset(long_b, 'B', 4096); long_b[4096] = '\0';
    memset(long_z, 'Z', 8192); long_z[8192] = '\0';
    cp = fork();
    if (cp == 0) {
        char *la[] = { "/tmp/child_proc", "--proc-long-argv", long_a, long_b, NULL };
        execv("/tmp/child_proc", la);
        _exit(127);
    }
    TEST_ASSERT(cp > 0 && waitpid(cp, &st, 0) == cp && WIFEXITED(st) && WEXITSTATUS(st) == 0);

    cp = fork();
    if (cp == 0) {
        char *la[] = { long_z, "--proc-long-argv0", NULL };
        execv("/tmp/child_proc", la);
        _exit(127);
    }
    TEST_ASSERT(cp > 0 && waitpid(cp, &st, 0) == cp && WIFEXITED(st) && WEXITSTATUS(st) == 0);

    /* 8. Worker-thread execve() (tid != pid) updates leader's /proc/self/comm and /proc/<pid>/stat */
    cp = fork();
    if (cp == 0) {
        static char *wa[] = { "/tmp/child_proc", "--proc-verify", "child_proc", "from-worker", NULL };
        pthread_t ew;
        TEST_ASSERT(pthread_create(&ew, NULL, exec_from_worker, wa) == 0);
        for (;;) pause();
    }
    TEST_ASSERT(cp > 0 && waitpid(cp, &st, 0) == cp && WIFEXITED(st) && WEXITSTATUS(st) == 0);

    /* 9. Empty argv ({ NULL }, argc == 0) clears /proc/self/cmdline safely */
    cp = fork();
    if (cp == 0) {
        char *ea[] = { NULL };
        execv("/tmp/child_proc", ea);
        _exit(127);
    }
    TEST_ASSERT(cp > 0 && waitpid(cp, &st, 0) == cp && WIFEXITED(st) && WEXITSTATUS(st) == 0);

    printf("PROC_IDENTITY_OK\n");
    return 0;
}

int main(int argc, char **argv) {
    if (argc == 0) {
        char comm[32], cmd[8192];
        read_proc_comm("/proc/self/comm", comm, sizeof(comm));
        TEST_ASSERT(strcmp(comm, "child_proc") == 0);
        ssize_t cn = read_proc_cmdline("/proc/self/cmdline", cmd, sizeof(cmd));
        TEST_ASSERT(cn >= 0);
        for (ssize_t i = 0; i < cn; i++) TEST_ASSERT(cmd[i] == '\0');
        return 0;
    }

    /* Act as /bin/echo when invoked via symlink/copy for binfmt tests */
    {
        const char *base = strrchr(argv[0], '/');
        base = base ? (base + 1) : argv[0];
        if (strcmp(base, "echo") == 0) {
            for (int i = 1; i < argc; i++) {
                printf("%s%s", i == 1 ? "" : " ", argv[i]);
            }
            printf("\n");
            return 0;
        }
    }

    if (argc >= 4 && strcmp(argv[1], "--emit-foreign") == 0) {
        write_synth_foreign_elf(argv[2], 1 /* ELFCLASS32 */, 3 /* EM_386 */);
        write_synth_foreign_elf(argv[3], 2 /* ELFCLASS64 */, 62 /* EM_X86_64 */);
        return 0;
    }

    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--print-args") == 0) {
            for (int j = 1; j < argc; j++) printf("%s%s", j == 1 ? "" : "|", argv[j]);
            printf("\n");
            return 0;
        }
    }

    if (argc >= 2 && strcmp(argv[1], "--uid") == 0) {
        if (argc >= 3 && strcmp(argv[2], "--check") == 0) {
            struct stat ust;
            int ufd = open("/etc/os-release", O_RDONLY);
            TEST_ASSERT(ufd >= 0 && fstat(ufd, &ust) == 0 && ust.st_uid == geteuid());
            close(ufd);
            TEST_ASSERT_ERRNO(chroot("/"), EPERM);
            /* No-op cred setters must succeed (Android Zygote seccomp traps setgid/setuid); escalation stays EPERM. */
            TEST_ASSERT(setgid(getgid()) == 0 && setuid(getuid()) == 0);
            TEST_ASSERT(setresgid((gid_t)-1, getgid(), (gid_t)-1) == 0 &&
                        setresuid((uid_t)-1, getuid(), (uid_t)-1) == 0);
            if (getuid() != 0) {
                TEST_ASSERT_ERRNO(setgid(0), EPERM);
                TEST_ASSERT_ERRNO(setuid(0), EPERM);
            }
#ifdef SYS_setfsuid
            {
                uid_t cur_u = getuid();
                uid_t other_u = (cur_u == 65534) ? 65533 : 65534;
                TEST_ASSERT(syscall(SYS_setfsuid, (uid_t)-1) == (long)cur_u);
                TEST_ASSERT(syscall(SYS_setfsuid, cur_u) == (long)cur_u);
                TEST_ASSERT(syscall(SYS_setfsuid, other_u) == (long)cur_u);
                TEST_ASSERT(syscall(SYS_setfsuid, (uid_t)-1) == (long)cur_u);
            }
#endif
#ifdef SYS_setfsgid
            {
                gid_t cur_g = getgid();
                gid_t other_g = (cur_g == 65534) ? 65533 : 65534;
                TEST_ASSERT(syscall(SYS_setfsgid, (gid_t)-1) == (long)cur_g);
                TEST_ASSERT(syscall(SYS_setfsgid, cur_g) == (long)cur_g);
                TEST_ASSERT(syscall(SYS_setfsgid, other_g) == (long)cur_g);
                TEST_ASSERT(syscall(SYS_setfsgid, (gid_t)-1) == (long)cur_g);
            }
#endif
            /* --no-fake-root execve checks: dir, 0644 file, 0645 (no u+x) -> EACCES; 0755 -> succeeds */
            {
                char *da[] = { "/tmp", NULL };
                TEST_ASSERT_ERRNO(execv("/tmp", da), EACCES);
                char *oa[] = { "/etc/os-release", NULL };
                TEST_ASSERT_ERRNO(execv("/etc/os-release", oa), EACCES);

                (void)unlink("/tmp/nfr_exec_copy");
                int src = open("/usr/bin/test_proc_cred", O_RDONLY);
                int dst = open("/tmp/nfr_exec_copy", O_CREAT | O_WRONLY | O_TRUNC, 0644);
                TEST_ASSERT(src >= 0 && dst >= 0);
                char cbuf[8192];
                ssize_t nr;
                while ((nr = read(src, cbuf, sizeof(cbuf))) > 0) {
                    ssize_t off = 0;
                    while (off < nr) {
                        ssize_t nw = write(dst, cbuf + off, (size_t)(nr - off));
                        TEST_ASSERT(nw > 0);
                        off += nw;
                    }
                }
                TEST_ASSERT(nr == 0);
                close(src);
                close(dst);

                char *ca[] = { "/tmp/nfr_exec_copy", "--exec-ok", NULL };
                TEST_ASSERT_ERRNO(execv("/tmp/nfr_exec_copy", ca), EACCES);
                if (getuid() != 0) {
                    /* Owner lacks u+x (0645 = rw-r--r-x): must fail EACCES under --no-fake-root */
                    TEST_ASSERT(chmod("/tmp/nfr_exec_copy", 0645) == 0);
                    TEST_ASSERT_ERRNO(execv("/tmp/nfr_exec_copy", ca), EACCES);
                }
                TEST_ASSERT(chmod("/tmp/nfr_exec_copy", 0755) == 0);
                pid_t np = fork();
                if (np == 0) {
                    execv("/tmp/nfr_exec_copy", ca);
                    _exit(127);
                }
                int nst = 0;
                TEST_ASSERT(np > 0 && waitpid(np, &nst, 0) == np &&
                            WIFEXITED(nst) && WEXITSTATUS(nst) == 44);
                TEST_ASSERT(unlink("/tmp/nfr_exec_copy") == 0);
            }
            /* Main PIE image stays below top-down mmap/shared libraries in /proc/self/maps. */
            void *probe = mmap(NULL, 4096, PROT_READ, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
            TEST_ASSERT(probe != MAP_FAILED && (uintptr_t)&main < (uintptr_t)probe);
            munmap(probe, 4096);
            /* Verify real chroot inside CLONE_NEWUSER resets virtual root when userns is available */
            pid_t up = fork();
            if (up == 0) {
                uid_t uid = getuid();
                gid_t gid = getgid();
                (void)mkdir("/tmp/empty_jail", 0755);
                if (unshare(CLONE_NEWUSER) == 0) {
                    /* Ubuntu 24.04 AppArmor (apparmor_restrict_unprivileged_userns=1) lets unshare()
                     * succeed but denies /proc/self/setgroups or chroot() with EACCES/EPERM. */
                    int sfd = open("/proc/self/setgroups", O_WRONLY);
                    if (sfd >= 0) {
                        TEST_ASSERT(write(sfd, "deny", 4) == 4);
                        close(sfd);
                        char map[64];
                        snprintf(map, sizeof(map), "%u %u 1\n", (unsigned)uid, (unsigned)uid);
                        write_file_str("/proc/self/uid_map", map);
                        snprintf(map, sizeof(map), "%u %u 1\n", (unsigned)gid, (unsigned)gid);
                        write_file_str("/proc/self/gid_map", map);
                        if (chroot("/tmp/empty_jail") == 0) {
                            TEST_ASSERT(chdir("/") == 0);
                            TEST_ASSERT_ERRNO(open("/etc/os-release", O_RDONLY), ENOENT);
                            TEST_ASSERT_ERRNO(open("/proc/self/status", O_RDONLY), ENOENT);
                        } else {
                            TEST_ASSERT(errno == EPERM || errno == EACCES);
                        }
                    } else {
                        TEST_ASSERT(errno == EACCES || errno == EPERM);
                    }
                }
                _exit(0);
            }
            int ust2 = 0;
            TEST_ASSERT(up > 0 && waitpid(up, &ust2, 0) == up &&
                        WIFEXITED(ust2) && WEXITSTATUS(ust2) == 0);
        }
        printf("UID=%u\n", (unsigned)geteuid());
        return 0;
    }

    if (argc >= 2 && strcmp(argv[1], "--user-env") == 0) {
        char cwd[256] = "";
        TEST_ASSERT(getcwd(cwd, sizeof(cwd)) != NULL);
        const char *h = getenv("HOME");
        const char *u = getenv("USER");
        const char *l = getenv("LOGNAME");
        printf("HOME=%s USER=%s LOGNAME=%s CWD=%s UID=%u\n",
               h ? h : "", u ? u : "", l ? l : "", cwd, (unsigned)geteuid());
        return 0;
    }

    if (argc >= 2 && strcmp(argv[1], "--auxv") == 0) {
        printf("hwcap=%lx hwcap2=%lx clktck=%lu\n",
               (unsigned long)getauxval(AT_HWCAP),
               (unsigned long)getauxval(AT_HWCAP2),
               (unsigned long)getauxval(AT_CLKTCK));
        return 0;
    }

    if (argc >= 2 && strcmp(argv[1], "--child") == 0) {
        char exe[256] = {0};
        ssize_t n = readlink("/proc/self/exe", exe, sizeof(exe) - 1);
        TEST_ASSERT(n > 0 && strcmp(exe, "/usr/bin/test_proc_cred") == 0);
        return 42;
    }

    if (argc >= 2 && strcmp(argv[1], "--execveat-memfd") == 0) {
        TEST_ASSERT(strcmp(argv[0], "memfd_guest") == 0);
        return 43;
    }

    if (argc >= 2 && strcmp(argv[1], "--exec-ok") == 0) {
        return 44;
    }

    if (argc >= 2 && strcmp(argv[1], "--big-args") == 0) {
        TEST_ASSERT(argc == 2002);
        for (int i = 0; i < 2000; i++) {
            char exp[32];
            snprintf(exp, sizeof(exp), "a%d", i);
            TEST_ASSERT(strcmp(argv[2 + i], exp) == 0);
            char ek[32], ev[32];
            snprintf(ek, sizeof(ek), "BIGE_%d", i);
            snprintf(ev, sizeof(ev), "val_%d", i);
            const char *got = getenv(ek);
            TEST_ASSERT(got != NULL && strcmp(got, ev) == 0);
        }
        return 0;
    }

    if (argc >= 6 && strcmp(argv[1], "--proc-child") == 0) {
        int rfd = atoi(argv[2]);
        int gfd = atoi(argv[3]);
        char comm[32], scomm[32], cmd[8192];
        read_proc_comm("/proc/self/comm", comm, sizeof(comm));
        read_proc_stat_comm("/proc/self/stat", scomm, sizeof(scomm));
        TEST_ASSERT(strcmp(comm, "child_proc") == 0 && strcmp(scomm, "child_proc") == 0);
        ssize_t cn = read_proc_cmdline("/proc/self/cmdline", cmd, sizeof(cmd));
        const char *want[] = { argv[0], argv[1], argv[2], argv[3], argv[4], argv[5] };
        assert_cmdline_exact(cmd, cn, want, 6);
        size_t pgsz = (size_t)sysconf(_SC_PAGESIZE);
        size_t sv = high_stack_vma_bytes();
        TEST_ASSERT(sv > 0 && sv <= (((size_t)cn / pgsz) + 2) * pgsz);
        TEST_ASSERT(write(rfd, "R", 1) == 1);
        char g = 0;
        TEST_ASSERT(read(gfd, &g, 1) == 1 && g == 'G');
        close(rfd);
        close(gfd);
        return 0;
    }

    if (argc >= 2 && strcmp(argv[1], "--proc-hop2") == 0) {
        char comm[32];
        read_proc_comm("/proc/self/comm", comm, sizeof(comm));
        TEST_ASSERT(strcmp(comm, "hop1_proc") == 0);
        char *a[] = { "/tmp/hop2_proc", "--proc-verify", "hop2_proc", "hop2arg", NULL };
        execv("/tmp/hop2_proc", a);
        _exit(127);
    }

    if (argc >= 3 && strcmp(argv[1], "--proc-verify") == 0) {
        char comm[32], tcomm[32], scomm[32], pstat[64], pscomm[32], cmd[8192];
        read_proc_comm("/proc/self/comm", comm, sizeof(comm));
        read_proc_comm("/proc/thread-self/comm", tcomm, sizeof(tcomm));
        read_proc_stat_comm("/proc/self/stat", scomm, sizeof(scomm));
        snprintf(pstat, sizeof(pstat), "/proc/%d/stat", (int)getpid());
        read_proc_stat_comm(pstat, pscomm, sizeof(pscomm));
        TEST_ASSERT(strcmp(comm, argv[2]) == 0 && strcmp(tcomm, argv[2]) == 0);
        TEST_ASSERT(strcmp(scomm, argv[2]) == 0 && strcmp(pscomm, argv[2]) == 0);
        ssize_t cn = read_proc_cmdline("/proc/thread-self/cmdline", cmd, sizeof(cmd));
        assert_cmdline_exact(cmd, cn, (const char *const *)argv, argc);
        if (getpid() == (pid_t)syscall(SYS_gettid)) {
            cn = read_proc_cmdline("/proc/self/cmdline", cmd, sizeof(cmd));
            assert_cmdline_exact(cmd, cn, (const char *const *)argv, argc);
        }
        return 0;
    }

    if (argc >= 2 && strcmp(argv[1], "--proc-script") == 0) {
        char comm[32], scomm[32], cmd[8192];
        read_proc_comm("/proc/self/comm", comm, sizeof(comm));
        read_proc_stat_comm("/proc/self/stat", scomm, sizeof(scomm));
        TEST_ASSERT(strcmp(comm, "myscript.sh") == 0 && strcmp(scomm, "myscript.sh") == 0);
        ssize_t cn = read_proc_cmdline("/proc/self/cmdline", cmd, sizeof(cmd));
        const char *want[] = { "/bin/test_proc_cred", "--proc-script", "/tmp/myscript.sh", "extra1" };
        assert_cmdline_exact(cmd, cn, want, 4);
        return 0;
    }

    if (argc >= 2 && strcmp(argv[1], "--proc-script-long") == 0) {
        char comm[32], scomm[32], cmd[8192];
        read_proc_comm("/proc/self/comm", comm, sizeof(comm));
        read_proc_stat_comm("/proc/self/stat", scomm, sizeof(scomm));
        TEST_ASSERT(strcmp(comm, "very_long_scrip") == 0 && strcmp(scomm, "very_long_scrip") == 0);
        ssize_t cn = read_proc_cmdline("/proc/self/cmdline", cmd, sizeof(cmd));
        TEST_ASSERT(cn > 0 && cmd[cn - 1] == '\0');
        TEST_ASSERT(strcmp(cmd, "/bin/test_proc_cred") == 0);
        return 0;
    }

    if (argc >= 2 && strcmp(argv[1], "--init-sc") == 0) {
        char comm[32], scomm[32], cmd[8192];
        read_proc_comm("/proc/self/comm", comm, sizeof(comm));
        read_proc_stat_comm("/proc/self/stat", scomm, sizeof(scomm));
        TEST_ASSERT(strcmp(comm, "init_script.sh") == 0 && strcmp(scomm, "init_script.sh") == 0);
        ssize_t cn = read_proc_cmdline("/proc/self/cmdline", cmd, sizeof(cmd));
        const char *want[] = { "/bin/test_proc_cred", "--init-sc", "/tmp/init_script.sh", "hello" };
        assert_cmdline_exact(cmd, cn, want, 4);
        printf("INIT_SCRIPT_OK\n");
        return 0;
    }

    if (argc >= 4 && strcmp(argv[1], "--proc-long-argv") == 0) {
        TEST_ASSERT(strlen(argv[2]) == 4096 && strlen(argv[3]) == 4096);
        TEST_ASSERT(argv[2][0] == 'A' && argv[2][4095] == 'A');
        TEST_ASSERT(argv[3][0] == 'B' && argv[3][4095] == 'B');
        char comm[32], cmd[16384];
        read_proc_comm("/proc/self/comm", comm, sizeof(comm));
        TEST_ASSERT(strcmp(comm, "child_proc") == 0);
        ssize_t cn = read_proc_cmdline("/proc/self/cmdline", cmd, sizeof(cmd));
        TEST_ASSERT(cn > 0 && cn < 8192 && cmd[cn - 1] == '\0');
        TEST_ASSERT(strcmp(cmd, "/tmp/child_proc") == 0);
        size_t off = strlen("/tmp/child_proc") + 1;
        if ((ssize_t)off < cn - 1) {
            size_t avail = (size_t)(cn - 1) - off;
            const char *a1 = "--proc-long-argv";
            size_t a1l = strlen(a1);
            if (avail <= a1l) {
                TEST_ASSERT(memcmp(cmd + off, a1, avail) == 0);
            } else {
                TEST_ASSERT(memcmp(cmd + off, a1, a1l + 1) == 0);
                size_t off2 = off + a1l + 1;
                for (size_t i = off2; i < (size_t)(cn - 1) && i < off2 + 4096; i++) {
                    TEST_ASSERT(cmd[i] == 'A');
                }
            }
        }
        return 0;
    }

    if (argc >= 2 && strcmp(argv[1], "--proc-long-argv0") == 0) {
        TEST_ASSERT(strlen(argv[0]) == 8192 && argv[0][0] == 'Z' && argv[0][8191] == 'Z');
        char comm[32], cmd[8192];
        read_proc_comm("/proc/self/comm", comm, sizeof(comm));
        TEST_ASSERT(strcmp(comm, "child_proc") == 0);
        ssize_t cn = read_proc_cmdline("/proc/self/cmdline", cmd, sizeof(cmd));
        TEST_ASSERT(cn > 0 && cn < 8192 && cmd[cn - 1] == '\0');
        for (ssize_t i = 0; i < cn - 1; i++) TEST_ASSERT(cmd[i] == 'Z');
        return 0;
    }

    if (argc >= 2 && strcmp(argv[1], "--proc-identity") == 0) {
        return run_proc_identity(argc, argv);
    }

    /* Default mode: fake-root creds, groups, posix_spawn, worker fork+exec, shebang, execveat, big args */
    TEST_ASSERT(geteuid() == 0 && getegid() == 0);
    {
        char comm[32], scomm[32], cmd[4096];
        read_proc_comm("/proc/self/comm", comm, sizeof(comm));
        read_proc_stat_comm("/proc/self/stat", scomm, sizeof(scomm));
        TEST_ASSERT(strcmp(comm, "test_proc_cred") == 0 && strcmp(scomm, "test_proc_cred") == 0);
        ssize_t cn = read_proc_cmdline("/proc/self/cmdline", cmd, sizeof(cmd));
        const char *want[] = { "/bin/test_proc_cred" };
        assert_cmdline_exact(cmd, cn, want, 1);
    }

    /* 1. Virtual supplementary groups, setfsuid/setfsgid, & permanent privilege drop (sshd permanently_set_uid) */
    gid_t grps[8] = {0};
    TEST_ASSERT(getgroups(8, grps) == 1 && grps[0] == 0);
    pid_t cpid = fork();
    if (cpid == 0) {
#ifdef SYS_setfsuid
        TEST_ASSERT(syscall(SYS_setfsuid, (uid_t)-1) == 0);
        TEST_ASSERT(syscall(SYS_setfsuid, (uid_t)1234) == 0);
        TEST_ASSERT(syscall(SYS_setfsuid, (uid_t)-1) == 1234);
        TEST_ASSERT(syscall(SYS_setfsuid, (uid_t)0) == 1234);
        TEST_ASSERT(syscall(SYS_setfsuid, (uid_t)-1) == 0);
#endif
#ifdef SYS_setfsgid
        TEST_ASSERT(syscall(SYS_setfsgid, (gid_t)-1) == 0);
        TEST_ASSERT(syscall(SYS_setfsgid, (gid_t)2345) == 0);
        TEST_ASSERT(syscall(SYS_setfsgid, (gid_t)-1) == 2345);
        TEST_ASSERT(syscall(SYS_setfsgid, (gid_t)0) == 2345);
        TEST_ASSERT(syscall(SYS_setfsgid, (gid_t)-1) == 0);
#endif
        gid_t g1 = 65534;
        TEST_ASSERT(setgroups(1, &g1) == 0);
        TEST_ASSERT(setresgid(65534, 65534, 65534) == 0);
        TEST_ASSERT(setresuid(65534, 65534, 65534) == 0);
        TEST_ASSERT(getuid() == 65534 && geteuid() == 65534 &&
                    getgid() == 65534 && getegid() == 65534);
        TEST_ASSERT_ERRNO(setgid(0), EPERM);
        TEST_ASSERT_ERRNO(setegid(0), EPERM);
        TEST_ASSERT_ERRNO(setuid(0), EPERM);
        TEST_ASSERT_ERRNO(seteuid(0), EPERM);
        TEST_ASSERT_ERRNO(setgroups(0, NULL), EPERM);
        TEST_ASSERT_ERRNO(chroot("/"), EPERM);
#ifdef SYS_setfsuid
        TEST_ASSERT(syscall(SYS_setfsuid, (uid_t)-1) == 65534);
        TEST_ASSERT(syscall(SYS_setfsuid, (uid_t)0) == 65534);
        TEST_ASSERT(syscall(SYS_setfsuid, (uid_t)-1) == 65534);
#endif
#ifdef SYS_setfsgid
        TEST_ASSERT(syscall(SYS_setfsgid, (gid_t)-1) == 65534);
        TEST_ASSERT(syscall(SYS_setfsgid, (gid_t)0) == 65534);
        TEST_ASSERT(syscall(SYS_setfsgid, (gid_t)-1) == 65534);
#endif
        _exit(0);
    }
    int cst = 0;
    TEST_ASSERT(cpid > 0 && waitpid(cpid, &cst, 0) == cpid &&
                WIFEXITED(cst) && WEXITSTATUS(cst) == 0);

    /* 2. posix_spawn (uses clone(CLONE_VM|CLONE_VFORK) in glibc) + execve */
    char *cargv[] = { "/bin/test_proc_cred", "--child", NULL };
    pid_t pid = -1;
    TEST_ASSERT(posix_spawn(&pid, "/bin/test_proc_cred", NULL, NULL, cargv, environ) == 0);
    int status = 0;
    TEST_ASSERT(waitpid(pid, &status, 0) == pid);
    TEST_ASSERT(WIFEXITED(status) && WEXITSTATUS(status) == 42);

    /* 3. fork()+execve() from inside a worker pthread (regression for rustc/go altstack reset) */
    pthread_t sp_th;
    void *sp_res = NULL;
    TEST_ASSERT(pthread_create(&sp_th, NULL, spawn_worker, NULL) == 0);
    TEST_ASSERT(pthread_join(sp_th, &sp_res) == 0 && (intptr_t)sp_res == 1);

    /* 4. Shebang script execution */
    int sfd = open("/tmp/run_shebang", O_CREAT | O_WRONLY | O_TRUNC, 0755);
    TEST_ASSERT(sfd >= 0);
    const char *script = "#!/bin/test_proc_cred --child\n";
    TEST_ASSERT(write(sfd, script, strlen(script)) == (ssize_t)strlen(script));
    close(sfd);
    char *sargv[] = { "/tmp/run_shebang", NULL };
    TEST_ASSERT(posix_spawn(&pid, "/tmp/run_shebang", NULL, NULL, sargv, environ) == 0);
    TEST_ASSERT(waitpid(pid, &status, 0) == pid);
    TEST_ASSERT(WIFEXITED(status) && WEXITSTATUS(status) == 42);

    /* 5. execveat(AT_EMPTY_PATH) (memfd + O_PATH + unlinked script) and AT_SYMLINK_NOFOLLOW */
    (void)unlink("/tmp/execat_sym");
    TEST_ASSERT(symlink("/usr/bin/test_proc_cred", "/tmp/execat_sym") == 0);
    char *ea_sym[] = { "/tmp/execat_sym", "--child", NULL };
    TEST_ASSERT_ERRNO(syscall(SYS_execveat, AT_FDCWD, "/tmp/execat_sym", ea_sym, environ,
                              AT_SYMLINK_NOFOLLOW), ELOOP);
    TEST_ASSERT_ERRNO(syscall(SYS_execveat, -1, "", ea_sym, environ, AT_EMPTY_PATH), EBADF);

    int st = 0;
    pid_t ep = fork();
    if (ep == 0) {
        char *ea_ok[] = { "/usr/bin/test_proc_cred", "--child", NULL };
        syscall(SYS_execveat, AT_FDCWD, "/usr/bin/test_proc_cred", ea_ok, environ, AT_SYMLINK_NOFOLLOW);
        _exit(127);
    }
    TEST_ASSERT(ep > 0 && waitpid(ep, &st, 0) == ep && WIFEXITED(st) && WEXITSTATUS(st) == 42);

    ep = fork();
    if (ep == 0) {
        int mfd = (int)syscall(SYS_memfd_create, "exec_test", 1U /* MFD_CLOEXEC */);
        TEST_ASSERT(mfd >= 0);
        int src = open("/usr/bin/test_proc_cred", O_RDONLY);
        TEST_ASSERT(src >= 0);
        char cbuf[8192];
        ssize_t nr;
        while ((nr = read(src, cbuf, sizeof(cbuf))) > 0) {
            ssize_t off = 0;
            while (off < nr) {
                ssize_t nw = write(mfd, cbuf + off, (size_t)(nr - off));
                TEST_ASSERT(nw > 0);
                off += nw;
            }
        }
        close(src);
        char *ma[] = { "memfd_guest", "--execveat-memfd", NULL };
        syscall(SYS_execveat, mfd, "", ma, environ, AT_EMPTY_PATH);
        _exit(127);
    }
    TEST_ASSERT(ep > 0 && waitpid(ep, &st, 0) == ep && WIFEXITED(st) && WEXITSTATUS(st) == 43);

    ep = fork();
    if (ep == 0) {
        int pfd = open("/usr/bin/test_proc_cred", O_PATH | O_CLOEXEC);
        TEST_ASSERT(pfd >= 0);
        char *pa[] = { "/usr/bin/test_proc_cred", "--child", NULL };
        syscall(SYS_execveat, pfd, "", pa, environ, AT_EMPTY_PATH);
        _exit(127);
    }
    TEST_ASSERT(ep > 0 && waitpid(ep, &st, 0) == ep && WIFEXITED(st) && WEXITSTATUS(st) == 42);

    /* O_PATH FIFO -> -EACCES immediately (no hang), O_PATH|O_NOFOLLOW symlink -> -ELOOP, NULL -> -EFAULT */
    (void)unlink("/tmp/execat_fifo");
    TEST_ASSERT(mkfifo("/tmp/execat_fifo", 0600) == 0);
    int fifo_fd = open("/tmp/execat_fifo", O_PATH | O_CLOEXEC);
    TEST_ASSERT(fifo_fd >= 0);
    TEST_ASSERT_ERRNO(syscall(SYS_execveat, fifo_fd, "", ea_sym, environ, AT_EMPTY_PATH), EACCES);
    close(fifo_fd);
    unlink("/tmp/execat_fifo");

    int sym_opath = open("/tmp/execat_sym", O_PATH | O_NOFOLLOW | O_CLOEXEC);
    TEST_ASSERT(sym_opath >= 0);
    TEST_ASSERT_ERRNO(syscall(SYS_execveat, sym_opath, "", ea_sym, environ, AT_EMPTY_PATH), ELOOP);
    close(sym_opath);

    int reg_opath = open("/usr/bin/test_proc_cred", O_PATH | O_CLOEXEC);
    TEST_ASSERT(reg_opath >= 0);
    TEST_ASSERT_ERRNO(syscall(SYS_execveat, reg_opath, NULL, ea_sym, environ, AT_EMPTY_PATH), EFAULT);
    close(reg_opath);

    ep = fork();
    if (ep == 0) {
        int usfd = open("/tmp/unlinked_exec_script.sh", O_RDWR | O_CREAT | O_TRUNC, 0755);
        TEST_ASSERT(usfd >= 0);
        const char *sc_txt = "#!/bin/test_proc_cred --child\n";
        TEST_ASSERT(write(usfd, sc_txt, strlen(sc_txt)) == (ssize_t)strlen(sc_txt));
        TEST_ASSERT(unlink("/tmp/unlinked_exec_script.sh") == 0);
        char *ua[] = { "unlinked_sc", NULL };
        syscall(SYS_execveat, usfd, "", ua, environ, AT_EMPTY_PATH);
        _exit(127);
    }
    TEST_ASSERT(ep > 0 && waitpid(ep, &st, 0) == ep && WIFEXITED(st) && WEXITSTATUS(st) == 42);

    /* 6. argv/envp with 2,000 arguments + 2,000 env vars & E2BIG above 16384 */
    ep = fork();
    if (ep == 0) {
        char **bargv = malloc(2003 * sizeof(char *));
        char **benvp = malloc(2002 * sizeof(char *));
        TEST_ASSERT(bargv && benvp);
        bargv[0] = "/bin/test_proc_cred";
        bargv[1] = "--big-args";
        for (int i = 0; i < 2000; i++) {
            bargv[2 + i] = malloc(16);
            snprintf(bargv[2 + i], 16, "a%d", i);
            benvp[i] = malloc(32);
            snprintf(benvp[i], 32, "BIGE_%d=val_%d", i, i);
        }
        bargv[2002] = NULL;
        benvp[2000] = "PATH=/usr/bin";
        benvp[2001] = NULL;
        execve("/bin/test_proc_cred", bargv, benvp);
        _exit(127);
    }
    TEST_ASSERT(ep > 0 && waitpid(ep, &st, 0) == ep && WIFEXITED(st) && WEXITSTATUS(st) == 0);
    {
        char **too_many = malloc(16387 * sizeof(char *));
        TEST_ASSERT(too_many != NULL);
        too_many[0] = "/bin/test_proc_cred";
        for (int i = 1; i <= 16385; i++) too_many[i] = "x";
        too_many[16386] = NULL;
        TEST_ASSERT_ERRNO(execve("/bin/test_proc_cred", too_many, environ), E2BIG);
        free(too_many);
    }

    /* 7. execve/execveat S_ISDIR, !S_ISREG, X_OK, and #! interpreter permission checks under --fake-root */
    {
        char *da[] = { "/tmp", NULL };
        TEST_ASSERT_ERRNO(execve("/tmp", da, environ), EACCES);
        int tmp_dfd = open("/tmp", O_RDONLY | O_DIRECTORY);
        TEST_ASSERT(tmp_dfd >= 0);
        TEST_ASSERT_ERRNO(syscall(SYS_execveat, tmp_dfd, "", da, environ, AT_EMPTY_PATH), EACCES);
        close(tmp_dfd);

        /* Direct execve on FIFO must return EACCES immediately without blocking */
        (void)unlink("/tmp/exec_direct_fifo");
        TEST_ASSERT(mkfifo("/tmp/exec_direct_fifo", 0755) == 0);
        char *fa[] = { "/tmp/exec_direct_fifo", NULL };
        TEST_ASSERT_ERRNO(execve("/tmp/exec_direct_fifo", fa, environ), EACCES);
        TEST_ASSERT(unlink("/tmp/exec_direct_fifo") == 0);

        /* Non-executable 0644 regular ELF & 0644 #! script -> EACCES; 0645 (any exec bit) succeeds as fake-root */
        (void)unlink("/tmp/fr_perm_elf");
        int src = open("/usr/bin/test_proc_cred", O_RDONLY);
        int dst = open("/tmp/fr_perm_elf", O_CREAT | O_WRONLY | O_TRUNC, 0644);
        TEST_ASSERT(src >= 0 && dst >= 0);
        char cbuf[8192];
        ssize_t nr;
        while ((nr = read(src, cbuf, sizeof(cbuf))) > 0) {
            ssize_t off = 0;
            while (off < nr) {
                ssize_t nw = write(dst, cbuf + off, (size_t)(nr - off));
                TEST_ASSERT(nw > 0);
                off += nw;
            }
        }
        TEST_ASSERT(nr == 0);
        close(src);
        close(dst);

        char *pa[] = { "/tmp/fr_perm_elf", "--exec-ok", NULL };
        TEST_ASSERT_ERRNO(execve("/tmp/fr_perm_elf", pa, environ), EACCES);
        int p0644 = open("/tmp/fr_perm_elf", O_RDONLY);
        TEST_ASSERT(p0644 >= 0);
        TEST_ASSERT_ERRNO(syscall(SYS_execveat, p0644, "", pa, environ, AT_EMPTY_PATH), EACCES);
        close(p0644);

        /* 0644 #! script -> EACCES */
        int scf = open("/tmp/fr_noexec_sc.sh", O_CREAT | O_WRONLY | O_TRUNC, 0644);
        TEST_ASSERT(scf >= 0 && write(scf, "#!/bin/test_proc_cred --child\n", 30) == 30);
        close(scf);
        char *sca[] = { "/tmp/fr_noexec_sc.sh", NULL };
        TEST_ASSERT_ERRNO(execve("/tmp/fr_noexec_sc.sh", sca, environ), EACCES);
        TEST_ASSERT(unlink("/tmp/fr_noexec_sc.sh") == 0);

        /* 0755 #! script pointing to 0644 interpreter -> EACCES; pointing to directory -> EACCES */
        scf = open("/tmp/fr_bad_interp.sh", O_CREAT | O_WRONLY | O_TRUNC, 0755);
        TEST_ASSERT(scf >= 0 && write(scf, "#!/tmp/fr_perm_elf --child\n", 27) == 27);
        close(scf);
        char *bia[] = { "/tmp/fr_bad_interp.sh", NULL };
        TEST_ASSERT_ERRNO(execve("/tmp/fr_bad_interp.sh", bia, environ), EACCES);
        TEST_ASSERT(unlink("/tmp/fr_bad_interp.sh") == 0);

        scf = open("/tmp/fr_dir_interp.sh", O_CREAT | O_WRONLY | O_TRUNC, 0755);
        TEST_ASSERT(scf >= 0 && write(scf, "#!/tmp\n", 7) == 7);
        close(scf);
        char *dia[] = { "/tmp/fr_dir_interp.sh", NULL };
        TEST_ASSERT_ERRNO(execve("/tmp/fr_dir_interp.sh", dia, environ), EACCES);
        TEST_ASSERT(unlink("/tmp/fr_dir_interp.sh") == 0);

        /* 0755 non-ELF text -> ENOEXEC (proves X_OK passes and ELF probe runs) */
        scf = open("/tmp/fr_not_elf", O_CREAT | O_WRONLY | O_TRUNC, 0755);
        TEST_ASSERT(scf >= 0 && write(scf, "plain text\n", 11) == 11);
        close(scf);
        char *nea[] = { "/tmp/fr_not_elf", NULL };
        TEST_ASSERT_ERRNO(execve("/tmp/fr_not_elf", nea, environ), ENOEXEC);
        TEST_ASSERT(unlink("/tmp/fr_not_elf") == 0);

        /* memfd with fchmod(0644) -> EACCES on execveat(AT_EMPTY_PATH) */
        int mfd = (int)syscall(SYS_memfd_create, "noexec_mfd", 1U /* MFD_CLOEXEC */);
        TEST_ASSERT(mfd >= 0);
        TEST_ASSERT(write(mfd, "#!/bin/test_proc_cred --child\n", 30) == 30);
        TEST_ASSERT(fchmod(mfd, 0644) == 0);
        TEST_ASSERT_ERRNO(syscall(SYS_execveat, mfd, "", pa, environ, AT_EMPTY_PATH), EACCES);
        close(mfd);

        /* Fake-root root (euid=0) honors POSIX CAP_DAC_OVERRIDE: 0645 (any exec bit set) succeeds */
        TEST_ASSERT(chmod("/tmp/fr_perm_elf", 0645) == 0);
        ep = fork();
        if (ep == 0) {
            execve("/tmp/fr_perm_elf", pa, environ);
            _exit(127);
        }
        TEST_ASSERT(ep > 0 && waitpid(ep, &st, 0) == ep && WIFEXITED(st) && WEXITSTATUS(st) == 44);
        TEST_ASSERT(unlink("/tmp/fr_perm_elf") == 0);
    }

    printf("PROC_CRED_OK\n");
    return 0;
}
