# Copyright 2016 Google Inc.
# Use of the adapted Skia recipes is governed by LICENSES/Skia-BSD.txt.
# Source lists transcribed from Skia third_party/{libpng,libjpeg-turbo,libwebp,zlib}/BUILD.gn.
# Original recipe hashes and configuration provenance: dependencies.lock.json.
# No globbing: new upstream sources cannot silently enter the build.

set(PNG_SOURCES
    png.c pngerror.c pngget.c pngmem.c pngpread.c pngread.c pngrio.c
    pngrtran.c pngrutil.c pngset.c pngtrans.c pngwio.c pngwrite.c pngwtran.c pngwutil.c)
set(PNG_ARM_SOURCES arm/arm_init.c arm/filter_neon_intrinsics.c arm/palette_neon_intrinsics.c)
set(PNG_X86_SOURCES intel/filter_sse2_intrinsics.c intel/intel_init.c)

set(JPEG16_SOURCES
    src/jcapistd.c src/jccolor.c src/jcdiffct.c src/jclossls.c src/jcmainct.c
    src/jcprepct.c src/jcsample.c src/jdapistd.c src/jdcolor.c src/jddiffct.c
    src/jdlossls.c src/jdmainct.c src/jdpostct.c src/jdsample.c src/jutils.c)
set(JPEG12_SOURCES ${JPEG16_SOURCES}
    src/jccoefct.c src/jcdctmgr.c src/jdcoefct.c src/jddctmgr.c src/jdmerge.c
    src/jfdctfst.c src/jfdctint.c src/jidctflt.c src/jidctfst.c src/jidctint.c
    src/jidctred.c src/jquant1.c src/jquant2.c)
set(JPEG8_SOURCES ${JPEG12_SOURCES}
    src/jaricom.c src/jcapimin.c src/jcarith.c src/jchuff.c src/jcicc.c
    src/jcinit.c src/jclhuff.c src/jcmarker.c src/jcmaster.c src/jcomapi.c
    src/jcparam.c src/jcphuff.c src/jctrans.c src/jdapimin.c src/jdarith.c
    src/jdatadst.c src/jdatasrc.c src/jdhuff.c src/jdicc.c src/jdinput.c
    src/jdlhuff.c src/jdmarker.c src/jdmaster.c src/jdphuff.c src/jdtrans.c
    src/jerror.c src/jfdctflt.c src/jmemmgr.c src/jmemnobs.c src/jpeg_nbits.c)
set(JPEG_ARM_SOURCES
    simd/arm/jccolor-neon.c simd/arm/jcgray-neon.c simd/arm/jcphuff-neon.c
    simd/arm/jcsample-neon.c simd/arm/jdcolor-neon.c simd/arm/jdmerge-neon.c
    simd/arm/jdsample-neon.c simd/arm/jfdctfst-neon.c simd/arm/jfdctint-neon.c
    simd/arm/jidctfst-neon.c simd/arm/jidctint-neon.c simd/arm/jidctred-neon.c
    simd/arm/jquanti-neon.c)
set(JPEG_ARM64_SOURCES simd/arm/aarch64/jchuff-neon.c simd/arm/aarch64/jsimd.c)
set(JPEG_ARM32_SOURCES simd/arm/aarch32/jchuff-neon.c simd/arm/aarch32/jsimd.c)

set(WEBP_SSE41_SOURCES
    src/dsp/alpha_processing_sse41.c src/dsp/dec_sse41.c src/dsp/enc_sse41.c
    src/dsp/lossless_enc_sse41.c src/dsp/lossless_sse41.c
    src/dsp/upsampling_sse41.c src/dsp/yuv_sse41.c)
