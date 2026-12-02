"""
Bridge between Kotlin (via Chaquopy) and yt-dlp.
All functions return JSON strings for easy parsing in Kotlin.
"""
import importlib
import json
import math
import os
import sys
import threading
import traceback

# Synchronization primitives — strict lock ordering:
#   _reload_lock -> _ffmpeg_exec_lock -> _ffmpeg_state_lock -> _state_lock -> _progress_lock
_state_lock = threading.Lock()
_progress_lock = threading.Lock()
_ffmpeg_exec_lock = threading.Lock()
_ffmpeg_state_lock = threading.Lock()
_reload_lock = threading.Lock()
_thread_local = threading.local()

_cancel_events = {}          # task_id -> threading.Event
_active_tasks = set()        # active download task_ids
_active_ops = 0              # active extract_info / get_available_subtitles calls
_progress_data = {}          # task_id -> progress dict
_active_ffmpeg_task_id = None
_MAX_INACTIVE_PROGRESS = 200


def _apply_ytdlp_update_path():
    try:
        from com.chaquo.python import Python
        context = Python.getPlatform().getApplication()
        files_dir = str(context.getFilesDir().getAbsolutePath())
        update_zip = os.path.join(files_dir, "updates", "yt-dlp.zip")
        while update_zip in sys.path:
            sys.path.remove(update_zip)
        if os.path.exists(update_zip):
            sys.path.insert(0, update_zip)
            return update_zip
    except Exception as e:
        print(f"Error checking for dynamic yt-dlp update: {e}", flush=True)
    return None


def _matches_zip_cache_key(key, target_path=None):
    if not isinstance(key, str):
        return False
    if "yt-dlp.zip" in key:
        return True
    if target_path:
        if key == target_path or key.startswith(target_path + os.sep) or key.startswith(target_path + "/"):
            return True
    return False


def _invalidate_zipimport_cache(target_path=None):
    for key in list(sys.path_importer_cache.keys()):
        if _matches_zip_cache_key(key, target_path):
            sys.path_importer_cache.pop(key, None)
    try:
        import zipimport
        zip_cache = getattr(zipimport, "_zip_directory_cache", None)
        if isinstance(zip_cache, dict):
            for key in list(zip_cache.keys()):
                if _matches_zip_cache_key(key, target_path):
                    zip_cache.pop(key, None)
    except Exception:
        pass
    importlib.invalidate_caches()


def _is_task_cancelled(task_id):
    if not task_id:
        return False
    with _state_lock:
        ev = _cancel_events.get(task_id)
        return bool(ev and ev.is_set())


def _is_ffmpeg_ready(ffmpeg_path=None):
    if ffmpeg_path and ffmpeg_path != "jni" and os.path.exists(ffmpeg_path):
        return True
    try:
        from com.ytdlp.ffmpeg import FFmpegBridge
        return bool(FFmpegBridge.isAvailable())
    except Exception:
        return False

_apply_ytdlp_update_path()

try:
    import yt_dlp
except ImportError:
    yt_dlp = None

# Hook FFmpegPostProcessor for in-process JNI execution
_jni_ffmpeg_hooked = False

