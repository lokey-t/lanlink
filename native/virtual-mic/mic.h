// One zero-initialized, 8-byte aligned timeline per adapter. Always stereo at 48 kHz.
#pragma once
#if defined(_KERNEL_MODE)
typedef unsigned __int64 uint64_t;
typedef unsigned int uint32_t;
#else
#include <stdint.h>
#endif
typedef struct { uint64_t slots[8192]; } LLTimeline;
#ifdef __cplusplus
extern "C" {
#endif
void ll_clear(LLTimeline *);
#ifdef __APPLE__
void ll_render(LLTimeline *, uint64_t start, const float *, uint32_t frames);
void ll_capture(LLTimeline *, uint64_t start, float *, uint32_t frames);
#else
void ll_advance(LLTimeline *, uint64_t start, uint64_t elapsed, uint32_t offset,
                uint32_t capacity, uint32_t *pcm, uint32_t capture);
#endif
#ifdef __cplusplus
}
#endif
