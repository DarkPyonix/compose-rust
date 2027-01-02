// What malloc_zone_pressure_relief gives back on this macOS, as a table for a job's summary.
//
// The macOS renderer calls it when an application has been idle, to return freed blocks to the
// system. Whether that does anything is up to the system's allocator, which differs between
// macOS versions, so this measures the call by itself: no window and no renderer. It reports
// and never fails, because no answer is wrong.
#include <mach/mach.h>
#include <malloc/malloc.h>
#include <stdio.h>
#include <stdlib.h>

#define MIB 1048576.0

static double footprint(void) {
    task_vm_info_data_t info;
    mach_msg_type_number_t count = TASK_VM_INFO_COUNT;
    if (task_info(mach_task_self(), TASK_VM_INFO, (task_info_t)&info, &count) != KERN_SUCCESS) return 0;
    return info.phys_footprint / MIB;
}

// Written through a volatile pointer, or the compiler drops a write to memory that is only freed.
static void touch(volatile char *bytes, size_t length) {
    for (size_t at = 0; at < length; at += 64) bytes[at] = 1;
}

static void measure(const char *what, size_t size, size_t blocks) {
    char **block = malloc(blocks * sizeof *block);
    if (block == NULL) return;
    touch((char *)block, blocks * sizeof *block);
    double start = footprint();
    for (size_t i = 0; i < blocks; i++) {
        block[i] = malloc(size);
        if (block[i] != NULL) touch(block[i], size);
    }
    double used = footprint() - start;
    for (size_t i = 0; i < blocks; i++) free(block[i]);
    double freed = footprint() - start;
    size_t said = malloc_zone_pressure_relief(NULL, 0);
    double relieved = footprint() - start;
    printf("| %s | %.2f | %.2f | %.2f | %.2f |\n", what, used, freed, relieved, said / MIB);
    free(block);
}

int main(int count, char **arguments) {
    // One case in each process: what one leaves behind would be counted in the next.
    switch (count > 1 ? atoi(arguments[1]) : 0) {
        case 1: measure("one block of 5.8 MiB", 6071255, 1); break;
        case 2: measure("24 MiB in blocks of 40,000 bytes", 40000, 629); break;
        case 3: measure("24 MiB in blocks of 1 KiB", 1024, 24576); break;
        default:
            printf("| allocated | in use, MiB | freed | after the call | the call says |\n|---|---|---|---|---|\n");
    }
    return 0;
}
