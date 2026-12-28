package io.localcodex.agent.runtime

import java.io.File
import java.net.URL
import java.net.HttpURLConnection
import java.security.MessageDigest
import java.nio.file.Files
import java.nio.file.StandardCopyOption

data class ModelAsset(val filename: String, val source: String, val expectedBytes: Long, val sha256: String)

data class ModelSpec(
    val id: String, val filename: String, val source: String, val expectedBytes: Long, val sha256: String,
    val label: String = id,
    val compatibility: String = "GenieX llama.cpp: требуется проверка на устройстве",
    val canLoad: Boolean = true,
    val reason: String = "Текстовая модель; запуск и скорость подтверждаются локальным тестом.",
    val license: String = "Apache-2.0",
    val additionalAssets: List<ModelAsset> = emptyList()
) {
    val assets: List<ModelAsset> get() = listOf(ModelAsset(filename, source, expectedBytes, sha256)) + additionalAssets
    val totalBytes: Long get() = assets.sumOf { it.expectedBytes }
}
object ModelCatalog {
    val qwen15b = ModelSpec("qwen2.5-1.5b-instruct-q4_k_m", "qwen2.5-1.5b-instruct-q4_k_m.gguf",
        "https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/dd26da440ef0330c47919d1ecae0966d24022222/qwen2.5-1.5b-instruct-q4_k_m.gguf",
        1117320736L, "6a1a2eb6d15622bf3c96857206351ba97e1af16c30d7a74ee38970e434e9407e", label = "Qwen2.5 1.5B Q4_K_M")
    val qwen4b = ModelSpec("qwen3-4b-instruct-2507-q3_k_s", "Qwen3-4B-Instruct-2507-Q3_K_S.gguf",
        "https://huggingface.co/unsloth/Qwen3-4B-Instruct-2507-GGUF/resolve/a06e946bb6b655725eafa393f4a9745d460374c9/Qwen3-4B-Instruct-2507-Q3_K_S.gguf",
        1886997600L, "0ce20058cc0ed6b6c9213bb383589327e458c12ffce0842fc96867042d669c75", label = "Qwen3 4B Q3_K_S")
    val minicpm15b = ModelSpec("minicpm5-15b-a2.5b-q4_k_m", "MiniCPM5-15B-A2.5B-Q4_K_M.gguf",
        "https://huggingface.co/openbmb/MiniCPM5-15B-A2.5B-GGUF/resolve/b88a7997e986940c7c55bb6f584ff73d2322ae66/MiniCPM5-15B-A2.5B-Q4_K_M.gguf",
        9115883936L, "658e7b698a9ad0a7bd061b9a676a48c5c6acc0cf8bb98e327d6b3c8b306cf523",
        label = "MiniCPM5 15B/A2.5B Q4_K_M", compatibility = "Экспериментальная: только скачивание", canLoad = false,
        reason = "Совместимость этой MoE с GenieX 0.10.0 не подтверждена; 9,12 ГБ весов, доступная ОЗУ ограничена.")
    private const val QWEN4 = "https://huggingface.co/ggml-org/Qwen4-35B-A3B-GGUF/resolve/3491e7cd686ae33d406931faf76db98fc6cb9c06/"
    val qwen4moe = ModelSpec("qwen4-35b-a3b-q2_k", "Qwen4-35B-A3B-Q2_K-00001-of-00003.gguf",
        QWEN4 + "Qwen4-35B-A3B-Q2_K-00001-of-00003.gguf",
        10948256L, "6461af7b5ba3b888925e85cfbd15834705e30e69234c528963170b1ee051efd1",
        label = "Qwen4 35B/A3B Q2_K", compatibility = "Экспериментальная: только скачивание", canLoad = false,
        reason = "Три части весов (~27,86 ГБ); архитектура и подгрузка экспертов в GenieX 0.10.0 не подтверждены. Vision-проектор не включён.",
        additionalAssets = listOf(
            ModelAsset("Qwen4-35B-A3B-Q2_K-00002-of-00003.gguf", QWEN4 + "Qwen4-35B-A3B-Q2_K-00002-of-00003.gguf", 23459811904L, "71b83f6501e5356adffa7ae5c4dbb485018e2c47b9c1784b44d903cc31af174f"),
            ModelAsset("Qwen4-35B-A3B-Q2_K-00003-of-00003.gguf", QWEN4 + "Qwen4-35B-A3B-Q2_K-00003-of-00003.gguf", 4393913760L, "92caba995e51efe9f9ccca4752f14d4cf753d893e7ed57d5d171483f66a86f8f")
        ))
    private const val QWEN_VL = "https://huggingface.co/Qwen/Qwen3-VL-4B-Instruct-GGUF/resolve/1cd86afb9a95c410a6038ab3b40d8b578c892266/"
    val qwenVl4b = ModelSpec("qwen3-vl-4b-instruct-q4_k_m", "Qwen3VL-4B-Instruct-Q4_K_M.gguf",
        QWEN_VL + "Qwen3VL-4B-Instruct-Q4_K_M.gguf",
        2497281664L, "66358cb18bb6b3b1b6675aa412c7a88ef01d228f481184d13668e5201c730a0a",
        label = "Qwen3-VL 4B Q4_K_M + mmproj", compatibility = "Экспериментальная: только скачивание", canLoad = false,
        reason = "Текстовые веса и Q8_0 vision-проектор скачиваются оба; vision inference в приложении ещё не реализован.",
        additionalAssets = listOf(ModelAsset("mmproj-Qwen3VL-4B-Instruct-Q8_0.gguf", QWEN_VL + "mmproj-Qwen3VL-4B-Instruct-Q8_0.gguf", 453974304L, "30ba2c7dd3127a4561b6cba9d13d0f711c91bdb38742e2f56d73c8cb596bd06d")))
    val minicpm2b = ModelSpec("minicpm5-2b-q4_k_m","MiniCPM5-2B-Q4_K_M.gguf",
        "https://huggingface.co/openbmb/MiniCPM5-2B-GGUF/resolve/8ad02b786ab81e33d465e1c80562640c55ab2877/MiniCPM5-2B-Q4_K_M.gguf",
        1561318368L,"ec2d5801640099e97d8d7e8003ad4d81f336e757811f03a26173dddf386602fd",label="MiniCPM5 2B Q4_K_M",
        compatibility="Экспериментальная: только скачивание",canLoad=false,reason="ARM64 runtime llama.cpp-omni собран отдельно; работа модели на устройстве ещё не подтверждена.")
    val minicpmLco = ModelSpec("minicpm5-15b-a2.5b-q3-gud-lco","MiniCPM5-15B-A2_5B-Q3_gud-LCO.gguf",
        "https://huggingface.co/openbmb/MiniCPM5-15B-A2.5B-Q3_gud-LCO-GGUF/resolve/14ca103cf45a13b7d4bc0be0bf1958e907a40821/MiniCPM5-15B-A2_5B-Q3_gud-LCO.gguf",
        6819610624L,"eaf2ebe86871055a18785b2dc2ab57879db6da36bf6d01bf0a5742aef5870e17",label="MiniCPM5 15B/A2.5B Q3 LCO",
        compatibility="Экспериментальная: только скачивание",canLoad=false,reason="Оптимизированная модель для LES, нужен проверенный llama.cpp-omni, 16+ слотов экспертов и физический тест памяти.")
    val models = listOf(qwen15b, qwen4b, minicpm2b, minicpmLco, minicpm15b, qwen4moe, qwenVl4b)
}

