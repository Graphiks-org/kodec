@file:Suppress("NO_EXPLICIT_VISIBILITY_IN_API_MODE", "NO_EXPLICIT_RETURN_TYPE_IN_API_MODE")

package org.graphiks.kodec.internal.jvm.generated

import java.lang.invoke.*
import java.lang.foreign.*
import java.lang.foreign.MemoryLayout.PathElement.*

private object kextract_runtime {
    val C_BOOL: ValueLayout = ValueLayout.JAVA_BOOLEAN
    val C_CHAR: ValueLayout = ValueLayout.JAVA_BYTE
    val C_SHORT: ValueLayout = ValueLayout.JAVA_SHORT
    val C_INT: ValueLayout = ValueLayout.JAVA_INT
    val C_LONG: ValueLayout = ValueLayout.JAVA_LONG
    val C_LONG_LONG: ValueLayout = ValueLayout.JAVA_LONG
    val C_FLOAT: ValueLayout = ValueLayout.JAVA_FLOAT
    val C_DOUBLE: ValueLayout = ValueLayout.JAVA_DOUBLE
    val C_POINTER: ValueLayout = ValueLayout.ADDRESS
}

/**
 * {@snippet lang=c : typedef Long ptrdiff_t;}
 */
typealias ptrdiff_t = Long

/**
 * {@snippet lang=c : typedef UNSIGNED = Long size_t;}
 */
typealias size_t = Long

/**
 * {@snippet lang=c : typedef Int wchar_t;}
 */
typealias wchar_t = Int

/**
 * {@snippet lang=c : typedef Long int64_t;}
 */
typealias int64_t = Long

/**
 * {@snippet lang=c : typedef UNSIGNED = Long uint64_t;}
 */
typealias uint64_t = Long

/**
 * {@snippet lang=c : typedef Long int_least64_t;}
 */
typealias int_least64_t = Long

/**
 * {@snippet lang=c : typedef UNSIGNED = Long uint_least64_t;}
 */
typealias uint_least64_t = Long

/**
 * {@snippet lang=c : typedef Long int_fast64_t;}
 */
typealias int_fast64_t = Long

/**
 * {@snippet lang=c : typedef UNSIGNED = Long uint_fast64_t;}
 */
typealias uint_fast64_t = Long

/**
 * {@snippet lang=c : typedef Int int32_t;}
 */
typealias int32_t = Int

/**
 * {@snippet lang=c : typedef UNSIGNED = Int uint32_t;}
 */
typealias uint32_t = Int

/**
 * {@snippet lang=c : typedef Int int_least32_t;}
 */
typealias int_least32_t = Int

/**
 * {@snippet lang=c : typedef UNSIGNED = Int uint_least32_t;}
 */
typealias uint_least32_t = Int

/**
 * {@snippet lang=c : typedef Int int_fast32_t;}
 */
typealias int_fast32_t = Int

/**
 * {@snippet lang=c : typedef UNSIGNED = Int uint_fast32_t;}
 */
typealias uint_fast32_t = Int

/**
 * {@snippet lang=c : typedef Short int16_t;}
 */
typealias int16_t = Short

/**
 * {@snippet lang=c : typedef UNSIGNED = Short uint16_t;}
 */
typealias uint16_t = Short

/**
 * {@snippet lang=c : typedef Short int_least16_t;}
 */
typealias int_least16_t = Short

/**
 * {@snippet lang=c : typedef UNSIGNED = Short uint_least16_t;}
 */
typealias uint_least16_t = Short

/**
 * {@snippet lang=c : typedef Short int_fast16_t;}
 */
typealias int_fast16_t = Short

/**
 * {@snippet lang=c : typedef UNSIGNED = Short uint_fast16_t;}
 */
typealias uint_fast16_t = Short

/**
 * {@snippet lang=c : typedef SIGNED = Char int8_t;}
 */
typealias int8_t = Byte

/**
 * {@snippet lang=c : typedef UNSIGNED = Char uint8_t;}
 */
typealias uint8_t = Byte

/**
 * {@snippet lang=c : typedef SIGNED = Char int_least8_t;}
 */
typealias int_least8_t = Byte

/**
 * {@snippet lang=c : typedef UNSIGNED = Char uint_least8_t;}
 */
typealias uint_least8_t = Byte

/**
 * {@snippet lang=c : typedef SIGNED = Char int_fast8_t;}
 */
typealias int_fast8_t = Byte

/**
 * {@snippet lang=c : typedef UNSIGNED = Char uint_fast8_t;}
 */
typealias uint_fast8_t = Byte

/**
 * {@snippet lang=c : typedef Long intptr_t;}
 */
typealias intptr_t = Long

/**
 * {@snippet lang=c : typedef UNSIGNED = Long uintptr_t;}
 */
typealias uintptr_t = Long

/**
 * {@snippet lang=c : typedef Long intmax_t;}
 */
typealias intmax_t = Long

/**
 * {@snippet lang=c : typedef UNSIGNED = Long uintmax_t;}
 */
typealias uintmax_t = Long

/**
 * NS_ENUM: {@snippet lang=c : enum kdc_status}
 */
enum class kdc_status(val value: Long) {
    KDC_NEED_INPUT(0L), KDC_INFO_READY(1L), KDC_ROWS(2L), KDC_FRAME_DONE(3L), KDC_TRUNCATED(4L), KDC_CORRUPT(5L), KDC_UNSUPPORTED(6L), KDC_INVALID_ARGUMENT(7L), KDC_LIMIT(8L), KDC_OUT_OF_MEMORY(9L), KDC_INTERNAL(10L), KDC_INVALID_OPTIONS(11L);

    companion object {
        fun fromValue(v: Long): kdc_status = entries.firstOrNull { it.value == v }
            ?: error("Unknown kdc_status value: $v")
    }
}

