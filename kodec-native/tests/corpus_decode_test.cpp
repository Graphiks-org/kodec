// Corpus decode harness: replays every case of decode.tsv against
// libkodec — twice in the whole-file feeding mode, then once under each
// alternative feeding mode (1 byte, 64 KiB chunks, seeded pseudo-random
// chunks of 1..64 bytes, LCG seed 42) — and compares statuses, kdc_info
// fields, *rows and delivered bytes between the passes and the modes, as
// well as against the golden files. Every pass polls kdc_info after EVERY
// push: the streaming adapters (JPEG/PNG, decision D6) are genuinely
// driven, and each pass records the first pre-EOF READY — its byte offset
// and its kdc_info — which is compared across the modes (availability is
// chunking-independent, the pre-EOF info is the at-EOF one, the whole mode
// flips READY exactly at its single push, no mode is READY before the
// byte-precise one). Usage:
//   corpus_decode_test <corpus-dir> <test-data-dir>
//
// BGRA rows — the Kotlin toPixelFormat swizzle, phase 4 — and the five
// known engine-capability divergences are counted as "skipped", not
// failure: the C contract produces RGBA only, by design. The skip policy
// is decided per case BEFORE the feeding modes run: the modes change how
// bytes are delivered, never who is skipped, so the skipped count is the
// same under every mode.
//
// Truncation sweep, after the per-case loop: every prefix of the corpus
// truncation families (-cut-N / -truncate-N, the offset is already in the
// file names; the offset-less "*truncated*" singles are probed as-is) and
// of three sampled complete files (one per format, swept at EVERY byte
// offset) must decode without a crash, with a status in {FRAME_DONE,
// TRUNCATED, CORRUPT, UNSUPPORTED}, and with delivered rows that never
// decrease as the prefix grows.
//
// Status mapping tables, to be reused by the binding in phase 8:
//   map_open   : INFO_READY->Success, TRUNCATED->IncompleteInput,
//                CORRUPT->InvalidInput, UNSUPPORTED->Unimplemented ;
//   map_decode : FRAME_DONE->Success, TRUNCATED->IncompleteInput,
//                CORRUPT->ErrorInInput for a PNG and InvalidInput otherwise,
//                INVALID_ARGUMENT->InvalidInput ;
// any other status returns its name.

#include "kodec.h"

#include <algorithm>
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
    - the three "to-srgb" ICC cases: colorimetric conversion to sRGB
      is out of scope (KDC_UNSUPPORTED).
   (common/png.animated left the list when the K3 round turned the APNG
   refusal into a decode: its base-frame golden is arbitrated. common/
   jpeg.cmyk left it the same way in the K1 round.) */
const std::set<std::string> kCapabilitySkips = {
    "common/png.icc.to-srgb",
    "common/jpeg.icc.split.to-srgb",
    "common/webp.icc.to-srgb",
};

/* Kotlin-route rows: formats whose decode is the pure-Kotlin engines' domain
   since the T7 flip (ICO among them). The native session does not serve them —
   the corpus row's cells (the oracle truth these rows freeze) describe the
   route the PUBLIC API replays; the native harness asserts its own routing
   invariant instead: the session must refuse the file. Counted in their own
   skip bucket, each id matching exactly one TSV row (the closed-list rule). */
const std::set<std::string> kKotlinRouteSkips = {
    "common/ico.mixed",
};

/* Pass/mismatch evidence, printed at the end: the totals guard pins the
   corpus shape, these counters pin what the invariants actually ran. */
size_t g_passes = 0;         // decoder passes run, all feeding modes together
size_t g_mode_mismatches = 0;  // feeding-mode invariant gaps (each is a failure)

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

/* Feeding modes of the streaming invariants: the same encoded bytes are
   pushed to the session in one whole push (the reference), one byte at a
   time, in 64 KiB chunks, or in seeded pseudo-random chunks — an LCG
   (seed 42) drawing sizes 1..64 bytes, re-seeded for every pass so a
   case's split never depends on the other cases. Whatever the split, the
   open verdict, the kdc_info fields, the decode status and the delivered
   bytes must be identical: the delivery does not depend on chunking. */
