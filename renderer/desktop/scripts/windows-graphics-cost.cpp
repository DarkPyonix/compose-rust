// What each part of a Windows window's graphics costs in memory, with no toolkit in the process.
//
// The renderer's window makes a Direct3D 12 device, a Direct3D 11 device on top of it, a
// second Direct3D 11 device, a composition swapchain and two composition surfaces before it
// draws anything. This makes the same things one after another, in the order it is given them,
// and prints what the process holds after each, so a cost can be put down to one call and a
// call can be left out to see what it saves. The answer depends on the graphics driver, so it
// is worth running on every kind of card there is.
//
//   cl /nologo /EHsc /O2 windows-graphics-cost.cpp delayimp.lib /link ^
//      /DELAYLOAD:d3d11.dll /DELAYLOAD:d3d12.dll /DELAYLOAD:dxgi.dll /DELAYLOAD:dcomp.dll
//
// Loaded late, a graphics library is in the process only once a part needs it.
//
//   windows-graphics-cost.exe                       every part, as the window makes them
//   windows-graphics-cost.exe window d3d12 queue    only these, in this order
//
// Parts: window d3d12 queue on12 swapchain d3d11 surfaces texture, and three ways a window could
// be shown instead, each with nothing of the others in the process:
//
//   plainwindow bitmap          no graphics device: a bitmap in memory, copied with BitBlt
//   plainwindow d3d11 present11 one Direct3D 11 device and a swapchain of the window's size
//   plainwindow d3d12 queue present12  one Direct3D 12 device and the same
//   window d3d12 queue visual12 second12  one Direct3D 12 device whose swapchain is shown by a
//                               DirectComposition visual, and then a second window on that device
//
// `--warp` takes Windows' software adapter, `--size 1280x800` sets the window's size, `--hold 60`
// reads once more after that many seconds, and `--frames 300` then shows that many frames of one
// flat colour and prints how long each took. That is the way's own time, not the drawing's.
//
// Every line has the working set, the part of it that is this process's alone, private bytes
// (commit), and the memory the graphics kernel counts for the process on and off the card. A
// value that cannot be read is printed as `unread`.

#define UNICODE
#define NOMINMAX
#include <windows.h>
#include <d3d11_1.h>
#include <d3d11on12.h>
#include <d3d12.h>
#include <dcomp.h>
#include <dxgi1_4.h>
#include <psapi.h>
#include <stdio.h>
#include <stdlib.h>
#include <algorithm>
#include <string>
#include <vector>

#ifdef _MSC_VER
#pragma comment(lib, "d3d11")
#pragma comment(lib, "d3d12")
#pragma comment(lib, "dxgi")
#pragma comment(lib, "dcomp")
#pragma comment(lib, "user32")
#pragma comment(lib, "psapi")
#endif

static const double MB = 1024.0 * 1024.0;

static IDXGIFactory4 *factory;
static IDXGIAdapter1 *adapter;
static HWND window;
static ID3D12Device *device12;
static ID3D12CommandQueue *queue;
static ID3D11Device *on12;
static ID3D11DeviceContext *on12_context;
static ID3D11Device *device11;
static ID3D11DeviceContext *context11;
static UINT width = 1280;
static UINT height = 800;
static bool warp;

static void check(const char *what, HRESULT result) {
    if (SUCCEEDED(result)) return;
    printf("error: %s failed with 0x%08lx\n", what, (unsigned long)result);
    exit(1);
}

static void need(const char *part, const void *other, const char *name) {
    if (other != NULL) return;
    printf("error: %s needs %s before it\n", part, name);
    exit(2);
}

// The pages in memory that no other process shares, counted one by one.
static bool private_working_set(SIZE_T *bytes) {
    SYSTEM_INFO system;
    GetSystemInfo(&system);
    std::vector<PSAPI_WORKING_SET_EX_INFORMATION> pages;
    MEMORY_BASIC_INFORMATION region;
    for (char *at = NULL; VirtualQuery(at, &region, sizeof region) == sizeof region;
         at = (char *)region.BaseAddress + region.RegionSize) {
        if (region.State != MEM_COMMIT) continue;
        for (SIZE_T offset = 0; offset < region.RegionSize; offset += system.dwPageSize) {
            PSAPI_WORKING_SET_EX_INFORMATION page = {};
            page.VirtualAddress = (char *)region.BaseAddress + offset;
            pages.push_back(page);
        }
    }
    if (pages.empty() ||
        !QueryWorkingSetEx(GetCurrentProcess(), pages.data(), (DWORD)(pages.size() * sizeof pages[0]))) return false;
    SIZE_T count = 0;
    for (const auto &page : pages) count += page.VirtualAttributes.Valid && !page.VirtualAttributes.Shared;
    *bytes = count * system.dwPageSize;
    return true;
}

