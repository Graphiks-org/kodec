/* The ICC compiler's lcms2 oracle (task K4, the owned ICC profile compiler).
 *
 * TEST-ONLY: littleCMS2 never enters kodec/kodec_fault — it is linked into
 * this test binary alone, so the export allowlist, the publication gates and
 * the runtime POM attribution never see it.
 *
 * The golden profile files are the JVM suite's product (IccProfileTest writes
 * test-data/icc-golden/{srgb,display-p3,adobe-rgb}.icc from
 * IccProfile.srgb / displayP3 / adobeRgb and pins them byte-for-byte against
 * the compiler, and test-data/inventory.sha256 pins the files themselves).
 * This test closes the loop with an independent C++ implementation of the
 * Bradford-adapted gamut math and the tone responses: each golden file must
 *   1. open through cmsOpenProfileFromMem as a valid profile,
 *   2. carry the nine expected tags,
 *   3. describe itself correctly (the 'desc' text through lcms2's reader),
 *   4. hold rXYZ/gXYZ/bXYZ/wtpt equal to the independently computed values,
 *   5. carry a structurally sound TRC — the declared payload size and
 *      function type must match the ICC parametric type's parameter count
 *      (type 4 = seven parameters / 40 bytes; type 0 = one / 16 bytes),
 *   6. transform the three primaries, white AND a known grey from RGB to
 *      the PCS at ±0.001 (the grey exercises the curve's interior, not just
 *      the endpoints),
 *   7. fail to pass this gate unchanged if a TRC parameter is mutated: the
 *      copy's transform output must move, or the curves are not guarded.
 */

#include "lcms2.h"
#include "test_read_file.h"

#include <cmath>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

static int failures = 0;
#define CHECK(cond) do { if (!(cond)) { std::fprintf(stderr, "%s:%d CHECK(%s)\n", __FILE__, __LINE__, #cond); ++failures; } } while (0)

