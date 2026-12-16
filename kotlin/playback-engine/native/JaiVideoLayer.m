// KS JaiPlayer's macOS video layer (specs/plan-macos-playback.md, "Native video layer").
//
// libVLC's video callbacks are the C functions below, so the JVM does no work per frame. libVLC
// writes each frame into an IOSurface-backed CVPixelBuffer (P010 for 10-bit, NV12 for 8-bit),
// tagged with the file's colours and HDR metadata, and an AVSampleBufferDisplayLayer under the
// Compose window shows it: macOS does the colour conversion, HDR (EDR) and tone mapping, and stops
// drawing while the window is hidden. Apple frameworks only; built by desktop/mac/build.gradle.kts.
//
// Picture-in-Picture (macOS 12+) is the system's own for this layer: AVPictureInPictureController
// with a sample-buffer content source. Its play, pause and skip buttons call back into the app.

#import <AppKit/AppKit.h>
#import <AVFoundation/AVFoundation.h>
#import <AVKit/AVKit.h>
#import <CoreMedia/CoreMedia.h>
#import <CoreVideo/CoreVideo.h>
#import <QuartzCore/QuartzCore.h>
#include <mach/mach_time.h>
#include <math.h>
#include <math.h>
#include <stdatomic.h>
#include <os/lock.h>

typedef struct { CVPixelBufferRef buffer; int locked; } JvlPicture;

/** A command from the Picture-in-Picture window: 1 play, 2 pause, 3 skip by [value] seconds, 4 started, 5 stopped. */
typedef void (*JvlCommand)(int command, double value);

/**
 * libVLC locks a picture, fills it, unlocks it and then may display it. A buffer is let go as soon
 * as it has been handed to the layer (which keeps its own reference to what it shows), so the pool
 * holds only the frames in flight: kept until its slot came round again, eight 4K frames stayed
 * allocated (190 MB). A picture that is never displayed is let go when its slot is used again, so
 * pictures live in a small ring.
 */
#define SLOTS 8

typedef struct {
    AVSampleBufferDisplayLayer *layer;
    JvlPicture slots[SLOTS];
    unsigned next;
    CVPixelBufferPoolRef pool;
    CMVideoFormatDescriptionRef desc;
    _Atomic int width, height;
    // The colours of the picture being made: written by jvl_prepare (the player thread, or libVLC's
    // video thread from its format callback) and read by libVLC's video thread when it tags a
    // picture, so they change and are copied only under [colourLock].
    os_unfair_lock colourLock;
    int primaries, transfer, matrix, fullRange;
    CFDataRef mastering, lightLevel;
    // The colours the first picture tagged since [jvl_tag_reset] or the latest format callback had, for the device gate's harness (guarded by colourLock too).
    int firstTagged, firstTransfer, firstPrimaries, firstMastering, firstLightLevel;
    long taggedSinceReset;
    _Atomic long decoded, shown, skipped;
    uint64_t lastShown, minInterval; // mach ticks; frames closer together than the screen shows are skipped
    _Atomic int visible, fill, attached;
    // Picture-in-Picture: the controller (made at the first use and kept) with its delegate, the
    // app's command callback, and the playback state its window shows. The timebase, once made, is
    // kept too: frames read it.
    id pip;
    dispatch_source_t pipFit;
    JvlCommand command;
    CMTimebaseRef timebase;
    double position, duration, rate;
    int pipStarting;
    _Atomic int playing, pipActive, timed;
} JVL;

static void onMain(dispatch_block_t b) {
    if ([NSThread isMainThread]) b(); else dispatch_async(dispatch_get_main_queue(), b);
}

/** The app's main window: the visible one with the largest area. */
static NSWindow *mainWindow(void) {
    NSWindow *best = nil;
    for (NSWindow *w in NSApp.windows) {
        if (!w.visible || [w isKindOfClass:[NSPanel class]]) continue;
        if (!best || w.frame.size.width * w.frame.size.height > best.frame.size.width * best.frame.size.height) best = w;
    }
    return best;
}