static std::string video(DXGI_MEMORY_SEGMENT_GROUP group) {
    IDXGIAdapter3 *asked = NULL;
    DXGI_QUERY_VIDEO_MEMORY_INFO info;
    std::string answer = "unread";
    if (adapter != NULL && SUCCEEDED(adapter->QueryInterface(IID_PPV_ARGS(&asked)))) {
        if (SUCCEEDED(asked->QueryVideoMemoryInfo(0, group, &info))) {
            char text[32];
            snprintf(text, sizeof text, "%.1f", (double)info.CurrentUsage / MB);
            answer = text;
        }
        asked->Release();
    }
    return answer;
}

static void report(const char *where) {
    static double last;
    // The list below is memory too, so the counters are read before it is made.
    PROCESS_MEMORY_COUNTERS_EX counters = {};
    counters.cb = sizeof counters;
    GetProcessMemoryInfo(GetCurrentProcess(), (PROCESS_MEMORY_COUNTERS *)&counters, sizeof counters);
    SIZE_T mine = 0;
    char alone[32] = "unread";
    if (private_working_set(&mine)) snprintf(alone, sizeof alone, "%.1f", (double)mine / MB);
    const double commit = (double)counters.PrivateUsage / MB;
    printf("%-22s private_bytes_mb=%7.1f (%+6.1f) working_set_mb=%6.1f private_working_set_mb=%s "
           "gpu_local_mb=%s gpu_nonlocal_mb=%s\n",
           where, commit, commit - last, (double)counters.WorkingSetSize / MB, alone,
           video(DXGI_MEMORY_SEGMENT_GROUP_LOCAL).c_str(), video(DXGI_MEMORY_SEGMENT_GROUP_NON_LOCAL).c_str());
    fflush(stdout);
    last = commit;
}

static void open_window(DWORD extended) {
    WNDCLASSW kind = {};
    kind.lpfnWndProc = DefWindowProcW;
    kind.hInstance = GetModuleHandleW(NULL);
    kind.lpszClassName = L"graphics-cost";
    RegisterClassW(&kind);
    window = CreateWindowExW(extended, kind.lpszClassName, L"graphics cost", WS_OVERLAPPEDWINDOW,
                             CW_USEDEFAULT, CW_USEDEFAULT, (int)width, (int)height, NULL, NULL, kind.hInstance, NULL);
    if (window == NULL) check("CreateWindowExW", HRESULT_FROM_WIN32(GetLastError()));
    ShowWindow(window, SW_SHOWNOACTIVATE);
}

// The renderer's window: what it shows is a composition surface, so Windows keeps no picture of it.
static void make_window() { open_window(WS_EX_NOREDIRECTIONBITMAP); }

static void make_plain_window() { open_window(0); }

static void make_d3d12() {
    for (UINT index = 0; !warp && factory->EnumAdapters1(index, &adapter) != DXGI_ERROR_NOT_FOUND; index++) {
        DXGI_ADAPTER_DESC1 described = {};
        adapter->GetDesc1(&described);
        if (!(described.Flags & DXGI_ADAPTER_FLAG_SOFTWARE) &&
            SUCCEEDED(D3D12CreateDevice(adapter, D3D_FEATURE_LEVEL_11_0, IID_PPV_ARGS(&device12)))) break;
        adapter->Release();
        adapter = NULL;
    }
    if (device12 == NULL) {
        check("EnumWarpAdapter", factory->EnumWarpAdapter(IID_PPV_ARGS(&adapter)));
        check("D3D12CreateDevice", D3D12CreateDevice(adapter, D3D_FEATURE_LEVEL_11_0, IID_PPV_ARGS(&device12)));
    }
    DXGI_ADAPTER_DESC1 described = {};
    adapter->GetDesc1(&described);
    printf("adapter: %ls%s\n", described.Description,
           described.Flags & DXGI_ADAPTER_FLAG_SOFTWARE ? " (software)" : "");
}

