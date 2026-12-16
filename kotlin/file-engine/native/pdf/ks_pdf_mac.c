// ks_pdf_mac: the file engine's macOS PDF helper (specs/file-engine.md, "PDF").
//
// A tiny command-line program built at build time with clang against the OS's own CoreGraphics
// PDF renderer (CGPDFDocument) and ImageIO; no PDF library. The JVM runs it as a separate process
// per call so a hostile PDF can never crash or hang the host app: the caller kills it on timeout.
//
// Protocol (shared with the Windows helper, ks-pdf-windows.ps1):
//   ks_pdf_mac info   <src> <maxPages>
//   ks_pdf_mac render <src> <pageIndex0> <widthPx> <heightPx>
// <src> is a file path, or "-" to read the PDF bytes from stdin.
// info writes "OK <pageCount>\n" then "<widthPt> <heightPt>\n" per page (crop box, rotation applied).
// render writes one PNG image. Exit codes: 0 ok, 2 usage, 10 malformed, 11 password protected,
// 12 page out of range, 13 too many pages, 14 render failed. A short reason goes to stderr.
//
// Safety: CoreGraphics only rasterises: it runs no PDF JavaScript, follows no link or launch
// action and opens no connection. (A self-applied sandbox_init("no-network") was tried and left
// out: the deprecated call SIGKILLs the process when its parent is already sandboxed.)

#include <CoreFoundation/CoreFoundation.h>
#include <CoreGraphics/CoreGraphics.h>
#include <ImageIO/ImageIO.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

enum { EXIT_USAGE = 2, EXIT_MALFORMED = 10, EXIT_PASSWORD = 11, EXIT_RANGE = 12,
       EXIT_TOO_MANY_PAGES = 13, EXIT_RENDER = 14 };

static int fail(int code, const char *msg) {
    fprintf(stderr, "%s\n", msg);
    return code;
}

static CFDataRef read_stdin(void) {
    size_t cap = 1 << 20, len = 0;
    unsigned char *buf = malloc(cap);
    if (!buf) return NULL;
    for (;;) {
        if (len == cap) {
            cap *= 2;
            unsigned char *next = realloc(buf, cap);
            if (!next) { free(buf); return NULL; }
            buf = next;
        }
        size_t n = fread(buf + len, 1, cap - len, stdin);
        if (n == 0) break;
        len += n;
    }
    CFDataRef data = CFDataCreate(kCFAllocatorDefault, buf, (CFIndex)len);
    free(buf);
    return data;
}

static CGPDFDocumentRef open_document(const char *src) {
    CGDataProviderRef provider = NULL;
    if (strcmp(src, "-") == 0) {
        CFDataRef data = read_stdin();
        if (!data) return NULL;
        provider = CGDataProviderCreateWithCFData(data);
        CFRelease(data);
    } else {
        provider = CGDataProviderCreateWithFilename(src);
    }
    if (!provider) return NULL;
    CGPDFDocumentRef doc = CGPDFDocumentCreateWithProvider(provider);
    CGDataProviderRelease(provider);
    return doc;
}

static int normalized_rotation(CGPDFPageRef page) {
    int r = CGPDFPageGetRotationAngle(page) % 360;
    if (r < 0) r += 360;
    return (r / 90) * 90;
}

static void page_size(CGPDFPageRef page, double *w, double *h) {
    CGRect box = CGPDFPageGetBoxRect(page, kCGPDFCropBox);
    int rot = normalized_rotation(page);
    if (rot == 90 || rot == 270) { *w = box.size.height; *h = box.size.width; }
    else { *w = box.size.width; *h = box.size.height; }
}

static int write_png(CGImageRef image) {
    CFMutableDataRef out = CFDataCreateMutable(kCFAllocatorDefault, 0);
    CGImageDestinationRef dest = CGImageDestinationCreateWithData(out, CFSTR("public.png"), 1, NULL);
    if (!dest) { CFRelease(out); return 0; }
    CGImageDestinationAddImage(dest, image, NULL);
    int ok = CGImageDestinationFinalize(dest);
    CFRelease(dest);
    if (ok) {
        size_t len = (size_t)CFDataGetLength(out);
        ok = fwrite(CFDataGetBytePtr(out), 1, len, stdout) == len && fflush(stdout) == 0;
    }
    CFRelease(out);
    return ok;
}

