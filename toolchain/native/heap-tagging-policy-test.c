#include <assert.h>
#include <stdio.h>
#include <string.h>
#include "heap-tagging-policy.h"
static int public_calls, legacy_calls, success;
static int public_control(int option, int value) { assert(option == -204 && value == 0); ++public_calls; return success; }
static bool legacy_control(int option, void *value, size_t length) { assert(option == 8 && length == sizeof(int) && *(int *)value == 0); ++legacy_calls; return success != 0; }
int main(void) {
    int cases = 0;
    for (int api = 26; api <= 37; ++api) for (success = 0; success <= 1; ++success) {
        public_calls = legacy_calls = 0;
        struct aih_heap_control result = aih_apply_heap_policy(api, public_control, legacy_control);
        assert(public_calls == (api >= 31)); assert(legacy_calls == (api == 30));
        assert(result.applied == (api < 30 || success != 0)); ++cases;
    }
    assert(!aih_apply_heap_policy(30, public_control, NULL).applied); ++cases;
    assert(!aih_apply_heap_policy(31, NULL, legacy_control).applied); ++cases;
    puts("PASS heap tagging policy: 26 cases; API30 uses opcode8/int0; API31+ uses mallopt -204; missing/rejected APIs are not success");
    return cases == 26 ? 0 : 1;
}