/**
 * NS_ENUM: {@snippet lang=c : enum kdc_format}
 */
enum class kdc_format(val value: Long) {
    KDC_FORMAT_NONE(0L), KDC_FORMAT_PNG(1L), KDC_FORMAT_JPEG(2L), KDC_FORMAT_WEBP(3L);

    companion object {
        fun fromValue(v: Long): kdc_format = entries.firstOrNull { it.value == v }
            ?: error("Unknown kdc_format value: $v")
    }
}

/**
 * NS_ENUM: {@snippet lang=c : enum kdc_profile_kind}
 */
enum class kdc_profile_kind(val value: Long) {
    KDC_PROFILE_NONE(0L), KDC_PROFILE_SRGB(1L), KDC_PROFILE_ICC(2L);

    companion object {
        fun fromValue(v: Long): kdc_profile_kind = entries.firstOrNull { it.value == v }
            ?: error("Unknown kdc_profile_kind value: $v")
    }
}

/**
 * NS_ENUM: {@snippet lang=c : enum kdc_disposal}
 */
enum class kdc_disposal(val value: Long) {
    KDC_DISPOSE_NONE(0L), KDC_DISPOSE_BACKGROUND(1L), KDC_DISPOSE_PREVIOUS(2L);

    companion object {
        fun fromValue(v: Long): kdc_disposal = entries.firstOrNull { it.value == v }
            ?: error("Unknown kdc_disposal value: $v")
    }
}

/**
 * NS_ENUM: {@snippet lang=c : enum kdc_blend}
 */
enum class kdc_blend(val value: Long) {
    KDC_BLEND_SOURCE(0L), KDC_BLEND_OVER(1L);

    companion object {
        fun fromValue(v: Long): kdc_blend = entries.firstOrNull { it.value == v }
            ?: error("Unknown kdc_blend value: $v")
    }
}

/**
 * NS_ENUM: {@snippet lang=c : enum kdc_chroma}
 */
enum class kdc_chroma(val value: Long) {
    KDC_CHROMA_444(0L), KDC_CHROMA_422(1L), KDC_CHROMA_420(2L), KDC_CHROMA_440(3L), KDC_CHROMA_411(4L), KDC_CHROMA_410(5L);

    companion object {
        fun fromValue(v: Long): kdc_chroma = entries.firstOrNull { it.value == v }
            ?: error("Unknown kdc_chroma value: $v")
    }
}

/**
 * {@snippet lang=c : STRUCT kdc_info
 */
class kdc_info {
    companion object {
        val layout: GroupLayout = MemoryLayout.structLayout(
            ValueLayout.JAVA_INT.withByteAlignment(4).withName("format"),
            ValueLayout.JAVA_INT.withByteAlignment(4).withName("width"),
            ValueLayout.JAVA_INT.withByteAlignment(4).withName("height"),
            ValueLayout.JAVA_INT.withByteAlignment(4).withName("has_alpha"),
            ValueLayout.JAVA_INT.withByteAlignment(4).withName("orientation"),
            ValueLayout.JAVA_INT.withByteAlignment(4).withName("profile_kind"),
            ValueLayout.JAVA_INT.withByteAlignment(4).withName("profile_size"),
            ValueLayout.JAVA_INT.withByteAlignment(4).withName("frame_count"),
            ValueLayout.JAVA_INT.withByteAlignment(4).withName("repetition")
        ).withByteAlignment(4L).withName("kdc_info")

        val byteSize: Long
            get() = layout.byteSize()

        fun allocate(allocator: SegmentAllocator): MemorySegment =
            allocator.allocate(layout)

        fun allocateArray(elementCount: Long, allocator: SegmentAllocator): MemorySegment =
            allocator.allocate(MemoryLayout.sequenceLayout(elementCount, layout))

        fun asSlice(array: MemorySegment, index: Long): MemorySegment =
            array.asSlice(byteSize * index)

        fun reinterpret(addr: MemorySegment): MemorySegment =
            addr.reinterpret(byteSize)

        fun reinterpret(addr: MemorySegment, elementCount: Long): MemorySegment =
            addr.reinterpret(byteSize * elementCount)

    } // End companion object

    val format_VH: VarHandle = layout.varHandle(groupElement("format"))

    @Suppress("UNCHECKED_CAST")
    fun format(segment: MemorySegment): Int =
        format_VH.get(segment, 0L) as Int

    fun format(segment: MemorySegment, value: Int) =
        format_VH.set(segment, 0L, value)

    val width_VH: VarHandle = layout.varHandle(groupElement("width"))

    @Suppress("UNCHECKED_CAST")
    fun width(segment: MemorySegment): Int =
        width_VH.get(segment, 0L) as Int

    fun width(segment: MemorySegment, value: Int) =
        width_VH.set(segment, 0L, value)

    val height_VH: VarHandle = layout.varHandle(groupElement("height"))

    @Suppress("UNCHECKED_CAST")
    fun height(segment: MemorySegment): Int =
        height_VH.get(segment, 0L) as Int

    fun height(segment: MemorySegment, value: Int) =
        height_VH.set(segment, 0L, value)

    val has_alpha_VH: VarHandle = layout.varHandle(groupElement("has_alpha"))

    @Suppress("UNCHECKED_CAST")
    fun has_alpha(segment: MemorySegment): Int =
        has_alpha_VH.get(segment, 0L) as Int

    fun has_alpha(segment: MemorySegment, value: Int) =
        has_alpha_VH.set(segment, 0L, value)

    val orientation_VH: VarHandle = layout.varHandle(groupElement("orientation"))

    @Suppress("UNCHECKED_CAST")
    fun orientation(segment: MemorySegment): Int =
        orientation_VH.get(segment, 0L) as Int

