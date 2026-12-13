// SPDX-License-Identifier: GPL-3.0-or-later

// ikernel linked against glibc instead of bionic (scripts/build-ikernel-linux.sh): the few
// places where glibc asks the Linux kernel for a system call that an Android app's seccomp
// filter does not allow (bionic never makes them), answered as bionic would.
#include <sys/socket.h>

// glibc's accept(2) is the accept system call; bionic's is accept4 with no flags, and an app's
// filter allows only accept4.
extern "C" int accept(int fd, struct sockaddr* addr, socklen_t* len) {
  return accept4(fd, addr, len, 0);
}