static void make_queue() {
    need("queue", device12, "d3d12");
    D3D12_COMMAND_QUEUE_DESC asked = {};
    check("CreateCommandQueue", device12->CreateCommandQueue(&asked, IID_PPV_ARGS(&queue)));
}

static void make_on12() {
    need("on12", queue, "queue");
    IUnknown *queues[] = {queue};
    check("D3D11On12CreateDevice", D3D11On12CreateDevice(device12, D3D11_CREATE_DEVICE_BGRA_SUPPORT, NULL, 0, queues, 1,
                                                         0, &on12, &on12_context, NULL));
}

static void make_d3d11() {
    // Alone in the process it finds its own adapter; beside Direct3D 12 it takes the same one.
    for (UINT index = 0; adapter == NULL && !warp && factory->EnumAdapters1(index, &adapter) != DXGI_ERROR_NOT_FOUND;
         index++) {
        DXGI_ADAPTER_DESC1 described = {};
        adapter->GetDesc1(&described);
        if (described.Flags & DXGI_ADAPTER_FLAG_SOFTWARE) {
            adapter->Release();
            adapter = NULL;
        }
    }
    if (adapter == NULL) check("EnumWarpAdapter", factory->EnumWarpAdapter(IID_PPV_ARGS(&adapter)));
    check("D3D11CreateDevice", D3D11CreateDevice(adapter, D3D_DRIVER_TYPE_UNKNOWN, NULL,
                                                 D3D11_CREATE_DEVICE_BGRA_SUPPORT, NULL, 0, D3D11_SDK_VERSION,
                                                 &device11, NULL, &context11));
}

// The swapchain the window makes only for its handle: two buffers of 8 by 8 pixels.
static void make_swapchain() {
    ID3D11Device *owner = on12 != NULL ? on12 : device11;
    need("swapchain", owner, "on12 or d3d11");
    DXGI_SWAP_CHAIN_DESC1 asked = {};
    asked.Width = 8;
    asked.Height = 8;
    asked.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
    asked.SampleDesc.Count = 1;
    asked.BufferUsage = DXGI_USAGE_RENDER_TARGET_OUTPUT;
    asked.BufferCount = 2;
    asked.SwapEffect = DXGI_SWAP_EFFECT_FLIP_SEQUENTIAL;
    asked.AlphaMode = DXGI_ALPHA_MODE_IGNORE;
    IDXGISwapChain1 *swapchain = NULL;
    check("CreateSwapChainForComposition", factory->CreateSwapChainForComposition(owner, &asked, NULL, &swapchain));
}

// Two surfaces of the window's size, each written once, one of them on screen.
static void make_surfaces() {
    ID3D11Device *owner = device11 != NULL ? device11 : on12;
    need("surfaces", owner, "d3d11 or on12");
    need("surfaces", window, "window");
    IDCompositionDesktopDevice *composition = NULL;
    IDCompositionTarget *target = NULL;
    IDCompositionVisual2 *visual = NULL;
    IDCompositionSurfaceFactory *surfaces = NULL;
    check("DCompositionCreateDevice2", DCompositionCreateDevice2(NULL, IID_PPV_ARGS(&composition)));
    check("CreateTargetForHwnd", composition->CreateTargetForHwnd(window, TRUE, &target));
    check("CreateVisual", composition->CreateVisual(&visual));
    check("CreateSurfaceFactory", composition->CreateSurfaceFactory(owner, &surfaces));
    for (int index = 0; index < 2; index++) {
        IDCompositionVirtualSurface *surface = NULL;
        check("CreateVirtualSurface", surfaces->CreateVirtualSurface(width, height, DXGI_FORMAT_B8G8R8A8_UNORM,
                                                                     DXGI_ALPHA_MODE_IGNORE, &surface));
        ID3D11Texture2D *into = NULL;
        POINT offset;
        check("BeginDraw", surface->BeginDraw(NULL, IID_PPV_ARGS(&into), &offset));
        ID3D11RenderTargetView *view = NULL;
        D3D11_TEXTURE2D_DESC described;
        into->GetDesc(&described);
        if (SUCCEEDED(owner->CreateRenderTargetView(into, NULL, &view))) {
            const FLOAT grey[] = {0.5f, 0.5f, 0.5f, 1.0f};
            (owner == device11 ? context11 : on12_context)->ClearRenderTargetView(view, grey);
            view->Release();
        }
        into->Release();
        check("EndDraw", surface->EndDraw());
        check("SetContent", visual->SetContent(surface));
    }
    check("SetRoot", target->SetRoot(visual));
    check("Commit", composition->Commit());
}