/** App-owned storage; call download only after user initiates it, on an IO worker. */
class ModelStore(private val directory: File) {
    @Synchronized fun verifiedModel(spec: ModelSpec, cancelled: () -> Boolean = { false }): File? {
        validateSpec(spec)
        return File(directory, spec.filename).takeIf { spec.assets.all { asset -> verifiedAsset(asset, cancelled) } }
    }
    private fun verifiedAsset(asset: ModelAsset, cancelled: () -> Boolean): Boolean {
        check(!cancelled()) { "Verification cancelled" }
        val target = File(directory, asset.filename)
        return target.isFile && target.length() == asset.expectedBytes && sha256(target, cancelled) == asset.sha256
    }

    /** Complete verified asset set; progress is aggregate across all files; previously verified parts survive cancellation. */
    @Synchronized fun download(spec: ModelSpec, cancelled: () -> Boolean = { false }, onProgress: (Long, Long) -> Unit = { _, _ -> }): File {
        check(!cancelled()) { "Download cancelled" }
        validateSpec(spec)
        check(directory.exists() || directory.mkdirs()) { "Cannot create model directory" }
        val missing = spec.assets.filterNot { verifiedAsset(it, cancelled) }
        val remaining = missing.sumOf { it.expectedBytes }
        if (remaining > 0) check(directory.usableSpace > remaining + 64_000_000L) { "Insufficient free space" }
        var completedBytes = spec.totalBytes - remaining
        onProgress(completedBytes, spec.totalBytes)
        for (asset in missing) {
            downloadAsset(asset, cancelled) { done, _ -> onProgress(completedBytes + done, spec.totalBytes) }
            completedBytes += asset.expectedBytes
        }
        check(!cancelled()) { "Download cancelled" }
        return File(directory, spec.filename)
    }

