/* Allocation-fault matrix over the kdc_* session API (task 5 — JNI-free
 * port).
 *
 * Re-establishes the fault-matrix VALUE of the JNI-era
 * backend_contract_test.cpp on the JNI-free session API: for each probe an
 * allocation failure is injected at iteration k — failing EVERY allocation
 * from the k-th onward while armed (exhausted-from-k; an isolated failure
 * would be absorbed by libjpeg's slop retry) — k sweeping over EVERY
 * allocation site of that path: the predecessor's bounded-fault-matrix
 * philosophy, not allocator-wide. Each faulted call must return
 * KDC_OUT_OF_MEMORY (or its documented mapped failure) without crashing,
 * leaking, corrupting session state or writing stale bytes; afterwards the
 * session recovers IN PLACE (the transient-OOM restart contracts of the
 * streaming adapters, the configure re-arm of a read) or a fresh session on
 * the same input decodes byte-identically to the unfaulted run.
 *
 * Two injection tiers:
 *   - operator new/delete (all C++17 variants): always active — every C++
 *     allocation of the session layer and engines (InputBuffer growth, the
 *     PngStream staging canvas, metadata/ICC vectors, Decoder publication,
 *     EncodeResult publication).
 *   - malloc/calloc/realloc/free/posix_memalign/aligned_alloc (macOS,
 *     non-sanitizer builds): reaches the C allocators of libpng, zlib,
 *     libjpeg-turbo and libwebp (png_create_read_struct, inflate windows,
 *     jpeg alloc_small/alloc_large pools, WebP demuxer/decoder internals).
 *     Disabled under ASan: the sanitizer runtime owns malloc there, and an
 *     executable-side override would sit under its interposition (untracked
 *     allocations, quarantine false positives). The sanitizer build thus
 *     sweeps the new-tier sites only; the C-tier sites are covered by the
 *     regular build, leak-verified with `leaks -atExit` (CI).
 *
 * The measurement pass logs every counted allocation's tier (new vs libc)
 * and size, and the probes hold the tier discipline: a NEW-tier k must
 * yield the exact KDC_OUT_OF_MEMORY — kodec's own C++ cannot hide behind
 * the engines' reporting — while only a C-tier k may degenerate to the
 * mapped statuses each probe documents. The tier histogram is printed per
 * probe. One named exception exists: the vendored zlib zeroes its deflate
 * window BEFORE its NULL check (deflate.c:484/:489), so the PNG-encode
 * sweep skips exactly those calibrated allocations — a denial there
 * crashes the dependency instead of returning Z_MEM_ERROR (surfaced by
 * this matrix; fixing it is a vendored-recipe change, not this test's).
 *
 * The overrides bind to the library code because the session sources compile
 * into this binary (see CMakeLists.txt): a macOS shared library resolves its
 * symbols two-level, so an executable-side override never sees libkodec
 * .dylib's allocations. The kdc_* entry points under test are the same
 * sources the harness loads.
 */

#include "kodec.h"
#include "codec_backend.h"
#include "test_read_file.h"

#include <zlib.h>

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <new>
#include <string>
#include <utility>
#include <vector>

#if defined(__APPLE__)
#include <malloc/malloc.h>
#endif

static int failures = 0;
/* A red run must name its probe (and iteration): the thread-local context
 * string is stamped by each probe (ProbeStamp below) and printed with every
 * failure — helpers called underneath inherit it. */
static thread_local char g_probe_context[160] = "";
#define CHECK(cond) do { if (!(cond)) { \
    std::fprintf(stderr, "%s:%d CHECK(%s) [%s]\n", __FILE__, __LINE__, #cond, g_probe_context); \
    ++failures; } } while (0)

/* RAII over the probe context: constructed with the probe's name (fixture
 * included), refreshed with the sweep's k on every iteration, cleared on
 * destruction. */
class ProbeStamp {
public:
    explicit ProbeStamp(const char* name) {
        const int written = std::snprintf(g_probe_context, sizeof g_probe_context, "%s", name);
        name_len_ = written < 0 ? 0
            : (static_cast<size_t>(written) >= sizeof g_probe_context ? sizeof g_probe_context - 1
                                                                      : static_cast<size_t>(written));
    }
    void at(size_t k) {
        std::snprintf(g_probe_context + name_len_, sizeof g_probe_context - name_len_, " k=%zu", k);
    }
    ProbeStamp(const ProbeStamp&) = delete;
    ProbeStamp& operator=(const ProbeStamp&) = delete;
    ~ProbeStamp() { g_probe_context[0] = '\0'; }
private:
    size_t name_len_ = 0;
};

/* The probes measure allocation windows (reset → call → count); inlining a
 * probe into main would let the scheduler interleave main's own allocations
 * (the next path string) into a measured window — allocation order is not
 * observable to the optimizer, except through these overrides. The call
 * boundaries keep the windows honest. */
/* The call boundaries keep the measurement windows honest; MSVC spells it
 * __declspec, GCC/Clang __attribute__ (the win32-x86-64 matrix job). */
#if defined(_MSC_VER)
#define KODEC_FAULT_PROBE __declspec(noinline)
#else
#define KODEC_FAULT_PROBE __attribute__((noinline))
#endif

/* A path must not grow unbounded sweeps; far above any real allocation
 * count of these fixtures. */
static const size_t kSweepCap = 1024;

/* The fault plumbing (namespace fault, the operator-new family and the C tier)
 * lives in the shared core, tests/fault_core.{h,cpp}: the C++ matrix and the
 * libkodec_fault variant (the JVM fault matrix) drive ONE implementation. */
#include "fault_core.h"

// ---------------------------------------------------------------------------
// Helpers: references, driven sessions, recovery reads.
// ---------------------------------------------------------------------------

static const char* leaf(const char* path) {
    const char* slash = std::strrchr(path, '/');
    return slash ? slash + 1 : path;
}

struct Decode {
    kdc_status open = KDC_NEED_INPUT, read = KDC_NEED_INPUT;
    kdc_info info{};
    int32_t rows = 0;
    std::vector<uint8_t> pixels;
};

/* The unfaulted oracle: one fresh session, whole file, full read. */
static Decode decode_file(const std::vector<uint8_t>& file) {
    Decode r;
    kdc_decoder* d = kdc_decoder_new();
    CHECK(d != nullptr);
    if (!d) return r;
    CHECK(kdc_decoder_push(d, file.data(), file.size()) == KDC_NEED_INPUT);
    kdc_decoder_eof(d);
    r.open = kdc_decoder_info(d, &r.info);
    if (r.open == KDC_INFO_READY) {
        const kdc_output base{0, 0, 0, 0};
        CHECK(kdc_decoder_configure(d, &base) == KDC_INFO_READY);
        const size_t stride = static_cast<size_t>(r.info.width) * 4;
        r.pixels.assign(stride * static_cast<size_t>(r.info.height), 0);
        r.read = kdc_decoder_read(d, r.pixels.data(), r.pixels.size(), stride, r.info.height, &r.rows);
    }
    kdc_decoder_free(d);
    return r;
}

/* A session fed the whole file in one push, before or after end of stream. */
static kdc_decoder* driven_session(const std::vector<uint8_t>& file, bool eof) {
    kdc_decoder* d = kdc_decoder_new();
    CHECK(d != nullptr);
    if (d) {
        CHECK(kdc_decoder_push(d, file.data(), file.size()) == KDC_NEED_INPUT);
        if (eof) kdc_decoder_eof(d);
    }
    return d;
}

/* Configure the whole image and read it — the recovery oracle. Callers
 * compare byte-identically against the unfaulted reference. */
static std::vector<uint8_t> settled_read(kdc_decoder* d, kdc_info* info, kdc_status* read_status, int32_t* rows) {
    CHECK(kdc_decoder_info(d, info) == KDC_INFO_READY);
    const kdc_output base{0, 0, 0, 0};
    CHECK(kdc_decoder_configure(d, &base) == KDC_INFO_READY);
    const size_t stride = static_cast<size_t>(info->width) * 4;
    std::vector<uint8_t> pixels(stride * static_cast<size_t>(info->height), 0);
    *rows = 0;
    *read_status = kdc_decoder_read(d, pixels.data(), pixels.size(), stride, info->height, rows);
    return pixels;
}

static std::vector<uint8_t> noise_rgba(int width, int height) {
    std::vector<uint8_t> pixels(static_cast<size_t>(width) * 4 * static_cast<size_t>(height));
    uint32_t rng = 42;
    for (size_t i = 0; i < pixels.size(); ++i) {
        rng = rng * 1664525u + 1013904223u;
        pixels[i] = static_cast<uint8_t>(rng >> 16);
    }
    return pixels;
}

/* A real ICC profile (png.icc.png, 488 bytes) through the session API —
 * the encode probes encode it tagged, exercising the iCCP deflate. */
static std::vector<uint8_t> icc_from_png(const char* test_data) {
    const std::vector<uint8_t> file = read_file((std::string(test_data) + "/images/png.icc.png").c_str());
    kdc_decoder* d = driven_session(file, true);
    kdc_info info{};
    CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
    CHECK(info.profile_kind == KDC_PROFILE_ICC && info.profile_size == 488);
    std::vector<uint8_t> icc(static_cast<size_t>(info.profile_size), 0);
    size_t written = 0;
    CHECK(kdc_decoder_profile(d, icc.data(), icc.size(), &written) == KDC_INFO_READY);
    CHECK(written == icc.size());
    kdc_decoder_free(d);
    return icc;
}

// ---------------------------------------------------------------------------
// Probe family 1 — session allocation failures.
// ---------------------------------------------------------------------------

/* kdc_decoder_new under an allocator denial: nullptr, no crash, and
 * free(nullptr) stays a no-op (the double-close guard). */
KODEC_FAULT_PROBE static void session_creation_survives_allocator_denial() {
    ProbeStamp stamp("session_new");
    for (size_t k = 1; k <= 2; ++k) {
        stamp.at(k);
        fault::arm(k);
        kdc_decoder* d = kdc_decoder_new();
        fault::disarm();
        if (k == 1) CHECK(d == nullptr);  // the decoder object itself
        else CHECK(d != nullptr);         // beyond the path: no failure, clean object
        kdc_decoder_free(d);              // null-safe by contract
        kdc_decoder_free(nullptr);
    }
    std::printf("  session_new: k=1..2\n");
}

/* kdc_decoder_push under a ring-growth / stream-construction denial:
 * KDC_OUT_OF_MEMORY, no crash, and the session stays recoverable. Whatever
 * the ring retained is consistent: continuing the SAME session (the zero-
 * byte push is the caller's re-sniff tick; re-pushing the chunk when the
 * append itself was refused) decodes byte-identically to the unfaulted run. */
