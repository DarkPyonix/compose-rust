/* The AVIF slots for a GraalVM native image, and plain functions its Kotlin can call.
 *
 * A Kotlin/Native renderer gets the slots from `avif.def` and reads them through the def's
 * inline wrappers. A native image has no cinterop: it calls C by name, through @CFunction,
 * and an inline function has no name to call. So this file defines the same slots and wraps
 * them in real functions. `dxc_avif.c` from libdxc_avif.a registers the bundled decoder into
 * them when the image starts, as it does in a Kotlin/Native renderer.
 *
 * Referring to dxc_avif_anchor here is what pulls dxc_avif.o out of the archive: nothing
 * else names it, and an archive member nobody names is not linked. */
#include <stddef.h>
#include <stdint.h>

typedef int (*dxc_image_decode_fn)(const uint8_t *data, size_t size, uint32_t *width,
                                   uint32_t *height, uint8_t **rgba);
typedef void (*dxc_image_free_fn)(uint8_t *rgba);

dxc_image_decode_fn dxc_avif_bundled_decode = 0;
dxc_image_free_fn dxc_avif_bundled_free = 0;
dxc_image_decode_fn dxc_avif_system_decode = 0;
dxc_image_free_fn dxc_avif_system_free = 0;

int dxc_avif_anchor(void);

int dxc_avif_graal_has_bundled(void) { return dxc_avif_anchor(); }

int dxc_avif_graal_decode(const uint8_t *data, int size, uint32_t *width, uint32_t *height,
                          uint8_t **rgba) {
    if (!dxc_avif_bundled_decode || size <= 0) return -1;
    return dxc_avif_bundled_decode(data, (size_t)size, width, height, rgba);
}

void dxc_avif_graal_free(uint8_t *rgba) {
    if (dxc_avif_bundled_free) dxc_avif_bundled_free(rgba);
}

/* The system's decoder, which only Windows registers (`windows/native/dxc_wic_avif.c`, WIC
 * with the AV1 extension). Elsewhere the slot stays empty and this answers no. */
int dxc_avif_graal_has_system(void) { return dxc_avif_system_decode != 0; }

int dxc_avif_graal_decode_system(const uint8_t *data, int size, uint32_t *width,
                                 uint32_t *height, uint8_t **rgba) {
    if (!dxc_avif_system_decode || size <= 0) return -1;
    return dxc_avif_system_decode(data, (size_t)size, width, height, rgba);
}

void dxc_avif_graal_free_system(uint8_t *rgba) {
    if (dxc_avif_system_free) dxc_avif_system_free(rgba);
}