    private fun downloadAsset(asset: ModelAsset, cancelled: () -> Boolean, onProgress: (Long, Long) -> Unit): File {
        check(!cancelled()) { "Download cancelled" }
        check(directory.usableSpace > asset.expectedBytes + 64_000_000L) { "Insufficient free space" }
        val temp = File.createTempFile("model-", ".part", directory)
        try {
            var url = URL(asset.source)
            var connection: HttpURLConnection? = null
            try {
                for (redirect in 0 until 6) {
                    check(!cancelled()) { "Download cancelled" }
                    val h = url.host.lowercase()
                    check(url.protocol == "https" && url.userInfo == null && url.port in setOf(-1,443) && url.ref == null && (h == "huggingface.co" || h.endsWith(".huggingface.co") || h.endsWith(".hf.co"))) { "Untrusted model download destination" }
                    val conn = url.openConnection() as HttpURLConnection
                    conn.instanceFollowRedirects = false
                    conn.connectTimeout = 15000
                    conn.readTimeout = 45000
                    val status = conn.responseCode
                    if (status in 300..399) {
                        val next = conn.getHeaderField("Location") ?: error("Missing redirect")
                        conn.disconnect(); url = URL(url, next)
                    } else {
                        connection = conn
                        check(status == 200) { "Model download HTTP error $status" }
                        break
                    }
                }
                val conn = connection ?: error("Too many redirects")
                val digest = MessageDigest.getInstance("SHA-256")
                var total = 0L
                var lastProgressNs = System.nanoTime()
                conn.inputStream.use { input -> temp.outputStream().buffered().use { output ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        check(!cancelled()) { "Download cancelled" }
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        check(total <= asset.expectedBytes) { "Download exceeds expected size" }
                        digest.update(buffer, 0, n); output.write(buffer, 0, n)
                        val now = System.nanoTime()
                        if (total == asset.expectedBytes || now - lastProgressNs >= 250_000_000L) {
                            onProgress(total, asset.expectedBytes)
                            lastProgressNs = now
                        }
                    }
                } }
                check(total == asset.expectedBytes) { "Incorrect model size" }
                check(digest.digest().hex() == asset.sha256) { "Model SHA-256 mismatch" }
            } finally { connection?.disconnect() }
            check(!cancelled()) { "Download cancelled" }
            val target = File(directory, asset.filename)
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            return target
        } finally { temp.delete() }
    }
    @Synchronized fun remove(spec: ModelSpec): Boolean {
        validateSpec(spec)
        var ok = true
        for (asset in spec.assets) {
            val file = File(directory, asset.filename)
            if (file.exists() && !file.delete()) ok = false
        }
        return ok
    }
    private fun validateSpec(spec: ModelSpec) { require(spec in ModelCatalog.models) { "Unknown model catalog entry" } }
    private fun sha256(file: File, cancelled: () -> Boolean): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val bytes = ByteArray(128 * 1024)
            while (true) { check(!cancelled()) { "Verification cancelled" }; val n = input.read(bytes); if (n < 0) break; digest.update(bytes, 0, n) }
        }
        return digest.digest().hex()
    }
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
}
