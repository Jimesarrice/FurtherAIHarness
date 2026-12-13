#ifndef AIH_HEAP_TAGGING_POLICY_H
#define AIH_HEAP_TAGGING_POLICY_H
#include <stdbool.h>
#include <stddef.h>

/* Android R uses android_mallopt(opcode=8, int*=NONE, sizeof(int));
 * public mallopt(-204, NONE) is supported only since Android S/API31.
 * Pinned AOSP definitions: android-11.0.0_r48/libc/platform/bionic/malloc.h
 * and android-12.0.0_r1/libc/include/malloc.h. Never write Bionic globals. */
struct aih_heap_control { const char *method; bool applied; };
typedef int (*aih_public_mallopt)(int, int);
typedef bool (*aih_r_mallopt)(int, void *, size_t);
static struct aih_heap_control aih_apply_heap_policy(int api, aih_public_mallopt modern,
                                                    aih_r_mallopt legacy) {
    if (api >= 31) return (struct aih_heap_control){"mallopt_api31", modern && modern(-204, 0) != 0};
    if (api == 30) {
        int level = 0;
        return (struct aih_heap_control){"android_mallopt_api30", legacy && legacy(8, &level, sizeof(level))};
    }
    return (struct aih_heap_control){"pre_api30", true};
}
#endif
