// Loaded with DYLD_INSERT_LIBRARIES. On SIGUSR1 the program writes its own Kotlin heap to
// $KHEAP_OUT.<n>/: heap.bin, and regions.txt (the executable's slide, then address and size).
// Other threads are stopped while it writes, so nothing here may allocate or take a lock.
#include <dispatch/dispatch.h>
#include <fcntl.h>
#include <mach-o/dyld.h>
#include <mach/mach.h>
#include <mach/mach_vm.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/stat.h>
#include <unistd.h>
#define MAX 65536
static struct { mach_vm_address_t at; mach_vm_size_t size; } found[MAX];
static int count_of, dumps; static const char *out;
// Image 0 is this library when it is inserted, so the executable is found by its type.
static long executable_slide(void) {
    for (uint32_t i = 0; i < _dyld_image_count(); i++)
        if (_dyld_get_image_header(i)->filetype == MH_EXECUTE) return _dyld_get_image_vmaddr_slide(i);
    return 0;
}
static void dump(void *unused) {
    char dir[1024], path[1100];
    snprintf(dir, sizeof dir, "%s.%d", out, ++dumps); mkdir(dir, 0755);
    snprintf(path, sizeof path, "%s/heap.bin", dir); int heap = open(path, O_CREAT | O_EXCL | O_WRONLY, 0644);
    if (heap < 0) return;
    thread_act_array_t threads; mach_msg_type_number_t n = 0; thread_t me = mach_thread_self();
    task_threads(mach_task_self(), &threads, &n);
    for (unsigned i = 0; i < n; i++) if (threads[i] != me) thread_suspend(threads[i]);
    mach_vm_address_t at = 0; mach_vm_size_t size; natural_t depth = 0; int bad = 0; count_of = 0;
    for (;;) {
        vm_region_submap_info_data_64_t info; mach_msg_type_number_t c = VM_REGION_SUBMAP_INFO_COUNT_64;
        if (mach_vm_region_recurse(mach_task_self(), &at, &size, &depth, (vm_region_recurse_info_t)&info, &c)) break;
        if (info.is_submap) { depth++; continue; }
        if (info.user_tag == 246 && count_of < MAX) {
            for (mach_vm_size_t d = 0; d < size;) { ssize_t w = write(heap, (char *)at + d, size - d > 1 << 24 ? 1 << 24 : size - d); if (w <= 0) { bad = 1; break; } d += w; }
            found[count_of].at = at; found[count_of++].size = size;
        }
        at += size;
    }
    for (unsigned i = 0; i < n; i++) if (threads[i] != me) thread_resume(threads[i]);
    close(heap);
    snprintf(path, sizeof path, "%s/regions.part", dir); FILE *f = fopen(path, "w");
    fprintf(f, "%ld %d\n", executable_slide(), bad);
    for (int i = 0; i < count_of; i++) fprintf(f, "%llu %llu\n", found[i].at, found[i].size);
    fclose(f); char done[1100]; snprintf(done, sizeof done, "%s/regions.txt", dir); rename(path, done);
}
__attribute__((constructor)) static void start(void) {
    out = getenv("KHEAP_OUT"); unsetenv("DYLD_INSERT_LIBRARIES");   // not for programs it starts
    if (!out) return;
    signal(SIGUSR1, SIG_IGN);
    static dispatch_source_t s; s = dispatch_source_create(DISPATCH_SOURCE_TYPE_SIGNAL, SIGUSR1, 0, dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0));
    dispatch_source_set_event_handler_f(s, dump); dispatch_resume(s);
}