KODEC_FAULT_PROBE static void push_denial_keeps_input_consistent(const char* path) {
    ProbeStamp stamp((std::string("push ") + leaf(path)).c_str());
    const std::vector<uint8_t> file = read_file(path);
    const Decode reference = decode_file(file);
    CHECK(reference.open == KDC_INFO_READY && reference.read == KDC_FRAME_DONE);
    kdc_decoder* m = kdc_decoder_new();
    CHECK(m != nullptr);
    fault::reset();
    CHECK(kdc_decoder_push(m, file.data(), file.size()) == KDC_NEED_INPUT);
    const size_t total = fault::count();
    const fault::TierInfo tiers = fault::snapshot();
    kdc_decoder_free(m);
    CHECK(total > 0 && total <= kSweepCap);
    for (size_t k = 1; k <= total; ++k) {
        stamp.at(k);
        kdc_decoder* f = kdc_decoder_new();
        CHECK(f != nullptr);
        fault::arm(k);
        const kdc_status st = kdc_decoder_push(f, file.data(), file.size());
        fault::disarm();
        CHECK(st == KDC_OUT_OF_MEMORY);
        // Same-session recovery: a zero-byte push re-arms the sniff windows
        // over the retained bytes (accepted or empty — the API says which).
        CHECK(kdc_decoder_push(f, nullptr, 0) == KDC_NEED_INPUT);
        kdc_info info{};
        if (kdc_decoder_info(f, &info) != KDC_INFO_READY) {
            // The append itself was refused (k = 1): the ring honestly holds
            // nothing; re-pushing the chunk repairs the session.
            CHECK(kdc_decoder_push(f, file.data(), file.size()) == KDC_NEED_INPUT);
            CHECK(kdc_decoder_info(f, &info) == KDC_INFO_READY);
        }
        kdc_decoder_eof(f);
        int32_t rows = 0;
        kdc_status read = KDC_NEED_INPUT;
        const std::vector<uint8_t> pixels = settled_read(f, &info, &read, &rows);
        CHECK(read == reference.read && rows == reference.rows);
        CHECK(pixels == reference.pixels);  // no lost, duplicated or stale byte
        kdc_decoder_free(f);
    }
    std::printf("  push %s: k=1..%zu (new %zu, c %zu)\n", leaf(path), total, tiers.new_tier, tiers.c_tier);
}

// ---------------------------------------------------------------------------
// Probe families 2 & 3 — the streaming adapters under allocator denial.
// ---------------------------------------------------------------------------

/* The suspended JPEG header reader (jpeg_create_decompress pools, marker
 * stores, the verdict's open_jpeg with its save_markers alloc_large runs):
 * OutOfMemory is transient BY CONTRACT — libjpeg's state is discarded
 * wholesale and the parse restarts from byte 0 — so the very next call must
 * settle INFO_READY and the session must decode byte-identically.
 * jpeg.icc.split.jpeg drives the APP2 marker stores of the verdict. */
KODEC_FAULT_PROBE static void jpeg_header_stream_denial_is_transient(const char* path) {
    ProbeStamp stamp((std::string("jpeg stream ") + leaf(path)).c_str());
    const std::vector<uint8_t> file = read_file(path);
    const Decode reference = decode_file(file);
    CHECK(reference.open == KDC_INFO_READY && reference.read == KDC_FRAME_DONE);
    kdc_decoder* m = driven_session(file, false);
    kdc_info info{};
    fault::reset();
    CHECK(kdc_decoder_info(m, &info) == KDC_INFO_READY);
    const size_t total = fault::count();
    const fault::TierInfo tiers = fault::snapshot();
    kdc_decoder_free(m);
    CHECK(total > 0 && total <= kSweepCap);
    for (size_t k = 1; k <= total; ++k) {
        stamp.at(k);
        kdc_decoder* f = driven_session(file, false);
        fault::arm(k);
        const kdc_status st = kdc_decoder_info(f, &info);
        fault::disarm();
        // Exact for every k, both tiers: the adapter's own sites throw
        // bad_alloc; libjpeg's C-tier denials raise JERR_OUT_OF_MEMORY.
        CHECK(st == KDC_OUT_OF_MEMORY);
        // Transient: the retry restarts the parse (or merely re-runs the
        // verdict) and must succeed.
        CHECK(kdc_decoder_info(f, &info) == KDC_INFO_READY);
        kdc_decoder_eof(f);
        int32_t rows = 0;
        kdc_status read = KDC_NEED_INPUT;
        const std::vector<uint8_t> pixels = settled_read(f, &info, &read, &rows);
        CHECK(read == reference.read && rows == reference.rows && pixels == reference.pixels);
        kdc_decoder_free(f);
    }
    std::printf("  jpeg stream %s: k=1..%zu (new %zu, c %zu)\n", leaf(path), total,
                tiers.new_tier, tiers.c_tier);
}

/* The PNG session stream (png_create_read_struct, the ICC inflate's zlib
 * window, the staging canvas): same transient contract — wholesale restart,
 * replay from byte 0, INFO_READY on the next call, byte-identical decode.
 * No pending error may survive the restart (the predecessor's
 * pending-error-consistency probe).
 * The K3 round adds an animated PNG: the walk's APNG scan allocations (the
 * frame table, the fdAT payload buffer) are NEW-tier vectors inside the
 * same replay — a denial must restart and replay byte-identically like any
 * other transient leaf. */
KODEC_FAULT_PROBE static void png_stream_denial_is_transient(const char* path) {
    ProbeStamp stamp((std::string("png stream ") + leaf(path)).c_str());
    const std::vector<uint8_t> file = read_file(path);
    const Decode reference = decode_file(file);
    CHECK(reference.open == KDC_INFO_READY && reference.read == KDC_FRAME_DONE);
    kdc_decoder* m = driven_session(file, false);
    kdc_info info{};
    fault::reset();
    CHECK(kdc_decoder_info(m, &info) == KDC_INFO_READY);
    const size_t total = fault::count();
    const fault::TierInfo tiers = fault::snapshot();
    kdc_decoder_free(m);
    CHECK(total > 0 && total <= kSweepCap);
    for (size_t k = 1; k <= total; ++k) {
        stamp.at(k);
        kdc_decoder* f = driven_session(file, false);
        fault::arm(k);
        const kdc_status st = kdc_decoder_info(f, &info);
        fault::disarm();
        // Tier discipline: a NEW-tier k — the stream's own C++ (the
        // PngOwner, the staging canvas, the metadata/ICC vectors) — must
        // yield the exact KDC_OUT_OF_MEMORY; a misclassification there
        // would silently pass under an accept-either. Only a C-tier k
        // (libpng/zlib internals reporting through their own protocols)
        // may degenerate: since the OOM latch (png_stream.cpp's
        // png_malloc_latch), a denied libpng allocation maps to
        // OutOfMemory even when the ensuing png_error carries a generic
        // data-error message; the accepted INFO_READY tail now covers
        // only the warning-only skips libpng itself survives.
        const bool new_tier = tiers.tier[k - 1] == fault::NEW_TIER;
        if (new_tier) CHECK(st == KDC_OUT_OF_MEMORY);
        else CHECK(st == KDC_OUT_OF_MEMORY || st == KDC_INFO_READY);
        const bool benign_tail = st == KDC_INFO_READY;
        CHECK(kdc_decoder_info(f, &info) == KDC_INFO_READY);  // verdict settled
        kdc_decoder_eof(f);
        int32_t rows = 0;
        kdc_status read = KDC_NEED_INPUT;
        const std::vector<uint8_t> pixels = settled_read(f, &info, &read, &rows);
        if (benign_tail) {
            // Full frame (the failure only killed bookkeeping libpng
            // survives without — e.g. a warning-only unknown-chunk save),
            // honest truncation, or the pixel-phase data error over the
            // completed rows — never anything else, never beyond the
            // reference rows.
            CHECK(read == reference.read || read == KDC_TRUNCATED || read == KDC_CORRUPT);
            CHECK(rows >= 0 && rows <= reference.rows);
            if (read == reference.read) {
                CHECK(rows == reference.rows);
                CHECK(pixels == reference.pixels);
            }
        } else {
            CHECK(read == reference.read && rows == reference.rows && pixels == reference.pixels);
        }
        kdc_decoder_free(f);
        if (benign_tail) {
            // Fresh session: the same input still decodes byte-identically.
            const Decode fresh = decode_file(file);
            CHECK(fresh.read == reference.read && fresh.rows == reference.rows &&
                  fresh.pixels == reference.pixels);
        }
    }
    std::printf("  png stream %s: k=1..%zu (new %zu, c %zu)\n", leaf(path), total,
                tiers.new_tier, tiers.c_tier);
}

/* The sampled row-skip read (the row-skip plan's task 1, fix round N-4):
 * the sampled staging (outW*4*outH) and the full-width scratch row are
 * NEW-tier allocations of the sampled configure→read window, on top of the
 * identity path's (the PngOwner replay, the metadata/ICC vectors). The
 * armed-leaf discipline: a NEW-tier denial surfaces the exact named
 * KDC_OUT_OF_MEMORY and the disarmed same-session retry recovers
 * byte-identically to the unfaulted sampled decode; a C-tier denial
 * (libpng/zlib internals) may be absorbed by the benign read tail, and the
 * read then settles honestly (the reference verdict, a truncation or the
 * pixel-phase corruption — never beyond the reference rows). */
