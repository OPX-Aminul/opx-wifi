/*
 * opxmon: rooted internal-WiFi helper for OPX WiFi.
 *
 * Runs as root (started through `su`), puts the phone's built-in WiFi interface into
 * monitor mode, tunes its channel, and shuttles raw 802.11 frames over stdin/stdout.
 * The app's Java side (RootMonitor) speaks a tiny binary protocol with it:
 *
 *   helper -> app:  [u8 type][u16 len LE][payload]
 *     1 RX       payload: [u8 rssi (signed)][802.11 frame, radiotap stripped]
 *     4 READY    payload: interface MAC as text
 *     5 ERROR    payload: failure message as text
 *     6 REPLY    payload: [u8 cmd][u8 err][u16 msg len LE][message]
 *   app -> helper:  [u8 type][u16 len LE][payload]
 *     1 SET_CH  payload: u16 channel LE
 *     2 TX      payload: 802.11 frame (radiotap added here)
 *     3 QUIT
 *
 * The interface's original type is restored on every exit path. Built static (musl)
 * with zig, so it needs no Android libc and runs on any rooted arm64/x86_64 phone.
 */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/genetlink.h>
#include <linux/if_ether.h>
#include <linux/if_packet.h>
#include <linux/netlink.h>
#include <linux/nl80211.h>
#include <net/if.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/types.h>
#include <unistd.h>

#ifndef NLA_ALIGNTO
#define NLA_ALIGNTO 4
#endif
#ifndef NLA_ALIGN
#define NLA_ALIGN(len) (((len) + NLA_ALIGNTO - 1) & ~(NLA_ALIGNTO - 1))
#endif
#ifndef NLA_HDRLEN
#define NLA_HDRLEN ((int)NLA_ALIGN(sizeof(struct nlattr)))
#endif
#ifndef NLA_TYPE_MASK
#define NLA_TYPE_MASK 0x3fff
#endif
#ifndef ENOTSUPP
#define ENOTSUPP 524
#endif

#define MSG_RX 1
#define MSG_READY 4
#define MSG_ERROR 5
#define MSG_REPLY 6

#define CMD_SET_CH 1
#define CMD_TX 2
#define CMD_QUIT 3

static volatile sig_atomic_t stop_flag = 0;
static int nl_sock = -1;
static uint16_t nl80211_id = 0;
static uint32_t nl_seq = 0;
static const char *g_iface = NULL;
static uint32_t g_ifindex = 0;
static int g_changed_type = 0;
static uint32_t g_orig_type = NL80211_IFTYPE_STATION;
static int g_restored = 0;

static void on_signal(int sig) {
    (void)sig;
    stop_flag = 1;
}