    fun orientation(segment: MemorySegment, value: Int) =
        orientation_VH.set(segment, 0L, value)

    val profile_kind_VH: VarHandle = layout.varHandle(groupElement("profile_kind"))

    @Suppress("UNCHECKED_CAST")
    fun profile_kind(segment: MemorySegment): Int =
        profile_kind_VH.get(segment, 0L) as Int

    fun profile_kind(segment: MemorySegment, value: Int) =
        profile_kind_VH.set(segment, 0L, value)

    val profile_size_VH: VarHandle = layout.varHandle(groupElement("profile_size"))

    @Suppress("UNCHECKED_CAST")
    fun profile_size(segment: MemorySegment): Int =
        profile_size_VH.get(segment, 0L) as Int

    fun profile_size(segment: MemorySegment, value: Int) =
        profile_size_VH.set(segment, 0L, value)

    val frame_count_VH: VarHandle = layout.varHandle(groupElement("frame_count"))

    @Suppress("UNCHECKED_CAST")
    fun frame_count(segment: MemorySegment): Int =
        frame_count_VH.get(segment, 0L) as Int

    fun frame_count(segment: MemorySegment, value: Int) =
        frame_count_VH.set(segment, 0L, value)

    val repetition_VH: VarHandle = layout.varHandle(groupElement("repetition"))

    @Suppress("UNCHECKED_CAST")
    fun repetition(segment: MemorySegment): Int =
        repetition_VH.get(segment, 0L) as Int

    fun repetition(segment: MemorySegment, value: Int) =
        repetition_VH.set(segment, 0L, value)
} // End class

/**
 * {@snippet lang=c : STRUCT kdc_frame
 */
class kdc_frame {
    companion object {
        val layout: GroupLayout = MemoryLayout.structLayout(
            ValueLayout.JAVA_INT.withByteAlignment(4).withName("x"),
            ValueLayout.JAVA_INT.withByteAlignment(4).withName("y"),
            ValueLayout.JAVA_INT.withByteAlignment(4).withName("width"),
            ValueLayout.JAVA_INT.withByteAlignment(4).withName("height"),
            ValueLayout.JAVA_INT.withByteAlignment(4).withName("duration_ms"),
            ValueLayout.JAVA_INT.withByteAlignment(4).withName("disposal"),
            ValueLayout.JAVA_INT.withByteAlignment(4).withName("blend"),
            ValueLayout.JAVA_INT.withByteAlignment(4).withName("required_frame")
        ).withByteAlignment(4L).withName("kdc_frame")

        val byteSize: Long
            get() = layout.byteSize()

        fun allocate(allocator: SegmentAllocator): MemorySegment =
            allocator.allocate(layout)

        fun allocateArray(elementCount: Long, allocator: SegmentAllocator): MemorySegment =
            allocator.allocate(MemoryLayout.sequenceLayout(elementCount, layout))

        fun asSlice(array: MemorySegment, index: Long): MemorySegment =
            array.asSlice(byteSize * index)

        fun reinterpret(addr: MemorySegment): MemorySegment =
            addr.reinterpret(byteSize)

        fun reinterpret(addr: MemorySegment, elementCount: Long): MemorySegment =
            addr.reinterpret(byteSize * elementCount)

    } // End companion object

    val x_VH: VarHandle = layout.varHandle(groupElement("x"))

    @Suppress("UNCHECKED_CAST")
    fun x(segment: MemorySegment): Int =
        x_VH.get(segment, 0L) as Int

    fun x(segment: MemorySegment, value: Int) =
        x_VH.set(segment, 0L, value)

    val y_VH: VarHandle = layout.varHandle(groupElement("y"))

    @Suppress("UNCHECKED_CAST")
    fun y(segment: MemorySegment): Int =
        y_VH.get(segment, 0L) as Int

    fun y(segment: MemorySegment, value: Int) =
        y_VH.set(segment, 0L, value)

    val width_VH: VarHandle = layout.varHandle(groupElement("width"))

    @Suppress("UNCHECKED_CAST")
    fun width(segment: MemorySegment): Int =
        width_VH.get(segment, 0L) as Int

    fun width(segment: MemorySegment, value: Int) =
        width_VH.set(segment, 0L, value)

    val height_VH: VarHandle = layout.varHandle(groupElement("height"))

    @Suppress("UNCHECKED_CAST")
    fun height(segment: MemorySegment): Int =
        height_VH.get(segment, 0L) as Int

    fun height(segment: MemorySegment, value: Int) =
        height_VH.set(segment, 0L, value)

    val duration_ms_VH: VarHandle = layout.varHandle(groupElement("duration_ms"))

    @Suppress("UNCHECKED_CAST")
    fun duration_ms(segment: MemorySegment): Int =
        duration_ms_VH.get(segment, 0L) as Int

    fun duration_ms(segment: MemorySegment, value: Int) =
        duration_ms_VH.set(segment, 0L, value)

    val disposal_VH: VarHandle = layout.varHandle(groupElement("disposal"))

    @Suppress("UNCHECKED_CAST")
    fun disposal(segment: MemorySegment): Int =
        disposal_VH.get(segment, 0L) as Int

    fun disposal(segment: MemorySegment, value: Int) =
        disposal_VH.set(segment, 0L, value)

    val blend_VH: VarHandle = layout.varHandle(groupElement("blend"))

    @Suppress("UNCHECKED_CAST")
    fun blend(segment: MemorySegment): Int =
        blend_VH.get(segment, 0L) as Int

    fun blend(segment: MemorySegment, value: Int) =
        blend_VH.set(segment, 0L, value)

    val required_frame_VH: VarHandle = layout.varHandle(groupElement("required_frame"))

    @Suppress("UNCHECKED_CAST")
    fun required_frame(segment: MemorySegment): Int =
        required_frame_VH.get(segment, 0L) as Int

