package dev.unison.server.video

internal data class PreviewGpuStats(
    val encodePct: Int = -1,
    val decodePct: Int = -1,
    val memoryMiB: Int = -1,
    val totalMiB: Int = -1,
    val tempC: Int = -1,
    val load: Int = -1,
    val name: String = "",
)

internal object PreviewGpu {
    private const val CACHE_NANOS = 3_000_000_000L
    // The first query after the laptop GPU enters its low-power state can take over 1.5 s.
    private const val TIMEOUT_MILLIS = 3_500L
    private val unknown = PreviewGpuStats()
    private var cachedAt = 0L
    private var cached = unknown

    @Synchronized
    fun snapshot(): PreviewGpuStats {
        if (System.getenv("UNISON_PREVIEW_NVENC") != "1") return unknown
        val now = System.nanoTime()
        if (cachedAt != 0L && now - cachedAt < CACHE_NANOS) return cached

        cached = readGpu()
        cachedAt = System.nanoTime()
        return cached
    }

    internal fun parse(line: String): PreviewGpuStats {
        val fields = line.split(',').map { it.trim() }
        if (fields.size != 5 && fields.size != 7) return unknown
        val values = fields.take(5).map { it.toIntOrNull() ?: return unknown }
        if (values.any { it < 0 }) return unknown
        return PreviewGpuStats(
            encodePct = values[0].coerceAtMost(100),
            decodePct = values[1].coerceAtMost(100),
            memoryMiB = values[2].coerceAtMost(1_048_576),
            totalMiB = values[3].coerceAtMost(1_048_576),
            tempC = values[4].coerceAtMost(150),
            load = fields.getOrNull(5)?.toIntOrNull()?.coerceIn(0, 100) ?: -1,
            name = fields.getOrNull(6).orEmpty(),
        )
    }

    private fun readGpu(): PreviewGpuStats {
        var process: Process? = null
        return try {
            process = ProcessBuilder(
                "nvidia-smi", "--id=0",
                "--query-gpu=utilization.encoder,utilization.decoder,memory.used,memory.total,temperature.gpu,utilization.gpu,name",
                "--format=csv,noheader,nounits",
            ).redirectErrorStream(true).start()
            if (!process.waitFor(TIMEOUT_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                process.waitFor(100, java.util.concurrent.TimeUnit.MILLISECONDS)
                unknown
            } else if (process.exitValue() != 0) {
                unknown
            } else {
                parse(process.inputStream.bufferedReader().use { it.readLine() ?: "" })
            }
        } catch (_: Exception) {
            unknown
        } finally {
            if (process?.isAlive == true) {
                process.destroyForcibly()
                try { process.waitFor(100, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: Exception) { }
            }
        }
    }
}