static int write_all(int fd, const void *buf, size_t len) {
    const uint8_t *p = (const uint8_t *)buf;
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

static void send_msg(uint8_t type, const void *payload, uint16_t len) {
    uint8_t hdr[3];
    hdr[0] = type;
    hdr[1] = (uint8_t)(len & 0xff);
    hdr[2] = (uint8_t)((len >> 8) & 0xff);
    write_all(STDOUT_FILENO, hdr, 3);
    if (len > 0 && payload != NULL) write_all(STDOUT_FILENO, payload, len);
}

static void send_reply(uint8_t cmd, uint8_t err, const char *msg) {
    size_t mlen = msg ? strlen(msg) : 0;
    if (mlen > 512) mlen = 512;
    uint8_t buf[4 + 512];
    buf[0] = cmd;
    buf[1] = err;
    buf[2] = (uint8_t)(mlen & 0xff);
    buf[3] = (uint8_t)((mlen >> 8) & 0xff);
    if (mlen > 0) memcpy(buf + 4, msg, mlen);
    send_msg(MSG_REPLY, buf, (uint16_t)(4 + mlen));
}

static struct nlattr *nl_put(struct nlmsghdr *nh, size_t maxlen, uint16_t type,
                             const void *data, uint16_t len) {
    size_t pos = NLMSG_ALIGN(nh->nlmsg_len);
    size_t total = NLA_ALIGN(NLA_HDRLEN + len);
    if (pos + total > maxlen) return NULL;
    struct nlattr *a = (struct nlattr *)((char *)nh + pos);
    a->nla_type = type;
    a->nla_len = (uint16_t)(NLA_HDRLEN + len);
    if (len > 0 && data != NULL) memcpy((char *)a + NLA_HDRLEN, data, len);
    if (total > a->nla_len) memset((char *)a + a->nla_len, 0, total - a->nla_len);
    nh->nlmsg_len = (uint32_t)(pos + total);
    return a;
}

static int nl_open(void) {
    nl_sock = socket(AF_NETLINK, SOCK_RAW, NETLINK_GENERIC);
    if (nl_sock < 0) return -errno;
    struct sockaddr_nl local;
    memset(&local, 0, sizeof(local));
    local.nl_family = AF_NETLINK;
    if (bind(nl_sock, (struct sockaddr *)&local, sizeof(local)) < 0) {
        int err = -errno;
        close(nl_sock);
        nl_sock = -1;
        return err;
    }
    struct timeval tv;
    tv.tv_sec = 3;
    tv.tv_usec = 0;
    setsockopt(nl_sock, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    return 0;
}

static int nl_send(struct nlmsghdr *nh) {
    struct sockaddr_nl kernel;
    memset(&kernel, 0, sizeof(kernel));
    kernel.nl_family = AF_NETLINK;
    if (sendto(nl_sock, nh, nh->nlmsg_len, 0,
               (struct sockaddr *)&kernel, sizeof(kernel)) < 0) {
        return -errno;
    }
    return 0;
}

static int nl_wait_ack(uint32_t seq) {
    char buf[8192];
    for (;;) {
        ssize_t n = recv(nl_sock, buf, sizeof(buf), 0);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -errno;
        }
        ssize_t rem = n;
        for (struct nlmsghdr *h = (struct nlmsghdr *)buf; NLMSG_OK(h, rem);
             h = NLMSG_NEXT(h, rem)) {
            if (h->nlmsg_seq != seq) continue;
            if (h->nlmsg_type == NLMSG_ERROR) {
                struct nlmsgerr *e = (struct nlmsgerr *)NLMSG_DATA(h);
                return e->error;
            }
            if (h->nlmsg_type == NLMSG_DONE) return 0;
        }
    }
}

static int nl_resolve_family(void) {
    if (nl80211_id != 0) return 0;
    char req[512];
    memset(req, 0, sizeof(req));
    struct nlmsghdr *nh = (struct nlmsghdr *)req;
    nh->nlmsg_len = NLMSG_LENGTH(GENL_HDRLEN);
    nh->nlmsg_type = GENL_ID_CTRL;
    nh->nlmsg_flags = NLM_F_REQUEST;
    nh->nlmsg_seq = ++nl_seq;
    struct genlmsghdr *gh = (struct genlmsghdr *)NLMSG_DATA(nh);
    gh->cmd = CTRL_CMD_GETFAMILY;
    gh->version = 1;
    const char *name = "nl80211";
    if (!nl_put(nh, sizeof(req), CTRL_ATTR_FAMILY_NAME, name, (uint16_t)(strlen(name) + 1))) {
        return -EMSGSIZE;
    }
    int err = nl_send(nh);
    if (err < 0) return err;

    char buf[4096];
    for (;;) {
        ssize_t n = recv(nl_sock, buf, sizeof(buf), 0);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -errno;
        }
        ssize_t rem_n = n;
        for (struct nlmsghdr *h = (struct nlmsghdr *)buf; NLMSG_OK(h, rem_n);
             h = NLMSG_NEXT(h, rem_n)) {
            if (h->nlmsg_seq != nh->nlmsg_seq) continue;
            if (h->nlmsg_type == NLMSG_ERROR) {
                struct nlmsgerr *e = (struct nlmsgerr *)NLMSG_DATA(h);
                return e->error != 0 ? e->error : -ENOENT;
            }
            size_t attrlen = h->nlmsg_len > NLMSG_LENGTH(GENL_HDRLEN)
                                 ? h->nlmsg_len - NLMSG_LENGTH(GENL_HDRLEN) : 0;
            char *attrs = (char *)NLMSG_DATA(h) + GENL_HDRLEN;
            size_t rem = attrlen;
            while (rem >= sizeof(struct nlattr)) {
                struct nlattr *a = (struct nlattr *)attrs;
                if (a->nla_len < NLA_HDRLEN || a->nla_len > rem) break;
                if ((a->nla_type & NLA_TYPE_MASK) == CTRL_ATTR_FAMILY_ID &&
                    a->nla_len >= NLA_HDRLEN + 2) {
                    uint16_t id = 0;
                    memcpy(&id, attrs + NLA_HDRLEN, 2);
                    nl80211_id = id;
                    return id ? 0 : -ENOENT;
                }
                size_t step = (size_t)NLA_ALIGN(a->nla_len);
                if (step > rem) break;
                attrs += step;
                rem -= step;
            }
            return -ENOENT;
        }
    }
}

