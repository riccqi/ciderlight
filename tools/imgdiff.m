// Compares two screenshots; tools/compare-versions.sh builds and runs it.
// imgdiff a.png b.png out.png: writes a, b and |a - b| x4 side by side (1800 px wide), and prints the mean absolute
// difference and the share of pixels off by more than 24/255 in any channel.
#import <Foundation/Foundation.h>
#import <CoreGraphics/CoreGraphics.h>
#import <ImageIO/ImageIO.h>
static uint8_t *load(const char *p, size_t *w, size_t *h) {
    CFURLRef u = CFURLCreateFromFileSystemRepresentation(NULL, (const UInt8 *)p, strlen(p), false);
    CGImageSourceRef s = CGImageSourceCreateWithURL(u, NULL); if (!s) { fprintf(stderr, "cannot read %s\n", p); exit(1); }
    CGImageRef im = CGImageSourceCreateImageAtIndex(s, 0, NULL);
    *w = CGImageGetWidth(im); *h = CGImageGetHeight(im);
    uint8_t *px = calloc(*w * *h, 4);
    CGColorSpaceRef cs = CGColorSpaceCreateDeviceRGB();
    CGContextRef c = CGBitmapContextCreate(px, *w, *h, 8, *w * 4, cs, (CGBitmapInfo)kCGImageAlphaPremultipliedLast);
    CGContextDrawImage(c, CGRectMake(0, 0, *w, *h), im);
    return px;
}
int main(int argc, char **argv) { @autoreleasepool {
    size_t w, h, w2, h2; uint8_t *a = load(argv[1], &w, &h), *b = load(argv[2], &w2, &h2);
    if (w != w2 || h != h2) { printf("size mismatch\n"); return 1; }
    size_t ow = w * 3; uint8_t *o = calloc(ow * h, 4); double sum = 0; size_t off = 0;
    for (size_t y = 0; y < h; y++) for (size_t x = 0; x < w; x++) {
        uint8_t *pa = a + (y * w + x) * 4, *pb = b + (y * w + x) * 4; int m = 0;
        for (int k = 0; k < 3; k++) { int d = abs(pa[k] - pb[k]); sum += d; if (d > m) m = d; }
        if (m > 24) off++;
        memcpy(o + (y * ow + x) * 4, pa, 4); memcpy(o + (y * ow + w + x) * 4, pb, 4);
        uint8_t *pd = o + (y * ow + 2 * w + x) * 4;
        for (int k = 0; k < 3; k++) { int d = abs(pa[k] - pb[k]) * 4; pd[k] = d > 255 ? 255 : d; } pd[3] = 255;
    }
    printf("mean_abs=%.2f/255 off_pixels=%.2f%%\n", sum / (w * h * 3.0), 100.0 * off / (w * h));
    CGColorSpaceRef cs = CGColorSpaceCreateDeviceRGB();
    CGContextRef c = CGBitmapContextCreate(o, ow, h, 8, ow * 4, cs, (CGBitmapInfo)kCGImageAlphaPremultipliedLast);
    CGImageRef im = CGBitmapContextCreateImage(c);
    size_t tw = 1800, th = h * tw / ow;
    CGContextRef t = CGBitmapContextCreate(NULL, tw, th, 8, 0, cs, (CGBitmapInfo)kCGImageAlphaPremultipliedLast);
    CGContextSetInterpolationQuality(t, kCGInterpolationHigh);
    CGContextDrawImage(t, CGRectMake(0, 0, tw, th), im);
    CGImageRef ti = CGBitmapContextCreateImage(t);
    CFURLRef u = CFURLCreateFromFileSystemRepresentation(NULL, (const UInt8 *)argv[3], strlen(argv[3]), false);
    CGImageDestinationRef d = CGImageDestinationCreateWithURL(u, CFSTR("public.png"), 1, NULL);
    CGImageDestinationAddImage(d, ti, NULL); CGImageDestinationFinalize(d);
    return 0;
} }