def _setup_jni_ffmpeg():
    global _jni_ffmpeg_hooked
    if _jni_ffmpeg_hooked:
        return True
    try:
        from com.ytdlp.ffmpeg import FFmpegBridge
    except Exception as e:
        print(f"FFmpegBridge JNI not accessible from Python: {e}")
        return False

    if not yt_dlp:
        return False

    try:
        from yt_dlp.postprocessor.ffmpeg import FFmpegPostProcessor, FFmpegPostProcessorError
        from yt_dlp.utils import DownloadCancelled, variadic
        import itertools

        # Disable FFmpegFD external subprocess downloader (Android W^X blocks Popen(['ffmpeg', ...]))
        try:
            from yt_dlp.downloader.external import FFmpegFD
            FFmpegFD.available = classmethod(lambda cls, path=None: False)
        except Exception:
            pass

        FFmpegPostProcessor.available = property(lambda self: FFmpegBridge.isAvailable())
        FFmpegPostProcessor.probe_available = property(lambda self: False)
        FFmpegPostProcessor._version = "9.1"
        FFmpegPostProcessor._probe_version = None
        FFmpegPostProcessor.basename = "ffmpeg"
        FFmpegPostProcessor.probe_basename = None
        FFmpegPostProcessor.executable = property(lambda self: "ffmpeg")
        FFmpegPostProcessor.probe_executable = property(lambda self: None)
        FFmpegPostProcessor._features = {
            'fdk': False,
            'setts': True,
            'needs_adtstoasc': False,
        }
        FFmpegPostProcessor._determine_executables = lambda self: {'ffmpeg': 'ffmpeg'}
        FFmpegPostProcessor.check_version = lambda self: None
        FFmpegPostProcessor._get_real_video_duration = lambda self, filepath, fatal=True: None

        def safe_fixup_chapters(self, info):
            chapters = info.get('chapters')
            if not chapters:
                return
            duration = info.get('duration')
            for ch in chapters:
                if isinstance(ch, dict) and ch.get('start_time') is None:
                    ch['start_time'] = 0
            for idx, ch in enumerate(chapters):
                if not isinstance(ch, dict):
                    continue
                end_time = ch.get('end_time')
                if (
                    end_time is None
                    or (idx == len(chapters) - 1 and not end_time)
                    or end_time < ch['start_time']
                ):
                    if (
                        idx + 1 < len(chapters)
                        and isinstance(chapters[idx + 1], dict)
                        and chapters[idx + 1].get('start_time') is not None
                        and chapters[idx + 1]['start_time'] >= ch['start_time']
                    ):
                        ch['end_time'] = chapters[idx + 1]['start_time']
                    elif duration is not None and duration >= ch['start_time']:
                        ch['end_time'] = duration
                    else:
                        ch['end_time'] = ch['start_time']

        FFmpegPostProcessor._fixup_chapters = safe_fixup_chapters

        def jni_real_run_ffmpeg(self, input_path_opts, output_path_opts, *, expected_retcodes=(0,)):
            global _active_ffmpeg_task_id
            task_id = self.get_param('_ytdlp_gui_task_id') or getattr(_thread_local, 'task_id', None)
            if _is_task_cancelled(task_id):
                raise DownloadCancelled("Cancelled by user")

            if not FFmpegBridge.isAvailable():
                raise FFmpegPostProcessorError("FFmpeg JNI library is not loaded")

            clean_paths = [
                path[5:] if (isinstance(path, str) and path.startswith('file:')) else str(path)
                for path, _ in input_path_opts if path
            ]
            oldest_mtime = min(
                (os.stat(p).st_mtime for p in clean_paths if os.path.exists(p)),
                default=None
            )

            cmd = ['-y', '-loglevel', 'repeat+info']

            def make_args(file, args, name, number):
                keys = [f'_{name}{number}', f'_{name}']
                if name == 'o':
                    args += ['-movflags', '+faststart']
                    if number == 1:
                        keys.append('')
                try:
                    args += self._configuration_args(self.basename, keys)
                except Exception:
                    pass
                if name == 'i':
                    args.append('-i')
                raw_file = str(file)
                if raw_file != '-' and not raw_file.startswith(('http://', 'https://', 'file:')):
                    ffmpeg_arg = 'file:' + raw_file
                else:
                    ffmpeg_arg = raw_file
                return list(args) + [ffmpeg_arg]

            for arg_type, path_opts in (('i', input_path_opts), ('o', output_path_opts)):
                cmd += itertools.chain.from_iterable(
                    make_args(path, list(opts), arg_type, i + 1)
                    for i, (path, opts) in enumerate(path_opts) if path)

            print(f"[JNI FFmpeg] Executing: {' '.join(cmd)}", flush=True)
            cmd_json = json.dumps(cmd)

            with _ffmpeg_exec_lock:
                with _ffmpeg_state_lock:
                    with _state_lock:
                        ev = _cancel_events.get(task_id) if task_id else None
                        if ev and ev.is_set():
                            raise DownloadCancelled("Cancelled by user")
                    _active_ffmpeg_task_id = task_id
                try:
                    retcode = FFmpegBridge.runFFmpegJson(cmd_json)
                finally:
                    with _ffmpeg_state_lock:
                        _active_ffmpeg_task_id = None

            print(f"[JNI FFmpeg] Return code: {retcode}", flush=True)

            if _is_task_cancelled(task_id):
                raise DownloadCancelled("Cancelled by user")

            if retcode not in variadic(expected_retcodes):
                raise FFmpegPostProcessorError(f"FFmpeg JNI failed with exit code {retcode}")

            for out_path, _ in output_path_opts:
                if out_path and oldest_mtime is not None:
                    clean_out = out_path[5:] if (isinstance(out_path, str) and out_path.startswith('file:')) else str(out_path)
                    try:
                        self.try_utime(clean_out, oldest_mtime, oldest_mtime)
                    except Exception:
                        pass
            return ""

        def jni_get_audio_codec(self, path):
            clean_path = path[5:] if (isinstance(path, str) and path.startswith('file:')) else str(path)
            if os.path.isfile(clean_path):
                try:
                    file_size = os.path.getsize(clean_path)
                    with open(clean_path, 'rb') as fp:
                        head = fp.read(65536)
                        if len(head) >= 8 and head[4:8] == b'ftyp':
                            head_ext = head
                            if file_size > len(head):
                                head_ext = head + fp.read(1024)
                            search_bufs = [head_ext]
                            if file_size > len(head_ext):
                                tail_start = max(len(head_ext) - 256, file_size - 131072)
                                fp.seek(tail_start)
                                search_bufs.append(fp.read(file_size - tail_start))
                            for buf in search_bufs:
                                pos = 0
                                while True:
                                    stsd_idx = buf.find(b'stsd', pos)
                                    if stsd_idx == -1:
                                        break
                                    if buf is head_ext and stsd_idx + 256 > len(buf) and file_size > len(buf):
                                        fp.seek(len(buf))
                                        head_ext = head_ext + fp.read(stsd_idx + 256 - len(buf))
                                        buf = head_ext
                                    chunk = buf[stsd_idx:stsd_idx + 256]
                                    if b'alac' in chunk:
                                        return 'alac'
                                    if b'Opus' in chunk:
                                        return 'opus'
                                    if b'fLaC' in chunk:
                                        return 'flac'
                                    if b'.mp3' in chunk:
                                        return 'mp3'
                                    if b'mp4a' in chunk:
                                        return 'aac'
                                    pos = stsd_idx + 4

                    if head.startswith(b'fLaC'):
                        return 'flac'
                    if len(head) >= 12 and head.startswith(b'RIFF') and head[8:12] == b'WAVE':
                        return 'pcm_s16le'
                    if head.startswith(b'OggS'):
                        if b'OpusHead' in head:
                            return 'opus'
                        if b'\x01vorbis' in head:
                            return 'vorbis'
                        if b'\x7fFLAC' in head:
                            return 'flac'
                    if head.startswith(b'\x1a\x45\xdf\xa3'):
                        if b'A_OPUS' in head:
                            return 'opus'
                        if b'A_VORBIS' in head:
                            return 'vorbis'
                        if b'A_AAC' in head:
                            return 'aac'
                        if b'A_FLAC' in head:
                            return 'flac'
                        if b'A_MPEG/L3' in head:
                            return 'mp3'
                        if b'A_ALAC' in head:
                            return 'alac'
                        if b'A_PCM' in head:
                            return 'pcm_s16le'
                    if head.startswith(b'ID3'):
                        return 'mp3'
                    if len(head) >= 2 and head[0] == 0xFF:
                        if (head[1] & 0xF6) == 0xF0:
                            return 'aac'
                        if (head[1] & 0xE6) == 0xE2:
                            return 'mp3'
                except Exception:
                    pass

            ext = os.path.splitext(clean_path)[1].lower().lstrip('.')
            unambiguous_ext_to_codec = {
                'aac': 'aac',
                'mp3': 'mp3',
                'opus': 'opus',
                'flac': 'flac',
                'wav': 'pcm_s16le',
            }
            return unambiguous_ext_to_codec.get(ext, 'unknown')

        FFmpegPostProcessor.get_audio_codec = jni_get_audio_codec
        FFmpegPostProcessor.real_run_ffmpeg = jni_real_run_ffmpeg
        _jni_ffmpeg_hooked = True
        print("[JNI FFmpeg] FFmpegPostProcessor hooked successfully to FFmpeg 9.1 JNI")
        return True
    except Exception as e:
        print(f"Error hooking FFmpegPostProcessor: {e}")
        return False

