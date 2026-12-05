/*
 * 作者：sky言午
 */

/*
 * vmouse —— 虚拟 HID 鼠标守护进程
 *
 * 通过 /dev/uhid 向内核注册一个真实 USB HID 鼠标设备（3 键 + 滚轮 + 相对 X/Y）。
 * 内核识别后即为系统级外接鼠标：系统指针会真实移动、点击会按指针所在位置
 * 分发给上层应用，可拖拽、可拖选、可滚轮，与实体鼠标行为一致。
 *
 * 由 Shizuku 以 shell 身份常驻运行，通过 stdin 接收逐行指令：
 *   mv  <dx> <dy>        相对移动（保持当前按键状态）
 *   btn <mask>           设置按键状态（bit0 左键 / bit1 右键 / bit2 中键）
 *   click <mask>         按下 + 保持 60ms + 抬起（单击/双击的实际落点）
 *   down <mask>          按下（长按拖拽用）
 *   up                   抬起所有键
 *   whl <delta>          滚轮（正数向上）
 *   quit                 销毁设备并退出
 *
 * 编译（arm64，静态）：
 *   aarch64-linux-android30-clang -O2 -static -o libvmouse.so vmouse.c
 */

#include <linux/uhid.h>
#include <linux/input.h>
#include <fcntl.h>
#include <unistd.h>
#include <string.h>
#include <stdio.h>
#include <stdlib.h>
#include <errno.h>
#include <stdint.h>
#include <poll.h>
#include <time.h>

/*
 * 标准 USB HID 鼠标报告描述符：
 *   byte0 = 按键位（bit0..bit2 = 左/右/中，高 5 位常量填充）
 *   byte1 = X 相对位移（-127..127）
 *   byte2 = Y 相对位移
 *   byte3 = 滚轮（-127..127）
 */
static const uint8_t hid_mouse_desc[] = {
    0x05, 0x01,                     /* Usage Page (Generic Desktop) */
    0x09, 0x02,                     /* Usage (Mouse) */
    0xA1, 0x01,                     /* Collection (Application) */
    0x09, 0x01,                     /*   Usage (Pointer) */
    0xA1, 0x00,                     /*   Collection (Physical) */
    0x05, 0x09,                     /*     Usage Page (Button) */
    0x19, 0x01,                     /*     Usage Minimum (1) */
    0x29, 0x05,                     /*     Usage Maximum (5) */
    0x15, 0x00,                     /*     Logical Minimum (0) */
    0x25, 0x01,                     /*     Logical Maximum (1) */
    0x95, 0x05,                     /*     Report Count (5) */
    0x75, 0x01,                     /*     Report Size (1) */
    0x81, 0x02,                     /*     Input (Data,Var,Abs) */
    0x95, 0x01,                     /*     Report Count (1) */
    0x75, 0x03,                     /*     Report Size (3) */
    0x81, 0x01,                     /*     Input (Const) —— 填充位 */
    0x05, 0x01,                     /*     Usage Page (Generic Desktop) */
    0x09, 0x30,                     /*     Usage (X) */
    0x09, 0x31,                     /*     Usage (Y) */
    0x09, 0x38,                     /*     Usage (Wheel) */
    0x15, 0x81,                     /*     Logical Minimum (-127) */
    0x25, 0x7F,                     /*     Logical Maximum (127) */
    0x75, 0x08,                     /*     Report Size (8) */
    0x95, 0x03,                     /*     Report Count (3) */
    0x81, 0x06,                     /*     Input (Data,Var,Rel) */
    0xC0,                           /*   End Collection */
    0xC0                            /* End Collection */
};

static int write_event(int fd, struct uhid_event *ev) {
    ssize_t n = write(fd, ev, sizeof(*ev));
    if (n < 0) { perror("write /dev/uhid"); return -1; }
    return 0;
}

static int send_report(int fd, uint8_t buttons, int8_t dx, int8_t dy, int8_t wheel) {
    struct uhid_event ev;
    memset(&ev, 0, sizeof(ev));
    ev.type = UHID_INPUT2;
    ev.u.input2.size = 4;
    ev.u.input2.data[0] = buttons;
    ev.u.input2.data[1] = (uint8_t)(int8_t)dx;
    ev.u.input2.data[2] = (uint8_t)(int8_t)dy;
    ev.u.input2.data[3] = (uint8_t)(int8_t)wheel;
    return write_event(fd, &ev);
}

/* 毫秒级睡眠（避免 busy loop） */
static void sleep_ms(long ms) {
    struct timespec ts;
    ts.tv_sec = ms / 1000;
    ts.tv_nsec = (ms % 1000) * 1000000L;
    nanosleep(&ts, NULL);
}