/** The CAMetalLayer Compose draws into: the first one under [root] that is not ours. */
static CALayer *composeLayer(CALayer *root, CALayer *ours) {
    NSMutableArray *stack = [NSMutableArray arrayWithObject:root];
    while (stack.count) {
        CALayer *l = stack.lastObject;
        [stack removeLastObject];
        if (l != ours && [l isKindOfClass:[CAMetalLayer class]]) return l;
        for (CALayer *s in l.sublayers) if (s != ours) [stack addObject:s];
    }
    return nil;
}

static void updateMinInterval(JVL *v, NSWindow *w) {
    NSInteger fps = 60;
    if (@available(macOS 12.0, *)) fps = w.screen.maximumFramesPerSecond;
    if (fps <= 0) fps = 60;
    mach_timebase_info_data_t tb;
    mach_timebase_info(&tb);
    // Half a refresh: frames that arrive faster than the screen can show (4x on 60 fps video) are
    // skipped, while normal timing jitter never drops a frame that is due.
    v->minInterval = (uint64_t)(0.5e9 / fps) * tb.denom / tb.numer;
}

/** Main thread: puts the layer directly under Compose's layer (made see-through), retrying until the window exists. */
static void attach(JVL *v) {
    if (v->layer.superlayer) return;
    NSWindow *w = mainWindow();
    CALayer *root = w.contentView.layer;
    if (!root) {
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 100 * NSEC_PER_MSEC), dispatch_get_main_queue(), ^{ attach(v); });
        return;
    }
    CALayer *compose = composeLayer(root, v->layer);
    CALayer *parent = compose ? compose.superlayer : root;
    [CATransaction begin];
    [CATransaction setDisableActions:YES];
    v->layer.frame = parent.bounds;
    v->layer.autoresizingMask = kCALayerWidthSizable | kCALayerHeightSizable;
    if (compose) {
        [parent insertSublayer:v->layer below:compose];
        compose.opaque = NO;
    } else {
        [parent insertSublayer:v->layer atIndex:0];
    }
    v->layer.hidden = !v->visible;
    [CATransaction commit];
    updateMinInterval(v, w);
    [[NSNotificationCenter defaultCenter] addObserverForName:NSWindowDidChangeScreenNotification object:w queue:nil
                                                  usingBlock:^(NSNotification *n) { updateMinInterval(v, w); }];
    v->attached = compose ? 1 : 2;
}

// ---- Picture-in-Picture ----

API_AVAILABLE(macos(12.0))
@interface JvlPip : NSObject <AVPictureInPictureControllerDelegate, AVPictureInPictureSampleBufferPlaybackDelegate>
@property(nonatomic, assign) JVL *v;
@property(nonatomic, strong) AVPictureInPictureController *controller;
@end

/**
 * Main thread. macOS shows the layer in the Picture-in-Picture window at the layer's own size,
 * not scaled to the window (the picture came out shifted and cropped), so while it runs the layer
 * is given the window's size, centred under the app's "playing in Picture in Picture" screen. The
 * window is found by its class; were it not found, the layer would simply keep its size.
 */
static void fitToPip(JVL *v) {
    CALayer *parent = v->layer.superlayer;
    if (!v->pipActive || !parent) return;
    for (NSWindow *w in NSApp.windows) {
        if (!w.visible || ![w.className isEqualToString:@"PIPPanel"]) continue;
        CGSize s = w.contentView.bounds.size;
        CGRect b = parent.bounds;
        CGRect f = CGRectMake(CGRectGetMidX(b) - s.width / 2, CGRectGetMidY(b) - s.height / 2, s.width, s.height);
        if (s.width < 1 || s.height < 1 || CGRectEqualToRect(v->layer.frame, f)) return;
        [CATransaction begin];
        [CATransaction setDisableActions:YES];
        v->layer.autoresizingMask = kCALayerNotSizable;
        v->layer.videoGravity = AVLayerVideoGravityResizeAspect;
        v->layer.frame = f;
        [CATransaction commit];
        return;
    }
}