static int render(CGPDFPageRef page, long width, long height) {
    CGColorSpaceRef rgb = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
    CGContextRef ctx = CGBitmapContextCreate(NULL, (size_t)width, (size_t)height, 8, 0, rgb,
                                             (CGBitmapInfo)kCGImageAlphaPremultipliedLast);
    CGColorSpaceRelease(rgb);
    if (!ctx) return fail(EXIT_RENDER, "Could not allocate the page bitmap.");

    CGContextSetRGBFillColor(ctx, 1, 1, 1, 1);
    CGContextFillRect(ctx, CGRectMake(0, 0, (CGFloat)width, (CGFloat)height));
    CGContextSetInterpolationQuality(ctx, kCGInterpolationHigh);

    CGRect box = CGPDFPageGetBoxRect(page, kCGPDFCropBox);
    double wPt, hPt;
    page_size(page, &wPt, &hPt);
    CGContextScaleCTM(ctx, (CGFloat)(width / wPt), (CGFloat)(height / hPt));
    switch (normalized_rotation(page)) {
        case 90:  CGContextTranslateCTM(ctx, 0, (CGFloat)hPt); CGContextRotateCTM(ctx, (CGFloat)-M_PI_2); break;
        case 180: CGContextTranslateCTM(ctx, (CGFloat)wPt, (CGFloat)hPt); CGContextRotateCTM(ctx, (CGFloat)M_PI); break;
        case 270: CGContextTranslateCTM(ctx, (CGFloat)wPt, 0); CGContextRotateCTM(ctx, (CGFloat)M_PI_2); break;
        default: break;
    }
    CGContextTranslateCTM(ctx, -box.origin.x, -box.origin.y);
    CGContextClipToRect(ctx, box);
    CGContextDrawPDFPage(ctx, page);

    CGImageRef image = CGBitmapContextCreateImage(ctx);
    CGContextRelease(ctx);
    if (!image) return fail(EXIT_RENDER, "Could not read the page bitmap.");
    int ok = write_png(image);
    CGImageRelease(image);
    return ok ? 0 : fail(EXIT_RENDER, "Could not write the PNG image.");
}

int main(int argc, char **argv) {
    if (argc < 3) return fail(EXIT_USAGE, "usage: ks_pdf_mac info|render <src> ...");
    const char *mode = argv[1];
    int isInfo = strcmp(mode, "info") == 0;
    if (!(isInfo && argc == 4) && !(strcmp(mode, "render") == 0 && argc == 6)) {
        return fail(EXIT_USAGE, "usage: ks_pdf_mac info <src> <maxPages> | render <src> <page> <w> <h>");
    }

    CGPDFDocumentRef doc = open_document(argv[2]);
    if (!doc) return fail(EXIT_MALFORMED, "Not a readable PDF.");
    if (CGPDFDocumentIsEncrypted(doc) && !CGPDFDocumentIsUnlocked(doc) &&
        !CGPDFDocumentUnlockWithPassword(doc, "")) {
        CGPDFDocumentRelease(doc);
        return fail(EXIT_PASSWORD, "The PDF needs a password.");
    }
    size_t count = CGPDFDocumentGetNumberOfPages(doc);
    if (count == 0) {
        CGPDFDocumentRelease(doc);
        return fail(EXIT_MALFORMED, "The PDF has no pages.");
    }

    int code = 0;
    if (isInfo) {
        long maxPages = strtol(argv[3], NULL, 10);
        if ((long)count > maxPages) {
            CGPDFDocumentRelease(doc);
            return fail(EXIT_TOO_MANY_PAGES, "The PDF has more pages than allowed.");
        }
        printf("OK %zu\n", count);
        for (size_t i = 1; i <= count; i++) {
            CGPDFPageRef page = CGPDFDocumentGetPage(doc, i);
            double w = 0, h = 0;
            if (page) page_size(page, &w, &h);
            printf("%.3f %.3f\n", w, h);
        }
        fflush(stdout);
    } else {
        long index = strtol(argv[3], NULL, 10);
        long width = strtol(argv[4], NULL, 10);
        long height = strtol(argv[5], NULL, 10);
        if (index < 0 || (size_t)index >= count) {
            code = fail(EXIT_RANGE, "No such page.");
        } else if (width <= 0 || height <= 0) {
            code = fail(EXIT_USAGE, "Bad image size.");
        } else {
            CGPDFPageRef page = CGPDFDocumentGetPage(doc, (size_t)index + 1);
            code = page ? render(page, width, height) : fail(EXIT_MALFORMED, "Unreadable page.");
        }
    }
    CGPDFDocumentRelease(doc);
    return code;
}