    fun required_frame(segment: MemorySegment, value: Int) =
        required_frame_VH.set(segment, 0L, value)
} // End class

/**
 * {@snippet lang=c : STRUCT kdc_output
 */
class kdc_output {
    companion object {
        val layout: GroupLayout = MemoryLayout.structLayout(
            ValueLayout.JAVA_INT.withByteAlignment(4).withName("frame"),
            ValueLayout.JAVA_INT.withByteAlignment(4).withName("max_width"),
            ValueLayout.JAVA_INT.withByteAlignment(4).withName("max_height"),
            ValueLayout.JAVA_INT.withByteAlignment(4).withName("premultiplied"),
            ValueLayout.JAVA_INT.withByteAlignment(4).withName("crop_x"),
            ValueLayout.JAVA_INT.withByteAlignment(4).withName("crop_y"),
            ValueLayout.JAVA_INT.withByteAlignment(4).withName("crop_width"),
            ValueLayout.JAVA_INT.withByteAlignment(4).withName("crop_height"),
            ValueLayout.JAVA_INT.withByteAlignment(4).withName("sample_size")
        ).withByteAlignment(4L).withName("kdc_output")

        val byteSize: Long
            get() = layout.byteSize()

        fun allocate(allocator: SegmentAllocator): MemorySegment =
            allocator.allocate(layout)

        fun allocateArray(elementCount: Long, allocator: SegmentAllocator): MemorySegment =
            allocator.allocate(MemoryLayout.sequenceLayout(elementCount, layout))

        fun asSlice(array: MemorySegment, index: Long): MemorySegment =
            array.asSlice(byteSize * index)

        fun reinterpret(addr: MemorySegment): MemorySegment =
            addr.reinterpret(byteSize)

        fun reinterpret(addr: MemorySegment, elementCount: Long): MemorySegment =
            addr.reinterpret(byteSize * elementCount)

    } // End companion object

    val frame_VH: VarHandle = layout.varHandle(groupElement("frame"))

    @Suppress("UNCHECKED_CAST")
    fun frame(segment: MemorySegment): Int =
        frame_VH.get(segment, 0L) as Int

    fun frame(segment: MemorySegment, value: Int) =
        frame_VH.set(segment, 0L, value)

    val max_width_VH: VarHandle = layout.varHandle(groupElement("max_width"))

    @Suppress("UNCHECKED_CAST")
    fun max_width(segment: MemorySegment): Int =
        max_width_VH.get(segment, 0L) as Int

    fun max_width(segment: MemorySegment, value: Int) =
        max_width_VH.set(segment, 0L, value)

    val max_height_VH: VarHandle = layout.varHandle(groupElement("max_height"))

    @Suppress("UNCHECKED_CAST")
    fun max_height(segment: MemorySegment): Int =
        max_height_VH.get(segment, 0L) as Int

    fun max_height(segment: MemorySegment, value: Int) =
        max_height_VH.set(segment, 0L, value)

    val premultiplied_VH: VarHandle = layout.varHandle(groupElement("premultiplied"))

    @Suppress("UNCHECKED_CAST")
    fun premultiplied(segment: MemorySegment): Int =
        premultiplied_VH.get(segment, 0L) as Int

    fun premultiplied(segment: MemorySegment, value: Int) =
        premultiplied_VH.set(segment, 0L, value)

    val crop_x_VH: VarHandle = layout.varHandle(groupElement("crop_x"))

    @Suppress("UNCHECKED_CAST")
    fun crop_x(segment: MemorySegment): Int =
        crop_x_VH.get(segment, 0L) as Int

    fun crop_x(segment: MemorySegment, value: Int) =
        crop_x_VH.set(segment, 0L, value)

    val crop_y_VH: VarHandle = layout.varHandle(groupElement("crop_y"))

    @Suppress("UNCHECKED_CAST")
    fun crop_y(segment: MemorySegment): Int =
        crop_y_VH.get(segment, 0L) as Int

    fun crop_y(segment: MemorySegment, value: Int) =
        crop_y_VH.set(segment, 0L, value)

    val crop_width_VH: VarHandle = layout.varHandle(groupElement("crop_width"))

    @Suppress("UNCHECKED_CAST")
    fun crop_width(segment: MemorySegment): Int =
        crop_width_VH.get(segment, 0L) as Int

    fun crop_width(segment: MemorySegment, value: Int) =
        crop_width_VH.set(segment, 0L, value)

    val crop_height_VH: VarHandle = layout.varHandle(groupElement("crop_height"))

    @Suppress("UNCHECKED_CAST")
    fun crop_height(segment: MemorySegment): Int =
        crop_height_VH.get(segment, 0L) as Int

    fun crop_height(segment: MemorySegment, value: Int) =
        crop_height_VH.set(segment, 0L, value)

    val sample_size_VH: VarHandle = layout.varHandle(groupElement("sample_size"))

    @Suppress("UNCHECKED_CAST")
    fun sample_size(segment: MemorySegment): Int =
        sample_size_VH.get(segment, 0L) as Int

    fun sample_size(segment: MemorySegment, value: Int) =
        sample_size_VH.set(segment, 0L, value)
} // End class

/**
 * {@snippet lang=c : STRUCT kdc_planes
 */