/** Main thread: the layer fills the window again. */
static void endPip(JVL *v) {
    v->pipActive = 0;
    v->pipStarting = 0;
    v->timed = 0;
    if (v->pipFit) { dispatch_source_cancel(v->pipFit); v->pipFit = nil; }
    [CATransaction begin];
    [CATransaction setDisableActions:YES];
    v->layer.controlTimebase = NULL;
    v->layer.frame = v->layer.superlayer.bounds;
    v->layer.autoresizingMask = kCALayerWidthSizable | kCALayerHeightSizable;
    v->layer.videoGravity = v->fill ? AVLayerVideoGravityResizeAspectFill : AVLayerVideoGravityResizeAspect;
    [CATransaction commit];
}

@implementation JvlPip
- (void)send:(int)command value:(double)value { if (self.v->command) self.v->command(command, value); }
- (void)pictureInPictureController:(AVPictureInPictureController *)c setPlaying:(BOOL)playing { [self send:playing ? 1 : 2 value:0]; }
- (CMTimeRange)pictureInPictureControllerTimeRangeForPlayback:(AVPictureInPictureController *)c {
    if (self.v->duration <= 0) return CMTimeRangeMake(kCMTimeNegativeInfinity, kCMTimePositiveInfinity); // Shown as live.
    return CMTimeRangeMake(kCMTimeZero, CMTimeMakeWithSeconds(self.v->duration, 1000));
}
- (BOOL)pictureInPictureControllerIsPlaybackPaused:(AVPictureInPictureController *)c { return !self.v->playing; }
- (void)pictureInPictureController:(AVPictureInPictureController *)c didTransitionToRenderSize:(CMVideoDimensions)size { fitToPip(self.v); }
- (void)pictureInPictureController:(AVPictureInPictureController *)c skipByInterval:(CMTime)interval completionHandler:(void (^)(void))done {
    [self send:3 value:CMTimeGetSeconds(interval)];
    done();
}
- (void)pictureInPictureControllerDidStartPictureInPicture:(AVPictureInPictureController *)c {
    JVL *v = self.v;
    v->pipActive = 1;
    v->pipStarting = 0;
    // Follows the window while the viewer resizes it.
    v->pipFit = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, 0, dispatch_get_main_queue());
    dispatch_source_set_timer(v->pipFit, DISPATCH_TIME_NOW, 100 * NSEC_PER_MSEC, 20 * NSEC_PER_MSEC);
    dispatch_source_set_event_handler(v->pipFit, ^{ fitToPip(v); });
    dispatch_resume(v->pipFit);
    [self send:4 value:0];
}
// The window shrinks away from here on: the layer must not be resized to follow it, which
// crashed macOS's PIPAgent.
- (void)pictureInPictureControllerWillStopPictureInPicture:(AVPictureInPictureController *)c {
    if (self.v->pipFit) { dispatch_source_cancel(self.v->pipFit); self.v->pipFit = nil; }
    self.v->pipActive = 0;
}
- (void)pictureInPictureControllerDidStopPictureInPicture:(AVPictureInPictureController *)c {
    [self send:5 value:0];
    endPip(self.v);
}
- (void)pictureInPictureController:(AVPictureInPictureController *)c failedToStartPictureInPictureWithError:(NSError *)error {
    fprintf(stderr, "Picture-in-Picture did not start: %s\n", error.localizedDescription.UTF8String);
    [self send:5 value:0];
    endPip(self.v);
}
- (void)pictureInPictureController:(AVPictureInPictureController *)c restoreUserInterfaceForPictureInPictureStopWithCompletionHandler:(void (^)(BOOL))done { done(YES); }
@end