static int nl80211_set_iftype(uint32_t ifindex, uint32_t iftype) {
    char req[512];
    memset(req, 0, sizeof(req));
    struct nlmsghdr *nh = (struct nlmsghdr *)req;
    nh->nlmsg_len = NLMSG_LENGTH(GENL_HDRLEN);
    nh->nlmsg_type = nl80211_id;
    nh->nlmsg_flags = NLM_F_REQUEST | NLM_F_ACK;
    nh->nlmsg_seq = ++nl_seq;
    struct genlmsghdr *gh = (struct genlmsghdr *)NLMSG_DATA(nh);
    gh->cmd = NL80211_CMD_SET_INTERFACE;
    gh->version = 0;
    nl_put(nh, sizeof(req), NL80211_ATTR_IFINDEX, &ifindex, 4);
    nl_put(nh, sizeof(req), NL80211_ATTR_IFTYPE, &iftype, 4);
    int err = nl_send(nh);
    if (err < 0) return err;
    return nl_wait_ack(nh->nlmsg_seq);
}

static int nl80211_get_iftype(uint32_t ifindex, uint32_t *out) {
    char req[512];
    memset(req, 0, sizeof(req));
    struct nlmsghdr *nh = (struct nlmsghdr *)req;
    nh->nlmsg_len = NLMSG_LENGTH(GENL_HDRLEN);
    nh->nlmsg_type = nl80211_id;
    nh->nlmsg_flags = NLM_F_REQUEST;
    nh->nlmsg_seq = ++nl_seq;
    struct genlmsghdr *gh = (struct genlmsghdr *)NLMSG_DATA(nh);
    gh->cmd = NL80211_CMD_GET_INTERFACE;
    gh->version = 0;
    nl_put(nh, sizeof(req), NL80211_ATTR_IFINDEX, &ifindex, 4);
    int err = nl_send(nh);
    if (err < 0) return err;

    char buf[4096];
    for (;;) {
        ssize_t n = recv(nl_sock, buf, sizeof(buf), 0);
        if (n < 0) return -errno;
        ssize_t rem_n = n;
        for (struct nlmsghdr *h = (struct nlmsghdr *)buf; NLMSG_OK(h, rem_n);
             h = NLMSG_NEXT(h, rem_n)) {
            if (h->nlmsg_seq != nh->nlmsg_seq) continue;
            if (h->nlmsg_type == NLMSG_ERROR) {
                struct nlmsgerr *e = (struct nlmsgerr *)NLMSG_DATA(h);
                return e->error;
            }
            size_t attrlen = h->nlmsg_len > NLMSG_LENGTH(GENL_HDRLEN)
                                 ? h->nlmsg_len - NLMSG_LENGTH(GENL_HDRLEN) : 0;
            char *attrs = (char *)NLMSG_DATA(h) + GENL_HDRLEN;
            size_t rem = attrlen;
            while (rem >= sizeof(struct nlattr)) {
                struct nlattr *a = (struct nlattr *)attrs;
                if (a->nla_len < NLA_HDRLEN || a->nla_len > rem) break;
                if ((a->nla_type & NLA_TYPE_MASK) == NL80211_ATTR_IFTYPE &&
                    a->nla_len >= NLA_HDRLEN + 4) {
                    uint32_t v = 0;
                    memcpy(&v, attrs + NLA_HDRLEN, 4);
                    *out = v;
                    return 0;
                }
                size_t step = (size_t)NLA_ALIGN(a->nla_len);
                if (step > rem) break;
                attrs += step;
                rem -= step;
            }
            return -ENOENT;
        }
    }
}

