package org.graphiks.kodec

import kotlin.math.abs
import kotlin.math.floor

/**
 * A chromaticity on the CIE xy plane: the [x] and [y] coordinates of a colour
 * with the third coordinate implied ([x] + [y] + z = 1). Primaries and white
 * points are chromaticities; every one accepted here must satisfy
 * 0 < x < 1, 0 < y < 1 and x + y ≤ 1 — outside those bounds the chromaticity
 * has no colour (x + y > 1 means a negative z). The boundary itself is the
 * spectral locus, where real primaries live: Display P3's red primary is
 * exactly (0.680, 0.320).
 */
public class Xy(public val x: Double, public val y: Double)

/** The tone response a profile's per-channel TRC tags encode. */
public sealed interface TransferFunction

/**
 * The ICC parametric curve, spelled with all seven parameters the brief pins
 * (g, a, b, c, d, e, f). The compiler picks the smallest tag spelling that
 * represents the parameters exactly: a neutral curve (a = 1, b = c = d =
 * e = f = 0 — `Y = X^g`) compiles as function type 0 (one parameter),
 * everything else compiles as function type 4, the most general form:
 *
 * ```
 * Y = (a·X + b)^g + e   for X ≥ d
 * Y = c·X + f           for X < d
 * ```
 *
 * f is the below-toe intercept; per the ICC parameter table it participates
 * in the type 4 spelling alone (type 3, the five-parameter g,a,b,c,d form,
 * has no f — its below-d segment is c·X). The standard
 * sRGB piecewise response is therefore
 * `Parametric(g = 2.4, a = 1 / 1.055, b = 0.055 / 1.055, c = 1 / 12.92,
 * d = 0.04045)` — its e and f stay at the 0 defaults.
 */
public class Parametric(
    public val g: Double,
    public val a: Double = 1.0,
    public val b: Double = 0.0,
    public val c: Double = 0.0,
    public val d: Double = 0.0,
    public val e: Double = 0.0,
    public val f: Double = 0.0,
) : TransferFunction

/**
 * A sampled tone curve as an ICC 'curv' tag. 256 monotone points is the
 * conventional shape (a sample per 8-bit input); any monotone table of at
 * least two samples compiles. Values outside [0, 1] clamp to the tag's u16
 * range, which cannot represent them.
 *
 * Like [ColorProfile.Icc], the array is copied on construction and the
 * [samples] accessor returns copies: a [Table] never aliases its caller's
 * state.
 */
public class Table(samples: DoubleArray) : TransferFunction {

    private val stored: DoubleArray = samples.copyOf()

    /** A copy of the samples, in [0, 1] order (index 0 is the darkest). */
    public val samples: DoubleArray get() = stored.copyOf()
}

/**
 * An ICC profile compiled from a colour-space description — the owned
 * counterpart to [ColorProfile.Icc], which consumes bytes as-is. The bytes
 * are generated here: the 128-byte header, the Bradford-adapted D50 gamut
 * matrix, the tone response, and the descriptive tags — no vendored profile
 * data, nothing third-party.
 *
 * The emitted format is a minimal ICC **v2** matrix/TRC display profile:
 * a 'mntr' RGB→XYZ header and nine tags (`desc`, `wtpt`, `rXYZ`/`gXYZ`/`bXYZ`,
 * `rTRC`/`gTRC`/`bTRC`, `cprt`), sorted alphabetically, the tag table packed
 * after the header with 4-byte alignment. v2 is chosen for the widest
 * readership (littleCMS2 and Pillow both open it); the tag discipline follows
 * the frozen v4 sRGB profile the JPEG encoder emits, and the TRC is a `para`
 * tag for a [Parametric] transfer — function type 0 (16-byte payload) for a
 * neutral curve, function type 4 (40-byte payload, all seven parameters) for
 * anything else — and a 256-point `curv` tag for a [Table].
 * The primaries are adapted to the D50 PCS with the standard published
 * Bradford cone matrix (R. Lam's chromatic adaptation, ICC v4 §A.1); the
 * white point maps to the D50 PCS illuminant exactly, so the matrix columns
 * always sum to it. The descriptive text carries the project name only —
 * never private artifact names.
 *
 * Compilation is deterministic: the same description always compiles to the
 * byte-identical profile (pinned by the test suite), so the golden files the
 * JVM suite regenerates under `test-data/icc-golden/` are stable review
 * artifacts — and they are what the native littleCMS2 oracle reads.
 *
 * The constructor is private: [IccProfile.Companion.forSpace] validates the
 * description (refusing anything that would produce an invalid profile,
 * naming the violated bound) and compiles it. [bytes] hands out copies; a
 * profile is immutable.
 */
