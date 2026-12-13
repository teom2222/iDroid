// SPDX-License-Identifier: GPL-3.0-or-later

// Android's phone calls in iOS's own call screen: a CallKit provider (CXProvider) that the
// Android app (CallLink.java, CallService.java) tells about its calls over a local socket,
// and whose actions (answer, end, mute, hold, keypad tones, a call started in iOS) go back
// to Android, which does them on the real call. iOS here has no modem (CommCenter cannot
// run), so this is the only way a call reaches iOS's call screen, its Recents and Contacts.
//
// callservicesd takes a provider whose signing identifier names an app with the voip
// background mode, or whose com.apple.callkit entitlement lists private-provider-api
// (entitlements.plist): this daemon is signed as the hidden app DailyCalls.app
// (app.m), which iOS's Recents and Contacts open to call a number again, and has the
// entitlement too. launchd runs it (the app adds its job, GuestFiles.java), with callservicesd
// back on. Where CallKit is missing it says so and exits for good (KeepAlive only on a
// failure), and the Android app keeps its own call screen: it uses iOS's only for a call this
// says it showed.
#import "runtime.h"
#include "link.h"

extern void* malloc(size_t);
extern void free(void*);
extern char* strdup(const char*);
extern int strcmp(const char*, const char*);
extern long strtol(const char*, char**, int);
extern void* memchr(const void*, int, size_t);
extern void* memmove(void*, const void*, size_t);

enum { kMaxCalls = 8, kPending = -1 };

// A call iOS knows. id: Android's number for it (CallLink), kPending for one started in iOS
// that Android has not reported yet.
struct Call {
  bool used;
  int id;
  NSUUID* uuid;
  bool outgoing, connected, held, endedHere;
};

static struct Call g_calls[kMaxCalls];
static int g_fd = -1;  // the link, on the main queue
static CXProvider* g_provider;
static CXCallController* g_controller;
static int g_speaker = -1;  // the route last sent or heard: 1 speaker, 0 another, -1 not known

static void send_line(const char* line) {
  if (g_fd >= 0 && !calls_send(g_fd, line)) NSLog(@"idroid-calls: the app has gone");
}

static void send_id(const char* what, int cid) {
  char line[64];
  snprintf(line, sizeof line, "%s\t%d\n", what, cid);
  send_line(line);
}

static struct Call* by_id(int cid) {
  for (int i = 0; i < kMaxCalls; ++i)
    if (g_calls[i].used && g_calls[i].id == cid) return &g_calls[i];
  return NULL;
}

static struct Call* by_uuid(NSUUID* uuid) {
  for (int i = 0; i < kMaxCalls; ++i)
    if (g_calls[i].used && [g_calls[i].uuid isEqual:(id)uuid]) return &g_calls[i];
  return NULL;
}

static struct Call* add_call(int cid, NSUUID* uuid, bool outgoing) {
  for (int i = 0; i < kMaxCalls; ++i)
    if (!g_calls[i].used) {
      g_calls[i] = (struct Call){true, cid, (NSUUID*)[(id)uuid retain], outgoing, false, false, false};
      return &g_calls[i];
    }
  return NULL;
}

static void drop(struct Call* c) {
  [(id)c->uuid release];
  *c = (struct Call){0};
}

static CXHandle* phone_handle(const char* number) {
  return [[[cls("CXHandle") alloc] initWithType:CXHandleTypePhoneNumber
                                          value:[NSString stringWithUTF8String:number]] autorelease];
}

// Asks CallKit for an action on a call, as if iOS's screen had asked: how a change Android
// made (answered or held there) reaches the call screen. The delegate sees the call already
// in that state and sends nothing back.
static void request(CXAction* action) {
  CXTransaction* t = [[cls("CXTransaction") alloc] initWithAction:action];
  [g_controller requestTransaction:t completion:^(NSError* e) {
    if (e) NSLog(@"idroid-calls: a transaction failed: %ld", (long)[e code]);
  }];
  [(id)t release];
  [(id)action release];
}

// ---- from Android ----