// The texture a frame is drawn into.
static void make_texture() {
    need("texture", device12, "d3d12");
    D3D12_HEAP_PROPERTIES heap = {};
    heap.Type = D3D12_HEAP_TYPE_DEFAULT;
    D3D12_RESOURCE_DESC asked = {};
    asked.Dimension = D3D12_RESOURCE_DIMENSION_TEXTURE2D;
    asked.Width = width;
    asked.Height = height;
    asked.DepthOrArraySize = 1;
    asked.MipLevels = 1;
    asked.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
    asked.SampleDesc.Count = 1;
    asked.Flags = D3D12_RESOURCE_FLAG_ALLOW_RENDER_TARGET;
    ID3D12Resource *texture = NULL;
    check("CreateCommittedResource",
          device12->CreateCommittedResource(&heap, D3D12_HEAP_FLAG_NONE, &asked, D3D12_RESOURCE_STATE_COMMON, NULL,
                                            IID_PPV_ARGS(&texture)));
}

// The ways a window could be shown instead, and how each shows one frame.
static HDC bitmap_dc;
static void *bitmap_bits;
static IDXGISwapChain3 *shown;
static ID3D12CommandAllocator *allocator;
static ID3D12GraphicsCommandList *commands;
static ID3D12DescriptorHeap *targets;
static ID3D12Fence *fence;
static UINT64 fence_value;
static HANDLE fence_event;
static void (*show_frame)(int frame);

static void show_bitmap(int frame) {
    memset(bitmap_bits, frame & 0xff, (size_t)width * height * 4);
    HDC dc = GetDC(window);
    BitBlt(dc, 0, 0, (int)width, (int)height, bitmap_dc, 0, 0, SRCCOPY);
    ReleaseDC(window, dc);
    GdiFlush();
}

static void make_bitmap() {
    need("bitmap", window, "plainwindow");
    BITMAPINFO info = {};
    info.bmiHeader.biSize = sizeof info.bmiHeader;
    info.bmiHeader.biWidth = (LONG)width;
    info.bmiHeader.biHeight = -(LONG)height;
    info.bmiHeader.biPlanes = 1;
    info.bmiHeader.biBitCount = 32;
    bitmap_dc = CreateCompatibleDC(NULL);
    HBITMAP bitmap = CreateDIBSection(bitmap_dc, &info, DIB_RGB_COLORS, &bitmap_bits, NULL, 0);
    need("bitmap", bitmap, "room for it");
    SelectObject(bitmap_dc, bitmap);
    show_frame = show_bitmap;
    show_frame(1);
}

static void make_swapchain_on(IUnknown *owner) {
    DXGI_SWAP_CHAIN_DESC1 asked = {};
    asked.Width = width;
    asked.Height = height;
    asked.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
    asked.SampleDesc.Count = 1;
    asked.BufferUsage = DXGI_USAGE_RENDER_TARGET_OUTPUT;
    asked.BufferCount = 2;
    asked.SwapEffect = DXGI_SWAP_EFFECT_FLIP_SEQUENTIAL;
    asked.Scaling = DXGI_SCALING_NONE;
    IDXGISwapChain1 *made = NULL;
    check("CreateSwapChainForHwnd", factory->CreateSwapChainForHwnd(owner, window, &asked, NULL, NULL, &made));
    check("IDXGISwapChain3", made->QueryInterface(IID_PPV_ARGS(&shown)));
    made->Release();
}

static void show_11(int frame) {
    ID3D11Texture2D *buffer = NULL;
    ID3D11RenderTargetView *view = NULL;
    check("GetBuffer", shown->GetBuffer(0, IID_PPV_ARGS(&buffer)));
    check("CreateRenderTargetView", device11->CreateRenderTargetView(buffer, NULL, &view));
    const FLOAT colour[] = {(frame & 0xff) / 255.0f, 0.5f, 0.5f, 1.0f};
    context11->ClearRenderTargetView(view, colour);
    view->Release();
    buffer->Release();
    check("Present", shown->Present(0, 0));
}

