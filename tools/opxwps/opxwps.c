/*
 * opxwps: rooted WPS helper for OPX WiFi.
 *
 * Runs as root (started through `su`). It takes the phone's internal WiFi interface out of
 * Android's control, starts the stock `wpa_supplicant` on it (ordinary managed mode, no
 * monitor mode and no packet injection), and relays the wpa_supplicant control socket over
 * stdin/stdout to the app. The app's Java side (RootSupplicant) sends one command per line
 * and reads one line per reply; unsolicited wpa_supplicant events (lines starting '<') come
 * over the same pipe.
 *
 *   helper -> app:  READY <iface>        startup succeeded, socket is connected
 *                   ERROR <message>      startup or relay failure
 *                   <ctrl socket lines>  replies ("OK", "FAIL", pin) and events ("<3>WPS-...")
 *   app -> helper:  <one ctrl command per line, e.g. "WPS_PIN aa:bb:cc:dd:ee:ff 12345670">
 *
 * Exit paths (app closes stdin, TERMINATE reaches wpa_supplicant, signal) kill the helper's
 * wpa_supplicant child and remove the socket. The app re-enables Android WiFi afterwards.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

static volatile sig_atomic_t stop_flag = 0;

static void on_signal(int sig) {
    (void)sig;
    stop_flag = 1;
}

static void sleep_ms(int ms) {
    struct timespec ts;
    ts.tv_sec = ms / 1000;
    ts.tv_nsec = (long)(ms % 1000) * 1000000L;
    nanosleep(&ts, NULL);
}

static int write_all(int fd, const void *buf, size_t len) {
    const char *p = (const char *)buf;
    while (len > 0) {
        ssize_t n = write(fd, p, len);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        p += n;
        len -= (size_t)n;
    }
    return 0;
}

static void say(const char *fmt, ...) {
    char buf[1024];
    va_list ap;
    va_start(ap, fmt);
    int n = vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    if (n < 0) return;
    if ((size_t)n >= sizeof(buf)) n = (int)sizeof(buf) - 1;
    write_all(STDOUT_FILENO, buf, (size_t)n);
    write_all(STDOUT_FILENO, "\n", 1);
}

static void read_tail(const char *path, char *out, size_t outlen) {
    out[0] = '\0';
    FILE *f = fopen(path, "r");
    if (f == NULL) return;
    if (fseek(f, 0, SEEK_END) == 0) {
        long size = ftell(f);
        long start = size > 600 ? size - 600 : 0;
        fseek(f, start, SEEK_SET);
    }
    size_t n = fread(out, 1, outlen - 1, f);
    fclose(f);
    out[n] = '\0';
    for (size_t i = 0; i < n; i++) {
        if (out[i] == '\n' || out[i] == '\r' || out[i] == '\t') out[i] = ' ';
    }
    size_t lead = 0;
    while (out[lead] == ' ') lead++;
    if (lead > 0) memmove(out, out + lead, n - lead + 1);
}

static int file_is_socket(const char *path) {
    struct stat st;
    return stat(path, &st) == 0 && S_ISSOCK(st.st_mode);
}

static void run_quiet(const char *fmt, ...) {
    char cmd[512];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(cmd, sizeof(cmd), fmt, ap);
    va_end(ap);
    int rc = system(cmd);
    (void)rc;
}

static const char *find_binary(void) {
    static const char *candidates[] = {
        "/vendor/bin/hw/wpa_supplicant",
        "/vendor/bin/wpa_supplicant",
        "/system/bin/wpa_supplicant",
        "/system/bin/hw/wpa_supplicant",
        "/sbin/wpa_supplicant",
        "/system/xbin/wpa_supplicant",
        "/odm/bin/hw/wpa_supplicant",
        NULL,
    };
    for (int i = 0; candidates[i] != NULL; i++) {
        if (access(candidates[i], X_OK) == 0) return candidates[i];
    }
    return NULL;
}

static pid_t spawn_supplicant(const char *binary, const char *iface, const char *conf,
                              const char *dir, const char *logpath, int override_ctrl) {
    pid_t pid = fork();
    if (pid != 0) return pid;
    int devnull = open("/dev/null", O_RDONLY);
    if (devnull >= 0) {
        dup2(devnull, STDIN_FILENO);
        close(devnull);
    }
    int logfd = open(logpath, O_WRONLY | O_CREAT | O_TRUNC, 0644);
    if (logfd >= 0) {
        dup2(logfd, STDOUT_FILENO);
        dup2(logfd, STDERR_FILENO);
        close(logfd);
    }
    char arg_i[128], arg_c[256], arg_o[256];
    snprintf(arg_i, sizeof(arg_i), "-i%s", iface);
    snprintf(arg_c, sizeof(arg_c), "-c%s", conf);
    snprintf(arg_o, sizeof(arg_o), "-O%s", dir);
    if (override_ctrl) {
        execl(binary, binary, "-Dnl80211", arg_i, arg_c, arg_o, (char *)NULL);
    } else {
        execl(binary, binary, "-Dnl80211", arg_i, arg_c, (char *)NULL);
    }
    _exit(127);
}

static int connect_ctrl(const char *path) {
    for (int attempt = 0; attempt < 20; attempt++) {
        int s = socket(AF_UNIX, SOCK_STREAM, 0);
        if (s < 0) return -1;
        struct sockaddr_un addr;
        memset(&addr, 0, sizeof(addr));
        addr.sun_family = AF_UNIX;
        if (strlen(path) >= sizeof(addr.sun_path)) {
            close(s);
            return -1;
        }
        strcpy(addr.sun_path, path);
        if (connect(s, (struct sockaddr *)&addr, sizeof(addr)) == 0) return s;
        close(s);
        if (stop_flag) return -1;
        sleep_ms(100);
    }
    return -1;
}

static void stop_child(pid_t pid) {
    if (pid <= 0) return;
    int status = 0;
    if (waitpid(pid, &status, WNOHANG) == pid) return;
    kill(pid, SIGTERM);
    for (int i = 0; i < 15; i++) {
        if (waitpid(pid, &status, WNOHANG) == pid) return;
        sleep_ms(100);
    }
    kill(pid, SIGKILL);
    waitpid(pid, &status, 0);
}

/* Start wpa_supplicant and wait for its control socket. Returns its pid, or -1 on failure. */
static pid_t launch(const char *binary, const char *iface, const char *conf,
                    const char *dir, const char *sock, const char *logpath) {
    for (int attempt = 0; attempt < 2; attempt++) {
        int override_ctrl = attempt == 0;
        pid_t child = spawn_supplicant(binary, iface, conf, dir, logpath, override_ctrl);
        if (child < 0) return -1;
        for (int tick = 0; tick < 80; tick++) {
            if (file_is_socket(sock)) return child;
            int status = 0;
            if (waitpid(child, &status, WNOHANG) == child) {
                child = -1;
                break;
            }
            if (stop_flag) break;
            sleep_ms(100);
        }
        if (child > 0) stop_child(child);
        if (stop_flag) return -1;
        /* First attempt used -O (rejected by older builds): retry using only the config. */
    }
    return -1;
}

