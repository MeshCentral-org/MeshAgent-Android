package com.meshcentral.agent

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.*
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.*
import android.util.Base64
import okhttp3.*
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.NetworkInterface
import java.security.MessageDigest
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread
import java.security.SecureRandom
import org.spongycastle.asn1.pkcs.RSAPublicKey as EncodedRsaPublicKey


// MARK: - Operator Details
class MeshUserInfo(userid: String, realname: String?, image: Bitmap?) {
    val userid: String = userid
    val realname: String? = realname
    val image: Bitmap? = image
}

// MARK: - Main Server Connection
// Stays connected to MeshCentral and handles messages from the server.
class MeshAgent(host: String, certHash: String, devGroupId: String) : WebSocketListener() {
    val host : String = host
    val serverCertHash: String = certHash
    val devGroupId: String = devGroupId
    var state : Int = 0 // 0 = Disconnected, 1 = Connecting, 2 = Authenticating, 3 = Connected
    var nonce : ByteArray? = null
    var serverNonce: ByteArray? = null
    var serverTlsCertHash: ByteArray? = null
    var serverTitle : String? = null
    var serverSubTitle : String? = null
    var serverImage : Bitmap? = null
    private var _webSocket: WebSocket? = null
    private var connectionState: Int = 0
    private var lastBattState : JSONObject? = null
    private var lastNetInfo : String? = null
    // Used by more than one thread, so it needs a list that is safe to share.
    val tunnels = java.util.concurrent.CopyOnWriteArrayList<MeshTunnel>()
    var userinfo : HashMap<String, MeshUserInfo> = HashMap() // User ID and their details.

    init {
    }

    // MARK: - Starting and Stopping
    fun Start() {
        UpdateState(1) // Connecting
        startSocket()
    }

    fun Stop() {
        stopSocket()
        UpdateState(0) // Disconnected
    }

    fun UpdateState(newState: Int) {
        if (newState != state) {
            state = newState
            AgentController.agentStateChanged(this)
        }
    }

    fun ByteArray.toHex(): String {
        return joinToString("") { "%02x".format(it) }
    }

    // MARK: - Server Certificate Check
    private fun getUnsafeOkHttpClient(): OkHttpClient {
        // Save the certificate's fingerprint. It is checked during sign-in.
        val trustAllCerts = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                serverTlsCertHash = MessageDigest.getInstance("SHA-384").digest(chain?.get(0)?.encoded)
            }

