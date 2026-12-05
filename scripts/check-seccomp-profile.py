#!/usr/bin/env python3
"""Validate the battle-runner custom seccomp profile.

The profile (battle-service/seccomp/battle-runner.json) is Docker's
default allowlist trimmed for the battle-runner container
(supervisor JVM + per-battle sandbox JVMs + entrypoint iptables).
This check guards the properties the sandbox design relies on, so
an edit cannot silently re-allow a denied syscall family or drop a
syscall the JVM/supervisor needs (which would surface as EPERM at
runtime). Run in CI (python-tests job); no dependencies.
"""
import json
import pathlib
import sys

PROFILE = (pathlib.Path(__file__).resolve().parent.parent
           / "battle-service" / "seccomp" / "battle-runner.json")

# Syscalls that must never be allowed, in any rule (cap-gated rules
# included: Docker resolves cap gates from the container cap set at
# creation, so a cap-gated allow would apply to sandbox children
# too if that cap is ever added to the runner).
DENIED = {
    # Tracing / cross-process memory (Docker default allows these
    # on kernel >= 4.8; the probe verifies their denial).
    "ptrace", "process_vm_readv", "process_vm_writev",
    "pidfd_getfd", "process_madvise", "kcmp",
    # Fileless exec staging (memfd + execveat bypasses noexec tmpfs).
    "memfd_create", "memfd_secret", "execveat",
    # Kernel attack surface with no runner use.
    "bpf", "perf_event_open", "userfaultfd", "io_uring_setup",
    "io_uring_enter", "io_uring_register", "keyctl", "add_key",
    "request_key", "mount", "umount", "umount2", "pivot_root",
    "open_tree", "move_mount", "fsopen", "fsconfig", "fsmount",
    "fspick", "mount_setattr", "chroot", "reboot", "kexec_load",
    "kexec_file_load", "init_module", "finit_module",
    "delete_module", "acct", "quotactl", "quotactl_fd", "syslog",
    "iopl", "ioperm", "settimeofday", "stime", "clock_settime",
    "clock_settime64", "adjtimex", "clock_adjtime",
    "clock_adjtime64", "vhangup", "open_by_handle_at",
    "name_to_handle_at", "fanotify_init", "fanotify_mark",
    "lookup_dcookie", "sethostname", "setdomainname",
    # Cross-battle persistence / covert channels.
    "mq_open", "mq_unlink", "mq_timedsend", "mq_timedreceive",
    "msgget", "msgsnd", "msgrcv", "msgctl", "semget", "semop",
    "semctl", "shmget", "shmat", "shmdt", "shmctl",
    # Device nodes, kernel AIO, misc unneeded surface.
    "mknod", "mknodat", "io_setup", "io_submit", "io_cancel",
    "io_destroy", "io_getevents", "pidfd_open", "pidfd_send_signal",
    "pkey_alloc", "pkey_free", "pkey_mprotect", "modify_ldt",
    "listmount", "statmount",
}

# Syscalls the supervisor/sandbox JVMs, setpriv/unshare/prlimit/
# setsid chain, and entrypoint iptables need. Losing one breaks
# battles or startup with EPERM; smoke would catch it late, this
# catches it at edit time.
REQUIRED = {
    "execve", "clone", "fork", "vfork", "wait4", "exit_group",
    "openat", "read", "write", "close", "mmap", "mprotect",
    "munmap", "brk", "futex", "rt_sigaction", "rt_sigprocmask",
    "socket", "connect", "bind", "listen", "accept4", "sendto",
    "recvfrom", "setsockopt", "getsockopt", "getrandom",
    "clock_gettime", "nanosleep", "epoll_create1", "epoll_ctl",
    "epoll_pwait", "pipe2", "dup2", "fcntl", "ioctl", "prctl",
    "capget", "capset", "setuid", "setgid", "setgroups",
    "setresuid", "setresgid", "prlimit64", "setsid", "setpgid",
    "kill", "tgkill", "getpid", "getuid", "statx", "newfstatat",
    "readlink", "getdents64", "lseek", "fsync", "fdatasync",
    "renameat2", "unlinkat", "mkdirat", "sched_getaffinity",
    "sched_yield", "gettid", "set_tid_address", "set_robust_list",
    "rseq", "membarrier", "arch_prctl", "seccomp",
    "landlock_create_ruleset", "landlock_add_rule",
    "landlock_restrict_self",
}

# socket() address families allowed: AF_UNSPEC/AF_UNIX/AF_INET via
# the <3 rule, AF_INET6 (10), AF_NETLINK (16, iptables). Anything
# else (AF_PACKET 17, AF_BLUETOOTH 31, ...) must stay denied.
ALLOWED_SOCKET_FAMILIES = {3, 10, 16}  # rule values, see profile


def main() -> int:
    profile = json.loads(PROFILE.read_text())
    errors = []
    if profile.get("defaultAction") != "SCMP_ACT_ERRNO":
        errors.append("defaultAction must be SCMP_ACT_ERRNO "
                      "(allowlist, deny by default)")
    if profile.get("defaultErrnoRet") != 1:
        errors.append("defaultErrnoRet must be 1 (EPERM)")

    allowed = set()
    for rule in profile.get("syscalls", []):
        names = set(rule.get("names", []))
        if rule.get("action") == "SCMP_ACT_ALLOW":
            allowed |= names
            bad = names & DENIED
            if bad:
                errors.append(f"denied syscalls allowed: {sorted(bad)}")
            if "socket" in names:
                for arg in rule.get("args", []):
                    if arg.get("value") not in ALLOWED_SOCKET_FAMILIES:
                        errors.append(
                            "socket family rule value "
                            f"{arg.get('value')} not in "
                            f"{sorted(ALLOWED_SOCKET_FAMILIES)}")
            if "socketpair" in names:
                for arg in rule.get("args", []):
                    if arg.get("value") != 1:
                        errors.append("socketpair must stay AF_UNIX only")
        elif rule.get("action") == "SCMP_ACT_ERRNO":
            # Only clone3 gets an explicit ENOSYS (glibc fallback),
            # as in Docker's default profile.
            if names != {"clone3"} or rule.get("errnoRet") != 38:
                errors.append(f"unexpected errno rule: {rule}")

    missing = REQUIRED - allowed
    if missing:
        errors.append(f"required syscalls missing: {sorted(missing)}")

    if errors:
        for error in errors:
            print(f"seccomp profile check FAILED: {error}",
                  file=sys.stderr)
        return 1
    print(f"seccomp profile check OK: {len(allowed)} syscall names "
          f"allowed, {len(DENIED)} denied names verified absent")
    return 0


if __name__ == "__main__":
    sys.exit(main())
