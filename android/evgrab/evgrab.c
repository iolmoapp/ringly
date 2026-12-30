#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/inotify.h>
#include <sys/ioctl.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#define MAX_DEVS 16
#define INPUT_DIR "/dev/input"
#define SR116_VENDOR_ID 0x05AC
#define SR116_PRODUCT_ID 0x0220

static volatile sig_atomic_t g_stop = 0;

static void on_signal(int sig) {
    (void)sig;
    g_stop = 1;
}

static long long now_mono_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long long)ts.tv_sec * 1000LL + (long long)(ts.tv_nsec / 1000000LL);
}

static int matches_ring_device(const char *name, const struct input_id *id) {
    if (name && name[0]) {
        if (strcasestr(name, "SR116") != NULL) return 1;
        if (strncasecmp(name, "R-", 2) == 0) return 1;
    }
    if (id && id->vendor == SR116_VENDOR_ID && id->product == SR116_PRODUCT_ID) {
        return 1;
    }
    return 0;
}

typedef struct {
    int fd;
    dev_t rdev;
    char path[128];
    char name[128];

    int abs_x_span;
    int abs_y_span;

    /* Current touch state (applied cleanly at SYN_REPORT) */
    int touch_down;
    int next_touch_down;
    int has_start_x;
    int has_start_y;
    int has_cur_x;
    int has_cur_y;
    int start_x;
    int start_y;
    int cur_x;
    int cur_y;
    int frame_moved;
    int moves;
    int rel_dx;
    int rel_dy;
    int used_rel;
    long long down_ms;
} GrabbedDev;

static GrabbedDev g_devs[MAX_DEVS];

static void init_dev_slot(GrabbedDev *d) {
    memset(d, 0, sizeof(*d));
    d->fd = -1;
}

static void close_dev_slot(GrabbedDev *d, int log_detach) {
    if (d->fd >= 0) {
        ioctl(d->fd, EVIOCGRAB, (void *)0);
        close(d->fd);
        if (log_detach) {
            printf("EVGRAB_DETACHED dev=%s\n", d->path);
            fflush(stdout);
        }
    }
    init_dev_slot(d);
}

static int is_rdev_grabbed(dev_t rdev) {
    for (int i = 0; i < MAX_DEVS; i++) {
        if (g_devs[i].fd >= 0 && g_devs[i].rdev == rdev) return 1;
    }
    return 0;
}

static int find_free_slot(void) {
    for (int i = 0; i < MAX_DEVS; i++) {
        if (g_devs[i].fd < 0) return i;
    }
    return -1;
}

static int query_abs_span(int fd, int axis1, int axis2) {
    struct input_absinfo info;
    if (ioctl(fd, EVIOCGABS(axis1), &info) == 0 && info.maximum > info.minimum) {
        return info.maximum - info.minimum;
    }
    if (axis2 >= 0 && ioctl(fd, EVIOCGABS(axis2), &info) == 0 && info.maximum > info.minimum) {
        return info.maximum - info.minimum;
    }
    return 0;
}

static void try_grab_path(const char *path) {
    struct stat st;
    if (stat(path, &st) != 0) return;
    if (is_rdev_grabbed(st.st_rdev)) return;

    int fd = open(path, O_RDONLY | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0) return;

    char name[128] = {0};
    struct input_id id;
    memset(&id, 0, sizeof(id));
    ioctl(fd, EVIOCGNAME(sizeof(name) - 1), name);
    ioctl(fd, EVIOCGID, &id);

    if (!matches_ring_device(name, &id)) {
        close(fd);
        return;
    }

    int slot = find_free_slot();
    if (slot < 0) {
        close(fd);
        return;
    }

    if (ioctl(fd, EVIOCGRAB, (void *)1) != 0) {
        int err = errno;
        close(fd);
        printf("EVGRAB_GRAB_FAILED dev=%s name=%s errno=%d\n", path, name, err);
        fflush(stdout);
        return;
    }

    GrabbedDev *d = &g_devs[slot];
    init_dev_slot(d);
    d->fd = fd;
    d->rdev = st.st_rdev;
    snprintf(d->path, sizeof(d->path), "%s", path);
    snprintf(d->name, sizeof(d->name), "%s", name);
    d->abs_x_span = query_abs_span(fd, ABS_MT_POSITION_X, ABS_X);
    d->abs_y_span = query_abs_span(fd, ABS_MT_POSITION_Y, ABS_Y);

    printf("EVGRAB_ATTACHED dev=%s name=%s vid=0x%04x pid=0x%04x xspan=%d yspan=%d\n",
           d->path, d->name, id.vendor, id.product, d->abs_x_span, d->abs_y_span);
    fflush(stdout);
}

