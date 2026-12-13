// SPDX-License-Identifier: GPL-3.0-or-later

// What guest/calls uses of iOS's Objective-C runtime and frameworks, declared here so that it
// builds on Linux without Apple's SDK (scripts/build-calls.sh). Names and signatures are
// those of Apple's public API documentation (Foundation, CallKit, AVFAudio, Intents, UIKit);
// nothing here is copied from Apple's headers. The frameworks it links are the stubs in
// stubs/, which list only these symbols. Classes of CallKit, AVFAudio and Intents are looked
// up at run time (cls), so that a system without them is noticed instead of failing to load.
#pragma once
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

typedef bool BOOL;
#define YES ((BOOL)1)
#define NO ((BOOL)0)
#define nil ((id)0)
typedef long NSInteger;
typedef unsigned long NSUInteger;
typedef struct objc_class* Class;
typedef struct objc_object* id;
typedef struct objc_selector* SEL;
typedef void* dispatch_queue_t;

extern Class objc_getClass(const char*);
extern void* dlopen(const char*, int);
#define RTLD_NOW 2
static inline id cls(const char* name) { return (id)objc_getClass(name); }

extern dispatch_queue_t dispatch_get_global_queue(long, unsigned long);
extern struct dispatch_queue_s _dispatch_main_q;
#define dispatch_get_main_queue() ((dispatch_queue_t)&_dispatch_main_q)
extern void dispatch_async(dispatch_queue_t, void (^)(void));
extern void dispatch_main(void) __attribute__((noreturn));

@class NSString, NSError, NSDate, NSUUID, NSArray, NSSet, NSData, NSDictionary;

__attribute__((objc_root_class))
@interface NSObject {
  Class isa;
}
+ (id)alloc;
+ (id)new;
- (id)init;
- (id)retain;
- (oneway void)release;
- (id)autorelease;
- (BOOL)respondsToSelector:(SEL)sel;
- (BOOL)isEqual:(id)other;
- (id)valueForKey:(NSString*)key;
- (id)valueForKeyPath:(NSString*)path;
- (id)performSelector:(SEL)sel;
@end

@interface NSString : NSObject
+ (id)stringWithUTF8String:(const char*)s;
- (const char*)UTF8String;
- (NSUInteger)length;
@end
@interface NSUUID : NSObject
+ (id)UUID;
- (NSString*)UUIDString;
@end
@interface NSDate : NSObject
+ (id)date;
@end
@interface NSNumber : NSObject
+ (id)numberWithInteger:(NSInteger)n;
@end
@interface NSArray : NSObject
- (NSUInteger)count;
- (id)firstObject;
@end
@interface NSSet : NSObject
+ (id)setWithObject:(id)o;
@end
@interface NSError : NSObject
- (NSInteger)code;
@end
@interface NSNotificationCenter : NSObject
+ (id)defaultCenter;
- (void)addObserver:(id)observer selector:(SEL)sel name:(NSString*)name object:(id)object;
@end
extern void NSLog(NSString* format, ...);

// CallKit
@interface CXHandle : NSObject
- (id)initWithType:(NSInteger)type value:(NSString*)value;
- (NSString*)value;
@end
enum { CXHandleTypePhoneNumber = 2 };
enum { CXCallEndedReasonFailed = 1, CXCallEndedReasonRemoteEnded = 2, CXCallEndedReasonUnanswered = 3 };
@interface CXCallUpdate : NSObject
- (void)setRemoteHandle:(CXHandle*)h;
- (void)setLocalizedCallerName:(NSString*)name;
- (void)setHasVideo:(BOOL)v;
- (void)setSupportsHolding:(BOOL)v;
- (void)setSupportsGrouping:(BOOL)v;
- (void)setSupportsUngrouping:(BOOL)v;
- (void)setSupportsDTMF:(BOOL)v;
@end
@interface CXProviderConfiguration : NSObject
- (void)setSupportsVideo:(BOOL)v;
- (void)setMaximumCallGroups:(NSUInteger)n;
- (void)setMaximumCallsPerCallGroup:(NSUInteger)n;
- (void)setSupportedHandleTypes:(NSSet*)types;
- (void)setIncludesCallsInRecents:(BOOL)v;
- (void)setRingtoneSound:(NSString*)name;
@end
@interface CXAction : NSObject
- (void)fulfill;
- (void)fail;
@end
@interface CXCallAction : CXAction
- (NSUUID*)callUUID;
@end
@interface CXStartCallAction : CXCallAction
- (id)initWithCallUUID:(NSUUID*)uuid handle:(CXHandle*)handle;
- (void)fulfillWithDateStarted:(NSDate*)date;
@end
@interface CXAnswerCallAction : CXCallAction
- (id)initWithCallUUID:(NSUUID*)uuid;
- (void)fulfillWithDateConnected:(NSDate*)date;
@end
@interface CXEndCallAction : CXCallAction
- (void)fulfillWithDateEnded:(NSDate*)date;
@end
@interface CXSetMutedCallAction : CXCallAction
- (BOOL)isMuted;
@end
@interface CXSetHeldCallAction : CXCallAction
- (id)initWithCallUUID:(NSUUID*)uuid onHold:(BOOL)hold;
- (BOOL)isOnHold;
@end
@interface CXPlayDTMFCallAction : CXCallAction
- (NSString*)digits;
@end
@interface CXTransaction : NSObject
- (id)initWithAction:(CXAction*)action;
@end
@interface CXCallController : NSObject
- (void)requestTransaction:(CXTransaction*)t completion:(void (^)(NSError*))completion;
@end
@interface CXProvider : NSObject
- (id)initWithConfiguration:(CXProviderConfiguration*)configuration;
- (void)setDelegate:(id)delegate queue:(dispatch_queue_t)queue;
- (void)reportNewIncomingCallWithUUID:(NSUUID*)uuid update:(CXCallUpdate*)update completion:(void (^)(NSError*))completion;
- (void)reportCallWithUUID:(NSUUID*)uuid updated:(CXCallUpdate*)update;
- (void)reportCallWithUUID:(NSUUID*)uuid endedAtDate:(NSDate*)date reason:(NSInteger)reason;
- (void)reportOutgoingCallWithUUID:(NSUUID*)uuid startedConnectingAtDate:(NSDate*)date;
- (void)reportOutgoingCallWithUUID:(NSUUID*)uuid connectedAtDate:(NSDate*)date;
@end

// AVFAudio
@interface AVAudioSessionPortDescription : NSObject
- (NSString*)portType;
@end
@interface AVAudioSessionRouteDescription : NSObject
- (NSArray*)outputs;
@end
@interface AVAudioSession : NSObject
+ (id)sharedInstance;
- (AVAudioSessionRouteDescription*)currentRoute;
- (BOOL)overrideOutputAudioPort:(NSUInteger)port error:(NSError**)error;
@end
enum { AVAudioSessionPortOverrideNone = 0, AVAudioSessionPortOverrideSpeaker = 0x73706b72 /* 'spkr' */ };

// UIKit (the app)
@interface UIApplication : NSObject
+ (id)sharedApplication;
@end
extern int UIApplicationMain(int argc, char* argv[], NSString* principal, NSString* delegate);