# Attempt hook at import time
_setup_jni_ffmpeg()


def _has_ffmpeg_bridge():
    try:
        from com.ytdlp.ffmpeg import FFmpegBridge  # noqa: F401
        return True
    except Exception:
        return False


def reload_ytdlp():
    """Reload yt_dlp module from dynamic update package if available."""
    global yt_dlp, _jni_ffmpeg_hooked
    with _reload_lock:
        with _state_lock:
            if _active_tasks or _active_ops > 0:
                return json.dumps({"status": "error", "error": "Downloads in progress"})

        old_yt_dlp = yt_dlp
        old_path = list(sys.path)
        old_mods = {
            mod: mod_obj
            for mod, mod_obj in sys.modules.items()
            if mod == 'yt_dlp' or mod.startswith('yt_dlp.')
        }

        update_path = None
        try:
            update_path = _apply_ytdlp_update_path()
            _invalidate_zipimport_cache(update_path)
            for mod in list(sys.modules.keys()):
                if mod == 'yt_dlp' or mod.startswith('yt_dlp.'):
                    sys.modules.pop(mod, None)

            import yt_dlp as reloaded_yt_dlp
            yt_dlp = reloaded_yt_dlp
            _jni_ffmpeg_hooked = False
            if _has_ffmpeg_bridge() and not _setup_jni_ffmpeg():
                raise RuntimeError("Failed to hook FFmpegPostProcessor")
            new_version = yt_dlp.version.__version__ if yt_dlp else "Unknown"
            print(f"[Dynamic Update] Successfully reloaded yt-dlp version: {new_version}", flush=True)
            return json.dumps({"status": "ok", "version": new_version, "path": update_path})
        except Exception as e:
            for mod in list(sys.modules.keys()):
                if mod == 'yt_dlp' or mod.startswith('yt_dlp.'):
                    sys.modules.pop(mod, None)
            sys.path[:] = old_path
            _invalidate_zipimport_cache(update_path)
            sys.modules.update(old_mods)
            yt_dlp = old_yt_dlp
            _jni_ffmpeg_hooked = False
            _setup_jni_ffmpeg()
            err = f"Failed to reload yt-dlp: {e}\n{traceback.format_exc()}"
            print(err, flush=True)
            return json.dumps({"status": "error", "error": err})