/** Main thread: starts once the system says it can, which takes a moment for a new controller. */
API_AVAILABLE(macos(12.0))
static void startPip(JVL *v, JvlPip *pip, int tries) {
    if (!v->pipStarting) return;
    if (pip.controller.isPictureInPicturePossible) {
        [pip.controller startPictureInPicture];
    } else if (tries > 0) {
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 100 * NSEC_PER_MSEC), dispatch_get_main_queue(), ^{ startPip(v, pip, tries - 1); });
    } else {
        fprintf(stderr, "Picture-in-Picture is not possible now\n");
        endPip(v);
    }
}

int jvl_pip_supported(void) {
    if (@available(macOS 12.0, *)) return [AVPictureInPictureController isPictureInPictureSupported] ? 1 : 0;
    return 0;
}

void jvl_pip_commands(void *h, JvlCommand command) { ((JVL *)h)->command = command; }

/** Starts or stops Picture-in-Picture for the video that is showing. */
void jvl_pip_toggle(void *h) {
    JVL *v = h;
    onMain(^{
        if (@available(macOS 12.0, *)) {
            JvlPip *pip = v->pip;
            if (pip.controller.isPictureInPictureActive) {
                [pip.controller stopPictureInPicture];
                return;
            }
            if (v->pipStarting || !v->visible || !v->width || !v->layer.superlayer || ![AVPictureInPictureController isPictureInPictureSupported]) return;
            // The layer's timebase gives Picture-in-Picture the position; frames are still shown at once.
            if (!v->timebase) CMTimebaseCreateWithSourceClock(NULL, CMClockGetHostTimeClock(), &v->timebase);
            if (v->timebase) {
                CMTimebaseSetTime(v->timebase, CMTimeMakeWithSeconds(v->position, 1000));
                CMTimebaseSetRate(v->timebase, v->playing ? v->rate : 0);
                v->layer.controlTimebase = v->timebase;
                v->timed = 1;
            }
            if (!pip) {
                pip = [JvlPip new];
                pip.v = v;
                AVPictureInPictureControllerContentSource *source =
                    [[AVPictureInPictureControllerContentSource alloc] initWithSampleBufferDisplayLayer:v->layer playbackDelegate:pip];
                pip.controller = [[AVPictureInPictureController alloc] initWithContentSource:source];
                pip.controller.delegate = pip;
                v->pip = pip;
            } else {
                [pip.controller invalidatePlaybackState];
            }
            v->pipStarting = 1;
            startPip(v, pip, 20);
        }
    });
}

/** The player's position and duration (seconds), whether it plays, and its speed, as they change. */
void jvl_playback(void *h, double position, double duration, int playing, double rate) {
    JVL *v = h;
    onMain(^{
        BOOL changed = playing != v->playing || duration != v->duration || rate != v->rate;
        v->position = position; v->duration = duration; v->playing = playing; v->rate = rate;
        if (!v->pipActive && !v->pipStarting) return;
        // Set again only when it drifts: after a seek, a change, or a stall.
        BOOL drifted = v->timebase && fabs(position - CMTimeGetSeconds(CMTimebaseGetTime(v->timebase))) > 1.0;
        if (!changed && !drifted) return;
        if (v->timebase) {
            CMTimebaseSetTime(v->timebase, CMTimeMakeWithSeconds(position, 1000));
            CMTimebaseSetRate(v->timebase, playing ? rate : 0);
        }
        if (@available(macOS 12.0, *)) [((JvlPip *)v->pip).controller invalidatePlaybackState];
    });
}

/** Makes the output; the layer is created and attached on the main thread. */
void *jvl_create(void) {
    JVL *v = calloc(1, sizeof(JVL));
    dispatch_async(dispatch_get_main_queue(), ^{
        v->layer = [[AVSampleBufferDisplayLayer alloc] init];
        v->layer.videoGravity = AVLayerVideoGravityResizeAspect;
        v->layer.backgroundColor = CGColorGetConstantColor(kCGColorBlack);
        v->layer.hidden = YES;
        CFRetain((__bridge CFTypeRef)v->layer); // Lives as long as the app.
        attach(v);
    });
    return v;
}

