package com.ytdlp.android.e2e

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class PythonRunResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
)

class LocaleRestoreRule(
    private val overrideLocale: Locale? = null,
) : TestRule {
    override fun apply(base: Statement, description: Description): Statement = object : Statement() {
        override fun evaluate() {
            val previous = Locale.getDefault()
            try {
                if (overrideLocale != null) {
                    Locale.setDefault(overrideLocale)
                }
                base.evaluate()
            } finally {
                Locale.setDefault(previous)
            }
        }
    }
}

class LocalHttpFixture : Closeable {
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val executor = Executors.newCachedThreadPool()
    private val handlers = ConcurrentHashMap<String, (HttpExchange) -> Unit>()
    private val hitCounts = ConcurrentHashMap<String, AtomicInteger>()
    private val recordedHeaders = ConcurrentHashMap<String, CopyOnWriteArrayList<Map<String, String>>>()

    val port: Int
        get() = server.address.port

    val baseUrl: String
        get() = "http://127.0.0.1:$port"

    init {
        server.executor = executor
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.rawPath ?: "/"
            hitCounts.computeIfAbsent(path) { AtomicInteger(0) }.incrementAndGet()
            val headerSnapshot = mutableMapOf<String, String>()
            exchange.requestHeaders.forEach { (k, v) ->
                headerSnapshot[k] = v.joinToString(",")
            }
            recordedHeaders.computeIfAbsent(path) { CopyOnWriteArrayList() }.add(headerSnapshot)

            val handler = handlers[path]
            if (handler != null) {
                handler(exchange)
            } else {
                val notFound = """{"error":"not found: $path"}""".toByteArray(StandardCharsets.UTF_8)
                exchange.sendResponseHeaders(404, notFound.size.toLong())
                exchange.responseBody.use { it.write(notFound) }
            }
        }
        server.start()
    }

    fun url(path: String): String {
        val normalized = if (path.startsWith("/")) path else "/$path"
        return "$baseUrl$normalized"
    }

    fun requestCount(path: String): Int {
        val normalized = if (path.startsWith("/")) path else "/$path"
        return hitCounts[normalized]?.get() ?: 0
    }

    fun lastHeaders(path: String): Map<String, String> {
        val normalized = if (path.startsWith("/")) path else "/$path"
        return recordedHeaders[normalized]?.lastOrNull().orEmpty()
    }

    fun addJsonRoute(path: String, statusCode: Int = 200, jsonBody: String) {
        addBytesRoute(
            path = path,
            statusCode = statusCode,
            bytes = jsonBody.toByteArray(StandardCharsets.UTF_8),
            contentType = "application/json; charset=utf-8",
        )
    }

    fun addBytesRoute(
        path: String,
        statusCode: Int = 200,
        bytes: ByteArray,
        contentType: String = "application/octet-stream",
        chunkedNoContentLength: Boolean = false,
    ) {
        val normalized = if (path.startsWith("/")) path else "/$path"
        handlers[normalized] = { exchange ->
            exchange.responseHeaders.set("Content-Type", contentType)
            if (chunkedNoContentLength) {
                // HttpServer uses chunked transfer encoding when responseLength == 0.
                exchange.sendResponseHeaders(statusCode, 0L)
                exchange.responseBody.use { it.write(bytes) }
            } else if (bytes.isEmpty()) {
                exchange.sendResponseHeaders(statusCode, -1L)
                exchange.responseBody.close()
            } else {
                exchange.sendResponseHeaders(statusCode, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
        }
    }

    fun addEmpty200Route(path: String, contentType: String = "application/octet-stream") {
        val normalized = if (path.startsWith("/")) path else "/$path"
        handlers[normalized] = { exchange ->
            exchange.responseHeaders.set("Content-Type", contentType)
            exchange.responseHeaders.set("Content-Length", "0")
            exchange.sendResponseHeaders(200, 0L)
            exchange.responseBody.close()
        }
    }

    fun addRoute(path: String, handler: (HttpExchange) -> Unit) {
        val normalized = if (path.startsWith("/")) path else "/$path"
        handlers[normalized] = handler
    }

    override fun close() {
        server.stop(0)
        executor.shutdownNow()
    }
}

object TestHarnessSupport {

    fun findProjectRoot(): File {
        var current: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (current != null) {
            if (File(current, "app/src/main/python/ytdlp_bridge.py").isFile) {
                return current
            }
            current = current.parentFile
        }
        error("Could not locate Android_yt-dlp_GUI project root from ${System.getProperty("user.dir")}")
    }

    fun findPythonDir(projectRoot: File = findProjectRoot()): File =
        File(projectRoot, "app/src/main/python")

    fun findBundledYtDlpDir(projectRoot: File = findProjectRoot()): File? {
        val candidate = File(projectRoot, "app/build/python/pip/debug/common")
        return if (File(candidate, "yt_dlp").isDirectory) candidate else null
    }

    fun findPythonExecutable(projectRoot: File = findProjectRoot()): String? {
        val envPython = System.getenv("BUILD_PYTHON")?.trim()?.takeIf { it.isNotEmpty() && File(it).isFile }
        if (envPython != null) return envPython

        val localPropsFile = File(projectRoot, "local.properties")
        if (localPropsFile.isFile) {
            val props = Properties().apply {
                localPropsFile.inputStream().use { load(it) }
            }
            val propPython = props.getProperty("buildPython")?.trim()?.takeIf { it.isNotEmpty() && File(it).isFile }
            if (propPython != null) return propPython
        }

        val candidates = listOf(
            "C:/Users/naska/AppData/Roaming/uv/python/cpython-3.11-windows-x86_64-none/python.exe",
            "C:/Users/naska/AppData/Local/Programs/Python/Python311/python.exe",
        )
        for (path in candidates) {
            if (File(path).isFile) return path
        }

        for (cmd in listOf("python3", "python")) {
            if (isPythonUsable(cmd)) return cmd
        }
        return null
    }

    private fun isPythonUsable(executable: String): Boolean {
        return try {
            val proc = ProcessBuilder(executable, "--version")
                .redirectErrorStream(true)
                .start()
            val finished = proc.waitFor(5, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                false
            } else {
                proc.exitValue() == 0
            }
        } catch (_: Exception) {
            false
        }
    }

    fun writeChaquopyAndFFmpegStubs(
        stubRoot: File,
        filesDir: File,
        ffmpegAvailable: Boolean = true,
        ffmpegRetcode: Int = 0,
        ffmpegLogFile: File? = null,
        cancelLogFile: File? = null,
        ffmpegDelaySeconds: Double = 0.0,
    ) {
        filesDir.mkdirs()
        File(stubRoot, "com").mkdirs()
        File(stubRoot, "com/__init__.py").writeText("", StandardCharsets.UTF_8)

        val chaquoDir = File(stubRoot, "com/chaquo/python").apply { mkdirs() }
        File(stubRoot, "com/chaquo/__init__.py").writeText("", StandardCharsets.UTF_8)
        File(chaquoDir, "__init__.py").writeText(
            """
            class _JavaFile:
                def __init__(self, path):
                    self._path = path
                def getAbsolutePath(self):
                    return self._path

            class _AppContext:
                def getFilesDir(self):
                    return _JavaFile(r'''${filesDir.absolutePath}''')

            class _Platform:
                def getApplication(self):
                    return _AppContext()

            class Python:
                @staticmethod
                def getPlatform():
                    return _Platform()
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )

        val ffmpegDir = File(stubRoot, "com/ytdlp/ffmpeg").apply { mkdirs() }
        File(stubRoot, "com/ytdlp/__init__.py").writeText("", StandardCharsets.UTF_8)
        val logPathRepr = ffmpegLogFile?.absolutePath?.let { "r'''$it'''" } ?: "None"
        val cancelPathRepr = cancelLogFile?.absolutePath?.let { "r'''$it'''" } ?: "None"
        File(ffmpegDir, "__init__.py").writeText(
            """
            import json
            import os
            import threading
            import time

            class FFmpegBridge:
                _available = ${if (ffmpegAvailable) "True" else "False"}
                _retcode = $ffmpegRetcode
                _delay = $ffmpegDelaySeconds
                _log_file = $logPathRepr
                _cancel_log_file = $cancelPathRepr
                _lock = threading.Lock()
                _cancel_event = threading.Event()
                _entered_event = threading.Event()
                _release_event = threading.Event()
                _block_until_released = False
                _calls = []
                _cancel_count = 0

                @classmethod
                def isAvailable(cls):
                    return cls._available

                @classmethod
                def runFFmpegJson(cls, cmd_json):
                    cmd = json.loads(cmd_json)
                    with cls._lock:
                        cls._calls.append(cmd)
                        if cls._log_file:
                            with open(cls._log_file, "a", encoding="utf-8") as f:
                                f.write(cmd_json + "\n")
                    cls._entered_event.set()
                    if cls._block_until_released:
                        cls._release_event.wait(timeout=10.0)
                    elif cls._delay > 0:
                        time.sleep(cls._delay)
                    # Touch output file if a 'file:' output arg exists (last non-flag arg)
                    if cls._retcode == 0 and cmd:
                        last_arg = cmd[-1]
                        out_path = last_arg[5:] if isinstance(last_arg, str) and last_arg.startswith("file:") else last_arg
                        if isinstance(out_path, str) and out_path and not out_path.startswith("-") and out_path != "-":
                            parent = os.path.dirname(out_path)
                            if parent:
                                os.makedirs(parent, exist_ok=True)
                            with open(out_path, "wb") as f:
                                f.write(b"STUB_FFMPEG_OUT")
                    return cls._retcode

                @classmethod
                def cancelFFmpeg(cls):
                    with cls._lock:
                        cls._cancel_count += 1
                        cls._cancel_event.set()
                        cls._release_event.set()
                        if cls._cancel_log_file:
                            with open(cls._cancel_log_file, "a", encoding="utf-8") as f:
                                f.write("cancelFFmpeg\n")
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )
    }

    fun writeFakeYtDlpPackage(stubRoot: File) {
        val pkgDir = File(stubRoot, "yt_dlp").apply { mkdirs() }
        val ppDir = File(pkgDir, "postprocessor").apply { mkdirs() }
        File(pkgDir, "__init__.py").writeText(
            """
            from . import version, utils, postprocessor

            class YoutubeDL:
                next_retcode = 0
                next_info = {"title": "Fake Video", "duration": 120, "uploader": "Fake", "formats": []}
                next_exception = None
                captured_opts = []

                def __init__(self, params=None):
                    self.params = dict(params or {})
                    self.__class__.captured_opts.append(self.params)

                def __enter__(self):
                    return self

                def __exit__(self, exc_type, exc, tb):
                    return False

                def extract_info(self, url, download=False):
                    if self.__class__.next_exception:
                        raise self.__class__.next_exception
                    return dict(self.__class__.next_info)

                def download(self, urls):
                    if self.__class__.next_exception:
                        raise self.__class__.next_exception
                    return self.__class__.next_retcode
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )
        File(pkgDir, "version.py").writeText("__version__ = '2026.11.23-fake'\n", StandardCharsets.UTF_8)
        File(pkgDir, "utils.py").writeText(
            """
            MISSING = object()

            class DownloadCancelled(Exception):
                pass

            class DownloadError(Exception):
                pass

            class PostProcessingError(Exception):
                def __init__(self, msg=""):
                    super().__init__(msg)
                    self.msg = msg

            def variadic(x):
                return x if isinstance(x, (list, tuple, set)) else (x,)

            def traverse_obj(obj, path, default=None):
                cur = obj
                for key in path:
                    if isinstance(cur, dict):
                        cur = cur.get(key)
                    elif isinstance(cur, (list, tuple)) and isinstance(key, int):
                        if -len(cur) <= key < len(cur):
                            cur = cur[key]
                        else:
                            return default
                    else:
                        return default
                    if cur is None:
                        return default
                return cur

            def float_or_none(v):
                try:
                    return float(v) if v is not None else None
                except (TypeError, ValueError):
                    return None
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )
        File(ppDir, "__init__.py").writeText("", StandardCharsets.UTF_8)
        File(ppDir, "ffmpeg.py").writeText(
            """
            class FFmpegPostProcessorError(Exception):
                def __init__(self, msg=""):
                    super().__init__(msg)
                    self.msg = msg

            class FFmpegPostProcessor:
                _ffmpeg_location = None
                def __init__(self, downloader=None):
                    self._downloader = downloader
                    self.basename = "ffmpeg"
                def _configuration_args(self, basename, keys):
                    return []
                def try_utime(self, path, atime, mtime, errnote=None):
                    pass
                def _fixup_chapters(self, info):
                    pass
                def _get_real_video_duration(self, filepath, fatal=True):
                    return None
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )
    }

    fun runPythonScript(
        workDir: File,
        pythonExe: String,
        pythonPathEntries: List<File>,
        scriptContent: String,
        extraEnv: Map<String, String> = emptyMap(),
        timeoutSeconds: Long = 20,
    ): PythonRunResult {
        workDir.mkdirs()
        val scriptFile = File(workDir, "runner_${System.nanoTime()}.py")
        scriptFile.writeText(scriptContent, StandardCharsets.UTF_8)

        val pb = ProcessBuilder(pythonExe, "-B", scriptFile.absolutePath)
        pb.directory(workDir)
        val env = pb.environment()
        env["PYTHONDONTWRITEBYTECODE"] = "1"
        env["PYTHONIOENCODING"] = "utf-8"
        env["PYTHONUTF8"] = "1"
        env["PYTHONPATH"] = pythonPathEntries.joinToString(File.pathSeparator) { it.absolutePath }
        env.putAll(extraEnv)

        val process = pb.start()
        val stdoutBuf = ByteArrayOutputStream()
        val stderrBuf = ByteArrayOutputStream()
        val outThread = Thread { process.inputStream.copyTo(stdoutBuf) }.apply { start() }
        val errThread = Thread { process.errorStream.copyTo(stderrBuf) }.apply { start() }

        try {
            val completed = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            if (!completed) {
                process.destroyForcibly()
                outThread.join(1000)
                errThread.join(1000)
                throw AssertionError(
                    "Python process timed out after ${timeoutSeconds}s.\n" +
                        "STDOUT:\n${stdoutBuf.toString(StandardCharsets.UTF_8)}\n" +
                        "STDERR:\n${stderrBuf.toString(StandardCharsets.UTF_8)}"
                )
            }
            outThread.join(2000)
            errThread.join(2000)
            return PythonRunResult(
                exitCode = process.exitValue(),
                stdout = stdoutBuf.toString(StandardCharsets.UTF_8),
                stderr = stderrBuf.toString(StandardCharsets.UTF_8),
            )
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
            }
        }
    }

    fun createTestOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .build()

    fun buildZipBytes(
        entries: List<Pair<String, ByteArray>>,
        preamble: ByteArray = ByteArray(0),
    ): ByteArray {
        val baos = ByteArrayOutputStream()
        if (preamble.isNotEmpty()) {
            baos.write(preamble)
        }
        ZipOutputStream(baos).use { zos ->
            for ((name, content) in entries) {
                val entry = ZipEntry(name)
                zos.putNextEntry(entry)
                if (!name.endsWith("/") && content.isNotEmpty()) {
                    zos.write(content)
                }
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    fun buildDummySoBytes(sizeBytes: Int = 72 * 1024, tag: String = "SO"): ByteArray {
        val bytes = ByteArray(sizeBytes)
        // Minimal ELF magic header + tag marker
        if (bytes.size >= 4) {
            bytes[0] = 0x7F.toByte()
            bytes[1] = 'E'.code.toByte()
            bytes[2] = 'L'.code.toByte()
            bytes[3] = 'F'.code.toByte()
        }
        val tagBytes = tag.toByteArray(StandardCharsets.UTF_8)
        for (i in tagBytes.indices) {
            if (4 + i < bytes.size) {
                bytes[4 + i] = tagBytes[i]
            }
        }
        return bytes
    }

    inline fun withLocale(locale: Locale, block: () -> Unit) {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(locale)
            block()
        } finally {
            Locale.setDefault(previous)
        }
    }
}
