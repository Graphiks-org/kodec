#include "codec_backend.h"
#include <filesystem>
#include <fstream>
#include <iostream>
#include <iterator>
#include <vector>

using namespace kodec;
#define CHECK(x) do { if (!(x)) { std::cerr << "malformed contract line " << __LINE__ << '\n'; return 1; } } while (0)

struct Observation { Status opened, decoded; std::vector<uint8_t> pixels; };
Observation observe(const std::vector<uint8_t>& data) {
    auto opened = open(data.data(), data.size());
    Observation result{opened.status, Status::Unimplemented, {}};
    if (!opened.decoder) return result;
    const auto& info = opened.decoder->metadata();
    if (info.width <= 0 || info.height <= 0 || uint64_t(info.width) * info.height > 1000000)
        throw std::runtime_error("Unexpected common-corpus dimensions");
    const size_t stride = size_t(info.width) * 4 + 4;
    result.pixels.assign((size_t(info.height) - 1) * stride + size_t(info.width) * 4, 0x5a);
    result.decoded = opened.decoder->decode_rgba(result.pixels.data(), result.pixels.size(), stride);
    for (int y = 0; y < info.height - 1; ++y)
        for (size_t p = size_t(y) * stride + size_t(info.width) * 4; p < size_t(y + 1) * stride; ++p)
            if (result.pixels[p] != 0x5a) throw std::runtime_error("Padding overwritten");
    return result;
}

int main(int argc, char** argv) {
    CHECK(argc == 2);
    size_t observations = 0;
    for (const auto& file : std::filesystem::directory_iterator(argv[1])) {
        const auto ext = file.path().extension().string();
        if (ext != ".png" && ext != ".jpg" && ext != ".jpeg" && ext != ".webp") continue;
        std::ifstream input(file.path(), std::ios::binary);
        const std::vector<uint8_t> bytes{std::istreambuf_iterator<char>(input), {}};
        CHECK(!bytes.empty());
        auto check = [&](const std::vector<uint8_t>& data) {
            const auto a = observe(data), b = observe(data);
            ++observations;
            return a.opened == b.opened && a.decoded == b.decoded && a.pixels == b.pixels;
        };
        for (size_t cut = 0; cut <= bytes.size(); ++cut)
            CHECK(check(std::vector<uint8_t>(bytes.begin(), bytes.begin() + cut)));
        // Fixed container-size corruption, not random fuzzing or an OOM proof.
        const size_t at = ext == ".png" ? 8 : 4;
        if (bytes.size() >= at + 4) {
            for (uint8_t value : {uint8_t(0), uint8_t(0xff)}) {
                auto corrupted = bytes;
                for (size_t i = at; i < at + (ext == ".jpg" || ext == ".jpeg" ? 2 : 4); ++i) corrupted[i] = value;
                CHECK(check(corrupted));
            }
        }
        if (ext == ".webp" && bytes.size() >= 20) {
            auto corrupted = bytes;
            for (size_t i = 16; i < 20; ++i) corrupted[i] = 0xff;
            CHECK(check(corrupted));
        }
    }
    CHECK(observations > 100);
    std::cout << observations << " deterministic truncation/size-corruption observations\n";
}
