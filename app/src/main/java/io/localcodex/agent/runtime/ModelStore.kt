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
        compatibility="Экспериментальный Omni CPU: требуется физический тест",canLoad=false,reason="ARM64 worker llama.cpp-omni упакован в APK; работа модели на устройстве ещё не подтверждена.")
    val minicpmLco = ModelSpec("minicpm5-15b-a2.5b-q3-gud-lco","MiniCPM5-15B-A2_5B-Q3_gud-LCO.gguf",
        "https://huggingface.co/openbmb/MiniCPM5-15B-A2.5B-Q3_gud-LCO-GGUF/resolve/14ca103cf45a13b7d4bc0be0bf1958e907a40821/MiniCPM5-15B-A2_5B-Q3_gud-LCO.gguf",
        6819610624L,"eaf2ebe86871055a18785b2dc2ab57879db6da36bf6d01bf0a5742aef5870e17",label="MiniCPM5 15B/A2.5B Q3 LCO",
        compatibility="Экспериментальная: только скачивание",canLoad=false,reason="Тест на CPU выявил отсутствие alloc-only backend для LES. Запуск заблокирован до исправления и подтверждённого теста.")
    // Tiny pinned diagnostic only; not eligible for normal chat or automatic routing.
    val npuProbe = ModelSpec("qwen3-0.6b-q4_0-npu-probe","Qwen3-0.6B-Q4_0.gguf",
        "https://huggingface.co/unsloth/Qwen3-0.6B-GGUF/resolve/233b3855f89029f46416b3e8fe5970c79b2ad25d/Qwen3-0.6B-Q4_0.gguf",
        382156480L,"b7b25e3da47d2ed5dadb412377bf82f29414b379c87e6404e808dd29f1cf06bd",
        label="Qwen3 0.6B Q4_0 · диагностика NPU",compatibility="CPU/HTP: только эксперимент",canLoad=false,
        reason="Для сравнительной аппаратной пробы CPU и запрошенного NPU; не используется как агент.")
    val models = listOf(qwen15b, qwen4b, minicpm2b, minicpmLco, minicpm15b, qwen4moe, qwenVl4b,npuProbe)
}

/**
 * Pure HTTP resume policy. Only a complete suffix range with the exact catalog total is accepted.
 * A server returning 200 to Range is allowed, but the client must restart from zero.
 */
internal object ModelResumePolicy {
    data class ResponsePlan(val append: Boolean, val startBytes: Long, val responseBytes: Long)

    fun response(status: Int, requestedOffset: Long, expectedBytes: Long, contentRange: String?,
                 contentLength: Long?, contentEncoding: String?): ResponsePlan {
        require(expectedBytes > 0 && requestedOffset in 0 until expectedBytes)
        require(contentEncoding.isNullOrBlank() || contentEncoding.equals("identity", true)) { "Unexpected content encoding" }
        val plan = when (status) {
            200 -> {
                require(contentRange == null) { "Unexpected Content-Range on 200" }
                ResponsePlan(false, 0, expectedBytes)
            }
            206 -> {
                val match = Regex("bytes ([0-9]{1,19})-([0-9]{1,19})/([0-9]{1,19})")
                    .matchEntire(contentRange.orEmpty()) ?: throw IllegalArgumentException("Invalid Content-Range")
                val start = match.groupValues[1].toLongOrNull() ?: error("Invalid range")
                val end = match.groupValues[2].toLongOrNull() ?: error("Invalid range")
                val total = match.groupValues[3].toLongOrNull() ?: error("Invalid range")
                require(total == expectedBytes && start == requestedOffset && end == expectedBytes - 1) { "Content-Range does not match pinned asset" }
                ResponsePlan(requestedOffset > 0, start, expectedBytes - start)
            }
            else -> throw IllegalArgumentException("Model download HTTP error $status")
        }
        require(contentLength == null || contentLength == plan.responseBytes) { "Unexpected Content-Length" }
        return plan
    }

    fun remaining(expectedBytes: Long, retainedBytes: Long): Long {
        require(expectedBytes > 0 && retainedBytes in 0..expectedBytes)
        return expectedBytes - retainedBytes
    }

    fun partialName(asset: ModelAsset) = "${asset.filename}.${asset.sha256}.part"
}

/**
 * A process-wide model-store lock prevents Activity recreation from opening concurrent writers
 * for the same stable partial. Waits are cancellation-aware and interruptible.
 * No disk or network operation is started until ownership is acquired.
 */