KODEC_FAULT_PROBE static void sampled_read_denial_is_transient(const char* path, int32_t n,
                                                               int32_t frame = 0) {
    ProbeStamp stamp((std::string("sampled read ") + leaf(path) +
                      (frame != 0 ? " frame " + std::to_string(frame) : "")).c_str());
    const std::vector<uint8_t> file = read_file(path);
    // The unfaulted sampled reference — the CANONICAL sampled flow: the
    // info served pre-EOF, the configure transmitted pre-EOF (the at-EOF
    // flow would refuse the changed factor — kodec.h), then end of stream
    // and the whole-frame read (the frame index validates only against
    // the delivered count, so it configures at end of stream, the same
    // factor re-arming freely).
    kdc_info ref_info{};
    int32_t ref_rows = 0;
    int32_t rw = 0, rh = 0;
    kdc_status ref_read = KDC_NEED_INPUT;
    std::vector<uint8_t> ref_pixels;
    {
        kdc_decoder* d = driven_session(file, false);
        CHECK(d != nullptr);
        CHECK(kdc_decoder_info(d, &ref_info) == KDC_INFO_READY);
        kdc_output sampled{}; sampled.sample_size = n;
        CHECK(kdc_decoder_configure(d, &sampled) == KDC_INFO_READY);
        kdc_decoder_eof(d);
        kdc_output framed{}; framed.sample_size = n; framed.frame = frame;
        CHECK(kdc_decoder_configure(d, &framed) == KDC_INFO_READY);
        CHECK(kdc_decoder_output_size(d, &rw, &rh) == KDC_INFO_READY);
        const size_t rstride = static_cast<size_t>(rw) * 4;
        ref_pixels.assign(rstride * static_cast<size_t>(rh), 0);
        ref_read = kdc_decoder_read(d, ref_pixels.data(), ref_pixels.size(), rstride, rh, &ref_rows);
        kdc_decoder_free(d);
    }
    CHECK(ref_read == KDC_FRAME_DONE);
    const size_t stride = static_cast<size_t>(rw) * 4;
    // The measured window: everything the sampled session allocates from
    // the info onward (the replay, the metadata, the sampled staging, the
    // scratch row, the ADAM7 kept-source table, the frame decode's rect
    // row, the decode) — the caller-side buffers allocated before the
    // window so the k indices stay aligned across the sweep.
    kdc_decoder* m = driven_session(file, false);
    CHECK(m != nullptr);
    kdc_info minfo{};
    std::vector<uint8_t> mpixels(stride * static_cast<size_t>(rh), 0);
    int32_t mrows = 0;
    fault::reset();
    CHECK(kdc_decoder_info(m, &minfo) == KDC_INFO_READY);
    kdc_output msampled{}; msampled.sample_size = n;
    CHECK(kdc_decoder_configure(m, &msampled) == KDC_INFO_READY);
    kdc_decoder_eof(m);
    kdc_output mframed{}; mframed.sample_size = n; mframed.frame = frame;
    CHECK(kdc_decoder_configure(m, &mframed) == KDC_INFO_READY);
    const kdc_status mread = kdc_decoder_read(m, mpixels.data(), mpixels.size(), stride, rh, &mrows);
    const size_t total = fault::count();
    const fault::TierInfo tiers = fault::snapshot();
    kdc_decoder_free(m);
    CHECK(mread == KDC_FRAME_DONE && mrows == ref_rows);
    CHECK(total > 0 && total <= kSweepCap);
    size_t benign_tail = 0;
    for (size_t k = 1; k <= total; ++k) {
        stamp.at(k);
        kdc_decoder* f = driven_session(file, false);
        CHECK(f != nullptr);
        kdc_info finfo{};
        std::vector<uint8_t> pixels(stride * static_cast<size_t>(rh), 0);
        int32_t rows = 0;
        fault::arm(k);
        kdc_status st = kdc_decoder_info(f, &finfo);
        if (st == KDC_INFO_READY) {
            kdc_output fsampled{}; fsampled.sample_size = n;
            if (kdc_decoder_configure(f, &fsampled) == KDC_INFO_READY) {
                kdc_decoder_eof(f);
                kdc_output fframed{}; fframed.sample_size = n; fframed.frame = frame;
                if (kdc_decoder_configure(f, &fframed) == KDC_INFO_READY)
                    st = kdc_decoder_read(f, pixels.data(), pixels.size(), stride, rh, &rows);
                else
                    st = KDC_OUT_OF_MEMORY;  // defensive: configure has no OOM path
            } else {
                st = KDC_OUT_OF_MEMORY;  // defensive: configure has no OOM path
            }
        }
        fault::disarm();
        const bool new_tier = tiers.tier[k - 1] == fault::NEW_TIER;
        if (new_tier) CHECK(st == KDC_OUT_OF_MEMORY);
        else CHECK(st == KDC_OUT_OF_MEMORY || st == KDC_FRAME_DONE ||
                   st == KDC_TRUNCATED || st == KDC_CORRUPT);
        if (st != KDC_OUT_OF_MEMORY) ++benign_tail;
        // The disarmed recovery, in place (the transient contract: the
        // adapters restart, the call is retried) — the same session, the
        // same sequence, until the settled verdict.
        for (int attempt = 0; attempt < 4 && st == KDC_OUT_OF_MEMORY; ++attempt)
            st = kdc_decoder_info(f, &finfo);
        CHECK(st == KDC_INFO_READY);
        kdc_output rsampled{}; rsampled.sample_size = n;
        CHECK(kdc_decoder_configure(f, &rsampled) == KDC_INFO_READY);
        kdc_decoder_eof(f);
        kdc_output rframed{}; rframed.sample_size = n; rframed.frame = frame;
        CHECK(kdc_decoder_configure(f, &rframed) == KDC_INFO_READY);
        kdc_status read = KDC_NEED_INPUT;
        for (int attempt = 0; attempt < 4; ++attempt) {
            rows = 0;
            read = kdc_decoder_read(f, pixels.data(), pixels.size(), stride, rh, &rows);
            if (read != KDC_OUT_OF_MEMORY) break;
        }
        CHECK(read == KDC_FRAME_DONE || read == KDC_TRUNCATED || read == KDC_CORRUPT);
        CHECK(rows >= 0 && rows <= ref_rows);
        if (read == KDC_FRAME_DONE) {
            CHECK(rows == ref_rows);
            CHECK(pixels == ref_pixels);  // the recovery is byte-identical
        } else {
            ++benign_tail;  // a C-tier absorbed denial truncated/corrupted the read
            CHECK(!new_tier);
        }
        kdc_decoder_free(f);
    }
    std::printf("  sampled read %s%s n=%d: k=1..%zu (new %zu, c %zu, benign tails %zu)\n",
                leaf(path), frame != 0 ? " frame" : "", n, total, tiers.new_tier,
                tiers.c_tier, benign_tail);
}

/* The animated PNG's frame read (the K3 round): the whole-frame regime's
 * decode_frame_rgba over frame 1 — the tight staging vector, the synthetic
 * single-image stream and its libpng state are all NEW-tier allocations in
 * one window. The armed-leaf discipline: a denial surfaces the exact named
 * KDC_OUT_OF_MEMORY, writes NOTHING (the 0x5a sentinel survives), and the
 * disarmed SAME-SESSION retry re-decodes the frame in place,
 * byte-identically to the unfaulted run (kodec.h: transient, retried). */
KODEC_FAULT_PROBE static void apng_frame_read_denial_is_transient(const char* path) {
    ProbeStamp stamp((std::string("apng frame read ") + leaf(path)).c_str());
    const std::vector<uint8_t> file = read_file(path);
    // Reference: the unfaulted frame-1 read.
    auto read_frame1 = [&](kdc_info* info, std::vector<uint8_t>* pixels) {
        kdc_decoder* d = driven_session(file, true);
        CHECK(kdc_decoder_info(d, info) == KDC_INFO_READY);
        CHECK(info->frame_count == 2);
        const kdc_output f1{1, 0, 0, 0};
        CHECK(kdc_decoder_configure(d, &f1) == KDC_INFO_READY);
        const size_t stride = static_cast<size_t>(info->width) * 4;
        pixels->assign(stride * static_cast<size_t>(info->height), 0);
        int32_t rows = 0;
        CHECK(kdc_decoder_read(d, pixels->data(), pixels->size(), stride, info->height, &rows) == KDC_FRAME_DONE);
        CHECK(rows == info->height);
        kdc_decoder_free(d);
    };
    kdc_info reference_info{};
    std::vector<uint8_t> reference;
    read_frame1(&reference_info, &reference);
    // Measurement pass: the frame-1 read's own allocation window (the
    // reset sits immediately before the measured call — the arm(k) sweep
    // replays exactly that call).
    {
        kdc_decoder* d = driven_session(file, true);
        kdc_info info{};
        CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
        const kdc_output f1{1, 0, 0, 0};
        CHECK(kdc_decoder_configure(d, &f1) == KDC_INFO_READY);
        std::vector<uint8_t> pixels(static_cast<size_t>(info.width) * 4 * info.height, 0);
        int32_t rows = 0;
        fault::reset();
        CHECK(kdc_decoder_read(d, pixels.data(), pixels.size(),
                               static_cast<size_t>(info.width) * 4, info.height, &rows) == KDC_FRAME_DONE);
        const size_t total = fault::count();
        const fault::TierInfo tiers = fault::snapshot();
        kdc_decoder_free(d);
        CHECK(total > 0 && total <= kSweepCap);
        CHECK(tiers.new_tier > 0);  // the frame staging is the session's own C++
        for (size_t k = 1; k <= total; ++k) {
            stamp.at(k);
            kdc_decoder* f = driven_session(file, true);
            kdc_info info{};
            CHECK(kdc_decoder_info(f, &info) == KDC_INFO_READY);
            const kdc_output f1{1, 0, 0, 0};
            CHECK(kdc_decoder_configure(f, &f1) == KDC_INFO_READY);
            const size_t stride = static_cast<size_t>(info.width) * 4;
            std::vector<uint8_t> pixels(stride * static_cast<size_t>(info.height), 0x5a);
            const std::vector<uint8_t> intact(pixels);
            int32_t rows = -1;
            fault::arm(k);
            const kdc_status st = kdc_decoder_read(f, pixels.data(), pixels.size(), stride,
                                                   info.height, &rows);
            fault::disarm();
            CHECK(st == KDC_OUT_OF_MEMORY);   // the exact named transient verdict
            CHECK(rows == 0);                 // nothing delivered on the denial
            CHECK(pixels == intact);          // nothing written
            // The disarmed same-session retry re-arms (the facade's
            // terminal-status contract: a read repeats until the next
            // successful configure) and re-decodes the frame in place,
            // byte-identically to the unfaulted run.
            CHECK(kdc_decoder_configure(f, &f1) == KDC_INFO_READY);
            pixels.assign(pixels.size(), 0);
            int32_t rows2 = 0;
            CHECK(kdc_decoder_read(f, pixels.data(), pixels.size(), stride,
                                   info.height, &rows2) == KDC_FRAME_DONE);
            CHECK(rows2 == info.height);
            CHECK(pixels == reference);
            kdc_decoder_free(f);
        }
        std::printf("  apng frame read %s: k=1..%zu (new %zu, c %zu)\n", leaf(path), total,
                    tiers.new_tier, tiers.c_tier);
    }
}

