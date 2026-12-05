/*
 * 作者：sky言午
 */

#include <linux/uhid.h>
#include <linux/input.h>
#include <fcntl.h>
#include <unistd.h>
#include <string.h>
#include <stdio.h>
#include <errno.h>
#include <stdint.h>
#include <poll.h>

// 标准 USB 键盘 HID 报告描述符（修饰键字节 + 保留 + 6 个键位槽）
static const uint8_t hid_keyboard_desc[] = {
    0x05, 0x01, 0x09, 0x06, 0xA1, 0x01,
    0x05, 0x07, 0x19, 0xE0, 0x29, 0xE7, 0x15, 0x00, 0x25, 0x01,
    0x75, 0x01, 0x95, 0x08, 0x81, 0x02,
    0x95, 0x01, 0x75, 0x08, 0x81, 0x01,
    0x95, 0x05, 0x75, 0x01, 0x05, 0x08, 0x19, 0x01, 0x29, 0x05,
    0x91, 0x02,
    0x95, 0x01, 0x75, 0x03, 0x91, 0x01,
    0x95, 0x06, 0x75, 0x08, 0x15, 0x00, 0x25, 0x65, 0x05, 0x07,
    0x19, 0x00, 0x29, 0x65, 0x81, 0x00,
    0xC0
};

static int write_event(int fd, struct uhid_event *ev) {
    ssize_t n = write(fd, ev, sizeof(*ev));
    if (n < 0) { perror("write /dev/uhid"); return -1; }
    return 0;
}

static int send_hid_report(int fd, const uint8_t *data, uint16_t len) {
    struct uhid_event ev;
    memset(&ev, 0, sizeof(ev));
    ev.type = UHID_INPUT2;
    ev.u.input2.size = len;
    memcpy(ev.u.input2.data, data, len);
    return write_event(fd, &ev);
}

int main(void) {
    int fd = open("/dev/uhid", O_RDWR | O_CLOEXEC);
    if (fd < 0) { perror("open /dev/uhid"); return 1; }

    struct uhid_event ev;
    memset(&ev, 0, sizeof(ev));
    ev.type = UHID_CREATE2;
    strncpy((char *)ev.u.create2.name, "Virtual Keyboard", sizeof(ev.u.create2.name) - 1);
    strncpy((char *)ev.u.create2.phys, "uhid/vkbd", sizeof(ev.u.create2.phys) - 1);
    ev.u.create2.rd_size = sizeof(hid_keyboard_desc);
    memcpy(ev.u.create2.rd_data, hid_keyboard_desc, sizeof(hid_keyboard_desc));
    ev.u.create2.bus = BUS_USB;
    ev.u.create2.vendor = 0x1234;
    ev.u.create2.product = 0x5678;
    ev.u.create2.version = 1;
    ev.u.create2.country = 0;
    if (write_event(fd, &ev) < 0) return 1;

    for (;;) {
        ssize_t n = read(fd, &ev, sizeof(ev));
        if (n < 0) { if (errno == EINTR) continue; perror("read"); return 1; }
        if (ev.type == UHID_START) break;
    }

    // 排空 UHID_OUTPUT（LED），否则按键被堵死
    struct pollfd pfd; pfd.fd = fd; pfd.events = POLLIN;
    while (poll(&pfd, 1, 0) > 0) { if (read(fd, &ev, sizeof(ev)) < 0) break; }

    uint8_t empty[8] = {0};
    send_hid_report(fd, empty, sizeof(empty));
    usleep(50000);

    printf("READY\n"); fflush(stdout);

    // 协议：
    //   "dn mod key" → 按下该键并保持（可多键同按，最多6个），mod=修饰键掩码
    //   "up key"     → 松开指定键，其他已按键保持
    //   "up"         → 松开所有键
    uint8_t held[6] = {0};
    int heldCount = 0;
    uint8_t curMod = 0;

    char line[256];
    while (fgets(line, sizeof(line), stdin)) {
        /* "up" alone: release all */
        if (strcmp(line, "up\n") == 0 || strcmp(line, "up") == 0) {
            heldCount = 0;
            curMod = 0;
            uint8_t rpt[8] = {0};
            send_hid_report(fd, rpt, sizeof(rpt));
            printf("OK\n"); fflush(stdout);
            continue;
        }
        /* "up key": release one key */
        int key = 0;
        if (sscanf(line, "up %d", &key) == 1) {
            for (int i = 0; i < heldCount; i++) {
                if (held[i] == (uint8_t)key) {
                    held[i] = held[heldCount - 1];
                    heldCount--;
                    break;
                }
            }
            uint8_t rpt[8] = {0};
            rpt[0] = curMod;
            for (int i = 0; i < heldCount; i++) rpt[2 + i] = held[i];
            send_hid_report(fd, rpt, sizeof(rpt));
            printf("OK\n"); fflush(stdout);
            continue;
        }
        /* "dn mod key": press and hold */
        int mod = 0, k = 0;
        if (sscanf(line, "dn %d %d", &mod, &k) == 2) {
            curMod = (uint8_t)mod;
            int found = 0;
            for (int i = 0; i < heldCount; i++) if (held[i] == (uint8_t)k) { found = 1; break; }
            if (!found && heldCount < 6) held[heldCount++] = (uint8_t)k;
            uint8_t rpt[8] = {0};
            rpt[0] = curMod;
            for (int i = 0; i < heldCount; i++) rpt[2 + i] = held[i];
            send_hid_report(fd, rpt, sizeof(rpt));
            printf("OK\n"); fflush(stdout);
            continue;
        }
    }

    memset(&ev, 0, sizeof(ev));
    ev.type = UHID_DESTROY;
    write_event(fd, &ev);
    close(fd);
    return 0;
}