namespace {

/* ── the independent colour math (3×3, row-major) ──────────────────────────── */

struct Vec3 { double v[3]; };
struct Mat3 { double m[9]; };

Vec3 mul(const Mat3& m, const Vec3& r) {
    return {{m.m[0] * r.v[0] + m.m[1] * r.v[1] + m.m[2] * r.v[2],
             m.m[3] * r.v[0] + m.m[4] * r.v[1] + m.m[5] * r.v[2],
             m.m[6] * r.v[0] + m.m[7] * r.v[1] + m.m[8] * r.v[2]}};
}

Mat3 mul(const Mat3& a, const Mat3& b) {
    Mat3 out;
    for (int row = 0; row < 3; ++row) {
        for (int col = 0; col < 3; ++col) {
            out.m[row * 3 + col] = a.m[row * 3] * b.m[col] +
                                   a.m[row * 3 + 1] * b.m[3 + col] +
                                   a.m[row * 3 + 2] * b.m[6 + col];
        }
    }
    return out;
}

/* Closed-form inverse (adjugate / determinant); a singular matrix must be
 * unreachable for the pinned spaces, and the caller CHECKs the determinant. */
Mat3 inverse(const Mat3& m, bool* ok) {
    const double a = m.m[0], b = m.m[1], c = m.m[2];
    const double d = m.m[3], e = m.m[4], f = m.m[5];
    const double g = m.m[6], h = m.m[7], i = m.m[8];
    const double c11 = e * i - f * h, c12 = -(d * i - f * g), c13 = d * h - e * g;
    const double c21 = -(b * i - c * h), c22 = a * i - c * g, c23 = -(a * h - b * g);
    const double c31 = b * f - c * e, c32 = -(a * f - c * d), c33 = a * e - b * d;
    const double det = a * c11 + b * c12 + c * c13;
    if (ok != nullptr) *ok = det != 0.0;
    const double scale = 1.0 / det;
    return Mat3{{c11 * scale, c21 * scale, c31 * scale,
                 c12 * scale, c22 * scale, c32 * scale,
                 c13 * scale, c23 * scale, c33 * scale}};
}

/* The Bradford cone response (R. Lam 1991 — the published chromatic
 * adaptation matrix the ICC recommendations carry). */
Mat3 bradfordCone() {
    return Mat3{{0.8951, 0.2664, -0.1614,
                 -0.7502, 1.7135, 0.0367,
                 0.0389, -0.0685, 1.0296}};
}

/* The D50 PCS illuminant (the ICC canonical doubles). */
Vec3 d50Xyz() { return {{0.9642, 1.0, 0.8249}}; }

Vec3 xyToXyz(double x, double y) { return {{x / y, 1.0, (1.0 - x - y) / y}}; }

Mat3 bradfordToD50(const Vec3& sourceWhiteXyz) {
    const Mat3 cone = bradfordCone();
    bool ok = false;
    const Mat3 coneInverse = inverse(cone, &ok); /* the cone matrix is regular */
    const Vec3 source = mul(cone, sourceWhiteXyz);
    const Vec3 target = mul(cone, d50Xyz());
    Mat3 scale;
    for (int i = 0; i < 3; ++i) {
        for (int j = 0; j < 3; ++j) scale.m[i * 3 + j] = i == j ? target.v[i] / source.v[i] : 0.0;
    }
    return mul(coneInverse, mul(scale, cone));
}

/* The three gamut-matrix columns (rXYZ, gXYZ, bXYZ) for a space: adapted,
 * then scaled so the matrix maps RGB white onto the adapted white exactly. */
std::vector<Vec3> expectedColumns(double redX, double redY, double greenX, double greenY,
                                  double blueX, double blueY, double whiteX, double whiteY) {
    const Vec3 whiteXyz = xyToXyz(whiteX, whiteY);
    const Mat3 adaptation = bradfordToD50(whiteXyz);
    const std::vector<Vec3> primaries = {
        mul(adaptation, xyToXyz(redX, redY)),
        mul(adaptation, xyToXyz(greenX, greenY)),
        mul(adaptation, xyToXyz(blueX, blueY)),
    };
    const Vec3 white = mul(adaptation, whiteXyz);
    bool ok = false;
    /* The matrix with the primaries as columns. */
    Mat3 matrix;
    for (int i = 0; i < 3; ++i) {
        for (int k = 0; k < 3; ++k) matrix.m[i * 3 + k] = primaries[k].v[i];
    }
    const Mat3 matrixInverse = inverse(matrix, &ok);
    if (!ok) { CHECK(!"singular gamut matrix"); return primaries; }
    const Vec3 scales = mul(matrixInverse, white);
    std::vector<Vec3> out;
    for (int k = 0; k < 3; ++k) {
        out.push_back(Vec3{{scales.v[k] * primaries[k].v[0],
                            scales.v[k] * primaries[k].v[1],
                            scales.v[k] * primaries[k].v[2]}});
    }
    return out;
}

/* The two tone responses the constants pin, evaluated independently: the
 * standard piecewise sRGB decode, and Adobe RGB 98's exact 563/256 gamma. */
double toneResponse(double x, bool piecewise) {
    if (piecewise) {
        const double g = 2.4, a = 1.0 / 1.055, b = 0.055 / 1.055, c = 1.0 / 12.92, d = 0.04045;
        return x >= d ? std::pow(a * x + b, g) : c * x;
    }
    return std::pow(x, 563.0 / 256.0);
}

/* ── ICC byte readers ──────────────────────────────────────────────────────── */

uint32_t readU32(const std::vector<uint8_t>& bytes, size_t offset) {
    return (uint32_t(bytes[offset]) << 24) | (uint32_t(bytes[offset + 1]) << 16) |
           (uint32_t(bytes[offset + 2]) << 8) | uint32_t(bytes[offset + 3]);
}

std::string readSignature(const std::vector<uint8_t>& bytes, size_t offset) {
    return std::string(reinterpret_cast<const char*>(bytes.data()) + offset, 4);
}

size_t tagEntry(const std::vector<uint8_t>& bytes, const char* signature) {
    const uint32_t count = readU32(bytes, 128);
    for (uint32_t i = 0; i < count; ++i) {
        const size_t base = 132 + 12 * i;
        if (readSignature(bytes, base) == signature) return base;
    }
    return 0;
}

size_t tagOffset(const std::vector<uint8_t>& bytes, const char* signature) {
    const size_t base = tagEntry(bytes, signature);
    return base == 0 ? 0 : readU32(bytes, base + 4);
}

uint32_t tagSize(const std::vector<uint8_t>& bytes, const char* signature) {
    const size_t base = tagEntry(bytes, signature);
    return base == 0 ? 0 : readU32(bytes, base + 8);
}

bool closeTo(double actual, double expected, double tolerance) {
    return std::fabs(actual - expected) <= tolerance;
}

/* ── the per-profile gate ──────────────────────────────────────────────────── */

void checkProfile(const std::string& name, const std::vector<uint8_t>& bytes, bool piecewise,
                  double redX, double redY, double greenX, double greenY,
                  double blueX, double blueY, double whiteX, double whiteY) {
    std::fprintf(stderr, "icc_lcms: %s (%zu bytes)\n", name.c_str(), bytes.size());
    CHECK(bytes.size() >= 132);
    CHECK(readU32(bytes, 0) == bytes.size());
    CHECK(readSignature(bytes, 36) == "acsp");
    CHECK((bytes[8] >> 0) == 0x02); /* version major 2 */
    CHECK(readSignature(bytes, 12) == "mntr");
    CHECK(readSignature(bytes, 16) == "RGB ");
    CHECK(readSignature(bytes, 20) == "XYZ ");

    /* The tag table: nine tags, alphabetical. */
    const uint32_t count = readU32(bytes, 128);
    CHECK(count == 9);
    const char* expected[9] = {"bTRC", "bXYZ", "cprt", "desc", "gTRC", "gXYZ", "rTRC", "rXYZ", "wtpt"};
    bool layoutOk = count == 9;
    for (uint32_t i = 0; layoutOk && i < count; ++i) {
        layoutOk = readSignature(bytes, 132 + 12 * i) == expected[i];
    }
    CHECK(layoutOk);

    /* 5: the TRC structure — the declared payload size must match the
     * function type's parameter count (type 4 = 7 parameters = 40 bytes;
     * type 0 = 1 parameter = 16 bytes). A short tag makes a strict reader
     * (ColorSync, skcms) reject the profile even when lcms2 reads on. */
    {
        const size_t trcOffset = tagOffset(bytes, "rTRC");
        const uint32_t functype = readU32(bytes, trcOffset + 8) >> 16;
        if (piecewise) {
            CHECK(readSignature(bytes, trcOffset) == "para");
            CHECK(tagSize(bytes, "rTRC") == 40);
            CHECK(functype == 4);
            CHECK(readU32(bytes, trcOffset + 12) == 0x00026666); /* g = 2.4 */
            CHECK(readU32(bytes, trcOffset + 36) == 0);          /* f = 0, the seventh word */
        } else {
            CHECK(readSignature(bytes, trcOffset) == "para");
            CHECK(tagSize(bytes, "rTRC") == 16);
            CHECK(functype == 0);
            CHECK(readU32(bytes, trcOffset + 12) == 0x00023300); /* g = 563/256 */
        }
        CHECK(tagSize(bytes, "gTRC") == tagSize(bytes, "rTRC"));
        CHECK(tagSize(bytes, "bTRC") == tagSize(bytes, "rTRC"));
        CHECK(tagOffset(bytes, "gTRC") == trcOffset); /* the shared TRC blob */
        CHECK(tagOffset(bytes, "bTRC") == trcOffset);
    }

    /* 1/3: open through lcms2 and read the description back. */
    cmsHPROFILE profile = cmsOpenProfileFromMem(bytes.data(), uint32_t(bytes.size()));
    CHECK(profile != nullptr);
    if (profile == nullptr) return;
    CHECK(cmsGetTagCount(profile) == 9);
    char description[64];
    CHECK(cmsGetProfileInfoASCII(profile, cmsInfoDescription, "en", "US", description, sizeof description) > 0);
    CHECK(std::strcmp(description, "kodec RGB") == 0);
    char copyright[64];
    CHECK(cmsGetProfileInfoASCII(profile, cmsInfoCopyright, "en", "US", copyright, sizeof copyright) > 0);
    CHECK(std::strcmp(copyright, "kodec contributors") == 0);

    /* 4: the colorants, as lcms2 parsed them, against the independent math. */
    const std::vector<Vec3> columns = expectedColumns(redX, redY, greenX, greenY, blueX, blueY, whiteX, whiteY);
    const Vec3 white = d50Xyz(); /* Bradford maps any source white onto D50 exactly */
    struct TagCheck { cmsTagSignature tag; const Vec3& expected; };
    const TagCheck colorantChecks[] = {
        {cmsSigRedColorantTag, columns[0]},
        {cmsSigGreenColorantTag, columns[1]},
        {cmsSigBlueColorantTag, columns[2]},
    };
    for (const TagCheck& check : colorantChecks) {
        const cmsCIEXYZ* colorant = static_cast<const cmsCIEXYZ*>(cmsReadTag(profile, check.tag));
        CHECK(colorant != nullptr);
        if (colorant == nullptr) continue;
        CHECK(closeTo(colorant->X, check.expected.v[0], 0.001));
        CHECK(closeTo(colorant->Y, check.expected.v[1], 0.001));
        CHECK(closeTo(colorant->Z, check.expected.v[2], 0.001));
    }
    const cmsCIEXYZ* mediaWhite = static_cast<const cmsCIEXYZ*>(cmsReadTag(profile, cmsSigMediaWhitePointTag));
    CHECK(mediaWhite != nullptr);
    if (mediaWhite != nullptr) {
        CHECK(closeTo(mediaWhite->X, white.v[0], 0.001));
        CHECK(closeTo(mediaWhite->Y, white.v[1], 0.001));
        CHECK(closeTo(mediaWhite->Z, white.v[2], 0.001));
    }

    /* 6: the transform — primaries, white AND a known grey (a real interior
     * point of the tone response) through RGB→PCS. The pixel formats are the
     * lcms2 testbed's own proven pairing (float32 RGB in, float64 XYZ out);
     * a virtual XYZ output profile combined with the 16-bit XYZ pixel format
     * evaluates to garbage, so the testbed never pairs them. */
    cmsHPROFILE xyz = cmsCreateXYZProfile();
    CHECK(xyz != nullptr);
    cmsHTRANSFORM transform = cmsCreateTransform(profile, TYPE_RGB_FLT, xyz, TYPE_XYZ_DBL,
                                                 INTENT_RELATIVE_COLORIMETRIC, 0);
    CHECK(transform != nullptr);
    if (transform != nullptr) {
        struct Primary { cmsFloat32Number in[3]; const char* name; };
        const double grey = 128.0 / 255.0;
        const double greyLinear = toneResponse(grey, piecewise);
        const Primary probes[] = {
            {{1.0f, 0.0f, 0.0f}, "red"}, {{0.0f, 1.0f, 0.0f}, "green"}, {{0.0f, 0.0f, 1.0f}, "blue"},
            {{1.0f, 1.0f, 1.0f}, "white"}, {{cmsFloat32Number(grey), cmsFloat32Number(grey), cmsFloat32Number(grey)}, "grey"},
        };
        const Vec3 greyXyz{{white.v[0] * greyLinear, white.v[1] * greyLinear, white.v[2] * greyLinear}};
        const Vec3* expectedValues[5] = {&columns[0], &columns[1], &columns[2], &white, &greyXyz};
        for (size_t i = 0; i < 5; ++i) {
            cmsFloat64Number out[3];
            cmsDoTransform(transform, probes[i].in, out, 1); /* input first, output second */
            const Vec3& want = *expectedValues[i];
            const bool okX = closeTo(out[0], want.v[0], 0.001);
            const bool okY = closeTo(out[1], want.v[1], 0.001);
            const bool okZ = closeTo(out[2], want.v[2], 0.001);
            if (!(okX && okY && okZ)) {
                std::fprintf(stderr, "icc_lcms: %s %s transform off: got (%.6f, %.6f, %.6f) want (%.6f, %.6f, %.6f)\n",
                             name.c_str(), probes[i].name, out[0], out[1], out[2], want.v[0], want.v[1], want.v[2]);
            }
            CHECK(okX); CHECK(okY); CHECK(okZ);
        }

        /* 7: the mutation check — a copied golden with one flipped TRC
         * parameter byte must transform DIFFERENTLY, else this gate does not
         * actually guard the curves. */
        std::vector<uint8_t> mutated = bytes;
        const size_t mutatedTrc = tagOffset(mutated, "rTRC");
        mutated[mutatedTrc + 13] ^= 0x40; /* a bit in the g word's exponent */
        cmsHPROFILE mutatedProfile = cmsOpenProfileFromMem(mutated.data(), uint32_t(mutated.size()));
        CHECK(mutatedProfile != nullptr);
        if (mutatedProfile != nullptr) {
            cmsHTRANSFORM mutatedTransform = cmsCreateTransform(mutatedProfile, TYPE_RGB_FLT, xyz, TYPE_XYZ_DBL,
                                                                INTENT_RELATIVE_COLORIMETRIC, 0);
            CHECK(mutatedTransform != nullptr);
            if (mutatedTransform != nullptr) {
                /* The probe input must be a curve INTERIOR point: white is
                 * invariant under any gamma (1^g = 1 for every g), so the
                 * mutation check uses the grey. */
                const cmsFloat32Number greyIn[3] = {cmsFloat32Number(128.0 / 255.0),
                                                    cmsFloat32Number(128.0 / 255.0),
                                                    cmsFloat32Number(128.0 / 255.0)};
                cmsFloat64Number pristine[3];
                cmsFloat64Number moved[3];
                cmsDoTransform(transform, greyIn, pristine, 1);
                cmsDoTransform(mutatedTransform, greyIn, moved, 1);
                const bool detected = !closeTo(moved[0], pristine[0], 0.001) ||
                                      !closeTo(moved[1], pristine[1], 0.001) ||
                                      !closeTo(moved[2], pristine[2], 0.001);
                if (!detected) {
                    std::fprintf(stderr, "icc_lcms: %s TRC mutation was NOT detected by the transform "
                                         "(got (%.6f, %.6f, %.6f), pristine (%.6f, %.6f, %.6f)) — the gate does not guard the curves\n",
                                 name.c_str(), moved[0], moved[1], moved[2], pristine[0], pristine[1], pristine[2]);
                }
                CHECK(detected);
                cmsDeleteTransform(mutatedTransform);
            }
            cmsCloseProfile(mutatedProfile);
        }
        cmsDeleteTransform(transform);
    }
    if (xyz != nullptr) cmsCloseProfile(xyz);
    if (profile != nullptr) cmsCloseProfile(profile);
}

struct Space {
    const char* file;
    bool piecewise;
    double redX, redY, greenX, greenY, blueX, blueY, whiteX, whiteY;
};

} // namespace

