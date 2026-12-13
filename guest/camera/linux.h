// SPDX-License-Identifier: GPL-3.0-or-later

// What guest/camera uses of iOS's C libraries, Objective-C runtime and frameworks, declared
// here so that the provider builds on Linux without Apple's SDK (scripts/build-camera-linux.sh).
// Names, signatures and constants are those of Apple's public API documentation
// (CoreFoundation, Foundation, Core Media, Core Video, vImage, Video Toolbox, the Objective-C
// runtime, libdispatch, POSIX); nothing here is copied from Apple's headers. The struct sizes
// of pthread's types are arm64 Darwin's (56 bytes of mutex and 40 of condition after the
// signature word). The libraries it links are the stubs in stubs/, which list only these.
#pragma once
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

typedef long ssize_t;
typedef int32_t OSStatus;
typedef uint32_t OSType;
typedef bool BOOL;
#define YES ((BOOL)1)
#define NO ((BOOL)0)
#define nil ((id)0)
#define MAX(a, b) ((a) > (b) ? (a) : (b))
typedef long NSInteger;
typedef unsigned long NSUInteger;
typedef struct objc_class *Class;
typedef struct objc_object *id;
typedef struct objc_selector *SEL;
typedef struct objc_method *Method;
typedef id (*IMP)(id, SEL, ...);

// libc
extern int *__error(void);
#define errno (*__error())
#define EINTR 4
extern void *malloc(size_t);
extern void free(void *);
extern void *memcpy(void *, const void *, size_t);
extern ssize_t read(int, void *, size_t);
extern int close(int);
extern int open(const char *, int, ...);
extern int fcntl(int, int, ...);
extern ssize_t send(int, const void *, size_t, int);
extern ssize_t write(int, const void *, size_t);
extern int shutdown(int, int);
extern void perror(const char *);
typedef struct __sFILE FILE;
extern FILE *__stderrp;
#define stderr __stderrp
extern int fprintf(FILE *, const char *, ...);
#define O_RDONLY 0x0000
#define O_RDWR 0x0002
#define O_NONBLOCK 0x0004
struct timespec { long tv_sec; long tv_nsec; };
#define CLOCK_MONOTONIC 6
extern int clock_gettime(int, struct timespec *);
struct pollfd { int fd; short events; short revents; };
#define POLLIN 0x0001
extern int poll(struct pollfd *, unsigned int, int);
#define isnan(x) __builtin_isnan(x)
#define isinf(x) __builtin_isinf(x)
#define O_CLOEXEC 0x01000000
#define F_DUPFD_CLOEXEC 67
#define MSG_DONTWAIT 0x80
#define SHUT_RDWR 2

// pthread
typedef struct { long sig; char opaque[56]; } pthread_mutex_t;
typedef struct { long sig; char opaque[40]; } pthread_cond_t;
typedef struct _opaque_pthread_t *pthread_t;
extern int pthread_mutex_init(pthread_mutex_t *, const void *);
extern int pthread_mutex_destroy(pthread_mutex_t *);
extern int pthread_mutex_lock(pthread_mutex_t *);
extern int pthread_mutex_unlock(pthread_mutex_t *);
extern int pthread_cond_init(pthread_cond_t *, const void *);
extern int pthread_cond_destroy(pthread_cond_t *);
extern int pthread_cond_wait(pthread_cond_t *, pthread_mutex_t *);
extern int pthread_cond_broadcast(pthread_cond_t *);
extern pthread_t pthread_self(void);
extern int pthread_equal(pthread_t, pthread_t);

// libdispatch
typedef void *dispatch_queue_t;
extern dispatch_queue_t dispatch_get_global_queue(long, unsigned long);
extern void dispatch_async(dispatch_queue_t, void (^)(void));
#define DISPATCH_QUEUE_PRIORITY_DEFAULT 0
#define DISPATCH_QUEUE_PRIORITY_HIGH 2