static void make_present11() {
    need("present11", device11, "d3d11");
    need("present11", window, "plainwindow");
    make_swapchain_on(device11);
    show_frame = show_11;
    show_frame(1);
}

static void show_12(int frame) {
    ID3D12Resource *buffer = NULL;
    check("GetBuffer", shown->GetBuffer(shown->GetCurrentBackBufferIndex(), IID_PPV_ARGS(&buffer)));
    D3D12_CPU_DESCRIPTOR_HANDLE view = targets->GetCPUDescriptorHandleForHeapStart();
    device12->CreateRenderTargetView(buffer, NULL, view);
    allocator->Reset();
    commands->Reset(allocator, NULL);
    D3D12_RESOURCE_BARRIER barrier = {};
    barrier.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    barrier.Transition.pResource = buffer;
    barrier.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
    barrier.Transition.StateBefore = D3D12_RESOURCE_STATE_PRESENT;
    barrier.Transition.StateAfter = D3D12_RESOURCE_STATE_RENDER_TARGET;
    commands->ResourceBarrier(1, &barrier);
    const FLOAT colour[] = {(frame & 0xff) / 255.0f, 0.5f, 0.5f, 1.0f};
    commands->ClearRenderTargetView(view, colour, 0, NULL);
    barrier.Transition.StateBefore = D3D12_RESOURCE_STATE_RENDER_TARGET;
    barrier.Transition.StateAfter = D3D12_RESOURCE_STATE_PRESENT;
    commands->ResourceBarrier(1, &barrier);
    check("Close", commands->Close());
    ID3D12CommandList *lists[] = {commands};
    queue->ExecuteCommandLists(1, lists);
    check("Present", shown->Present(0, 0));
    check("Signal", queue->Signal(fence, ++fence_value));
    if (fence->GetCompletedValue() < fence_value) {
        check("SetEventOnCompletion", fence->SetEventOnCompletion(fence_value, fence_event));
        WaitForSingleObject(fence_event, INFINITE);
    }
    buffer->Release();
}

static void make_commands12() {
    D3D12_DESCRIPTOR_HEAP_DESC asked = {};
    asked.Type = D3D12_DESCRIPTOR_HEAP_TYPE_RTV;
    asked.NumDescriptors = 1;
    check("CreateDescriptorHeap", device12->CreateDescriptorHeap(&asked, IID_PPV_ARGS(&targets)));
    check("CreateCommandAllocator",
          device12->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_DIRECT, IID_PPV_ARGS(&allocator)));
    check("CreateCommandList", device12->CreateCommandList(0, D3D12_COMMAND_LIST_TYPE_DIRECT, allocator, NULL,
                                                           IID_PPV_ARGS(&commands)));
    commands->Close();
    check("CreateFence", device12->CreateFence(0, D3D12_FENCE_FLAG_NONE, IID_PPV_ARGS(&fence)));
    fence_event = CreateEventW(NULL, FALSE, FALSE, NULL);
}

static void make_present12() {
    need("present12", queue, "queue");
    need("present12", window, "plainwindow");
    make_swapchain_on(queue);
    make_commands12();
    show_frame = show_12;
    show_frame(1);
}

// A window whose swapchain, on the one Direct3D 12 queue, is the content of a visual. The
// composition device is made without a graphics device: a swapchain brings its own.
static void show_on_visual() {
    static IDCompositionDesktopDevice *composition;
    if (composition == NULL) {
        check("DCompositionCreateDevice2", DCompositionCreateDevice2(NULL, IID_PPV_ARGS(&composition)));
    }
    DXGI_SWAP_CHAIN_DESC1 asked = {};
    asked.Width = width;
    asked.Height = height;
    asked.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
    asked.SampleDesc.Count = 1;
    asked.BufferUsage = DXGI_USAGE_RENDER_TARGET_OUTPUT;
    asked.BufferCount = 2;
    asked.SwapEffect = DXGI_SWAP_EFFECT_FLIP_SEQUENTIAL;
    asked.AlphaMode = DXGI_ALPHA_MODE_PREMULTIPLIED;
    IDXGISwapChain1 *made = NULL;
    check("CreateSwapChainForComposition", factory->CreateSwapChainForComposition(queue, &asked, NULL, &made));
    check("IDXGISwapChain3", made->QueryInterface(IID_PPV_ARGS(&shown)));
    made->Release();
    IDCompositionTarget *target = NULL;
    IDCompositionVisual2 *visual = NULL;
    check("CreateTargetForHwnd", composition->CreateTargetForHwnd(window, TRUE, &target));
    check("CreateVisual", composition->CreateVisual(&visual));
    check("SetContent", visual->SetContent(shown));
    check("SetRoot", target->SetRoot(visual));
    check("Commit", composition->Commit());
}

