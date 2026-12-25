package jp.example.dartspractice

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {
    data class Dart(val kind: String, val points: Int, val round: Int, val order: Int, val total: Int, val bonus: Int)
    data class Game(val id: Long, val target: Int, val score: Int, val start: Long, val end: Long, val darts: List<Dart>)

    private val prefs by lazy { getSharedPreferences("darts", MODE_PRIVATE) }
    private val games = mutableListOf<Game>()
    private val darts = mutableListOf<Dart>()
    private val round = mutableListOf<Pair<String, Int>>()
    private var target = 150
    private var score = 0
    private var started = System.currentTimeMillis()
    private var listening = false
    private var recognizer: SpeechRecognizer? = null
    private lateinit var targetInput: EditText
    private lateinit var scoreView: TextView
    private lateinit var roundView: TextView
    private lateinit var partialView: TextView
    private lateinit var statusView: TextView
    private lateinit var voiceButton: Button
    private lateinit var historyView: TextView
    private var exportText: String? = null
    private val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.JAPAN)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        load()
        val scroll = ScrollView(this)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(22, 18, 22, 30) }
        scroll.addView(root); setContentView(scroll)
        fun text(s: String, size: Float = 16f) = TextView(this).apply { text = s; textSize = size; setPadding(0, 9, 0, 7) }
        fun button(s: String, f: () -> Unit) = Button(this).apply { text = s; setOnClickListener { f() } }
        root.addView(text("ブル練習", 27f))
        val tr = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        targetInput = EditText(this).apply { setText("150"); inputType = 2; hint = "目標点" }
        tr.addView(targetInput, LinearLayout.LayoutParams(0, -2, 1f))
        tr.addView(button("目標設定") { val n = targetInput.text.toString().toIntOrNull(); if (n == null || n < 1) toast("1点以上で入力してな") else { target = n; reset(false); refresh() } })
        root.addView(tr)
        scoreView = text("", 32f); root.addView(scoreView)
        roundView = text(""); root.addView(roundView)
        root.addView(text("手動入力：次の1本"))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(button("インブル\n5点") { add("インブル", 5) }, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(button("アウター\n2点") { add("アウター", 2) }, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(button("ミス\n0点") { add("ミス", 0) }, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(row)
        root.addView(button("直前の1本を修正") { correctLast() })
        root.addView(button("直前ラウンドを取り消す") { undoRound() })
        root.addView(text("音声入力"))
        voiceButton = button("音声入力を開始") { if (listening) stopListening() else startListening() }; root.addView(voiceButton)
        partialView = text("認識中のテキスト：—"); root.addView(partialView)
        statusView = text("停止中"); root.addView(statusView)
        root.addView(text("話し方の例：「インブル、アウター、ミス」"))
        root.addView(button("現在のゲームをリセット") { reset(true); refresh() })
        root.addView(text("履歴・統計", 22f))
        historyView = text(""); root.addView(historyView)
        root.addView(button("ゲーム集計CSVを書き出す") { exportCsv(false) })
        root.addView(button("投球詳細CSVを書き出す") { exportCsv(true) })
        root.addView(button("JSONバックアップ") { startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).setType("application/json").addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_TITLE, "darts_backup.json"), 11) })
        root.addView(button("JSONバックアップを復元") { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("application/json").addCategory(Intent.CATEGORY_OPENABLE), 12) })
        root.addView(text("音声認識の精度・部分結果・連続動作は端末の認識サービスや通信状態に依存します。"))
        refresh()
    }

    private fun add(kind: String, points: Int) {
        if (score >= target) return
        round.add(kind to points)
        if (round.size == 3) {
            val bonus = if (round.all { it.second > 0 }) 10 else 0
            round.forEachIndexed { i, d -> score += d.second; darts.add(Dart(d.first, d.second, darts.size / 3 + 1, i + 1, score, if (i == 2) bonus else 0)) }
            if (bonus > 0) { score += bonus; val last = darts.last(); darts[darts.lastIndex] = last.copy(total = score, bonus = bonus) }
            round.clear()
            if (score >= target) finishGame()
        }
        refresh()
    }

    private fun correctLast() {
        val choices = arrayOf("インブル（5点）", "アウター（2点）", "ミス（0点）")
        if (round.isEmpty() && darts.isEmpty()) { toast("修正できる投球がないで"); return }
        android.app.AlertDialog.Builder(this).setTitle("直前の1本を修正").setItems(choices) { _, which ->
            val replacement = listOf("インブル" to 5, "アウター" to 2, "ミス" to 0)[which]
            if (round.isNotEmpty()) {
                round[round.lastIndex] = replacement
            } else {
                val lastRound = darts.last().round
                val startIndex = darts.indexOfLast { it.round == lastRound }
                val old = darts.last()
                darts[darts.lastIndex] = old.copy(kind = replacement.first, points = replacement.second)
                var running = darts.getOrNull(startIndex - 1)?.total ?: 0
                for (i in startIndex until darts.size) {
                    val d = darts[i]
                    running += d.points
                    val isLast = i == darts.lastIndex
                    val bonus = if (isLast && darts.drop(startIndex).all { it.points > 0 }) 10 else 0
                    running += bonus
                    darts[i] = d.copy(total = running, bonus = bonus)
                }
                score = running
            }
            refresh()
        }.setNegativeButton("キャンセル", null).show()
    }

    private fun undoRound() {
        if (round.isNotEmpty()) round.clear() else if (darts.isNotEmpty()) {
            val lastRound = darts.last().round
            while (darts.isNotEmpty() && darts.last().round == lastRound) darts.removeAt(darts.lastIndex)
            score = darts.lastOrNull()?.total ?: 0
        }
        refresh()
    }

    private fun finishGame() {
        games.add(0, Game(System.currentTimeMillis(), target, score, started, System.currentTimeMillis(), darts.toList()))
        save(); toast("達成！保存して次のゲームを始めたで"); reset(false)
    }

    private fun reset(changeTarget: Boolean) {
        stopListening(); if (changeTarget) target = targetInput.text.toString().toIntOrNull()?.coerceAtLeast(1) ?: 150
        score = 0; darts.clear(); round.clear(); started = System.currentTimeMillis(); targetInput.setText(target.toString())
    }

    private fun refresh() {
        scoreView.text = "$score / $target 点"
        roundView.text = "次のラウンド ${darts.size / 3 + 1}　入力済み ${round.size}/3本"
        if (::historyView.isInitialized) showHistory()
    }

    private fun startListening() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) { toast("音声認識サービスが見つからへん"); return }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 41); return }
        listening = true; voiceButton.text = "音声入力を停止"; listenAgain()
    }

    private fun listenAgain() {
        if (!listening) return
        try {
            recognizer?.destroy(); recognizer = SpeechRecognizer.createSpeechRecognizer(this)
            recognizer?.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) { statusView.text = "聞き取り中…" }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() { statusView.text = "認識処理中…" }
                override fun onError(error: Int) { statusView.text = "再接続中（$error）"; if (listening) partialView.postDelayed({ listenAgain() }, 400) }
                override fun onResults(results: Bundle?) {
                    val s = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                    partialView.text = "認識結果：$s"; parseSpeech(s)
                    if (listening) partialView.postDelayed({ listenAgain() }, 300)
                }
                override fun onPartialResults(partialResults: Bundle?) { partialView.text = "認識中：" + (partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: "") }
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ja-JP"); putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5); putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 800L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 500L)
            }
            recognizer?.startListening(i)
        } catch (e: Exception) { statusView.text = "開始エラー：${e.message}" }
    }

    private fun parseSpeech(raw: String) {
        var s = raw.lowercase(Locale.JAPAN).replace(" ", "").replace("、", ",").replace("。", ",")
        val words = listOf("アウターブル" to ("アウター" to 2), "インブル" to ("インブル" to 5), "インナー" to ("インブル" to 5), "アウター" to ("アウター" to 2), "outer" to ("アウター" to 2), "inner" to ("インブル" to 5), "ミス" to ("ミス" to 0), "外れ" to ("ミス" to 0), "はずれ" to ("ミス" to 0), "miss" to ("ミス" to 0), "ゼロ" to ("ミス" to 0), "ブル" to ("インブル" to 5)).sortedByDescending { it.first.length }
        var count = 0
        while (s.isNotEmpty() && count < 3) {
            val w = words.firstOrNull { s.contains(it.first) } ?: break
            add(w.second.first, w.second.second); s = s.replaceFirst(w.first, ""); count++
        }
        if (count == 0) statusView.text = "投球語を判別できず。手動入力で補正してな"
    }

    private fun stopListening() {
        listening = false; recognizer?.cancel(); recognizer?.destroy(); recognizer = null
        if (::voiceButton.isInitialized) voiceButton.text = "音声入力を開始"
        if (::statusView.isInitialized) statusView.text = "音声入力は停止中"
    }

    private fun showHistory() {
        val all = games.flatMap { it.darts }; val bulls = all.count { it.kind != "ミス" }; val inner = all.count { it.kind == "インブル" }
        fun rate(n: Int, d: Int) = if (d == 0) "0.0" else String.format(Locale.JAPAN, "%.1f", n * 100.0 / d)
        val out = mutableListOf("達成ゲーム ${games.size}件 / 総投数 ${all.size}本", "ブル率 ${rate(bulls, all.size)}% / インブル率 ${rate(inner, all.size)}%")
        out.add("投順別ブル率：" + (1..3).joinToString("　") { p -> val ds = all.filter { it.order == p }; "$p本目 ${rate(ds.count { it.kind != "ミス" }, ds.size)}%" })
        out.add("―― 最近の記録 ――")
        games.take(15).forEach { out.add("${fmt.format(Date(it.end))}　${it.score}/${it.target}点　${it.darts.size}投") }
        historyView.text = out.joinToString("\n")
    }

    private fun save() {
        val a = JSONArray(); games.forEach { g -> a.put(gameJson(g)) }; prefs.edit().putString("games", a.toString()).apply()
    }
    private fun gameJson(g: Game) = JSONObject().put("id", g.id).put("target", g.target).put("score", g.score).put("start", g.start).put("end", g.end).put("darts", JSONArray().also { a -> g.darts.forEach { d -> a.put(JSONObject().put("kind", d.kind).put("points", d.points).put("round", d.round).put("order", d.order).put("total", d.total).put("bonus", d.bonus)) } })
    private fun load() {
        try { val a = JSONArray(prefs.getString("games", "[]")); for (i in 0 until a.length()) games.add(parseGame(a.getJSONObject(i))) } catch (_: Exception) { games.clear() }
    }
    private fun parseGame(o: JSONObject): Game {
        val a = o.getJSONArray("darts"); val ds = mutableListOf<Dart>()
        for (i in 0 until a.length()) { val d = a.getJSONObject(i); ds.add(Dart(d.getString("kind"), d.getInt("points"), d.getInt("round"), d.getInt("order"), d.getInt("total"), d.optInt("bonus"))) }
        return Game(o.getLong("id"), o.getInt("target"), o.getInt("score"), o.getLong("start"), o.getLong("end"), ds)
    }

    private fun exportCsv(detail: Boolean) {
        val lines = mutableListOf<String>()
        if (detail) {
            lines.add("ゲーム番号,記録ID,開始日時,達成日時,目標スコア,達成スコア,総投通番,ラウンド,ラウンド内投順,投球結果,投球点,投球後累計スコア,ラウンドボーナス")
            games.asReversed().forEachIndexed { gi, g -> g.darts.forEachIndexed { ti, d -> lines.add(listOf(gi+1,g.id,q(fmt.format(Date(g.start))),q(fmt.format(Date(g.end))),g.target,g.score,ti+1,d.round,d.order,q(d.kind),d.points,d.total,d.bonus).joinToString(",")) } }
        } else {
            lines.add("ゲーム番号,記録ID,目標スコア,達成スコア,開始日時,達成日時,経過時間_秒,総投数,インナー数,アウター数,ミス数,ブル数,ブル率_pct,インブル率_pct,ラウンド数,投球結果")
            games.asReversed().forEachIndexed { gi, g -> val n=g.darts.size; val b=g.darts.count{it.kind!="ミス"}; val inn=g.darts.count{it.kind=="インブル"}; val rate=if(n==0) 0.0 else b*100.0/n; val ir=if(n==0) 0.0 else inn*100.0/n
                lines.add(listOf(gi+1,g.id,g.target,g.score,q(fmt.format(Date(g.start))),q(fmt.format(Date(g.end))),(g.end-g.start)/1000,n,inn,b-inn,n-b,b,String.format(Locale.US,"%.1f",rate),String.format(Locale.US,"%.1f",ir),(n+2)/3,q(g.darts.joinToString(" "){it.kind})).joinToString(",")) }
        }
        exportText = lines.joinToString("\n"); val name = if(detail) "bull_practice_throw_details.csv" else "bull_practice_game_summary.csv"
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).setType("text/csv").addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_TITLE,name),10)
    }
    private fun q(s: String) = "\"${s.replace("\"", "\"\"")}\""
    private fun backup() = JSONObject().put("formatVersion",1).put("games",JSONArray().also { a -> games.forEach { a.put(gameJson(it)) } }).toString(2)

    @Deprecated("Activity result API kept minimal for compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode,resultCode,data); if(resultCode!=RESULT_OK || data?.data==null) return
        try {
            val uri=data.data!!
            when(requestCode) {
                10,11 -> { val content=if(requestCode==10) exportText.orEmpty() else backup(); contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use{it.write(content)}; toast("書き出したで") }
                12 -> { val raw=contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use{it.readText()} ?: return; val a=JSONObject(raw).getJSONArray("games"); games.clear(); for(i in 0 until a.length()) games.add(parseGame(a.getJSONObject(i))); save(); refresh(); toast("バックアップを復元したで") }
            }
        } catch(e:Exception) { toast("ファイル処理エラー：${e.message}") }
    }
    private fun toast(s:String)=Toast.makeText(this,s,Toast.LENGTH_SHORT).show()
    override fun onRequestPermissionsResult(requestCode:Int, permissions:Array<out String>, grantResults:IntArray) { super.onRequestPermissionsResult(requestCode,permissions,grantResults); if(requestCode==41 && grantResults.firstOrNull()==PackageManager.PERMISSION_GRANTED) startListening() else if(requestCode==41) toast("マイク権限が必要やで") }
    override fun onDestroy() { stopListening(); super.onDestroy() }
}