/* The JPEG streaming settle under allocator denial (regime B): a session
 * whose streaming read was entered BEFORE end of stream must survive a
 * denial of settle_eof's stable copy — the settle is transient BY CONTRACT
 * (kodec.h: an allocation failure is not sticky): eof_ moves only AFTER
 * the copy succeeds, so the faulted read returns KDC_OUT_OF_MEMORY
 * (nothing written) and the very next read re-settles over the intact ring
 * and drains the COMPLETE frame, byte-identically to the unfaulted run.
 * An early eof_ would strand an empty stable buffer behind a settled
 * stream — a silent TRUNCATED. Fed byte-wise so the decode is genuinely
 * mid-flight at end of stream; the at-EOF read then renders every row
 * from the settled copy. */
KODEC_FAULT_PROBE static void streaming_settle_denial_is_transient(const char* path) {
    ProbeStamp stamp((std::string("streaming settle ") + leaf(path)).c_str());
    const std::vector<uint8_t> file = read_file(path);
    const Decode reference = decode_file(file);
    CHECK(reference.open == KDC_INFO_READY && reference.read == KDC_FRAME_DONE);
    const size_t stride = static_cast<size_t>(reference.info.width) * 4;
    const size_t size = stride * static_cast<size_t>(reference.info.height);
    const kdc_output base{0, 0, 0, 0};
    /* The regime-B session shape under test: byte-wise pushes, the regime
     * entered before end of stream with one read (the decode suspends
     * there — no entropy has arrived at READY), everything then pushed,
     * and the whole frame rendered at the end-of-stream read. */
    auto build = [&](kdc_info* info) {
        kdc_decoder* d = kdc_decoder_new();
        CHECK(d != nullptr);
        size_t offset = 0;
        bool ready = false;
        while (offset < file.size()) {
            CHECK(kdc_decoder_push(d, file.data() + offset, 1) == KDC_NEED_INPUT);
            ++offset;
            if (!ready && kdc_decoder_info(d, info) == KDC_INFO_READY) {
                ready = true;
                CHECK(kdc_decoder_configure(d, &base) == KDC_INFO_READY);
                uint8_t row[256] = {};
                int32_t rows = -1;
                CHECK(kdc_decoder_read(d, row, sizeof row, stride, 1, &rows) == KDC_NEED_INPUT);
                CHECK(rows == 0);
            }
        }
        kdc_decoder_eof(d);
        return d;
    };
    // Measurement pass: the allocation window of the at-EOF read.
    kdc_info minfo{};
    kdc_decoder* m = build(&minfo);
    CHECK(minfo.width == reference.info.width && minfo.height == reference.info.height);
    std::vector<uint8_t> mbuf(size, 0);
    fault::reset();
    int32_t mrows = 0;
    CHECK(kdc_decoder_read(m, mbuf.data(), mbuf.size(), stride,
                           reference.info.height, &mrows) == KDC_FRAME_DONE);
    CHECK(mrows == reference.info.height);
    CHECK(mbuf == reference.pixels);  // the settled copy really fed the decode
    const size_t total = fault::count();
    const fault::TierInfo tiers = fault::snapshot();
    kdc_decoder_free(m);
    CHECK(total > 0 && total <= kSweepCap);
    for (size_t k = 1; k <= total; ++k) {
        stamp.at(k);
        kdc_info info{};
        kdc_decoder* f = build(&info);
        std::vector<uint8_t> buf(size, 0x5a);
        const std::vector<uint8_t> intact(buf);
        fault::arm(k);
        int32_t rows = -1;  // the API defines *rows on every outcome
        const kdc_status st = kdc_decoder_read(f, buf.data(), buf.size(), stride,
                                               reference.info.height, &rows);
        fault::disarm();
        // The faulted read is the exact transient OOM (a new-tier k is the
        // stable copy itself; a C-tier k is libjpeg's own decode state,
        // mapped) with nothing written.
        CHECK(st == KDC_OUT_OF_MEMORY);
        CHECK(rows == 0);
        CHECK(buf == intact);
        // Transient: the next read re-settles (or re-parses) and drains
        // the complete frame byte-identically.
        rows = 0;
        CHECK(kdc_decoder_read(f, buf.data(), buf.size(), stride,
                               reference.info.height, &rows) == KDC_FRAME_DONE);
        CHECK(rows == reference.info.height);
        CHECK(buf == reference.pixels);
        kdc_decoder_free(f);
    }
    std::printf("  streaming settle %s: k=1..%zu (new %zu, c %zu)\n", leaf(path), total,
                tiers.new_tier, tiers.c_tier);
}

// ---------------------------------------------------------------------------
// Probe family — the four-component (CMYK/YCCK) decode under denial.
// ---------------------------------------------------------------------------

/* The streaming regime's FIRST read for a four-component JPEG: the decode
 * arm allocates the staging canvas, the CMYK scratch row (jpeg_stream's
 * Starting phase, before jpeg_start_decompress) and libjpeg's decode
 * pools. Contract: every denial is the transient KDC_OUT_OF_MEMORY with
 * nothing written — a scratch denial propagates bad_alloc before any
 * library state advances (the phase stays Starting), a staging denial
 * keeps decode_armed false, a libjpeg pool denial longjmps into the
 * wholesale decode_reset — and the same session's next read drains the
 * complete frame byte-identically to the unfaulted run. */
KODEC_FAULT_PROBE static void cmyk_streaming_read_denial_is_transient(const char* path) {
    ProbeStamp stamp((std::string("cmyk streaming read ") + leaf(path)).c_str());
    const std::vector<uint8_t> file = read_file(path);
    const Decode reference = decode_file(file);
    CHECK(reference.open == KDC_INFO_READY && reference.read == KDC_FRAME_DONE);
    const size_t stride = static_cast<size_t>(reference.info.width) * 4;
    const size_t size = stride * static_cast<size_t>(reference.info.height);
    const kdc_output base{0, 0, 0, 0};
    // Measurement pass: the window of the first (pre-EOF) read.
    kdc_decoder* m = driven_session(file, false);
    kdc_info info{};
    CHECK(kdc_decoder_info(m, &info) == KDC_INFO_READY);
    CHECK(kdc_decoder_configure(m, &base) == KDC_INFO_READY);
    std::vector<uint8_t> mbuf(size, 0);
    fault::reset();
    int32_t mrows = 0;
    CHECK(kdc_decoder_read(m, mbuf.data(), mbuf.size(), stride,
                           reference.info.height, &mrows) == KDC_FRAME_DONE);
    CHECK(mrows == reference.info.height);
    CHECK(mbuf == reference.pixels);
    const size_t total = fault::count();
    const fault::TierInfo tiers = fault::snapshot();
    kdc_decoder_free(m);
    CHECK(total > 0 && total <= kSweepCap);
    for (size_t k = 1; k <= total; ++k) {
        stamp.at(k);
        kdc_decoder* f = driven_session(file, false);
        CHECK(kdc_decoder_info(f, &info) == KDC_INFO_READY);
        CHECK(kdc_decoder_configure(f, &base) == KDC_INFO_READY);
        std::vector<uint8_t> buf(size, 0x5a);
        const std::vector<uint8_t> intact(buf);
        fault::arm(k);
        int32_t rows = -1;  // the API defines *rows on every outcome
        const kdc_status st = kdc_decoder_read(f, buf.data(), buf.size(), stride,
                                               reference.info.height, &rows);
        fault::disarm();
        // Exact for every k, both tiers: the adapter's own sites (staging,
        // scratch) throw bad_alloc; libjpeg's C-tier denials raise
        // JERR_OUT_OF_MEMORY mapped through the wholesale restart.
        CHECK(st == KDC_OUT_OF_MEMORY);
        CHECK(rows == 0);
        CHECK(buf == intact);
        // Transient: the next read drains the complete frame.
        rows = 0;
        CHECK(kdc_decoder_read(f, buf.data(), buf.size(), stride,
                               reference.info.height, &rows) == KDC_FRAME_DONE);
        CHECK(rows == reference.info.height);
        CHECK(buf == reference.pixels);
        kdc_decoder_free(f);
    }
    std::printf("  cmyk streaming read %s: k=1..%zu (new %zu, c %zu)\n", leaf(path), total,
                tiers.new_tier, tiers.c_tier);
}

// ---------------------------------------------------------------------------
// Probe family 5 — the end-of-stream open under allocator denial.
// ---------------------------------------------------------------------------

/* kodec::open's engine path at end of stream (the Decoder publication's
 * make_unique, libjpeg pools and save_markers alloc_large, the WebP demuxer):
 * a FAILED open is STICKY BY CONTRACT — every later call repeats the mapped
 * status until the decoder is freed — and a fresh session on the same input
 * decodes byte-identically. WebP also accepts KDC_CORRUPT: libwebp's demuxer
 * reports an allocation failure as a parse error (WEBP_DEMUX_PARSE_ERROR),
 * which the engine maps to InvalidInput — but only for a C-tier k: kodec's
 * own publication (the make_unique and its vectors) must give the exact
 * KDC_OUT_OF_MEMORY. */
KODEC_FAULT_PROBE static void eof_open_denial_is_sticky(const char* path, bool accept_corrupt) {
    ProbeStamp stamp((std::string("eof open ") + leaf(path)).c_str());
    const std::vector<uint8_t> file = read_file(path);
    const Decode reference = decode_file(file);
    CHECK(reference.open == KDC_INFO_READY && reference.read == KDC_FRAME_DONE);
    kdc_decoder* m = driven_session(file, true);
    kdc_info info{};
    fault::reset();
    CHECK(kdc_decoder_info(m, &info) == KDC_INFO_READY);
    const size_t total = fault::count();
    const fault::TierInfo tiers = fault::snapshot();
    kdc_decoder_free(m);
    CHECK(total > 0 && total <= kSweepCap);
    for (size_t k = 1; k <= total; ++k) {
        stamp.at(k);
        kdc_decoder* f = driven_session(file, true);
        fault::arm(k);
        const kdc_status st = kdc_decoder_info(f, &info);
        fault::disarm();
        const bool new_tier = tiers.tier[k - 1] == fault::NEW_TIER;
        if (new_tier) CHECK(st == KDC_OUT_OF_MEMORY);
        else CHECK(st == KDC_OUT_OF_MEMORY || (accept_corrupt && st == KDC_CORRUPT));
        // Stickiness pinned across info, configure and read: the same mapped
        // status until the decoder is freed (stuck state = contract, not bug).
        CHECK(kdc_decoder_info(f, &info) == st);
        const kdc_output base{0, 0, 0, 0};
        CHECK(kdc_decoder_configure(f, &base) == st);
        uint8_t scratch[16];
        int32_t rows = -1;
        CHECK(kdc_decoder_read(f, scratch, sizeof scratch, 16, 1, &rows) == st);
        kdc_decoder_free(f);
    }
    // Fresh session: the same input decodes byte-identically.
    const Decode fresh = decode_file(file);
    CHECK(fresh.open == KDC_INFO_READY && fresh.read == reference.read && fresh.pixels == reference.pixels);
    std::printf("  eof open %s: k=1..%zu (new %zu, c %zu)\n", leaf(path), total,
                tiers.new_tier, tiers.c_tier);
}