public class IccProfile private constructor(private val stored: ByteArray) {

    /** A copy of the profile bytes, ready for [ColorProfile.Icc]. */
    public fun bytes(): ByteArray = stored.copyOf()

    public companion object {

        /**
         * Compiles a colour-space description into a minimal ICC v2 profile.
         *
         * Refusals ([IllegalArgumentException], the message naming the bound
         * or the parameter): a chromaticity outside the open (0, 1) plane
         * bounds, a chromaticity with x + y > 1 (no colour — the z coordinate
         * would be negative), a [Parametric] parameter that is NaN or
         * infinite, a [Parametric] magnitude outside the s15Fixed16 range
         * (|v| < 32768 — nothing is silently saturated), a [Parametric] with
         * g ≤ 0, a [Table] with fewer than two samples. [Table] samples
         * outside [0, 1] saturate into the tag's u16 range by contract (a
         * u16 tag cannot represent them; the clamp is deterministic).
         */
        public fun forSpace(
            red: Xy,
            green: Xy,
            blue: Xy,
            whitePoint: Xy,
            transfer: TransferFunction,
        ): IccProfile {
            validateChromaticity("red", red)
            validateChromaticity("green", green)
            validateChromaticity("blue", blue)
            validateChromaticity("whitePoint", whitePoint)
            when (transfer) {
                is Parametric -> {
                    validateParameter("g", transfer.g)
                    require(transfer.g > 0) {
                        "parametric gamma g must be > 0: ${transfer.g}"
                    }
                    validateParameter("a", transfer.a)
                    validateParameter("b", transfer.b)
                    validateParameter("c", transfer.c)
                    validateParameter("d", transfer.d)
                    validateParameter("e", transfer.e)
                    validateParameter("f", transfer.f)
                }
                is Table -> require(transfer.samples.size >= 2) {
                    "table transfer needs at least 2 samples: ${transfer.samples.size}"
                }
            }
            return IccProfile(compile(red, green, blue, whitePoint, transfer))
        }

        /** sRGB: primaries (0.640, 0.330), (0.300, 0.600), (0.150, 0.060), D65 white, the standard piecewise sRGB response. */
        public val srgb: IccProfile by lazy {
            forSpace(Xy(0.640, 0.330), Xy(0.300, 0.600), Xy(0.150, 0.060), D65, SRGB_PIECEWISE)
        }

        /** Display P3: primaries (0.680, 0.320), (0.265, 0.690), (0.150, 0.060), D65 white, the same piecewise sRGB response. */
        public val displayP3: IccProfile by lazy {
            forSpace(Xy(0.680, 0.320), Xy(0.265, 0.690), Xy(0.150, 0.060), D65, SRGB_PIECEWISE)
        }

        /** Adobe RGB 98: primaries (0.640, 0.330), (0.210, 0.710), (0.150, 0.060), D65 white, exact gamma 563/256. */
        public val adobeRgb: IccProfile by lazy {
            forSpace(Xy(0.640, 0.330), Xy(0.210, 0.710), Xy(0.150, 0.060), D65, Parametric(g = 563.0 / 256.0))
        }

        private val D65: Xy = Xy(0.3127, 0.3290)

        /** The standard piecewise sRGB tone response (the ICC type 4 spelling of it). */
        private val SRGB_PIECEWISE: TransferFunction = Parametric(
            g = 2.4,
            a = 1.0 / 1.055,
            b = 0.055 / 1.055,
            c = 1.0 / 12.92,
            d = 0.04045,
        )
    }
}

// ── validation ───────────────────────────────────────────────────────────────

private fun validateChromaticity(name: String, chromaticity: Xy) {
    require(chromaticity.x > 0 && chromaticity.x < 1) {
        "$name.x must be in (0, 1): ${chromaticity.x}"
    }
    require(chromaticity.y > 0 && chromaticity.y < 1) {
        "$name.y must be in (0, 1): ${chromaticity.y}"
    }
    require(chromaticity.x + chromaticity.y <= 1) {
        "$name must leave a non-negative z: x + y <= 1 (${chromaticity.x} + ${chromaticity.y})"
    }
}

/** Every [Parametric] parameter must be finite and s15Fixed16-representable; nothing saturates or wraps silently. */
private fun validateParameter(name: String, value: Double) {
    require(value.isFinite()) {
        "parametric $name must be finite: $value"
    }
    require(abs(value) < 32768.0) {
        "parametric $name must be within the s15Fixed16 range (|v| < 32768): $value"
    }
}