static void incoming(int cid, const char* number, const char* name) {
  if (by_id(cid)) return;
  NSUUID* uuid = [[NSUUID alloc] init];
  struct Call* c = add_call(cid, uuid, false);
  if (!c) {
    send_id("failed", cid);
    [(id)uuid release];
    return;
  }
  CXCallUpdate* u = [[cls("CXCallUpdate") alloc] init];
  [u setRemoteHandle:phone_handle(number)];
  if (*name) [u setLocalizedCallerName:[NSString stringWithUTF8String:name]];
  [u setHasVideo:NO];
  [u setSupportsHolding:YES];
  [u setSupportsGrouping:NO];
  [u setSupportsUngrouping:NO];
  [u setSupportsDTMF:YES];
  [g_provider reportNewIncomingCallWithUUID:uuid update:u completion:^(NSError* e) {
    long code = e ? (long)[e code] : 0;
    dispatch_async(dispatch_get_main_queue(), ^{
      struct Call* c = by_id(cid);
      if (!code) {
        send_id("shown", cid);
        return;
      }
      // Refused (Do Not Disturb, blocked, too many calls...): Android shows it itself.
      NSLog(@"idroid-calls: call %d refused: %ld", cid, code);
      send_id("failed", cid);
      if (c) drop(c);
    });
  }];
  [(id)u release];
  [(id)uuid release];
}

static void outgoing(int cid, const char* number) {
  if (by_id(cid)) return;
  // One iOS started (the Recents, Contacts, the hidden app) and Android now reports.
  for (int i = 0; i < kMaxCalls; ++i) {
    struct Call* c = &g_calls[i];
    if (!c->used || c->id != kPending) continue;
    c->id = cid;
    send_id("shown", cid);
    if (c->endedHere) send_id("end", cid);
    return;
  }
  NSUUID* uuid = [[NSUUID alloc] init];
  if (!add_call(cid, uuid, true)) {
    send_id("failed", cid);
    [(id)uuid release];
    return;
  }
  CXStartCallAction* start = [[cls("CXStartCallAction") alloc] initWithCallUUID:uuid handle:phone_handle(number)];
  CXTransaction* t = [[cls("CXTransaction") alloc] initWithAction:(CXAction*)start];
  [g_controller requestTransaction:t completion:^(NSError* e) {
    long code = e ? (long)[e code] : 0;
    dispatch_async(dispatch_get_main_queue(), ^{
      struct Call* c = by_id(cid);
      if (!code) {
        send_id("shown", cid);
        return;
      }
      NSLog(@"idroid-calls: outgoing call %d refused: %ld", cid, code);
      send_id("failed", cid);
      if (c) drop(c);
    });
  }];
  [(id)t release];
  [(id)start release];
  [(id)uuid release];
}

static void state(int cid, const char* s) {
  struct Call* c = by_id(cid);
  if (!c) return;
  if (!strcmp(s, "active")) {
    if (c->held) {
      c->held = false;
      CXSetHeldCallAction* a = [[cls("CXSetHeldCallAction") alloc] initWithCallUUID:c->uuid onHold:NO];
      request((CXAction*)a);
    }
    if (c->connected) return;
    c->connected = true;
    if (c->outgoing) [g_provider reportOutgoingCallWithUUID:c->uuid connectedAtDate:nil];
    else request([[cls("CXAnswerCallAction") alloc] initWithCallUUID:c->uuid]);  // answered on Android
  } else if (!strcmp(s, "held")) {
    if (c->held) return;
    c->held = true;
    request([[cls("CXSetHeldCallAction") alloc] initWithCallUUID:c->uuid onHold:YES]);
  } else if (!strcmp(s, "ended")) {
    if (!c->endedHere)
      [g_provider reportCallWithUUID:c->uuid endedAtDate:nil
                              reason:c->connected || c->outgoing ? CXCallEndedReasonRemoteEnded
                                                                 : CXCallEndedReasonUnanswered];
    drop(c);
  }
}

static bool any_connected(void) {
  for (int i = 0; i < kMaxCalls; ++i)
    if (g_calls[i].used && g_calls[i].connected) return true;
  return false;
}

// Android's audio route, so that iOS's speaker button shows it.
static void route(const char* r) {
  int speaker = !strcmp(r, "speaker");
  if (speaker == g_speaker || !any_connected()) return;
  g_speaker = speaker;
  id session = cls("AVAudioSession");
  if (session)
    [[session sharedInstance] overrideOutputAudioPort:speaker ? AVAudioSessionPortOverrideSpeaker
                                                              : AVAudioSessionPortOverrideNone
                                                error:NULL];
}