// ---------------------------------------------------------------------------
// Probe family 1 — read-path staging under allocator denial.
// ---------------------------------------------------------------------------

/* The one-pass read: the facade's staging temp (the PNG 6×2 canvas, the
 * JPEG/WebP equivalent) and, C tier only, the engines' own decode
 * allocations (libjpeg start_decompress buffers, the libwebp incremental
 * decoder). Contract (kodec.h): PNG/JPEG OOM writes NOTHING into the
 * caller's buffer; WebP OOM delivery is engine-dependent — the engine
 * exports its completed rows on VP8_STATUS_OUT_OF_MEMORY (valid bytes,
 * memory-safe) — so the caller checks *rows (never beyond height) and
 * re-delivery stays deterministic, like the other partial statuses. The C
 * engines' VP8-level denial may also surface as a generic bitstream error
 * (KDC_CORRUPT — a mapped failure, flagged in the report). New-tier k's
 * are held exact: kodec's own staging denial precedes any engine output —
 * OOM, *rows = 0, buffer untouched. The terminal read is re-armed by a
 * fresh configure, and the SAME session then decodes byte-identically to
 * the unfaulted run. */
KODEC_FAULT_PROBE static void read_staging_denial_writes_nothing(const char* path, bool engine_can_deliver) {
    ProbeStamp stamp((std::string("read staging ") + leaf(path)).c_str());
    const std::vector<uint8_t> file = read_file(path);
    const Decode reference = decode_file(file);
    CHECK(reference.open == KDC_INFO_READY && reference.read == KDC_FRAME_DONE);
    const size_t stride = static_cast<size_t>(reference.info.width) * 4;
    const size_t size = stride * static_cast<size_t>(reference.info.height);
    const kdc_output whole{0, 0, 0, 0};
    // Measure the read call on a configured session.
    kdc_decoder* m = driven_session(file, true);
    CHECK(kdc_decoder_configure(m, &whole) == KDC_INFO_READY);
    std::vector<uint8_t> mbuf(size, 0);
    fault::reset();
    int32_t mrows = 0;
    CHECK(kdc_decoder_read(m, mbuf.data(), mbuf.size(), stride, reference.info.height, &mrows) ==
          KDC_FRAME_DONE);
    const size_t total = fault::count();
    const fault::TierInfo tiers = fault::snapshot();
    kdc_decoder_free(m);
    CHECK(total > 0 && total <= kSweepCap);
    for (size_t k = 1; k <= total; ++k) {
        stamp.at(k);
        kdc_decoder* f = driven_session(file, true);
        CHECK(kdc_decoder_configure(f, &whole) == KDC_INFO_READY);
        std::vector<uint8_t> buf(size, 0x5a);
        const std::vector<uint8_t> intact(buf);
        const bool new_tier = tiers.tier[k - 1] == fault::NEW_TIER;
        fault::arm(k);
        int32_t rows = -1;  // the API must define *rows: this rows == 0 check is real
        const kdc_status st = kdc_decoder_read(f, buf.data(), buf.size(), stride,
                                               reference.info.height, &rows);
        fault::disarm();
        if (new_tier) {
            // kodec's own staging (the facade temp, the engines' vectors):
            // exact OOM, nothing written — the denial precedes any engine
            // output, whatever the engine's own delivery protocol.
            CHECK(st == KDC_OUT_OF_MEMORY);
            CHECK(rows == 0);
            CHECK(buf == intact);
        } else if (!engine_can_deliver) {
            // PNG/JPEG: the C engines map an internal denial to OOM (or a
            // degenerate data error) and deliver nothing.
            CHECK(st == KDC_OUT_OF_MEMORY || st == KDC_CORRUPT);
            CHECK(rows == 0);
            CHECK(buf == intact);  // nothing written, no stale byte
        } else {
            // WebP (kodec.h): OOM delivery is engine-dependent — the
            // completed engine rows may be delivered — and a VP8-level
            // denial maps to KDC_CORRUPT. Either way *rows is honest
            // (never beyond height) and the re-delivery below is
            // byte-identical.
            CHECK(st == KDC_OUT_OF_MEMORY || st == KDC_CORRUPT);
            CHECK(rows >= 0 && rows <= reference.info.height);
        }
        // Re-arm on the SAME session and recover byte-identically.
        CHECK(kdc_decoder_configure(f, &whole) == KDC_INFO_READY);
        buf.assign(buf.size(), 0);
        int32_t rows2 = 0;
        const kdc_status again = kdc_decoder_read(f, buf.data(), buf.size(), stride,
                                                  reference.info.height, &rows2);
        CHECK(again == reference.read && rows2 == reference.rows);
        CHECK(buf == reference.pixels);
        kdc_decoder_free(f);
    }
    std::printf("  read staging %s: k=1..%zu (new %zu, c %zu)\n", leaf(path), total,
                tiers.new_tier, tiers.c_tier);
}

/* The SCALED read (JPEG n/8, WebP use_scaling) and the REGION read
 * (output-space crop served from the scaled staging) under allocator
 * denial: same discipline as read_staging — kodec's own staging denial
 * (new tier) precedes any engine output and must give the exact
 * KDC_OUT_OF_MEMORY with nothing written; a C-tier k may degenerate to
 * the mapped statuses. Recovery: a fresh configure re-arms and the SAME
 * session decodes byte-identically to the unfaulted reference. */
KODEC_FAULT_PROBE static void scaled_and_region_read_denial_is_clean(const char* path) {
    const std::vector<uint8_t> file = read_file(path);
    // Reference A: the whole image (the scaled cell compares against it).
    const Decode reference = decode_file(file);
    CHECK(reference.open == KDC_INFO_READY && reference.read == KDC_FRAME_DONE);
    for (int variant = 0; variant < 2; ++variant) {
        const kdc_output request = variant == 0
            ? kdc_output{0, 3, 0, 0}                     // scaled: JPEG 1/2 → 3×1
            : kdc_output{0, 0, 0, 0, 1, 0, 2, 1};        // region: columns 1..2, output space
        const size_t out_w = variant == 0 ? 3 : 2;
        const size_t out_h = variant == 0 ? 1 : 1;
        ProbeStamp stamp(variant == 0 ? "scaled read" : "region read");
        const size_t stride = out_w * 4;
        const size_t size = stride * out_h;
        kdc_decoder* m = driven_session(file, true);
        CHECK(kdc_decoder_configure(m, &request) == KDC_INFO_READY);
        std::vector<uint8_t> mbuf(size, 0);
        fault::reset();
        int32_t mrows = 0;
        CHECK(kdc_decoder_read(m, mbuf.data(), mbuf.size(), stride, static_cast<int32_t>(out_h), &mrows) ==
              KDC_FRAME_DONE);
        const size_t total = fault::count();
        const fault::TierInfo tiers = fault::snapshot();
        kdc_decoder_free(m);
        CHECK(total > 0 && total <= kSweepCap);
        for (size_t k = 1; k <= total; ++k) {
            stamp.at(k);
            kdc_decoder* f = driven_session(file, true);
            CHECK(kdc_decoder_configure(f, &request) == KDC_INFO_READY);
            std::vector<uint8_t> buf(size, 0x5a);
            const std::vector<uint8_t> intact(buf);
            const bool new_tier = tiers.tier[k - 1] == fault::NEW_TIER;
            fault::arm(k);
            int32_t rows = -1;
            const kdc_status st = kdc_decoder_read(f, buf.data(), buf.size(), stride,
                                                   static_cast<int32_t>(out_h), &rows);
            fault::disarm();
            if (new_tier) {
                CHECK(st == KDC_OUT_OF_MEMORY);
                CHECK(rows == 0);
                CHECK(buf == intact);  // nothing written, no stale byte
            } else {
                CHECK(st == KDC_OUT_OF_MEMORY || st == KDC_CORRUPT);
                CHECK(rows == 0 || rows == static_cast<int32_t>(out_h));
            }
            // Re-arm on the SAME session and recover byte-identically.
            CHECK(kdc_decoder_configure(f, &request) == KDC_INFO_READY);
            buf.assign(buf.size(), 0);
            int32_t rows2 = 0;
            CHECK(kdc_decoder_read(f, buf.data(), buf.size(), stride,
                                   static_cast<int32_t>(out_h), &rows2) == KDC_FRAME_DONE);
            if (variant == 1) {
                // The region is a pure view of the whole-image read.
                CHECK(std::memcmp(buf.data(), reference.pixels.data() + 4, size) == 0);
            } else {
                CHECK(buf == mbuf);
            }
            kdc_decoder_free(f);
        }
        std::printf("  %s %s: k=1..%zu (new %zu, c %zu)\n", variant == 0 ? "scaled read" : "region read",
                    leaf(path), total, tiers.new_tier, tiers.c_tier);
    }
}

// ---------------------------------------------------------------------------
// Probe family 4 — the encode path (zlib, destination growth, publication).
// ---------------------------------------------------------------------------

/* Calibration: the vendored zlib's deflateInit2_ allocation signature —
 * deflate_state, window, prev, head, pending_buf, in this order (zlib
 * deflate.c:453, 479, 485, 490, 535). The window and prev allocations are
 * ZEROED by the vendored zlib BEFORE its NULL check — deflate.c:484
 * zmemzero right after the :479 ZALLOC ("avoid use of uninitialized
 * values", crbug.com/1137613), :489 the same after the :485 ZALLOC — so
 * denying exactly those two crashes the dependency instead of returning
 * Z_MEM_ERROR. The encode sweep denies everything EXCEPT those k's: the
 * deflate_state denial exercises encode_png's Z_MEM_ERROR mapping
 * (png_backend.cpp), and the skips are named at the sweep's print. The
 * calibration covers EVERY windowBits 8..15 (deduplicated: zlib itself
 * bumps 8 to 9), because libpng adjusts the windowBits it claims against
 * the data size (png_deflate_claim) — the sweeps here see the iCCP
 * deflate's windowBits 10 (the 488-byte profile, memLevel 8) and libpng's
 * IDAT deflate (windowBits 14 for the 12288-byte 64×64 image, memLevel 8),
 * and the sweep must stay crash-free across any such adjustment. */