class kdc_planes {
    companion object {
        val layout: GroupLayout = MemoryLayout.structLayout(
            ValueLayout.JAVA_INT.withByteAlignment(4).withName("chroma"),
            ValueLayout.JAVA_INT.withByteAlignment(4).withName("chroma_width"),
            ValueLayout.JAVA_INT.withByteAlignment(4).withName("chroma_height"),
            ValueLayout.JAVA_INT.withByteAlignment(4).withName("stride_y"),
            ValueLayout.JAVA_INT.withByteAlignment(4).withName("stride_u"),
            ValueLayout.JAVA_INT.withByteAlignment(4).withName("stride_v")
        ).withByteAlignment(4L).withName("kdc_planes")

        val byteSize: Long
            get() = layout.byteSize()

        fun allocate(allocator: SegmentAllocator): MemorySegment =
            allocator.allocate(layout)

        fun allocateArray(elementCount: Long, allocator: SegmentAllocator): MemorySegment =
            allocator.allocate(MemoryLayout.sequenceLayout(elementCount, layout))

        fun asSlice(array: MemorySegment, index: Long): MemorySegment =
            array.asSlice(byteSize * index)

        fun reinterpret(addr: MemorySegment): MemorySegment =
            addr.reinterpret(byteSize)

        fun reinterpret(addr: MemorySegment, elementCount: Long): MemorySegment =
            addr.reinterpret(byteSize * elementCount)

    } // End companion object

    val chroma_VH: VarHandle = layout.varHandle(groupElement("chroma"))

    @Suppress("UNCHECKED_CAST")
    fun chroma(segment: MemorySegment): Int =
        chroma_VH.get(segment, 0L) as Int

    fun chroma(segment: MemorySegment, value: Int) =
        chroma_VH.set(segment, 0L, value)

    val chroma_width_VH: VarHandle = layout.varHandle(groupElement("chroma_width"))

    @Suppress("UNCHECKED_CAST")
    fun chroma_width(segment: MemorySegment): Int =
        chroma_width_VH.get(segment, 0L) as Int

    fun chroma_width(segment: MemorySegment, value: Int) =
        chroma_width_VH.set(segment, 0L, value)

    val chroma_height_VH: VarHandle = layout.varHandle(groupElement("chroma_height"))

    @Suppress("UNCHECKED_CAST")
    fun chroma_height(segment: MemorySegment): Int =
        chroma_height_VH.get(segment, 0L) as Int

    fun chroma_height(segment: MemorySegment, value: Int) =
        chroma_height_VH.set(segment, 0L, value)

    val stride_y_VH: VarHandle = layout.varHandle(groupElement("stride_y"))

    @Suppress("UNCHECKED_CAST")
    fun stride_y(segment: MemorySegment): Int =
        stride_y_VH.get(segment, 0L) as Int

    fun stride_y(segment: MemorySegment, value: Int) =
        stride_y_VH.set(segment, 0L, value)

    val stride_u_VH: VarHandle = layout.varHandle(groupElement("stride_u"))

    @Suppress("UNCHECKED_CAST")
    fun stride_u(segment: MemorySegment): Int =
        stride_u_VH.get(segment, 0L) as Int

    fun stride_u(segment: MemorySegment, value: Int) =
        stride_u_VH.set(segment, 0L, value)

    val stride_v_VH: VarHandle = layout.varHandle(groupElement("stride_v"))

    @Suppress("UNCHECKED_CAST")
    fun stride_v(segment: MemorySegment): Int =
        stride_v_VH.get(segment, 0L) as Int

    fun stride_v(segment: MemorySegment, value: Int) =
        stride_v_VH.set(segment, 0L, value)
} // End class

/**
 * {@snippet lang=c : kdc_decoder_new (typedef kdc_decoder = Declared(kdc_decoder))*()
 */
private val kdc_decoder_new_DESC: FunctionDescriptor = FunctionDescriptor.of(ValueLayout.ADDRESS)
private val kdc_decoder_new_ADDR: MemorySegment by lazy { SymbolLookup.loaderLookup().find("kdc_decoder_new").orElseThrow() }
private val kdc_decoder_new_HANDLE: MethodHandle by lazy { Linker.nativeLinker().downcallHandle(kdc_decoder_new_ADDR, kdc_decoder_new_DESC) }

fun kdc_decoder_new(): MemorySegment {
    try {
        return kdc_decoder_new_HANDLE.invokeExact() as MemorySegment
    } catch (ex: Error) {
        throw ex
    } catch (ex: RuntimeException) {
        throw ex
    } catch (ex: Throwable) {
        throw AssertionError("should not reach here", ex)
    }
}

/**
 * {@snippet lang=c : kdc_decoder_free Void((typedef kdc_decoder = Declared(kdc_decoder))*)
 */
private val kdc_decoder_free_DESC: FunctionDescriptor = FunctionDescriptor.ofVoid(ValueLayout.ADDRESS)
private val kdc_decoder_free_ADDR: MemorySegment by lazy { SymbolLookup.loaderLookup().find("kdc_decoder_free").orElseThrow() }
private val kdc_decoder_free_HANDLE: MethodHandle by lazy { Linker.nativeLinker().downcallHandle(kdc_decoder_free_ADDR, kdc_decoder_free_DESC) }

fun kdc_decoder_free(arg0: MemorySegment): Unit {
    try {
        kdc_decoder_free_HANDLE.invokeExact(arg0)
    } catch (ex: Error) {
        throw ex
    } catch (ex: RuntimeException) {
        throw ex
    } catch (ex: Throwable) {
        throw AssertionError("should not reach here", ex)
    }
}

/**
 * {@snippet lang=c : kdc_decoder_push Declared(kdc_status)((typedef kdc_decoder = Declared(kdc_decoder))*,(typedef uint8_t = UNSIGNED = Char)*,UNSIGNED = Long)
 */
private val kdc_decoder_push_DESC: FunctionDescriptor = FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG)
private val kdc_decoder_push_ADDR: MemorySegment by lazy { SymbolLookup.loaderLookup().find("kdc_decoder_push").orElseThrow() }
private val kdc_decoder_push_HANDLE: MethodHandle by lazy { Linker.nativeLinker().downcallHandle(kdc_decoder_push_ADDR, kdc_decoder_push_DESC) }

