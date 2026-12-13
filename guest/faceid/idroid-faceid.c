// SPDX-License-Identifier: GPL-3.0-or-later

// idroid-faceid: Face ID for iOS's own lock screen, from the phone's face unlock. A library
// that SpringBoard loads (DYLD_INSERT_LIBRARIES in its launchd job, which the app adds while
// "Face ID on iOS's lock screen" is on: GuestFiles.faceId). It serves a Unix socket inside the
// root, /private/var/mobile/idroid-faceid.sock, to the app (FaceIdLink), one line at a time:
//
//   from the app   U   unlock: the phone's face unlock (or its PIN) has just matched
//                  L   lock: the phone's screen went off
//   to the app     S0  iOS's lock screen is away      S1  it is up
//
// The app decides who may unlock (Android's BiometricPrompt); this only does what it is told
// and says when the lock screen comes and goes. There is no iOS passcode to type here: the
// emulated keybag has none (kernel/iokit.cpp, AppleKeyStore), so unlocking is SpringBoard's
// own unlock of its interface, as a swipe up would do it. Nothing here touches iOS's
// passcode, its failed-attempt counters or its blocked state.
//
// Written in C against the Objective-C runtime, like guest/statusd, so that it builds
// without Apple's SDK (scripts/build-faceid-linux.sh). Every class and method is looked up
// at run time; one SpringBoard lacks leaves that step undone and a line in the log.
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

typedef long ssize_t;
typedef uint32_t socklen_t;
typedef struct _opaque_pthread* pthread_t;
struct sockaddr;
struct sockaddr_un {
  uint8_t sun_len, sun_family;
  char sun_path[104];
};
struct pollfd {
  int fd;
  short events, revents;
};
#define AF_UNIX 1
#define SOCK_STREAM 1
#define POLLIN 0x1
#define LOG_ERR 3
#define LOG_NOTICE 5
extern int pthread_create(pthread_t*, const void* attr, void* (*)(void*), void*);
extern void syslog(int, const char*, ...);
extern int socket(int, int, int);
extern int bind(int, const struct sockaddr*, socklen_t);
extern int listen(int, int);
extern int accept(int, struct sockaddr*, socklen_t*);
extern ssize_t read(int, void*, size_t);
extern ssize_t write(int, const void*, size_t);
extern int poll(struct pollfd*, unsigned int, int);
extern int close(int);
extern int unlink(const char*);
extern int chmod(const char*, uint16_t);
extern size_t strlcpy(char*, const char*, size_t);
extern int strcmp(const char*, const char*);
extern const char* getprogname(void);
extern unsigned int sleep(unsigned int);

// libdispatch: the main queue is &_dispatch_main_q (dispatch_get_main_queue() in the SDK).
typedef struct dispatch_queue_s* dispatch_queue_t;
extern struct dispatch_queue_s _dispatch_main_q;
extern void dispatch_async_f(dispatch_queue_t, void*, void (*)(void*));
extern void dispatch_sync_f(dispatch_queue_t, void*, void (*)(void*));

typedef void* id;
typedef void* SEL;
typedef void* Class;
extern Class objc_getClass(const char*);
extern SEL sel_registerName(const char*);
extern Class object_getClass(id);
extern bool class_respondsToSelector(Class, SEL);
extern void objc_msgSend(void);
extern void* objc_autoreleasePoolPush(void);
extern void objc_autoreleasePoolPop(void*);

#define SOCKET_PATH "/private/var/mobile/idroid-faceid.sock"
#define MSG(ret, ...) ((ret (*)(id, SEL, ##__VA_ARGS__))objc_msgSend)
#define S(name) sel_registerName(name)

static bool responds(id obj, const char* sel) {
  return obj && class_respondsToSelector(object_getClass(obj), S(sel));
}

// A class's shared instance (sharedInstance, or sharedController before it), or NULL.
static id shared(const char* cls) {
  Class c = objc_getClass(cls);
  if (!c) return NULL;
  if (responds(c, "sharedInstance")) return MSG(id)(c, S("sharedInstance"));
  if (responds(c, "sharedController")) return MSG(id)(c, S("sharedController"));
  return NULL;
}

// Run on the main queue: SpringBoard's interface is the main thread's.