internal object ModelStoreProcessLock {
    private val lock = java.util.concurrent.locks.ReentrantLock(true)
    fun <T> exclusive(cancelled: () -> Boolean = { false }, block: () -> T): T {
        try {
            while (true) {
                check(!cancelled() && !Thread.currentThread().isInterrupted) { "Model store operation cancelled" }
                if (lock.tryLock(200, java.util.concurrent.TimeUnit.MILLISECONDS)) break
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IllegalStateException("Model store operation interrupted")
        }
        try {
            check(!cancelled() && !Thread.currentThread().isInterrupted) { "Model store operation cancelled" }
            return block()
        } finally { lock.unlock() }
    }
}

/** App-owned storage; call download only after user initiates it, on an IO worker. */
class ModelStore(private val directory: File) {

    fun verifiedModel(spec: ModelSpec, cancelled: () -> Boolean = { false }): File? = ModelStoreProcessLock.exclusive(cancelled) {
        validateSpec(spec)
        File(directory, spec.filename).takeIf { spec.assets.all { asset -> verifiedAsset(asset, cancelled) } }
    }

    private fun verifiedAsset(asset: ModelAsset, cancelled: () -> Boolean): Boolean {
        checkCancellation(cancelled)
        val target = File(directory, asset.filename)
        return regular(target) && target.length() == asset.expectedBytes && sha256(target, cancelled) == asset.sha256
    }

    /**
     * Verified complete shards are reused. Partial files are per pinned asset and retained after
     * cancellation/network failure. Only an exact full size + SHA-256 may become a model file.
     */
    fun download(spec: ModelSpec, cancelled: () -> Boolean = { false }, onProgress: (Long, Long) -> Unit = { _, _ -> }): File = ModelStoreProcessLock.exclusive(cancelled) {
        checkCancellation(cancelled)
        validateSpec(spec)
        check(directory.exists() || directory.mkdirs()) { "Cannot create model directory" }
        require(directory.isDirectory && !Files.isSymbolicLink(directory.toPath())) { "Invalid model store" }

        val verified = spec.assets.filter { verifiedAsset(it, cancelled) }
        val missing = spec.assets.filterNot { it in verified }
        val partials = missing.associateWith { retainedBytes(it, cancelled) }.toMutableMap()
        val remaining = missing.sumOf { ModelResumePolicy.remaining(it.expectedBytes, partials.getValue(it)) }
        if (remaining > 0) requireSpace(remaining)
        val verifiedBytes = verified.sumOf { it.expectedBytes }
        onProgress(verifiedBytes + partials.values.sum(), spec.totalBytes)
        var completedBytes = verifiedBytes
        for (asset in missing) {
            checkCancellation(cancelled)
            val otherPartials = partials.filterKeys { it != asset }.values.sum()
            downloadAsset(asset, cancelled) { done, _ ->
                onProgress(completedBytes + otherPartials + done, spec.totalBytes)
            }
            completedBytes += asset.expectedBytes
            partials.remove(asset)
        }
        checkCancellation(cancelled)
        File(directory, spec.filename)
    }

    /** Return safe retained byte count, discarding malformed or oversized partials. */
    private fun retainedBytes(asset: ModelAsset, cancelled: () -> Boolean): Long {
        checkCancellation(cancelled)
        val partial = File(directory, ModelResumePolicy.partialName(asset))
        if (!partial.exists() && !Files.isSymbolicLink(partial.toPath())) return 0L
        if (!regular(partial) || partial.length() > asset.expectedBytes) {
            check(partial.delete()) { "Invalid partial file could not be removed" }
            return 0L
        }
        if (partial.length() == asset.expectedBytes) {
            if (sha256(partial, cancelled) == asset.sha256) return asset.expectedBytes
            check(partial.delete()) { "Corrupt partial file could not be removed" }
            return 0L
        }
        return partial.length()
    }

