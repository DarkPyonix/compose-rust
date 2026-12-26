// Windows' own AVIF decoder, through WIC.
//
// WIC reads AVIF when the AV1 video extension is installed (and the HEIF one on older
// Windows 10 builds). Without it no decoder takes the file, this answers nonzero, and the
// renderer reads the picture with the libavif and dav1d it carries (`c/dxc_avif.c`).
//
// Not window code: it decodes a picture and touches no window. Nothing calls it by name;
// when the program starts it puts its functions into the renderer's system slots
// (`desktop/c/avif.def`).
#define COBJMACROS
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <windows.h>
#include <wincodec.h>

typedef int (*dxc_image_decode_fn)(const uint8_t *data, size_t size, uint32_t *width,
                                   uint32_t *height, uint8_t **rgba);
typedef void (*dxc_image_free_fn)(uint8_t *rgba);

extern dxc_image_decode_fn dxc_avif_system_decode;
extern dxc_image_free_fn dxc_avif_system_free;

static int dxc_wic_decode(const uint8_t *data, size_t size, uint32_t *width, uint32_t *height,
                          uint8_t **rgba) {
    *rgba = NULL;
    if (size == 0 || size > 0xFFFFFFFFu) return -1;
    // The UI thread has COM already; a thread that does not is given it for this call.
    HRESULT com = CoInitializeEx(NULL, COINIT_APARTMENTTHREADED);
    int status = -1;
    IWICImagingFactory *factory = NULL;
    IWICStream *stream = NULL;
    IWICBitmapDecoder *decoder = NULL;
    IWICBitmapFrameDecode *frame = NULL;
    IWICBitmapSource *converted = NULL;
    if (FAILED(CoCreateInstance(&CLSID_WICImagingFactory, NULL, CLSCTX_INPROC_SERVER,
                                &IID_IWICImagingFactory, (void **)&factory))) goto done;
    if (FAILED(IWICImagingFactory_CreateStream(factory, &stream))) goto done;
    if (FAILED(IWICStream_InitializeFromMemory(stream, (BYTE *)data, (DWORD)size))) goto done;
    if (FAILED(IWICImagingFactory_CreateDecoderFromStream(
            factory, (IStream *)stream, NULL, WICDecodeMetadataCacheOnDemand, &decoder))) goto done;
    // The renderer checked the header before asking, so the bytes are an AVIF file.
    if (FAILED(IWICBitmapDecoder_GetFrame(decoder, 0, &frame))) goto done;
    if (FAILED(WICConvertBitmapSource(&GUID_WICPixelFormat32bppRGBA, (IWICBitmapSource *)frame,
                                      &converted))) goto done;
    UINT w = 0, h = 0;
    if (FAILED(IWICBitmapSource_GetSize(converted, &w, &h)) || w == 0 || h == 0) goto done;
    UINT stride = w * 4u;
    uint8_t *pixels = malloc((size_t)stride * h);
    if (pixels == NULL) goto done;
    if (FAILED(IWICBitmapSource_CopyPixels(converted, NULL, stride, stride * h, pixels))) {
        free(pixels);
        goto done;
    }
    *width = w;
    *height = h;
    *rgba = pixels;
    status = 0;
done:
    if (converted) IWICBitmapSource_Release(converted);
    if (frame) IWICBitmapFrameDecode_Release(frame);
    if (decoder) IWICBitmapDecoder_Release(decoder);
    if (stream) IWICStream_Release(stream);
    if (factory) IWICImagingFactory_Release(factory);
    if (SUCCEEDED(com)) CoUninitialize();
    return status;
}

static void dxc_wic_free(uint8_t *rgba) { free(rgba); }

static void dxc_wic_install(void) {
    dxc_avif_system_decode = dxc_wic_decode;
    dxc_avif_system_free = dxc_wic_free;
}

// Not static: nothing refers to it, and clang leaves out a static nobody refers to, section
// and all, which left this never run.
#pragma section(".CRT$XCU", read)
__declspec(allocate(".CRT$XCU")) void (*const dxc_wic_install_entry)(void) = dxc_wic_install;
