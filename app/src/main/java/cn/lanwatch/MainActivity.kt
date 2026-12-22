package cn.lanwatch

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.ClipboardManager
import android.content.ClipData
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.method.LinkMovementMethod
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.app.ActivityCompat
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import org.xmlpull.v1.XmlPullParserException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.net.HttpURLConnection
import java.security.SecureRandom
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var urlText: TextView
    private lateinit var statusText: TextView
    private lateinit var publicIpText: TextView
    private lateinit var publicIpButton: Button
    private lateinit var preview: WebView
    private val networkExecutor = Executors.newSingleThreadExecutor()
    private var monitorRequested = false
    private var previewAttempts = 0

    private val previewLoader = object : Runnable {
        override fun run() {
            if (!monitorRequested || isFinishing) return
            val token = getSharedPreferences("monitor", MODE_PRIVATE).getString("token", "") ?: ""
            preview.loadUrl("http://127.0.0.1:8765/$token/")
            previewAttempts++
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("monitor", MODE_PRIVATE)
        if (prefs.getString("token", null) == null) {
            val token = ByteArray(12).also(SecureRandom()::nextBytes)
                .joinToString("") { "%02x".format(it) }
            prefs.edit().putString("token", token).apply()
        }

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(28, 32, 28, 32)
        }
        statusText = TextView(this).apply {
            textSize = 20f
            text = "局域网监控未启动"
        }
        urlText = TextView(this).apply {
            textSize = 16f
            movementMethod = LinkMovementMethod.getInstance()
            setPadding(0, 24, 0, 24)
        }
        val copyAddressButton = Button(this).apply {
            text = "复制局域网访问地址"
            setOnClickListener {
                val ip = localWifiAddress()
                if (ip == null) {
                    statusText.text = "请先连接 Wi-Fi，再复制局域网访问地址"
                } else {
                    val address = "http://$ip:8765"
                    (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
                        .setPrimaryClip(ClipData.newPlainText("局域网监控地址", address))
                    statusText.text = "局域网地址已复制；同一 Wi-Fi 内的设备都可以访问"
                }
            }
        }
        publicIpText = TextView(this).apply {
            textSize = 16f
            text = getSharedPreferences("monitor", MODE_PRIVATE)
                .getString("router_wan_ip", null)
                ?.let { "路由器 WAN IPv4：$it" }
                ?: "公网 IPv4：尚未查询"
            setPadding(0, 8, 0, 8)
        }
        publicIpButton = Button(this).apply {
            text = "查询路由器公网 IP"
            setOnClickListener { queryRouterPublicIp() }
        }
        val manualIpButton = Button(this).apply {
            text = "从路由器管理页填写 WAN IP"
            setOnClickListener { editRouterWanIp() }
        }
        preview = WebView(this).apply {
            settings.javaScriptEnabled = true
            webViewClient = object : WebViewClient() {
                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: WebResourceError
                ) {
                    super.onReceivedError(view, request, error)
                    if (request.isForMainFrame && monitorRequested && previewAttempts < 6) {
                        mainHandler.postDelayed(previewLoader, 1_000)
                    }
                }
            }
        }
        val startButton = Button(this).apply {
            text = "启动监控"
            setOnClickListener { requestPermissionsAndStart() }
        }
        val stopButton = Button(this).apply {
            text = "停止监控"
            setOnClickListener {
                stopService(Intent(this@MainActivity, MonitorService::class.java))
                monitorRequested = false
                mainHandler.removeCallbacks(previewLoader)
                statusText.text = "局域网监控已停止"
                preview.loadData("监控已停止", "text/plain", "UTF-8")
            }
        }
        layout.addView(statusText)
        layout.addView(urlText)
        layout.addView(publicIpText)
        layout.addView(publicIpButton, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        layout.addView(manualIpButton, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        layout.addView(copyAddressButton, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        layout.addView(startButton, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        layout.addView(stopButton, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        layout.addView(
            preview,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        setContentView(layout)
        showAddress()
    }

    override fun onResume() {
        super.onResume()
        showAddress()
    }

    override fun onDestroy() {
        networkExecutor.shutdownNow()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    @Deprecated("Use the system back dispatcher")
    override fun onBackPressed() {
        if (::preview.isInitialized && preview.canGoBack()) {
            preview.goBack()
        } else {
            super.onBackPressed()
        }
    }

    private fun requestPermissionsAndStart() {
        val missing = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
        )
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (missing.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 1)
        } else {
            startMonitor()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1 &&
            checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        ) {
            startMonitor()
        } else if (requestCode == 1) {
            statusText.text = "需要授予相机和麦克风权限才能录制带声音的视频"
        }
    }

    private fun startMonitor() {
        val intent = Intent(this, MonitorService::class.java)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        statusText.text = "监控服务启动中；本机预览不要求连接 Wi-Fi"
        showAddress()
        monitorRequested = true
        previewAttempts = 0
        mainHandler.removeCallbacks(previewLoader)
        mainHandler.postDelayed(previewLoader, 500)
    }

    private fun showAddress() {
        val ip = localWifiAddress()
        urlText.text = if (ip == null) {
            "监控已可在本机预览。要让另一部手机查看，请将两台设备连接同一 Wi-Fi 后重试。"
        } else {
            "局域网访问地址：\nhttp://$ip:8765\n\n另一部手机连接同一 Wi-Fi 后，在浏览器输入此地址即可。模拟器显示的虚拟 IP 通常不能被实体手机访问。"
        }
    }

    private fun localWifiAddress(): String? {
        val connectivityManager =
            getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        val wifiAddress = connectivityManager.allNetworks
            .firstNotNullOfOrNull { network ->
                val isWifi = connectivityManager.getNetworkCapabilities(network)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
                if (!isWifi) return@firstNotNullOfOrNull null
                connectivityManager.getLinkProperties(network)
                    ?.linkAddresses
                    ?.mapNotNull { it.address as? Inet4Address }
                    ?.firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                    ?.hostAddress
            }
        if (wifiAddress != null) return wifiAddress

        val wifiManager = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        val wifiIp = wifiManager.connectionInfo.ipAddress
        if (wifiIp != 0) {
            return listOf(
                wifiIp and 0xff,
                wifiIp shr 8 and 0xff,
                wifiIp shr 16 and 0xff,
                wifiIp shr 24 and 0xff
            ).joinToString(".")
        }
        val interfaces = NetworkInterface.getNetworkInterfaces().toList()
        return interfaces.filter { it.name.startsWith("wlan") }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
            ?.hostAddress
    }

    private fun queryRouterPublicIp() {
        publicIpButton.isEnabled = false
        publicIpText.text = "正在向本地路由器查询 WAN 地址…"
        networkExecutor.execute {
            val result = try {
                Result.success(discoverRouterPublicIp())
            } catch (error: java.io.IOException) {
                Result.failure(error)
            } catch (error: XmlPullParserException) {
                Result.failure(error)
            } catch (error: IllegalStateException) {
                Result.failure(error)
            } catch (error: SecurityException) {
                Result.failure(error)
            }
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                publicIpButton.isEnabled = true
                publicIpText.text = result.fold(
                    onSuccess = { address ->
                        val classification = if (isPublicIpv4(address)) {
                            "可用于配置端口转发"
                        } else {
                            "这是私有或运营商内网地址，可能无法从公网直连"
                        }
                        "路由器 WAN IPv4：$address\n$classification\n若外部端口设为 18765，访问 http://$address:18765（路由器转发到手机 8765）"
                    },
                    onFailure = { error ->
                        "路由器未响应本地 UPnP 查询：${error.localizedMessage ?: "未知错误"}\n请在路由器管理页查看“WAN IPv4/上网 IP”。此查询不会访问外部 IP 查询网站。"
                    }
                )
            }
        }
    }

    private fun editRouterWanIp() {
        val input = android.widget.EditText(this).apply {
            hint = "例如 203.0.113.10"
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setText(
                getSharedPreferences("monitor", MODE_PRIVATE)
                    .getString("router_wan_ip", "")
            )
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("填写路由器 WAN IPv4")
            .setMessage("在路由器管理页的“WAN IPv4/上网 IP”处查看。")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                val address = input.text.toString().trim()
                if (!isValidIpv4(address)) {
                    publicIpText.text = "IPv4 格式无效，请按路由器页面填写，例如 203.0.113.10"
                    return@setPositiveButton
                }
                getSharedPreferences("monitor", MODE_PRIVATE)
                    .edit()
                    .putString("router_wan_ip", address)
                    .apply()
                publicIpText.text = if (isPublicIpv4(address)) {
                    "路由器 WAN IPv4：$address\n若外部端口设为 18765，访问 http://$address:18765（路由器转发到手机 8765）"
                } else {
                    "路由器 WAN IPv4：$address\n此地址是私有或运营商内网地址，可能无法从公网直连。"
                }
            }
            .show()
    }

    @Suppress("DEPRECATION")
    private fun discoverRouterPublicIp(): String {
        val wifiManager = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
        val multicastLock = wifiManager.createMulticastLock("LanWatch:UPnP").apply {
            setReferenceCounted(false)
            acquire()
        }
        try {
            val location = findUpnpDeviceLocation()
            val descriptionConnection = URL(location).openConnection() as HttpURLConnection
            descriptionConnection.connectTimeout = NETWORK_TIMEOUT_MS
            descriptionConnection.readTimeout = NETWORK_TIMEOUT_MS
            val description = try {
                descriptionConnection.inputStream.use {
                    parseDeviceDescription(it, location)
                }
            } finally {
                descriptionConnection.disconnect()
            }
            val controlUrl = URL(description.controlUrl)
            val serviceType = description.serviceType
            val soap = """<?xml version="1.0"?>
                <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"
                  s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
                  <s:Body><u:GetExternalIPAddress xmlns:u="$serviceType"></u:GetExternalIPAddress></s:Body>
                </s:Envelope>""".trimIndent()
            val connection = controlUrl.openConnection() as HttpURLConnection
            connection.requestMethod = "POST"
            connection.connectTimeout = NETWORK_TIMEOUT_MS
            connection.readTimeout = NETWORK_TIMEOUT_MS
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "text/xml; charset=utf-8")
            connection.setRequestProperty(
                "SOAPAction",
                "\"$serviceType#GetExternalIPAddress\""
            )
            try {
                connection.outputStream.use {
                    it.write(soap.toByteArray(StandardCharsets.UTF_8))
                }
                val response = if (connection.responseCode in 200..299) {
                    connection.inputStream
                } else {
                    connection.errorStream
                        ?: throw IllegalStateException("Router rejected UPnP WAN address query")
                }
                return response.use(::parseExternalAddress)
            } finally {
                connection.disconnect()
            }
        } finally {
            multicastLock.release()
        }
    }

    private fun findUpnpDeviceLocation(): String {
        val query = (
            "M-SEARCH * HTTP/1.1\r\n" +
                "HOST: 239.255.255.250:1900\r\n" +
                "MAN: \"ssdp:discover\"\r\n" +
                "MX: 2\r\n" +
                "ST: urn:schemas-upnp-org:device:InternetGatewayDevice:1\r\n\r\n"
            ).toByteArray(StandardCharsets.US_ASCII)
        DatagramSocket().use { socket ->
            socket.soTimeout = SSDP_TIMEOUT_MS
            val packet = DatagramPacket(
                query,
                query.size,
                java.net.InetAddress.getByName(SSDP_ADDRESS),
                SSDP_PORT
            )
            socket.send(packet)
            val response = ByteArray(8 * 1024)
            val reply = DatagramPacket(response, response.size)
            socket.receive(reply)
            val headers = String(reply.data, 0, reply.length, StandardCharsets.US_ASCII)
            return headers.lineSequence()
                .firstOrNull { it.startsWith("Location:", ignoreCase = true) }
                ?.substringAfter(':')
                ?.trim()
                ?: throw IllegalStateException("UPnP device did not provide a description URL")
        }
    }

    private fun parseDeviceDescription(
        input: java.io.InputStream,
        location: String
    ): UpnpService {
        val parser = XmlPullParserFactory.newInstance().apply {
            isNamespaceAware = true
        }.newPullParser()
        parser.setInput(input, null)
        var urlBase: String? = null
        var serviceDepth = -1
        var serviceType: String? = null
        var controlUrl: String? = null
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> when (parser.name.substringAfter(':')) {
                    "URLBase" -> urlBase = parser.nextText()
                    "service" -> serviceDepth = parser.depth
                    "serviceType" -> if (serviceDepth >= 0) serviceType = parser.nextText()
                    "controlURL" -> if (serviceDepth >= 0) controlUrl = parser.nextText()
                }
                XmlPullParser.END_TAG -> if (
                    parser.name.substringAfter(':') == "service" &&
                    serviceDepth == parser.depth
                ) {
                    val currentServiceType = serviceType
                    val currentControlUrl = controlUrl
                    if ((currentServiceType?.contains("WANIPConnection") == true ||
                            currentServiceType?.contains("WANPPPConnection") == true) &&
                        currentControlUrl != null
                    ) {
                        val base = URL(urlBase ?: location)
                        return UpnpService(
                            currentServiceType,
                            URL(base, currentControlUrl).toString()
                        )
                    }
                    serviceDepth = -1
                    serviceType = null
                    controlUrl = null
                }
            }
        }
        throw IllegalStateException("Router does not expose a WAN IP control service")
    }

    private fun parseExternalAddress(input: java.io.InputStream): String {
        val parser = XmlPullParserFactory.newInstance().apply {
            isNamespaceAware = true
        }.newPullParser()
        parser.setInput(input, null)
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG &&
                parser.name.substringAfter(':') == "NewExternalIPAddress"
            ) {
                return parser.nextText().trim().takeIf { it.isNotEmpty() }
                    ?: throw IllegalStateException("Router returned an empty WAN address")
            }
        }
        throw IllegalStateException("Router response did not contain a WAN IP")
    }

    private fun isPublicIpv4(address: String): Boolean {
        val ip = address.split('.').mapNotNull(String::toIntOrNull)
        if (!isValidIpv4(address)) return false
        return !(ip[0] == 10 ||
            ip[0] == 127 ||
            ip[0] == 192 && ip[1] == 168 ||
            ip[0] == 172 && ip[1] in 16..31 ||
            ip[0] == 169 && ip[1] == 254 ||
            ip[0] == 100 && ip[1] in 64..127 ||
            ip[0] == 0 ||
            ip[0] >= 224)
    }

    private fun isValidIpv4(address: String): Boolean {
        val parts = address.split('.')
        return parts.size == 4 && parts.all { part ->
            part.isNotEmpty() && part.all(Char::isDigit) &&
                part.toIntOrNull()?.let { it in 0..255 } == true
        }
    }

    private data class UpnpService(
        val serviceType: String,
        val controlUrl: String
    )

    companion object {
        private const val SSDP_ADDRESS = "239.255.255.250"
        private const val SSDP_PORT = 1900
        private const val SSDP_TIMEOUT_MS = 5_000
        private const val NETWORK_TIMEOUT_MS = 4_000
    }
}