fun kdc_decoder_push(arg0: MemorySegment, arg1: MemorySegment, arg2: Long): kdc_status {
    try {
        return kdc_status.fromValue(Integer.toUnsignedLong(kdc_decoder_push_HANDLE.invokeExact(arg0, arg1, arg2) as Int))
    } catch (ex: Error) {
        throw ex
    } catch (ex: RuntimeException) {
        throw ex
    } catch (ex: Throwable) {
        throw AssertionError("should not reach here", ex)
    }
}

/**
 * {@snippet lang=c : kdc_decoder_eof Void((typedef kdc_decoder = Declared(kdc_decoder))*)
 */
private val kdc_decoder_eof_DESC: FunctionDescriptor = FunctionDescriptor.ofVoid(ValueLayout.ADDRESS)
private val kdc_decoder_eof_ADDR: MemorySegment by lazy { SymbolLookup.loaderLookup().find("kdc_decoder_eof").orElseThrow() }
private val kdc_decoder_eof_HANDLE: MethodHandle by lazy { Linker.nativeLinker().downcallHandle(kdc_decoder_eof_ADDR, kdc_decoder_eof_DESC) }

fun kdc_decoder_eof(arg0: MemorySegment): Unit {
    try {
        kdc_decoder_eof_HANDLE.invokeExact(arg0)
    } catch (ex: Error) {
        throw ex
    } catch (ex: RuntimeException) {
        throw ex
    } catch (ex: Throwable) {
        throw AssertionError("should not reach here", ex)
    }
}

/**
 * {@snippet lang=c : kdc_decoder_info Declared(kdc_status)((typedef kdc_decoder = Declared(kdc_decoder))*,(typedef kdc_info = Declared(kdc_info))*)
 */
private val kdc_decoder_info_DESC: FunctionDescriptor = FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS)
private val kdc_decoder_info_ADDR: MemorySegment by lazy { SymbolLookup.loaderLookup().find("kdc_decoder_info").orElseThrow() }
private val kdc_decoder_info_HANDLE: MethodHandle by lazy { Linker.nativeLinker().downcallHandle(kdc_decoder_info_ADDR, kdc_decoder_info_DESC) }

fun kdc_decoder_info(arg0: MemorySegment, arg1: MemorySegment): kdc_status {
    try {
        return kdc_status.fromValue(Integer.toUnsignedLong(kdc_decoder_info_HANDLE.invokeExact(arg0, arg1) as Int))
    } catch (ex: Error) {
        throw ex
    } catch (ex: RuntimeException) {
        throw ex
    } catch (ex: Throwable) {
        throw AssertionError("should not reach here", ex)
    }
}

/**
 * {@snippet lang=c : kdc_decoder_profile Declared(kdc_status)((typedef kdc_decoder = Declared(kdc_decoder))*,(typedef uint8_t = UNSIGNED = Char)*,UNSIGNED = Long,(typedef size_t = UNSIGNED = Long)*)
 */
private val kdc_decoder_profile_DESC: FunctionDescriptor = FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS)
private val kdc_decoder_profile_ADDR: MemorySegment by lazy { SymbolLookup.loaderLookup().find("kdc_decoder_profile").orElseThrow() }
private val kdc_decoder_profile_HANDLE: MethodHandle by lazy { Linker.nativeLinker().downcallHandle(kdc_decoder_profile_ADDR, kdc_decoder_profile_DESC) }

fun kdc_decoder_profile(arg0: MemorySegment, arg1: MemorySegment, arg2: Long, arg3: MemorySegment): kdc_status {
    try {
        return kdc_status.fromValue(Integer.toUnsignedLong(kdc_decoder_profile_HANDLE.invokeExact(arg0, arg1, arg2, arg3) as Int))
    } catch (ex: Error) {
        throw ex
    } catch (ex: RuntimeException) {
        throw ex
    } catch (ex: Throwable) {
        throw AssertionError("should not reach here", ex)
    }
}

/**
 * {@snippet lang=c : kdc_decoder_frame Declared(kdc_status)((typedef kdc_decoder = Declared(kdc_decoder))*,Int,(typedef kdc_frame = Declared(kdc_frame))*)
 */
private val kdc_decoder_frame_DESC: FunctionDescriptor = FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS)
private val kdc_decoder_frame_ADDR: MemorySegment by lazy { SymbolLookup.loaderLookup().find("kdc_decoder_frame").orElseThrow() }
private val kdc_decoder_frame_HANDLE: MethodHandle by lazy { Linker.nativeLinker().downcallHandle(kdc_decoder_frame_ADDR, kdc_decoder_frame_DESC) }

fun kdc_decoder_frame(arg0: MemorySegment, arg1: Int, arg2: MemorySegment): kdc_status {
    try {
        return kdc_status.fromValue(Integer.toUnsignedLong(kdc_decoder_frame_HANDLE.invokeExact(arg0, arg1, arg2) as Int))
    } catch (ex: Error) {
        throw ex
    } catch (ex: RuntimeException) {
        throw ex
    } catch (ex: Throwable) {
        throw AssertionError("should not reach here", ex)
    }
}

/**
 * {@snippet lang=c : kdc_decoder_planes Declared(kdc_status)((typedef kdc_decoder = Declared(kdc_decoder))*,(typedef kdc_planes = Declared(kdc_planes))*)
 */
private val kdc_decoder_planes_DESC: FunctionDescriptor = FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS)
private val kdc_decoder_planes_ADDR: MemorySegment by lazy { SymbolLookup.loaderLookup().find("kdc_decoder_planes").orElseThrow() }
private val kdc_decoder_planes_HANDLE: MethodHandle by lazy { Linker.nativeLinker().downcallHandle(kdc_decoder_planes_ADDR, kdc_decoder_planes_DESC) }