// ── the gamut matrix: primaries and white adapted to the D50 PCS ─────────────

/**
 * The Bradford cone response (R. Lam, "Combining ICC profiles", 1991 — the
 * matrix the ICC PC recommendations publish as THE chromatic adaptation).
 * Row-major 3×3.
 */
private val BRADFORD_CONE: DoubleArray = doubleArrayOf(
    0.8951, 0.2664, -0.1614,
    -0.7502, 1.7135, 0.0367,
    0.0389, -0.0685, 1.0296,
)

/**
 * The inverse of [BRADFORD_CONE] (computed once from the published matrix,
 * then pinned as literals — the compiler never runs a matrix inversion on a
 * constant it can carry). Row-major 3×3.
 */
private val BRADFORD_CONE_INVERSE: DoubleArray = doubleArrayOf(
    0.9869929054667123, -0.14705425642099013, 0.15996265166373122,
    0.43230526972339456, 0.5183602715367776, 0.0492912282128556,
    -0.008528664575177328, 0.04004282165408487, 0.9684866957875501,
)

/** The D50 PCS illuminant, XYZ (the ICC canonical doubles). */
private val D50_XYZ: DoubleArray = doubleArrayOf(0.9642, 1.0, 0.8249)

/** Chromaticity → XYZ with Y normalized to 1. */
private fun xyzFromChromaticity(x: Double, y: Double): DoubleArray =
    doubleArrayOf(x / y, 1.0, (1.0 - x - y) / y)

private fun multiplyMatrix(a: DoubleArray, b: DoubleArray): DoubleArray {
    val out = DoubleArray(9)
    for (row in 0..2) {
        for (col in 0..2) {
            var sum = 0.0
            sum += a[row * 3] * b[col]
            sum += a[row * 3 + 1] * b[3 + col]
            sum += a[row * 3 + 2] * b[6 + col]
            out[row * 3 + col] = sum
        }
    }
    return out
}

private fun multiplyMatrixVector(m: DoubleArray, v: DoubleArray): DoubleArray =
    doubleArrayOf(
        m[0] * v[0] + m[1] * v[1] + m[2] * v[2],
        m[3] * v[0] + m[4] * v[1] + m[5] * v[2],
        m[6] * v[0] + m[7] * v[1] + m[8] * v[2],
    )

/** Closed-form 3×3 inverse (adjugate / determinant). */
private fun invertMatrix(m: DoubleArray): DoubleArray {
    val a = m[0]; val b = m[1]; val c = m[2]
    val d = m[3]; val e = m[4]; val f = m[5]
    val g = m[6]; val h = m[7]; val i = m[8]
    val c11 = e * i - f * h
    val c12 = -(d * i - f * g)
    val c13 = d * h - e * g
    val c21 = -(b * i - c * h)
    val c22 = a * i - c * g
    val c23 = -(a * h - b * g)
    val c31 = b * f - c * e
    val c32 = -(a * f - c * d)
    val c33 = a * e - b * d
    val det = a * c11 + b * c12 + c * c13
    require(det != 0.0) { "the primaries are degenerate (singular gamut matrix)" }
    return doubleArrayOf(
        c11 / det, c21 / det, c31 / det,
        c12 / det, c22 / det, c32 / det,
        c13 / det, c23 / det, c33 / det,
    )
}

/** The Bradford adaptation matrix from the source white to D50. */
private fun bradfordToD50(sourceWhiteXyz: DoubleArray): DoubleArray {
    val sourceCone = multiplyMatrixVector(BRADFORD_CONE, sourceWhiteXyz)
    val targetCone = multiplyMatrixVector(BRADFORD_CONE, D50_XYZ)
    val scale = doubleArrayOf(
        targetCone[0] / sourceCone[0], 0.0, 0.0,
        0.0, targetCone[1] / sourceCone[1], 0.0,
        0.0, 0.0, targetCone[2] / sourceCone[2],
    )
    return multiplyMatrix(BRADFORD_CONE_INVERSE, multiplyMatrix(scale, BRADFORD_CONE))
}

/**
 * The gamut matrix columns for the PCS: the primaries adapted to D50, then
 * scaled per column so the matrix maps [1, 1, 1] (RGB white) to the adapted
 * white point exactly. Returns {rXYZ, gXYZ, bXYZ} — each a column of the
 * RGB→XYZ matrix, each an XYZ triple.
 */
