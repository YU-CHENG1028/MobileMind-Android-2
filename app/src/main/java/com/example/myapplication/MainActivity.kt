package com.example.myapplication
//宣告此 Kotlin 類別所屬的套件（Package），Android 專案通常以反向網域名稱命名。

//**通訊與系統服務(System Services & Intent)**
import android.R.attr.action
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Context.INPUT_METHOD_SERVICE
import android.content.Intent
import android.content.IntentFilter
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
//MediaProjection
import android.media.projection.MediaProjectionManager
//Threading & Logs
import android.os.Handler
import android.os.Looper
import android.util.Log
//Android Jetpack & OS
import android.os.Build
import android.os.Bundle
import android.util.Log.e
import androidx.annotation.RequiresApi
//Activity Results
import androidx.activity.result.contract.ActivityResultContracts
//UI Elements & ViewBinding
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import android.widget.Toast
import androidx.appcompat.resources.Compatibility.Api18Impl.setAutoCancel
import androidx.core.content.ContextCompat.getSystemService
import androidx.core.content.ContextCompat.startForegroundService
import com.example.myapplication.ActionResult
import com.example.myapplication.databinding.ActivityMainBinding
//Data Parsing
import com.google.gson.Gson
import org.json.JSONObject
//OkHttp / WebSocket
import okhttp3.*
import kotlin.jvm.java
import android.graphics.Bitmap
import android.util.Base64
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream

//import okhttp3.Response
//import okhttp3.WebSocket
//import okhttp3.WebSocketListener

class MainActivity : AppCompatActivity() {
    // =========================================================
    // Global Variable & Cache Declaration Area
    // =========================================================
    // ViewBinding
    private lateinit var binding: ActivityMainBinding

    //WebSocket(channel)
    private var webSocket: WebSocket? = null

    //OkHttpClient(factory)
    private val client = OkHttpClient()

    // UiTreeJson(String)
    private var lastReceivedUiJson: String = "{}"

    //ScreenShot->Base64(String)
    private var latestScreenshotBase64: String = ""
    // read_ui 同步控制
    private var isWaitingForUiTree = false
    private var isWaitingForScreenshot = false

    // 3. UI 更新廣播接收器
    private val uiUpdateReceiver = object : BroadcastReceiver() {

        override fun onReceive(
            context: Context?,
            intent: Intent?
        ) {

            if (intent?.action == "COM_MOBILEMIND_UI_UPDATED") {

                val json = intent.getStringExtra("UI_JSON")

                Log.d(
                    "DEBUG_FLOW",
                    "=== UI Tree 廣播已收到 ==="
                )

                Log.d(
                    "DEBUG_FLOW",
                    "UI JSON 長度: ${json?.length ?: 0}"
                )

                if (!json.isNullOrEmpty()) {

                    lastReceivedUiJson = json

                    // UI Tree 已經準備好了
                    isWaitingForUiTree = false

                    // 檢查 Screenshot 是否也好了
                    trySendUiScreenData()
                }
            }
        }
    }

    // =========================================================
    // 2. Android 生命週期方法區
    // =========================================================
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 初始化 ViewBinding 並設定畫面
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // 程式啟動時就建立 WebSocket 連線
        connectToWebSocket()

        //初始化發送按鈕點擊
        setupClickListeners()


        if (!isAccessibilityServiceEnabled()) {
            AlertDialog.Builder(this)
                .setTitle("請重新開啟無障礙服務")
                .setMessage("偵測到無障礙服務已關閉，請手動重新開啟。")
                .setPositiveButton("前往設定") { _, _ ->
                    // 跳轉至系統無障礙設定頁面
                    val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    startActivity(intent)
                }
                .setNegativeButton("稍後再說", null)
                .show()
        }