def is_available():
    """Check if yt-dlp module is loaded."""
    return json.dumps({"available": yt_dlp is not None, "version": yt_dlp.version.__version__ if yt_dlp else ""})


def get_version():
    """Return the currently installed yt-dlp version."""
    if yt_dlp:
        return yt_dlp.version.__version__
    return "Not installed"


def extract_info(url):
    """Fetch video metadata without downloading."""
    global _active_ops
    if not yt_dlp:
        return json.dumps({"status": "error", "error": "yt-dlp is not loaded"})

    with _state_lock:
        _active_ops += 1

    ydl_opts = {
        'quiet': True,
        'no_warnings': True,
        'skip_download': True,
        'extract_flat': False,
        'noplaylist': True,
    }
    try:
        with yt_dlp.YoutubeDL(ydl_opts) as ydl:
            info = ydl.extract_info(url, download=False)
            if info is None:
                return json.dumps({"status": "error", "error": "Could not extract video information."})

            formats_list = _extract_format_list(info)
            subtitles_list = list(info.get("subtitles", {}).keys()) if info.get("subtitles") else []
            auto_subtitles_list = list(info.get("automatic_captions", {}).keys()) if info.get("automatic_captions") else []

            duration_int = _to_int(info.get("duration"), 0)

            return json.dumps({
                "status": "ok",
                "title": info.get("title", "Unknown") or "Unknown",
                "duration": duration_int,
                "uploader": info.get("uploader", "Unknown") or "Unknown",
                "thumbnail": info.get("thumbnail", "") or "",
                "webpage_url": info.get("webpage_url", url) or url,
                "formats": formats_list,
                "subtitles": subtitles_list,
                "auto_subtitles": auto_subtitles_list,
            }, allow_nan=False)
    except Exception as e:
        return json.dumps({"status": "error", "error": str(e), "traceback": traceback.format_exc()})
    finally:
        with _state_lock:
            _active_ops = max(0, _active_ops - 1)