static int nl80211_set_channel_once(uint32_t ifindex, uint32_t freq, int legacy) {
    char req[512];
    memset(req, 0, sizeof(req));
    struct nlmsghdr *nh = (struct nlmsghdr *)req;
    nh->nlmsg_len = NLMSG_LENGTH(GENL_HDRLEN);
    nh->nlmsg_type = nl80211_id;
    nh->nlmsg_flags = NLM_F_REQUEST | NLM_F_ACK;
    nh->nlmsg_seq = ++nl_seq;
    struct genlmsghdr *gh = (struct genlmsghdr *)NLMSG_DATA(nh);
    gh->cmd = NL80211_CMD_SET_WIPHY;
    gh->version = 0;
    nl_put(nh, sizeof(req), NL80211_ATTR_IFINDEX, &ifindex, 4);
    nl_put(nh, sizeof(req), NL80211_ATTR_WIPHY_FREQ, &freq, 4);
    if (legacy) {
        uint32_t chan_type = NL80211_CHAN_NO_HT;
        nl_put(nh, sizeof(req), NL80211_ATTR_WIPHY_CHANNEL_TYPE, &chan_type, 4);
    } else {
        uint32_t width = NL80211_CHAN_WIDTH_20_NOHT;
        nl_put(nh, sizeof(req), NL80211_ATTR_CHANNEL_WIDTH, &width, 4);
    }
    int err = nl_send(nh);
    if (err < 0) return err;
    return nl_wait_ack(nh->nlmsg_seq);
}

static int channel_to_freq(int channel) {
    if (channel == 14) return 2484;
    if (channel >= 1 && channel <= 13) return 2407 + channel * 5;
    if (channel >= 32) return 5000 + channel * 5;
    return 0;
}

static int nl80211_set_channel(int channel) {
    uint32_t freq = (uint32_t)channel_to_freq(channel);
    if (freq == 0) return -EINVAL;
    int err = nl80211_set_channel_once(g_ifindex, freq, 0);
    if (err == -EINVAL || err == -EOPNOTSUPP) {
        err = nl80211_set_channel_once(g_ifindex, freq, 1);
    }
    return err;
}

static int set_if_up(const char *ifname, int up) {
    int s = socket(AF_INET, SOCK_DGRAM, 0);
    if (s < 0) return -errno;
    struct ifreq ifr;
    memset(&ifr, 0, sizeof(ifr));
    strncpy(ifr.ifr_name, ifname, IFNAMSIZ - 1);
    if (ioctl(s, SIOCGIFFLAGS, &ifr) < 0) {
        int err = -errno;
        close(s);
        return err;
    }
    if (up) ifr.ifr_flags |= IFF_UP;
    else ifr.ifr_flags &= ~IFF_UP;
    if (ioctl(s, SIOCSIFFLAGS, &ifr) < 0) {
        int err = -errno;
        close(s);
        return err;
    }
    close(s);
    return 0;
}

