/*
 * file-drag: drags files onto another application's window with real mouse input, on Windows.
 *
 * It opens a small window of its own, presses the mouse on it, starts an OLE drag that carries
 * the files as CF_HDROP, moves the pointer over the other window and lets go, as a drag out of
 * Explorer does. OLE then calls the other window's drop target in its own process.
 *
 * Usage: file-drag <window title> <x> <y> drop|leave <path>...
 * x and y are in the other window's client area, in pixels. `drop` lets go there. `leave` comes
 * back and lets go over the window the drag started from, which takes nothing.
 *
 * Exit status: 0 the drag ended as asked (dropped and taken, or left and not taken), 1 the
 * window did not take the files or took them after a leave, 2 the drag could not be made.
 * Built and used by check-file-drop.sh: cl file-drag.c user32.lib ole32.lib shell32.lib
 */
#define _WIN32_WINNT 0x0A00
#define WINVER 0x0A00
#define UNICODE
#define _UNICODE
#define COBJMACROS
#include <windows.h>
#include <ole2.h>
#include <shellapi.h>
#include <shlobj.h>
#include <stdio.h>
#include <stdlib.h>

#define SIDE 120

static HWND source_window;
static POINT over;
static int leaving;
static IDataObject *files;
/* The press reached this window, and OLE has asked whether the drag goes on. */
static volatile LONG pressed;
static volatile LONG dragging;
static int status = 2;

static void quit(int code, const char *why) {
    printf("file-drag: %s\n", why);
    fflush(stdout);
    /* Whatever happened, the button is not left held. */
    INPUT up;
    ZeroMemory(&up, sizeof up);
    up.type = INPUT_MOUSE;
    up.mi.dwFlags = MOUSEEVENTF_LEFTUP;
    if (GetAsyncKeyState(VK_LBUTTON) & 0x8000) SendInput(1, &up, sizeof up);
    ExitProcess((UINT)code);
}

/* The drag's own side: it goes on while the button is held and drops when it is let go. */
static HRESULT STDMETHODCALLTYPE source_query(IDropSource *self, REFIID id, void **out) {
    if (IsEqualIID(id, &IID_IUnknown) || IsEqualIID(id, &IID_IDropSource)) {
        *out = self;
        return S_OK;
    }
    *out = NULL;
    return E_NOINTERFACE;
}
static ULONG STDMETHODCALLTYPE source_add_ref(IDropSource *self) { (void)self; return 1; }
static ULONG STDMETHODCALLTYPE source_release(IDropSource *self) { (void)self; return 1; }
static HRESULT STDMETHODCALLTYPE source_continue(IDropSource *self, BOOL escape, DWORD keys) {
    (void)self;
    InterlockedExchange(&dragging, 1);
    if (escape) return DRAGDROP_S_CANCEL;
    return (keys & MK_LBUTTON) ? S_OK : DRAGDROP_S_DROP;
}
static HRESULT STDMETHODCALLTYPE source_feedback(IDropSource *self, DWORD effect) {
    (void)self;
    (void)effect;
    return DRAGDROP_S_USEDEFAULTCURSORS;
}
static IDropSourceVtbl source_vtable = {
    source_query, source_add_ref, source_release, source_continue, source_feedback,
};
static IDropSource drop_source = { &source_vtable };

static void mouse(DWORD flags, POINT at) {
    INPUT input;
    ZeroMemory(&input, sizeof input);
    input.type = INPUT_MOUSE;
    input.mi.dx = (LONG)(((LONGLONG)at.x * 65536 + 32768) / GetSystemMetrics(SM_CXSCREEN));
    input.mi.dy = (LONG)(((LONGLONG)at.y * 65536 + 32768) / GetSystemMetrics(SM_CYSCREEN));
    input.mi.dwFlags = flags | MOUSEEVENTF_ABSOLUTE;
    if (SendInput(1, &input, sizeof input) != 1) quit(2, "the system refused the mouse input");
}

static void glide(POINT from, POINT to) {
    for (int step = 1; step <= 20; step++) {
        POINT at = { from.x + (to.x - from.x) * step / 20, from.y + (to.y - from.y) * step / 20 };
        mouse(MOUSEEVENTF_MOVE, at);
        Sleep(15);
    }
}

/* The hand on the mouse, on a thread of its own: DoDragDrop runs a loop on the window's. */
static DWORD WINAPI hand(void *unused) {
    (void)unused;
    RECT box;
    GetWindowRect(source_window, &box);
    POINT home = { (box.left + box.right) / 2, (box.top + box.bottom) / 2 };
    Sleep(300);
    mouse(MOUSEEVENTF_MOVE, home);
    Sleep(100);
    mouse(MOUSEEVENTF_LEFTDOWN, home);
    for (int waited = 0; !pressed && waited < 100; waited++) Sleep(50);
    if (!pressed) {
        HWND under = WindowFromPoint(home);
        wchar_t name[128] = L"no window";
        if (under != NULL) GetClassNameW(under, name, 128);
        printf("file-drag: under the press: %ls\n", name);
        quit(2, "the press did not reach the window the drag starts from");
    }
    /* OLE asks only when the mouse or a key does something, so the hand does not hold still. */
    for (int waited = 0; !dragging && waited < 100; waited++) {
        POINT beside = { home.x + (waited % 2 ? 0 : 4), home.y };
        mouse(MOUSEEVENTF_MOVE, beside);
        Sleep(50);
    }
    if (!dragging) quit(2, "the press did not start a drag");
    glide(home, over);
    Sleep(200);
    if (leaving) {
        glide(over, home);
        Sleep(200);
    }
    mouse(MOUSEEVENTF_LEFTUP, leaving ? home : over);
    Sleep(10000);
    quit(2, "the drag did not end within 10 s of letting go");
    return 0;
}