private fun d50GamutColumns(
    red: Xy,
    green: Xy,
    blue: Xy,
    whitePoint: Xy,
): Array<DoubleArray> {
    val adaptation = bradfordToD50(xyzFromChromaticity(whitePoint.x, whitePoint.y))
    val primaries = arrayOf(
        multiplyMatrixVector(adaptation, xyzFromChromaticity(red.x, red.y)),
        multiplyMatrixVector(adaptation, xyzFromChromaticity(green.x, green.y)),
        multiplyMatrixVector(adaptation, xyzFromChromaticity(blue.x, blue.y)),
    )
    val white = multiplyMatrixVector(adaptation, xyzFromChromaticity(whitePoint.x, whitePoint.y))
    // The matrix with the primaries as columns, inverted to solve the per-
    // column scales that map white onto the adapted white.
    val columns = doubleArrayOf(
        primaries[0][0], primaries[1][0], primaries[2][0],
        primaries[0][1], primaries[1][1], primaries[2][1],
        primaries[0][2], primaries[1][2], primaries[2][2],
    )
    val scales = multiplyMatrixVector(invertMatrix(columns), white)
    return arrayOf(
        doubleArrayOf(scales[0] * primaries[0][0], scales[0] * primaries[0][1], scales[0] * primaries[0][2]),
        doubleArrayOf(scales[1] * primaries[1][0], scales[1] * primaries[1][1], scales[1] * primaries[1][2]),
        doubleArrayOf(scales[2] * primaries[2][0], scales[2] * primaries[2][1], scales[2] * primaries[2][2]),
    )
}

// ── the writer ───────────────────────────────────────────────────────────────

private const val HEADER_SIZE = 128

private const val DESCRIPTION = "kodec RGB"
private const val COPYRIGHT = "kodec contributors"

private class Tag(val signature: String, val payload: ByteArray)

/** s15Fixed16Number: 16.16 signed fixed point, rounded half-up (the ICC/lcms2 rule). */
private fun s15Fixed16(value: Double): Int = floor(value * 65536.0 + 0.5).toInt()

private fun putU32(out: ByteArray, offset: Int, value: Int) {
    out[offset] = (value shr 24).toByte()
    out[offset + 1] = (value shr 16).toByte()
    out[offset + 2] = (value shr 8).toByte()
    out[offset + 3] = value.toByte()
}

private fun putU16(out: ByteArray, offset: Int, value: Int) {
    out[offset] = (value shr 8).toByte()
    out[offset + 1] = value.toByte()
}

private fun putSignature(out: ByteArray, offset: Int, signature: String) {
    for (k in signature.indices) out[offset + k] = signature[k].code.toByte()
}

/** XYZType ('XYZ ' + reserved + three s15Fixed16 components). */
private fun xyzTag(signature: String, xyz: DoubleArray): Tag {
    val payload = ByteArray(20)
    putSignature(payload, 0, "XYZ ")
    for (k in 0..2) putU32(payload, 8 + 4 * k, s15Fixed16(xyz[k]))
    return Tag(signature, payload)
}

/**
 * The tone response as a tag payload. A parametric transfer picks the
 * smallest ICC 'para' spelling that represents it exactly: a neutral curve
 * (a = 1, b = c = d = e = f = 0) is function type 0 — one parameter, a
 * 16-byte payload; anything else is function type 4 — the seven-parameter
 * spelling (g, a, b, c, d, e, f), a 40-byte payload. Writing all seven
 * keeps the tag within its declared size (strict parsers such as ColorSync
 * and skcms reject a type 4 tag that stops after e).
 */
private fun trcPayload(transfer: TransferFunction): ByteArray = when (transfer) {
    is Parametric -> {
        val pureGamma = transfer.a == 1.0 && transfer.b == 0.0 && transfer.c == 0.0 &&
            transfer.d == 0.0 && transfer.e == 0.0 && transfer.f == 0.0
        if (pureGamma) {
            val payload = ByteArray(16)
            putSignature(payload, 0, "para")
            putU16(payload, 8, 0) // function type 0: Y = X^g
            putU32(payload, 12, s15Fixed16(transfer.g))
            payload
        } else {
            val payload = ByteArray(40)
            putSignature(payload, 0, "para")
            putU16(payload, 8, 4) // function type 4: (aX+b)^g + e above d, cX+f below
            val parameters = listOf(
                transfer.g, transfer.a, transfer.b, transfer.c, transfer.d, transfer.e, transfer.f,
            )
            for ((index, value) in parameters.withIndex()) {
                putU32(payload, 12 + 4 * index, s15Fixed16(value))
            }
            payload
        }
    }
    is Table -> {
        val samples = transfer.samples
        val payload = ByteArray(12 + 2 * samples.size)
        putSignature(payload, 0, "curv")
        putU32(payload, 8, samples.size)
        for ((index, value) in samples.withIndex()) {
            val clamped = value.coerceIn(0.0, 1.0) // saturation by contract; see [Table]
            putU16(payload, 12 + 2 * index, floor(clamped * 65535.0 + 0.5).toInt())
        }
        payload
    }
}