        // 設定鍵盤「發送」鍵監聽 (讓使用者打完字按 Enter 也能發送)
        binding.etCommand.setOnEditorActionListener { v, _, _ ->
            val userInput = v.text.toString()
            if (userInput.isNotBlank()) {
                processCommand(userInput)
                v.text = ""
                true
            } else false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(
                    arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                    100
                )
            }
        }
        Log.d("DEBUG_FLOW", "=== UiTreeService instance: ${UiTreeService.instance} ===")

        androidx.core.content.ContextCompat.registerReceiver(
            this,
            uiUpdateReceiver,
            IntentFilter("COM_MOBILEMIND_UI_UPDATED"),
            androidx.core.content.ContextCompat.RECEIVER_EXPORTED
        )
    }// onCreate 結束

    override fun onStart() {
        super.onStart()
    }

    override fun onStop() {
        super.onStop()
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            unregisterReceiver(uiUpdateReceiver)
        } catch (e: IllegalArgumentException) {
            Log.w("MainActivity", "Receiver 未註冊: ${e.message}")
        }
    }

    // =========================================================
    //  User-Defined Function Area
    // =========================================================
    private fun connectToWebSocket() {
        val request = Request.Builder()
            //Ngrok 隨機網址，且路由結尾為 /ws
            .url("wss://unannealed-controllingly-sarai.ngrok-free.dev/ws")
            //.url("wss://violate-eggbeater-overstuff.ngrok-free.dev/ws")
            //注入 Header 繞過 Ngrok 免費版的 200 OK 網頁攔截，確保 101 握手成功
            .addHeader("ngrok-skip-browser-warning", "true")
            .build()
        //  "Interface"：透過 Listener 處理所有事件
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                // 1. 立即將連線實例指派給全域變數，確保其他方法隨時可用
                this@MainActivity.webSocket = webSocket
                ConnectionHolder.webSocket = webSocket
                // 2. 優化：合併回主執行緒處理所有 UI 與權限相關任務
                runOnUiThread {
                    try {
                        showResult("WebSocket 已連線成功")
                        //  初始化：發送 Initial_messages，喚醒後端的 LangGraph 大腦
                        val initMsg = org.json.JSONObject().apply {
                            put("Initial_messages", "Hello MobileMind")
                        }
                        webSocket.send(initMsg.toString())
                        Log.d("WebSocket", "已成功發送訊號，啟動後端 Agent")

                        Log.d("MobileMind", "連線成功，已主動要求螢幕截圖權限")
                    } catch (e: Exception) {
                        Log.e("WebSocket", "發送初始訊息失敗: ${e.message}")
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                Log.d("DEBUG_FLOW", "=== WebSocket 收到訊息: $text ===")
                try {
                    val jsonForType = JSONObject(text)
                    val type = jsonForType.optString("type", "unknown")

                    when (type) {
                        "initial_message" -> {
                            val data = Gson().fromJson(text, InitialMessage::class.java)
                            runOnUiThread { showResult("【系統連線】${data.message}") }
                        }

                        "ask_user" -> handleAskUser(
                            Gson().fromJson(
                                text,
                                AskUserMessage::class.java
                            )
                        )

                        "task_start" -> handleTaskStart(
                            Gson().fromJson(
                                text,
                                TaskStartMessage::class.java
                            )
                        )

                        "read_ui" -> {
                            Log.d("DEBUG_FLOW", "=== 收到 read_ui 訊息 ===")
                            handleReadUI(Gson().fromJson(text, ReadUiMessage::class.java))
                        }

                        "action_check" -> {
                            Log.d("DEBUG_FLOW", "=== 收到 action_check 訊息 ===")
                            handleActionCheck(Gson().fromJson(text, ActionCheckMessage::class.java))
                        }

                        "operate_command" -> {
                            Log.d("DEBUG_FLOW", "=== 收到 operate_command 訊息 ===")
                            handleOperateCommand(Gson().fromJson(text, OperateCommandMessage::class.java))
                        }

                        "task_end" -> handleTaskEnd(
                            Gson().fromJson(
                                text,
                                TaskEndMessage::class.java
                            )
                        )

                        else -> Log.w("WebSocket", "收到未定義的型態: $type")
                    }
                } catch (e: Exception) {
                    Log.e("WebSocket", "解析失敗: ${e.message}")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                super.onFailure(webSocket, t, response)
                // 連線失敗或中斷[cite: 1]
                runOnUiThread { showResult("連線失敗: ${t.message}") }
                // 斷線時將全域連線重設為 null，以利下次重新連線
                this@MainActivity.webSocket = null
                ConnectionHolder.webSocket = null
            }
        }
        client.newWebSocket(request, listener)
    }

    private fun trySendUiScreenData() {

        Log.d(
            "DEBUG_FLOW",
            "檢查資料是否完整：" +
                    "UI Tree 等待=$isWaitingForUiTree, " +
                    "Screenshot 等待=$isWaitingForScreenshot"
        )

        if (!isWaitingForUiTree && !isWaitingForScreenshot) {

            Log.d(
                "DEBUG_FLOW",
                "✅ UI Tree + Screenshot 都準備完成，開始送給後端"
            )
            sendUiScreenData()
        }
    }

    // 5.  核心傳送函式（確保獨立放在 class 內，不要嵌套在其他函式裡）
    private fun sendUiScreenData() {

        val ws =
            webSocket ?: ConnectionHolder.webSocket

        if (ws == null) {
            Log.e(
                "WebSocket",
                "❌ WebSocket 是 null，無法發送"
            )
            return
        }

        try {
            Log.d(
                "DEBUG_FLOW",
                "=== 準備發送 UI Tree + Screenshot ==="
            )
            Log.d(
                "DEBUG_FLOW",
                "UI Tree 長度: ${lastReceivedUiJson.length}"
            )
            Log.d(
                "DEBUG_FLOW",
                "Screenshot Base64 長度: ${latestScreenshotBase64.length}"
            )
            val currentTime =
                java.text.SimpleDateFormat(
                    "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
                    java.util.Locale.getDefault()
                ).format(java.util.Date())

            val payload =
                UiScreenDataPayload(
                    // lastReceivedUiJson 是 UiTreeService 那邊已經轉好的 JSON 字串，
                    // 這裡要先 parse 回 JsonElement，才能讓 Gson 把它當成巢狀物件序列化，
                    // 而不是被當成單純字串再包一層雙重編碼
                    // 畫面切換中 rootInActiveWindow 為 null 時，UiTreeService 會送出字串 "null"，
                    // parse 出來是 JsonNull，Gson 預設會把 null 欄位整個省略，後端就收不到 ui_tree 而 KeyError，
                    // 所以這裡把 JsonNull 換成空物件，確保 ui_tree 欄位一定存在
                    uiTree = com.google.gson.JsonParser.parseString(lastReceivedUiJson).let {
                        if (it.isJsonNull) com.google.gson.JsonObject() else it
                    },
                    screenShot = latestScreenshotBase64,
                    sentTime = currentTime
                )

            val jsonResponse =
                Gson().toJson(payload)

            ws.send(jsonResponse)
            Log.d(
                "DEBUG_FLOW",
                "✅ UI Tree + Screenshot 已成功發送！" +
                        "總長度: ${jsonResponse.length}"
            )
        } catch (e: Exception) {
            Log.e(
                "DEBUG_FLOW",
                "❌ sendUiScreenData 失敗: ${e.message}",
                e
            )
        }
    }

    private fun sendTaskStartNotification() {
        val channelId = "mobilemind_task_channel"
        val notificationManager = getSystemService(NOTIFICATION_SERVICE)
                as android.app.NotificationManager

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = android.app.NotificationChannel(
                channelId,
                "MobileMind 任務通知",
                android.app.NotificationManager.IMPORTANCE_HIGH
            ).apply { description = "顯示 AI 任務執行狀態" }
            notificationManager.createNotificationChannel(channel)
        }

        // 建立「開始任務」PendingIntent
        val startIntent = Intent(this, TaskActionReceiver::class.java).apply {
            action = TaskActionReceiver.ACTION_TASK_START
        }
        val startPendingIntent = android.app.PendingIntent.getBroadcast(
            this, 1, startIntent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )

        // 建立「取消任務」PendingIntent
        val cancelIntent = Intent(this, TaskActionReceiver::class.java).apply {
            action = TaskActionReceiver.ACTION_TASK_CANCEL
        }
        val cancelPendingIntent = android.app.PendingIntent.getBroadcast(
            this, 2, cancelIntent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )

        val notification = androidx.core.app.NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("MobileMind 任務確認")
            .setContentText("AI 已準備好，請選擇是否開始執行")
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(false)
           // .setStyle(androidx.core.app.NotificationCompat.BigTextStyle()
            //    .bigText("AI 已準備好執行任務，請確認是否開始？"))
            .addAction(R.drawable.ic_launcher_foreground, "開始任務", startPendingIntent)
            .addAction(R.drawable.ic_launcher_foreground, "取消任務", cancelPendingIntent)
            .build()

        notificationManager.notify(TaskActionReceiver.NOTIFICATION_ID, notification)
    }

    // 敏感操作確認通知：無論使用者目前在桌面還是其他 App，都能從畫面上方看到並直接按按鈕回應，
    // 不需要切回本 App。做法跟 sendTaskStartNotification() 一致，只是換一組 action / 通知 ID。
    private fun sendActionCheckNotification(detail: String, reason: String) {
        val channelId = "mobilemind_task_channel"
        val notificationManager = getSystemService(NOTIFICATION_SERVICE)
                as android.app.NotificationManager

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = android.app.NotificationChannel(
                channelId,
                "MobileMind 任務通知",
                android.app.NotificationManager.IMPORTANCE_HIGH
            ).apply { description = "顯示 AI 任務執行狀態" }
            notificationManager.createNotificationChannel(channel)
        }

        // 建立「確認執行」PendingIntent
        val confirmIntent = Intent(this, TaskActionReceiver::class.java).apply {
            action = TaskActionReceiver.ACTION_SENSITIVE_CONFIRM
        }
        val confirmPendingIntent = android.app.PendingIntent.getBroadcast(
            this, 3, confirmIntent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )

        // 建立「取消任務」PendingIntent
        val cancelIntent = Intent(this, TaskActionReceiver::class.java).apply {
            action = TaskActionReceiver.ACTION_SENSITIVE_CANCEL
        }
        val cancelPendingIntent = android.app.PendingIntent.getBroadcast(
            this, 4, cancelIntent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )

        val notification = androidx.core.app.NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("⚠️ 敏感操作確認")
            .setContentText("$detail")
            .setStyle(
                androidx.core.app.NotificationCompat.BigTextStyle()
                    .bigText("$detail\n\n原因：$reason")
            )
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
            .setCategory(androidx.core.app.NotificationCompat.CATEGORY_ALARM) // 提高被系統視為緊急、彈出橫幅的機率
            .setAutoCancel(true)
            .addAction(R.drawable.ic_launcher_foreground, "✅ 確認執行", confirmPendingIntent)
            .addAction(R.drawable.ic_launcher_foreground, "❌ 取消任務", cancelPendingIntent)
            .build()

        notificationManager.notify(TaskActionReceiver.NOTIFICATION_ID_SENSITIVE, notification)
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        val services = listOf(
            "${packageName}/${MyAccessibilityService::class.java.canonicalName}",
            "${packageName}/${UiTreeService::class.java.canonicalName}"
        )
        val settingValue = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false

        return services.all { settingValue.contains(it) }
    }

    // =========================================================
    // JSON Event Handler/Dispatcher
    // ========================================================
    //將後端詢問使用者的必要問題顯示在APP上，並將使用者所說的細節(detail_response)傳給後端。
    // 1. 負責接收並呈現畫面的 Handler
    private fun handleAskUser(data: AskUserMessage) {
        try {
            val askMessages = data.askMessages

            runOnUiThread {
                // 讓畫面上顯示 AI 的問題
                showResult("AI 提問: $askMessages")

                // 💡 關鍵：在這個時候，把傳送按鈕的點擊事件準備好！
                binding.btnVoice.setOnClickListener {
                    val userInput = binding.etCommand.text.toString().trim()
                    if (userInput.isNotEmpty()) {
                        // 呼叫發送函式，把內容傳回給後端
                        sendDetailResponse(userInput)

                        // 清空輸入框
                        binding.etCommand.text.clear()
                    } else {
                        // 如果沒打字，彈出小提示（這裡要記得傳入 Activity 的 context，用 this@MainActivity 最安全）
                        android.widget.Toast.makeText(
                            this@MainActivity,
                            "請輸入回覆內容",
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("WebSocket", "handleAskUser 解析失敗: ${e.message}")
        }
    }

    // 2. 負責把打包好的 JSON 丟回後端的函式（宣告為 private 獨立函式即可）
    private fun sendDetailResponse(userResponse: String) {
        if (webSocket != null) {
            try {
                val currentTime = java.text.SimpleDateFormat(
                    "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
                    java.util.Locale.getDefault()
                ).format(java.util.Date())

                // 實例化 PythonModel.kt 裡的發送模型
                val payload = DetailResponsePayload(
                    detailResponse = userResponse,
                    sentTime = currentTime
                )

                // 直接用 Gson 序列化為純文字，發送出去！
                webSocket?.send(Gson().toJson(payload))
                Log.d("WebSocket", "已發送細節回應: $userResponse")

                runOnUiThread { showResult("我: $userResponse") }
            } catch (e: Exception) {
                Log.e("WebSocket", "發送失敗: ${e.message}")
            }
        }
    }

    //通知APP任務開始(背景、通知、常駐)(顯示: 任務執行中...)任務初始化
    private fun handleTaskStart(data: TaskStartMessage) {
        runOnUiThread {
            showResult("系統通知: 任務已開始。")

            // 直接彈 Dialog 讓使用者選擇
            AlertDialog.Builder(this)
                .setTitle("MobileMind 任務確認")
                .setMessage("AI 已準備好執行任務，是否開始？")
                .setCancelable(false)  // 不能點空白處關掉
                .setPositiveButton("✅ 開始任務") { _, _ ->
                    val currentTime = java.text.SimpleDateFormat(
                        "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
                        java.util.Locale.getDefault()
                    ).format(java.util.Date())
                    val payload = UserConfirmPayload(
                        userconfirm = true,
                        sentTime = currentTime
                    )
                    webSocket?.send(Gson().toJson(payload))
                    Log.d("TaskAction", "使用者確認開始任務")

                    val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                        addCategory(Intent.CATEGORY_HOME)
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    }
                    startActivity(homeIntent)
                }
                .setNegativeButton("❌ 取消任務") { _, _ ->
                    val currentTime = java.text.SimpleDateFormat(
                        "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
                        java.util.Locale.getDefault()
                    ).format(java.util.Date())
                    val payload = UserConfirmPayload(
                        userconfirm = false,
                        sentTime = currentTime
                    )
                    webSocket?.send(Gson().toJson(payload))
                    Log.d("TaskAction", "使用者取消任務")
                }
                .show()
        }
    }

    //  收到 read_ui 時的處置
    private fun handleReadUI(data: ReadUiMessage) {
        Log.d("DEBUG_FLOW", "=== handleReadUI 被呼叫了 ===")

        runOnUiThread {
            showResult("系統通知:AI正在遠端讀取螢幕結構與畫面...")
        }
        captureUiAndScreen()
    }

    private fun handleActionCheck(data: ActionCheckMessage) {
        val detail = data.actionDetail
        val reason = data.sensitiveReason

        runOnUiThread {
            showResult("⚠️ 敏感操作確認: $detail 原因: $reason")
        }

        // 改用通知（而非 AlertDialog），這樣不管使用者當下在桌面還是其他 App，
        // 都會從畫面上方跳出橫幅，並可直接在通知上按「確認執行 / 取消任務」，
        // 不需要切回本 App 才看得到。
        sendActionCheckNotification(detail, reason)
    }

    private fun sendSensitiveConfirm(confirmed: Boolean) {
        val ws = webSocket ?: ConnectionHolder.webSocket
        if (ws == null) {
            Log.e("WebSocket", "WebSocket 是 null，無法送出敏感操作確認")
            return
        }

        try {
            val currentTime = java.text.SimpleDateFormat(
                "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
                java.util.Locale.getDefault()
            ).format(java.util.Date())

            val payload = SensitiveConfirmPayload(
                requestResponse = confirmed,
                sentTime = currentTime
            )
            ws.send(Gson().toJson(payload))

            Log.d("WebSocket", "已送出敏感操作確認: $confirmed")
            runOnUiThread {
                showResult(if (confirmed) "您已確認執行該操作" else "您已取消該操作")
            }
        } catch (e: Exception) {
            Log.e("WebSocket", "送出敏感操作確認失敗: ${e.message}")
        }
    }

    private fun handleOperateCommand(data: OperateCommandMessage) {
        val action = data.currentAction
        runOnUiThread { showResult("AI 執行指令: ${action.actionType}") }

        val service = MyAccessibilityService.instance
        if (service == null) {
            Log.e("WebSocket", "MyAccessibilityService 尚未連接，無法執行操作")
            return
        }

        service.runAction(action) { result ->
            // ========================================
            // 1. 顯示 Action 執行結果
            // ========================================
            when (result) {
                is ActionResult.Success ->
                    Log.d("ActionExec", "操作成功: ${action.actionType}")
                is ActionResult.Failure ->
                    Log.w("ActionExec", "操作失敗: ${result.reason}")
            }
            // 2.等待畫面穩定
            // 動作可能跳出本 APP（例如點開另一個 APP），畫面需要時間載入，
            // 延遲 3 秒讓新畫面穩定後，再重新讀取 UI Tree 回傳給後端
            Handler(Looper.getMainLooper()).postDelayed({
                Log.d("DEBUG_FLOW", "=== 已等待 3 秒，重新取得 UI Tree + Screenshot ===")
                captureUiAndScreen()
            }, 3000L)
        }
    }

    private fun handleTaskEnd(data: TaskEndMessage) {
        val result = data.taskResult
        val process = data.taskProcess
        val errorReason = data.errorReason
        val finalAnswer = data.finalAnswer
        val stats = parseTaskProcess(process)
        val isSuccess = result.contains("成功") && !result.contains("失敗")

        runOnUiThread {
            val notificationManager = getSystemService(NOTIFICATION_SERVICE)
                    as android.app.NotificationManager
            notificationManager.cancel(TaskActionReceiver.NOTIFICATION_ID)  // 撤掉任務開始通知
            notificationManager.cancel(TaskActionReceiver.NOTIFICATION_ID_SENSITIVE) // 任務都結束了，敏感操作確認也不用留著

            showTaskResult(result, isSuccess, stats, process, errorReason, finalAnswer)
        }

        // 跟 action_check 一樣用通知：任務多半是 AI 在別的 App 裡操作，
        // 使用者不一定停在本 App，結束時要能從通知列看到結果
        sendTaskEndNotification(result, isSuccess, stats, process, errorReason, finalAnswer)
    }

    // 後端 task_process 是一段多行文字，例如：
    //   任務總步數：6 / 成功執行的步數：6 / 失敗的次數：1
    // 這裡把數字抓出來；抓不到的欄位為 null，畫面上會退回顯示原始文字
    private data class TaskStats(val total: Int?, val success: Int?, val failed: Int?) {
        val isParsed get() = total != null || success != null || failed != null
    }

    private fun parseTaskProcess(process: String): TaskStats {
        fun find(label: String): Int? =
            Regex("$label\\s*[：:]\\s*(\\d+)").find(process)?.groupValues?.get(1)?.toIntOrNull()

        return TaskStats(
            total = find("任務總步數"),
            success = find("成功執行的步數"),
            failed = find("失敗的次數")
        )
    }

    // 顯示「任務結果」卡片（取代原本一整串文字）
    private fun showTaskResult(
        result: String,
        isSuccess: Boolean,
        stats: TaskStats,
        rawProcess: String,
        errorReason: String?,
        finalAnswer: String?
    ) {
        if (!stats.isParsed) {
            // 格式不如預期時，退回一般文字顯示，避免資訊遺失
            val answerText = if (!finalAnswer.isNullOrBlank()) "\n\n📋 結果資訊：\n$finalAnswer" else ""
            showResult("🏁 任務結束！結果: $result\n${rawProcess.trim()}$answerText")
            return
        }

        val accent = android.graphics.Color.parseColor(if (isSuccess) "#2E7D32" else "#B3261E")

        binding.cardAiResponse.visibility = android.view.View.GONE
        binding.cardTaskResult.visibility = android.view.View.VISIBLE

        binding.tvStatusBadge.text = if (isSuccess) "✓" else "!"
        binding.tvStatusBadge.background.mutate().setTint(accent)
        binding.tvResultTitle.text = if (isSuccess) "任務完成" else "任務失敗"
        binding.tvResultSubtitle.text = result

        // 結果資訊（例如查到的 Android 版本、新增的行程內容）
        if (!finalAnswer.isNullOrBlank()) {
            binding.tvFinalAnswer.text = finalAnswer.trim()
            binding.layoutFinalAnswer.visibility = android.view.View.VISIBLE
        } else {
            binding.layoutFinalAnswer.visibility = android.view.View.GONE
        }

        binding.tvTotalSteps.text = (stats.total ?: "-").toString()
        binding.tvSuccessSteps.text = (stats.success ?: "-").toString()
        binding.tvFailedCount.text = (stats.failed ?: "-").toString()
        // 有失敗次數時用紅色提醒
        binding.tvFailedCount.setTextColor(
            android.graphics.Color.parseColor(if ((stats.failed ?: 0) > 0) "#B3261E" else "#49454F")
        )

        if (!errorReason.isNullOrBlank()) {
            binding.tvErrorReason.text = "失敗原因：$errorReason"
            binding.tvErrorReason.visibility = android.view.View.VISIBLE
        } else {
            binding.tvErrorReason.visibility = android.view.View.GONE
        }

        binding.nestedScrollView.smoothScrollTo(0, 0)
    }

    // 任務結束通知：點通知會回到 MobileMind。跟 sendActionCheckNotification() 共用同一個 channel。
    private fun sendTaskEndNotification(
        result: String,
        isSuccess: Boolean,
        stats: TaskStats,
        rawProcess: String,
        errorReason: String?,
        finalAnswer: String?
    ) {
        val channelId = "mobilemind_task_channel"
        val notificationManager = getSystemService(NOTIFICATION_SERVICE)
                as android.app.NotificationManager

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = android.app.NotificationChannel(
                channelId,
                "MobileMind 任務通知",
                android.app.NotificationManager.IMPORTANCE_HIGH
            ).apply { description = "顯示 AI 任務執行狀態" }
            notificationManager.createNotificationChannel(channel)
        }

        // 點通知 → 回到 MobileMind（已開著就直接拉回前景，不重開）
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPendingIntent = android.app.PendingIntent.getActivity(
            this, 5, openIntent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )

        val summary = if (stats.isParsed) {
            "共 ${stats.total ?: "-"} 步 ・ 成功 ${stats.success ?: "-"} 步 ・ 失敗 ${stats.failed ?: "-"} 次"
        } else {
            rawProcess.trim().replace("\n", " ")
        }
        val bigText = buildString {
            append(result)
            if (!finalAnswer.isNullOrBlank()) append("\n").append(finalAnswer.trim())
            append("\n").append(summary)
            if (!errorReason.isNullOrBlank()) append("\n失敗原因：").append(errorReason)
        }

        val notification = androidx.core.app.NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(if (isSuccess) "✅ 任務完成" else "❌ 任務失敗")
            // 有結果資訊時優先顯示在通知摘要列，使用者不用打開 APP 就能看到答案
            .setContentText(if (!finalAnswer.isNullOrBlank()) finalAnswer.trim() else summary)
            .setStyle(androidx.core.app.NotificationCompat.BigTextStyle().bigText(bigText))
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
            .setCategory(androidx.core.app.NotificationCompat.CATEGORY_STATUS)
            .setColor(android.graphics.Color.parseColor(if (isSuccess) "#2E7D32" else "#B3261E"))
            .setContentIntent(openPendingIntent)
            .setAutoCancel(true)
            .build()

        notificationManager.notify(TaskActionReceiver.NOTIFICATION_ID_TASK_END, notification)
    }

    // =========================================================
    //  Other Alternative User Interaction Function
    // =========================================================
    private fun sendAction(messages: String) {
        // 檢查 WebSocket 是否初始化且連線
        if (webSocket != null) {
            try {
                val currentTime = java.text.SimpleDateFormat(
                    "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
                    java.util.Locale.getDefault()
                ).format(java.util.Date())

                // 💡 直接使用簡潔、無痛的 JSONObject 打包發送，避開 MyRequestData 找不到的問題！
                val replyJson = JSONObject()
                replyJson.put("type", "first_messages") // 根據你的後端邏輯調整型態名稱
                replyJson.put("first_messages", messages)
                replyJson.put("sent_time", currentTime)

                val jsonString = replyJson.toString()
                webSocket?.send(jsonString)
                Log.d("WebSocket", "已發送初始指令訊息: $jsonString")

            } catch (e: Exception) {
                Log.e("WebSocket", "發送失敗: ${e.message}")
            }
        } else {
            Toast.makeText(this, "WebSocket 未連線，無法發送", Toast.LENGTH_SHORT).show()
        }
    }

    // 發送按鈕點擊
    private fun setupClickListeners() {
        binding.btnVoice.setOnClickListener {
            val userInput = binding.etCommand.text.toString().trim()

            if (userInput.isNotEmpty()) {
                // 💡 呼叫剛剛修好的發送方法，把主動指令推給 Python 大腦
                sendAction(userInput)

                // 顯示在畫面上並清空輸入框
                showResult("我 (主動指令): $userInput")
                binding.etCommand.text.clear()
            } else {
                Toast.makeText(this, "請輸入內容", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun processCommand(cmd: String) {
        // 1. 顯示 Toast 讓使用者知道 App 有在動
        Toast.makeText(this, "MobileMind 正在連線...", Toast.LENGTH_SHORT).show()

        // 2. 改為呼叫 WebSocket 的發送函數
        sendAction(cmd)

        //發送完指令後，讓鍵盤自動收起來
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(binding.etCommand.windowToken, 0)
    }

    private fun showResult(message: String) {
        runOnUiThread {
            // 1. 將後端回傳的訊息設定給 XML 中的 TextView（並切回一般訊息卡片、收起任務結果卡片）
            binding.cardTaskResult.visibility = android.view.View.GONE
            binding.cardAiResponse.visibility = android.view.View.VISIBLE
            binding.tvAiResponse.text = message

            // 2. (選配) 如果你希望每次有新回覆時能自動滾動到最上方
            binding.nestedScrollView.smoothScrollTo(0, 0)

            // 原有的 Toast 可以保留，方便除錯
            Toast.makeText(this, "已更新回覆", Toast.LENGTH_SHORT).show()
        }
    }

    private fun bitmapToBase64(bitmap: Bitmap): String {
        // 不縮放：送出的截圖維持手機原始解析度（PNG 無損）。
        // 這樣截圖上的像素座標 = UI Tree 的座標 = 點擊手勢用的座標，三者永遠一致，
        // LLM 憑截圖估出來的 bounds 不需要再換算縮放比例。
        // 若之後網路傳輸變成瓶頸，再考慮縮放，但要同步把縮放比例回傳給後端還原座標。
        val outputStream = ByteArrayOutputStream()
        bitmap.compress(
            Bitmap.CompressFormat.PNG,
            100, // PNG 為無損格式，此參數無效
            outputStream
        )

        return Base64.encodeToString(
            outputStream.toByteArray(),
            Base64.NO_WRAP
        )
    }

    //將截圖與擷取UI Tree功能抽出成一個函式
    private fun captureUiAndScreen() {
        // ========================================
        // 1. 開始新的讀取
        // ========================================

        isWaitingForUiTree = true
        isWaitingForScreenshot = true

        // 清掉上一張截圖
        latestScreenshotBase64 = ""
        // 拿掉MediaProjecttion截圖功能，使用takescreenshot
        // 1. 請 AccessibilityService 擷取目前螢幕
        val accessibilityService = MyAccessibilityService.instance

        if (accessibilityService == null) {
            Log.e(
                "DEBUG_FLOW",
                "❌ MyAccessibilityService 尚未連接，無法截圖"
            )
            isWaitingForScreenshot = false
            trySendUiScreenData()
        } else {
            accessibilityService.takeScreenShot { bitmap ->
                if (bitmap == null) {
                    Log.e(
                        "DEBUG_FLOW",
                        "❌ AccessibilityService 截圖失敗"
                    )
                    isWaitingForScreenshot = false

                    trySendUiScreenData()
                    return@takeScreenShot
                }

                Log.d(
                    "DEBUG_FLOW",
                    "✅ 螢幕截圖成功：${bitmap.width} x ${bitmap.height}"
                )

                lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        val base64 = bitmapToBase64(bitmap)
                        bitmap.recycle()
                        latestScreenshotBase64 = base64

                        Log.d(
                            "DEBUG_FLOW",
                            "✅ Screenshot Base64 長度：${base64.length}"
                        )
                        // Screenshot 已經完成
                        isWaitingForScreenshot = false

                        // 檢查 UI Tree 是否也完成
                        trySendUiScreenData()

                    } catch (e: Exception) {

                        Log.e(
                            "DEBUG_FLOW",
                            "❌ 截圖處理失敗：${e.message}",
                            e
                        )
                        isWaitingForScreenshot = false
                        trySendUiScreenData()
                    }
                }
            }
        }
        // 2. 同時要求 UiTreeService 更新 UI Tree
        val requestUiIntent = Intent("COM_MOBILEMIND_REQUEST_REFRESH_UI")
        sendBroadcast(requestUiIntent)
        Log.d(
            "DEBUG_FLOW",
            "=== 已要求 UiTreeService 更新 UI Tree ==="
        )
    }
} //MainActivity over