// One line from Android (modified in place: its fields split at the tabs).
static void handle(char* line) {
  char* f[4] = {line, "", "", ""};
  for (int n = 1; n < 4; ++n) {
    char* tab = memchr(f[n - 1], '\t', strlen(f[n - 1]));
    if (!tab) break;
    *tab = 0;
    f[n] = tab + 1;
  }
  int cid = (int)strtol(f[1], NULL, 10);
  if (!strcmp(f[0], "incoming")) incoming(cid, f[2], f[3]);
  else if (!strcmp(f[0], "outgoing")) outgoing(cid, f[2]);
  else if (!strcmp(f[0], "state")) state(cid, f[2]);
  else if (!strcmp(f[0], "route")) route(f[1]);
}

// The app went away: iOS's screen no longer shows its calls (Android's shows them now).
static void link_lost(void) {
  for (int i = 0; i < kMaxCalls; ++i)
    if (g_calls[i].used) {
      if (!g_calls[i].endedHere)
        [g_provider reportCallWithUUID:g_calls[i].uuid endedAtDate:nil reason:CXCallEndedReasonFailed];
      drop(&g_calls[i]);
    }
  g_speaker = -1;
}

// Connects to the app, again whenever it goes, and hands its lines to the main queue.
static void serve_link(void) {
  dispatch_async(dispatch_get_global_queue(0, 0), ^{
    static char buf[4096];
    for (;;) {
      int fd = calls_connect();
      if (fd < 0) {
        sleep(2);
        continue;
      }
      dispatch_async(dispatch_get_main_queue(), ^{
        g_fd = fd;
        send_line("hello\t1\n");
        NSLog(@"idroid-calls: connected to the app");
      });
      size_t have = 0;
      for (;;) {
        ssize_t n = read(fd, buf + have, sizeof buf - 1 - have);
        if (n <= 0) break;
        have += (size_t)n;
        char* nl;
        while ((nl = memchr(buf, '\n', have))) {
          *nl = 0;
          char* line = strdup(buf);
          dispatch_async(dispatch_get_main_queue(), ^{
            handle(line);
            free(line);
          });
          have -= (size_t)(nl + 1 - buf);
          memmove(buf, nl + 1, have);
        }
        if (have == sizeof buf - 1) have = 0;  // a line longer than any message: dropped
      }
      dispatch_async(dispatch_get_main_queue(), ^{
        if (g_fd == fd) g_fd = -1;
        close(fd);
        link_lost();
      });
      sleep(1);
    }
  });
}

// ---- from iOS (CXProviderDelegate) ----

@interface DCDelegate : NSObject
@end

@implementation DCDelegate

- (void)providerDidBegin:(CXProvider*)p {
  NSLog(@"idroid-calls: CallKit took the provider");
}

// CallKit dropped every call (callservicesd started again): Android's screen takes them.
- (void)providerDidReset:(CXProvider*)p {
  NSLog(@"idroid-calls: CallKit reset");
  for (int i = 0; i < kMaxCalls; ++i)
    if (g_calls[i].used) drop(&g_calls[i]);
  send_line("reset\n");
}

- (void)provider:(CXProvider*)p performStartCallAction:(CXStartCallAction*)a {
  struct Call* c = by_uuid([a callUUID]);
  if (!c) {  // started in iOS: Android places it, and reports it as outgoing
    NSString* number = [(id)[a valueForKey:@"handle"] valueForKey:@"value"];
    if (g_fd < 0 || !number || !(c = add_call(kPending, [a callUUID], true))) {
      [a fail];
      return;
    }
    char line[160];
    snprintf(line, sizeof line, "start\t%s\n", [number UTF8String]);
    send_line(line);
  }
  [g_provider reportOutgoingCallWithUUID:[a callUUID] startedConnectingAtDate:nil];
  [a fulfillWithDateStarted:[NSDate date]];
}

- (void)provider:(CXProvider*)p performAnswerCallAction:(CXAnswerCallAction*)a {
  struct Call* c = by_uuid([a callUUID]);
  if (!c) {
    [a fail];
    return;
  }
  if (!c->connected) send_id("answer", c->id);
  c->connected = true;
  [a fulfillWithDateConnected:[NSDate date]];
}

- (void)provider:(CXProvider*)p performEndCallAction:(CXEndCallAction*)a {
  struct Call* c = by_uuid([a callUUID]);
  if (c) {
    c->endedHere = true;
    if (c->id != kPending) send_id("end", c->id);
  }
  [a fulfillWithDateEnded:[NSDate date]];
}

