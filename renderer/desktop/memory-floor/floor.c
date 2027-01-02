// A plain Win32 window with one more part of the renderer behind it at a time, for
// scripts that read the process's memory from outside. README.md has the steps.
//
//   floor <run> [--scale <n>] [--frames <count>]
//
//   run 0    the parts are linked into the executable and never called
//   run 1    the last part is started, and nothing is drawn
//   run 2    it also draws on the CPU into a bitmap, which is copied to the window; every
//            line of the window changes with each frame
//   run 3    Compose only: a long list that scrolls with each frame, drawn and copied whole
//   run 4    Compose only: one line that changes with each frame, and only its rectangle is
//            drawn and copied
//
// With --frames it first draws that many frames one after another and prints how long they
// took, each from the first call to the copied window. Closes on WM_CLOSE.
#define UNICODE
#include <windows.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#ifdef FLOOR_KOTLIN
int floor_start(int run, int width, int height, int scale);
// Draws one frame. [changed] starts as the whole window, left, top, width and height, and the
// part writes the rectangle it drew there where that is smaller.
int floor_frame(void *pixels, int row_bytes, int frame, int *changed);
#else
static int floor_start(int run, int width, int height, int scale) {
    (void)run; (void)width; (void)height; (void)scale;
    return 0;
}
static int floor_frame(void *pixels, int row_bytes, int frame, int *changed) {
    (void)pixels; (void)row_bytes; (void)frame; (void)changed;
    return 0;
}
#endif

static HDC bitmap_dc;
static void *pixels;
static int width, height;

static LRESULT CALLBACK on_message(HWND window, UINT message, WPARAM wide, LPARAM low) {
    if (message == WM_DESTROY) {
        PostQuitMessage(0);
        return 0;
    }
    if (message == WM_PAINT && bitmap_dc != NULL) {
        PAINTSTRUCT paint;
        HDC dc = BeginPaint(window, &paint);
        BitBlt(dc, 0, 0, width, height, bitmap_dc, 0, 0, SRCCOPY);
        EndPaint(window, &paint);
        return 0;
    }
    // A window may be larger than the screen here: a build machine's is 1024 by 768.
    if (message == WM_GETMINMAXINFO) {
        MINMAXINFO *limits = (MINMAXINFO *)low;
        limits->ptMaxTrackSize.x = limits->ptMaxTrackSize.y = 8192;
        return 0;
    }
    return DefWindowProcW(window, message, wide, low);
}

static int by_size(const void *left, const void *right) {
    double a = *(const double *)left, b = *(const double *)right;
    return a < b ? -1 : a > b;
}

static int draw(HWND window, int frame) {
    int changed[4] = {0, 0, width, height};
    int drawn = floor_frame(pixels, width * 4, frame, changed);
    if (drawn != 0) return drawn;
    HDC dc = GetDC(window);
    BitBlt(dc, changed[0], changed[1], changed[2], changed[3], bitmap_dc, changed[0], changed[1], SRCCOPY);
    ReleaseDC(window, dc);
    GdiFlush();
    return 0;
}

int main(int count, char **arguments) {
    int run = count > 1 ? atoi(arguments[1]) : 0;
    int scale = 1, frames = 0;
    for (int index = 2; index + 1 < count; index += 2) {
        if (strcmp(arguments[index], "--scale") == 0) scale = atoi(arguments[index + 1]);
        else if (strcmp(arguments[index], "--frames") == 0) frames = atoi(arguments[index + 1]);
        else return 2;
    }
    if (scale < 1 || scale > 4 || frames < 0) return 2;
    SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
    width = 800 * scale;
    height = 600 * scale;

    WNDCLASSW kind = {0};
    kind.lpfnWndProc = on_message;
    kind.hInstance = GetModuleHandleW(NULL);
    kind.hCursor = LoadCursorW(NULL, (LPCWSTR)IDC_ARROW);
    kind.hbrBackground = (HBRUSH)(COLOR_WINDOW + 1);
    kind.lpszClassName = L"memory-floor";
    RegisterClassW(&kind);
    RECT outer = {0, 0, width, height};
    AdjustWindowRectEx(&outer, WS_OVERLAPPEDWINDOW, FALSE, 0);
    HWND window = CreateWindowExW(0, kind.lpszClassName, L"Memory floor", WS_OVERLAPPEDWINDOW, CW_USEDEFAULT,
                                  CW_USEDEFAULT, outer.right - outer.left, outer.bottom - outer.top, NULL, NULL,
                                  kind.hInstance, NULL);
    if (window == NULL) return 3;

    if (run > 0) {
        int started = floor_start(run, width, height, scale);
        if (started != 0) {
            printf("error: the part did not start (%d)\n", started);
            return 4;
        }
    }
    if (run > 1) {
        BITMAPINFO info = {0};
        info.bmiHeader.biSize = sizeof info.bmiHeader;
        info.bmiHeader.biWidth = width;
        info.bmiHeader.biHeight = -height;
        info.bmiHeader.biPlanes = 1;
        info.bmiHeader.biBitCount = 32;
        HDC dc = CreateCompatibleDC(NULL);
        HBITMAP bitmap = CreateDIBSection(dc, &info, DIB_RGB_COLORS, &pixels, NULL, 0);
        if (bitmap == NULL) return 5;
        SelectObject(dc, bitmap);
        bitmap_dc = dc;
    }
    ShowWindow(window, SW_SHOWNOACTIVATE);
    if (run > 1) {
        int drawn = draw(window, 0);
        if (drawn != 0) {
            printf("error: the first frame failed (%d)\n", drawn);
            return 6;
        }
        double *took = frames > 0 ? calloc((size_t)frames, sizeof *took) : NULL;
        LARGE_INTEGER rate, before, after;
        QueryPerformanceFrequency(&rate);
        for (int frame = 0; took != NULL && frame < frames; frame++) {
            QueryPerformanceCounter(&before);
            if (draw(window, frame + 1) != 0) return 6;
            QueryPerformanceCounter(&after);
            took[frame] = (double)(after.QuadPart - before.QuadPart) * 1000.0 / (double)rate.QuadPart;
        }
        if (took != NULL) {
            qsort(took, (size_t)frames, sizeof *took, by_size);
            printf("frames=%d size=%dx%d median_ms=%.2f p95_ms=%.2f max_ms=%.2f\n", frames, width, height,
                   took[frames / 2], took[frames * 95 / 100], took[frames - 1]);
            free(took);
        }
    }
    printf("ready run=%d size=%dx%d\n", run, width, height);
    fflush(stdout);
    MSG message;
    while (GetMessageW(&message, NULL, 0, 0) > 0) DispatchMessageW(&message);
    return 0;
}