static void read_locked(void* out) {
  void* pool = objc_autoreleasePoolPush();
  id m = shared("SBLockScreenManager");
  *(int*)out = !m || !responds(m, "isUILocked") ? -1 : MSG(bool)(m, S("isUILocked")) ? 1 : 0;
  objc_autoreleasePoolPop(pool);
}

static void unlock(void* unused) {
  (void)unused;
  void* pool = objc_autoreleasePoolPush();
  id m = shared("SBLockScreenManager");
  bool done = false;
  // SpringBoard's own unlock of its interface (the source a swipe up gives; options none).
  if (responds(m, "unlockUIFromSource:withOptions:"))
    done = MSG(bool, int, id)(m, S("unlockUIFromSource:withOptions:"), 0, NULL);
  // The cover sheet (the lock screen since iOS 11) put away, where that alone is the unlock.
  if (!done) {
    id cover = shared("SBCoverSheetPresentationManager");
    if (responds(cover, "setCoverSheetPresented:animated:withCompletion:")) {
      MSG(void, bool, bool, id)(cover, S("setCoverSheetPresented:animated:withCompletion:"), false, true, NULL);
      done = true;
    }
  }
  if (!done) syslog(LOG_NOTICE, "idroid-faceid: no way to unlock in this SpringBoard");
  objc_autoreleasePoolPop(pool);
}

static void lock(void* unused) {
  (void)unused;
  void* pool = objc_autoreleasePoolPush();
  id m = shared("SBLockScreenManager");
  if (responds(m, "lockUIFromSource:withOptions:"))
    MSG(void, int, id)(m, S("lockUIFromSource:withOptions:"), 1, NULL);  // as the side button
  else
    syslog(LOG_NOTICE, "idroid-faceid: no way to lock in this SpringBoard");
  objc_autoreleasePoolPop(pool);
}

static int locked_now(void) {
  int v = -1;
  dispatch_sync_f(&_dispatch_main_q, &v, read_locked);
  return v;
}

static bool say(int fd, int locked) {
  char line[4] = {'S', locked ? '1' : '0', '\n', 0};
  return write(fd, line, 3) == 3;
}

static void serve_client(int fd) {
  int sent = locked_now();
  if (sent >= 0 && !say(fd, sent)) return;
  char buf[64];
  for (;;) {
    struct pollfd p = {fd, POLLIN, 0};
    int r = poll(&p, 1, 300);
    if (r < 0) return;
    if (r > 0) {
      ssize_t n = read(fd, buf, sizeof buf);
      if (n <= 0) return;
      for (ssize_t i = 0; i < n; i++) {
        if (buf[i] == 'U') dispatch_async_f(&_dispatch_main_q, NULL, unlock);
        else if (buf[i] == 'L') dispatch_async_f(&_dispatch_main_q, NULL, lock);
      }
    }
    int now = locked_now();
    if (now >= 0 && now != sent) {
      if (!say(fd, now)) return;
      sent = now;
    }
  }
}

static void* serve(void* arg) {
  (void)arg;
  sleep(2);  // SpringBoard's main queue running before the first question to it
  int fd = socket(AF_UNIX, SOCK_STREAM, 0);
  struct sockaddr_un a = {.sun_len = sizeof a, .sun_family = AF_UNIX};
  strlcpy(a.sun_path, SOCKET_PATH, sizeof a.sun_path);
  unlink(SOCKET_PATH);
  if (fd < 0 || bind(fd, (struct sockaddr*)&a, sizeof a) || listen(fd, 1)) {
    syslog(LOG_ERR, "idroid-faceid: cannot serve %s", SOCKET_PATH);
    return NULL;
  }
  chmod(SOCKET_PATH, 0600);
  for (;;) {
    int c = accept(fd, NULL, NULL);
    if (c < 0) continue;
    serve_client(c);
    close(c);
  }
  return NULL;
}

__attribute__((constructor)) static void start(void) {
  const char* me = getprogname();
  if (!me || strcmp(me, "SpringBoard")) return;  // only SpringBoard, not what it may start
  pthread_t t;
  if (pthread_create(&t, NULL, serve, NULL)) syslog(LOG_ERR, "idroid-faceid: no thread");
  else syslog(LOG_NOTICE, "idroid-faceid: loaded");
}