static LRESULT CALLBACK source_proc(HWND window, UINT message, WPARAM w, LPARAM l) {
    if (message == WM_LBUTTONDOWN && !pressed) {
        InterlockedExchange(&pressed, 1);
        DWORD effect = DROPEFFECT_NONE;
        HRESULT result = DoDragDrop(files, &drop_source, DROPEFFECT_COPY, &effect);
        int taken = result == DRAGDROP_S_DROP && effect == DROPEFFECT_COPY;
        printf("file-drag: DoDragDrop 0x%08lx effect %lu\n", (unsigned long)result, (unsigned long)effect);
        if (FAILED(result)) quit(2, "the drag failed");
        status = taken == !leaving ? 0 : 1;
        PostQuitMessage(0);
        return 0;
    }
    return DefWindowProcW(window, message, w, l);
}

/* The files as Explorer lists them: a DROPFILES and the paths after it, each ended by a zero. */
static HGLOBAL hdrop(int count, wchar_t **paths) {
    size_t units = 1;
    for (int i = 0; i < count; i++) units += wcslen(paths[i]) + 1;
    HGLOBAL memory = GlobalAlloc(GHND, sizeof(DROPFILES) + units * sizeof(wchar_t));
    if (memory == NULL) return NULL;
    DROPFILES *drop = GlobalLock(memory);
    drop->pFiles = sizeof(DROPFILES);
    drop->fWide = TRUE;
    wchar_t *out = (wchar_t *)(drop + 1);
    for (int i = 0; i < count; i++) {
        size_t length = wcslen(paths[i]) + 1;
        memcpy(out, paths[i], length * sizeof(wchar_t));
        out += length;
    }
    GlobalUnlock(memory);
    return memory;
}

int main(void) {
    int argc = 0;
    wchar_t **argv = CommandLineToArgvW(GetCommandLineW(), &argc);
    if (argv == NULL || argc < 6) {
        fprintf(stderr, "usage: file-drag <window title> <x> <y> drop|leave <path>...\n");
        return 2;
    }
    leaving = wcscmp(argv[4], L"leave") == 0;
    SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
    if (FAILED(OleInitialize(NULL))) quit(2, "OLE did not start");

    HWND target = FindWindowW(NULL, argv[1]);
    if (target == NULL) quit(2, "no window has that title");
    /* Beside the window the drag starts from, and above whatever else is on the desktop. */
    if (!SetWindowPos(target, HWND_TOPMOST, SIDE + 60, 20, 0, 0, SWP_NOSIZE | SWP_NOACTIVATE)) {
        quit(2, "the window could not be moved");
    }
    over.x = _wtoi(argv[2]);
    over.y = _wtoi(argv[3]);
    ClientToScreen(target, &over);
    HWND under = WindowFromPoint(over);
    if (under == NULL || GetAncestor(under, GA_ROOT) != target) quit(2, "the point is not in the window");

    HRESULT made = SHCreateDataObject(NULL, 0, NULL, NULL, &IID_IDataObject, (void **)&files);
    HGLOBAL list = hdrop(argc - 5, argv + 5);
    if (FAILED(made) || list == NULL) quit(2, "the files could not be put in a data object");
    FORMATETC format = { CF_HDROP, NULL, DVASPECT_CONTENT, -1, TYMED_HGLOBAL };
    STGMEDIUM medium;
    ZeroMemory(&medium, sizeof medium);
    medium.tymed = TYMED_HGLOBAL;
    medium.hGlobal = list;
    if (FAILED(IDataObject_SetData(files, &format, &medium, TRUE))) quit(2, "the data object refused the files");

    WNDCLASSW kind;
    ZeroMemory(&kind, sizeof kind);
    kind.lpfnWndProc = source_proc;
    kind.hInstance = GetModuleHandleW(NULL);
    kind.hbrBackground = (HBRUSH)(COLOR_WINDOW + 1);
    kind.lpszClassName = L"file-drag-source";
    RegisterClassW(&kind);
    source_window = CreateWindowExW(WS_EX_TOPMOST | WS_EX_TOOLWINDOW, kind.lpszClassName, L"file-drag",
                                    WS_POPUP | WS_VISIBLE, 20, 20, SIDE, SIDE, NULL, NULL, kind.hInstance, NULL);
    if (source_window == NULL) quit(2, "the drag's own window did not open");
    if (CreateThread(NULL, 0, hand, NULL, 0, NULL) == NULL) quit(2, "no thread for the mouse");

    MSG message;
    while (GetMessageW(&message, NULL, 0, 0) > 0) {
        TranslateMessage(&message);
        DispatchMessageW(&message);
    }
    quit(status, status == 0 ? (leaving ? "left" : "dropped") : (leaving ? "taken after leaving" : "not taken"));
    return status;
}