fun kdc_decoder_planes(arg0: MemorySegment, arg1: MemorySegment): kdc_status {
    try {
        return kdc_status.fromValue(Integer.toUnsignedLong(kdc_decoder_planes_HANDLE.invokeExact(arg0, arg1) as Int))
    } catch (ex: Error) {
        throw ex
    } catch (ex: RuntimeException) {
        throw ex
    } catch (ex: Throwable) {
        throw AssertionError("should not reach here", ex)
    }
}

/**
 * {@snippet lang=c : kdc_decoder_configure Declared(kdc_status)((typedef kdc_decoder = Declared(kdc_decoder))*,(typedef kdc_output = Declared(kdc_output))*)
 */
private val kdc_decoder_configure_DESC: FunctionDescriptor = FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS)
private val kdc_decoder_configure_ADDR: MemorySegment by lazy { SymbolLookup.loaderLookup().find("kdc_decoder_configure").orElseThrow() }
private val kdc_decoder_configure_HANDLE: MethodHandle by lazy { Linker.nativeLinker().downcallHandle(kdc_decoder_configure_ADDR, kdc_decoder_configure_DESC) }

fun kdc_decoder_configure(arg0: MemorySegment, arg1: MemorySegment): kdc_status {
    try {
        return kdc_status.fromValue(Integer.toUnsignedLong(kdc_decoder_configure_HANDLE.invokeExact(arg0, arg1) as Int))
    } catch (ex: Error) {
        throw ex
    } catch (ex: RuntimeException) {
        throw ex
    } catch (ex: Throwable) {
        throw AssertionError("should not reach here", ex)
    }
}

/**
 * {@snippet lang=c : kdc_decoder_output_size Declared(kdc_status)((typedef kdc_decoder = Declared(kdc_decoder))*,(typedef int32_t = Int)*,(typedef int32_t = Int)*)
 */
private val kdc_decoder_output_size_DESC: FunctionDescriptor = FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS)
private val kdc_decoder_output_size_ADDR: MemorySegment by lazy { SymbolLookup.loaderLookup().find("kdc_decoder_output_size").orElseThrow() }
private val kdc_decoder_output_size_HANDLE: MethodHandle by lazy { Linker.nativeLinker().downcallHandle(kdc_decoder_output_size_ADDR, kdc_decoder_output_size_DESC) }

fun kdc_decoder_output_size(arg0: MemorySegment, arg1: MemorySegment, arg2: MemorySegment): kdc_status {
    try {
        return kdc_status.fromValue(Integer.toUnsignedLong(kdc_decoder_output_size_HANDLE.invokeExact(arg0, arg1, arg2) as Int))
    } catch (ex: Error) {
        throw ex
    } catch (ex: RuntimeException) {
        throw ex
    } catch (ex: Throwable) {
        throw AssertionError("should not reach here", ex)
    }
}

/**
 * {@snippet lang=c : kdc_decoder_read Declared(kdc_status)((typedef kdc_decoder = Declared(kdc_decoder))*,(typedef uint8_t = UNSIGNED = Char)*,UNSIGNED = Long,UNSIGNED = Long,Int,(typedef int32_t = Int)*)
 */
private val kdc_decoder_read_DESC: FunctionDescriptor = FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.ADDRESS)
private val kdc_decoder_read_ADDR: MemorySegment by lazy { SymbolLookup.loaderLookup().find("kdc_decoder_read").orElseThrow() }
private val kdc_decoder_read_HANDLE: MethodHandle by lazy { Linker.nativeLinker().downcallHandle(kdc_decoder_read_ADDR, kdc_decoder_read_DESC) }

fun kdc_decoder_read(arg0: MemorySegment, arg1: MemorySegment, arg2: Long, arg3: Long, arg4: Int, arg5: MemorySegment): kdc_status {
    try {
        return kdc_status.fromValue(Integer.toUnsignedLong(kdc_decoder_read_HANDLE.invokeExact(arg0, arg1, arg2, arg3, arg4, arg5) as Int))
    } catch (ex: Error) {
        throw ex
    } catch (ex: RuntimeException) {
        throw ex
    } catch (ex: Throwable) {
        throw AssertionError("should not reach here", ex)
    }
}

/**
 * {@snippet lang=c : kdc_decoder_read_planes Declared(kdc_status)((typedef kdc_decoder = Declared(kdc_decoder))*,(typedef uint8_t = UNSIGNED = Char)*,UNSIGNED = Long,(typedef uint8_t = UNSIGNED = Char)*,UNSIGNED = Long,(typedef uint8_t = UNSIGNED = Char)*,UNSIGNED = Long)
 */
private val kdc_decoder_read_planes_DESC: FunctionDescriptor = FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG)
private val kdc_decoder_read_planes_ADDR: MemorySegment by lazy { SymbolLookup.loaderLookup().find("kdc_decoder_read_planes").orElseThrow() }
private val kdc_decoder_read_planes_HANDLE: MethodHandle by lazy { Linker.nativeLinker().downcallHandle(kdc_decoder_read_planes_ADDR, kdc_decoder_read_planes_DESC) }

fun kdc_decoder_read_planes(arg0: MemorySegment, arg1: MemorySegment, arg2: Long, arg3: MemorySegment, arg4: Long, arg5: MemorySegment, arg6: Long): kdc_status {
    try {
        return kdc_status.fromValue(Integer.toUnsignedLong(kdc_decoder_read_planes_HANDLE.invokeExact(arg0, arg1, arg2, arg3, arg4, arg5, arg6) as Int))
    } catch (ex: Error) {
        throw ex
    } catch (ex: RuntimeException) {
        throw ex
    } catch (ex: Throwable) {
        throw AssertionError("should not reach here", ex)
    }
}