def get_available_subtitles(url):
    """List available subtitle languages for a URL."""
    global _active_ops
    if not yt_dlp:
        return json.dumps({"status": "error", "error": "yt-dlp is not loaded"})

    with _state_lock:
        _active_ops += 1

    ydl_opts = {'quiet': True, 'skip_download': True}
    try:
        with yt_dlp.YoutubeDL(ydl_opts) as ydl:
            info = ydl.extract_info(url, download=False)
            if not info:
                return json.dumps({"status": "error", "error": "Could not extract info"})
            return json.dumps({
                "status": "ok",
                "manual": list(info.get("subtitles", {}).keys()) if info.get("subtitles") else [],
                "automatic": list(info.get("automatic_captions", {}).keys()) if info.get("automatic_captions") else [],
            })
    except Exception as e:
        return json.dumps({"status": "error", "error": str(e)})
    finally:
        with _state_lock:
            _active_ops = max(0, _active_ops - 1)


def _prune_inactive_progress_locked(keep_task_id):
    if len(_progress_data) <= _MAX_INACTIVE_PROGRESS:
        return
    removable = [
        tid for tid in list(_progress_data.keys())
        if tid != keep_task_id and tid not in _active_tasks
    ]
    overflow = len(_progress_data) - _MAX_INACTIVE_PROGRESS
    for tid in removable[:max(0, overflow)]:
        _progress_data.pop(tid, None)