            override fun getAcceptedIssuers() = arrayOf<X509Certificate>()
        })

        // Use our own check, because many servers have self-signed certificates.
        val sslContext = SSLContext.getInstance("SSL")
        sslContext.init(null, trustAllCerts, java.security.SecureRandom())

        val sslSocketFactory = sslContext.socketFactory

        return MeshHttp.client.newBuilder()
            .hostnameVerifier(hostnameVerifier = HostnameVerifier { _, _ -> true })
            .sslSocketFactory(sslSocketFactory, trustAllCerts[0] as X509TrustManager)
            .build()
    }


    // MARK: - Opening and Closing the Connection
    fun startSocket() {
        _webSocket = getUnsafeOkHttpClient().newWebSocket(
                Request.Builder().url("wss://$host/agent.ashx").build(),
                this
        )
    }

    fun stopSocket() {
        // Close the connection to the server.
        if (_webSocket != null) {
            try {
                _webSocket?.close(NORMAL_CLOSURE_STATUS, null)
                _webSocket = null
            } catch (ex: Exception) { }
        }
        // Stop every session. Use a copy of the list, because Stop() changes it.
        var tunnelsClone : MutableList<MeshTunnel> = tunnels.toMutableList()
        for (t in tunnelsClone) { t.Stop() }
        tunnels.clear()
        UpdateState(0) // Disconnected
    }

    companion object {
        const val NORMAL_CLOSURE_STATUS = 1000
        private const val ANDROID_AGENT_ID = 14
    }

    // MARK: - Signing In to the Server
    override fun onOpen(webSocket: WebSocket, response: Response) {
        UpdateState(2) // Authenticating
        nonce = ByteArray(48).also { SecureRandom().nextBytes(it) }

        // Start signing in. Send the certificate fingerprint and 48 random bytes.
        var header = ByteArray(2)
        header[1] = 1
        webSocket.send(header.plus(serverTlsCertHash!!).plus(nonce!!).toByteString()); // Command 1
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
    }

    override fun onMessage(webSocket: WebSocket, msg: ByteString) {
        try {
            if (msg.size < 2) return;
            if ((connectionState == 3) && (msg[0].toInt() == 123)) {
                // Signed in, so this is a normal message.
                processAgentData(String(msg.toByteArray(), Charsets.UTF_8))
                return
            }

            var cmd : Int = (msg[0].toInt() shl 8) + msg[1].toInt()
            when (cmd) {
                1 -> {
                    val tlsHash = serverTlsCertHash ?: return rejectAuthentication()
                    if (msg.size != 98 || serverNonce != null ||
                        !MessageDigest.isEqual(msg.substring(2, 50).toByteArray(), tlsHash)
                    ) return rejectAuthentication()

                    serverNonce = msg.substring(50).toByteArray()
                }
                2 -> {
                    if ((connectionState and 1) != 0) return
                    val tlsHash = serverTlsCertHash ?: return rejectAuthentication()
                    val clientChallenge = nonce ?: return rejectAuthentication()
                    val serverChallenge = serverNonce ?: return rejectAuthentication()
                    if (msg.size <= 4) return rejectAuthentication()
                    val certLength = (msg[2].toUByte().toInt() shl 8) + msg[3].toUByte().toInt()
                    val signatureOffset = 4 + certLength
                    if (certLength == 0 || signatureOffset >= msg.size) return rejectAuthentication()

                    val certificate = CertificateFactory.getInstance("X509").generateCertificate(
                        ByteArrayInputStream(msg.substring(4, signatureOffset).toByteArray())
                    ) as X509Certificate
                    val publicKey = certificate.publicKey as? RSAPublicKey ?: return rejectAuthentication()
                    val keyDer = EncodedRsaPublicKey(publicKey.modulus, publicKey.publicExponent).encoded
                    val hash = MessageDigest.getInstance("SHA-384").digest(keyDer)
                    val pin = Base64.encodeToString(hash, Base64.NO_WRAP).replace('/', '$').replace('+', '@')
                    if (pin != serverCertHash) {
                        println("Invalid Server Certificate Hash")
                        return rejectAuthentication()
                    }

                    val verifier = Signature.getInstance("SHA384withRSA")
                    verifier.initVerify(publicKey)
                    verifier.update(tlsHash + clientChallenge + serverChallenge)
                    if (!verifier.verify(msg.substring(signatureOffset).toByteArray())) {
                        println("Invalid Server Signature")
                        return rejectAuthentication()
                    }

                    // The server passed every check, so it's safe to send this device's identity.
                    val signer = Signature.getInstance("SHA384withRSA")
                    signer.initSign(agentCertificateKey)
                    signer.update(tlsHash + serverChallenge + clientChallenge)
                    val deviceCertificate = agentCertificate!!.encoded
                    val header = byteArrayOf(0, 2, (deviceCertificate.size shr 8).toByte(),
                        deviceCertificate.size.toByte())
                    if (!webSocket.send((header + deviceCertificate + signer.sign()).toByteString())) {
                        stopSocket()
                        return
                    }
                    connectionState = connectionState or 1

                    var agentver = 0            // TODO: send the real version.
                    var platfromType = 3;       // Icon in MeshCentral: 1 = Desktop, 2 = Laptop, 3 = Mobile, 4 = Server, 5 = Disk, 6 = Router
                    var capabilities = 12;      // What the agent supports, added together: 1 = Desktop, 2 = Terminal, 4 = Files, 8 = Console, 16 = JavaScript
                    val deviceNameUtf = AgentController.effectiveDeviceName.toByteArray(Charsets.UTF_8)

                    var devGroupIdBytes: ByteArray = Base64.decode(devGroupId.replace('$', '/').replace('@', '+'), Base64.DEFAULT)

                    // Command 3 tells the server about this device. The order of these fields matters.
                    var bytesOut = ByteArrayOutputStream()
                    DataOutputStream(bytesOut).use { dos ->
                        with(dos) {
                            writeShort(3)
                            writeInt(1)
                            writeInt(ANDROID_AGENT_ID)
                            writeInt(agentver)
                            writeInt(platfromType)
                            write(devGroupIdBytes)
                            writeInt(capabilities)
                            writeShort(deviceNameUtf.size)
                            write(deviceNameUtf)
                        }
                    }
                    webSocket.send(bytesOut.toByteArray().toByteString())
                    if (connectionState == 3) connectHandler()
                }
                4 -> {
                    // The server accepted this device.
                    connectionState = connectionState or 2
                    if (connectionState == 3) connectHandler()
                }
                else -> {
                    // Ignore commands we don't know.

                }
            }
        }
        catch (e: Exception) {
            println("Unable to read a server message: ${e.javaClass.simpleName}")
            if (state == 2) rejectAuthentication()
        }
    }

    private fun rejectAuthentication() {
        AgentController.reportAuthenticationFailure(this)
        stopSocket()
    }

    // MARK: - Connection Closed or Lost
    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        stopSocket()
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        println("Connection failed: ${t.javaClass.simpleName}, HTTP ${response?.code}")
        if (_webSocket === webSocket) AgentController.reportConnectionFailure(this, t)
        stopSocket()
    }

    // MARK: - After Sign-In
    private fun connectHandler() {
        UpdateState(3) // Connected
        sendCoreInfo()
        sendNetworkUpdate(false)
        sendServerImageRequest()

        // Send the battery level.
        getSysBatteryInfo()?.let { _webSocket?.send(encodeAgentJson(it)) }
    }

    // MARK: - Keeping the Connection Open
    // Send something small so the connection isn't closed for being quiet.
    internal fun sendKeepAlive() {
        if (sendNetworkUpdate(false) == false) { // Send network details if they changed.
            _webSocket?.send(ByteArray(1).toByteString()) // Otherwise send one empty byte.
        }
    }

    // Give up on a connection right away instead of waiting for the server to answer.
    internal fun abandonConnection() {
        _webSocket?.cancel()
        Stop()
    }

    // MARK: - Clipboard Replies
    internal fun clipboardReply(request: JSONObject, text: String?, success: Boolean) {
        if (meshAgent !== this || state != 3) return
        val type = request.optString("type")
        val reply = JSONObject().put("action", "msg").put("type", type)
            .put("sessionid", request.optString("sessionid"))
        if (type == "getclip") {
            if (text == null) return
            reply.put("data", text)
            if (request.has("tag")) reply.put("tag", request.get("tag"))
        } else {
            reply.put("success", success)
        }
        _webSocket?.send(encodeAgentJson(reply))
    }

    // MARK: - Installed Apps
    private fun installedApps(): JSONArray {
        val manager = AgentController.getApplicationContext().packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val packages = manager.queryIntentActivities(launcher, 0).map { it.activityInfo.packageName }.distinct()
        val dateFormat = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
        val entries = packages.mapNotNull { name ->
            val info = runCatching { manager.getPackageInfo(name, 0) }.getOrNull() ?: return@mapNotNull null
            val app = info.applicationInfo ?: return@mapNotNull null
            JSONObject().put("name", app.loadLabel(manager).toString())
                .put("version", info.versionName ?: "")
                .put("publisher", installerName(manager, name, app))
                .put("date", dateFormat.format(java.util.Date(info.lastUpdateTime)))
                .put("location", name)
        }.sortedBy { it.optString("name").lowercase() }
        return JSONArray(entries)
    }

    @Suppress("DEPRECATION")
    private fun installerName(manager: PackageManager, name: String, app: android.content.pm.ApplicationInfo): String {
        val installer = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) manager.getInstallSourceInfo(name).installingPackageName
            else manager.getInstallerPackageName(name)
        }.getOrNull()
        return when {
            installer == "com.android.vending" -> "Google Play"
            installer != null -> installer
            (app.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0 -> "System"
            else -> "Sideloaded"
        }
    }

    // MARK: - Messages From the Server
    // Only allow web links, so the server can't start calls or open other apps.
    private fun openLink(json: JSONObject) {
        val url = json.optString("url")
        if ((url.startsWith("https://") || url.startsWith("http://")) &&
            AgentController.openServerLink(url, json.optString("username"))) {
            logServerEventEx(20, JSONArray().put(url), "Opening: $url", json)
        }
    }

    private fun processAgentData(jsonStr: String) {
        try {
            val json = JSONObject(jsonStr)
            var action = json.getString("action")
            when (action) {
                "ping" -> {
                    // Answer the ping.
                    val r = JSONObject()
                    r.put("action", "pong")
                    if (_webSocket != null) {
                        _webSocket?.send(encodeAgentJson(r))
                    }
                }
                "pong" -> {
                    // Nothing to do.
                }
                "software" -> {
                    // Listing the apps can be slow, so do it on another thread.
                    thread(name = "MeshSoftware") {
                        val value: Any = if (json.optString("type") == "installedapps") {
                            runCatching { installedApps() }.getOrElse { JSONObject().put("error", it.toString()) }
                        } else {
                            JSONObject().put("success", false).put("error", "Not supported on Android")
                        }
                        val response = JSONObject().put("action", "software")
                            .put("sessionid", json.optString("sessionid")).put("value", value.toString())
                        _webSocket?.send(encodeAgentJson(response))
                    }
                }
                "sysinfo" -> {
                    val s = JSONObject()
                    s.put("mobile", getSysBuildInfo())
                    var identifiers = JSONObject()
                    identifiers.put("storage_devices", getStorageInfo())
                    s.put("identifiers", identifiers)
                    val t = JSONObject()
                    t.put("hardware", s)
                    var hash1 = MessageDigest.getInstance("SHA-384").digest(t.toString().toByteArray()).toHex()
                    var hash2: String? = null
                    if (json.isNull("hash") == false) {
                        hash2 = json.getString("hash")
                    }
                    if ((hash2 == null) || (hash1.contentEquals(hash2) == false)) {
                        t.put("hash", hash1)
                        val r = JSONObject()
                        r.put("action", "sysinfo")
                        r.put("data", t)
                        if (_webSocket != null) {
                            _webSocket?.send(encodeAgentJson(r))
                        }
                    }
                }
                "netinfo" -> {
                    sendNetworkUpdate(true)
                }
                "openUrl" -> {
                    openLink(json)
                }
                "msg" -> {
                    var msgtype = json.getString("type")
                    when (msgtype) {
                        "console" -> {
                            processConsoleMessage(json.getString("value"), json.getString("sessionid"), json)
                        }
                        "getclip", "setclip" -> {
                            AgentController.handleClipboard(this, json)
                        }
                        "openUrl" -> {
                            // MeshCentral's web address and custom chat buttons send links this way.
                            openLink(json)
                        }
                        "tunnel" -> {
                            // The server wants to open a session. value is the address, usage is the type of session,
                            // rights and consent say what is allowed, and soptions holds the server's own messages.

                            var url = json.getString("value")
                            if (url.startsWith("*/")) {
                                var hostdns: String = host
                                var i = host.indexOf('/') // Remove the domain path if the address has one.
                                if (i > 0) {
                                    hostdns = host.substring(0, i); }
                                url = "wss://$hostdns" + url.substring(1)
                            }
                            val tunnel = MeshTunnel(this, url, json)
                            tunnels.add(tunnel)
                            tunnel.Start()
                        }
                        else -> {
                            // Ignore message types we don't know.
                            println("Unhandled msg type: $msgtype")
                        }
                    }
                }
                "coredump" -> {
                    // Not used on Android.
                }
                "getcoredump" -> {
                    // Not used on Android.
                }
                "getUserImage" -> {
                    // The operator's name and picture.
                    var xuserid: String? = json.optString("userid")
                    var xrealname: String? = json.optString("realname")
                    var ximage: String? = json.optString("image")
                    var xuserImage: Bitmap? = null

                    if ((ximage != null) && (!ximage.startsWith("data:image/jpeg;base64,"))) {
                        ximage = null; }

                    if (ximage != null) {
                        try {
                            val imageBytes = android.util.Base64.decode(ximage.substring(23), 0)
                            xuserImage = BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size)

                            // Round the corners of the picture.
                            val imageRounded = Bitmap.createBitmap(xuserImage.width, xuserImage.height, Bitmap.Config.ARGB_8888)
                            val canvas = Canvas(imageRounded)
                            val mpaint = Paint()
                            mpaint.setAntiAlias(true)
                            mpaint.setShader(BitmapShader(xuserImage, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP))
                            canvas.drawRoundRect(RectF(0F, 0F, xuserImage.getWidth().toFloat(), xuserImage.getHeight().toFloat()), 32F, 32F, mpaint) // 32 pixel corners
                            xuserImage.recycle()
                            xuserImage = imageRounded
                        } catch (ex: java.lang.Exception) { }
                    }

                    if ((xuserid != null) && (xrealname != null)) {
                        var xuserinfo: MeshUserInfo = MeshUserInfo(xuserid, xrealname, xuserImage)
                        userinfo[xuserid] = xuserinfo
                    }

                    // Show the new details.
                    AgentController.refreshInfo()
                }
                "getServerImage" -> {
                    // The server's name and picture.
                    serverTitle = json.optString("title")
                    serverSubTitle = json.optString("subtitle")
                    var ximage: String? = json.optString("image")
                    if ((ximage != null) && (!ximage.startsWith("data:image/jpeg;base64,"))) { ximage = null; }

                    // Read the picture.
                    if (ximage != null) {
                        try {
                            val imageBytes = android.util.Base64.decode(ximage.substring(23), 0)
                            serverImage =
                                BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size)
                        } catch (ex: java.lang.Exception) { }
                    }

                    // Show the new details.
                    if ((serverTitle != null) || (serverImage != null)) {
                        AgentController.refreshInfo()
                    }
                }
                else -> {
                    // Ignore actions we don't know.
                    println("Unhandled action: $action")
                }
            }
        }
        catch (e: Exception) {
            println("Unable to handle a server message: ${e.javaClass.simpleName}")
        }
    }

    // MARK: - Messages to the Server
    // Tell the server the app version and what it supports.
    fun sendCoreInfo() {
        val r = JSONObject()
        r.put("action", "coreinfo")
        r.put("value", "Android Agent v${BuildConfig.VERSION_NAME}")
        r.put("caps", 13) // Added together: 1 = Desktop, 2 = Terminal, 4 = Files, 8 = Console, 16 = JavaScript, 32 = Temporary Agent, 64 = Recovery Agent
        if (pushMessagingToken != null) { r.put("pmt", pushMessagingToken) }
        if (_webSocket != null) { _webSocket?.send(encodeAgentJson(r)) }
    }

    // Send the answer to a sign-in request.
    fun send2faAuth(url: Uri, approved: Boolean) {
        val r = JSONObject()
        r.put("action", "2faauth")
        r.put("url", url.toString())
        r.put("approved", approved)
        if (_webSocket != null) { _webSocket?.send(encodeAgentJson(r)) }
    }

    // Ask for an operator's name and picture, if we don't have them yet.
    fun sendUserImageRequest(userid: String) {
        if (userinfo.containsKey(userid)) {
            AgentController.refreshInfo()
            return
        } else {
            userinfo[userid] = MeshUserInfo(userid, null, null)
            val r = JSONObject()
            r.put("action", "getUserImage")
            r.put("userid", userid)
            if (_webSocket != null) {
                _webSocket?.send(encodeAgentJson(r))
            }
        }
    }

    // Ask for the server's name and picture.
    fun sendServerImageRequest() {
        val r = JSONObject()
        r.put("action", "getServerImage")
        r.put("agent", "android")
        if (_webSocket != null) {
            _webSocket?.send(encodeAgentJson(r))
        }
    }

    fun removeTunnel(tunnel: MeshTunnel) {
        if (tunnels.remove(tunnel)) AgentController.tunnelRemoved(this, tunnel)
    }

    // A download can't show its own error, so show it in the operator's file list.
    fun sendFilesMessage(message: String, userid: String?) {
        for (tunnel in tunnels) {
            if (tunnel.usage == 5 && tunnel.isSessionAuthorized && (userid.isNullOrEmpty() || tunnel.userid == userid)) {
                tunnel.sendConsoleMessage(message, timeoutSeconds = 20)
            }
        }
    }

    // MARK: - Device and Network Reports
    // Only send network details if they changed, unless the server asked.
    fun sendNetworkUpdate(force: Boolean) : Boolean {
        var netinfo = getNetInfo();
        if ((force == false) && (lastNetInfo != null)) {
            var netinfostr = netinfo.toString()
            if (lastNetInfo.equals(netinfostr)) return false
            lastNetInfo = netinfostr
        }
        if (force == true) { lastNetInfo = netinfo.toString() }
        lastNetInfo = netinfo.toString()
        val r = JSONObject()
        r.put("action", "netinfo")
        r.put("netif2", netinfo)
        if (_webSocket != null) {_webSocket?.send(encodeAgentJson(r)); return true }
        return false
    }

    private fun getSysBuildInfo() : JSONObject {
        var r = JSONObject()
        r.put("board", android.os.Build.BOARD)
        r.put("bootloader", android.os.Build.BOOTLOADER)
        r.put("brand", android.os.Build.BRAND)
        r.put("device", android.os.Build.DEVICE)
        r.put("display", android.os.Build.DISPLAY)
        r.put("androidapi", android.os.Build.VERSION.SDK_INT)
        r.put("androidrelease", android.os.Build.VERSION.RELEASE)
        r.put("host", android.os.Build.HOST)
        r.put("id", android.os.Build.ID)
        r.put("hardware", android.os.Build.HARDWARE)
        r.put("model", android.os.Build.MODEL)
        r.put("product", android.os.Build.PRODUCT)
        r.put("tags", android.os.Build.TAGS)
        r.put("type", android.os.Build.TYPE)
        r.put("user", android.os.Build.USER)
        r.put("radioVersion", android.os.Build.getRadioVersion())
        return r;
    }

    private fun getStorageInfo() : JSONArray {
        var r = JSONArray()
        val internalStat = StatFs(Environment.getDataDirectory().path)
        val totalSpace = internalStat.blockCountLong * internalStat.blockSizeLong
        var onboard = JSONObject()
        onboard.put("Size", totalSpace)
        onboard.put("Caption", "Onboard Storage")
        onboard.put("Model", "Onboard Storage")
        r.put(onboard)
        return r
    }

    private fun getNetInfo() : JSONObject {
        var r = JSONObject()
        for (n in NetworkInterface.getNetworkInterfaces()) {
            var s = JSONArray()
            var count = 0
            for (j in n.interfaceAddresses) {
                var x = JSONObject()
                x.put("address", j.address.hostAddress)
                if (n.hardwareAddress != null) {
                    var mac = n.hardwareAddress.toHex().toUpperCase()
                    x.put("mac", mac.substring(0, 2) + ":" + mac.substring(2, 4) + ":" + mac.substring(4, 6) + ":" + mac.substring(6, 8) + ":" + mac.substring(8, 10) + ":" + mac.substring(10, 12))
                }
                if (n.isUp) {
                    x.put("status", "up")
                } else {
                    x.put("status", "down")
                }
                if (j.address.hostAddress.indexOf(':') >= 0) {
                    x.put("family", "IPv6")
                } else {
                    x.put("family", "IPv4")
                }
                x.put("index", n.index)
                s.put(x)
                count = count + 1
            }
            if (count > 0) { r.put(n.displayName, s) }
        }
        return r
    }

    // MARK: - Battery Updates
    fun batteryStateChanged(intent: Intent) {
        // Only send the battery level if it changed.
        var battState : JSONObject? = getSysBatteryInfo();
        if (battState != null) {
            if ((lastBattState != null) &&
                    ((lastBattState?.getInt("level") == battState.getInt("level"))
                            && (lastBattState?.getString("state")?.compareTo(battState.getString("state")) == 0))) return

            // The battery changed, so tell the server.
            lastBattState = battState
            if (_webSocket != null) { _webSocket?.send(encodeAgentJson(battState)) }
        }
    }

    private fun getSysBatteryInfo() : JSONObject? {
        try {
            val batteryStatus: Intent? = IntentFilter(Intent.ACTION_BATTERY_CHANGED).let { ifilter ->
                AgentController.getApplicationContext().registerReceiver(null, ifilter)
            }
            val status: Int = batteryStatus?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val isCharging: Boolean = status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL

            val batteryPct: Float? = batteryStatus?.let { intent ->
                val level: Int = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale: Int = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                level * 100 / scale.toFloat()
            }

            var r = JSONObject()
            r.put("action", "battery")
            if (isCharging) {
                r.put("state", "ac")
            } else {
                r.put("state", "dc")
            }
            r.put("level", batteryPct)
            return r;
        }
        catch (e: Exception) { }
        return null
    }

    // MARK: - Console Commands
    private fun parseArgString(s: String) : List<String> {
        var r = ArrayList<String>()
        var acc : String = ""
        var q = false
        for (i in 0..(s.length - 1)) {
            var c = s[i]
            if ((c == ' ') && (q == false)) {
                if (acc.length > 0) { r.add(acc); acc = ""; }
            } else {
                if (c == '"') { q = !q; } else { acc += c; }
            }
        }
        if (acc.length > 0) { r.add(acc); }
        return r.toList()
    }

    private fun processConsoleMessage(cmdLine: String, sessionid: String, jsoncmd: JSONObject) {
        // Split the command into words.
        var splitCmd = parseArgString(cmdLine)
        var cmd = splitCmd[0]
        var r : String? = null
        if (cmd == "") return

        // Log the command on the server.
        var eventArgs = JSONArray()
        eventArgs.put(cmdLine)
        logServerEventEx(17, eventArgs, "Processing console command: $cmdLine", jsoncmd);

        when (cmd) {
            "help" -> {
                // List the commands.
                r = "Available commands: alert, battery, dial, flash, netinfo, openurl, openbrowser,\r\n  serverlog, sysinfo, storageinfo, toast, uiclose, uistate, vibrate"
            }
            "alert" -> {
                // Show a message with a title.
                if (splitCmd.size < 2) {
                    r = "Usage:\r\n  alert \"Message\" \"Title\"";
                } else if (splitCmd.size == 2) {
                    // Log it on the server.
                    var eventArgs = JSONArray()
                    eventArgs.put("Alert")
                    eventArgs.put(splitCmd[1])
                    logServerEventEx(18, eventArgs, "Displaying message box, title=Alert, message=" + splitCmd[1], jsoncmd);

                    // Show the message.
                    AgentController.showAlertMessage("Alert", splitCmd[1])
                    r = "Ok";
                } else if (splitCmd.size > 2) {
                    // Log it on the server.
                    var eventArgs = JSONArray()
                    eventArgs.put(splitCmd[2])
                    eventArgs.put(splitCmd[1])
                    logServerEventEx(18, eventArgs, "Displaying message box, title=" + splitCmd[2] + ", message=" + splitCmd[1], jsoncmd);

                    // Show the message.
                    AgentController.showAlertMessage(splitCmd[2], splitCmd[1])
                    r = "Ok";
                }
            }
            "toast" -> {
                // Show a short pop-up message.
                if (splitCmd.size < 2) {
                    r = "Usage:\r\n  toast \"Message\"";
                } else if (splitCmd.size >= 2) {
                    AgentController.showToastMessage(splitCmd[1])

                    // Log it on the server.
                    var eventArgs = JSONArray()
                    eventArgs.put("None")
                    eventArgs.put(splitCmd[1])
                    logServerEventEx(26, eventArgs, "Displaying toast message, title=None, message=${splitCmd[1]}", jsoncmd);
                    r = "Ok";
                }
            }
            "dial" -> {
                if (splitCmd.size < 2) {
                    r = "Usage:\r\n  dial [phonenumber]";
                } else if (splitCmd.size >= 2) {
                    var getintent: Intent = Intent(Intent.ACTION_VIEW, Uri.parse("tel:${splitCmd[1]}"));
                    r = if (AgentController.startActivity(getintent)) "ok" else "Unable to open the dialer"
                }
            }
            "sysinfo" -> {
                // Device details.
                r = getSysBuildInfo().toString(2)
            }
            "storageinfo" -> {
                // Storage details.
                r = getStorageInfo().toString(2)
            }
            "netinfo" -> {
                // Network details.
                r = getNetInfo().toString(2)
            }
            "battery" -> {
                // Battery details.
                var battState: JSONObject? = getSysBatteryInfo();
                if (battState == null) {
                    r = "No battery"
                } else {
                    r = battState.toString(2)
                }
            }
            "openbrowser" -> {
                // Open a page in the browser.
                if (splitCmd.size < 2) {
                    r = "Usage:\r\n  openbrowser \"url\"";
                } else if (splitCmd.size >= 2) {
                    if (splitCmd[1].startsWith("https://") || splitCmd[1].startsWith("http://")) {
                        if (visibleScreen == 2) {
                            r = "Device is busy in QR code scanner"
                        } else {
                            // Open the page.
                            val getintent = Intent(Intent.ACTION_VIEW, Uri.parse(splitCmd[1]))
                            r = if (AgentController.startActivity(getintent)) "Ok" else "Error opening: ${splitCmd[1]}"
                        }
                    } else {
                        r = "Url must start with http:// or https://"
                    }
                }
            }
            "openurl" -> {
                // Open a page inside the app.
                if (splitCmd.size < 2) {
                    r = "Usage:\r\n  openurl \"url\"";
                } else if (splitCmd.size >= 2) {
                    if (splitCmd[1].startsWith("https://") || splitCmd[1].startsWith("http://")) {
                        if (visibleScreen == 2) {
                            r = "Device is busy in QR code scanner"
                        } else {
                            // Open the page.
                            if (AgentController.openUrl(splitCmd[1])) {
                                r = "Ok";

                                // Log it on the server.
                                var eventArgs = JSONArray()
                                eventArgs.put(splitCmd[1])
                                logServerEventEx(20, eventArgs, "Opening: ${splitCmd[1]}", jsoncmd);
                            } else {
                                r = "Busy";
                            }
                        }
                    } else {
                        r = "Url must start with http:// or https://"
                    }
                }
            }
            "uiclose" -> {
                if (visibleScreen == 1) {
                    r = "Application is at main screen"
                } else {
                    AgentController.returnToMainScreen()
                    r = "ok"
                }
            }
            "uistate" -> {
                if (visibleScreen == 1) {
                    r = "Application is at main screen"
                } else if (visibleScreen == 2) {
                    r = "Application is at QR code scanner screen"
                } else if (visibleScreen == 3) {
                    r = "Application is at browser screen: ${pageUrl}"
                } else {
                    r = "Application is in unknown screen ${visibleScreen}"
                }
            }
            "serverlog" -> {
                // Write to the server's event log.
                if (splitCmd.size < 2) {
                    r = "Usage:\r\n  serverlog \"event\"";
                } else if (splitCmd.size >= 2) {
                    logServerEvent(splitCmd[1], jsoncmd)
                    r = "ok"
                }
            }
            "kvmstart" -> {
                // Start screen sharing.
                if (!AgentController.isDesktopRunning) {
                    AgentController.shareScreen()
                    r = "ok"
                } else {
                    r = "Already started"
                }
            }
            "kvmstop" -> {
                // Stop screen sharing.
                if (AgentController.isDesktopRunning) {
                    AgentController.stopSharingByUser()
                    r = "ok"
                } else {
                    r = "Already stopped"
                }
            }
            "vibrate" -> {
                // Vibrate the device.
                if (splitCmd.size < 2) {
                    r = "Usage:\r\n  vibrate [milliseconds]";
                } else if (splitCmd.size >= 2) {
                    var t: Long = 0
                    try {
                        t = splitCmd[1].toLong()
                    } catch (e: Exception) {
                    }
                    if ((t > 0) && (t <= 10000)) {
                        val v = AgentController.getApplicationContext()
                                .getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                        if (v == null) {
                            r = "Not supported"
                        } else {
                            // Newer Android versions need a vibration effect.
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                v.vibrate(
                                        VibrationEffect.createOneShot(
                                                t,
                                                VibrationEffect.DEFAULT_AMPLITUDE
                                        )
                                )
                            } else {
                                v.vibrate(t)
                            }
                            r = "ok"
                        }
                    } else {
                        r = "Value must be between 1 and 10000"
                    }
                }
            }
            "flash" -> {
                if (splitCmd.size < 2) {
                    r = "Usage:\r\n  flash [milliseconds]";
                } else if (splitCmd.size >= 2) {
                    var isFlashAvailable = AgentController.getApplicationContext().getPackageManager()
                            .hasSystemFeature(PackageManager.FEATURE_CAMERA_FRONT);
                    if (!isFlashAvailable) {
                        r = "Flash not available"
                    } else {
                        var t: Long = 0
                        try {
                            t = splitCmd[1].toLong()
                        } catch (e: Exception) {
                        }
                        if ((t > 0) && (t <= 10000)) {
                            var mCameraManager = AgentController.getApplicationContext().getSystemService(Context.CAMERA_SERVICE) as CameraManager
                            try {
                                var mCameraId = mCameraManager.getCameraIdList()[0];
                                mCameraManager.setTorchMode(mCameraId, true);
                                thread {
                                    Thread.sleep(t)
                                    mCameraManager.setTorchMode(mCameraId, false);
                                }
                                r = "ok"
                            } catch (e: CameraAccessException) {
                                r = "Flash error"
                            }
                        } else {
                            r = "Value must be between 1 and 10000"
                        }
                    }
                }
            }
            else -> {
                // We don't know this command.
                r = "Unknown command \"$cmd\", type \"help\" for command list."
            }
        }

        if (r != null) sendConsoleResponse(r, sessionid)
    }

    fun sendConsoleResponse(r: String, sessionid: String?) {
        val json = JSONObject()
        json.put("action", "msg")
        json.put("type", "console")
        json.put("value", r)
        if (sessionid != null) { json.put("sessionid", sessionid) }
        if (_webSocket != null) { _webSocket?.send(encodeAgentJson(json)) }
    }

    fun hexToByteArray(hex: String) : ByteArray {
        val HEX_CHARS = "0123456789abcdef"
        val len = hex.length
        val result = ByteArray(len / 2)
        (0 until len step 2).forEach { i ->
            result[i.shr(1)] = HEX_CHARS.indexOf(hex[i]).shl(4).or(HEX_CHARS.indexOf(hex[i + 1])).toByte()
        }
        return result
    }

    // MARK: - Server Event Log
    fun logServerEvent(msg: String, jsoncmd: JSONObject?) {
        val json = JSONObject()
        json.put("action", "log")
        json.put("msg", msg)
        if (jsoncmd != null) {
            if (!jsoncmd.isNull("userid")) { json.put("userid", jsoncmd.optString("userid")) }
            if (!jsoncmd.isNull("username")) { json.put("username", jsoncmd.optString("username")) }
            if (!jsoncmd.isNull("sessionid")) { json.put("sessionid", jsoncmd.optString("sessionid")) }
            if (!jsoncmd.isNull("remoteaddr")) { json.put("remoteaddr", jsoncmd.optString("remoteaddr")) }
            if (!jsoncmd.isNull("soptions")) {
                var soptions : JSONObject = jsoncmd.getJSONObject("soptions")
                if (!soptions.isNull("userid")) { json.put("userid", soptions.optString("userid")) }
                if (!soptions.isNull("sessionid")) { json.put("sessionid", soptions.optString("sessionid")) }
            }
        }
        if (_webSocket != null) { _webSocket?.send(encodeAgentJson(json)) }
    }

    fun logServerEventEx(id: Int, args: JSONArray?, msg: String, jsoncmd: JSONObject?) {
        val json = JSONObject()
        json.put("action", "log")
        json.put("msgid", id)
        if (args != null) { json.put("msgArgs", args) }
        json.put("msg", msg)
        if (jsoncmd != null) {
            if (!jsoncmd.isNull("userid")) { json.put("userid", jsoncmd.optString("userid")) }
            if (!jsoncmd.isNull("username")) { json.put("username", jsoncmd.optString("username")) }
            if (!jsoncmd.isNull("sessionid")) { json.put("sessionid", jsoncmd.optString("sessionid")) }
            if (!jsoncmd.isNull("remoteaddr")) { json.put("remoteaddr", jsoncmd.optString("remoteaddr")) }
            if (!jsoncmd.isNull("soptions")) {
                var soptions : JSONObject = jsoncmd.getJSONObject("soptions")
                if (!soptions.isNull("userid")) { json.put("userid", soptions.optString("userid")) }
                if (!soptions.isNull("sessionid")) { json.put("sessionid", soptions.optString("sessionid")) }
            }
        }
        if (_webSocket != null) { _webSocket?.send(encodeAgentJson(json)) }
    }

}
