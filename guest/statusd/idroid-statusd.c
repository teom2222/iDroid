// SPDX-License-Identifier: GPL-3.0-or-later

// idroid-statusd: the status bar's Wi-Fi, cellular, carrier and Bluetooth items, from
// Android. The app (NetState) connects to a Unix socket this daemon serves inside the root,
// /private/var/mobile/idroid-status.sock, and writes one line whenever Android's state
// changes (all fields tab-separated, the line ends in '\n'):
//
//   IDST1 wifi wifiBars cell cellBars net bt airplane carrier ssid
//
//   wifi      0 not connected, 1 connected        wifiBars 0..3
//   cell      0 no SIM, 1 no service, 2 in service cellBars 0..4
//   net       "" (none), 2g, 3g, 4g, lte, lte+, 5g  the data network's badge
//   bt        0 off, 1 on, 2 a device connected   airplane 0 or 1
//   carrier   the network operator's name        ssid  (unused: the status bar shows none)
//
// Each line becomes the status bar overrides that `simctl status_bar override` sets in the
// simulator: SystemStatus's "status-bar-overrides" domain (STStatusBarOverridesStatusDomain
// Publisher), which SpringBoard merges over what its own publishers say. When the app's
// connection ends the overrides are cleared and iOS's own items come back.
//
// Written in C against the Objective-C runtime (objc_msgSend cast to each method's type)
// so that it builds without Apple's SDK (scripts/build-statusd-linux.sh). Every class and
// method is looked up at run time: a firmware without them gets a line in the log and an
// exit of 0, which its launchd job does not restart.
//
// Sources for the names and numbers used here (iOS 18 runtime headers, simctl's own use of
// the domain in x86sim, the iOS 27 SystemStatus symbol diff) are in guest/statusd/README.md.
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

// No SDK: what this uses of libSystem, libobjc and CoreFoundation is declared here, with
// Darwin's values and layouts (the compiler's own stdint.h and the like aside).
typedef long ssize_t;
typedef uint32_t socklen_t;
typedef struct _opaque_pthread* pthread_t;
struct sockaddr;
struct sockaddr_un {
  uint8_t sun_len, sun_family;
  char sun_path[104];
};
#define AF_UNIX 1
#define SOCK_STREAM 1
#define RTLD_NOW 2
#define SIGPIPE 13
#define SIG_IGN ((void (*)(int))1)
#define LOG_ERR 3
#define LOG_NOTICE 5
extern void* dlopen(const char*, int);
extern char* dlerror(void);
extern int pthread_create(pthread_t*, const void* attr, void* (*)(void*), void*);
extern void (*signal(int, void (*)(int)))(int);
extern void syslog(int, const char*, ...);
extern int socket(int, int, int);
extern int bind(int, const struct sockaddr*, socklen_t);
extern int listen(int, int);
extern int accept(int, struct sockaddr*, socklen_t*);
extern ssize_t read(int, void*, size_t);
extern int close(int);
extern int unlink(const char*);
extern int chmod(const char*, uint16_t);
extern long atol(const char*);
extern char* strsep(char**, const char*);
extern size_t strlcpy(char*, const char*, size_t);
extern int strcmp(const char*, const char*);
extern void* memchr(const void*, int, size_t);
extern void* memmove(void*, const void*, size_t);
extern void exit(int) __attribute__((noreturn));
extern void dispatch_main(void) __attribute__((noreturn));

// The runtime's interface, as libobjc.A.dylib exports it.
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
// CoreFoundation's strings are NSStrings (toll-free bridged).
extern id CFStringCreateWithCString(void* alloc, const char* s, uint32_t encoding);
extern void CFRelease(id);

#define kCFStringEncodingUTF8 0x08000100u
#define SOCKET_PATH "/private/var/mobile/idroid-status.sock"
#define SYSTEM_STATUS "/System/Library/PrivateFrameworks/SystemStatus.framework/SystemStatus"

// A message of the given type: MSG(id, id, long long)(obj, "sel:", arg).
#define MSG(ret, ...) ((ret (*)(id, SEL, ##__VA_ARGS__))objc_msgSend)
#define S(name) sel_registerName(name)

typedef long long NSInteger;

// The STStatusBarDataNetworkStatus values (x86sim's simctl status_bar: 0 unavailable,
// 1 disabled, 2 disconnected, 3 searching, 4 warning, 5 connected).
enum { kUnavailable = 0, kSearching = 3, kConnected = 5 };