/** Shows or hides the layer (the player screen is open or not) and sets fill or fit. */
void jvl_show(void *h, int visible, int fill) {
    JVL *v = h;
    v->visible = visible;
    v->fill = fill;
    onMain(^{
        if (!v->layer) return;
        attach(v);
        [CATransaction begin];
        [CATransaction setDisableActions:YES];
        v->layer.hidden = !visible;
        if (!v->pipActive) v->layer.videoGravity = fill ? AVLayerVideoGravityResizeAspectFill : AVLayerVideoGravityResizeAspect;
        [CATransaction commit];
        if (!visible) {
            if (@available(macOS 12.0, *)) {
                JvlPip *pip = v->pip;
                if (pip.controller.isPictureInPictureActive) [pip.controller stopPictureInPicture];
                else if (v->pipStarting) endPip(v);
            }
            [v->layer flushAndRemoveImage];
        }
    });
}

/**
 * Before playback: the colours the file states (ISO/IEC 23091-2 code points, 0 = not stated) and
 * its SMPTE ST 2086 mastering display (24 bytes) and content light level (4 bytes), or none.
 */
void jvl_prepare(void *h, int primaries, int transfer, int matrix, int fullRange,
                 const uint8_t *mastering, int masteringBytes, const uint8_t *lightLevel, int lightBytes) {
    JVL *v = h;
    CFDataRef newMastering = masteringBytes == 24 ? CFDataCreate(NULL, mastering, 24) : NULL;
    CFDataRef newLightLevel = lightBytes == 4 ? CFDataCreate(NULL, lightLevel, 4) : NULL;
    os_unfair_lock_lock(&v->colourLock);
    CFDataRef oldMastering = v->mastering, oldLightLevel = v->lightLevel;
    v->primaries = primaries; v->transfer = transfer; v->matrix = matrix; v->fullRange = fullRange;
    v->mastering = newMastering;
    v->lightLevel = newLightLevel;
    os_unfair_lock_unlock(&v->colourLock);
    if (oldMastering) CFRelease(oldMastering);
    if (oldLightLevel) CFRelease(oldLightLevel);
}

/** A consistent copy of the colours, taken under the lock; the data are retained: let them go with [releaseColour]. */
typedef struct { int primaries, transfer, matrix, fullRange; CFDataRef mastering, lightLevel; } JvlColour;

static JvlColour colourOf(JVL *v) {
    os_unfair_lock_lock(&v->colourLock);
    JvlColour c = { v->primaries, v->transfer, v->matrix, v->fullRange,
        v->mastering ? CFRetain(v->mastering) : NULL, v->lightLevel ? CFRetain(v->lightLevel) : NULL };
    os_unfair_lock_unlock(&v->colourLock);
    return c;
}

static int fullRangeOf(JVL *v) {
    os_unfair_lock_lock(&v->colourLock);
    int r = v->fullRange;
    os_unfair_lock_unlock(&v->colourLock);
    return r;
}

static void releaseColour(JvlColour c) {
    if (c.mastering) CFRelease(c.mastering);
    if (c.lightLevel) CFRelease(c.lightLevel);
}

/**
 * For the tests of the lock: the colours as a picture would be tagged with them. Returns the four
 * code points in [out] and the first byte of each HDR block (-1 when there is none).
 */
void jvl_colour_probe(void *h, int *out) {
    JvlColour c = colourOf(h);
    out[0] = c.primaries; out[1] = c.transfer; out[2] = c.matrix; out[3] = c.fullRange;
    out[4] = c.mastering ? CFDataGetBytePtr(c.mastering)[0] : -1;
    out[5] = c.lightLevel ? CFDataGetBytePtr(c.lightLevel)[0] : -1;
    releaseColour(c);
}

/** Frames decoded, shown, skipped (faster than the screen), video width and height, and whether the layer is attached (1 under Compose, 2 at the window root). */
void jvl_stats(void *h, long *out) {
    JVL *v = h;
    out[0] = v->decoded; out[1] = v->shown; out[2] = v->skipped; out[3] = v->width; out[4] = v->height; out[5] = v->attached;
}

