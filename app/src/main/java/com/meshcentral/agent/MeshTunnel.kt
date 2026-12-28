package com.meshcentral.agent

import android.app.RecoverableSecurityException
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.CountDownTimer
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import okhttp3.*
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.nio.charset.Charset
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.*
import java.util.concurrent.Executors
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.collections.ArrayList
import kotlin.random.Random


// MARK: - Waiting to Delete a File
// Keeps a delete request while Android asks the user.
class PendingActivityData(tunnel: MeshTunnel, id: Int, url: Uri, where: String, args: String, req: JSONObject) {
    var tunnel : MeshTunnel = tunnel
    var id : Int = id
    var url : Uri = url
    var where : String = where
    var args : String = args
    var req : JSONObject = req
}

// MARK: - Remote Session
// Every screen, files or download session has its own connection.
class MeshTunnel(parent: MeshAgent, url: String, serverData: JSONObject) : WebSocketListener() {
    private var parent : MeshAgent = parent
    private var url:String = url
    private var serverData: JSONObject = serverData
    private var serverTlsCertHash: ByteArray? = null
    private var connectionTimer: CountDownTimer? = null
    @Volatile var _webSocket: WebSocket? = null
    @Volatile var state: Int = 0 // 0 = Disconnected, 1 = Connecting, 2 = Connected
    private val authorization = SessionAuthorization()
    private val closed get() = authorization.isClosed
    var usage: Int = 0 // 2 = Desktop, 5 = Files, 10 = File transfer
    private var tunnelOptions : JSONObject? = null
    private var lastDirRequest : JSONObject? = null
    private var fileUpload : UploadSink? = null
    private var fileUploadName : String? = null
    private var fileUploadReqId : Int = 0
    private var fileUploadSize : Int = 0
    var userid : String? = null
    var guestname : String? = null
    var sessionUserName : String? = null // User ID, plus the guest name in Base64 for a shared link.
    var sessionUserName2 : String? = null // User ID and guest name.

    // MARK: - Session Approval
    val requestId: String = java.util.UUID.randomUUID().toString()
    val isConsentPending: Boolean get() = state == 2 && authorization.isPending
    val isSessionAuthorized: Boolean get() = state == 2 && authorization.isApproved
    val isDesktopAuthorized: Boolean get() = usage == 2 && isSessionAuthorized
    // The session started without asking anyone at the device.
    @Volatile var autoApproved = false
        private set
    // The operator may control the device, not just view it.
    @Volatile var inputApproved = false
    private val inputPermitted = desktopInputPermitted(
        serverData.optLong("rights", 0), serverData.optBoolean("desktopviewonly"))
    @Volatile private var desktopSettings: ByteString? = null
    private var sawCharacterDown = false
    // File requests run in order on their own thread. They wait there until the session is approved.
    private val fileExecutor by lazy { Executors.newSingleThreadExecutor { Thread(it, "MeshFiles") } }
    private val fileCommands by lazy { ConsentCommandQueue(fileExecutor) }
    private var heldBytes = 0

    // MARK: - Starting and Stopping
    fun Start() {
        var serverTlsCertHashHex = serverData.optString("servertlshash")
        serverTlsCertHash = parent.hexToByteArray(serverTlsCertHashHex)

        // See who opened the session and ask for their picture.
        guestname = serverData.optString("guestname")
        userid = serverData.optString("userid")
        if (userid != null) parent.sendUserImageRequest(userid!!)
        sessionUserName = userid
        sessionUserName2 = userid
        if ((userid != "") && (guestname != "")) {
            sessionUserName = userid + "/guest:" + Base64.encodeToString(guestname!!.toByteArray(), Base64.NO_WRAP)
            sessionUserName2 = "$userid/$guestname"
        }

        startSocket()
    }

    // MARK: - Who Has to Approve
    val consentTimeoutMs: Long get() = (serverData.optJSONObject("soptions")?.optInt("consentTimeout")
        ?.takeIf { it > 0 } ?: 30) * 1000L

    // Does this device let the session in without asking?
    private fun allowedByDevice(): Boolean =
        AgentController.unattendedAccess || (usage != 2 && g_autoConsent)

    // What the server requires, plus anything the operator chose for this session.
    private val consentFlags: Int
        get() = combinedConsentFlags(serverData.optInt("consent"), tunnelOptions?.optInt("consent"))