- (void)provider:(CXProvider*)p performSetMutedCallAction:(CXSetMutedCallAction*)a {
  struct Call* c = by_uuid([a callUUID]);
  if (c && c->id != kPending) {
    char line[64];
    snprintf(line, sizeof line, "mute\t%d\t%d\n", c->id, [a isMuted] ? 1 : 0);
    send_line(line);
  }
  [a fulfill];
}

- (void)provider:(CXProvider*)p performSetHeldCallAction:(CXSetHeldCallAction*)a {
  struct Call* c = by_uuid([a callUUID]);
  if (!c) {
    [a fail];
    return;
  }
  bool hold = [a isOnHold];
  if (hold != c->held && c->id != kPending) {
    char line[64];
    snprintf(line, sizeof line, "hold\t%d\t%d\n", c->id, hold ? 1 : 0);
    send_line(line);
  }
  c->held = hold;
  [a fulfill];
}

- (void)provider:(CXProvider*)p performPlayDTMFCallAction:(CXPlayDTMFCallAction*)a {
  struct Call* c = by_uuid([a callUUID]);
  NSString* digits = [a digits];
  if (c && c->id != kPending && digits) {
    char line[96];
    snprintf(line, sizeof line, "dtmf\t%d\t%s\n", c->id, [digits UTF8String]);
    send_line(line);
  }
  [a fulfill];
}

- (void)provider:(CXProvider*)p timedOutPerformingAction:(CXAction*)a {
  NSLog(@"idroid-calls: an action timed out");
}

- (void)provider:(CXProvider*)p didActivateAudioSession:(id)session {
}

- (void)provider:(CXProvider*)p didDeactivateAudioSession:(id)session {
}

// iOS's speaker button (the call's audio route) to Android.
- (void)routeChanged:(id)note {
  if (!any_connected()) return;
  id outputs = [[[cls("AVAudioSession") sharedInstance] currentRoute] outputs];
  NSString* port = [(AVAudioSessionPortDescription*)[(NSArray*)outputs firstObject] portType];
  int speaker = port && [(id)port isEqual:(id)@"Speaker"];
  if (speaker == g_speaker) return;
  g_speaker = speaker;
  send_line(speaker ? "speaker\t1\n" : "speaker\t0\n");
}

@end

int main(void) {
  dlopen("/System/Library/Frameworks/CallKit.framework/CallKit", RTLD_NOW);
  dlopen("/System/Library/Frameworks/AVFAudio.framework/AVFAudio", RTLD_NOW);
  static const char* const need[] = {"CXProvider", "CXProviderConfiguration", "CXCallUpdate", "CXHandle",
                                     "CXCallController", "CXTransaction", "CXStartCallAction",
                                     "CXAnswerCallAction", "CXSetHeldCallAction"};
  for (size_t i = 0; i < sizeof need / sizeof *need; ++i)
    if (!objc_getClass(need[i])) {
      NSLog(@"idroid-calls: this system has no %s: calls stay on Android's screen", need[i]);
      exit(0);  // for good: launchd starts it again only after a failure
    }
  CXProviderConfiguration* config = [[cls("CXProviderConfiguration") alloc] init];
  [config setSupportsVideo:NO];
  [config setMaximumCallGroups:2];
  [config setMaximumCallsPerCallGroup:1];
  [config setSupportedHandleTypes:[NSSet setWithObject:[NSNumber numberWithInteger:CXHandleTypePhoneNumber]]];
  [config setIncludesCallsInRecents:YES];
  // Android rings (its ringtone, vibration, ringer mode and Do Not Disturb): iOS's is silent.
  [config setRingtoneSound:@"silence.caf"];
  g_provider = [[cls("CXProvider") alloc] initWithConfiguration:config];
  g_controller = [[cls("CXCallController") alloc] init];
  DCDelegate* delegate = [DCDelegate new];
  [g_provider setDelegate:delegate queue:dispatch_get_main_queue()];
  if (cls("AVAudioSession"))
    [[NSNotificationCenter defaultCenter] addObserver:delegate
                                             selector:@selector(routeChanged:)
                                                 name:@"AVAudioSessionRouteChangeNotification"
                                               object:nil];
  NSLog(@"idroid-calls: the provider is up");
  serve_link();
  dispatch_main();
}
