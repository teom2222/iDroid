// SPDX-License-Identifier: GPL-3.0-or-later

// DailyCalls.app: the hidden app (no Home Screen icon) that stands for Android's phone in
// iOS. Its bundle names the calls' provider (idroid-calls.m is signed with its identifier):
// its voip background mode is what callservicesd asks of a provider, its name is the one the
// call screen and Recents show. When the Recents or a contact's call button call a number
// again through it, iOS opens it with the call (an INStartCallIntent): it asks CallKit to
// start the call, which the provider hands to Android, and goes back to where it was. Where
// CallKit refuses, it asks Android directly.
#import "runtime.h"
#include "link.h"

// Asks Android to place the call itself.
static void ask_android(NSString* number) {
  int fd = calls_connect();
  char line[160];
  snprintf(line, sizeof line, "start\t%s\n", [number UTF8String]);
  if (fd < 0 || !calls_send(fd, line)) NSLog(@"DailyCalls: the Android app is not there");
  if (fd >= 0) close(fd);
}

static void start(NSString* number) {
  NSLog(@"DailyCalls: calling a number from iOS");
  id controller = cls("CXCallController") ? [[cls("CXCallController") alloc] init] : nil;
  if (!controller) {
    ask_android(number);
    return;
  }
  id handle = [[cls("CXHandle") alloc] initWithType:CXHandleTypePhoneNumber value:number];
  id action = [[cls("CXStartCallAction") alloc] initWithCallUUID:[NSUUID UUID] handle:handle];
  id t = [[cls("CXTransaction") alloc] initWithAction:action];
  [number retain];
  [controller requestTransaction:t completion:^(NSError* e) {
    if (e) {
      NSLog(@"DailyCalls: CallKit refused (%ld): asking Android", (long)[e code]);
      ask_android(number);
    }
    [number release];
  }];
  [handle release];
  [action release];
  [t release];
}

@interface DCAppDelegate : NSObject
@end

@implementation DCAppDelegate

- (BOOL)application:(id)app didFinishLaunchingWithOptions:(id)options {
  return YES;
}

- (BOOL)application:(id)app willContinueUserActivityWithType:(NSString*)type {
  return YES;
}

// The call to make: INStartCallIntent's (or the older INStartAudioCallIntent's) first
// contact's handle.
- (BOOL)application:(id)app continueUserActivity:(id)activity restorationHandler:(id)handler {
  NSArray* contacts = [activity valueForKeyPath:@"interaction.intent.contacts"];
  if (![(id)contacts respondsToSelector:@selector(firstObject)]) return NO;
  NSString* number = [[(id)contacts firstObject] valueForKeyPath:@"personHandle.value"];
  if (![(id)number respondsToSelector:@selector(UTF8String)] || ![number length]) return NO;
  start(number);
  // Back to what was on the screen: the call screen is iOS's, this app shows nothing.
  id shared = [cls("UIApplication") sharedApplication];
  if ([shared respondsToSelector:@selector(suspend)]) [shared performSelector:@selector(suspend)];
  return YES;
}

@end

int main(int argc, char* argv[]) {
  dlopen("/System/Library/Frameworks/CallKit.framework/CallKit", RTLD_NOW);
  return UIApplicationMain(argc, argv, nil, @"DCAppDelegate");
}