static void scan_input_dir(void) {
    DIR *dir = opendir(INPUT_DIR);
    if (!dir) return;
    struct dirent *ent;
    while ((ent = readdir(dir)) != NULL) {
        if (strncmp(ent->d_name, "event", 5) != 0) continue;
        char full[128];
        snprintf(full, sizeof(full), INPUT_DIR "/%s", ent->d_name);
        try_grab_path(full);
    }
    closedir(dir);
}

static int is_touch_button(uint16_t code) {
    if (code >= BTN_MISC && code <= BTN_TASK) return 1;      /* 0x100..0x117 mouse/misc buttons */
    if (code >= BTN_DIGI && code <= 0x14f) return 1;         /* 0x140..0x14f digitizer/touch tool flags */
    return 0;
}

static void handle_syn_report(GrabbedDev *d, long long ev_ms) {
    if (!d->touch_down && d->next_touch_down) {
        /* Touch DOWN */
        d->touch_down = 1;
        d->down_ms = ev_ms;
        d->moves = 0;
        d->rel_dx = 0;
        d->rel_dy = 0;
        d->used_rel = 0;
        if (d->has_cur_x) {
            d->start_x = d->cur_x;
            d->has_start_x = 1;
        } else {
            d->has_start_x = 0;
        }
        if (d->has_cur_y) {
            d->start_y = d->cur_y;
            d->has_start_y = 1;
        } else {
            d->has_start_y = 0;
        }
    } else if (d->touch_down && d->next_touch_down) {
        /* Touch MOVE */
        if (!d->has_start_x && d->has_cur_x) {
            d->start_x = d->cur_x;
            d->has_start_x = 1;
        }
        if (!d->has_start_y && d->has_cur_y) {
            d->start_y = d->cur_y;
            d->has_start_y = 1;
        }
        if (d->frame_moved) {
            d->moves += 1;
        }
    } else if (d->touch_down && !d->next_touch_down) {
        /* Touch UP -> emit normalized swipe vector to Ringly */
        d->touch_down = 0;
        long long dur = ev_ms - d->down_ms;
        if (dur < 0) dur = 0;

        int dx = 0;
        int dy = 0;
        if (d->used_rel) {
            dx = d->rel_dx;
            dy = d->rel_dy;
        } else {
            int raw_dx = (d->has_start_x && d->has_cur_x) ? (d->cur_x - d->start_x) : 0;
            int raw_dy = (d->has_start_y && d->has_cur_y) ? (d->cur_y - d->start_y) : 0;
            /* Scale ABS delta into 1000-unit screen-like space so swipe thresholds match Android screen coords. */
            dx = (d->abs_x_span > 0) ? (int)((long long)raw_dx * 1000LL / d->abs_x_span) : raw_dx;
            dy = (d->abs_y_span > 0) ? (int)((long long)raw_dy * 1000LL / d->abs_y_span) : raw_dy;
        }

        printf("EVGRAB_MOTION dx=%d dy=%d dur=%lld moves=%d time=%lld\n",
               dx, dy, dur, d->moves, ev_ms);
        fflush(stdout);

        d->has_start_x = 0;
        d->has_start_y = 0;
        d->moves = 0;
        d->rel_dx = 0;
        d->rel_dy = 0;
        d->used_rel = 0;
    }
    d->frame_moved = 0;
}

static void read_dev_events(GrabbedDev *d) {
    struct input_event evs[64];
    for (;;) {
        ssize_t n = read(d->fd, evs, sizeof(evs));
        if (n < 0) {
            if (errno == EAGAIN || errno == EWOULDBLOCK) return;
            close_dev_slot(d, 1);
            return;
        }
        if (n == 0) {
            close_dev_slot(d, 1);
            return;
        }
        int count = (int)(n / (ssize_t)sizeof(struct input_event));
        for (int i = 0; i < count; i++) {
            const struct input_event *ev = &evs[i];
            long long ev_ms = now_mono_ms();
            if (ev->type == EV_ABS) {
                if (ev->code == ABS_X || ev->code == ABS_MT_POSITION_X) {
                    if (!d->has_cur_x || d->cur_x != ev->value) d->frame_moved = 1;
                    d->cur_x = ev->value;
                    d->has_cur_x = 1;
                } else if (ev->code == ABS_Y || ev->code == ABS_MT_POSITION_Y) {
                    if (!d->has_cur_y || d->cur_y != ev->value) d->frame_moved = 1;
                    d->cur_y = ev->value;
                    d->has_cur_y = 1;
                } else if (ev->code == ABS_MT_TRACKING_ID) {
                    d->next_touch_down = (ev->value >= 0) ? 1 : 0;
                }
            } else if (ev->type == EV_REL) {
                if (ev->code == REL_X) {
                    d->rel_dx += ev->value;
                    d->used_rel = 1;
                    d->frame_moved = 1;
                } else if (ev->code == REL_Y) {
                    d->rel_dy += ev->value;
                    d->used_rel = 1;
                    d->frame_moved = 1;
                }
            } else if (ev->type == EV_KEY) {
                if (ev->code == BTN_TOUCH || ev->code == BTN_LEFT) {
                    d->next_touch_down = (ev->value != 0) ? 1 : 0;
                } else if (!is_touch_button(ev->code) && ev->value == 1) {
                    printf("EVGRAB_KEY code=%u time=%lld\n", (unsigned)ev->code, ev_ms);
                    fflush(stdout);
                }
            } else if (ev->type == EV_SYN && ev->code == SYN_REPORT) {
                handle_syn_report(d, ev_ms);
            }
        }
    }
}