static Class gPublisherClass, gOverrides, gEntry, gWifi, gCell, gBluetooth;
static id gPublisher;

struct State {
  int wifi, wifi_bars, cell, cell_bars, bt, airplane;
  char net[8], carrier[64];
};

static int clamp(long v, int lo, int hi) { return v < lo ? lo : v > hi ? hi : (int)v; }

static bool responds(Class cls, const char* sel) {
  return cls && class_respondsToSelector(object_getClass(cls), S(sel));
}

// STStatusBarDataCellularType for the badge (x86sim: 4 UMTS, 5 4G, 6 LTE, 9 LTE+, 10 5G).
static NSInteger cellular_type(const char* net) {
  static const struct { const char* name; NSInteger type; } types[] = {
      {"3g", 4}, {"4g", 5}, {"lte", 6}, {"lte+", 9}, {"5g", 10},
  };
  for (size_t i = 0; i < sizeof types / sizeof *types; ++i)
    if (!strcmp(net, types[i].name)) return types[i].type;
  return 0;  // 2G and unknown: no badge (the 2G numbers were not found)
}

static id disabled(Class cls) { return MSG(id)(cls, S("disabledEntry")); }

static id wifi_entry(const struct State* s) {
  if (!s->wifi) return disabled(gWifi);
  return MSG(id, NSInteger, NSInteger, bool, NSInteger, NSInteger, bool)(
      gWifi, S("entryWithType:status:lowDataMode:rawValue:displayValue:displayRawValue:"),
      0, kConnected, false, s->wifi_bars, s->wifi_bars, false);
}

static id cell_entry(const struct State* s) {
  if (!s->cell) return disabled(gCell);
  NSInteger status = s->cell == 2 ? kConnected : kSearching, type = cellular_type(s->net);
  id name = CFStringCreateWithCString(NULL, s->carrier, kCFStringEncodingUTF8);
  id e = NULL;
  // iOS 27 added the suffix string (and dropped the call site of the older form); either is
  // used, whichever the firmware has.
  const char* v27 = "entryWithType:stringValue:suffixStringValue:crossfadeStringValue:badgeStringValue:"
      "wifiCalling:callForwarding:showsSOSWhenDisabled:sosAvailable:isBootstrapCellular:status:"
      "lowDataMode:rawValue:displayValue:displayRawValue:";
  const char* v18 = "entryWithType:stringValue:crossfadeStringValue:badgeStringValue:"
      "wifiCalling:callForwarding:showsSOSWhenDisabled:sosAvailable:isBootstrapCellular:status:"
      "lowDataMode:rawValue:displayValue:displayRawValue:";
  if (responds(gCell, v27))
    e = MSG(id, NSInteger, id, id, id, id, bool, bool, bool, bool, bool, NSInteger, bool, NSInteger, NSInteger, bool)(
        gCell, S(v27), type, name, NULL, NULL, NULL, false, false, false, false, false, status, false,
        s->cell_bars, s->cell_bars, false);
  else if (responds(gCell, v18))
    e = MSG(id, NSInteger, id, id, id, bool, bool, bool, bool, bool, NSInteger, bool, NSInteger, NSInteger, bool)(
        gCell, S(v18), type, name, NULL, NULL, false, false, false, false, false, status, false,
        s->cell_bars, s->cell_bars, false);
  if (name) CFRelease(name);
  return e;
}

static id bluetooth_entry(const struct State* s) {
  // STStatusBarBluetoothState 0..2; 1 on, 2 connected is this daemon's reading of them.
  if (!s->bt || !responds(gBluetooth, "entryWithState:batteryEntry:")) return disabled(gBluetooth);
  return MSG(id, NSInteger, id)(gBluetooth, S("entryWithState:batteryEntry:"), s->bt, NULL);
}