static std::vector<std::pair<size_t, size_t>> deflate_window_prev_sizes() {
    std::vector<std::pair<size_t, size_t>> sizes;
    if (!fault::c_tier_active()) return sizes;  // sanitizer build: no C tier, nothing to skip
    for (int window_bits = 8; window_bits <= 15; ++window_bits) {
        fault::reset();
        z_stream z{};
        CHECK(deflateInit2(&z, Z_DEFAULT_COMPRESSION, Z_DEFLATED, window_bits, 8,
                           Z_DEFAULT_STRATEGY) == Z_OK);
        deflateEnd(&z);
        const fault::TierInfo t = fault::snapshot();
        CHECK(t.total == 5);  // state, window, prev, head, pending_buf
        if (t.total != 5) break;
        const std::pair<size_t, size_t> pair{t.size[1], t.size[2]};
        if (std::find(sizes.begin(), sizes.end(), pair) == sizes.end()) sizes.push_back(pair);
    }
    return sizes;
}

/* encode_png under allocator denial, over its FULL allocation sequence —
 * the C tier is ACTIVE here: the iCCP buffer and the result publication
 * (new tier), the vendored zlib's deflateInit2_ allocations, libpng's
 * write path (create structs, compression buffers, the destination
 * manager's growth reallocs — C tier). Every denial must map to the exact
 * OutOfMemory: new-tier bad_alloc, the deflate_state's Z_MEM_ERROR
 * (png_backend.cpp's deflateInit2 check), an in-deflate Z_MEM_ERROR, and
 * libpng's write-side denials (png_error over a "memory" message or a NULL
 * create — the write struct keeps libpng's default allocator). EXCEPT the
 * two calibrated vendored-crash allocations (window/prev, skipped and
 * named). Untagged and ICC-tagged alike; a retry on the same inputs
 * converges byte-identically. */
KODEC_FAULT_PROBE static void png_encode_allocation_matrix(const std::vector<uint8_t>& icc) {
    std::vector<std::pair<size_t, size_t>> window_prev;
    {
        ProbeStamp calibration("encode_png calibration");
        window_prev = deflate_window_prev_sizes();
    }
    const std::vector<uint8_t> pixels = noise_rgba(64, 64);
    const size_t stride = 256;
    const kodec::EncodeOptions options{90, 444, 0, 0, 6, 0, 75.0f};
    for (int variant = 0; variant < 2; ++variant) {
        ProbeStamp stamp(variant == 0 ? "encode_png untagged" : "encode_png icc");
        kodec::Metadata metadata{};
        metadata.width = 64;
        metadata.height = 64;
        metadata.format = 0;
        metadata.origin = 1;
        metadata.opaque = 1;
        metadata.color_kind = variant == 0 ? 0 : 2;  // untagged / ICC-tagged
        if (variant != 0) metadata.icc = icc;
        const kodec::EncodeResult reference =
            kodec::encode(0, metadata, pixels.data(), pixels.size(), stride, options);
        CHECK(reference.status == kodec::Status::Success);
        CHECK(!reference.bytes.empty());
        fault::reset();
        const kodec::EncodeResult m =
            kodec::encode(0, metadata, pixels.data(), pixels.size(), stride, options);
        const size_t total = fault::count();
        const fault::TierInfo tiers = fault::snapshot();
        CHECK(m.status == kodec::Status::Success && m.bytes == reference.bytes);
        CHECK(total > 0 && total <= kSweepCap);
        // Find the (window, prev) pairs in the measured sequence: each match
        // is a deflate cluster whose window/prev denial would crash the
        // vendored zlib (see the calibration). The match count is pinned —
        // libpng's IDAT cluster must appear in both variants, and the
        // tagged variant also carries its own iCCP cluster — so a drifted
        // zlib or libpng trips these CHECKs instead of crashing the sweep
        // below.
        std::vector<size_t> skipped;  // named-skip k's (1-based)
        size_t matches = 0;
        for (size_t i = 0; i + 1 < tiers.total; ++i) {
            for (const auto& pair : window_prev) {
                if (tiers.size[i] == pair.first && tiers.size[i + 1] == pair.second) {
                    skipped.push_back(i + 1);
                    skipped.push_back(i + 2);
                    ++matches;
                }
            }
        }
        // The pins hold only where the C tier exists (the sanitizer build
        // sweeps the new tier alone — no zlib allocations, nothing to skip).
        if (fault::c_tier_active()) CHECK(matches >= (variant == 0 ? 1u : 2u));
        for (size_t k = 1; k <= total; ++k) {
            if (std::find(skipped.begin(), skipped.end(), k) != skipped.end())
                continue;  // vendored-crash allocation — named at the print
            stamp.at(k);
            fault::arm(k);
            const kodec::EncodeResult r =
                kodec::encode(0, metadata, pixels.data(), pixels.size(), stride, options);
            fault::disarm();
            CHECK(r.status == kodec::Status::OutOfMemory);
            CHECK(r.bytes.empty());
            const kodec::EncodeResult retry =
                kodec::encode(0, metadata, pixels.data(), pixels.size(), stride, options);
            CHECK(retry.status == kodec::Status::Success && retry.bytes == reference.bytes);
        }
        std::printf("  encode_png(%s): k=1..%zu (new %zu, c %zu)", variant == 0 ? "untagged" : "icc",
                    total, tiers.new_tier, tiers.c_tier);
        if (!skipped.empty()) {
            std::printf("; skipped k={");
            for (size_t i = 0; i < skipped.size(); ++i) std::printf("%s%zu", i ? "," : "", skipped[i]);
            std::printf("} — vendored zlib deflate.c:484/:489 zmemzero before the NULL check");
        }
        std::printf("\n");
    }
}

/* encode_jpeg under allocator denial: libjpeg's compression pools and,
 * deliberately, the destination manager's growth — init_destination's first
 * 4096 block, then the doubling reallocs of empty_output_buffer. The
 * reference encode of 96×96 noise at quality 90 produces > 4096 bytes, so
 * destination_grow really runs. Every denial raises JERR_OUT_OF_MEMORY →
 * Status::OutOfMemory, the result stays empty, and the retry converges
 * byte-identically. */
KODEC_FAULT_PROBE static void jpeg_encode_destination_growth_matrix() {
    ProbeStamp stamp("encode_jpeg");
    const std::vector<uint8_t> pixels = noise_rgba(96, 96);
    const size_t stride = 96 * 4;
    kodec::Metadata metadata{};
    metadata.width = 96;
    metadata.height = 96;
    metadata.format = 1;
    metadata.origin = 1;
    metadata.opaque = 1;
    metadata.color_kind = 0;
    const kodec::EncodeOptions options{90, 444, 0, 0, 6, 0, 75.0f};
    const kodec::EncodeResult reference =
        kodec::encode(1, metadata, pixels.data(), pixels.size(), stride, options);
    CHECK(reference.status == kodec::Status::Success);
    CHECK(reference.bytes.size() > 4096);  // destination_grow really ran
    fault::reset();
    const kodec::EncodeResult m =
        kodec::encode(1, metadata, pixels.data(), pixels.size(), stride, options);
    const size_t total = fault::count();
    const fault::TierInfo tiers = fault::snapshot();
    CHECK(m.status == kodec::Status::Success && m.bytes == reference.bytes);
    CHECK(total > 0 && total <= kSweepCap);
    for (size_t k = 1; k <= total; ++k) {
        stamp.at(k);
        fault::arm(k);
        const kodec::EncodeResult r =
            kodec::encode(1, metadata, pixels.data(), pixels.size(), stride, options);
        fault::disarm();
        CHECK(r.status == kodec::Status::OutOfMemory);
        CHECK(r.bytes.empty());
        const kodec::EncodeResult retry =
            kodec::encode(1, metadata, pixels.data(), pixels.size(), stride, options);
        CHECK(retry.status == kodec::Status::Success && retry.bytes == reference.bytes);
    }
    std::printf("  encode_jpeg: k=1..%zu (new %zu, c %zu)\n", total, tiers.new_tier, tiers.c_tier);
}

// ---------------------------------------------------------------------------
// Probe family 6 — null guards / double close.
// ---------------------------------------------------------------------------

/* free(nullptr) twice, every entry point on a null decoder refuses with
 * KDC_INVALID_ARGUMENT, and a session freed mid-stream (bytes pushed, never
 * opened) tears down cleanly. Reuse of a DANGLING pointer is out of scope
 * (UB by the C contract); these are the internal null guards the dispatch
 * pins. */
KODEC_FAULT_PROBE static void guards_survive_without_state(const char* test_data) {
    ProbeStamp stamp("guards");
    kdc_decoder_free(nullptr);
    kdc_decoder_free(nullptr);
    const uint8_t bytes[4] = {0x89, 'P', 'N', 'G'};
    uint8_t buf[64] = {};
    size_t written = 0;
    kdc_info info{};
    kdc_frame frame{};
    kdc_planes planes{};
    int32_t width = 0, height = 0, rows = 0;
    const kdc_output output{};
    CHECK(kdc_decoder_push(nullptr, bytes, 4) == KDC_INVALID_ARGUMENT);
    kdc_decoder_eof(nullptr);
    CHECK(kdc_decoder_info(nullptr, &info) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_profile(nullptr, buf, sizeof buf, &written) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_frame(nullptr, 0, &frame) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_planes(nullptr, &planes) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_configure(nullptr, &output) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_output_size(nullptr, &width, &height) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_read(nullptr, buf, sizeof buf, 16, 1, &rows) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_read_planes(nullptr, buf, sizeof buf, buf, sizeof buf, buf, sizeof buf) ==
          KDC_INVALID_ARGUMENT);
    // Mid-stream teardown: half a file, no eof, straight to free.
    const std::vector<uint8_t> file = read_file((std::string(test_data) + "/images/png.rgba.png").c_str());
    kdc_decoder* d = kdc_decoder_new();
    CHECK(d != nullptr);
    CHECK(kdc_decoder_push(d, file.data(), file.size() / 2) == KDC_NEED_INPUT);
    kdc_decoder_free(d);
    std::printf("  guards: null decoder, double free(nullptr), mid-stream teardown\n");
}

// ---------------------------------------------------------------------------