// Objective-C runtime
extern Class objc_getClass(const char *);
extern Method class_getInstanceMethod(Class, SEL);
extern IMP method_setImplementation(Method, IMP);
extern id objc_getAssociatedObject(id, const void *);
extern void objc_setAssociatedObject(id, const void *, id, uintptr_t);
#define OBJC_ASSOCIATION_RETAIN 01401

// CoreFoundation
typedef const void *CFTypeRef;
typedef const struct __CFString *CFStringRef;
typedef const struct __CFAllocator *CFAllocatorRef;
typedef const struct __CFArray *CFArrayRef;
typedef const struct __CFDictionary *CFDictionaryRef;
extern CFTypeRef CFRetain(CFTypeRef);
extern void CFRelease(CFTypeRef);
extern unsigned char CFEqual(CFTypeRef, CFTypeRef);
extern CFArrayRef CFArrayCreateCopy(CFAllocatorRef, CFArrayRef);
#define CFSTR(s) ((CFStringRef)__builtin___CFStringMakeConstantString("" s ""))

// Foundation
@class NSString;
__attribute__((objc_root_class))
@interface NSObject {
  Class isa;
}
+ (id)alloc;
- (id)init;
- (id)retain;
- (oneway void)release;
- (id)autorelease;
- (void)dealloc;
- (id)mutableCopy;
@end
typedef struct {
  unsigned long state;
  id *itemsPtr;
  unsigned long *mutationsPtr;
  unsigned long extra[5];
} NSFastEnumerationState;
@protocol NSFastEnumeration
- (NSUInteger)countByEnumeratingWithState:(NSFastEnumerationState *)state objects:(id *)buffer count:(NSUInteger)len;
@end
@interface NSString : NSObject
- (BOOL)isEqualToString:(NSString *)other;
- (BOOL)hasPrefix:(NSString *)prefix;
@end
@interface NSNumber : NSObject
+ (id)numberWithInt:(int)n;
+ (id)numberWithBool:(BOOL)b;
+ (id)numberWithUnsignedLong:(unsigned long)n;
+ (id)numberWithInteger:(NSInteger)n;
+ (id)numberWithFloat:(float)n;
- (int)intValue;
- (float)floatValue;
- (BOOL)boolValue;
@end
@interface NSNull : NSObject
+ (id)null;
@end
@interface NSArray : NSObject <NSFastEnumeration>
+ (id)arrayWithObjects:(const id *)objects count:(NSUInteger)n;
- (NSUInteger)count;
- (id)firstObject;
- (id)objectAtIndexedSubscript:(NSUInteger)i;
@end
@interface NSMutableArray : NSArray
+ (id)array;
- (void)addObject:(id)o;
@end
@interface NSDictionary : NSObject <NSFastEnumeration>
+ (id)dictionary;
+ (id)dictionaryWithObjects:(const id *)objects forKeys:(const id *)keys count:(NSUInteger)n;
+ (id)dictionaryWithContentsOfFile:(NSString *)path;
- (NSUInteger)count;
- (NSArray *)allValues;
- (id)objectForKeyedSubscript:(id)key;
@end
@interface NSMutableDictionary : NSDictionary
+ (id)dictionary;
- (void)setObject:(id)o forKeyedSubscript:(id)key;
- (void)removeObjectForKey:(id)key;
@end
extern Class NSClassFromString(NSString *);
extern SEL NSSelectorFromString(NSString *);

// Core Media
typedef struct {
  int64_t value;
  int32_t timescale;
  uint32_t flags;
  int64_t epoch;
} CMTime;
typedef struct opaqueCMClock *CMClockRef;
typedef const struct opaqueCMFormatDescription *CMFormatDescriptionRef;
typedef CMFormatDescriptionRef CMVideoFormatDescriptionRef;
typedef struct opaqueCMSampleBuffer *CMSampleBufferRef;
extern const CMTime kCMTimeInvalid;
extern CMTime CMTimeMake(int64_t, int32_t);
extern CMTime CMTimeAdd(CMTime, CMTime);
extern CMClockRef CMClockGetHostTimeClock(void);
extern CMTime CMClockGetTime(CMClockRef);
extern OSStatus CMVideoFormatDescriptionCreate(CFAllocatorRef, OSType, int32_t, int32_t,
                                               CFDictionaryRef, CMVideoFormatDescriptionRef *);