enum class Feed { whole, one_byte, chunk_64k, random_1_64 };

/* The full kdc_info must be mode- and pass-invariant, not just the two
   dimensions the TSV pins: format, alpha, orientation, profile and the
   animation fields too (a static image: 1 frame, 0 extra loops). */
bool info_equal(const kdc_info& a, const kdc_info& b) {
    return a.format == b.format && a.width == b.width && a.height == b.height &&
           a.has_alpha == b.has_alpha && a.orientation == b.orientation &&
           a.profile_kind == b.profile_kind && a.profile_size == b.profile_size &&
           a.frame_count == b.frame_count && a.repetition == b.repetition;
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

/* One pass: push the file in the mode's chunk sizes, eof, info; if the
   expected open status is Success, configure (premultiplication per the
   premul column) then read into a height × row_bytes buffer filled with
   the case's pad. */
struct Attempt {
    std::string open_status;
    std::string decode_status;
    bool reached_read = false;
    bool open_ok = false;  // kdc_decoder_info returned KDC_INFO_READY: info is filled
    kdc_info info{};       // valid only when open_ok
    int32_t width = 0;
    int32_t height = 0;
    int32_t rows = 0;      // *rows of the read (compared across the modes)
    std::vector<uint8_t> buffer;
    /* Streaming-adapter observation: the session polls kdc_info after
       EVERY push (once READY, the polls keep driving the adapters). The
       first pre-EOF READY — its byte offset and its kdc_info — is the
       streaming path's only user-visible output, recorded here and
       compared across the modes: pre-EOF availability is
       chunking-independent, the pre-EOF info equals the at-EOF info (D6:
       the metadata is final at the headers), and no mode may flip READY
       before the byte-precise 1-byte mode does. */
    bool pre_ready = false;
    size_t ready_offset = 0;
    kdc_info pre_info{};
};

Attempt run_pass(const Case& c, const std::vector<uint8_t>& encoded, bool png, Feed mode) {
    Attempt attempt;
    ++g_passes;
    kdc_decoder* d = kdc_decoder_new();
    if (d == nullptr) {
        attempt.open_status = "KDC_OUT_OF_MEMORY";
        return attempt;
    }
    /* Push the encoded bytes in the mode's chunk sizes, polling info
       after every push (the streaming adapters are driven by the polls;
       JPEG sessions reach their header parse through them, PNG theirs).
       A push only ever answers KDC_NEED_INPUT here (KDC_INVALID_ARGUMENT
       would be harness misuse): anything else stops the pass with a
       visible anomaly. */
    uint32_t lcg = 42;
    size_t offset = 0;
    while (offset < encoded.size()) {
        size_t chunk = encoded.size() - offset;
        switch (mode) {
            case Feed::whole: break;
            case Feed::one_byte: chunk = 1; break;
            case Feed::chunk_64k:
                if (chunk > 65536) chunk = 65536;
                break;
            case Feed::random_1_64:
                lcg = lcg * 1664525u + 1013904223u;
                chunk = 1 + (lcg >> 16) % 64;
                if (chunk > encoded.size() - offset) chunk = encoded.size() - offset;
                break;
        }
        if (kdc_decoder_push(d, encoded.data() + offset, chunk) != KDC_NEED_INPUT) {
            attempt.open_status = "KDC_INVALID_ARGUMENT(push)";
            kdc_decoder_free(d);
            return attempt;
        }
        offset += chunk;
        if (!attempt.pre_ready) {
            kdc_info now{};
            if (kdc_decoder_info(d, &now) == KDC_INFO_READY) {
                attempt.pre_ready = true;
                attempt.ready_offset = offset;
                attempt.pre_info = now;
            }
        }
    }
    kdc_decoder_eof(d);
    kdc_info info{};
    const kdc_status open = kdc_decoder_info(d, &info);
    attempt.open_status = map_open(open);
    attempt.open_ok = open == KDC_INFO_READY;
    attempt.info = info;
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
        attempt.rows = rows;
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

    const Attempt first = run_pass(c, encoded, png, Feed::whole);
    const Attempt second = run_pass(c, encoded, png, Feed::whole);

    if (first.open_status != c.open)
        fail("pass 1: expected open " + c.open + ", got " + first.open_status);
    if (second.open_status != first.open_status)
        fail("pass 2: open " + first.open_status + " then " + second.open_status);

    /* [D6] The pre-EOF verdict is final: the kdc_info seen at the first
       READY equals the end-of-stream one, field by field — for an open
       that SUCCEEDS. A failed at-EOF open has no kdc_info (out untouched,
       kodec.h) — nothing to compare; the failure itself is the verdict
       (a malformed animation can carry a structurally valid header
       prefix: the lie only proves once the whole stream is in). */
    if (first.pre_ready && first.open_ok && !info_equal(first.pre_info, first.info))
        fail("the pre-EOF kdc_info differs from the at-EOF one");

    /* Pass-1 and pass-2 verification, whole mode. BGRA rows: only the open
       is part of the C contract (the expected bytes describe the Kotlin
       toPixelFormat layer's swizzle, phase 4) — the feeding-mode loop below
       still compares their open and info. */
    if (c.color == "BGRA") {
        /* nothing beyond the open comparisons */
    } else if (c.open != "Success") {
        /* nothing to configure or read without a successful open */
    } else if (!first.reached_read) {
        fail("pass 1: read not reached");
    } else {
        if (first.width != c.width)
            fail("pass 1: expected width " + std::to_string(c.width) + ", got " +
                 std::to_string(first.width));
        if (first.height != c.height)
            fail("pass 1: expected height " + std::to_string(c.height) + ", got " +
                 std::to_string(first.height));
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

        /* The second pass must return the same statuses, the same bytes and
           the same pre-EOF streaming observation. */
        if (second.width != first.width || second.height != first.height)
            fail("pass 2: dimensions " + std::to_string(first.width) + "x" +
                 std::to_string(first.height) + " then " + std::to_string(second.width) + "x" +
                 std::to_string(second.height));
        if (!info_equal(second.info, first.info))
            fail("pass 2: kdc_info fields differ");
        if (second.pre_ready != first.pre_ready || second.ready_offset != first.ready_offset ||
            !info_equal(second.pre_info, first.pre_info))
            fail("pass 2: the pre-EOF READY observation differs");
        if (!second.reached_read) {
            fail("pass 2: read not reached");
        } else {
            if (second.decode_status != first.decode_status)
                fail("pass 2: decode " + first.decode_status + " then " + second.decode_status);
            if (second.rows != first.rows)
                fail("pass 2: *rows " + std::to_string(first.rows) + " then " +
                     std::to_string(second.rows));
            if (second.buffer.size() != first.buffer.size()) {
                fail("pass 2: buffer of " + std::to_string(first.buffer.size()) + " then " +
                     std::to_string(second.buffer.size()) + " bytes");
            } else {
                const ptrdiff_t offset = first_mismatch(first.buffer, second.buffer);
                if (offset >= 0)
                    fail("pass 2: bytes first differing offset " + std::to_string(offset));
            }
        }
    }

    /* Feeding-mode invariants: each alternative mode replays the case once
       and must reproduce the whole mode's open verdict, kdc_info fields
       and — for a reached read — decode status, *rows and delivered bytes.
       The streaming observation is compared too: pre-EOF availability is
       chunking-independent (all modes or none), the pre-EOF kdc_info is
       the at-EOF one (the metadata is final at the headers, D6), the
       whole mode flips READY exactly when its single push lands (offset ==
       size), and no mode may flip READY before the byte-precise 1-byte
       mode does. The skip policy is mode-independent: BGRA rows compare
       the open and the info only, capability non-goals never reach this
       function. */
    const auto mfail = [&fail](const std::string& detail) {
        ++g_mode_mismatches;
        fail(detail);
    };
    const auto compare_attempt = [&](const char* name, const Attempt& alt) {
        if (alt.open_status != first.open_status)
            mfail(std::string(name) + ": open " + first.open_status + " then " +
                  alt.open_status);
        if (alt.pre_ready != first.pre_ready)
            mfail(first.pre_ready ? std::string(name) + ": READY before EOF, whole mode not"
                                  : std::string(name) + ": no pre-EOF READY where the whole mode had one");
        if (first.pre_ready && !info_equal(alt.pre_info, first.pre_info))
            mfail(std::string(name) + ": the pre-EOF kdc_info differs from the at-EOF one");
        if (!first.open_ok) return;
        if (!info_equal(alt.info, first.info))
            mfail(std::string(name) + ": kdc_info fields differ");
        if (c.color == "BGRA") return;
        if (!alt.reached_read) {
            mfail(std::string(name) + ": read not reached");
            return;
        }
        if (alt.decode_status != first.decode_status)
            mfail(std::string(name) + ": decode " + first.decode_status + " then " +
                  alt.decode_status);
        if (alt.rows != first.rows)
            mfail(std::string(name) + ": *rows " + std::to_string(first.rows) + " then " +
                  std::to_string(alt.rows));
        if (alt.buffer.size() != first.buffer.size()) {
            mfail(std::string(name) + ": buffer of " +
                  std::to_string(first.buffer.size()) + " then " +
                  std::to_string(alt.buffer.size()) + " bytes");
        } else {
            const ptrdiff_t offset = first_mismatch(first.buffer, alt.buffer);
            if (offset >= 0)
                mfail(std::string(name) + ": bytes first differing offset " +
                      std::to_string(offset));
        }
    };
    /* The byte-precise mode first: its first-READY offset is the floor the
       coarser modes must respect. The whole mode flipped READY exactly at
       its single push (offset == size) — asserted once here. */
    const Attempt byte_precise = run_pass(c, encoded, png, Feed::one_byte);
    compare_attempt("1-byte", byte_precise);
    if (first.pre_ready && first.ready_offset != encoded.size())
        fail("whole mode: pre-EOF READY before the whole file was pushed (" +
             std::to_string(first.ready_offset) + " of " + std::to_string(encoded.size()) + ")");
    for (const Feed mode : {Feed::chunk_64k, Feed::random_1_64}) {
        const Attempt alt = run_pass(c, encoded, png, mode);
        compare_attempt(mode == Feed::chunk_64k ? "64KiB" : "random-1-64", alt);
        if (first.pre_ready && alt.pre_ready && byte_precise.pre_ready &&
            alt.ready_offset < byte_precise.ready_offset)
            mfail("flipped READY at byte " + std::to_string(alt.ready_offset) +
                  ", before the byte-precise mode's " +
                  std::to_string(byte_precise.ready_offset));
    }
    return failed;
}

/* ---------------- Truncation sweep ----------------
   The no-crash / no-indeterminism sweep over the corpus truncation
   families and over synthesized prefixes of three sampled complete files:
   feed the prefix, signal EOF, decode with the default configuration.
   The probe must never crash, its terminal status stays within
   {FRAME_DONE, TRUNCATED, CORRUPT, UNSUPPORTED} — NEED_INPUT is impossible
   after EOF, and LIMIT/OOM/INTERNAL/INVALID_ARGUMENT would mean an engine
   or harness defect — and the delivered rows never DECREASE as the prefix
   grows (more bytes decode at least as much). */

struct SweepObservation {
    kdc_status status = KDC_NEED_INPUT;
    int32_t rows = 0;       // *rows as the read reported it (engine bookkeeping)
    int32_t height = 0;     // the decode height (0: never READY)
    int32_t delivered = 0;  // dst rows actually WRITTEN: the buffer's 0x5a fill
                            // survives only beyond the delivered rows
};

/* One truncation probe: fresh decoder, the prefix in one push (the chunked
   deliveries are the per-case loop's job), EOF, then info + configure +
   whole-image read. The status is the probe's terminal one; delivered
   counts the rows the read wrote into dst.

   Monotonicity is asserted on DELIVERY, not on *rows — on purpose. The
   corpus's pinned reference statuses legitimately oscillate between
   Success and IncompleteInput as a prefix cuts through the end-marker
   bytes (jpeg progressive-cut-444/445/449…, the cut families), and *rows
   follows the status (FRAME_DONE -> height, otherwise engine progress):
   the bookkeeping may dip, the delivery may not. The delivery contract
   (kodec.h) is what the sweep pins: whole-buffer write for PNG/JPEG
   Success/IncompleteInput/corrupt, engine-completed rows for WebP —
   either way, a longer prefix delivers at least as many rows. */
SweepObservation sweep_probe(const uint8_t* data, size_t size) {
    SweepObservation obs;
    kdc_decoder* d = kdc_decoder_new();
    if (d == nullptr) {
        obs.status = KDC_OUT_OF_MEMORY;
        return obs;
    }
    if (size > 0 && kdc_decoder_push(d, data, size) != KDC_NEED_INPUT) {
        obs.status = KDC_INVALID_ARGUMENT;
        kdc_decoder_free(d);
        return obs;
    }
    kdc_decoder_eof(d);
    kdc_info info{};
    obs.status = kdc_decoder_info(d, &info);
    if (obs.status == KDC_INFO_READY && info.width > 0 && info.height > 0) {
        obs.height = info.height;
        const kdc_output output{0, 0, 0, 0};
        obs.status = kdc_decoder_configure(d, &output);
        if (obs.status == KDC_INFO_READY) {
            const size_t stride = static_cast<size_t>(info.width) * 4u;
            std::vector<uint8_t> buffer(stride * static_cast<size_t>(info.height), 0x5a);
            int32_t rows = 0;
            obs.status = kdc_decoder_read(d, buffer.data(), buffer.size(), stride,
                                          info.height, &rows);
            obs.rows = rows;
            /* Written rows form a prefix: count the trailing all-pad rows
               and subtract (a refused read leaves the fill untouched —
               delivered 0; a zero-filled undecoded row is NOT pad: it was
               written). */
            int32_t undelivered = 0;
            for (int32_t y = info.height; y > 0; --y) {
                const uint8_t* p = buffer.data() + static_cast<size_t>(y - 1) * stride;
                if (std::count(p, p + stride, uint8_t{0x5a}) != stride) break;
                ++undelivered;
            }
            obs.delivered = info.height - undelivered;
        }
    }
    kdc_decoder_free(d);
    return obs;
}

bool sweep_status_allowed(kdc_status status) {
    return status == KDC_FRAME_DONE || status == KDC_TRUNCATED ||
           status == KDC_CORRUPT || status == KDC_UNSUPPORTED;
}

struct SweepPoint {
    std::string file;    // path relative to test-data
    std::string family;  // "<parent dir>/<stem family>"
    long offset;         // offset parsed from the name; -1: offset-less
                         // "*truncated*" single (probed as-is, no
                         // monotonicity of its own)
};

/* "jpeg-task6/gray-cut-342.jpg" -> family "jpeg-task6/gray", offset 342 ;
   "png-task5/interlace-truncate-41.png" -> "png-task5/interlace", 41 ;
   "png-task5/truncate-110.png" -> "png-task5/truncate", 110 ;
   "images/png.truncated.png" -> "images/truncated", -1. */
bool sweep_point_of(const std::string& relative, SweepPoint& point) {
    const size_t slash = relative.find_last_of('/');
    const std::string dir = slash == std::string::npos ? std::string() : relative.substr(0, slash);
    std::string stem = relative.substr(slash + 1);
    const size_t dot = stem.find_last_of('.');
    if (dot != std::string::npos) stem.resize(dot);
    const auto digits_of = [](const char* text) -> long {
        if (text == nullptr || *text == '\0') return -1;
        for (const char* p = text; *p != '\0'; ++p)
            if (*p < '0' || *p > '9') return -1;
        return std::strtol(text, nullptr, 10);
    };
    const auto family_of = [&dir](const std::string& name) {
        return dir.empty() ? name : dir + "/" + name;
    };
    if (stem.find("truncated") != std::string::npos) {
        point = SweepPoint{relative, family_of("truncated"), -1};
        return true;
    }
    size_t pos = stem.rfind("-truncate-");
    if (pos != std::string::npos) {
        const long offset = digits_of(stem.c_str() + pos + 10);
        if (offset >= 0) {
            point = SweepPoint{relative, family_of(stem.substr(0, pos)), offset};
            return true;
        }
    }
    pos = stem.rfind("-cut-");
    if (pos != std::string::npos) {
        const long offset = digits_of(stem.c_str() + pos + 5);
        if (offset >= 0) {
            point = SweepPoint{relative, family_of(stem.substr(0, pos)), offset};
            return true;
        }
    }
    if (stem.rfind("truncate-", 0) == 0) {
        const long offset = digits_of(stem.c_str() + 9);
        if (offset >= 0) {
            point = SweepPoint{relative, family_of("truncate"), offset};
            return true;
        }
    }
    return false;
}

/* Gathers the truncation points from the TSV rows (deduplicating the files
   several rows may share), probes every one — monotone delivered rows
   within each offset-ordered family — then sweeps three sampled complete
   files at EVERY byte offset. The sample is deterministic: per format, the
   smallest image with open Success, decode Success, non-BGRA, positive
   dimensions, outside the truncation families; ties by lexicographic
   file. Returns the number of problems. */
size_t truncation_sweep_fails(const std::vector<Case>& cases, const fs::path& test_data) {
    size_t problems = 0;
    size_t probes = 0;
    std::map<kdc_status, size_t> statuses;  // histogram of terminal statuses
    std::map<std::string, SweepPoint> unique;  // by file: rows may share one file
    for (const Case& c : cases) {
        SweepPoint point;
        if (sweep_point_of(c.file, point) && unique.count(c.file) == 0)
            unique.emplace(c.file, point);
    }
    std::map<std::string, std::vector<const SweepPoint*>> families;
    for (const auto& entry : unique) families[entry.second.family].push_back(&entry.second);

    const auto probe = [&](const uint8_t* data, size_t size, const std::string& where) {
        const SweepObservation obs = sweep_probe(data, size);
        ++probes;
        ++statuses[obs.status];
        if (!sweep_status_allowed(obs.status)) {
            std::printf("FAIL sweep %s: status %s outside the allowed set\n",
                        where.c_str(), status_name(obs.status));
            ++problems;
        }
        return obs;
    };

    for (auto& entry : families) {
        std::vector<const SweepPoint*>& points = entry.second;
        std::sort(points.begin(), points.end(),
                  [](const SweepPoint* a, const SweepPoint* b) {
                      if (a->offset != b->offset) return a->offset < b->offset;
                      return a->file < b->file;
                  });
        int32_t previous_rows = -1;
        for (const SweepPoint* point : points) {
            std::vector<uint8_t> bytes;
            if (!read_bytes(test_data / point->file, bytes)) {
                std::printf("FAIL sweep %s@%ld: unreadable %s\n",
                            point->family.c_str(), point->offset, point->file.c_str());
                ++problems;
                continue;
            }
            const std::string where = point->family + "@" + std::to_string(point->offset) +
                                      " (" + point->file + ")";
            /* The name IS the size: the -cut-N / -truncate-N offset must
               equal the file's actual byte count, or the family's
               monotonicity order and the corpus's record are both lies. */
            if (point->offset >= 0 && bytes.size() != static_cast<size_t>(point->offset)) {
                std::printf("FAIL sweep %s: the file is %zu bytes, the name says %ld\n",
                            where.c_str(), bytes.size(), point->offset);
                ++problems;
            }
            const SweepObservation obs = probe(bytes.data(), bytes.size(), where);
            if (point->offset >= 0) {  // monotone only within a real offset sweep
                if (previous_rows >= 0 && obs.delivered < previous_rows) {
                    std::printf("FAIL sweep %s@%ld: %d delivered rows after %d at the "
                                "previous (shorter) prefix (*rows=%d, status %s)\n",
                                point->family.c_str(), point->offset, obs.delivered,
                                previous_rows, obs.rows, status_name(obs.status));
                    ++problems;
                }
                previous_rows = obs.delivered;
            }
        }
    }

    /* Sampled complete files: one per format, every byte offset. */
    std::map<int32_t, const Case*> samples;  // kdc_format -> best candidate
    std::map<std::string, std::pair<int32_t, size_t>> kinds;  // file -> (format, size)
    for (const Case& c : cases) {
        if (c.open != "Success" || c.decode != "Success" || c.color == "BGRA") continue;
        if (c.width <= 0 || c.height <= 0) continue;
        if (unique.count(c.file) != 0) continue;  // truncation families excluded
        auto kind = kinds.find(c.file);
        if (kind == kinds.end()) {
            std::vector<uint8_t> bytes;
            if (!read_bytes(test_data / c.file, bytes)) continue;
            int32_t format = 0;
            if (bytes.size() >= 8 && std::memcmp(bytes.data(), "\x89PNG\r\n\x1a\n", 8) == 0)
                format = KDC_FORMAT_PNG;
            else if (bytes.size() >= 3 && bytes[0] == 0xff && bytes[1] == 0xd8 && bytes[2] == 0xff)
                format = KDC_FORMAT_JPEG;
            else if (bytes.size() >= 12 && std::memcmp(bytes.data(), "RIFF", 4) == 0 &&
                     std::memcmp(bytes.data() + 8, "WEBP", 4) == 0)
                format = KDC_FORMAT_WEBP;
            kind = kinds.emplace(c.file, std::make_pair(format, bytes.size())).first;
        }
        if (kind->second.first == 0) continue;  // not a format the session knows
        const size_t size = kind->second.second;
        const auto best = samples.find(kind->second.first);
        const auto better = [&](const Case* incumbent) {
            const size_t incumbent_size = kinds.at(incumbent->file).second;
            return size != incumbent_size ? size < incumbent_size : c.file < incumbent->file;
        };
        if (best == samples.end() || better(best->second))
            samples[kind->second.first] = &c;
    }
    for (const int32_t format : {KDC_FORMAT_PNG, KDC_FORMAT_JPEG, KDC_FORMAT_WEBP}) {
        const auto found = samples.find(format);
        if (found == samples.end()) {
            std::printf("FAIL sweep: no sampled file for format %d\n", format);
            ++problems;
            continue;
        }
        const Case& sample = *found->second;
        std::vector<uint8_t> bytes;
        if (!read_bytes(test_data / sample.file, bytes)) {
            std::printf("FAIL sweep sample: unreadable %s\n", sample.file.c_str());
            ++problems;
            continue;
        }
        std::printf("sweep sample %s: %s (%zu bytes, %zu prefix offsets)\n",
                    format == KDC_FORMAT_PNG ? "png" : format == KDC_FORMAT_JPEG ? "jpeg" : "webp",
                    sample.file.c_str(), bytes.size(), bytes.size() + 1);
        int32_t previous_rows = -1;
        for (size_t cut = 0; cut <= bytes.size(); ++cut) {
            const std::string where = "prefix " + sample.file + "@" + std::to_string(cut) +
                                      "/" + std::to_string(bytes.size());
            const SweepObservation obs = probe(bytes.data(), cut, where);
            /* Pad-fill vacuity guard: at the FULL cut the complete file
               decodes FRAME_DONE and the delivery is complete — every row
               written (the pad-derived count is never vacuously full). */
            if (cut == bytes.size() && obs.status == KDC_FRAME_DONE &&
                obs.height > 0 && obs.delivered != obs.height) {
                std::printf("FAIL sweep %s: FRAME_DONE but %d of %d delivered rows\n",
                            where.c_str(), obs.delivered, obs.height);
                ++problems;
            }
            if (previous_rows >= 0 && obs.delivered < previous_rows) {
                std::printf("FAIL sweep %s: %d delivered rows at offset %zu after %d at the "
                            "previous (shorter) prefix (*rows=%d, status %s)\n",
                            where.c_str(), obs.delivered, cut, previous_rows, obs.rows,
                            status_name(obs.status));
                ++problems;
            }
            previous_rows = obs.delivered;
        }
    }

    std::printf("sweep: %zu probes, statuses:", probes);
    for (const auto& s : statuses) std::printf(" %s=%zu", status_name(s.first), s.second);
    std::printf("\n");
    return problems;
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
    size_t kotlin_skipped = 0;
    std::map<std::string, size_t> capability_matches;  // occurrences per id in the TSV
    std::map<std::string, size_t> kotlin_matches;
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
            std::printf("SKIPPED %s (spec §2 non-goal: APNG / colour conversion, "
                        "deferred to the Kotlin layer)\n", c.id.c_str());
            ++skipped;
            ++capability_skipped;
            ++capability_matches[c.id];
            continue;
        }
        if (kKotlinRouteSkips.count(c.id) != 0) {
            /* The Kotlin engines' format: the native session must refuse it —
               the routing invariant (the format decodes through the public
               adapter's Kotlin route, never through libkodec). The refusal is
               the check; the row's oracle truth is arbitrated by the public
               replay (CorpusPublicTest). */
            std::vector<uint8_t> encoded;
            if (!read_bytes(test_data / c.file, encoded)) {
                std::printf("FAIL %s: unreadable image: %s\n", c.id.c_str(), c.file.c_str());
                ++failures;
                continue;
            }
            kdc_decoder* d = kdc_decoder_new();
            kdc_status pushed = d ? kdc_decoder_push(d, encoded.data(), (int32_t)encoded.size())
                                  : KDC_INTERNAL;
            kdc_decoder_eof(d);
            kdc_info info{};
            const kdc_status open = d ? kdc_decoder_info(d, &info) : KDC_INTERNAL;
            kdc_decoder_free(d);
            if (open != KDC_UNSUPPORTED) {
                std::printf("FAIL %s: the native session must refuse a Kotlin-route format, got %s\n",
                            c.id.c_str(), map_open(open));
                ++failures;
                continue;
            }
            (void)pushed;
            std::printf("SKIPPED %s (Kotlin-engine format: the native session refuses it — asserted)\n",
                        c.id.c_str());
            ++skipped;
            ++kotlin_skipped;
            ++kotlin_matches[c.id];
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
    for (const std::string& id : kKotlinRouteSkips) {
        const size_t matched = kotlin_matches[id];
        if (matched != 1) {
            std::printf("FAIL kotlin-route list: %s found %zu times in the TSV (expected 1)\n",
                        id.c_str(), matched);
            ++failures;
        }
    }
    /* Truncation sweep (no-crash, statuses bounded, monotone rows): its
       failures count in the same total as the per-case ones. */
    failures += truncation_sweep_fails(cases, test_data);
    /* Guard on the totals: the corpus is a frozen capture, so any
       discrepancy is an unexamined change of the corpus or of the harness.
       The skipped count can only GO DOWN: a regression adds failures,
       never new skips (the two skip lists above are closed). The split is
       printed to make drift visible. */
    constexpr size_t kExpectedCases = 4179;
    constexpr size_t kExpectedSkipped = 346;
    if (cases.size() != kExpectedCases || skipped != kExpectedSkipped) {
        std::printf("FAIL totals: expected %zu cases / %zu skipped, got %zu cases / %zu skipped\n",
                    kExpectedCases, kExpectedSkipped, cases.size(), skipped);
        ++failures;
    }
    std::printf("corpus: %zu cases, %zu failures, %zu skipped (BGRA skipped: %zu, capability skipped: %zu, "
                "kotlin-route skipped: %zu)\n",
                cases.size(), failures, skipped, bgra_skipped, capability_skipped, kotlin_skipped);
    std::printf("invariants: %zu decoder passes (whole ×2 + 1-byte/64KiB/random-1-64 ×1 per case), "
                "%zu feeding-mode mismatches\n", g_passes, g_mode_mismatches);
    return failures ? 1 : 0;
}
