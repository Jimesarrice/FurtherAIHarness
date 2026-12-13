#include <android/api-level.h>
#include <dlfcn.h>
#include <malloc.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <unistd.h>
#include <sys/prctl.h>
#include "heap-tagging-policy.h"

/* Loaded only into the isolated build executables, before HotSpot is dlopened.
 * The API30 entry point is platform-internal, resolved dynamically and verified;
 * OEMs may omit/reject it. Fail explicitly when tagged allocations remain.
 * Neither main Harness nor generated APKs inherit this opt-out. */
__attribute__((constructor(101))) static void configure_build_heap(void) {
    const int api = android_get_device_api_level();
    aih_r_mallopt legacy = NULL;
    bool checks_disabled = true;
    if (api == 30) {
        /* R experimental MTE requires clearing access checks before its allocator opt-out.
         * Preserve PR_TAGGED_ADDR_ENABLE; simply clearing that flag does NOT disable TBI malloc tags. */
        const long flags = prctl(56 /* PR_GET_TAGGED_ADDR_CTRL */, 0, 0, 0, 0);
        if (flags >= 0 && (flags & (3UL << 1)) != 0)
            checks_disabled = prctl(55 /* PR_SET_TAGGED_ADDR_CTRL */, flags & ~(3UL << 1), 0, 0, 0) == 0;
        legacy = (aih_r_mallopt)dlsym(RTLD_DEFAULT, "android_mallopt");
    }
    struct aih_heap_control control = aih_apply_heap_policy(api, mallopt, checks_disabled ? legacy : NULL);
    unsigned int tag = 0;
    /* Inspect several real allocations and free ORIGINAL pointers, never masked ones. */
    for (size_t size = 16; size <= 4096; size *= 4) {
        void *pointer = malloc(size);
        if (!pointer) {
            fputs("AIH_RUNTIME_INCOMPATIBLE: HEAP_PROBE_ALLOCATION_FAILED\n", stderr);
            _exit(78);
        }
#if defined(__aarch64__)
        tag |= (unsigned int)((uintptr_t)pointer >> 56);
#endif
        free(pointer);
    }
    if (tag != 0 || !checks_disabled) {
        fprintf(stderr, "AIH_RUNTIME_INCOMPATIBLE: HEAP_POINTER_TAGGING api=%d method=%s control_applied=%d observed_top_byte=0x%02x\n", api, control.method, control.applied, tag);
        _exit(78);
    }
    fprintf(stderr, "AIH_HEAP_COMPAT api=%d method=%s control_applied=%d observed_top_byte=0x00 verified=1\n", api, control.method, control.applied);
}