static void make_visual12() {
    need("visual12", queue, "queue");
    need("visual12", window, "window");
    show_on_visual();
    make_commands12();
    show_frame = show_12;
    show_frame(1);
}

static void make_second12() {
    need("second12", commands, "visual12");
    open_window(WS_EX_NOREDIRECTIONBITMAP);
    show_on_visual();
    show_frame(1);
}

static void time_frames(int count) {
    std::vector<double> took;
    LARGE_INTEGER rate, before, after;
    QueryPerformanceFrequency(&rate);
    for (int frame = 0; frame < count; frame++) {
        QueryPerformanceCounter(&before);
        show_frame(frame);
        QueryPerformanceCounter(&after);
        took.push_back((double)(after.QuadPart - before.QuadPart) * 1000.0 / (double)rate.QuadPart);
    }
    std::sort(took.begin(), took.end());
    printf("frames=%d size=%ux%u median_ms=%.2f p95_ms=%.2f\n", count, width, height, took[took.size() / 2],
           took[took.size() * 95 / 100]);
}

static void settle(DWORD milliseconds) {
    const ULONGLONG until = GetTickCount64() + milliseconds;
    while (GetTickCount64() < until) {
        MSG message;
        while (PeekMessageW(&message, NULL, 0, 0, PM_REMOVE)) DispatchMessageW(&message);
        Sleep(10);
    }
}

int main(int count, char **arguments) {
    struct {
        const char *name;
        void (*make)();
    } parts[] = {{"window", make_window}, {"d3d12", make_d3d12},         {"queue", make_queue},
                 {"on12", make_on12},     {"swapchain", make_swapchain}, {"d3d11", make_d3d11},
                 {"surfaces", make_surfaces}, {"texture", make_texture},
                 {"plainwindow", make_plain_window}, {"bitmap", make_bitmap},
                 {"present11", make_present11}, {"present12", make_present12},
                 {"visual12", make_visual12}, {"second12", make_second12}};
    std::vector<std::string> asked;
    int hold = 0;
    int frames = 0;
    for (int index = 1; index < count; index++) {
        const std::string argument = arguments[index];
        if (argument == "--warp") {
            warp = true;
        } else if (argument == "--size" && index + 1 < count) {
            if (sscanf(arguments[++index], "%ux%u", &width, &height) != 2) return 2;
        } else if (argument == "--hold" && index + 1 < count) {
            hold = atoi(arguments[++index]);
        } else if (argument == "--frames" && index + 1 < count) {
            frames = atoi(arguments[++index]);
        } else {
            asked.push_back(argument);
        }
    }
    if (asked.empty()) {
        for (size_t index = 0; index < 8; index++) asked.push_back(parts[index].name);
    }
    report("start");
    // The bitmap's way has no graphics library in it, so none is loaded for it.
    for (const auto &name : asked) {
        if (factory == NULL && name != "window" && name != "plainwindow" && name != "bitmap") {
            check("CreateDXGIFactory2", CreateDXGIFactory2(0, IID_PPV_ARGS(&factory)));
        }
    }
    for (const auto &name : asked) {
        bool made = false;
        for (const auto &part : parts) {
            if (name != part.name) continue;
            part.make();
            made = true;
        }
        if (!made) {
            printf("error: there is no part named %s\n", name.c_str());
            return 2;
        }
        // Drivers start threads and fill pools a moment after the call that asked for them.
        settle(1500);
        report(name.c_str());
    }
    if (hold > 0) {
        settle((DWORD)hold * 1000);
        report("held");
    }
    if (frames > 0) {
        if (show_frame == NULL) {
            printf("error: --frames needs bitmap, present11, present12 or visual12\n");
            return 2;
        }
        time_frames(frames);
        settle(1500);
        report("after the frames");
    }
    return 0;
}