static int8_t clamp8(int v) {
    if (v > 127) return 127;
    if (v < -127) return -127;
    return (int8_t)v;
}

int main(void) {
    int fd = open("/dev/uhid", O_RDWR | O_CLOEXEC);
    if (fd < 0) { perror("open /dev/uhid"); return 1; }

    struct uhid_event ev;
    memset(&ev, 0, sizeof(ev));
    ev.type = UHID_CREATE2;
    strncpy((char *)ev.u.create2.name, "Virtual Mouse", sizeof(ev.u.create2.name) - 1);
    strncpy((char *)ev.u.create2.phys, "uhid/vmouse", sizeof(ev.u.create2.phys) - 1);
    ev.u.create2.rd_size = sizeof(hid_mouse_desc);
    memcpy(ev.u.create2.rd_data, hid_mouse_desc, sizeof(hid_mouse_desc));
    ev.u.create2.bus = BUS_USB;
    ev.u.create2.vendor = 0x1234;
    ev.u.create2.product = 0x5679;
    ev.u.create2.version = 1;
    ev.u.create2.country = 0;
    if (write_event(fd, &ev) < 0) return 1;

    /* 等待内核完成设备注册 */
    for (;;) {
        ssize_t n = read(fd, &ev, sizeof(ev));
        if (n < 0) { if (errno == EINTR) continue; perror("read"); return 1; }
        if (ev.type == UHID_START) break;
    }

    /* 排空 UHID_OUTPUT（部分机型会下发 LED 类输出报告，不读会堵住输入通道） */
    struct pollfd pfd; pfd.fd = fd; pfd.events = POLLIN;
    while (poll(&pfd, 1, 0) > 0) { if (read(fd, &ev, sizeof(ev)) < 0) break; }

    /* 先上报一次全 0 的初始状态，确保设备处于已知状态 */
    send_report(fd, 0, 0, 0, 0);
    sleep_ms(30);

    printf("READY\n");
    fflush(stdout);

    uint8_t buttons = 0;
    char line[256];

    while (fgets(line, sizeof(line), stdin)) {
        long a = 0, b = 0;

        if (strncmp(line, "quit", 4) == 0) break;

        if (strncmp(line, "mv ", 3) == 0) {
            if (sscanf(line, "mv %ld %ld", &a, &b) == 2) {
                /* 单次报告最多 ±127，超出则拆成多份，保证快速拖动不丢位移 */
                int restX = (int)a, restY = (int)b;
                int guard = 0;
                while ((restX != 0 || restY != 0) && guard++ < 64) {
                    int8_t sx = clamp8(restX);
                    int8_t sy = clamp8(restY);
                    send_report(fd, buttons, sx, sy, 0);
                    restX -= sx;
                    restY -= sy;
                    if (restX != 0 || restY != 0) sleep_ms(2);
                }
            }
            continue;
        }

        if (strncmp(line, "btn ", 4) == 0) {
            if (sscanf(line, "btn %ld", &a) == 1) {
                buttons = (uint8_t)(a & 0x07);
                send_report(fd, buttons, 0, 0, 0);
            }
            continue;
        }

        if (strncmp(line, "down ", 5) == 0) {
            if (sscanf(line, "down %ld", &a) == 1) {
                buttons = (uint8_t)((buttons | a) & 0x07);
                send_report(fd, buttons, 0, 0, 0);
            }
            continue;
        }

        if (strncmp(line, "up", 2) == 0) {
            buttons = 0;
            send_report(fd, 0, 0, 0, 0);
            continue;
        }

        if (strncmp(line, "click ", 6) == 0) {
            if (sscanf(line, "click %ld", &a) == 1) {
                buttons = (uint8_t)(a & 0x07);
                send_report(fd, buttons, 0, 0, 0);
                sleep_ms(60);
                buttons = 0;
                send_report(fd, 0, 0, 0, 0);
            }
            continue;
        }

        if (strncmp(line, "whl ", 4) == 0) {
            if (sscanf(line, "whl %ld", &a) == 1) {
                int rest = (int)a;
                int guard = 0;
                while (rest != 0 && guard++ < 64) {
                    int8_t s = clamp8(rest);
                    send_report(fd, buttons, 0, 0, s);
                    rest -= s;
                    if (rest != 0) sleep_ms(2);
                }
            }
            continue;
        }
    }

    send_report(fd, 0, 0, 0, 0);
    memset(&ev, 0, sizeof(ev));
    ev.type = UHID_DESTROY;
    write_event(fd, &ev);
    close(fd);
    return 0;
}