/**
 * {@snippet lang=c : kdc_encoder_new (typedef kdc_encoder = Declared(kdc_encoder))*(Int,Int,Int,Int,(typedef uint8_t = UNSIGNED = Char)*,UNSIGNED = Long,(typedef int32_t = Int)*,Int)
 */
private val kdc_encoder_new_DESC: FunctionDescriptor = FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)
private val kdc_encoder_new_ADDR: MemorySegment by lazy { SymbolLookup.loaderLookup().find("kdc_encoder_new").orElseThrow() }
private val kdc_encoder_new_HANDLE: MethodHandle by lazy { Linker.nativeLinker().downcallHandle(kdc_encoder_new_ADDR, kdc_encoder_new_DESC) }

fun kdc_encoder_new(arg0: Int, arg1: Int, arg2: Int, arg3: Int, arg4: MemorySegment, arg5: Long, arg6: MemorySegment, arg7: Int): MemorySegment {
    try {
        return kdc_encoder_new_HANDLE.invokeExact(arg0, arg1, arg2, arg3, arg4, arg5, arg6, arg7) as MemorySegment
    } catch (ex: Error) {
        throw ex
    } catch (ex: RuntimeException) {
        throw ex
    } catch (ex: Throwable) {
        throw AssertionError("should not reach here", ex)
    }
}

/**
 * {@snippet lang=c : kdc_encoder_write Declared(kdc_status)((typedef kdc_encoder = Declared(kdc_encoder))*,(typedef uint8_t = UNSIGNED = Char)*,UNSIGNED = Long,UNSIGNED = Long,Int)
 */
private val kdc_encoder_write_DESC: FunctionDescriptor = FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT)
private val kdc_encoder_write_ADDR: MemorySegment by lazy { SymbolLookup.loaderLookup().find("kdc_encoder_write").orElseThrow() }
private val kdc_encoder_write_HANDLE: MethodHandle by lazy { Linker.nativeLinker().downcallHandle(kdc_encoder_write_ADDR, kdc_encoder_write_DESC) }

fun kdc_encoder_write(arg0: MemorySegment, arg1: MemorySegment, arg2: Long, arg3: Long, arg4: Int): kdc_status {
    try {
        return kdc_status.fromValue(Integer.toUnsignedLong(kdc_encoder_write_HANDLE.invokeExact(arg0, arg1, arg2, arg3, arg4) as Int))
    } catch (ex: Error) {
        throw ex
    } catch (ex: RuntimeException) {
        throw ex
    } catch (ex: Throwable) {
        throw AssertionError("should not reach here", ex)
    }
}

/**
 * {@snippet lang=c : kdc_encoder_read Declared(kdc_status)((typedef kdc_encoder = Declared(kdc_encoder))*,(typedef uint8_t = UNSIGNED = Char)*,UNSIGNED = Long,(typedef size_t = UNSIGNED = Long)*)
 */
private val kdc_encoder_read_DESC: FunctionDescriptor = FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS)
private val kdc_encoder_read_ADDR: MemorySegment by lazy { SymbolLookup.loaderLookup().find("kdc_encoder_read").orElseThrow() }
private val kdc_encoder_read_HANDLE: MethodHandle by lazy { Linker.nativeLinker().downcallHandle(kdc_encoder_read_ADDR, kdc_encoder_read_DESC) }

fun kdc_encoder_read(arg0: MemorySegment, arg1: MemorySegment, arg2: Long, arg3: MemorySegment): kdc_status {
    try {
        return kdc_status.fromValue(Integer.toUnsignedLong(kdc_encoder_read_HANDLE.invokeExact(arg0, arg1, arg2, arg3) as Int))
    } catch (ex: Error) {
        throw ex
    } catch (ex: RuntimeException) {
        throw ex
    } catch (ex: Throwable) {
        throw AssertionError("should not reach here", ex)
    }
}

/**
 * {@snippet lang=c : kdc_encoder_finish Declared(kdc_status)((typedef kdc_encoder = Declared(kdc_encoder))*)
 */
private val kdc_encoder_finish_DESC: FunctionDescriptor = FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS)
private val kdc_encoder_finish_ADDR: MemorySegment by lazy { SymbolLookup.loaderLookup().find("kdc_encoder_finish").orElseThrow() }
private val kdc_encoder_finish_HANDLE: MethodHandle by lazy { Linker.nativeLinker().downcallHandle(kdc_encoder_finish_ADDR, kdc_encoder_finish_DESC) }

fun kdc_encoder_finish(arg0: MemorySegment): kdc_status {
    try {
        return kdc_status.fromValue(Integer.toUnsignedLong(kdc_encoder_finish_HANDLE.invokeExact(arg0) as Int))
    } catch (ex: Error) {
        throw ex
    } catch (ex: RuntimeException) {
        throw ex
    } catch (ex: Throwable) {
        throw AssertionError("should not reach here", ex)
    }
}

/**
 * {@snippet lang=c : kdc_encoder_free Void((typedef kdc_encoder = Declared(kdc_encoder))*)
 */
private val kdc_encoder_free_DESC: FunctionDescriptor = FunctionDescriptor.ofVoid(ValueLayout.ADDRESS)
private val kdc_encoder_free_ADDR: MemorySegment by lazy { SymbolLookup.loaderLookup().find("kdc_encoder_free").orElseThrow() }
private val kdc_encoder_free_HANDLE: MethodHandle by lazy { Linker.nativeLinker().downcallHandle(kdc_encoder_free_ADDR, kdc_encoder_free_DESC) }

fun kdc_encoder_free(arg0: MemorySegment): Unit {
    try {
        kdc_encoder_free_HANDLE.invokeExact(arg0)
    } catch (ex: Error) {
        throw ex
    } catch (ex: RuntimeException) {
        throw ex
    } catch (ex: Throwable) {
        throw AssertionError("should not reach here", ex)
    }
}