set(WEBP_SOURCES
    sharpyuv/sharpyuv.c sharpyuv/sharpyuv_cpu.c sharpyuv/sharpyuv_csp.c
    sharpyuv/sharpyuv_dsp.c sharpyuv/sharpyuv_gamma.c sharpyuv/sharpyuv_neon.c
    sharpyuv/sharpyuv_sse2.c
    src/dec/alpha_dec.c src/dec/buffer_dec.c src/dec/frame_dec.c src/dec/idec_dec.c
    src/dec/io_dec.c src/dec/quant_dec.c src/dec/tree_dec.c src/dec/vp8_dec.c
    src/dec/vp8l_dec.c src/dec/webp_dec.c src/demux/anim_decode.c src/demux/demux.c
    src/dsp/alpha_processing.c src/dsp/alpha_processing_mips_dsp_r2.c
    src/dsp/alpha_processing_neon.c src/dsp/alpha_processing_sse2.c
    src/dsp/cost.c src/dsp/cost_mips32.c src/dsp/cost_mips_dsp_r2.c
    src/dsp/cost_neon.c src/dsp/cost_sse2.c src/dsp/cpu.c src/dsp/dec.c
    src/dsp/dec_clip_tables.c
    src/dsp/dec_mips32.c src/dsp/dec_mips_dsp_r2.c src/dsp/dec_msa.c
    src/dsp/dec_neon.c src/dsp/dec_sse2.c src/dsp/enc.c src/dsp/enc_mips32.c
    src/dsp/enc_mips_dsp_r2.c src/dsp/enc_msa.c src/dsp/enc_neon.c src/dsp/enc_sse2.c
    src/dsp/filters.c src/dsp/filters_mips_dsp_r2.c src/dsp/filters_msa.c
    src/dsp/filters_neon.c src/dsp/filters_sse2.c src/dsp/lossless.c
    src/dsp/lossless_enc.c src/dsp/lossless_enc_mips32.c src/dsp/lossless_enc_mips_dsp_r2.c
    src/dsp/lossless_enc_msa.c src/dsp/lossless_enc_neon.c src/dsp/lossless_enc_sse2.c
    src/dsp/lossless_mips_dsp_r2.c src/dsp/lossless_msa.c src/dsp/lossless_neon.c
    src/dsp/lossless_sse2.c src/dsp/rescaler.c src/dsp/rescaler_mips32.c
    src/dsp/rescaler_mips_dsp_r2.c src/dsp/rescaler_msa.c src/dsp/rescaler_neon.c
    src/dsp/rescaler_sse2.c src/dsp/ssim.c src/dsp/ssim_sse2.c
    src/dsp/upsampling.c src/dsp/upsampling_mips_dsp_r2.c src/dsp/upsampling_msa.c
    src/dsp/upsampling_neon.c src/dsp/upsampling_sse2.c src/dsp/yuv.c
    src/dsp/yuv_mips32.c src/dsp/yuv_mips_dsp_r2.c src/dsp/yuv_neon.c src/dsp/yuv_sse2.c
    src/enc/alpha_enc.c src/enc/analysis_enc.c src/enc/backward_references_cost_enc.c
    src/enc/backward_references_enc.c src/enc/config_enc.c src/enc/cost_enc.c
    src/enc/filter_enc.c src/enc/frame_enc.c src/enc/histogram_enc.c src/enc/iterator_enc.c
    src/enc/near_lossless_enc.c src/enc/picture_csp_enc.c src/enc/picture_enc.c
    src/enc/picture_psnr_enc.c src/enc/picture_rescale_enc.c src/enc/picture_tools_enc.c
    src/enc/predictor_enc.c src/enc/quant_enc.c src/enc/syntax_enc.c src/enc/token_enc.c
    src/enc/tree_enc.c src/enc/vp8l_enc.c src/enc/webp_enc.c
    src/mux/anim_encode.c src/mux/muxedit.c src/mux/muxinternal.c src/mux/muxread.c
    src/utils/bit_reader_utils.c src/utils/bit_writer_utils.c src/utils/color_cache_utils.c
    src/utils/filters_utils.c src/utils/huffman_encode_utils.c src/utils/huffman_utils.c
    src/utils/palette.c src/utils/quant_levels_dec_utils.c src/utils/quant_levels_utils.c
    src/utils/random_utils.c src/utils/rescaler_utils.c src/utils/thread_utils.c src/utils/utils.c)

set(ZLIB_SOURCES
    adler32.c compress.c cpu_features.c crc32.c deflate.c gzclose.c gzlib.c gzread.c
    gzwrite.c infback.c inffast.c inftrees.c trees.c uncompr.c zutil.c)
set(ZLIB_CHUNK_SOURCES contrib/optimizations/inffast_chunk.c contrib/optimizations/inflate.c)
set(ZLIB_ADLER_SOURCES adler32_simd.c)
set(ZLIB_CRC_ARM_SOURCES crc32_simd.c)
set(ZLIB_CRC_X86_SOURCES crc32_simd.c crc_folding.c)

# littleCMS2 (lcms2): TEST-ONLY oracle for the ICC compiler gate. Not a Skia
# recipe — hand-listed from the pinned upstream release (dependencies.lock.json),
# the src/ translation units verbatim. No globbing, same discipline as above.
set(LCMS_SOURCES
    src/cmsalpha.c src/cmscam02.c src/cmscgats.c src/cmscnvrt.c src/cmserr.c
    src/cmsgamma.c src/cmsgmt.c src/cmshalf.c src/cmsintrp.c src/cmsio0.c
    src/cmsio1.c src/cmslut.c src/cmsmd5.c src/cmsmtrx.c src/cmsnamed.c
    src/cmsopt.c src/cmspack.c src/cmspcs.c src/cmsplugin.c src/cmsps2.c
    src/cmssamp.c src/cmssm.c src/cmstypes.c src/cmsvirt.c src/cmswtpnt.c
    src/cmsxform.c)