    private fun downloadAsset(asset: ModelAsset, cancelled: () -> Boolean, onProgress: (Long, Long) -> Unit): File {
        checkCancellation(cancelled)
        val partial = File(directory, ModelResumePolicy.partialName(asset))
        val target = File(directory, asset.filename)
        val offset = retainedBytes(asset, cancelled)
        if (offset == asset.expectedBytes) {
            checkCancellation(cancelled)
            Files.move(partial.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            onProgress(asset.expectedBytes, asset.expectedBytes)
            return target
        }
        requireSpace(ModelResumePolicy.remaining(asset.expectedBytes, offset))
        var url = URL(asset.source)
        var connection: HttpURLConnection? = null
        try {
            for (redirect in 0 until 6) {
                checkCancellation(cancelled)
                requireAllowedUrl(url)
                val conn = url.openConnection() as HttpURLConnection
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 15000
                conn.readTimeout = 15000
                conn.setRequestProperty("Accept-Encoding", "identity")
                if (offset > 0) conn.setRequestProperty("Range", "bytes=$offset-")
                connection = conn
                val status = conn.responseCode
                if (status in 300..399) {
                    val next = conn.getHeaderField("Location") ?: error("Missing redirect")
                    conn.disconnect(); connection = null; url = URL(url, next)
                } else break
            }
            val conn = connection ?: error("Too many redirects")
            val lengthHeader = conn.getHeaderField("Content-Length")
            val length = lengthHeader?.let {
                require(it.matches(Regex("[0-9]{1,19}"))) { "Invalid Content-Length" }
                it.toLongOrNull() ?: error("Invalid Content-Length")
            }
            val plan = ModelResumePolicy.response(conn.responseCode, offset, asset.expectedBytes,
                conn.getHeaderField("Content-Range"), length, conn.getHeaderField("Content-Encoding"))
            checkCancellation(cancelled)
            // Truncation on a valid 200 reclaims the old partial; no unverified append.
            if (!plan.append && partial.exists()) {
                check(regular(partial) && partial.delete()) { "Cannot restart partial download" }
            }
            requireSpace(ModelResumePolicy.remaining(asset.expectedBytes, plan.startBytes))
            if (plan.append) check(regular(partial) && partial.length() == plan.startBytes) { "Partial changed before resume" }
            else check(!partial.exists() && !Files.isSymbolicLink(partial.toPath())) { "Invalid partial destination" }
            var total = plan.startBytes
            onProgress(total, asset.expectedBytes)
            var lastProgressNs = System.nanoTime()
            conn.inputStream.use { input -> java.io.FileOutputStream(partial, plan.append).use { output ->
                val buffer = ByteArray(128 * 1024)
                while (true) {
                    checkCancellation(cancelled)
                    val n = input.read(buffer)
                    if (n < 0) break
                    checkCancellation(cancelled)
                    if (n == 0) continue
                    if (n.toLong() > asset.expectedBytes - total) {
                        // Never write extra bytes. Delete this response's untrusted partial.
                        throw OversizedDownload()
                    }
                    output.write(buffer, 0, n)
                    total += n
                    val now = System.nanoTime()
                    if (total == asset.expectedBytes || now - lastProgressNs >= 250_000_000L) {
                        onProgress(total, asset.expectedBytes)
                        lastProgressNs = now
                    }
                }
                output.fd.sync()
            } }
            check(total == asset.expectedBytes) { "Incomplete download; resume available" }
        } catch (e: OversizedDownload) {
            check(partial.delete()) { "Oversized partial could not be removed" }
            throw IllegalStateException("Download exceeds expected size")
        } finally { connection?.disconnect() }
        checkCancellation(cancelled)
        check(regular(partial) && partial.length() == asset.expectedBytes) { "Incorrect model size" }
        if (sha256(partial, cancelled) != asset.sha256) {
            check(partial.delete()) { "Corrupt partial could not be removed" }
            throw IllegalStateException("Model SHA-256 mismatch; retry download from zero")
        }
        checkCancellation(cancelled)
        Files.move(partial.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        return target
    }

    fun remove(spec: ModelSpec): Boolean = ModelStoreProcessLock.exclusive {
        validateSpec(spec)
        var ok = true
        for (asset in spec.assets) {
            for (file in listOf(File(directory, asset.filename), File(directory, ModelResumePolicy.partialName(asset)))) {
                if ((file.exists() || Files.isSymbolicLink(file.toPath())) && !file.delete()) ok = false
            }
        }
        ok
    }

    private class OversizedDownload : java.io.IOException()
    private fun regular(file: File): Boolean = file.isFile && !Files.isSymbolicLink(file.toPath())
    private fun requireSpace(bytes: Long) {
        check(directory.usableSpace >= bytes + 64_000_000L) { "Insufficient free space" }
    }
    private fun checkCancellation(cancelled: () -> Boolean) {
        check(!cancelled() && !Thread.currentThread().isInterrupted) { "Download or verification cancelled" }
    }
    private fun requireAllowedUrl(url: URL) {
        val h = url.host.lowercase()
        check(url.protocol == "https" && url.userInfo == null && url.port in setOf(-1,443) && url.ref == null &&
            (h == "huggingface.co" || h.endsWith(".huggingface.co") || h.endsWith(".hf.co"))) { "Untrusted model download destination" }
    }
    private fun validateSpec(spec: ModelSpec) { require(spec in ModelCatalog.models) { "Unknown model catalog entry" } }
    private fun sha256(file: File, cancelled: () -> Boolean): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val bytes = ByteArray(128 * 1024)
            while (true) { checkCancellation(cancelled); val n = input.read(bytes); if (n < 0) break; digest.update(bytes, 0, n) }
        }
        return digest.digest().hex()
    }
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
}
