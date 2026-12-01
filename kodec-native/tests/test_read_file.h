#pragma once

/* Shared test helper: the whole bytes of a file. The callers CHECK the
 * non-empty result themselves (their CHECK macro, their failure count). */

#include <cstdint>
#include <cstdio>
#include <vector>

inline std::vector<uint8_t> read_file(const char* path) {
    std::FILE* f = std::fopen(path, "rb");
    std::vector<uint8_t> bytes;
    if (f) {
        uint8_t chunk[4096];
        size_t n;
        while ((n = std::fread(chunk, 1, sizeof chunk, f)) > 0) bytes.insert(bytes.end(), chunk, chunk + n);
        std::fclose(f);
    }
    return bytes;
}
