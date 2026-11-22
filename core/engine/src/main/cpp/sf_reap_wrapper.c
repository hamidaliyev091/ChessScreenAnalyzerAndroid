#define _GNU_SOURCE
#include <errno.h>
#include <signal.h>
#include <stdio.h>
#include <sys/prctl.h>
#include <sys/types.h>
#include <unistd.h>

/*
 * Launches argv[1] with argv[1..] while binding its lifetime to the parent
 * process/thread via PR_SET_PDEATHSIG so kernel reaps Stockfish immediately
 * if the host process is killed with SIGKILL (e.g., OEM task killer).
 */
int main(int argc, char* argv[]) {
    if (argc < 2 || argv[1] == NULL || argv[1][0] == '\0') {
        fprintf(stderr, "Usage: %s <executable> [args...]\n",
                (argc > 0 && argv[0] != NULL) ? argv[0] : "sf_reap_wrapper");
        return 2;
    }

    const pid_t orig_ppid = getppid();
    if (prctl(PR_SET_PDEATHSIG, SIGKILL) != 0) {
        perror("prctl(PR_SET_PDEATHSIG)");
        _exit(1);
    }

    /* Close the fork/prctl race window: exit if parent already died. */
    if (getppid() != orig_ppid) {
        _exit(1);
    }

    execv(argv[1], &argv[1]);
    perror("execv");
    _exit(127);
}
