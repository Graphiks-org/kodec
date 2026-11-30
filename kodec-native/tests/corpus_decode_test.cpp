// Corpus decode harness: replays every case of decode.tsv against
// libkodec, twice per case, and compares statuses and bytes between the
// two passes as well as against the golden files. Usage:
//   corpus_decode_test <corpus-dir> <test-data-dir>
//
// BGRA rows — the Kotlin toPixelFormat swizzle, phase 4 — and the five
// known engine-capability divergences are counted as "skipped", not
// failure: the C contract produces RGBA only, by design.
//
// Status mapping tables, to be reused by the binding in phase 8:
//   map_open   : INFO_READY->Success, TRUNCATED->IncompleteInput,
//                CORRUPT->InvalidInput, UNSUPPORTED->Unimplemented ;
//   map_decode : FRAME_DONE->Success, TRUNCATED->IncompleteInput,
//                CORRUPT->ErrorInInput for a PNG and InvalidInput otherwise,
//                INVALID_ARGUMENT->InvalidInput ;
// any other status returns its name.

#include "kodec.h"

#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <iterator>
#include <map>
#include <set>
#include <string>
#include <vector>

namespace fs = std::filesystem;

namespace {

constexpr size_t kColumns = 12;

/* Capability rows: NON-GOALS of spec §2, counted as skipped and not
   executed — they are not "phase 2+/4" deferrals:
    - common/png.animated: APNG is out of scope (KDC_UNSUPPORTED) ;
    - common/jpeg.cmyk: CMYK decoding is out of scope (KDC_UNSUPPORTED,
      the spec §6.5 UNSUPPORTED_FEATURE example) ;
    - the three "to-srgb" ICC cases: colorimetric conversion to sRGB
      is out of scope (KDC_UNSUPPORTED). */
const std::set<std::string> kCapabilitySkips = {
    "common/png.animated",
    "common/jpeg.cmyk",
    "common/png.icc.to-srgb",
    "common/jpeg.icc.split.to-srgb",
    "common/webp.icc.to-srgb",
};

const char* status_name(kdc_status status) {
    switch (status) {
        case KDC_NEED_INPUT: return "KDC_NEED_INPUT";
        case KDC_INFO_READY: return "KDC_INFO_READY";
        case KDC_ROWS: return "KDC_ROWS";
        case KDC_FRAME_DONE: return "KDC_FRAME_DONE";
        case KDC_TRUNCATED: return "KDC_TRUNCATED";
        case KDC_CORRUPT: return "KDC_CORRUPT";
        case KDC_UNSUPPORTED: return "KDC_UNSUPPORTED";
        case KDC_INVALID_ARGUMENT: return "KDC_INVALID_ARGUMENT";
        case KDC_LIMIT: return "KDC_LIMIT";
        case KDC_OUT_OF_MEMORY: return "KDC_OUT_OF_MEMORY";
        case KDC_INTERNAL: return "KDC_INTERNAL";
    }
    return "KDC_?";
}

const char* map_open(kdc_status status) {
    switch (status) {
        case KDC_INFO_READY: return "Success";
        case KDC_TRUNCATED: return "IncompleteInput";
        case KDC_CORRUPT: return "InvalidInput";
        case KDC_UNSUPPORTED: return "Unimplemented";
        default: return status_name(status);
    }
}

const char* map_decode(kdc_status status, bool png) {
    switch (status) {
        case KDC_FRAME_DONE: return "Success";
        case KDC_TRUNCATED: return "IncompleteInput";
        case KDC_CORRUPT: return png ? "ErrorInInput" : "InvalidInput";
        case KDC_INVALID_ARGUMENT: return "InvalidInput";
        default: return status_name(status);
    }
}

struct Case {
    std::string id;
    std::string file;
    std::string open;
    std::string decode;
    int32_t width = 0;
    int32_t height = 0;
    std::string alpha;
    int32_t premul = 0;  // 1: premultiplied goldens (TSV column)
    std::string color;
    size_t row_bytes = 0;
    uint8_t pad = 0;
    std::string pixels;  // path of the golden file, or "-"
};

std::vector<std::string> split_tabs(const std::string& line) {
    std::vector<std::string> cells;
    size_t start = 0;
    while (true) {
        const size_t tab = line.find('\t', start);
        if (tab == std::string::npos) {
            cells.push_back(line.substr(start));
            return cells;
        }
        cells.push_back(line.substr(start, tab - start));
        start = tab + 1;
    }
}

long parse_number(const std::string& cell, int base) {
    return std::strtol(cell.c_str(), nullptr, base);
}

std::vector<Case> read_cases(const fs::path& table) {
    std::ifstream in(table);
    if (!in) {
        std::fprintf(stderr, "unreadable decode.tsv: %s\n", table.c_str());
        std::exit(2);
    }
    std::vector<Case> cases;
    std::string line;
    size_t line_number = 0;
    while (std::getline(in, line)) {
        ++line_number;
        if (line_number == 1 || line.empty()) continue;  // header line
        const std::vector<std::string> cells = split_tabs(line);
        if (cells.size() != kColumns) {
            std::fprintf(stderr, "decode.tsv:%zu: %zu columns instead of %zu\n",
                         line_number, cells.size(), kColumns);
            std::exit(2);
        }
        Case c;
        c.id = cells[0];
        c.file = cells[1];
        c.open = cells[2];
        c.decode = cells[3];
        c.width = static_cast<int32_t>(parse_number(cells[4], 10));
        c.height = static_cast<int32_t>(parse_number(cells[5], 10));
        c.alpha = cells[6];
        c.premul = static_cast<int32_t>(parse_number(cells[7], 10));
        c.color = cells[8];
        c.row_bytes = static_cast<size_t>(parse_number(cells[9], 10));
        c.pad = static_cast<uint8_t>(parse_number(cells[10], 0));  // "0x5a"
        c.pixels = cells[11];
        cases.push_back(std::move(c));
    }
    return cases;
}

bool read_bytes(const fs::path& path, std::vector<uint8_t>& out) {
    std::ifstream in(path, std::ios::binary);
    if (!in) return false;
    out.assign(std::istreambuf_iterator<char>(in), std::istreambuf_iterator<char>());
    return true;
}

/* First differing offset between two same-size buffers, or -1. */
ptrdiff_t first_mismatch(const std::vector<uint8_t>& a, const std::vector<uint8_t>& b) {
    const size_t n = a.size() < b.size() ? a.size() : b.size();
    for (size_t i = 0; i < n; ++i)
        if (a[i] != b[i]) return static_cast<ptrdiff_t>(i);
    return a.size() == b.size() ? -1 : static_cast<ptrdiff_t>(n);
}

/* One pass: push the whole file, eof, info; if the expected open status is
   Success, configure (premultiplication per the premul column) then read
   into a height × row_bytes buffer filled with the case's pad. */
struct Attempt {
    std::string open_status;
    std::string decode_status;
    bool reached_read = false;
    int32_t width = 0;
    int32_t height = 0;
    std::vector<uint8_t> buffer;
};

Attempt run_pass(const Case& c, const std::vector<uint8_t>& encoded, bool png) {
    Attempt attempt;
    kdc_decoder* d = kdc_decoder_new();
    if (d == nullptr) {
        attempt.open_status = "KDC_OUT_OF_MEMORY";
        return attempt;
    }
    kdc_decoder_push(d, encoded.data(), encoded.size());
    kdc_decoder_eof(d);
    kdc_info info{};
    attempt.open_status = map_open(kdc_decoder_info(d, &info));
    attempt.width = info.width;
    attempt.height = info.height;
    /* BGRA row: the C contract is RGBA by design, BGRA output is
       the swizzle of the Kotlin toPixelFormat layer (phase 4); only the
       open is compared, configure/read are skipped and the case is counted
       skipped — but every path goes through the single kdc_decoder_free
       below (no decoder left behind an early return). */
    if (c.open == "Success" && c.color != "BGRA") {
        const kdc_output output{0, 0, 0, c.premul};
        kdc_decoder_configure(d, &output);
        const size_t size = static_cast<size_t>(c.height) * c.row_bytes;
        attempt.buffer.assign(size, c.pad);
        int32_t rows = 0;
        const kdc_status status = kdc_decoder_read(d, attempt.buffer.data(), attempt.buffer.size(),
                                                   c.row_bytes, c.height, &rows);
        attempt.decode_status = map_decode(status, png);
        attempt.reached_read = true;
    }
    kdc_decoder_free(d);
    return attempt;
}

/* Returns true if the case fails at least one check; prints each gap. */
bool case_fails(const Case& c, const fs::path& corpus_dir, const fs::path& test_data) {
    bool failed = false;
    const auto fail = [&c, &failed](const std::string& detail) {
        std::printf("FAIL %s: %s\n", c.id.c_str(), detail.c_str());
        failed = true;
    };

    std::vector<uint8_t> encoded;
    if (!read_bytes(test_data / c.file, encoded)) {
        fail("unreadable image: " + c.file);
        return true;
    }
    const bool png = encoded.size() >= 8 &&
        std::memcmp(encoded.data(), "\x89PNG\r\n\x1a\n", 8) == 0;

    std::vector<uint8_t> golden;
    const bool has_golden = c.pixels != "-";
    if (has_golden) {
        fs::path path(c.pixels);
        if (path.is_relative()) path = corpus_dir / path;
        if (!read_bytes(path, golden)) fail("unreadable golden: " + c.pixels);
    }

    const Attempt first = run_pass(c, encoded, png);
    const Attempt second = run_pass(c, encoded, png);

    if (c.color == "BGRA") {
        /* BGRA row: only the open is part of the C contract; the expected
           bytes describe the Kotlin toPixelFormat layer's swizzle (phase 4),
           the case is counted skipped by the overall count. */
        if (first.open_status != c.open)
            fail("pass 1: expected open " + c.open + ", got " + first.open_status);
        if (second.open_status != first.open_status)
            fail("pass 2: open " + first.open_status + " then " + second.open_status);
        return failed;
    }

    if (first.open_status != c.open)
        fail("pass 1: expected open " + c.open + ", got " + first.open_status);
    if (c.open != "Success") {
        if (second.open_status != first.open_status)
            fail("pass 2: open " + first.open_status + " then " + second.open_status);
        return failed;
    }
    if (first.width != c.width)
        fail("pass 1: expected width " + std::to_string(c.width) + ", got " +
             std::to_string(first.width));
    if (first.height != c.height)
        fail("pass 1: expected height " + std::to_string(c.height) + ", got " +
             std::to_string(first.height));
    if (!first.reached_read) {
        fail("pass 1: read not reached");
        return failed;
    }
    if (first.decode_status != c.decode)
        fail("pass 1: expected decode " + c.decode + ", got " + first.decode_status);
    if (has_golden && golden.size() != first.buffer.size()) {
        fail("pixels: golden of " + std::to_string(golden.size()) + " bytes, buffer of " +
             std::to_string(first.buffer.size()));
    } else if (has_golden) {
        const ptrdiff_t offset = first_mismatch(golden, first.buffer);
        if (offset >= 0)
            fail("pixels: first differing offset " + std::to_string(offset));
    }

    /* The second pass must return the same statuses and the same bytes. */
    if (second.open_status != first.open_status)
        fail("pass 2: open " + first.open_status + " then " + second.open_status);
    if (second.width != first.width || second.height != first.height)
        fail("pass 2: dimensions " + std::to_string(first.width) + "x" +
             std::to_string(first.height) + " then " + std::to_string(second.width) + "x" +
             std::to_string(second.height));
    if (!second.reached_read) {
        fail("pass 2: read not reached");
    } else {
        if (second.decode_status != first.decode_status)
            fail("pass 2: decode " + first.decode_status + " then " + second.decode_status);
        if (second.buffer.size() != first.buffer.size()) {
            fail("pass 2: buffer of " + std::to_string(first.buffer.size()) + " then " +
                 std::to_string(second.buffer.size()) + " bytes");
        } else {
            const ptrdiff_t offset = first_mismatch(first.buffer, second.buffer);
            if (offset >= 0)
                fail("pass 2: bytes first differing offset " + std::to_string(offset));
        }
    }
    return failed;
}

}  // namespace