/* The R2/K5c encoder sweep, TWO tiers per shape (fix round 1 — neither tier
 * alone covers the bar):
 *
 * Tier 1 — the dedicated per-site arm (K5c's precision): the session's OWN
 * allocation sites, renamed onto the shared fault core under
 * KODEC_FAULT_SITES — one named id per site (tests/fault_core.h) — denied
 * by name and occurrence ("exhausted from site k"), with the phase-exact
 * contract: a create-window k must answer NULL, a write-window k must make
 * THE WRITE refuse (a swallowed "accepted" would strand undelivered rows
 * behind a live session), a finish-window k must make the finish refuse.
 * Every armed k is a real denial at the named site; the global-order arm
 * this tier replaces counted whatever the harness itself allocated inside
 * the measured window (the reference drain's vector growth), so some k's
 * armed nothing of the session at all.
 *
 * Tier 2 — the library-internal/global arm (the pre-K5c sweep, restored):
 * the process-wide arm(k) over the whole lifecycle window denies EVERYTHING
 * from the k-th allocation on — kodec's sites AND the libraries' own
 * internals the named sites never see (libjpeg's jmemnobs pools, libwebp's
 * internals and mux), reachable only through the process malloc override.
 * Its bar is the R2 bar at outcome level: every k ends in NULL, the sticky
 * KDC_OUT_OF_MEMORY, or a truthful absorbed success (the armed failure sat
 * in a window the faulted path never re-enters); never a signal, never an
 * escaped exception, never KDC_INTERNAL or a data-error status. The
 * libjpeg-pool and libwebp-internal OOM mappings (the leaf's
 * JERR_OUT_OF_MEMORY classification, the VP8/import/mux error-code
 * mapping) and the B1 error-manager-before-create ordering are pinned
 * HERE, not in tier 1: denying kodec's own sites can never reach them.
 *
 * Both tiers end each faulted pass with an unfaulted retry converging
 * byte-identically to the reference bytes. The never-NULL allocator proof
 * ("the process surviving every k — under the armed leaf a failed
 * allocation png_errors into the leaf instead of returning NULL into
 * zlib's memset", deflate.c:479-489) lives in BOTH: tier 1 through the
 * session-allocator sites, tier 2 through the process malloc the vendored
 * zlib is reached by under the armed leaf. The partial deflate state a
 * mid-init denial used to orphan is released at the failure paths (the
 * iCCP stream in its allocator, libpng's IDAT stream at the landing pad
 * before the destroy), so the sweep leaves no deflate_state behind and
 * stays green under the LeakSanitizer audit.
 *
 * Knowingly partial, documented: no JPEG k lands in the finish phase for
 * these fixtures, in EITHER tier — jpeg_finish_compress flushes only the
 * bytes already in the grown destination buffer (term_destination records
 * the size), so tier 1 has no session site there, and tier 2 arms the
 * process-wide window but cannot deny an allocation that never happens:
 * the finish-JPEG leaf allocates nothing, no k reaches it, and a mutant
 * confined to that leaf's denial path survives both tiers. That is a
 * documented coverage gap, not a sweep failure; the JPEG leaf's
 * JERR_OUT_OF_MEMORY classification is pinned (tier 2, outcome-level)
 * for every denial that does land. */
namespace {
uint8_t scratch_buf[64];
uint8_t* buf_scratch() { return scratch_buf; }
size_t buf_scratch_size() { return sizeof scratch_buf; }
size_t& scratch_written() { static size_t w = 0; return w; }
struct SweepShape {
    const char* label;
    int32_t format;
    const uint8_t* profile;
    size_t profile_size;
    std::vector<int32_t> options;
    int32_t option_count;
};
}

/* One full encode lifecycle over the shape: new → write → finish → the
 * pull loop → free. Unfaulted, the drained bytes ARE the shape's oracle
 * (drained into `out`, untouched when out is null). Returns the last pull
 * status (FRAME_DONE on a complete encode). */
KODEC_FAULT_PROBE static kdc_status run_encode_lifecycle(const SweepShape& shape,
                                                         const std::vector<uint8_t>& pixels,
                                                         size_t stride, std::vector<uint8_t>* out) {
    kdc_status last_seen = KDC_INTERNAL;
    kdc_encoder* e = kdc_encoder_new(shape.format, 64, 64, 1, shape.profile,
                                     shape.profile_size, shape.options.data(),
                                     shape.option_count);
    CHECK(e != nullptr);
    if (e) {
        CHECK(kdc_encoder_write(e, pixels.data(), pixels.size(), stride, 64) == KDC_INFO_READY);
        last_seen = kdc_encoder_finish(e);
        CHECK(last_seen == KDC_FRAME_DONE);
        if (last_seen == KDC_FRAME_DONE) {
            uint8_t buf[4096];
            size_t written = 0;
            while ((last_seen = kdc_encoder_read(e, buf, sizeof buf, &written)) == KDC_INFO_READY) {
                if (out) out->insert(out->end(), buf, buf + written);
            }
            CHECK(last_seen == KDC_FRAME_DONE);
        }
        kdc_encoder_free(e);
    }
    return last_seen;
}

/* One full encode lifecycle over the shape, with per-site counts snapshotted
 * after each phase (create = kdc_encoder_new, write = the row push, finish =
 * finish + the pull loop). The phase split is the sweep's bite: an armed k
 * inside a phase's window must fail exactly that call's contract (create →
 * NULL, write → the write refuses, finish → the finish refuses), so a
 * swallowed denial cannot hide behind a later refusal of another call. */
KODEC_FAULT_PROBE static void sweep_phase_counts(const SweepShape& shape,
                                                 const std::vector<uint8_t>& pixels,
                                                 size_t stride,
                                                 std::vector<uint8_t>* reference,
                                                 size_t counts[fault::kSiteCount_][3]) {
    CHECK(run_encode_lifecycle(shape, pixels, stride, reference) == KDC_FRAME_DONE);
    CHECK(!reference->empty());
    fault::sites_reset();
    kdc_encoder* e = kdc_encoder_new(shape.format, 64, 64, 1, shape.profile,
                                     shape.profile_size, shape.options.data(),
                                     shape.option_count);
    CHECK(e != nullptr);
    for (int site = 0; site < fault::kSiteCount_; ++site)
        counts[site][0] = fault::site_count(site);
    CHECK(kdc_encoder_write(e, pixels.data(), pixels.size(), stride, 64) == KDC_INFO_READY);
    for (int site = 0; site < fault::kSiteCount_; ++site)
        counts[site][1] = fault::site_count(site);
    CHECK(kdc_encoder_finish(e) == KDC_FRAME_DONE);
    uint8_t buf[4096];
    size_t written = 0;
    while (kdc_encoder_read(e, buf, sizeof buf, &written) == KDC_INFO_READY) {}
    kdc_encoder_free(e);
    size_t total = 0;
    for (int site = 0; site < fault::kSiteCount_; ++site) {
        counts[site][2] = fault::site_count(site);
        CHECK(counts[site][2] <= kSweepCap);
        total += counts[site][2];
    }
    CHECK(total > 0);  // every shape allocates through its own sites
}