static int read_mac(const char *ifname, char *out, size_t outlen) {
    int s = socket(AF_INET, SOCK_DGRAM, 0);
    if (s < 0) return -errno;
    struct ifreq ifr;
    memset(&ifr, 0, sizeof(ifr));
    strncpy(ifr.ifr_name, ifname, IFNAMSIZ - 1);
    if (ioctl(s, SIOCGIFHWADDR, &ifr) < 0) {
        close(s);
        return -errno;
    }
    close(s);
    const unsigned char *m = (const unsigned char *)ifr.ifr_hwaddr.sa_data;
    snprintf(out, outlen, "%02x:%02x:%02x:%02x:%02x:%02x", m[0], m[1], m[2], m[3], m[4], m[5]);
    return 0;
}

static void restore_interface(void) {
    if (g_restored || g_iface == NULL || !g_changed_type) return;
    g_restored = 1;
    if (nl_sock < 0 || nl80211_id == 0) return;
    set_if_up(g_iface, 0);
    nl80211_set_iftype(g_ifindex, g_orig_type);
    set_if_up(g_iface, 1);
}

static void fail(const char *msg) {
    fprintf(stderr, "opxmon: %s\n", msg);
    send_msg(MSG_ERROR, msg, (uint16_t)(strlen(msg) > 600 ? 600 : strlen(msg)));
    restore_interface();
    exit(1);
}

/* Radiotap: return header length and read the signal field / bad-FCS flag. */
static int radiotap_parse(const uint8_t *buf, size_t len, int *itlen, int *rssi, int *badfcs) {
    static const int align_tbl[7] = {8, 1, 1, 2, 2, 1, 1};
    static const int size_tbl[7] = {8, 1, 1, 4, 2, 1, 1};
    *rssi = 0;
    *badfcs = 0;
    if (len < 8 || buf[0] != 0) return -1;
    int rtlen = buf[2] | (buf[3] << 8);
    if (rtlen < 8 || (size_t)rtlen > len) return -1;
    uint32_t present = 0;
    memcpy(&present, buf + 4, 4);
    size_t words = 1;
    while ((present & 0x80000000u) != 0 && 4 + 4 * (words + 1) <= (size_t)rtlen) {
        memcpy(&present, buf + 4 + 4 * words, 4);
        words++;
    }
    /* Fields of the first present word start after every present word. */
    uint32_t first = 0;
    memcpy(&first, buf + 4, 4);
    size_t off = 4 + 4 * words;
    for (int bit = 0; bit < 7; bit++) {
        if ((first & (1u << bit)) == 0) continue;
        off = (off + (size_t)align_tbl[bit] - 1) & ~((size_t)align_tbl[bit] - 1);
        if (off + (size_t)size_tbl[bit] > (size_t)rtlen) break;
        if (bit == 1) {
            if ((buf[off] & 0x40) != 0) *badfcs = 1;
        } else if (bit == 5) {
            *rssi = (int)(int8_t)buf[off];
        }
        off += (size_t)size_tbl[bit];
    }
    *itlen = rtlen;
    return 0;
}

