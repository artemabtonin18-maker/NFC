package com.example.nfcshare

import android.Manifest
import android.content.ComponentName
import android.content.pm.PackageManager
import android.net.Uri
import android.net.wifi.p2p.WifiP2pInfo
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.cardemulation.CardEmulation
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.security.SecureRandom

class MainActivity : AppCompatActivity() {

    private enum class Role { NONE, SEND, RECEIVE }

    private lateinit var statusText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var sendButton: Button
    private lateinit var receiveButton: Button
    private lateinit var stopButton: Button

    private var nfcAdapter: NfcAdapter? = null
    private lateinit var wifi: WifiDirect

    private var role = Role.NONE
    private var pendingUri: Uri? = null
    private var pendingToken: String? = null
    private var handshakeDone = false
    private var sessionStarted = false
    private var timeoutJob: Job? = null
    private var afterPermissions: (() -> Unit)? = null

    private val pickFile = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) startSending(uri) else setStatus("Файл не выбран")
    }

    private val requestPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val action = afterPermissions
        afterPermissions = null
        if (result.values.all { it }) {
            action?.invoke()
        } else {
            setStatus("Без разрешений Wi-Fi Direct не работает")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        progressBar = findViewById(R.id.progressBar)
        sendButton = findViewById(R.id.sendButton)
        receiveButton = findViewById(R.id.receiveButton)
        stopButton = findViewById(R.id.stopButton)

        nfcAdapter = NfcAdapter.getDefaultAdapter(this)
        wifi = WifiDirect(this)
        wifi.onThisDeviceAddress = { refreshSenderPayload() }
        wifi.onGroupFormed = { info -> onGroupFormed(info) }

        if (nfcAdapter == null || !packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)) {
            setStatus("На этом устройстве нет NFC или Wi-Fi Direct")
            sendButton.isEnabled = false
            receiveButton.isEnabled = false
        }

        sendButton.setOnClickListener {
            withPermissions { pickFile.launch("*/*") }
        }
        receiveButton.setOnClickListener {
            withPermissions { startReceiving() }
        }
        stopButton.setOnClickListener {
            reset()
            setStatus("Остановлено")
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        reset()
        wifi.release()
    }

    private fun startSending(uri: Uri) {
        reset()
        role = Role.SEND
        pendingUri = uri
        pendingToken = generateToken()
        wifi.start()
        refreshSenderPayload()
        nfcAdapter?.let {
            CardEmulation.getInstance(it).setPreferredService(
                this, ComponentName(this, TransferHceService::class.java)
            )
        }
        setStatus("Файл выбран. Поднесите телефон к получателю и держите экран открытым")
    }

    private fun startReceiving() {
        reset()
        role = Role.RECEIVE
        wifi.start()
        nfcAdapter?.enableReaderMode(
            this,
            { tag -> onTagRead(tag) },
            NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK,
            null
        )
        setStatus("Приложите телефон к отправителю")
    }

    /** Отправитель: как только адрес и токен известны, обновляем данные для NFC. */
    private fun refreshSenderPayload() {
        val address = wifi.myAddress ?: return
        val token = pendingToken ?: return
        TransferSession.payload = "$address|$token".toByteArray(Charsets.UTF_8)
    }

    private fun onTagRead(tag: Tag) {
        val payload = NfcReader.readPayload(tag) ?: return
        val parts = payload.split("|")
        if (parts.size != 2) return
        val address = parts[0]
        val token = parts[1]

        runOnUiThread {
            if (role != Role.RECEIVE || handshakeDone) return@runOnUiThread
            handshakeDone = true
            nfcAdapter?.disableReaderMode(this)
            pendingToken = token
            setStatus("Отправитель найден, подключаемся по Wi-Fi Direct…")
            wifi.connectTo(address) { error ->
                runOnUiThread { fail("Не удалось подключиться: $error") }
            }
            startTimeout("Устройство-отправитель не найдено")
        }
    }

    private fun onGroupFormed(info: WifiP2pInfo) {
        if (sessionStarted || role == Role.NONE) return
        val groupOwnerIp = info.groupOwnerAddress?.hostAddress ?: return
        val token = pendingToken ?: return

        sessionStarted = true
        timeoutJob?.cancel()
        val currentRole = role
        progressBar.visibility = View.VISIBLE
        setStatus("Соединение установлено, передаём файл…")

        lifecycleScope.launch {
            try {
                val socket = FileTransfer.openSocket(info.isGroupOwner, groupOwnerIp)
                when (currentRole) {
                    Role.SEND -> {
                        val uri = pendingUri ?: throw IllegalStateException("Файл не выбран")
                        val fileInfo = FileTransfer.describe(contentResolver, uri)
                        val input = contentResolver.openInputStream(uri)
                            ?: throw IllegalStateException("Нет доступа к файлу")
                        FileTransfer.send(socket, token, fileInfo, input, ::reportProgress)
                        setStatus("Файл «${fileInfo.name}» отправлен")
                    }
                    Role.RECEIVE -> {
                        val name = FileTransfer.receive(
                            socket,
                            token,
                            { n -> FileTransfer.openDownload(contentResolver, n) },
                            ::reportProgress
                        )
                        setStatus("Файл «$name» сохранён в «Загрузки»")
                    }
                    else -> Unit
                }
            } catch (e: Exception) {
                setStatus("Ошибка: ${e.message ?: "неизвестная ошибка"}")
            } finally {
                reset()
            }
        }
    }

    /** Колбэк вызывается из фонового потока, поэтому обновляем UI через runOnUiThread. */
    private fun reportProgress(done: Long, total: Long) {
        runOnUiThread {
            progressBar.progress = (done * 100 / total).toInt()
        }
    }

    private fun startTimeout(message: String) {
        timeoutJob?.cancel()
        timeoutJob = lifecycleScope.launch {
            delay(40_000)
            if (!sessionStarted) fail(message)
        }
    }

    private fun fail(message: String) {
        reset()
        setStatus(message)
    }

    private fun reset() {
        nfcAdapter?.disableReaderMode(this)
        nfcAdapter?.let { CardEmulation.getInstance(it).unsetPreferredService(this) }
        TransferSession.payload = null
        timeoutJob?.cancel()
        if (::wifi.isInitialized) wifi.stop()
        role = Role.NONE
        pendingUri = null
        pendingToken = null
        handshakeDone = false
        sessionStarted = false
        progressBar.visibility = View.GONE
        progressBar.progress = 0
    }

    private fun setStatus(text: String) {
        statusText.text = text
    }

    private fun withPermissions(action: () -> Unit) {
        val needed = buildList {
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2) {
                add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.NEARBY_WIFI_DEVICES)
            }
        }.filter {
            ContextCompat.checkSelfPermission(this@MainActivity, it) != PackageManager.PERMISSION_GRANTED
        }

        if (needed.isEmpty()) {
            action()
        } else {
            afterPermissions = action
            requestPermissions.launch(needed.toTypedArray())
        }
    }

    private fun generateToken(): String {
        val bytes = ByteArray(8).also { SecureRandom().nextBytes(it) }
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