KODEC_FAULT_PROBE static void sweep_one_shape(const SweepShape& shape,
                                              const std::vector<uint8_t>& pixels,
                                              size_t stride) {
    std::vector<uint8_t> reference;
    size_t counts[fault::kSiteCount_][3];  // [site] = {create, write, finish+cumulative}
    sweep_phase_counts(shape, pixels, stride, &reference, counts);
    int null_paths = 0, write_paths = 0, finish_paths = 0;
    for (int site = 0; site < fault::kSiteCount_; ++site) {
        const size_t in_create = counts[site][0];
        const size_t through_write = counts[site][1];
        const size_t through_finish = counts[site][2];
        const size_t total = through_finish;
        if (total == 0) continue;  // a shape that never reaches the site
        char stamp_name[128];
        std::snprintf(stamp_name, sizeof stamp_name, "enc sweep %s site=%s",
                      shape.label, fault::site_name(site));
        ProbeStamp stamp(stamp_name);
        for (size_t k = 1; k <= total; ++k) {
            stamp.at(k);
            // The phase the k-th occurrence belongs to (cumulative counts).
            const int phase = k <= in_create ? 0 : (k <= through_write ? 1 : 2);
            fault::site_arm(site, k);
            kdc_encoder* e = kdc_encoder_new(shape.format, 64, 64, 1, shape.profile,
                                             shape.profile_size, shape.options.data(),
                                             shape.option_count);
            kdc_status outcome;
            if (phase == 0) {
                // A create-window denial: the session itself could not be
                // built (the create path answers NULL — never a contract
                // refusal), write never runs.
                CHECK(e == nullptr);
                ++null_paths;
                outcome = KDC_OUT_OF_MEMORY;
            } else {
                CHECK(e != nullptr);
                kdc_status st = kdc_encoder_write(e, pixels.data(), pixels.size(), stride, 64);
                if (phase == 1) {
                    // A write-window denial: the row push itself must refuse
                    // — the armed leaf converts the site's failure into the
                    // exact transient verdict (a swallowed "accepted" would
                    // strand undelivered rows behind a live session).
                    CHECK(st == KDC_OUT_OF_MEMORY);
                    ++write_paths;
                } else {
                    // A finish-window denial: the rows staged fine, the
                    // flush/encode must refuse.
                    CHECK(st == KDC_INFO_READY);
                    ++finish_paths;
                    st = kdc_encoder_finish(e);
                    CHECK(st == KDC_OUT_OF_MEMORY);
                }
                // Sticky: the repeats answer the same status.
                CHECK(kdc_encoder_write(e, pixels.data(), pixels.size(), stride, 1) == KDC_OUT_OF_MEMORY ||
                      kdc_encoder_finish(e) == KDC_OUT_OF_MEMORY);
                CHECK(kdc_encoder_read(e, buf_scratch(), buf_scratch_size(), &scratch_written()) ==
                      KDC_OUT_OF_MEMORY);
                outcome = st;
                kdc_encoder_free(e);
            }
            // Never a data-error/argument status from pure exhaustion, never a
            // signal (the process surviving this k is the proof), never an
            // escaped exception, never KDC_INTERNAL.
            CHECK(outcome == KDC_OUT_OF_MEMORY);
            fault::site_disarm();
            // The unfaulted retry on the same inputs converges byte-identically.
            std::vector<uint8_t> retry;
            CHECK(run_encode_lifecycle(shape, pixels, stride, &retry) == KDC_FRAME_DONE);
            CHECK(retry == reference);
        }
        std::printf("  encoder sweep (%s) site=%s: k=1..%zu (create %zu, write %zu, finish %zu)\n",
                    shape.label, fault::site_name(site), total, in_create,
                    through_write - in_create, through_finish - through_write);
    }
    std::printf("  encoder sweep (%s): NULL %d, write-refused %d, finish-refused %d — every k a real denial\n",
                shape.label, null_paths, write_paths, finish_paths);

    // Tier 2 — the library-internal/global arm (the pre-K5c sweep, the
    // second pass of the fix-round-1 two-tier design): the process-wide
    // exhausted-from-k arm over the whole lifecycle window. Its extra reach
    // over tier 1 is exactly the libraries' own internals (libjpeg's
    // jmemnobs pools, libwebp's internals and mux) plus kodec's sites in
    // combined-denial patterns; its bar is outcome-level (see the header
    // block) because a global k may sit in a window the faulted path never
    // re-enters — that absorbed outcome is truthful, not blindness.
    fault::reset();
    kdc_status seen = KDC_INTERNAL;
    std::vector<uint8_t> global_reference;
    {
        kdc_encoder* e = kdc_encoder_new(shape.format, 64, 64, 1, shape.profile,
                                         shape.profile_size, shape.options.data(),
                                         shape.option_count);
        CHECK(e != nullptr);
        CHECK(kdc_encoder_write(e, pixels.data(), pixels.size(), stride, 64) == KDC_INFO_READY);
        seen = kdc_encoder_finish(e);
        CHECK(seen == KDC_FRAME_DONE);
        uint8_t buf[4096];
        size_t written = 0;
        while ((seen = kdc_encoder_read(e, buf, sizeof buf, &written)) == KDC_INFO_READY)
            global_reference.insert(global_reference.end(), buf, buf + written);
        CHECK(seen == KDC_FRAME_DONE);
        kdc_encoder_free(e);
    }
    const size_t global_total = fault::count();
    CHECK(global_total > 0 && global_total <= kSweepCap);
    char tier2_label[128];
    std::snprintf(tier2_label, sizeof tier2_label, "enc sweep %s tier=global", shape.label);
    ProbeStamp tier2_stamp(tier2_label);
    int g_oom_paths = 0, g_null_paths = 0, g_absorbed_paths = 0;
    for (size_t k = 1; k <= global_total; ++k) {
        tier2_stamp.at(k);
        fault::arm(k);
        kdc_encoder* e = kdc_encoder_new(shape.format, 64, 64, 1, shape.profile,
                                         shape.profile_size, shape.options.data(),
                                         shape.option_count);
        kdc_status outcome;
        if (e == nullptr) {
            outcome = KDC_OUT_OF_MEMORY; // the session itself could not be built
            ++g_null_paths;
        } else {
            kdc_status st = kdc_encoder_write(e, pixels.data(), pixels.size(), stride, 64);
            if (st != KDC_OUT_OF_MEMORY) st = kdc_encoder_finish(e);
            if (st == KDC_OUT_OF_MEMORY) {
                ++g_oom_paths;
                // Sticky: the repeats answer the same status.
                CHECK(kdc_encoder_write(e, pixels.data(), pixels.size(), stride, 1) == KDC_OUT_OF_MEMORY ||
                      kdc_encoder_finish(e) == KDC_OUT_OF_MEMORY);
                CHECK(kdc_encoder_read(e, buf_scratch(), buf_scratch_size(), &scratch_written()) ==
                      KDC_OUT_OF_MEMORY);
            } else {
                // The armed failure sat beyond this session's window: the
                // encode completed truthfully. Safe either way — the bar is
                // "never a signal, never an escaped exception, never
                // KDC_INTERNAL".
                ++g_absorbed_paths;
                CHECK(st == KDC_FRAME_DONE || st == KDC_INFO_READY);
            }
            outcome = st;
            kdc_encoder_free(e);
        }
        // Never a data-error/argument status from pure exhaustion, never a
        // signal (the process surviving this k is the proof), never an
        // escaped exception, never KDC_INTERNAL.
        CHECK(outcome == KDC_OUT_OF_MEMORY || outcome == KDC_FRAME_DONE || outcome == KDC_INFO_READY);
        fault::disarm();
        // The unfaulted retry on the same inputs converges byte-identically.
        std::vector<uint8_t> retry;
        CHECK(run_encode_lifecycle(shape, pixels, stride, &retry) == KDC_FRAME_DONE);
        CHECK(retry == global_reference);
    }
    std::printf("  encoder sweep (%s) tier=global: k=1..%zu — NULL %d, sticky-OOM %d, absorbed %d\n",
                shape.label, global_total, g_null_paths, g_oom_paths, g_absorbed_paths);
}

KODEC_FAULT_PROBE static void encoder_session_oom_sweep(const std::vector<uint8_t>& icc) {
    const std::vector<uint8_t> pixels = noise_rgba(64, 64);
    const size_t stride = 256;
    const uint8_t one = 1;
    const std::vector<SweepShape> shapes = {
        {"png-untagged", KDC_FORMAT_PNG, nullptr, 0, {6, 5}, 2},
        {"png-icc", KDC_FORMAT_PNG, icc.data(), icc.size(), {6, 5}, 2},
        {"png-srgb-marker", KDC_FORMAT_PNG, &one, 0, {6, 5}, 2},
        {"jpeg-untagged", KDC_FORMAT_JPEG, nullptr, 0, {90, 2, 0, 0}, 4},
        {"jpeg-icc", KDC_FORMAT_JPEG, icc.data(), icc.size(), {90, 0, 0, 0}, 4},
        {"jpeg-progressive", KDC_FORMAT_JPEG, nullptr, 0, {90, 2, 1, 0}, 4},
        {"jpeg-410", KDC_FORMAT_JPEG, nullptr, 0, {90, 5, 0, 0}, 4},
        {"webp-lossy", KDC_FORMAT_WEBP, nullptr, 0, {0, 80}, 2},
        {"webp-lossless", KDC_FORMAT_WEBP, nullptr, 0, {1, 80}, 2},
        {"webp-icc", KDC_FORMAT_WEBP, icc.data(), icc.size(), {0, 80}, 2},
    };
    for (const SweepShape& shape : shapes) sweep_one_shape(shape, pixels, stride);
}

int main(int argc, char** argv) {
    if (argc != 2) {
        std::fprintf(stderr, "usage: fault_injection_test <test-data>\n");
        return 2;
    }
    const char* test_data = argv[1];
    std::printf("fault_injection: malloc tier %s\n",
                fault::c_tier_active() ? "on (new + libc allocators)" : "off (sanitizer build: new tier only)");
    // Determinism sanity: two unfaulted runs converge byte-identically.
    {
        ProbeStamp stamp("determinism");
        const std::vector<uint8_t> file = read_file((std::string(test_data) + "/images/png.rgba.png").c_str());
        const Decode a = decode_file(file);
        const Decode b = decode_file(file);
        CHECK(a.open == KDC_INFO_READY && b.open == KDC_INFO_READY);
        CHECK(a.pixels == b.pixels && a.rows == b.rows);
    }
    session_creation_survives_allocator_denial();
    for (const char* name : {"images/png.rgba.png", "images/jpeg.rgb.jpeg"})
        push_denial_keeps_input_consistent((std::string(test_data) + "/" + name).c_str());
    for (const char* name : {"images/jpeg.rgb.jpeg", "images/jpeg.icc.split.jpeg"})
        jpeg_header_stream_denial_is_transient((std::string(test_data) + "/" + name).c_str());
    for (const char* name : {"images/png.rgba.png", "images/png.icc.png", "images/png.interlaced.png"})
        png_stream_denial_is_transient((std::string(test_data) + "/" + name).c_str());
    for (const char* name : {"images/png.anim.two.png", "images/png.anim.truncated.png"})
        png_stream_denial_is_transient((std::string(test_data) + "/" + name).c_str());
    sampled_read_denial_is_transient((std::string(test_data) + "/row-skip/tall-base.png").c_str(), 3);
    sampled_read_denial_is_transient((std::string(test_data) + "/row-skip/tall-base.png").c_str(), 4);
    // The task-2 allocations: the Adam7 partial-pass buffer swaps the
    // reduced staging for outH full-width rows and adds the kept-source
    // table; the APNG frame read (sampled) adds the rect-row scratch.
    // Each denial must surface the exact transient verdict and recover
    // byte-identically.
    sampled_read_denial_is_transient((std::string(test_data) + "/row-skip/adam7-base.png").c_str(), 3);
    sampled_read_denial_is_transient((std::string(test_data) + "/row-skip/apng-base.png").c_str(), 2, 1);
    apng_frame_read_denial_is_transient((std::string(test_data) + "/images/png.anim.two.png").c_str());
    for (const char* name : {"images/jpeg.rgb.jpeg", "images/jpeg.progressive.jpeg",
                             "images/jpeg.cmyk.adobe0.jpeg"})
        streaming_settle_denial_is_transient((std::string(test_data) + "/" + name).c_str());
    eof_open_denial_is_sticky((std::string(test_data) + "/images/webp.lossy.webp").c_str(), true);
    eof_open_denial_is_sticky((std::string(test_data) + "/images/jpeg.rgb.jpeg").c_str(), false);
    eof_open_denial_is_sticky((std::string(test_data) + "/images/jpeg.progressive.jpeg").c_str(), false);
    read_staging_denial_writes_nothing((std::string(test_data) + "/images/png.rgba.png").c_str(), false);
    read_staging_denial_writes_nothing((std::string(test_data) + "/images/jpeg.rgb.jpeg").c_str(), false);
    read_staging_denial_writes_nothing((std::string(test_data) + "/images/jpeg.progressive.jpeg").c_str(), false);
    // The four-component decode's own allocations (the engine scratch row
    // between the leaves, the streaming adapter's) under the same sweeps.
    read_staging_denial_writes_nothing((std::string(test_data) + "/images/jpeg.cmyk.adobe0.jpeg").c_str(), false);
    read_staging_denial_writes_nothing((std::string(test_data) + "/images/jpeg.cmyk.ycck.jpeg").c_str(), false);
    cmyk_streaming_read_denial_is_transient((std::string(test_data) + "/images/jpeg.cmyk.adobe0.jpeg").c_str());
    cmyk_streaming_read_denial_is_transient((std::string(test_data) + "/images/jpeg.cmyk.ycck.jpeg").c_str());
    read_staging_denial_writes_nothing((std::string(test_data) + "/images/webp.lossy.webp").c_str(), true);
    scaled_and_region_read_denial_is_clean((std::string(test_data) + "/images/jpeg.rgb.jpeg").c_str());
    {
        ProbeStamp stamp("icc_from_png");
        png_encode_allocation_matrix(icc_from_png(test_data));
    }
    encoder_session_oom_sweep(icc_from_png(test_data));

    jpeg_encode_destination_growth_matrix();
    guards_survive_without_state(test_data);
    if (failures) std::printf("fault_injection: %d failure(s)\n", failures);
    else std::printf("fault_injection: OK\n");
    return failures ? 1 : 0;
}
