// SPDX-License-Identifier: GPL-3.0-or-later

// The calls' link to the Android app: a stream socket the app listens on inside the root
// (CallLink.java), which a guest reaches by its path like any local socket (kernel/bsd_net.cpp
// resolves it under the root). One line a message, fields split by tabs, as CallLink.java
// describes them.
#pragma once
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

// Darwin's C library (built without its headers: the values and layouts are Darwin's).
typedef long ssize_t;
extern int socket(int, int, int);
extern int connect(int, const void*, unsigned);
extern int setsockopt(int, int, int, const void*, unsigned);
extern ssize_t read(int, void*, size_t);
extern ssize_t write(int, const void*, size_t);
extern int close(int);
extern unsigned sleep(unsigned);
extern void exit(int) __attribute__((noreturn));
extern size_t strlen(const char*);
extern int snprintf(char*, size_t, const char*, ...);
#define AF_UNIX 1
#define SOCK_STREAM 1
#define SOL_SOCKET 0xffff
#define SO_NOSIGPIPE 0x1022
struct sockaddr_un {
  uint8_t sun_len;
  uint8_t sun_family;
  char sun_path[104];
};

#define CALLS_SOCKET "/private/var/idroid/calls.sock"

// A connection to the app, or -1 when it is not listening.
static inline int calls_connect(void) {
  struct sockaddr_un a = {sizeof a, AF_UNIX, CALLS_SOCKET};
  int fd = socket(AF_UNIX, SOCK_STREAM, 0);
  if (fd < 0) return -1;
  int on = 1;
  setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &on, sizeof on);
  if (connect(fd, (struct sockaddr*)&a, sizeof a) != 0) {
    close(fd);
    return -1;
  }
  return fd;
}

// Writes the whole line; false when the app has gone.
static inline bool calls_send(int fd, const char* line) {
  size_t n = strlen(line);
  while (n) {
    ssize_t w = write(fd, line, n);
    if (w <= 0) return false;
    line += w;
    n -= (size_t)w;
  }
  return true;
}
