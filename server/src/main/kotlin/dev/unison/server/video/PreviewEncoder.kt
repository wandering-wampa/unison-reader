package dev.unison.server.video

internal object PreviewEncoder {
    enum class Engine { CUDA, NVENC, CPU }

    fun engine(enabled: Boolean, video: PreviewSource?, burn: Boolean): Engine {
        if (!enabled || video == null) return Engine.CPU
        if (burn || video.width < 2 || video.height < 2) return Engine.NVENC
        val compatible = when (video.codec) {
            "av1", "hevc" -> video.pixelFormat in setOf("yuv420p", "yuv420p10le")
            "h264" -> video.pixelFormat == "yuv420p"
            else -> false
        }
        return if (compatible) Engine.CUDA else Engine.NVENC
    }

    fun inputArgs(engine: Engine, video: PreviewSource?): List<String> {
        if (engine != Engine.CUDA) return emptyList()
        // FFmpeg 4.4 defaults to libdav1d, which cannot supply CUDA frames.
        val decoder = if (video?.codec == "av1") listOf("-c:v", "av1") else emptyList()
        return listOf("-hwaccel", "cuda", "-hwaccel_output_format", "cuda") + decoder
    }

    fun toneMap(video: PreviewSource?) = video?.transfer in setOf("smpte2084", "arib-std-b67")

    fun filter(engine: Engine, video: PreviewSource?, width: Int, height: Int): String {
        val scale = if (engine == Engine.CUDA) {
            val v = requireNotNull(video)
            val (w, h) = PreviewRung(height, width, 0).dimensions(v)
            val size = "$w:$h"
            val format = if (v.pixelFormat == "yuv420p10le") "p010le" else "nv12"
            "scale_cuda=$size:interp_algo=bilinear,hwdownload,format=$format"
        } else {
            "scale=w='min(iw,$width)':h='min(ih,$height)':force_original_aspect_ratio=decrease:force_divisible_by=2:flags=fast_bilinear"
        }
        if (!toneMap(video)) return "$scale,fps=24,format=yuv420p"
        // Keep precision through linearization. Only convert to 8-bit after mapping to SDR.
        return "$scale,fps=24,format=yuv420p10le,zscale=t=linear:npl=100,format=gbrpf32le," +
            "zscale=p=bt709,tonemap=tonemap=mobius:desat=2,zscale=t=bt709:m=bt709:r=tv,format=yuv420p"
    }

    fun colorArgs(video: PreviewSource?) = if (toneMap(video))
        listOf("-color_primaries", "bt709", "-color_trc", "bt709", "-colorspace", "bt709", "-color_range", "tv")
    else emptyList()

    fun fallback(engine: Engine): Engine? = when (engine) {
        Engine.CUDA -> Engine.NVENC
        Engine.NVENC -> Engine.CPU
        Engine.CPU -> null
    }

    fun videoArgs(nvidia: Boolean, rate: Int): List<String> = if (nvidia) {
        listOf(
            "-c:v", "h264_nvenc", "-preset", "p4", "-tune", "hq", "-rc", "vbr",
            "-cq", "21", "-b:v", "${rate}k", "-maxrate", "${rate}k", "-bufsize", "${rate * 2}k",
            "-pix_fmt", "yuv420p", "-g", "96", "-bf", "0", "-no-scenecut", "1",
            "-forced-idr", "1", "-force_key_frames", "expr:gte(t,n_forced*4)",
        )
    } else {
        listOf(
            "-c:v", "libx264", "-threads", "2", "-preset", "ultrafast",
            "-crf", "21", "-maxrate", "${rate}k", "-bufsize", "${rate * 2}k",
            "-g", "96", "-sc_threshold", "0",
        )
    }
}