// Core Video
typedef struct __CVBuffer *CVBufferRef;
typedef CVBufferRef CVPixelBufferRef;
typedef struct __CVPixelBufferPool *CVPixelBufferPoolRef;
typedef int32_t CVReturn;
extern size_t CVPixelBufferGetPlaneCount(CVPixelBufferRef);
extern size_t CVPixelBufferGetWidth(CVPixelBufferRef);
extern size_t CVPixelBufferGetHeight(CVPixelBufferRef);
extern OSType CVPixelBufferGetPixelFormatType(CVPixelBufferRef);
extern size_t CVPixelBufferGetWidthOfPlane(CVPixelBufferRef, size_t);
extern size_t CVPixelBufferGetHeightOfPlane(CVPixelBufferRef, size_t);
extern void *CVPixelBufferGetBaseAddressOfPlane(CVPixelBufferRef, size_t);
extern size_t CVPixelBufferGetBytesPerRowOfPlane(CVPixelBufferRef, size_t);
extern CVReturn CVPixelBufferLockBaseAddress(CVPixelBufferRef, uint64_t);
extern CVReturn CVPixelBufferUnlockBaseAddress(CVPixelBufferRef, uint64_t);
extern void CVPixelBufferRelease(CVPixelBufferRef);
extern CVReturn CVPixelBufferPoolCreate(CFAllocatorRef, CFDictionaryRef, CFDictionaryRef, CVPixelBufferPoolRef *);
extern CVReturn CVPixelBufferPoolCreatePixelBuffer(CFAllocatorRef, CVPixelBufferPoolRef, CVPixelBufferRef *);
extern void CVPixelBufferPoolRelease(CVPixelBufferPoolRef);
extern void CVBufferSetAttachment(CVBufferRef, CFStringRef, CFTypeRef, uint32_t);
extern const CFStringRef kCVImageBufferYCbCrMatrixKey, kCVImageBufferYCbCrMatrix_ITU_R_601_4;
extern const CFStringRef kCVPixelBufferWidthKey, kCVPixelBufferHeightKey,
    kCVPixelBufferPixelFormatTypeKey, kCVPixelBufferIOSurfacePropertiesKey;
#define kCVAttachmentMode_ShouldPropagate 1
#define kCVPixelFormatType_32BGRA 0x42475241
#define kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange 0x34323076
#define kCVPixelFormatType_420YpCbCr8BiPlanarFullRange 0x34323066
extern CVPixelBufferRef CMSampleBufferGetImageBuffer(CMSampleBufferRef);

// vImage (Accelerate)
typedef unsigned long vImagePixelCount;
typedef ssize_t vImage_Error;
typedef uint32_t vImage_Flags;
typedef struct {
  void *data;
  vImagePixelCount height;
  vImagePixelCount width;
  size_t rowBytes;
} vImage_Buffer;
#define kvImageNoError 0
#define kvImageNoFlags 0
extern vImage_Error vImageScale_Planar8(const vImage_Buffer *, const vImage_Buffer *, void *, vImage_Flags);
extern vImage_Error vImageScale_CbCr8(const vImage_Buffer *, const vImage_Buffer *, void *, vImage_Flags);

// Video Toolbox
typedef struct OpaqueVTPixelTransferSession *VTPixelTransferSessionRef;
extern OSStatus VTPixelTransferSessionCreate(CFAllocatorRef, VTPixelTransferSessionRef *);
extern OSStatus VTPixelTransferSessionTransferImage(VTPixelTransferSessionRef, CVPixelBufferRef, CVPixelBufferRef);
extern void VTPixelTransferSessionInvalidate(VTPixelTransferSessionRef);