// ---- libVLC video callbacks (libvlc_video_set_format_callbacks and libvlc_video_set_callbacks) ----

static int visibleSize(int coded, int offset, int visible) {
    return offset == 0 && visible > 0 && visible <= coded && coded - visible < 128 ? visible : coded;
}

unsigned jvl_format(void **opaque, char *chroma, unsigned *width, unsigned *height, unsigned *pitches, unsigned *lines) {
    JVL *v = *opaque;
    // VideoToolbox's 10-bit frames and 10-bit software decoding stay 10-bit; everything else is 8-bit.
    int tenBit = memcmp(chroma, "CVPP", 4) == 0 || memcmp(chroma, "P010", 4) == 0 || memcmp(chroma, "I0AL", 4) == 0
        || memcmp(chroma, "I0AB", 4) == 0;
    char proposed[5] = {0};
    memcpy(proposed, chroma, 4);
    memcpy(chroma, tenBit ? "P010" : "NV12", 4);
    int w = (int)*width, hgt = (int)*height;
    // The picture inside the decoder's buffer (1080 of 1088 lines): libVLC 3 points width and height
    // into its video_format_t, so the offset and visible size sit two and four integers further on
    // (VideoFrames.visibleSize is the same rule). The padding is never written and zeros are green.
    int visibleW = visibleSize(w, (int)width[2], (int)width[4]);
    int visibleH = visibleSize(hgt, (int)height[2], (int)height[4]);
    int alignedLines = (hgt + 15) / 16 * 16;
    int fullRange = fullRangeOf(v);
    // A new video (a new item): the pictures of the one before no longer count as its first (the device gate's harness).
    os_unfair_lock_lock(&v->colourLock);
    v->firstTagged = 0; v->taggedSinceReset = 0;
    os_unfair_lock_unlock(&v->colourLock);
    OSType format = tenBit
        ? (fullRange ? kCVPixelFormatType_420YpCbCr10BiPlanarFullRange : kCVPixelFormatType_420YpCbCr10BiPlanarVideoRange)
        : (fullRange ? kCVPixelFormatType_420YpCbCr8BiPlanarFullRange : kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange);
    NSDictionary *attrs = @{
        (id)kCVPixelBufferPixelFormatTypeKey: @(format),
        // The buffer is the picture; libVLC's padding rows and columns are extended pixels, which
        // macOS never shows.
        (id)kCVPixelBufferWidthKey: @(visibleW),
        (id)kCVPixelBufferHeightKey: @(visibleH),
        (id)kCVPixelBufferExtendedPixelsRightKey: @(w - visibleW),
        (id)kCVPixelBufferExtendedPixelsBottomKey: @(alignedLines - visibleH),
        (id)kCVPixelBufferBytesPerRowAlignmentKey: @64,
        (id)kCVPixelBufferIOSurfacePropertiesKey: @{},
    };
    if (v->pool) CVPixelBufferPoolRelease(v->pool);
    v->pool = NULL;
    if (CVPixelBufferPoolCreate(NULL, NULL, (__bridge CFDictionaryRef)attrs, &v->pool) != kCVReturnSuccess) return 0;
    CVPixelBufferRef probe = NULL;
    if (CVPixelBufferPoolCreatePixelBuffer(NULL, v->pool, &probe) != kCVReturnSuccess) return 0;
    pitches[0] = (unsigned)CVPixelBufferGetBytesPerRowOfPlane(probe, 0);
    pitches[1] = (unsigned)CVPixelBufferGetBytesPerRowOfPlane(probe, 1);
    lines[0] = (unsigned)alignedLines;
    lines[1] = (unsigned)alignedLines / 2;
    CVPixelBufferRelease(probe);
    if (v->desc) { CFRelease(v->desc); v->desc = NULL; }
    v->width = visibleW;
    v->height = visibleH;
    if (getenv("JAIPLAYER_PERF")) fprintf(stderr, "jaiplayer-video chroma %s -> %s %dx%d visible %dx%d (video layer)\n", proposed, tenBit ? "P010" : "NV12", w, hgt, visibleW, visibleH);
    return 1;
}

