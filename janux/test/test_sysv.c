#define _GNU_SOURCE
#include "harness.h"

#include <signal.h>
#include <sys/ipc.h>
#include <sys/sem.h>
#include <sys/shm.h>
#include <sys/wait.h>

static int run_sysv_v1_upgrade(void) {
    /* Non-creating IPC syscalls on undersized v1 .sysv/state must return ENOENT/EINVAL, never EIO */
    TEST_ASSERT_ERRNO(shmget(0x13572468, 4096, 0), ENOENT);
    struct shmid_ds ds;
    TEST_ASSERT_ERRNO(shmctl(4096, IPC_STAT, &ds), EINVAL);
    /* Creating syscall upgrades .sysv/state cleanly to v2 */
    int sid = shmget(IPC_PRIVATE, 4096, IPC_CREAT | 0600);
    TEST_ASSERT(sid >= 0);
    TEST_ASSERT(shmctl(sid, IPC_RMID, NULL) == 0);
    printf("SYSV_V1_UPGRADE_OK\n");
    return 0;
}

int main(int argc, char **argv) {
    if (argc >= 2 && strcmp(argv[1], "--exec-noop") == 0) {
        return 0;
    }
    if (argc >= 2 && strcmp(argv[1], "--sysv-v1-upgrade") == 0) {
        return run_sysv_v1_upgrade();
    }

    /* 1. SysV SHM: cross-process sharing, SHM_DEST attach (XShm), sysv_on_exec detach */
    key_t sk = 0x123456;
    TEST_ASSERT_ERRNO(shmget(sk, 4096, 0600), ENOENT);
    int shmid = shmget(sk, 100, IPC_CREAT | IPC_EXCL | 0600);
    TEST_ASSERT(shmid >= 0);
    TEST_ASSERT_ERRNO(shmget(sk, 100, IPC_CREAT | IPC_EXCL | 0600), EEXIST);
    TEST_ASSERT(shmget(sk, 0, 0600) == shmid);

    char *sm = shmat(shmid, NULL, 0);
    TEST_ASSERT(sm != (void *)-1);
    strcpy(sm, "sysv-ok");
    struct shmid_ds sds;
    TEST_ASSERT(shmctl(shmid, IPC_STAT, &sds) == 0 && sds.shm_segsz == 100 && sds.shm_nattch == 1);

    /* Mark IPC_RMID while attached; another process must still be able to shmat (XShm pattern) */
    TEST_ASSERT(shmctl(shmid, IPC_RMID, NULL) == 0);
    TEST_ASSERT_ERRNO(shmget(sk, 0, 0600), ENOENT);

    pid_t sp = fork();
    if (sp == 0) {
        char *cm = shmat(shmid, NULL, SHM_RDONLY);
        TEST_ASSERT(cm != (void *)-1 && strcmp(cm, "sysv-ok") == 0);
        struct shmid_ds cds;
        TEST_ASSERT(shmctl(shmid, IPC_STAT, &cds) == 0 && cds.shm_nattch == 2);
        TEST_ASSERT(shmdt(cm) == 0);
        _exit(0);
    }
    int sst = 0;
    TEST_ASSERT(sp > 0 && waitpid(sp, &sst, 0) == sp && WIFEXITED(sst) && WEXITSTATUS(sst) == 0);
    TEST_ASSERT(shmctl(shmid, IPC_STAT, &sds) == 0 && sds.shm_nattch == 1);

    /* Attach in child and execve() to verify sysv_on_exec detaches accounting */
    pid_t ep = fork();
    if (ep == 0) {
        char *em = shmat(shmid, NULL, 0);
        TEST_ASSERT(em != (void *)-1);
        char *a[] = { "/bin/test_sysv", "--exec-noop", NULL };
        execv("/bin/test_sysv", a);
        _exit(127);
    }
    TEST_ASSERT(ep > 0 && waitpid(ep, &sst, 0) == ep && WIFEXITED(sst) && WEXITSTATUS(sst) == 0);
    TEST_ASSERT(shmctl(shmid, IPC_STAT, &sds) == 0 && sds.shm_nattch == 1);
    TEST_ASSERT(shmdt(sm) == 0);
    TEST_ASSERT_ERRNO(shmctl(shmid, IPC_STAT, &sds), EINVAL);

    /* 2. SysV SEM: SETALL/GETALL, IPC_NOWAIT, semtimedop timeout, cross-process wake, SEM_UNDO on SIGKILL, EIDRM */
    int semid = semget(IPC_PRIVATE, 2, IPC_CREAT | 0600);
    TEST_ASSERT(semid >= 0);
    unsigned short initv[2] = { 1, 0 }, gotv[2] = { 0, 0 };
    union {
        int val;
        struct semid_ds *buf;
        unsigned short *array;
    } su;
    su.array = initv;
    TEST_ASSERT(semctl(semid, 0, SETALL, su) == 0);
    su.array = gotv;
    TEST_ASSERT(semctl(semid, 0, GETALL, su) == 0 && gotv[0] == 1 && gotv[1] == 0);
    struct semid_ds semds;
    su.buf = &semds;
    TEST_ASSERT(semctl(semid, 0, IPC_STAT, su) == 0 && semds.sem_nsems == 2);

    struct sembuf dec_nowait = { 1, -1, IPC_NOWAIT };
    TEST_ASSERT_ERRNO(semop(semid, &dec_nowait, 1), EAGAIN);
    struct sembuf dec_wait = { 1, -1, 0 };
    struct timespec short_to = { 0, 30000000L };
    TEST_ASSERT_ERRNO(semtimedop(semid, &dec_wait, 1, &short_to), EAGAIN);

    /* Cross-process wake via semop */
    pid_t wp = fork();
    if (wp == 0) {
        struct timespec sl = { 0, 20000000L };
        nanosleep(&sl, NULL);
        struct sembuf inc = { 1, 1, 0 };
        TEST_ASSERT(semop(semid, &inc, 1) == 0);
        _exit(0);
    }
    TEST_ASSERT(wp > 0 && semop(semid, &dec_wait, 1) == 0);
    TEST_ASSERT(waitpid(wp, &sst, 0) == wp && WIFEXITED(sst) && WEXITSTATUS(sst) == 0);

    /* SEM_UNDO recovery after SIGKILL */
    pid_t kp = fork();
    if (kp == 0) {
        struct sembuf lock_undo = { 0, -1, SEM_UNDO };
        struct sembuf ready = { 1, 1, 0 };
        TEST_ASSERT(semop(semid, &lock_undo, 1) == 0);
        TEST_ASSERT(semop(semid, &ready, 1) == 0);
        for (;;) pause();
    }
    TEST_ASSERT(kp > 0 && semop(semid, &dec_wait, 1) == 0);
    TEST_ASSERT(semctl(semid, 0, GETVAL) == 0);
    TEST_ASSERT(kill(kp, SIGKILL) == 0);
    TEST_ASSERT(waitpid(kp, &sst, 0) == kp);
    struct sembuf lock0 = { 0, -1, 0 };
    struct timespec undo_to = { 1, 0 };
    TEST_ASSERT(semtimedop(semid, &lock0, 1, &undo_to) == 0);

    /* IPC_RMID wakes blocked waiter with EIDRM */
    pid_t rp = fork();
    if (rp == 0) {
        struct sembuf w0 = { 0, -1, 0 };
        int rc = semop(semid, &w0, 1);
        _exit((rc == -1 && errno == EIDRM) ? 0 : 1);
    }
    struct timespec sl2 = { 0, 25000000L };
    nanosleep(&sl2, NULL);
    TEST_ASSERT(semctl(semid, 0, IPC_RMID) == 0);
    TEST_ASSERT(rp > 0 && waitpid(rp, &sst, 0) == rp && WIFEXITED(sst) && WEXITSTATUS(sst) == 0);

    /* 3. >150 simultaneous segments + 1024-slot dead-creator IPC_PRIVATE orphan reclamation */
    {
        int ids[160];
        void *ptrs[160];
        for (int i = 0; i < 160; i++) {
            ids[i] = shmget(IPC_PRIVATE, 4096, IPC_CREAT | 0600);
            TEST_ASSERT(ids[i] >= 0);
            ptrs[i] = shmat(ids[i], NULL, 0);
            TEST_ASSERT(ptrs[i] != (void *)-1);
            ((int *)ptrs[i])[0] = i + 1000;
        }
        for (int i = 0; i < 160; i++) {
            TEST_ASSERT(((int *)ptrs[i])[0] == i + 1000);
            TEST_ASSERT(shmdt(ptrs[i]) == 0);
            TEST_ASSERT(shmctl(ids[i], IPC_RMID, NULL) == 0);
        }

        int pfd[2];
        TEST_ASSERT(pipe(pfd) == 0);
        pid_t op = fork();
        if (op == 0) {
            close(pfd[0]);
            int out_ids[7]; /* 5 unattached IPC_PRIVATE + 1 to-be-attached IPC_PRIVATE + 1 named */
            for (int i = 0; i < 6; i++) {
                out_ids[i] = shmget(IPC_PRIVATE, 4096, IPC_CREAT | 0600);
                TEST_ASSERT(out_ids[i] >= 0);
            }
            out_ids[6] = shmget(0x55AA1234, 4096, IPC_CREAT | IPC_EXCL | 0600);
            TEST_ASSERT(out_ids[6] >= 0);
            TEST_ASSERT(write(pfd[1], out_ids, sizeof(out_ids)) == (ssize_t)sizeof(out_ids));
            close(pfd[1]);
            _exit(0);
        }
        TEST_ASSERT(op > 0);
        close(pfd[1]);
        int oids[7] = {0};
        TEST_ASSERT(read(pfd[0], oids, sizeof(oids)) == (ssize_t)sizeof(oids));
        close(pfd[0]);
        int st = 0;
        TEST_ASSERT(waitpid(op, &st, 0) == op && WIFEXITED(st) && WEXITSTATUS(st) == 0);

        /* Attach oids[5] BEFORE triggering reclamation so it has nattch==1 */
        void *held = shmat(oids[5], NULL, 0);
        TEST_ASSERT(held != (void *)-1);

        /* P1-8: When free slots exist, shmget MUST NOT eagerly destroy unattached IPC_PRIVATE segments */
        int probe = shmget(IPC_PRIVATE, 4096, IPC_CREAT | 0600);
        TEST_ASSERT(probe >= 0);
        TEST_ASSERT(shmctl(probe, IPC_RMID, NULL) == 0);
        for (int i = 0; i < 5; i++) {
            TEST_ASSERT(shmctl(oids[i], IPC_STAT, &sds) == 0);
        }

        /* Fill remaining slots up to IPC_MAX_SHM (1024), then trigger full-table orphan reclamation */
        int fillers[1024];
        int nfill = 0;
        for (int i = 0; i < 1017; i++) {
            int fid = shmget(IPC_PRIVATE, 4096, IPC_CREAT | 0600);
            TEST_ASSERT(fid >= 0);
            fillers[nfill++] = fid;
        }
        /* Table is full (7 from child + 1017 live fillers = 1024); next shmget reclaims oids[0..4] */
        probe = shmget(IPC_PRIVATE, 4096, IPC_CREAT | 0600);
        TEST_ASSERT(probe >= 0);
        fillers[nfill++] = probe;

        for (int i = 0; i < 5; i++) {
            TEST_ASSERT_ERRNO(shmctl(oids[i], IPC_STAT, &sds), EINVAL);
        }
        /* Attached IPC_PRIVATE (oids[5]) and named segment (oids[6]) must NOT be reclaimed */
        TEST_ASSERT(shmctl(oids[5], IPC_STAT, &sds) == 0 && sds.shm_nattch == 1);
        TEST_ASSERT(shmctl(oids[6], IPC_STAT, &sds) == 0);

        /* Detach oids[5], fill the 4 remaining free slots, then next shmget reclaims oids[5] while named oids[6] survives */
        TEST_ASSERT(shmdt(held) == 0);
        for (int i = 0; i < 4; i++) {
            int fid = shmget(IPC_PRIVATE, 4096, IPC_CREAT | 0600);
            TEST_ASSERT(fid >= 0);
            fillers[nfill++] = fid;
        }
        probe = shmget(IPC_PRIVATE, 4096, IPC_CREAT | 0600);
        TEST_ASSERT(probe >= 0);
        fillers[nfill++] = probe;
        TEST_ASSERT_ERRNO(shmctl(oids[5], IPC_STAT, &sds), EINVAL);
        TEST_ASSERT(shmctl(oids[6], IPC_STAT, &sds) == 0);

        for (int i = 0; i < nfill; i++) TEST_ASSERT(shmctl(fillers[i], IPC_RMID, NULL) == 0);
        TEST_ASSERT(shmctl(oids[6], IPC_RMID, NULL) == 0);
    }

    printf("SYSV_OK\n");
    return 0;
}
