/*
 * seccomp-probe: verify the battle-runner custom seccomp profile
 * (battle-service/seccomp/battle-runner.json) is actually in effect.
 *
 * /proc/self/status only says *a* filter is attached (Seccomp: 2);
 * it cannot distinguish the custom profile from Docker's default.
 * This probe tries syscalls the custom profile denies but Docker's
 * default profile allows (ptrace/process_vm_readv on kernel >= 4.8,
 * memfd_create, execveat). Exit 0 iff every one fails with EPERM,
 * i.e. the custom profile (or something at least as strict for
 * these calls) is enforced. Exit 2 otherwise. The supervisor runs
 * it at startup; seccomp filters are inherited across fork/exec and
 * cannot be removed, so a pass in the supervisor proves the
 * sandbox JVM children run under the same denials.
 *
 * Every probe is harmless if allowed: process_vm_readv reads this
 * process's own memory, memfd_create's fd is closed immediately,
 * execveat targets a nonexistent path (ENOENT if allowed).
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/ptrace.h>
#include <sys/syscall.h>
#include <sys/uio.h>
#include <unistd.h>

static int failures = 0;

static void report(const char *name, long result, int err) {
    if (result == -1 && err == EPERM) {
        printf("seccomp-probe %s=denied\n", name);
    } else {
        printf("seccomp-probe %s=NOT-denied result=%ld errno=%d (%s)\n",
               name, result, err, strerror(err));
        failures++;
    }
}

int main(void) {
    /* process_vm_readv on self. */
    char buf[8] = {0};
    struct iovec local = {buf, sizeof(buf)};
    struct iovec remote = {buf, sizeof(buf)};
    errno = 0;
    long r = syscall(SYS_process_vm_readv, getpid(), &local, 1,
                     &remote, 1, 0);
    report("process_vm_readv", r, errno);

    /* ptrace(PTRACE_TRACEME): allowed would return 0. Only reached
     * as a distinct check; if allowed this process becomes traced
     * by its parent but never execs, so it still exits normally. */
    errno = 0;
    r = ptrace(PTRACE_TRACEME, 0, NULL, NULL);
    report("ptrace", r, errno);

    /* memfd_create (fileless-exec staging with execveat). */
    errno = 0;
    r = syscall(SYS_memfd_create, "seccomp-probe", MFD_CLOEXEC);
    int saved = errno;
    if (r >= 0) {
        close((int)r);
    }
    report("memfd_create", r >= 0 ? 0 : -1, saved);

    /* execveat on a nonexistent path: ENOENT if allowed. */
    char *const argv[] = {(char *)"seccomp-probe-nonexistent", NULL};
    char *const envp[] = {NULL};
    errno = 0;
    r = syscall(SYS_execveat, AT_FDCWD,
                "/nonexistent/seccomp-probe", argv, envp, 0);
    report("execveat", r, errno);

    if (failures == 0) {
        printf("seccomp-probe custom-profile=verified\n");
        return 0;
    }
    printf("seccomp-probe custom-profile=NOT-verified failures=%d\n",
           failures);
    return 2;
}