int main(int argc, char **argv) {
    const char *iface = NULL;
    int channel = 1;
    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--iface") == 0 && i + 1 < argc) {
            iface = argv[++i];
        } else if (strcmp(argv[i], "--channel") == 0 && i + 1 < argc) {
            channel = atoi(argv[++i]);
        } else if (strcmp(argv[i], "--help") == 0) {
            fprintf(stderr, "usage: opxmon --iface <name> [--channel N]\n");
            return 0;
        }
    }
    if (iface == NULL || iface[0] == '\0') fail("opxmon: no interface given");

    signal(SIGPIPE, SIG_IGN);
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = on_signal;
    sigaction(SIGINT, &sa, NULL);
    sigaction(SIGTERM, &sa, NULL);

    g_iface = iface;
    g_ifindex = if_nametoindex(iface);
    if (g_ifindex == 0) {
        char msg[256];
        snprintf(msg, sizeof(msg), "interface %s not found", iface);
        fail(msg);
    }

    char mac[32];
    if (read_mac(iface, mac, sizeof(mac)) != 0) snprintf(mac, sizeof(mac), "00:00:00:00:00:00");

    int err = nl_open();
    if (err < 0) {
        char msg[256];
        snprintf(msg, sizeof(msg), "netlink socket failed: %s", strerror(-err));
        fail(msg);
    }
    err = nl_resolve_family();
    if (err < 0) {
        char msg[256];
        snprintf(msg, sizeof(msg), "nl80211 is unavailable: %s", strerror(-err));
        fail(msg);
    }
    if (nl80211_get_iftype(g_ifindex, &g_orig_type) != 0) g_orig_type = NL80211_IFTYPE_STATION;

    if (g_orig_type != NL80211_IFTYPE_MONITOR) {
        err = set_if_up(iface, 0);
        if (err == 0) {
            err = nl80211_set_iftype(g_ifindex, NL80211_IFTYPE_MONITOR);
            if (err == 0) {
                g_changed_type = 1;
            } else if (err == -EALREADY) {
                err = 0;
            }
        }
        if (err < 0) {
            set_if_up(iface, 1);
            char msg[400];
            if (err == -EBUSY || err == -EAGAIN) {
                snprintf(msg, sizeof(msg),
                         "cannot switch %s to monitor mode: busy (%s). Turn WiFi off and retry.",
                         iface, strerror(-err));
            } else if (err == -EOPNOTSUPP || err == -ENOTSUPP || err == -EINVAL) {
                snprintf(msg, sizeof(msg),
                         "cannot switch %s to monitor mode: %s. This phone's WiFi driver does not "
                         "allow monitor mode.", iface, strerror(-err));
            } else {
                snprintf(msg, sizeof(msg), "cannot switch %s to monitor mode: %s",
                         iface, strerror(-err));
            }
            fail(msg);
        }
        err = set_if_up(iface, 1);
        if (err < 0) {
            char msg[256];
            snprintf(msg, sizeof(msg), "cannot bring %s up: %s", iface, strerror(-err));
            fail(msg);
        }
    }

    err = nl80211_set_channel(channel);
    if (err < 0) {
        char msg[256];
        snprintf(msg, sizeof(msg), "cannot set channel %d on %s: %s",
                 channel, iface, strerror(-err));
        fail(msg);
    }

    int pfd = socket(AF_PACKET, SOCK_RAW, htons(ETH_P_ALL));
    if (pfd < 0) {
        char msg[256];
        snprintf(msg, sizeof(msg), "raw packet socket failed: %s", strerror(errno));
        fail(msg);
    }
    struct sockaddr_ll bind_addr;
    memset(&bind_addr, 0, sizeof(bind_addr));
    bind_addr.sll_family = AF_PACKET;
    bind_addr.sll_protocol = htons(ETH_P_ALL);
    bind_addr.sll_ifindex = (int)g_ifindex;
    if (bind(pfd, (struct sockaddr *)&bind_addr, sizeof(bind_addr)) < 0) {
        char msg[256];
        snprintf(msg, sizeof(msg), "cannot bind raw socket to %s: %s", iface, strerror(errno));
        close(pfd);
        fail(msg);
    }
    int rcvbuf = 1 << 20;
    setsockopt(pfd, SOL_SOCKET, SO_RCVBUF, &rcvbuf, sizeof(rcvbuf));
    int flags = fcntl(pfd, F_GETFL, 0);
    if (flags >= 0) fcntl(pfd, F_SETFL, flags | O_NONBLOCK);

    send_msg(MSG_READY, mac, (uint16_t)strlen(mac));

    uint8_t *rxbuf = (uint8_t *)malloc(8192);
    uint8_t *outbuf = (uint8_t *)malloc(8192);
    uint8_t *txbuf = (uint8_t *)malloc(8192);
    uint8_t *inbuf = (uint8_t *)malloc(16384);
    if (!rxbuf || !outbuf || !txbuf || !inbuf) fail("out of memory");
    size_t inlen = 0;

    struct sockaddr_ll txaddr;
    memset(&txaddr, 0, sizeof(txaddr));
    txaddr.sll_family = AF_PACKET;
    txaddr.sll_protocol = htons(ETH_P_ALL);
    txaddr.sll_ifindex = (int)g_ifindex;

    static const uint8_t tx_radiotap[8] = {0x00, 0x00, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00};
    int quit = 0;
    while (!quit && !stop_flag) {
        struct pollfd fds[2];
        fds[0].fd = pfd;
        fds[0].events = POLLIN;
        fds[1].fd = STDIN_FILENO;
        fds[1].events = POLLIN;
        int pr = poll(fds, 2, 500);
        if (pr < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (pr == 0) continue;

        if (fds[0].revents & POLLIN) {
            for (int burst = 0; burst < 64; burst++) {
                ssize_t n = recvfrom(pfd, rxbuf, 8192, 0, NULL, NULL);
                if (n < 0) break;
                int itlen = 0, rssi = 0, badfcs = 0;
                if (radiotap_parse(rxbuf, (size_t)n, &itlen, &rssi, &badfcs) != 0) continue;
                if (badfcs) continue;
                size_t flen = (size_t)n - (size_t)itlen;
                if (flen < 10) continue;
                if (flen > 4000) flen = 4000;
                outbuf[0] = (uint8_t)(int8_t)rssi;
                memcpy(outbuf + 1, rxbuf + itlen, flen);
                send_msg(MSG_RX, outbuf, (uint16_t)(1 + flen));
            }
        }

        if (fds[1].revents & (POLLIN | POLLHUP)) {
            ssize_t n = read(STDIN_FILENO, inbuf + inlen, 16384 - inlen);
            if (n <= 0) {
                if (n < 0 && (errno == EINTR || errno == EAGAIN)) continue;
                quit = 1;
            } else {
                inlen += (size_t)n;
                size_t off = 0;
                while (inlen - off >= 3) {
                    uint8_t type = inbuf[off];
                    uint16_t len = (uint16_t)(inbuf[off + 1] | (inbuf[off + 2] << 8));
                    if (inlen - off < 3 + (size_t)len) break;
                    const uint8_t *payload = inbuf + off + 3;
                    if (type == CMD_SET_CH && len >= 2) {
                        int ch = payload[0] | (payload[1] << 8);
                        int cerr = nl80211_set_channel(ch);
                        if (cerr != 0) {
                            char msg[256];
                            snprintf(msg, sizeof(msg), "channel %d: %s", ch, strerror(-cerr));
                            send_reply(CMD_SET_CH, 1, msg);
                        } else {
                            send_reply(CMD_SET_CH, 0, "");
                        }
                    } else if (type == CMD_TX && len > 0) {
                        if ((size_t)len + 8 <= 8192) {
                            memcpy(txbuf, tx_radiotap, 8);
                            memcpy(txbuf + 8, payload, len);
                            (void)sendto(pfd, txbuf, (size_t)len + 8, 0,
                                         (struct sockaddr *)&txaddr, sizeof(txaddr));
                        }
                    } else if (type == CMD_QUIT) {
                        quit = 1;
                    }
                    off += 3 + (size_t)len;
                    if (quit) break;
                }
                if (off > 0) {
                    memmove(inbuf, inbuf + off, inlen - off);
                    inlen -= off;
                }
            }
        }
        if (fds[1].revents & POLLERR) quit = 1;
    }

    close(pfd);
    free(rxbuf);
    free(outbuf);
    free(txbuf);
    free(inbuf);
    restore_interface();
    if (nl_sock >= 0) close(nl_sock);
    return 0;
}