def download(task_id, url, opts_json, ffmpeg_path=None):
    """Download media with specified options. Returns JSON result."""
    if not yt_dlp:
        return json.dumps({"status": "error", "task_id": task_id, "error": "yt-dlp is not loaded"})

    _setup_jni_ffmpeg()

    try:
        opts = json.loads(opts_json) if isinstance(opts_json, str) else opts_json
        if not isinstance(opts, dict):
            return json.dumps({"status": "error", "task_id": task_id, "error": "Options must be a JSON object"})
    except Exception as e:
        return json.dumps({"status": "error", "task_id": task_id, "error": f"Invalid options JSON: {str(e)}"})

    cancel_event = threading.Event()
    with _state_lock:
        with _progress_lock:
            _cancel_events[task_id] = cancel_event
            _active_tasks.add(task_id)
            _progress_data[task_id] = {
                "status": "starting",
                "downloaded_bytes": 0,
                "total_bytes": 0,
                "speed": 0.0,
                "eta": 0,
                "filename": "",
                "title": "",
            }

    _thread_local.task_id = task_id

    try:
        output_dir = str(opts.get('output_dir') or '.').strip() or '.'
        os.makedirs(output_dir, exist_ok=True)

        outtmpl = os.path.join(output_dir, '%(title)s.%(ext)s')

        ydl_opts = {
            'outtmpl': outtmpl,
            'progress_hooks': [lambda d: _progress_hook(task_id, d)],
            'postprocessor_hooks': [lambda d: _postprocessor_hook(task_id, d)],
            'post_hooks': [lambda filepath: _post_hook(task_id, filepath)],
            'noplaylist': True,
            'quiet': True,
            'no_warnings': True,
            'hls_prefer_native': True,
            '_ytdlp_gui_task_id': task_id,
        }

        # Format specification
        format_spec = str(opts.get('format') or '').strip()
        if format_spec:
            ydl_opts['format'] = format_spec
        else:
            ydl_opts['format'] = (
                'bestvideo[height<=720][ext=mp4]+bestaudio[ext=m4a]'
                '/bestvideo[height<=720]+bestaudio'
                '/best[height<=720]'
            )

        # FFmpeg location (only if a non-JNI binary path is explicitly provided)
        if ffmpeg_path and ffmpeg_path != "jni" and os.path.exists(ffmpeg_path):
            ydl_opts['ffmpeg_location'] = os.path.dirname(ffmpeg_path)

        audio_only = bool(opts.get('audio_only', False))

        # Merge format — default mp4 for maximum compatibility when downloading video
        if not audio_only:
            ydl_opts['merge_output_format'] = str(opts.get('merge_format') or 'mp4').strip() or 'mp4'

        # Subtitles (only enabled when embedding in video or exporting separate file)
        write_subtitles = bool(opts.get('write_subtitles', False))
        embed_subtitles = write_subtitles and bool(opts.get('embed_subtitles', False)) and not audio_only
        download_separate_file = bool(opts.get('download_separate_file', False))
        want_subtitles = write_subtitles and (embed_subtitles or download_separate_file)

        if want_subtitles:
            raw_langs = opts.get('subtitle_langs')
            if isinstance(raw_langs, str):
                sub_langs = [lang.strip() for lang in raw_langs.split(',') if lang.strip()]
            elif isinstance(raw_langs, list):
                sub_langs = [str(lang).strip() for lang in raw_langs if lang and str(lang).strip()]
            else:
                sub_langs = []
            if not sub_langs:
                sub_langs = ['en']

            ydl_opts['writesubtitles'] = True
            ydl_opts['subtitleslangs'] = sub_langs
            ydl_opts['subtitlesformat'] = str(opts.get('subtitle_format') or '').strip() or 'srt/vtt/ass/best'
            if opts.get('auto_subtitles', False):
                ydl_opts['writeautomaticsub'] = True

        postprocessors = []

        if embed_subtitles:
            postprocessors.append({
                'key': 'FFmpegEmbedSubtitle',
                'already_have_subtitle': download_separate_file,
            })

        # Audio-only extraction
        if audio_only:
            audio_fmt = str(opts.get('audio_format') or '').strip().lower() or 'm4a'
            audio_qual = str(opts.get('audio_quality') or '').strip() or '192'
            if not format_spec:
                if audio_fmt in ('m4a', 'aac'):
                    ydl_opts['format'] = 'bestaudio[ext=m4a]/bestaudio/best'
                else:
                    ydl_opts['format'] = 'bestaudio/best'
            postprocessors.append({
                'key': 'FFmpegExtractAudio',
                'preferredcodec': audio_fmt,
                'preferredquality': audio_qual,
            })

        # Lyrics / Metadata
        if opts.get('download_lyrics', False) or opts.get('add_metadata', False):
            postprocessors.append({
                'key': 'FFmpegMetadata',
                'add_metadata': True,
            })

        if postprocessors:
            if not _is_ffmpeg_ready(ffmpeg_path):
                return json.dumps({
                    "status": "error",
                    "task_id": task_id,
                    "error": "FFmpeg is not available for post-processing",
                })
            ydl_opts['postprocessors'] = postprocessors

        if cancel_event.is_set():
            return json.dumps({
                "status": "cancelled",
                "task_id": task_id,
                "filename": "",
                "title": "",
            })

        with yt_dlp.YoutubeDL(ydl_opts) as ydl:
            retcode = ydl.download([url])

        with _progress_lock:
            final_data = dict(_progress_data.get(task_id, {}))
        filename = final_data.get("filename", "") or ""
        title = final_data.get("title", "") or ""
        if not title and filename:
            title = os.path.splitext(os.path.basename(filename))[0]

        if cancel_event.is_set():
            return json.dumps({
                "status": "cancelled",
                "task_id": task_id,
                "filename": filename,
                "title": title,
                "returncode": retcode,
            })

        if retcode != 0:
            return json.dumps({
                "status": "error",
                "task_id": task_id,
                "filename": filename,
                "title": title,
                "returncode": retcode,
                "error": f"yt-dlp exited with code {retcode}",
            })

        return json.dumps({
            "status": "complete",
            "task_id": task_id,
            "filename": filename,
            "title": title,
            "returncode": 0,
        })
    except Exception as e:
        with _progress_lock:
            final_data = dict(_progress_data.get(task_id, {}))
        filename = final_data.get("filename", "") or ""
        title = final_data.get("title", "") or ""
        if not title and filename:
            title = os.path.splitext(os.path.basename(filename))[0]

        is_cancelled = cancel_event.is_set() or (
            yt_dlp is not None and isinstance(e, yt_dlp.utils.DownloadCancelled)
        )
        if is_cancelled:
            return json.dumps({
                "status": "cancelled",
                "task_id": task_id,
                "filename": filename,
                "title": title,
            })
        return json.dumps({
            "status": "error",
            "task_id": task_id,
            "filename": filename,
            "title": title,
            "error": str(e),
            "traceback": traceback.format_exc(),
        })
    finally:
        _thread_local.task_id = None
        with _state_lock:
            with _progress_lock:
                _active_tasks.discard(task_id)
                _cancel_events.pop(task_id, None)
                _prune_inactive_progress_locked(task_id)