/** The v2 textDescriptionType ('desc' layout): ASCII, empty unicode and scriptcode parts. */
private fun textDescriptionTag(signature: String, text: String): Tag {
    val ascii = ByteArray(text.length + 1)
    for (k in text.indices) ascii[k] = text[k].code.toByte()
    val payload = ByteArray(12 + ascii.size + 4 + 4 + 2 + 1 + 67)
    putSignature(payload, 0, "desc") // the type signature of textDescriptionType
    putU32(payload, 8, ascii.size)
    ascii.copyInto(payload, 12)
    // unicode language code (0), unicode count (0), scriptcode code (0),
    // scriptcode count (0), scriptcode area (67 zero bytes) stay zeroed.
    return Tag(signature, payload)
}

/** Compiles the validated description into the profile bytes (see [IccProfile.forSpace]). */
private fun compile(
    red: Xy,
    green: Xy,
    blue: Xy,
    whitePoint: Xy,
    transfer: TransferFunction,
): ByteArray {
    val columns = d50GamutColumns(red, green, blue, whitePoint)
    // The white point maps onto the D50 PCS illuminant exactly by
    // construction; write the illuminant triple itself.
    val white = D50_XYZ
    val trc = trcPayload(transfer)
    val tags = listOf(
        Tag("bTRC", trc), xyzTag("bXYZ", columns[2]),
        textDescriptionTag("cprt", COPYRIGHT),
        textDescriptionTag("desc", DESCRIPTION),
        Tag("gTRC", trc), xyzTag("gXYZ", columns[1]),
        Tag("rTRC", trc), xyzTag("rXYZ", columns[0]),
        xyzTag("wtpt", white),
    )
    // The header (128) + the tag count (4) + the table (12 per tag), then the
    // payloads sequentially, each padded to 4 bytes. Identical payloads are
    // stored ONCE and aliased from their tag entries (the frozen v4 sRGB
    // profile shares its TRC data this way) — three tag entries, one blob.
    val tagCount = tags.size
    var offset = HEADER_SIZE + 4 + 12 * tagCount
    val placed = ArrayList<Pair<ByteArray, Int>>()
    val placements = IntArray(tagCount)
    for ((index, tag) in tags.withIndex()) {
        val shared = placed.firstOrNull { it.first === tag.payload }
        if (shared != null) {
            placements[index] = shared.second
            continue
        }
        placements[index] = offset
        placed.add(tag.payload to offset)
        offset += (tag.payload.size + 3) and 3.inv()
    }
    val bytes = ByteArray(offset)
    // ── the header ──
    putU32(bytes, 0, offset) // the profile size, filled to the final length
    putU32(bytes, 8, 0x02100000) // v2.1.0
    putSignature(bytes, 12, "mntr")
    putSignature(bytes, 16, "RGB ")
    putSignature(bytes, 20, "XYZ ")
    // The capture date the frozen v4 sRGB profile carries (2016-01-01): a
    // pinned constant — determinism forbids now().
    putU16(bytes, 24, 2016); putU16(bytes, 26, 1); putU16(bytes, 28, 1)
    putU16(bytes, 30, 0); putU16(bytes, 32, 0); putU16(bytes, 34, 0)
    putSignature(bytes, 36, "acsp")
    putU32(bytes, 64, 1) // rendering intent: relative colorimetric
    putU32(bytes, 68, s15Fixed16(D50_XYZ[0]))
    putU32(bytes, 72, s15Fixed16(D50_XYZ[1]))
    putU32(bytes, 76, s15Fixed16(D50_XYZ[2]))
    // Everything else (CMM, platform, flags, device ids, attributes, creator,
    // the v2 profile ID, the reserved tail) is zero and stays zero.
    // ── the tag table ──
    putU32(bytes, HEADER_SIZE, tagCount)
    for ((index, tag) in tags.withIndex()) {
        val base = HEADER_SIZE + 4 + 12 * index
        putSignature(bytes, base, tag.signature)
        putU32(bytes, base + 4, placements[index])
        putU32(bytes, base + 8, tag.payload.size)
    }
    // ── the payloads ──
    for ((index, tag) in tags.withIndex()) tag.payload.copyInto(bytes, placements[index])
    return bytes
}
