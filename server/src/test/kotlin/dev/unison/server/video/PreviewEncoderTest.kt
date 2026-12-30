package dev.unison.server.video

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertEquals

class PreviewEncoderTest {
    private fun source(
        codec: String = "h264",
        pixelFormat: String = "yuv420p",
        width: Int = 1920,
        height: Int = 1080,
        transfer: String = "",
    ) = PreviewSource("mkv", codec, pixelFormat, "Main", width, height, 5000, 1, transfer)

    @Test
    fun selectsCudaForSupportedInputsAndNvencForUnsupportedOrBurnedInputs() {
        assertEquals(PreviewEncoder.Engine.CUDA, PreviewEncoder.engine(true, source(), burn = false))
        assertEquals(PreviewEncoder.Engine.CUDA, PreviewEncoder.engine(true,
            source(codec = "hevc", pixelFormat = "yuv420p10le"), burn = false))
        assertEquals(PreviewEncoder.Engine.CUDA, PreviewEncoder.engine(true,
            source(codec = "av1", pixelFormat = "yuv420p"), burn = false))
        assertEquals(PreviewEncoder.Engine.NVENC, PreviewEncoder.engine(true, source(), burn = true))
        assertEquals(PreviewEncoder.Engine.NVENC, PreviewEncoder.engine(true,
            source(codec = "h264", pixelFormat = "yuv420p10le"), burn = false))
        assertEquals(PreviewEncoder.Engine.CPU, PreviewEncoder.engine(false, source(), burn = false))
        assertEquals(PreviewEncoder.Engine.CPU, PreviewEncoder.engine(true, null, burn = false))
    }

    @Test
    fun fallsBackCudaToNvencToCpu() {
        assertEquals(PreviewEncoder.Engine.NVENC, PreviewEncoder.fallback(PreviewEncoder.Engine.CUDA))
        assertEquals(PreviewEncoder.Engine.CPU, PreviewEncoder.fallback(PreviewEncoder.Engine.NVENC))
        assertNull(PreviewEncoder.fallback(PreviewEncoder.Engine.CPU))
    }

    @Test
    fun cudaInputSelectsAv1DecoderOnlyForAv1() {
        assertEquals(
            listOf("-hwaccel", "cuda", "-hwaccel_output_format", "cuda", "-c:v", "av1"),
            PreviewEncoder.inputArgs(PreviewEncoder.Engine.CUDA, source(codec = "av1")),
        )
        assertEquals(
            listOf("-hwaccel", "cuda", "-hwaccel_output_format", "cuda"),
            PreviewEncoder.inputArgs(PreviewEncoder.Engine.CUDA, source()),
        )
        assertEquals(emptyList(), PreviewEncoder.inputArgs(PreviewEncoder.Engine.NVENC, source(codec = "av1")))
    }

    @Test
    fun cudaFilterPreservesEightAndTenBitDownloadFormatsAndScaleLimits() {
        val eightBit = PreviewEncoder.filter(PreviewEncoder.Engine.CUDA, source(width = 3840, height = 2160), 1920, 1080)
        assertTrue(eightBit.startsWith("scale_cuda=1920:1080:interp_algo=bilinear,hwdownload,format=nv12"))
        val tenBit = PreviewEncoder.filter(PreviewEncoder.Engine.CUDA,
            source(codec = "hevc", pixelFormat = "yuv420p10le", width = 1920, height = 1080), 1280, 720)
        assertTrue(tenBit.startsWith("scale_cuda=1280:720:interp_algo=bilinear,hwdownload,format=p010le"))
        assertFalse(PreviewEncoder.filter(PreviewEncoder.Engine.CUDA, source(), 2560, 1440).contains("scale_cuda=2560:1440"))
    }

    @Test
    fun hdrSourcesToneMapToSdrAndSetOutputColorMetadata() {
        val hdr = source(transfer = "smpte2084")
        assertTrue(PreviewEncoder.toneMap(hdr))
        assertTrue(PreviewEncoder.filter(PreviewEncoder.Engine.CPU, hdr, 1280, 720).contains("tonemap=tonemap=mobius"))
        assertEquals(
            listOf("-color_primaries", "bt709", "-color_trc", "bt709", "-colorspace", "bt709", "-color_range", "tv"),
            PreviewEncoder.colorArgs(hdr),
        )
        assertFalse(PreviewEncoder.toneMap(source()))
        assertEquals(emptyList(), PreviewEncoder.colorArgs(source()))
    }

    @Test
    fun cpuArgumentsMatchExistingPreviewEncoder() {
        assertEquals(
            listOf(
                "-c:v", "libx264", "-threads", "2", "-preset", "ultrafast",
                "-crf", "21", "-maxrate", "3200k", "-bufsize", "6400k",
                "-g", "96", "-sc_threshold", "0",
            ),
            PreviewEncoder.videoArgs(nvidia = false, rate = 3200),
        )
    }

    @Test
    fun nvidiaArgumentsUseRequestedSettingsAndRate() {
        assertEquals(
            listOf(
                "-c:v", "h264_nvenc", "-preset", "p4", "-tune", "hq", "-rc", "vbr",
                "-cq", "21", "-b:v", "1600k", "-maxrate", "1600k", "-bufsize", "3200k",
                "-pix_fmt", "yuv420p", "-g", "96", "-bf", "0", "-no-scenecut", "1",
                "-forced-idr", "1", "-force_key_frames", "expr:gte(t,n_forced*4)",
            ),
            PreviewEncoder.videoArgs(nvidia = true, rate = 1600),
        )
    }
}