int main(int argc, char** argv) {
    if (argc != 3) {
        std::fprintf(stderr, "usage: corpus_decode_test <corpus-dir> <test-data-dir>\n");
        return 2;
    }
    const fs::path corpus_dir = argv[1];
    const fs::path test_data = argv[2];
    const std::vector<Case> cases = read_cases(corpus_dir / "decode.tsv");
    size_t failures = 0;
    size_t skipped = 0;
    size_t bgra_skipped = 0;
    size_t capability_skipped = 0;
    std::map<std::string, size_t> capability_matches;  // occurrences per id in the TSV
    for (const Case& c : cases) {
        if (c.color == "BGRA") {
            /* BGRA first: the C contract is RGBA by design, BGRA output is
               the Kotlin toPixelFormat layer. Only the open stays verified,
               the decode is skipped. */
            std::printf("SKIPPED %s (BGRA output: spec §2 non-goal, deferred to the Kotlin layer)\n",
                        c.id.c_str());
            ++skipped;
            ++bgra_skipped;
            if (case_fails(c, corpus_dir, test_data)) ++failures;
            continue;
        }
        if (kCapabilitySkips.count(c.id) != 0) {
            std::printf("SKIPPED %s (spec §2 non-goal: APNG / CMYK / colour conversion, "
                        "deferred to the Kotlin layer)\n", c.id.c_str());
            ++skipped;
            ++capability_skipped;
            ++capability_matches[c.id];
            continue;
        }
        if (case_fails(c, corpus_dir, test_data)) ++failures;
    }
    /* The capability list must actually have matched: each id must
       correspond to exactly one TSV row — a list that no longer matches
       (renamed id, removed from the TSV) would run cases doomed to fail
       or, worse, mask real failures. */
    for (const std::string& id : kCapabilitySkips) {
        const size_t matched = capability_matches[id];
        if (matched != 1) {
            std::printf("FAIL capability list: %s found %zu times in the TSV (expected 1)\n",
                        id.c_str(), matched);
            ++failures;
        }
    }
    /* Guard on the totals: the corpus is a frozen capture, so any
       discrepancy is an unexamined change of the corpus or of the harness.
       The skipped count can only GO DOWN: a regression adds failures,
       never new skips (the two skip lists above are closed). The split is
       printed to make drift visible. */
    constexpr size_t kExpectedCases = 4168;
    constexpr size_t kExpectedSkipped = 347;
    if (cases.size() != kExpectedCases || skipped != kExpectedSkipped) {
        std::printf("FAIL totals: expected %zu cases / %zu skipped, got %zu cases / %zu skipped\n",
                    kExpectedCases, kExpectedSkipped, cases.size(), skipped);
        ++failures;
    }
    std::printf("corpus: %zu cases, %zu failures, %zu skipped (BGRA skipped: %zu, capability skipped: %zu)\n",
                cases.size(), failures, skipped, bgra_skipped, capability_skipped);
    return failures ? 1 : 0;
}
