// Link the same optimized Rust object as the SYS, without loading kernel code.
// Use unequal cyclic buffers, non-packet-aligned callbacks and >32-bit time.
#include "../mic.h"
#include <assert.h>
#include <stdio.h>

static LLTimeline timeline;
static uint32_t render[960], capture[1440];

static uint32_t signal(uint64_t n) {
    uint32_t sample = (uint32_t)(n * 73) & 0xffff;
    return sample | (sample << 16);
}

int main() {
    const uint64_t epoch = (1ULL<<32)-1000;
    uint64_t n=0;
    for (uint32_t i=0; i<60000; ++i) {
        const uint32_t count=1+(i*137)%477;
        for (uint32_t j=0; j<count; ++j)
            render[(n+j)%960]=signal(n+j);
        // Read before rendering the same period, as can happen when the
        // two endpoint timers are scheduled in the opposite order.
        ll_advance(&timeline,epoch+n,count,(uint32_t)(n%1440),1440,capture,1);
        ll_advance(&timeline,epoch+n,count,(uint32_t)(n%960),960,render,0);
        for (uint32_t j=0; j<count; ++j)
            assert(capture[(n+j)%1440] == (n+j<960 ? 0 : signal(n+j-960)));
        n+=count;
    }
    ll_clear(&timeline);
    ll_advance(&timeline,epoch+n,1440,0,1440,capture,1);
    for (uint32_t sample : capture) assert(sample==0);
    printf("WaveRT Rust ABI: %llu frames, 60000 cycles, 32-bit rollover and stop silence passed\n",n);
}