def get_progress(task_id):
    """Get current download progress for a task."""
    with _progress_lock:
        data = dict(_progress_data.get(task_id, {
            "status": "unknown",
            "downloaded_bytes": 0,
            "total_bytes": 0,
            "speed": 0.0,
            "eta": 0,
            "filename": "",
            "title": "",
        }))
    data["downloaded_bytes"] = _to_int(data.get("downloaded_bytes"), 0)
    data["total_bytes"] = _to_int(data.get("total_bytes"), 0)
    data["speed"] = _to_float(data.get("speed"), 0.0)
    data["eta"] = _to_int(data.get("eta"), 0)
    return json.dumps(data, allow_nan=False)


def is_ffmpeg_owner(task_id):
    """Return True if task_id is currently executing inside FFmpeg JNI."""
    with _ffmpeg_state_lock:
        return bool(task_id and _active_ffmpeg_task_id == task_id)


def cancel_download(task_id):
    """Signal cancellation for a download task and abort FFmpeg only if task_id owns it."""
    with _ffmpeg_state_lock:
        with _state_lock:
            event = _cancel_events.get(task_id)
            if event is not None:
                event.set()
        is_owner = bool(task_id and _active_ffmpeg_task_id == task_id)

    if event is not None and is_owner:
        try:
            from com.ytdlp.ffmpeg import FFmpegBridge
            FFmpegBridge.cancelFFmpeg()
        except Exception:
            pass

    if event is not None:
        return json.dumps({"status": "cancelled", "ffmpeg_owner": is_owner})
    return json.dumps({"status": "not_found", "ffmpeg_owner": False})


def cleanup_task(task_id):
    """Remove per-task progress and cancel state once caller finishes reading final state."""
    with _state_lock:
        with _progress_lock:
            if task_id in _active_tasks:
                return json.dumps({"status": "active", "task_id": task_id})
            _cancel_events.pop(task_id, None)
            _progress_data.pop(task_id, None)
    return json.dumps({"status": "ok", "task_id": task_id})


# --- Internal helpers ---

def _to_int(val, default=0):
    if val is None:
        return default
    try:
        f = float(val)
        if not math.isfinite(f):
            return default
        return int(round(f))
    except (TypeError, ValueError, OverflowError):
        return default


def _to_float(val, default=0.0):
    if val is None:
        return default
    try:
        f = float(val)
        if not math.isfinite(f):
            return default
        return f
    except (TypeError, ValueError, OverflowError):
        return default