/** Lets go of a picture's buffer unless libVLC is still writing it. */
static void drop(JvlPicture *p) {
    if (p->locked || !p->buffer) return;
    CVPixelBufferRelease(p->buffer);
    p->buffer = NULL;
}

void jvl_cleanup(void *opaque) {
    JVL *v = opaque;
    // The output is closed, so libVLC writes no more pictures: nothing of them is kept.
    for (int i = 0; i < SLOTS; i++) {
        JvlPicture *p = &v->slots[i];
        if (p->locked) { CVPixelBufferUnlockBaseAddress(p->buffer, 0); p->locked = 0; }
        drop(p);
    }
    if (v->pool) { CVPixelBufferPoolRelease(v->pool); v->pool = NULL; }
    v->width = 0;
    v->height = 0;
    onMain(^{ [v->layer flushAndRemoveImage]; });
}

void *jvl_lock(void *opaque, void **planes) {
    JVL *v = opaque;
    JvlPicture *p = &v->slots[v->next++ % SLOTS];
    if (p->locked) CVPixelBufferUnlockBaseAddress(p->buffer, 0);
    if (p->buffer) CVPixelBufferRelease(p->buffer);
    p->buffer = NULL;
    p->locked = 0;
    if (!v->pool || CVPixelBufferPoolCreatePixelBuffer(NULL, v->pool, &p->buffer) != kCVReturnSuccess) {
        // Should not happen; a scratch frame keeps libVLC from writing to NULL.
        static uint8_t *scratch;
        if (!scratch) scratch = calloc(1, 64 << 20);
        planes[0] = planes[1] = scratch;
        return p;
    }
    CVPixelBufferLockBaseAddress(p->buffer, 0);
    p->locked = 1;
    planes[0] = CVPixelBufferGetBaseAddressOfPlane(p->buffer, 0);
    planes[1] = CVPixelBufferGetBaseAddressOfPlane(p->buffer, 1);
    planes[2] = NULL;
    return p;
}

void jvl_unlock(void *opaque, void *picture, void *const *planes) {
    JvlPicture *p = picture;
    if (p->locked) CVPixelBufferUnlockBaseAddress(p->buffer, 0);
    p->locked = 0;
    ((JVL *)opaque)->decoded++;
}

/** Colours as stated, or as the frame path has always guessed them: 10-bit UHD is BT.2020, HD BT.709, SD BT.601. */
static void tag(JVL *v, CVPixelBufferRef b) {
    JvlColour c = colourOf(v);
    int prim = c.primaries, trc = c.transfer, mtx = c.matrix;
    OSType f = CVPixelBufferGetPixelFormatType(b);
    BOOL tenBit = f == kCVPixelFormatType_420YpCbCr10BiPlanarVideoRange || f == kCVPixelFormatType_420YpCbCr10BiPlanarFullRange;
    BOOL uhd = tenBit && (v->width >= 3840 || v->height >= 2160);
    int guess = uhd ? 9 : (v->height >= 720 || v->width >= 1280 ? 1 : 6);
    if (mtx == 0 || mtx == 2) mtx = guess;
    if (prim == 0 || prim == 2) prim = guess;
    if (trc == 0 || trc == 2) trc = 1;
    CFStringRef ps = CVColorPrimariesGetStringForIntegerCodePoint(prim);
    CFStringRef ts = CVTransferFunctionGetStringForIntegerCodePoint(trc);
    CFStringRef ms = CVYCbCrMatrixGetStringForIntegerCodePoint(mtx);
    if (ps) CVBufferSetAttachment(b, kCVImageBufferColorPrimariesKey, ps, kCVAttachmentMode_ShouldPropagate);
    if (ts) CVBufferSetAttachment(b, kCVImageBufferTransferFunctionKey, ts, kCVAttachmentMode_ShouldPropagate);
    if (ms) CVBufferSetAttachment(b, kCVImageBufferYCbCrMatrixKey, ms, kCVAttachmentMode_ShouldPropagate);
    if (c.mastering) CVBufferSetAttachment(b, kCVImageBufferMasteringDisplayColorVolumeKey, c.mastering, kCVAttachmentMode_ShouldPropagate);
    if (c.lightLevel) CVBufferSetAttachment(b, kCVImageBufferContentLightLevelInfoKey, c.lightLevel, kCVAttachmentMode_ShouldPropagate);
    os_unfair_lock_lock(&v->colourLock);
    if (!v->firstTagged) {
        v->firstTagged = 1; v->firstTransfer = trc; v->firstPrimaries = prim;
        v->firstMastering = c.mastering != NULL; v->firstLightLevel = c.lightLevel != NULL;
    }
    v->taggedSinceReset++;
    os_unfair_lock_unlock(&v->colourLock);
    releaseColour(c); // the attachments hold their own references
}