int main(int argc, char **argv) {
    const char *iface = NULL;
    const char *dir = "/data/local/tmp/opxwps";
    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--iface") == 0 && i + 1 < argc) {
            iface = argv[++i];
        } else if (strcmp(argv[i], "--dir") == 0 && i + 1 < argc) {
            dir = argv[++i];
        } else if (strcmp(argv[i], "--help") == 0) {
            fprintf(stderr, "usage: opxwps --iface <name> [--dir <path>]\n");
            return 0;
        }
    }
    if (iface == NULL || iface[0] == '\0') {
        say("ERROR no interface given");
        return 1;
    }

    signal(SIGPIPE, SIG_IGN);
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = on_signal;
    sigaction(SIGINT, &sa, NULL);
    sigaction(SIGTERM, &sa, NULL);

    char conf[300], logpath[300], sock[300];
    snprintf(conf, sizeof(conf), "%s/wpa.conf", dir);
    snprintf(logpath, sizeof(logpath), "%s/wpa.log", dir);
    snprintf(sock, sizeof(sock), "%s/%s", dir, iface);

    const char *binary = find_binary();
    if (binary == NULL) {
        say("ERROR wpa_supplicant was not found on this phone");
        return 1;
    }

    /* Release the interface from Android's WiFi service, then prepare our own supplicant. */
    run_quiet("svc wifi disable >/dev/null 2>&1");
    sleep_ms(800);
    if (mkdir(dir, 0777) != 0 && errno != EEXIST) {
        say("ERROR cannot create %s: %s", dir, strerror(errno));
        return 1;
    }
    chmod(dir, 0777);
    unlink(sock);

    FILE *f = fopen(conf, "w");
    if (f == NULL) {
        say("ERROR cannot write %s: %s", conf, strerror(errno));
        return 1;
    }
    fprintf(f, "ctrl_interface=%s\n", dir);
    fprintf(f, "ctrl_interface_group=0\n");
    fprintf(f, "update_config=1\n");
    fprintf(f, "ap_scan=1\n");
    fclose(f);
    chmod(conf, 0644);

    run_quiet("ip link set %s up >/dev/null 2>&1", iface);
    run_quiet("iw dev %s set type managed >/dev/null 2>&1", iface);

    pid_t child = launch(binary, iface, conf, dir, sock, logpath);
    if (child < 0) {
        char tail[512];
        read_tail(logpath, tail, sizeof(tail));
        if (tail[0] != '\0') {
            say("ERROR wpa_supplicant did not start on %s: %s", iface, tail);
        } else {
            say("ERROR wpa_supplicant did not start on %s (no log output)", iface);
        }
        unlink(sock);
        return 1;
    }
    chmod(sock, 0666);

    int ctrl = connect_ctrl(sock);
    if (ctrl < 0) {
        say("ERROR cannot connect to wpa_supplicant's control socket on %s", iface);
        stop_child(child);
        unlink(sock);
        return 1;
    }

    say("READY %s", iface);

    char linebuf[2048];
    size_t linelen = 0;
    char sockbuf[4096];
    int rc = 0;
    while (!stop_flag) {
        struct pollfd fds[2];
        fds[0].fd = ctrl;
        fds[0].events = POLLIN;
        fds[1].fd = STDIN_FILENO;
        fds[1].events = POLLIN;
        int pr = poll(fds, 2, 400);
        if (pr < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (pr == 0) continue;

        if (fds[0].revents & (POLLIN | POLLHUP | POLLERR)) {
            ssize_t n = read(ctrl, sockbuf, sizeof(sockbuf));
            if (n <= 0) {
                if (n < 0 && errno == EINTR) continue;
                say("ERROR wpa_supplicant closed its control socket");
                rc = 1;
                break;
            }
            if (write_all(STDOUT_FILENO, sockbuf, (size_t)n) < 0) break;
        }

        if (fds[1].revents & (POLLIN | POLLHUP | POLLERR)) {
            ssize_t n = read(STDIN_FILENO, linebuf + linelen, sizeof(linebuf) - 1 - linelen);
            if (n <= 0) {
                if (n < 0 && (errno == EINTR || errno == EAGAIN)) continue;
                break; /* app closed stdin: shut down */
            }
            linelen += (size_t)n;
            linebuf[linelen] = '\0';
            char *start = linebuf;
            char *nl;
            while ((nl = memchr(start, '\n', linelen - (size_t)(start - linebuf))) != NULL) {
                size_t len = (size_t)(nl - start);
                if (len > 0) {
                    char *send = start;
                    size_t sendlen = len;
                    if (sendlen > 0 && send[sendlen - 1] == '\r') sendlen--;
                    if (sendlen > 0) {
                        if (write_all(ctrl, send, sendlen) < 0) break;
                        if (write_all(ctrl, "\n", 1) < 0) break;
                    }
                }
                start = nl + 1;
            }
            size_t used = (size_t)(start - linebuf);
            if (used > 0) {
                memmove(linebuf, linebuf + used, linelen - used);
                linelen -= used;
            }
            if (linelen >= sizeof(linebuf) - 1) linelen = 0;
        }
    }

    close(ctrl);
    stop_child(child);
    unlink(sock);
    return rc;
}