int main(void) {
    /* Auto-exit if parent Shizuku UserService dies so EVIOCGRAB is never orphaned. */
    prctl(PR_SET_PDEATHSIG, SIGTERM);
    signal(SIGTERM, on_signal);
    signal(SIGINT, on_signal);
    signal(SIGHUP, on_signal);
    signal(SIGPIPE, on_signal);

    for (int i = 0; i < MAX_DEVS; i++) init_dev_slot(&g_devs[i]);

    int inotify_fd = inotify_init1(IN_NONBLOCK | IN_CLOEXEC);
    if (inotify_fd >= 0) {
        inotify_add_watch(inotify_fd, INPUT_DIR, IN_CREATE | IN_ATTRIB);
    }

    struct stat stdin_st;
    int watch_stdin = (fstat(STDIN_FILENO, &stdin_st) == 0 && S_ISFIFO(stdin_st.st_mode));

    printf("EVGRAB_READY\n");
    fflush(stdout);

    scan_input_dir();

    while (!g_stop) {
        struct pollfd pfds[MAX_DEVS + 2];
        int pfd_dev_idx[MAX_DEVS + 2];
        int nfds = 0;

        /* Monitor stdin EOF/HUP when launched via pipe from ShizukuGrantUserService */
        if (watch_stdin) {
            pfds[nfds].fd = STDIN_FILENO;
            pfds[nfds].events = POLLIN | POLLHUP | POLLERR;
            pfd_dev_idx[nfds] = -2;
            nfds++;
        }

        if (inotify_fd >= 0) {
            pfds[nfds].fd = inotify_fd;
            pfds[nfds].events = POLLIN;
            pfd_dev_idx[nfds] = -1;
            nfds++;
        }

        for (int i = 0; i < MAX_DEVS; i++) {
            if (g_devs[i].fd >= 0) {
                pfds[nfds].fd = g_devs[i].fd;
                pfds[nfds].events = POLLIN;
                pfd_dev_idx[nfds] = i;
                nfds++;
            }
        }

        int rc = poll(pfds, (nfds_t)nfds, 1500);
        if (rc < 0) {
            if (errno == EINTR) continue;
            break;
        }

        int need_scan = (rc == 0);
        for (int i = 0; i < nfds; i++) {
            if (pfds[i].revents == 0) continue;
            int idx = pfd_dev_idx[i];
            if (idx == -2) {
                if (pfds[i].revents & (POLLHUP | POLLERR | POLLNVAL)) {
                    g_stop = 1;
                    break;
                }
                if (pfds[i].revents & POLLIN) {
                    char buf[64];
                    ssize_t r = read(STDIN_FILENO, buf, sizeof(buf));
                    if (r <= 0) {
                        g_stop = 1;
                        break;
                    }
                }
            } else if (idx == -1) {
                char buf[1024];
                while (read(inotify_fd, buf, sizeof(buf)) > 0) {
                    need_scan = 1;
                }
            } else {
                if (pfds[i].revents & (POLLHUP | POLLERR | POLLNVAL)) {
                    close_dev_slot(&g_devs[idx], 1);
                } else if (pfds[i].revents & POLLIN) {
                    read_dev_events(&g_devs[idx]);
                }
            }
        }

        if (need_scan && !g_stop) {
            scan_input_dir();
        }
    }

    for (int i = 0; i < MAX_DEVS; i++) {
        close_dev_slot(&g_devs[i], 0);
    }
    if (inotify_fd >= 0) close(inotify_fd);
    return 0;
}