    // The server or operator can still make us ask.
    fun consentPromptRequired(): Boolean {
        val promptFlag = if (usage == 2) CONSENT_DESKTOP_PROMPT else CONSENT_FILES_PROMPT
        return !allowedByDevice() || (consentFlags and promptFlag) != 0
    }

    // The server can choose to accept when nobody answers, but only if this device already allows it.
    fun acceptsOnTimeout(): Boolean =
        allowedByDevice() && serverData.optJSONObject("soptions")?.optBoolean("consentAutoAccept") == true

    // MARK: - Text for the Approval Prompt
    fun operatorName(context: Context): String = listOf(
        serverData.optString("realname"), guestname.orEmpty(),
        parent.userinfo[userid]?.realname.orEmpty(), serverData.optString("username")
    ).firstOrNull { it.isNotBlank() } ?: context.getString(R.string.file_operator)

    fun consentMessage(context: Context): String {
        val control = usage == 2 && AgentController.allowRemoteControl && canRequestRemoteTouch()
        val message = context.getString(when {
            usage == 10 -> R.string.file_download_request
            usage != 2 -> R.string.file_access_request
            control -> R.string.desktop_control_request
            else -> R.string.desktop_view_request
        }, operatorName(context))
        val fromServer = serverText(if (usage == 2) "consentMsgDesktop" else "consentMsgFiles")
        // Always show our own text, so the user knows what they are allowing.
        return if (fromServer == null) message else "$message\n\n$fromServer"
    }

    // {0} is the operator's real name and {1} is their account name.
    private fun serverText(key: String): String? {
        val template = serverData.optJSONObject("soptions")?.optString(key)?.takeIf { it.isNotBlank() } ?: return null
        val account = serverData.optString("username")
        return template.replace("{0}", serverData.optString("realname").ifEmpty { account }).replace("{1}", account)
    }

    // MARK: - Approving and Declining
    private fun startSession() {
        if (isConsentPending) {
            if (usage != 10) sendConsoleMessage("Waiting for user to grant access…", MSGID_CONSENT_PENDING)
            AgentController.requestConsent(this)
        } else {
            inputApproved = usage == 2
            sessionAuthorized(prompted = false)
        }
    }

    fun approveConsent(allowInput: Boolean, startCapture: Boolean = true) {
        if (!authorization.approve()) return
        inputApproved = usage == 2 && allowInput
        sessionAuthorized(prompted = true, startCapture = startCapture)
    }

    fun denyConsent(reason: String) {
        if (!isConsentPending) return
        if (usage == 2) logSessionEvent(34, "Remote desktop consent denied")
        if (usage == 5) logSessionEvent(41, "Remote files consent denied")
        declineShare(reason)
    }

    fun declineShare(reason: String) {
        if (usage != 10) sendConsoleMessage(reason, MSGID_CONSENT_DENIED)
        Stop()
    }

    private fun sessionAuthorized(prompted: Boolean, startCapture: Boolean = true) {
        if (!isSessionAuthorized) return
        if (usage == 10) {
            startFileTransfer(tunnelOptions?.optString("file").orEmpty())
            return
        }
        val files = usage == 5
        val notify = (consentFlags and (if (files) CONSENT_FILES_NOTIFY else CONSENT_DESKTOP_NOTIFY)) != 0
        logSessionEvent(
            if (prompted) { if (files) 40 else 30 } else if (notify) { if (files) 42 else 35 } else { if (files) 43 else 36 },
            "Started remote ${if (files) "files" else "desktop"} " +
                if (prompted) "after local user accepted" else "with automatic consent")
        if (notify) {
            val context = AgentController.getApplicationContext()
            AgentController.showToastMessage(serverText(if (files) "notifyMsgFiles" else "notifyMsgDesktop")
                ?: context.getString(if (files) R.string.files_session_started else R.string.desktop_session_started, operatorName(context)))
        }
        if (files) {
            sendConsoleMessage(null)
            fileCommands.approve()
        } else if (startCapture) {
            AgentController.desktopAuthorized(this)
        } else {
            applyDesktopSettings()
        }
        AgentController.refreshInfo()
    }

    private fun logSessionEvent(id: Int, message: String) =
        parent.logServerEventEx(id, null, "$message (${serverData.optString("remoteaddr")})", serverData)

    // The viewer translates messages that have an id. A null message clears the last one.
    fun sendConsoleMessage(message: String?, msgid: Int = 0, timeoutSeconds: Int? = null) {
        val json = JSONObject().put("type", "console").put("msg", message ?: JSONObject.NULL).put("msgid", msgid)
        if (timeoutSeconds != null) json.put("timeout", timeoutSeconds)
        sendCtrlResponse(json)
    }

