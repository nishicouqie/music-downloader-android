package com.nishicouqie.musicdl

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 一次下载任务。
 *
 * 元数据是后面所有步骤的输入，只能先取；拿到之后三条线并发跑：
 *   · 歌词（含时间轴）
 *   · iTunes → 封面
 *   · 音源解析 → 音频下载
 * 音频先下完就等封面/歌词，最后统一打标签落盘。
 * 总耗时从「相加」变成「取最大值」。
 */
class Job(
    val id: String,
    private val song: JSONObject,
    private val ctx: Context,
    private val cfg: Config,
    private val storage: Storage,
    private val emit: (JSONObject) -> Unit
) {
    val cancelled = AtomicBoolean(false)
    private var files = JSONArray()
    private var lrcWarned = false

    private fun ev(vararg pairs: Pair<String, Any?>): JSONObject {
        val o = JSONObject()
        o.put("jobId", id)
        for ((k, v) in pairs) o.put(k, v ?: JSONObject.NULL)
        emit(o)
        return o
    }

    private fun stage(text: String, step: Int, total: Int) =
        ev("type" to "stage", "text" to text, "step" to step, "totalSteps" to total)

    private fun warn(text: String, hint: String = "") =
        ev("type" to "warn", "text" to text, "hint" to hint)

    /** 声明并发的几条线，界面立刻显示多行 */
    private fun declareTasks(items: List<Triple<String, String, String>>) {
        ev("type" to "tasks", "items" to JSONArray().apply {
            items.forEach { (k, label, state) ->
                put(JSONObject().apply {
                    put("key", k); put("label", label); put("state", state)
                })
            }
        })
    }

    private fun task(key: String, state: String, label: String = "", detail: String = "") =
        ev("type" to "task", "key" to key, "state" to state,
           "label" to label, "detail" to detail)

    fun run() {
        ev("type" to "status", "status" to "running")
        val totalSteps = 7
        try {
            val sid = song.optString("id")

            // ---------- 元数据（所有并发任务的公共输入）----------
            stage("获取歌曲信息…", 1, totalSteps)
            val d = Sources.detail(sid)
            ev("type" to "meta", "meta" to JSONObject().apply {
                put("title", d.optString("title"))
                put("artist", d.optString("artist"))
                put("album", d.optString("album"))
                put("cover", d.optString("cover"))
                put("duration", d.optLong("duration"))
                put("id", sid)
                put("vip", d.optInt("fee") == 1 || d.optInt("fee") == 4)
            })

            val wantLrc = cfg.embedLyrics || cfg.writeLrc
            val wantCover = cfg.embedCover

            declareTasks(listOf(
                Triple("lyric", "正在抓取歌词和时间轴…",
                       if (wantLrc) "running" else "skipped"),
                Triple("cover", "正在抓取封面…",
                       if (wantCover) "running" else "skipped"),
                Triple("audio", "正在解析音源…", "running")
            ))

            val coverReady = CountDownLatch(1)
            val lyricReady = CountDownLatch(1)

            var itunes: JSONObject? = null
            var cover: ByteArray? = null
            var coverMime = "image/jpeg"
            var coverDesc = "已跳过"
            var bilingual = ""
            var original = ""
            var synced: List<Pair<Int, String>> = emptyList()

            // 并发线里的异常收集起来，join 之后再统一处理
            val errs: MutableList<Throwable> =
                Collections.synchronizedList(mutableListOf<Throwable>())

            // ---------- 线 1：iTunes → 封面 ----------
            val tCover = Thread {
                try {
                    if (!wantCover) {
                        task("cover", "skipped", "封面", "设置里关闭了")
                        return@Thread
                    }
                    task("cover", "running", "正在抓取封面…")
                    val it = try {
                        Sources.itunesLookup(d.optString("title"), d.optString("artist"))
                    } catch (e: Exception) {
                        warn("iTunes 查询失败：${e.message}")
                        null
                    }
                    itunes = it
                    if (it != null) {
                        ev("type" to "itunes", "info" to JSONObject().apply {
                            put("genre", it.optString("primaryGenreName"))
                            put("track",
                                "${it.optInt("trackNumber")}/${it.optInt("trackCount")}")
                        })
                    }
                    try {
                        val (b, m, desc) = fetchCover(d, it)
                        cover = b; coverMime = m; coverDesc = desc
                        ev("type" to "cover", "info" to JSONObject().apply {
                            put("desc", desc); put("kb", (b?.size ?: 0) / 1024)
                        })
                        task("cover", "done", "封面", desc)
                    } catch (e: Exception) {
                        warn("封面获取失败：${e.message}")
                        task("cover", "failed", "封面", "获取失败")
                    }
                } catch (e: Exception) {
                    warn("封面线程异常：${e.message}")
                    task("cover", "failed", "封面", e.message ?: "")
                } finally {
                    coverReady.countDown()
                }
            }

            // ---------- 线 2：歌词 ----------
            val tLyric = Thread {
                try {
                    if (!wantLrc) {
                        task("lyric", "skipped", "歌词", "设置里关闭了")
                        return@Thread
                    }
                    task("lyric", "running", "正在抓取歌词和时间轴…")
                    val (b, o, s) = Sources.lyric(sid)
                    bilingual = b; original = o; synced = s
                    if (s.isNotEmpty()) {
                        val extra = b.lines().size - o.lines().size
                        ev("type" to "lyric", "info" to JSONObject().apply {
                            put("lines", s.size); put("translated", maxOf(extra, 0))
                        })
                        val ex = if (extra > 0) "，译文 ${extra} 行" else ""
                        task("lyric", "done", "歌词时间轴", "${s.size} 行$ex")
                    } else {
                        warn("这首歌没有时间轴歌词（纯音乐或冷门曲目）")
                        task("lyric", "done", "歌词时间轴", "无时间轴（纯音乐？）")
                    }
                } catch (e: Exception) {
                    warn("歌词获取失败：${e.message}")
                    task("lyric", "failed", "歌词", e.message ?: "")
                } finally {
                    lyricReady.countDown()
                }
            }

            // ---------- 线 3：音源 → 下载 → 打标签 ----------
            val tAudio = Thread {
                try {
                    val fmt = cfg.format
                    val wants = if (fmt == "both") listOf("flac", "mp3") else listOf(fmt)
                    val stem = Sources.sanitize(
                        "${d.optString("artist")} - ${d.optString("title")}")

                    for (want in wants) {
                        if (cancelled.get()) throw Http.CancelledException()

                        task("audio", "running", "正在解析 ${want.uppercase()} 音源…")
                        val audio = Sources.resolveAudio(sid, want, cfg,
                            keyword = "${d.optString("title")} ${d.optString("artist")}"
                        ) { m -> warn(m) }
                        ev("type" to "channel", "info" to JSONObject().apply {
                            put("ext", audio.ext); put("channel", audio.channel)
                            put("level", audio.levelCn)
                        })
                        task("audio", "running", "正在下载歌曲（${audio.levelCn}）…")
                        stage("下载 ${audio.levelCn}…", 6, totalSteps)

                        val tmp = File.createTempFile("download_", "." + audio.ext,
                                                      ctx.cacheDir)
                        val last = longArrayOf(0)
                        Http.download(audio.url, "https://music.163.com/",
                            cfg.activeCookie().takeIf { audio.channel == "official" },
                            tmp.outputStream(), { done, total, speed ->
                                val now = System.currentTimeMillis()
                                if (now - last[0] >= 260 || (total > 0 && done >= total)) {
                                    last[0] = now
                                    val eta = if (speed > 0 && total > 0)
                                        (total - done) / speed else 0.0
                                    ev("type" to "progress", "ext" to audio.ext,
                                       "done" to done, "total" to total,
                                       "speed" to speed, "eta" to eta)
                                }
                            }, { cancelled.get() })

                        // 音频可能比封面/歌词先好，这里等它们。
                        // 加超时兜底：万一某条线卡住，不能让整个任务永远挂着。
                        if (coverReady.count > 0 || lyricReady.count > 0) {
                            task("audio", "running", "音频已下完，等待封面与歌词…")
                        }
                        if (!coverReady.await(90, TimeUnit.SECONDS)) {
                            warn("等待封面超时（90 秒），先用已有信息打标签")
                        }
                        if (!lyricReady.await(30, TimeUnit.SECONDS)) {
                            warn("等待歌词超时，先用已有信息打标签")
                        }

                        stage("写入标签与封面（${audio.ext.uppercase()}）…", 7, totalSteps)
                        task("audio", "running",
                             "正在写入标签（${audio.ext.uppercase()}）…")

                        val meta = buildMeta(d, itunes, "music.163.com")
                        val tag = Tagger.Tag(
                            title = meta.optString("title"),
                            artist = meta.optString("artist"),
                            album = meta.optString("album"),
                            date = meta.optString("date"),
                            genre = meta.optString("genre"),
                            track = meta.optString("track"),
                            disc = meta.optString("disc"),
                            comment = "网易云音乐 ID $sid | " +
                                      "https://music.163.com/#/song?id=$sid",
                            source = "music.163.com / ${audio.channel}",
                            cover = if (wantCover) cover else null,
                            coverMime = coverMime,
                            lyricBilingual = if (cfg.embedLyrics) bilingual else "",
                            lyricOriginal = if (cfg.embedLyrics) original else "",
                            synced = if (cfg.embedLyrics) synced else emptyList()
                        )
                        val tagged = try {
                            Tagger.write(tmp, tag); true
                        } catch (e: Exception) {
                            warn("标签写入失败：${e.message}（音频本身没问题）")
                            false
                        }

                        val finalSize = tmp.length()
                        val saved = storage.save(cfg, tmp, "$stem.${audio.ext}")

                        // 旁挂 .lrc：Android 11+ 不让非媒体文件进 Music/，
                        // 绝对不能让它把整个任务搞挂
                        if (cfg.writeLrc && bilingual.isNotBlank() && !lrcWarned) {
                            try {
                                val lrcTmp = File.createTempFile("lyric_", ".lrc",
                                                                 ctx.cacheDir)
                                lrcTmp.writeText(bilingual, Charsets.UTF_8)
                                val where = storage.save(cfg, lrcTmp, "$stem.lrc")
                                if (!where.contains("/Music/")) {
                                    lrcWarned = true
                                    warn("受 Android 限制，.lrc 放不进音乐目录，" +
                                         "已存到 $where（歌词同样已嵌进音频文件）")
                                }
                            } catch (e: Exception) {
                                lrcWarned = true
                                warn("旁挂 .lrc 写入失败：${e.message}" +
                                     "（歌词已嵌入音频，不影响使用）")
                            }
                        }

                        files.put(JSONObject().apply {
                            put("ext", audio.ext); put("path", saved)
                            put("size", finalSize)
                            put("level", audio.levelCn); put("channel", audio.channel)
                            put("cover", coverDesc); put("lyricLines", synced.size)
                            put("tagged", tagged)
                        })
                        ev("type" to "file", "ext" to audio.ext, "path" to saved,
                           "size" to finalSize, "level" to audio.levelCn,
                           "channel" to audio.channel, "cover" to coverDesc,
                           "lyricLines" to synced.size, "tagged" to tagged)
                    }
                    val exts = (0 until files.length()).mapNotNull {
                        files.optJSONObject(it)?.optString("ext")?.uppercase()
                    }
                    task("audio", "done", "歌曲文件",
                         if (exts.isEmpty()) "完成" else exts.joinToString("、"))
                } catch (e: Throwable) {
                    errs.add(e)
                }
            }

            // ---------- 三条线一起起跑 ----------
            val threads = listOf(tCover, tLyric, tAudio)
            threads.forEach { it.isDaemon = true; it.start() }
            threads.forEach { it.join() }

            if (cancelled.get()) {
                ev("type" to "status", "status" to "cancelled")
                return
            }
            errs.firstOrNull()?.let { throw it }

            ev("type" to "status", "status" to "done", "files" to files)
        } catch (e: Http.CancelledException) {
            ev("type" to "status", "status" to "cancelled")
        } catch (e: Sources.MusicException) {
            ev("type" to "status", "status" to "error", "error" to e.toJson())
        } catch (e: Exception) {
            ev("type" to "status", "status" to "error", "error" to JSONObject().apply {
                put("message", "意外错误：${e.javaClass.simpleName}: ${e.message}")
                put("hint", "把这条信息反馈给开发者")
                put("code", "UNEXPECTED")
            })
        }
    }

    // ---------------------------------------------------------- 封面

    private fun fetchCover(d: JSONObject, it: JSONObject?): Triple<ByteArray?, String, String> {
        val cands = mutableListOf<Triple<Int, ByteArray, String>>()
        val mode = cfg.coverSource

        if (mode != "itunes") {
            val url = d.optString("cover")
            if (url.isNotBlank()) {
                try {
                    val b = Http.bytes(url, referer = "https://music.163.com/",
                        ua = Http.UA_DESKTOP, retries = 2)
                    val (w, h) = Tagger.imageSize(b)
                    if (w > 0) cands.add(Triple(w * h, b, "网易云 ${w}×${h}"))
                } catch (_: Exception) {}
            }
        }
        if (mode != "netease" && it != null) {
            val art = it.optString("artworkUrl100")
            if (art.isNotBlank()) {
                val base = art.replace(Regex("/\\d+x\\d+(bb|sr)?\\.(jpg|png)$"), "/{size}.jpg")
                val want = if (cfg.coverMax > 0) cfg.coverMax else 3000
                for (size in listOf("${want}x${want}bb", "1200x1200bb", "600x600bb")) {
                    try {
                        val b = Http.bytes(base.replace("{size}", size),
                            referer = "https://music.apple.com/", ua = Http.UA_DESKTOP,
                            retries = 1)
                        val (w, h) = Tagger.imageSize(b)
                        if (w > 0) { cands.add(Triple(w * h, b, "iTunes ${w}×${h}")); break }
                    } catch (_: Exception) {}
                }
            }
        }
        if (cands.isEmpty()) return Triple(null, "image/jpeg", "未取到")
        cands.sortByDescending { it.first }
        val best = cands.first()
        val mime = if (best.second.size > 8 && best.second[0] == 0x89.toByte())
            "image/png" else "image/jpeg"
        return Triple(best.second, mime, best.third)
    }

    // ---------------------------------------------------------- 标签

    private fun buildMeta(d: JSONObject, it: JSONObject?, src: String): JSONObject {
        val m = JSONObject().apply {
            put("title", d.optString("title")); put("artist", d.optString("artist"))
            put("album", d.optString("album")); put("date", ""); put("genre", "")
            put("track", ""); put("disc", ""); put("source", src)
        }
        val pt = d.optLong("publishTime")
        if (pt > 0) m.put("date", java.text.SimpleDateFormat("yyyy-MM-dd",
            java.util.Locale.US).format(java.util.Date(pt)))
        val tr = d.optInt("track"); val sz = d.optInt("albumSize")
        if (tr > 0) m.put("track", if (sz > 0) "$tr/$sz" else "$tr")
        val dc = d.optString("disc")
        if (dc.isNotBlank()) m.put("disc", "$dc/1")

        if (it != null) {
            if (it.optInt("trackNumber") > 0) {
                val tn = it.optInt("trackNumber"); val tc = it.optInt("trackCount")
                m.put("track", if (tc > 0) "$tn/$tc" else "$tn")
            }
            if (it.optInt("discNumber") > 0) {
                val dn = it.optInt("discNumber"); val dcn = it.optInt("discCount")
                m.put("disc", if (dcn > 0) "$dn/$dcn" else "$dn")
            }
            if (it.optString("primaryGenreName").isNotBlank())
                m.put("genre", it.optString("primaryGenreName"))
            if (it.optString("releaseDate").isNotBlank())
                m.put("date", it.optString("releaseDate").take(10))
            if (it.optString("collectionName").isNotBlank())
                m.put("album", it.optString("collectionName"))
        }
        return m
    }
}