def _progress_hook(task_id, d):
    """Called by yt-dlp during download to report progress."""
    if _is_task_cancelled(task_id):
        raise yt_dlp.utils.DownloadCancelled("Cancelled by user")

    status = d.get("status", "unknown")
    info_dict = d.get("info_dict") or {}
    title = info_dict.get("title") or ""

    with _progress_lock:
        existing = _progress_data.get(task_id, {})
        downloaded = _to_int(d.get("downloaded_bytes"), existing.get("downloaded_bytes", 0))
        raw_total = d.get("total_bytes")
        if raw_total is None:
            raw_total = d.get("total_bytes_estimate")
        total = _to_int(raw_total, existing.get("total_bytes", 0))
        if total <= 0 and status == "finished" and downloaded > 0:
            total = downloaded
        speed = _to_float(d.get("speed"), 0.0)
        eta = _to_int(d.get("eta"), 0)
        filename = d.get("filename") or existing.get("filename", "") or ""
        resolved_title = title or existing.get("title", "") or ""

        _progress_data[task_id] = {
            "status": status,
            "downloaded_bytes": downloaded,
            "total_bytes": total,
            "speed": speed,
            "eta": eta,
            "filename": filename,
            "title": resolved_title,
        }


def _postprocessor_hook(task_id, d):
    """Called by yt-dlp during post-processing to capture the final output filepath."""
    if _is_task_cancelled(task_id):
        raise yt_dlp.utils.DownloadCancelled("Cancelled by user")

    status = d.get("status", "")
    info_dict = d.get("info_dict") or {}
    filepath = info_dict.get("filepath") or info_dict.get("_filename") or ""
    title = info_dict.get("title") or ""

    with _progress_lock:
        existing = dict(_progress_data.get(task_id, {
            "status": "postprocessing",
            "downloaded_bytes": 0,
            "total_bytes": 0,
            "speed": 0.0,
            "eta": 0,
            "filename": "",
            "title": "",
        }))
        if title:
            existing["title"] = title
        if status == "finished" and filepath:
            existing["filename"] = filepath
        elif status == "started":
            existing["status"] = "postprocessing"
        _progress_data[task_id] = existing


def _post_hook(task_id, filepath):
    """Called by yt-dlp after all postprocessors and file moves complete."""
    if _is_task_cancelled(task_id):
        raise yt_dlp.utils.DownloadCancelled("Cancelled by user")
    if not filepath:
        return
    with _progress_lock:
        existing = dict(_progress_data.get(task_id, {
            "status": "finished",
            "downloaded_bytes": 0,
            "total_bytes": 0,
            "speed": 0.0,
            "eta": 0,
            "filename": "",
            "title": "",
        }))
        existing["filename"] = filepath
        existing["status"] = "finished"
        _progress_data[task_id] = existing


def _extract_format_list(info):
    """Extract a simplified format list from video info (including audio-only formats)."""
    formats = info.get("formats", []) or []
    result = []
    seen = set()
    for f in formats:
        if not isinstance(f, dict):
            continue
        raw_height = f.get("height")
        vcodec = f.get("vcodec")
        acodec = f.get("acodec")
        ext = (f.get("ext") or "").lower()
        if (vcodec == "none" and acodec in (None, "none")) or ext == "mhtml":
            continue
        parsed_height = _to_int(raw_height, 0)
        if parsed_height > 0 and vcodec != "none":
            height = parsed_height
            key = height
        elif (parsed_height <= 0 or vcodec == "none") and acodec not in (None, "none"):
            height = None
            key = ("audio", f.get("format_id") or f.get("ext") or "")
        else:
            continue

        if key not in seen:
            seen.add(key)
            raw_size = f.get("filesize")
            if raw_size is None:
                raw_size = f.get("filesize_approx")
            result.append({
                "height": height,
                "ext": f.get("ext", "mp4") or "mp4",
                "filesize": _to_int(raw_size, 0),
                "format_note": f.get("format_note", "") or "",
                "format_id": f.get("format_id", "") or "",
            })
    return sorted(result, key=lambda x: (x["height"] is None, x["height"] or 0))