    fun Stop() {
        stopSocket()
    }

    // MARK: - Relay Certificate Check
    private fun getUnsafeOkHttpClient(): OkHttpClient {
        // Only accept a certificate we already know from the server.
        val trustAllCerts = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(
                    chain: Array<out X509Certificate>?,
                    authType: String?
            ) {
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                var hash =
                        MessageDigest.getInstance("SHA-384").digest(chain?.get(0)?.encoded).toHex()
                if ((serverTlsCertHash != null) && (hash.equals(serverTlsCertHash?.toHex()))) return
                if (hash.equals(parent.serverTlsCertHash?.toHex())) return
                println("Got Bad Tunnel TlsHash: ${hash}")
                throw CertificateException()
            }

            override fun getAcceptedIssuers() = arrayOf<X509Certificate>()
        })

        // Use that check for this connection.
        val sslContext = SSLContext.getInstance("SSL")
        sslContext.init(null, trustAllCerts, java.security.SecureRandom())
        val sslSocketFactory = sslContext.socketFactory

        return MeshHttp.client.newBuilder()
                .apply { if (serverData.optInt("usage") == 2) socketFactory(ScreenSocketFactory) }
                .hostnameVerifier ( hostnameVerifier = HostnameVerifier{ _, _ -> true })
                .sslSocketFactory(sslSocketFactory, trustAllCerts[0] as X509TrustManager)
                .build()
    }


    // MARK: - Opening and Closing the Relay
    fun startSocket() {
        _webSocket = getUnsafeOkHttpClient().newWebSocket(
                Request.Builder().url(url).build(),
                this
        )
    }

    fun stopSocket() {
        if (!authorization.close()) return
        state = 0
        // Close the connection.
        val socket = _webSocket
        _webSocket = null
        try { socket?.close(NORMAL_CLOSURE_STATUS, null) } catch (ex: Exception) { }
        if (usage == 5) {
            // Let the current file request finish before cleaning up.
            fileCommands.close {
                fileUpload?.discard()
                fileUpload = null
                closeBlockDownload()
            }
            fileExecutor.shutdown()
        }
        AgentController.runOnMain {
            connectionTimer?.cancel()
            connectionTimer = null
        }
        parent.removeTunnel(this) // Remove this session from the list.
    }

    // MARK: - Session Status Messages
    fun sendCtrlResponse(values: JSONObject?) {
        val json = JSONObject()
        json.put("ctrlChannel", "102938")
        values?.let {
            for (key in it.keys()) {
                json.put(key, it.get(key))
            }
        }
        if (_webSocket != null) { _webSocket?.send(json.toString()) }
    }

    companion object {
        const val NORMAL_CLOSURE_STATUS = 1000
        // The viewer shows these in the operator's language.
        private const val MSGID_CONSENT_PENDING = 1
        private const val MSGID_CONSENT_DENIED = 2
        // What the server's consent setting asks for.
        private const val CONSENT_DESKTOP_NOTIFY = 1
        private const val CONSENT_FILES_NOTIFY = 4
        private const val CONSENT_DESKTOP_PROMPT = 8
        private const val CONSENT_FILES_PROMPT = 32
        private const val MAX_HELD_BYTES = 262144
    }

    // MARK: - Messages From the Viewer
    override fun onOpen(webSocket: WebSocket, response: Response) {
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        if (closed) return
        if (state == 2 && usage == 2 && text.startsWith('{')) {
            val control = runCatching { JSONObject(text) }.getOrNull()
            if (control?.optString("ctrlChannel") == "102938" && control.optString("type") == "close") {
                stopSocket()
            }
            return
        }
        if (state == 0) {
            if ((text == "c") || (text == "cr")) { state = 1; }
            return
        }
        else if (state == 1) {
            // Options come first, for example {"type":"options","file":"Images/photo.jpg"}
            if (text.startsWith('{')) {
                var json = JSONObject(text)
                var type = json.optString("type")
                if (type == "options") { tunnelOptions = json }
            } else {
                val xusage = text.toIntOrNull()
                if (xusage == null || (xusage !in 1..5 && xusage != 10) || !isUsageAllowed(xusage)) {
                    println("Invalid or unauthorised relay usage")
                    stopSocket()
                    return
                }
                if ((xusage == 2 && !AgentController.allowScreenSessions) ||
                    (xusage in listOf(5, 10) && !AgentController.allowFileSessions)) {
                    sendCtrlResponse(JSONObject().put("type", "console").put("msg", "Session disabled by policy"))
                    stopSocket()
                    return
                }
                usage = xusage; // 2 = Desktop, 5 = Files, 10 = File transfer
                if (usage == 10 && tunnelOptions?.optString("file").isNullOrEmpty()) {
                    println("No file transfer name")
                    stopSocket()
                    return
                }
                if (usage == 2 || usage == 5 || usage == 10) {
                    val prompt = consentPromptRequired()
                    authorization.begin(prompt)
                    autoApproved = !prompt
                }
                state = 2
                AgentController.refreshInfo()
                if (usage != 10) startConnectionTimer()
                if (usage == 2 || usage == 5 || usage == 10) startSession()
            }
        }
    }

    override fun onMessage(webSocket: WebSocket, msg: ByteString) {
        if (state != 2) return
        if (usage == 5) {
            // Keep the first few requests until the user decides.
            if (isConsentPending) heldBytes += msg.size
            if (heldBytes > MAX_HELD_BYTES || !fileCommands.submit { processMessage(msg) }) Stop()
            return
        }
        processMessage(msg)
    }

    private fun processMessage(msg: ByteString) {
        if ((state != 2) || (msg.size < 2)) return;
        try {
            if (msg[0].toInt() == 123) {
                // A file request.
                if (usage == 5) processTunnelData(String(msg.toByteArray(), Charsets.UTF_8))
            } else if (usage == 5 && fileUpload != null) {
                // Part of a file being uploaded.
                if (msg[0].toInt() == 0) {
                    // A leading zero marks file data that could look like JSON, so skip it.
                    fileUploadSize += (msg.size - 1);
                    var buf = msg.toByteArray()
                    try {
                        fileUpload?.stream?.write(buf, 1, buf.size - 1)
                    } catch (ex : Exception) {
                        // Tell the viewer it failed.
                        uploadError("write failed, ${ex.message}")
                        return
                    }
                } else {
                    // No leading zero, so save it as it is.
                    fileUploadSize += msg.size;
                    try {
                        fileUpload?.stream?.write(msg.toByteArray())
                    } catch (ex : Exception) {
                        // Tell the viewer it failed.
                        uploadError("write failed, ${ex.message}")
                        return
                    }
                }

                // Ask for the next part.
                val json = JSONObject()
                json.put("action", "uploadack")
                json.put("reqid", fileUploadReqId)
                if (_webSocket != null) { _webSocket?.send(json.toString().toByteArray().toByteString()) }
            } else {
                if (msg.size < 2) return
                if (msg.size < 4) return
                val cmd = unsignedShort(msg, 0)
                val cmdsize = unsignedShort(msg, 2)
                if (cmdsize != msg.size) return
                if (usage == 2) processBinaryDesktopCmd(cmd, cmdsize, msg) // Screen sharing
            }
        }
        catch (e: Exception) {
            println("Unable to handle a session message: ${e.javaClass.simpleName}")
        }
    }

    // MARK: - What This Session May Do
    private fun isUsageAllowed(usage: Int): Boolean {
        val options = serverData.optJSONObject("soptions") ?: return true
        if (!options.has("usages")) return true
        val usages = options.optJSONArray("usages")
        return isTunnelUsageAllowed(List(usages?.length() ?: 0) { usages!!.optInt(it, -1) }, usage)
    }

    private fun unsignedShort(message: ByteString, offset: Int): Int =
        ((message[offset].toInt() and 0xff) shl 8) or (message[offset + 1].toInt() and 0xff)

    internal fun canRequestRemoteTouch(): Boolean = usage == 2 && state == 2 && inputPermitted

    fun applyDesktopSettings() {
        desktopSettings?.let { processBinaryDesktopCmd(5, it.size, it) }
    }

    // MARK: - Screen Sharing Commands
    private fun processBinaryDesktopCmd(cmd : Int, cmdsize: Int, msg: ByteString) {
        if (cmd == 5) desktopSettings = msg // Keep these until the session is approved.
        if (!isDesktopAuthorized) return
        when (cmd) {
            1 -> { // Key press
                val down = decodeKeyDown(msg[4].toInt() and 0xff)
                if (cmdsize == 6 && down != null) {
                    AgentController.receiveRemoteKey(this, msg[5].toInt() and 0xff, down)
                }
            }
            2 -> {
                if (cmdsize in listOf(10, 12)) {
                    val flags = unsignedShort(msg, 4)
                    val wheelDelta = if (cmdsize == 12) unsignedShort(msg, 10).toShort().toInt() else 0
                    if (cmdsize == 10 || (flags == 0 && wheelDelta != 0)) {
                        AgentController.receiveRemotePointer(this, flags, unsignedShort(msg, 6),
                            unsignedShort(msg, 8), wheelDelta)
                    }
                }
            }
            5 -> { // Picture settings
                if (cmdsize < 6) return
                g_desktop_imageType = msg[4].toInt() // 1 = JPEG, 2 = PNG, 3 = TIFF, 4 = WebP. Android can't make TIFF.
                g_desktop_compressionLevel = msg[5].toInt() // Quality from 1 to 100
                if (cmdsize >= 8) { g_desktop_scalingLevel = unsignedShort(msg, 6).takeIf { it > 0 } ?: 1024 } // 1024 is full size
                if (cmdsize >= 10) { g_desktop_frameRateLimiter = unsignedShort(msg, 8) }
                println("Desktop Settings, type=$g_desktop_imageType, comp=$g_desktop_compressionLevel, scale=$g_desktop_scalingLevel, rate=$g_desktop_frameRateLimiter")
                updateDesktopDisplaySize()
            }
            6 -> { // Send the full picture again
                if (cmdsize == 4) AgentController.desktopProvider()?.requestFullFrame()
            }
            8 -> { // Pause
                // Nothing to do.
            }
            15 -> { // Touch. Only one finger is supported.
                if (cmdsize >= 14) {
                    val flags = (unsignedShort(msg, 6) shl 16) or unsignedShort(msg, 8)
                    touchToPointerFlags(flags)?.let {
                        AgentController.receiveRemotePointer(this, it, unsignedShort(msg, 10), unsignedShort(msg, 12), 0)
                    }
                }
            }
            17 -> {
                if (cmdsize > 17 && cmdsize <= 4 + 13 + 4096 * 9) {
                    val message = msg.substring(4).utf8()
                    if (message.startsWith("android-text:")) {
                        AgentController.receiveRemoteText(this, Uri.decode(message.removePrefix("android-text:")))
                    }
                }
            }
            85 -> { // Typed character
                val down = decodeKeyDown(msg[4].toInt() and 0xff)
                if (cmdsize == 7 && down != null) {
                    // Some browsers only tell us when the key is released.
                    if (down) sawCharacterDown = true
                    if (down || !sawCharacterDown) {
                        AgentController.receiveRemoteText(this, unsignedShort(msg, 5).toChar().toString())
                    }
                }
            }
            87 -> { // Lock input
                // Not supported on Android.
            }
            else -> {
                println("Unknown desktop command: $cmd, Size: ${msg.size}")
            }
        }
    }

    // MARK: - Screen Size
    fun updateDesktopDisplaySize() {
        val screen = AgentController.desktopProvider()
        if (screen == null || !isDesktopAuthorized) return

        // The size of the screen.
        var mWidth : Int = screen.width
        var mHeight : Int = screen.height

        // Make it smaller if the viewer asked for that.
        if (g_desktop_scalingLevel != 1024) {
            mWidth = (mWidth * g_desktop_scalingLevel) / 1024
            mHeight = (mHeight * g_desktop_scalingLevel) / 1024
        }

        // Tell the viewer the size.
        var bytesOut = ByteArrayOutputStream()
        DataOutputStream(bytesOut).use { dos ->
            with(dos) {
                writeShort(7) // Command
                writeShort(8) // Message length
                writeShort(mWidth) // Width
                writeShort(mHeight) // Height
            }
        }
        _webSocket?.send(bytesOut.toByteArray().toByteString())
    }

    // MARK: - Keeping the Relay Open
    // Send something small every two minutes so the connection stays open.
    private fun startConnectionTimer() {
        AgentController.runOnMain {
            if (closed) return@runOnMain
            connectionTimer = object: CountDownTimer(120000000, 120000) {
                override fun onTick(millisUntilFinished: Long) {
                    if (_webSocket != null) {
                        _webSocket?.send(ByteArray(1).toByteString()) // One empty byte
                    }
                }
                override fun onFinish() { startConnectionTimer() }
            }
            connectionTimer?.start()
        }
    }

    // MARK: - File Requests and Uploads
    private fun uploadError(reason: String?) {
        val json = JSONObject()
        json.put("action", "uploaderror")
        json.put("reqid", fileUploadReqId)
        if (_webSocket != null) { _webSocket?.send(json.toString().toByteArray().toByteString()) }
        fileUpload?.discard()
        fileUpload = null
        // The viewer doesn't show a reason, so put one over the file list.
        sendConsoleMessage("Upload of \"$fileUploadName\" failed: ${reason ?: "unknown error"}", timeoutSeconds = 20)
    }

    private fun processTunnelData(jsonStr: String) {
        val json = JSONObject(jsonStr)
        var action = json.getString("action")
        when (action) {
            "ls" -> {
                val path = json.getString("path")
                if (path == "") {
                    var r: JSONArray = JSONArray()
                    r.put(JSONObject("{n:\"Sdcard\",t:2}"))
                    r.put(JSONObject("{n:\"Images\",t:2}"))
                    r.put(JSONObject("{n:\"Audio\",t:2}"))
                    r.put(JSONObject("{n:\"Videos\",t:2}"))
                    json.put("dir", r)
                } else {
                    lastDirRequest = json; // Remember the folder so we can refresh it after a delete.
                    json.put("dir", getFolder(path))
                }
                if (_webSocket != null) {
                    _webSocket?.send(json.toString().toByteArray(Charsets.UTF_8).toByteString())
                }
            }
            "rm" -> {
                val path = json.getString("path")
                val filenames = json.getJSONArray("delfiles")
                deleteFile(path, filenames, json)
            }
            "upload" -> {
                // Example: {"action":"upload","reqid":0,"path":"Images","name":"photo.jpg","size":1180231}
                val path = json.getString("path")
                val name = json.getString("name")
                val reqid = json.getInt("reqid")

                fileUpload?.discard()
                fileUpload = null
                fileUploadName = name
                fileUploadReqId = reqid
                fileUploadSize = 0
                try {
                    fileUpload = UploadSink.open(AgentController.contentResolver, path, name, json.optBoolean("append"))
                } catch (error: Exception) {
                    uploadError(error.message)
                    return
                }

                // Tell the viewer to start sending.
                val json = JSONObject()
                json.put("action", "uploadstart")
                json.put("reqid", reqid)
                if (_webSocket != null) { _webSocket?.send(json.toString().toByteArray().toByteString()) }
            }
            "download" -> handleDownloadCommand(json)
            "uploadcancel" -> {
                if (fileUpload == null || json.optInt("reqid", fileUploadReqId) != fileUploadReqId) return
                fileUpload?.discard()
                fileUpload = null
                val response = JSONObject().put("action", "uploadcancel").put("reqid", fileUploadReqId)
                _webSocket?.send(response.toString().toByteArray().toByteString())
            }
            "uploadhash" -> {
                val response = JSONObject().put("action", "uploadhash")
                    .put("reqid", json.get("reqid")).put("path", json.getString("path"))
                    .put("name", json.getString("name")).put("tag", json.optJSONObject("tag") ?: JSONObject())
                    .put("hash", hashExistingUpload(AgentController.contentResolver, json.getString("path"), json.getString("name")) ?: JSONObject.NULL)
                _webSocket?.send(response.toString().toByteArray().toByteString())
            }
            "uploaddone" -> {
                if (fileUpload == null) return;
                try {
                    fileUpload?.finish()
                } catch (error: Exception) {
                    uploadError(error.message)
                    return
                }
                fileUpload = null

                // Tell the viewer we have the whole file.
                val json = JSONObject()
                json.put("action", "uploaddone")
                json.put("reqid", fileUploadReqId)
                if (_webSocket != null) { _webSocket?.send(json.toString().toByteArray().toByteString()) }

                // Log it on the server.
                var eventArgs = JSONArray()
                eventArgs.put(fileUploadName)
                eventArgs.put(fileUploadSize)
                parent.logServerEventEx(105, eventArgs, "Upload: \"${fileUploadName}\", Size: $fileUploadSize", serverData);
            }
            else -> {
                // Ignore requests we don't know.
                println("Unhandled file action: $action")
            }
        }
    }

    // MARK: - Listing Files
    // How Android shares files: https://developer.android.com/training/data-storage/shared/media
    fun getFolder(dir: String) : JSONArray {
        val r : JSONArray = JSONArray()
        val projection = arrayOf(
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.DATE_MODIFIED,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.MIME_TYPE
        )
        var uri : Uri? = null;
        if (dir.startsWith("Sdcard")) { uri = Uri.fromFile(Environment.getExternalStorageDirectory()) }
        if (dir.equals("Images")) { uri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI }
        if (dir.equals("Audio")) { uri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI }
        if (dir.equals("Videos")) { uri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI }
        if (uri == null) { return r }
        if (dir.startsWith("Sdcard")) {
            val directory = resolveSdcardPath(Environment.getExternalStorageDirectory(), dir) ?: return r
            listIndexedFolder(AgentController.contentResolver, dir)?.let { return it }
            val listOfFiles = directory.listFiles()
            for (file in listOfFiles.orEmpty()) {
                var f : JSONObject = JSONObject()
                f.put("n", file.name)
                if (file.isDirectory) f.put("t", 2)
                else f.put("t", 3)
                f.put("s", file.length())
                f.put("d", file.lastModified() / 1000) // The viewer expects seconds.
                r.put(f)
            }
        } else {
        val cursor: Cursor? = AgentController.contentResolver.query(
                uri,
                projection,
                null,
                null,
                null
        )
        cursor?.use { cursor ->
            val titleColumn: Int = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val dateModified: Int = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
            val sizeColumn: Int = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            while (cursor.moveToNext()) {
                var f : JSONObject = JSONObject()
                f.put("n", cursor.getString(titleColumn))
                f.put("t", 3)
                f.put("s", cursor.getLong(sizeColumn))
                f.put("d", cursor.getLong(dateModified))
                r.put(f)
                }
            }
        }
        return r;
    }

    // MARK: - Deleting Files
    fun deleteFile(path: String, filenames: JSONArray, req: JSONObject) {
        var fileArray:ArrayList<String> = ArrayList<String>()
        for (i in 0 until filenames.length()) { fileArray.add(filenames.getString(i)) }

        val projection = arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE
        )
        var uri : Uri? = null;
        if (path.startsWith("Sdcard")) { uri = Uri.fromFile(Environment.getExternalStorageDirectory()) }
        if (path.equals("Images")) { uri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI }
        if (path.equals("Audio")) { uri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI }
        if (path.equals("Videos")) { uri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI }
        if (uri == null) return

        if (path.startsWith("Sdcard")) {
            try {
                for (i in 0 until filenames.length()) {
                    val file = resolveSdcardChild(Environment.getExternalStorageDirectory(), path, filenames.getString(i))
                    fileDeleteResponse(req, file != null && file.exists() && file.delete())
                }
            } catch (securityException: SecurityException) {
                fileDeleteResponse(req, false) // Failed
            }
        } else {
            val matches = HashMap<String, Pair<String, Uri>>()
            AgentController.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                val idColumn: Int = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val titleColumn: Int = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                while (cursor.moveToNext()) {
                    val name = cursor.getString(titleColumn)
                    if (fileArray.contains(name)) {
                        matches[name] = Pair(cursor.getString(idColumn), ContentUris.withAppendedId(uri, cursor.getLong(idColumn)))
                    }
                }
            }
            for (i in 0 until filenames.length()) {
                val match = matches[filenames.getString(i)]
                if (match == null) {
                    fileDeleteResponse(req, false)
                    continue
                }
                try {
                    AgentController.contentResolver.delete(match.second, null, null)
                    fileDeleteResponse(req, true) // Deleted
                } catch (securityException: SecurityException) {
                    val approval = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                        (securityException as? RecoverableSecurityException)?.userAction?.actionIntent?.intentSender else null
                    if (approval == null) {
                        fileDeleteResponse(req, false) // Failed
                        continue
                    }
                    // Android wants to ask the user first. Keep the request until they answer.
                    val activityCode = Random.nextInt() and 0xFFFF
                    val pad = PendingActivityData(this, activityCode, match.second, "${MediaStore.Images.Media._ID} = ?", match.first, req)
                    AgentController.runOnMain {
                        pendingActivities.add(pad)
                        if (!AgentController.launchIntentSender(approval, activityCode)) {
                            pendingActivities.remove(pad)
                            fileDeleteResponse(req, false)
                        }
                    }
                }
            }
        }
    }

    fun deleteFileEx(pad: PendingActivityData) {
        fileCommands.submit {
            val deleted = try {
                AgentController.contentResolver.delete(pad.url, pad.where, arrayOf(pad.args))
                true
            } catch (ex: Exception) {
                false
            }
            fileDeleteResponse(pad.req, deleted)
        }
    }

    // MARK: - Downloads
    fun startFileTransfer(filename: String) {
        val path = filename.substringBeforeLast('/', "")
        val name = filename.substringAfterLast('/')
        val file = openSharedFile(AgentController.contentResolver, path, name)
        if (file == null) {
            parent.sendFilesMessage("Download of \"$name\" failed: the file is missing or Android does not let the agent read it", userid)
            stopSocket()
            return
        }
        // Use another thread, so we still notice if the viewer closes.
        kotlin.concurrent.thread(name = "MeshFileSend") {
            try {
                file.stream.use { input ->
                    val args = JSONArray().put(name).put(file.size)
                    parent.logServerEventEx(106, args, "Download: $name, Size: ${file.size}", serverData)
                    _webSocket?.send(JSONObject().put("op", "ok").put("size", file.size).toString())
                    val buffer = ByteArray(65535)
                    while (!closed) {
                        val socket = _webSocket ?: break
                        if (socket.queueSize() > 655350) { Thread.sleep(100); continue }
                        val count = input.read(buffer)
                        if (count <= 0 || !socket.send(buffer.toByteString(0, count))) break
                    }
                }
            } catch (error: Exception) {
                println("Unable to send a file: ${error.javaClass.simpleName}")
            } finally {
                stopSocket()
            }
        }
    }

    // MARK: - MeshCentral's File Editor
    private var blockDownload: SharedFile? = null
    private var blockDownloadId: String? = null

    private fun handleDownloadCommand(json: JSONObject) {
        val id = json.opt("id") ?: return
        val reply = JSONObject().put("action", "download").put("id", id)
        when (json.optString("sub")) {
            "start" -> {
                closeBlockDownload()
                val path = json.optString("path")
                val file = openSharedFile(AgentController.contentResolver,
                    path.substringBeforeLast('/', ""), path.substringAfterLast('/'))
                blockDownload = file
                blockDownloadId = if (file != null) id.toString() else null
                reply.put("sub", if (file != null) "start" else "cancel")
                _webSocket?.send(reply.toString().toByteArray().toByteString())
            }
            "startack", "ack" -> {
                val file = blockDownload ?: return
                if (id.toString() != blockDownloadId) return
                val buffer = ByteArray(16384)
                var count = 0
                try {
                    while (count < buffer.size - 4) {
                        val read = file.stream.read(buffer, 4 + count, buffer.size - 4 - count)
                        if (read <= 0) break
                        count += read
                    }
                } catch (error: Exception) {
                    closeBlockDownload()
                    reply.put("sub", "cancel")
                    _webSocket?.send(reply.toString().toByteArray().toByteString())
                    return
                }
                val last = count < buffer.size - 4
                buffer[0] = 1
                buffer[3] = if (last) 1 else 0
                val sent = _webSocket?.send(buffer.toByteString(0, count + 4)) == true
                if (last || !sent) closeBlockDownload()
            }
            "cancel" -> if (id.toString() == blockDownloadId) closeBlockDownload()
        }
    }

    private fun closeBlockDownload() {
        runCatching { blockDownload?.stream?.close() }
        blockDownload = null
        blockDownloadId = null
    }

    // MARK: - Connection Closed or Lost
    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        stopSocket()
    }

    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
        stopSocket()
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        println("Session connection failed: ${t.javaClass.simpleName}, HTTP ${response?.code}")
        stopSocket()
    }

    fun ByteArray.toHex(): String {
        return joinToString("") { "%02x".format(it) }
    }

    // MARK: - Delete Results
    fun fileDeleteResponse(req: JSONObject, success: Boolean) {
        val json = JSONObject()
        json.put("action", "rm")
        json.put("reqid", req.getString("reqid"))
        json.put("success", success)
        if (_webSocket != null) { _webSocket?.send(json.toString().toByteArray().toByteString()) }

        // Log it on the server.
        val path = req.getString("path")
        val filenames = req.getJSONArray("delfiles")
        if (filenames.length() == 1) {
            var eventArgs = JSONArray()
            eventArgs.put(path + '/' + filenames[0])
            parent.logServerEventEx(45, eventArgs, "Delete: \"${path}/${filenames[0]}\"", serverData);
        }

        if (success && (lastDirRequest != null)) {
            val path = lastDirRequest?.getString("path")
            if ((path != null) && (path != "")) {
                lastDirRequest?.put("dir", getFolder(path))
                if (_webSocket != null) {_webSocket?.send(lastDirRequest?.toString()!!.toByteArray(Charsets.UTF_8).toByteString()) }
            }
        }
    }


}