int main(int argc, char** argv) {
    if (argc != 2) {
        std::fprintf(stderr, "usage: %s <test-data-dir>\n", argv[0]);
        return 2;
    }
    const std::string dir = std::string(argv[1]) + "/icc-golden";
    /* The pinned primaries: exactly the values IccProfileTest pins for the
     * three constants (sRGB, Display P3, Adobe RGB 98; D65 white). */
    const Space spaces[] = {
        {"srgb.icc", true, 0.640, 0.330, 0.300, 0.600, 0.150, 0.060, 0.3127, 0.3290},
        {"display-p3.icc", true, 0.680, 0.320, 0.265, 0.690, 0.150, 0.060, 0.3127, 0.3290},
        {"adobe-rgb.icc", false, 0.640, 0.330, 0.210, 0.710, 0.150, 0.060, 0.3127, 0.3290},
    };
    for (const Space& space : spaces) {
        const std::vector<uint8_t> bytes = read_file((dir + "/" + space.file).c_str());
        CHECK(!bytes.empty());
        if (bytes.empty()) continue;
        checkProfile(space.file, bytes, space.piecewise, space.redX, space.redY, space.greenX, space.greenY,
                     space.blueX, space.blueY, space.whiteX, space.whiteY);
    }
    if (failures != 0) std::fprintf(stderr, "icc_lcms: %d failure(s)\n", failures);
    return failures == 0 ? 0 : 1;
}
