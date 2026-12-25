// The AVIF decoder the renderer carries: libavif reading the file, dav1d decoding the AV1
// picture inside it.
//
// For every platform whose system cannot read AVIF: Linux, Windows without the AV1 video
// extension, macOS before 13 and iOS before 16. Compiled by the renderer's build scripts
// against the libavif and dav1d that renderer/scripts/build-avif.sh builds at pinned
// versions, and linked into the renderer with them.
//
// Nothing calls this by name. When the program starts it puts its two functions into the
// renderer's slots (`c/avif.def`), and the renderer reads an AVIF through the slot.
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include <avif/avif.h>

typedef int (*dxc_image_decode_fn)(const uint8_t *data, size_t size, uint32_t *width,
                                   uint32_t *height, uint8_t **rgba);
typedef void (*dxc_image_free_fn)(uint8_t *rgba);

extern dxc_image_decode_fn dxc_avif_bundled_decode;
extern dxc_image_free_fn dxc_avif_bundled_free;

// The first picture of the file, as 8-bit RGBA that is not premultiplied, `width * 4` bytes
// to a row. A sequence (`avis`) gives its first frame: an animated AVIF is drawn still.
static int dxc_avif_decode(const uint8_t *data, size_t size, uint32_t *width, uint32_t *height,
                           uint8_t **rgba) {
    *rgba = NULL;
    avifDecoder *decoder = avifDecoderCreate();
    if (decoder == NULL) return -1;
    // A picture is decoded on the thread that asked, once, at registration.
    decoder->maxThreads = 1;
    int status = -1;
    avifRGBImage rgb;
    memset(&rgb, 0, sizeof rgb);
    if (avifDecoderSetIOMemory(decoder, data, size) != AVIF_RESULT_OK) goto done;
    if (avifDecoderParse(decoder) != AVIF_RESULT_OK) goto done;
    if (avifDecoderNextImage(decoder) != AVIF_RESULT_OK) goto done;
    avifRGBImageSetDefaults(&rgb, decoder->image);
    rgb.format = AVIF_RGB_FORMAT_RGBA;
    rgb.depth = 8;
    if (avifRGBImageAllocatePixels(&rgb) != AVIF_RESULT_OK) goto done;
    if (avifImageYUVToRGB(decoder->image, &rgb) != AVIF_RESULT_OK) goto done;
    size_t row = (size_t)rgb.width * 4u;
    uint8_t *pixels = malloc(row * rgb.height);
    if (pixels == NULL) goto done;
    // Copied row by row: libavif may pad its rows, and the renderer reads them packed.
    for (uint32_t y = 0; y < rgb.height; y++) {
        memcpy(pixels + row * y, rgb.pixels + (size_t)rgb.rowBytes * y, row);
    }
    *width = rgb.width;
    *height = rgb.height;
    *rgba = pixels;
    status = 0;
done:
    avifRGBImageFreePixels(&rgb);
    avifDecoderDestroy(decoder);
    return status;
}

static void dxc_avif_free(uint8_t *rgba) { free(rgba); }

// Named by the renderer's entry point, so that a link taking members from the renderer's
// archive by name takes this one, and with it the initialiser below. Answers whether the
// decoder is in its slot.
int dxc_avif_anchor(void) { return dxc_avif_bundled_decode != 0; }

static void dxc_avif_install(void) {
    dxc_avif_bundled_decode = dxc_avif_decode;
    dxc_avif_bundled_free = dxc_avif_free;
}

// Run before main, in the C runtime's own initialiser table on Windows, where the MSVC
// runtime is the one that starts the program.
#if defined(_MSC_VER)
// Not static: nothing refers to it, and clang leaves out a static nobody refers to, section
// and all, which left this never run.
#pragma section(".CRT$XCU", read)
__declspec(allocate(".CRT$XCU")) void (*const dxc_avif_install_entry)(void) = dxc_avif_install;
#else
__attribute__((constructor)) static void dxc_avif_install_at_start(void) { dxc_avif_install(); }
#endif