// Publishes `s` as the overrides; NULL: none (iOS's own items again).
static void publish(const struct State* s) {
  void* pool = objc_autoreleasePoolPush();
  if (!gPublisher) gPublisher = MSG(id)(MSG(id)(gPublisherClass, S("alloc")), S("init"));
  id data = MSG(id)(MSG(id)(gOverrides, S("alloc")), S("init"));
  if (s && data) {
    struct { const char* key; id entry; } entries[] = {
        {"wifiEntry", wifi_entry(s)},
        {"cellularEntry", cell_entry(s)},
        {"bluetoothEntry", bluetooth_entry(s)},
        {"airplaneModeEntry", s->airplane ? MSG(id)(gEntry, S("entry")) : disabled(gEntry)},
    };
    for (size_t i = 0; i < sizeof entries / sizeof *entries; ++i) {
      if (!entries[i].entry) continue;
      id key = CFStringCreateWithCString(NULL, entries[i].key, kCFStringEncodingUTF8);
      MSG(void, id, id)(data, S("setEntry:forKey:"), entries[i].entry, key);
      CFRelease(key);
    }
  }
  if (gPublisher && data) MSG(void, id)(gPublisher, S("setData:"), data);
  if (data) MSG(void)(data, S("release"));
  objc_autoreleasePoolPop(pool);
}

// One line of the app's: false if it is not one.
static bool parse(char* line, struct State* s) {
  char* f[10];
  int n = 0;
  for (char* p = line; n < 10 && p;) f[n++] = strsep(&p, "\t");
  if (n < 9 || strcmp(f[0], "IDST1")) return false;
  s->wifi = clamp(atol(f[1]), 0, 1);
  s->wifi_bars = clamp(atol(f[2]), 0, 3);
  s->cell = clamp(atol(f[3]), 0, 2);
  s->cell_bars = clamp(atol(f[4]), 0, 4);
  strlcpy(s->net, f[5], sizeof s->net);
  s->bt = clamp(atol(f[6]), 0, 2);
  s->airplane = clamp(atol(f[7]), 0, 1);
  strlcpy(s->carrier, f[8], sizeof s->carrier);
  return true;
}

static void serve_client(int c) {
  char buf[512];
  size_t have = 0;
  bool published = false;
  for (;;) {
    ssize_t n = read(c, buf + have, sizeof buf - 1 - have);
    if (n <= 0) break;
    have += (size_t)n;
    buf[have] = 0;
    char* nl;
    while ((nl = memchr(buf, '\n', have))) {
      *nl = 0;
      struct State s;
      if (parse(buf, &s)) {
        publish(&s);
        published = true;
      }
      have -= (size_t)(nl + 1 - buf);
      memmove(buf, nl + 1, have);
    }
    if (have == sizeof buf - 1) have = 0;  // a line too long: dropped
  }
  if (published) publish(NULL);
}

static void* serve(void* arg) {
  (void)arg;
  int fd = socket(AF_UNIX, SOCK_STREAM, 0);
  struct sockaddr_un a = {.sun_len = sizeof a, .sun_family = AF_UNIX};
  strlcpy(a.sun_path, SOCKET_PATH, sizeof a.sun_path);
  unlink(SOCKET_PATH);
  if (fd < 0 || bind(fd, (struct sockaddr*)&a, sizeof a) || listen(fd, 1)) {
    syslog(LOG_ERR, "idroid-statusd: cannot serve %s", SOCKET_PATH);
    exit(0);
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

int main(void) {
  signal(SIGPIPE, SIG_IGN);
  if (!dlopen(SYSTEM_STATUS, RTLD_NOW)) {
    syslog(LOG_NOTICE, "idroid-statusd: no SystemStatus: %s", dlerror());
    return 0;
  }
  gPublisherClass = objc_getClass("STStatusBarOverridesStatusDomainPublisher");
  gOverrides = objc_getClass("STMutableStatusBarOverridesStatusDomainData");
  gEntry = objc_getClass("STStatusBarDataEntry");
  gWifi = objc_getClass("STStatusBarDataWifiEntry");
  gCell = objc_getClass("STStatusBarDataCellularEntry");
  gBluetooth = objc_getClass("STStatusBarDataBluetoothEntry");
  if (!gPublisherClass || !gOverrides || !gEntry || !gWifi || !gCell || !gBluetooth ||
      !responds(gWifi, "entryWithType:status:lowDataMode:rawValue:displayValue:displayRawValue:") ||
      !class_respondsToSelector(gOverrides, S("setEntry:forKey:"))) {
    syslog(LOG_NOTICE, "idroid-statusd: this firmware's status bar has no overrides as expected; exiting");
    return 0;
  }
  pthread_t t;
  if (pthread_create(&t, NULL, serve, NULL)) return 0;
  dispatch_main();  // SystemStatus's XPC connection may answer on the main queue
}
