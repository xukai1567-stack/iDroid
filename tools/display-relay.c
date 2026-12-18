// SPDX-License-Identifier: GPL-3.0-or-later

// The display link's relay (kernel/display_link.h): carries the link's packets, with the file
// descriptors they hold, between a host that cannot connect to the app's socket and the app.
// The host makes a socket pair and runs this as the app's user with one end inherited:
//
//   run-as io.github.xukai1567.idroid <this> FD
//
// (the app's package carries it as lib/arm64-v8a/libidroidrelay.so, a file any user may run).
// It connects to the app's socket and ends when either side does.
#include <errno.h>
#include <poll.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#include "../kernel/display_link.h"

enum { kMaxFds = 64 };

// A fence the app handed us can hit the relay's own limit on descriptors in flight.
// The relay has its own thread, so settle that fence before forwarding the release.
static ssize_t retry_release(int from, int to, char* data, ssize_t size, struct msghdr* msg) {
  if (errno != ETOOMANYREFS || size != sizeof(struct DisplayPacket)) return -1;
  struct DisplayPacket packet;
  memcpy(&packet, data, sizeof packet);
  if (packet.magic != kDisplayReleased || packet.b != kDisplayReleaseFence) return -1;
  struct cmsghdr* c = CMSG_FIRSTHDR(msg);
  if (!c || c->cmsg_level != SOL_SOCKET || c->cmsg_type != SCM_RIGHTS ||
      c->cmsg_len != CMSG_LEN(sizeof(int)) || CMSG_NXTHDR(msg, c))
    return -1;
  int fence;
  memcpy(&fence, CMSG_DATA(c), sizeof fence);
  // Closing either connection must wake the relay even if the fence never signals.
  struct pollfd wait[] = {{fence, POLLIN, 0}, {to, POLLRDHUP, 0}, {from, POLLRDHUP, 0}};
  int ready;
  do ready = poll(wait, 3, -1);
  while (ready < 0 && errno == EINTR);
  if (ready <= 0 || wait[1].revents || wait[2].revents || !(wait[0].revents & POLLIN)) return -1;
  packet.b = 0;
  ssize_t sent;
  do sent = send(to, &packet, sizeof packet, MSG_NOSIGNAL);
  while (sent < 0 && errno == EINTR);
  return sent;
}

// One packet from `from` to `to`. 0 once either end is gone.
static int carry(int from, int to) {
  char data[8192];
  _Alignas(struct cmsghdr) char control[CMSG_SPACE(sizeof(int) * kMaxFds)];
  struct iovec iov = {data, sizeof data};
  struct msghdr msg = {0};
  msg.msg_iov = &iov;
  msg.msg_iovlen = 1;
  msg.msg_control = control;
  msg.msg_controllen = sizeof control;
  ssize_t n;
  do n = recvmsg(from, &msg, MSG_CMSG_CLOEXEC);
  while (n < 0 && errno == EINTR);
  if (n <= 0) return 0;
  // The control data goes on as it came: the descriptors in it are this process's now.
  iov.iov_len = (size_t)n;
  ssize_t sent = -1;
  if (!(msg.msg_flags & (MSG_TRUNC | MSG_CTRUNC))) {
    msg.msg_flags = 0;
    do sent = sendmsg(to, &msg, MSG_NOSIGNAL);
    while (sent < 0 && errno == EINTR);
    if (sent < 0) sent = retry_release(from, to, data, n, &msg);
  }
  for (struct cmsghdr* c = CMSG_FIRSTHDR(&msg); c; c = CMSG_NXTHDR(&msg, c)) {
    if (c->cmsg_level != SOL_SOCKET || c->cmsg_type != SCM_RIGHTS) continue;
    int count = (int)((c->cmsg_len - CMSG_LEN(0)) / sizeof(int));
    for (int i = 0; i < count; ++i) {
      int fd;
      memcpy(&fd, CMSG_DATA(c) + i * sizeof(int), sizeof fd);
      close(fd);
    }
  }
  return sent == n;
}

int main(int argc, char** argv) {
  if (argc < 2) {
    fprintf(stderr, "usage: %s FD\n", argv[0]);
    return 2;
  }
  int host = atoi(argv[1]);
  struct sockaddr_un sa = {0};
  sa.sun_family = AF_UNIX;
  const size_t n = strlen(IDROID_DISPLAY_LINK_NAME);
  memcpy(sa.sun_path + 1, IDROID_DISPLAY_LINK_NAME, n);
  const socklen_t length = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + n);
  for (;;) {  // until the app is there, for as long as the host is
    int app = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
    if (app < 0) return 1;
    if (connect(app, (struct sockaddr*)&sa, length) == 0) {
      struct pollfd p[2] = {{host, POLLIN, 0}, {app, POLLIN, 0}};
      int up = 1;
      while (up) {
        if (poll(p, 2, -1) < 0) {
          if (errno == EINTR) continue;
          break;
        }
        if (p[1].revents) up = carry(app, host) && !(p[1].revents & (POLLHUP | POLLERR) && !(p[1].revents & POLLIN));
        if (up && p[0].revents) {
          if (!carry(host, app)) return 0;  // the host is gone, or the app as it was sent to
        }
      }
      close(app);
      // The app went: the host hears nothing of its frames. It ends this and starts anew.
      return 3;
    }
    const int why = errno;
    close(app);
    struct pollfd p = {host, 0, 0};
    if (poll(&p, 1, 500) > 0 && p.revents & (POLLHUP | POLLERR)) return 0;
    if (why != ECONNREFUSED && why != ENOENT && why != EAGAIN) {
      fprintf(stderr, "display relay: connect: %s\n", strerror(why));
      return 4;
    }
  }
}
