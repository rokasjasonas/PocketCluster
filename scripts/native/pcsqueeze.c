// pcsqueeze — memory "pressure pulse" before a model load (run by the host over adb).
//
// Fills RAM with incompressible data in 32 MB steps until MemAvailable drops to <floor_mb>, then
// exits, which frees it all at once. On the way down Android kills cached apps and moves idle
// processes' memory into zram, and that memory stays free afterwards. Measured on a Pixel 4
// (Android 13): MemAvailable 3612 -> 4176 MB after one pulse.
//
// Safety: the process raises its own oom_score_adj to 200 (adb shell children start at -1000), so
// the low-memory killer may kill it, and it never goes below the floor. Without a floor the Pixel's
// kernel panicked at ~0 MB available — lmkd did NOT kill an adj-200 process first.
//
// usage: libpcsqueeze.so <floor_mb> [max_seconds]
// output: one line "pulse before=<MB> min=<MB> held=<MB> reason=<floor|max|time|oom>"
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#define STEP_MB 32
#define MAX_CHUNKS 1024 /* 32 GB */

static long mem_available_mb(void) {
    FILE *f = fopen("/proc/meminfo", "r");
    if (!f) return -1;
    char line[256];
    long kb = -1;
    while (fgets(line, sizeof line, f))
        if (strncmp(line, "MemAvailable:", 13) == 0) { kb = atol(line + 13); break; }
    fclose(f);
    return kb < 0 ? -1 : kb / 1024;
}

int main(int argc, char **argv) {
    if (argc < 2) { fprintf(stderr, "usage: %s <floor_mb> [max_seconds]\n", argv[0]); return 2; }
    long floor_mb = atol(argv[1]);
    long max_s = argc > 2 ? atol(argv[2]) : 120;
    if (floor_mb < 150) floor_mb = 150; /* never closer to the edge than what was measured safe */

    FILE *o = fopen("/proc/self/oom_score_adj", "w");
    if (o) { fputs("200", o); fclose(o); }

    static volatile uint64_t *chunks[MAX_CHUNKS];
    volatile uint64_t sink = 0;
    uint64_t x = 0x9E3779B97F4A7C15ull ^ (uint64_t)getpid();
    long before = mem_available_mb(), min = before, held = 0;
    const char *reason = "max";
    time_t start = time(NULL);
    size_t words = ((size_t)STEP_MB << 20) / 8;

    for (int i = 0; i < MAX_CHUNKS; i++) {
        long avail = mem_available_mb();
        if (avail >= 0 && avail < min) min = avail;
        if (avail >= 0 && avail - STEP_MB <= floor_mb) { reason = "floor"; break; }
        if (time(NULL) - start > max_s) { reason = "time"; break; }
        volatile uint64_t *p = malloc(words * 8);
        if (!p) { reason = "oom"; break; }
        for (size_t w = 0; w < words; w++) { x ^= x << 13; x ^= x >> 7; x ^= x << 17; p[w] = x; }
        sink += p[(size_t)i * 977 % words];
        chunks[i] = p;
        held += STEP_MB;
        usleep(50000);
    }
    long after = mem_available_mb();
    if (after >= 0 && after < min) min = after;
    printf("pulse before=%ld min=%ld held=%ld reason=%s\n", before, min, held, reason);
    fflush(stdout);
    return (int)(sink & 0); /* exit frees every chunk */
}