/** For the device gate's harness: forgets the pictures tagged so far, so [jvl_first_tag] reports the next one (a new video's format callback does it too). */
void jvl_tag_reset(void *h) {
    JVL *v = h;
    os_unfair_lock_lock(&v->colourLock);
    v->firstTagged = 0; v->taggedSinceReset = 0;
    os_unfair_lock_unlock(&v->colourLock);
}

/**
 * The first picture tagged since [jvl_tag_reset], as it was tagged: [out] gets whether there was one,
 * its transfer and primaries code points, whether it carried mastering display and light level
 * data, and how many pictures were tagged since.
 */
void jvl_first_tag(void *h, long *out) {
    JVL *v = h;
    os_unfair_lock_lock(&v->colourLock);
    out[0] = v->firstTagged; out[1] = v->firstTransfer; out[2] = v->firstPrimaries;
    out[3] = v->firstMastering; out[4] = v->firstLightLevel; out[5] = v->taggedSinceReset;
    os_unfair_lock_unlock(&v->colourLock);
}

void jvl_display(void *opaque, void *picture) {
    JVL *v = opaque;
    JvlPicture *p = picture;
    if (!p->buffer || !v->layer) return;
    if (p->locked) { CVPixelBufferUnlockBaseAddress(p->buffer, 0); p->locked = 0; }
    uint64_t now = mach_absolute_time();
    if (v->lastShown && now - v->lastShown < v->minInterval) { v->skipped++; drop(p); return; }
    v->lastShown = now;
    tag(v, p->buffer);
    if (!v->desc || !CMVideoFormatDescriptionMatchesImageBuffer(v->desc, p->buffer)) {
        if (v->desc) CFRelease(v->desc);
        v->desc = NULL;
        if (CMVideoFormatDescriptionCreateForImageBuffer(NULL, p->buffer, &v->desc) != noErr) { drop(p); return; }
    }
    // Shown at once; in Picture-in-Picture stamped with the layer's own time, so its renderer agrees.
    CMTime pts = v->timed ? CMTimebaseGetTime(v->timebase) : CMClockGetTime(CMClockGetHostTimeClock());
    CMSampleTimingInfo timing = { kCMTimeInvalid, pts, kCMTimeInvalid };
    CMSampleBufferRef sample = NULL;
    if (CMSampleBufferCreateReadyWithImageBuffer(NULL, p->buffer, v->desc, &timing, &sample) != noErr) { drop(p); return; }
    CFArrayRef att = CMSampleBufferGetSampleAttachmentsArray(sample, true);
    CFDictionarySetValue((CFMutableDictionaryRef)CFArrayGetValueAtIndex(att, 0), kCMSampleAttachmentKey_DisplayImmediately, kCFBooleanTrue);
    if (v->layer.status == AVQueuedSampleBufferRenderingStatusFailed) [v->layer flush];
    [v->layer enqueueSampleBuffer:sample];
    CFRelease(sample);
    drop(p); // The sample holds the buffer until the layer has shown it.
    v->shown++;
}
