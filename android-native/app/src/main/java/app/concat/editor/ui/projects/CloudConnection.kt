// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.projects

import android.content.Context
import android.net.ConnectivityManager
import android.util.Base64
import androidx.annotation.Keep
import app.concat.editor.generation.Desktop
import app.concat.editor.generation.endpoint
import app.concat.editor.generation.sha
import app.concat.editor.material.wifiNetwork
import android.util.AtomicFile
import app.concat.editor.generation.Credentials
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import javax.net.ssl.HttpsURLConnection

internal data class CloudTarget(val path: String, val name: String, val upload: Boolean?)

// A gateway timeout can occur after the relay has already accepted this
// device. Only a definite rejection permits discarding its pending key.
internal fun pairingRejected(status: Int) = status in 400..499 && status != 408

internal fun cloudOrigin(value: String): String {
    val origin = value.trim().removeSuffix("/")
    require(origin.length <= 280 && Regex("https://[A-Za-z0-9.-]+(:[0-9]{1,5})?").matches(origin))
    val uri = URI(origin)
    require(uri.host != null && (uri.port == -1 || uri.port in 1..65535))
    return origin
}

private fun digest(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
private fun sha(value: String) = digest(MessageDigest.getInstance("SHA-256").digest(value.toByteArray()))

// Avoid generated toString() methods for secrets, including one-use codes.
internal class CloudInvite(val origin: String, val code: String, val pin: String = "") {
    companion object {
        fun parse(raw: String): CloudInvite {
            require(raw.length in 1..1024 && raw.trim().lastOrNull() == '}')
            val parser = org.json.JSONTokener(raw)
            val json = parser.nextValue() as JSONObject
            require(parser.nextClean() == '\u0000')
            val lan = json.get("kind") == "bkcut-lan-sync"
            val keys = setOf("kind","version","gateway","code")
            require(json.keys().asSequence().toSet() == if (lan) keys+"pin" else keys)
            require((lan || json.get("kind") == "bkcut-project-pair") && json.get("version") == 1)
            val gateway = json.get("gateway") as String
            require(cloudOrigin(gateway) == gateway)
            val code = json.get("code") as String
            require(Regex("[A-Za-z0-9_-]{22}").matches(code))
            if (!lan) return CloudInvite(gateway, code)
            val host = gateway.removePrefix("https://")
            require(endpoint(host) == host && host.endsWith(":17423"))
            val pin = json.get("pin") as String
            require(Regex("[A-F0-9]{64}").matches(pin))
            return CloudInvite(gateway, code, pin)
        }
    }
}

@Keep
internal class WifiGuard(private val context: Context, private val metered: Boolean) {
    private val wifi = checkNotNull(context.wifiNetwork()) { "请先连接电脑所在 Wi-Fi" }
    fun isActiveNetworkMetered(): Boolean = wifi != context.wifiNetwork() ||
        (!metered && context.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered)
}

internal class CloudLogin(val origin: String, val token: String, val check: String = "", val certificate: String = "") {
    private fun file(context: Context) = store(context, certificate.isNotEmpty())
    fun open(context: Context, url: java.net.URL): HttpsURLConnection {
        if (certificate.isEmpty()) return url.openConnection() as HttpsURLConnection
        val wifi = checkNotNull(context.wifiNetwork()) { "请先连接电脑所在 Wi-Fi" }
        return Desktop(origin.removePrefix("https://"), Base64.decode(certificate, Base64.NO_WRAP).sha(), wifi = wifi).syncConnection(url)
    }

    fun save(context: Context) {
        val pin = "bkcut-cloud-v1|$origin|$check" + if (certificate.isEmpty()) "" else "|$certificate"
        val body = JSONObject().put("origin", origin).put("check", check)
            .put("cert", certificate).put("key", Credentials.wrap(pin, token)).toString().toByteArray()
        val store = file(context)
        val output = store.startWrite()
        try {
            output.write(body)
            store.finishWrite(output)
        } catch (e: Exception) {
            store.failWrite(output)
            throw e
        }
    }

    companion object {
        private fun store(context: Context, local: Boolean) =
            AtomicFile(File(context.noBackupFilesDir, if(local) "lan-owner-v1.json" else "cloud-owner-v1.json"))
        fun local(context: Context) = context.getSharedPreferences("sync-target",0).getBoolean("lan", false)
        fun switch(context: Context, lan: Boolean) = context.getSharedPreferences("sync-target",0).edit().putBoolean("lan",lan).apply()
        fun hasOther(context: Context) = store(context, !local(context)).baseFile.exists()
        fun forget(context: Context) = store(context,local(context)).delete()
        fun load(context: Context, includePending: Boolean = false): CloudLogin? {
            val lan = local(context)
            val source = store(context,lan)
            if (!source.baseFile.exists()) return null
            val json = JSONObject(String(source.readFully(), Charsets.UTF_8))
            val origin = cloudOrigin(json.getString("origin"))
            val check = json.getString("check")
            if (!includePending && check.isNotEmpty()) return null
            val cert = json.optString("cert")
            require(lan == cert.isNotEmpty())
            val pin = "bkcut-cloud-v1|$origin|$check" + if (cert.isEmpty()) "" else "|$cert"
            return CloudLogin(origin, Credentials.read(json.put("pin", pin)), check, cert)
        }

        fun claim(context: Context, invite: CloudInvite): CloudLogin {
            check(load(context, includePending = true) == null) { "已有连接或待核对申请，请先检查原连接。" }
            val token = digest(ByteArray(32).also { SecureRandom().nextBytes(it) })
            val candidate = sha(token)
            val check = sha(invite.code + ":" + candidate).take(12)
            require(local(context) == invite.pin.isNotEmpty())
            val cert = if (invite.pin.isEmpty()) "" else {
                val wifi = checkNotNull(context.wifiNetwork()) { "请先连接电脑所在 Wi-Fi" }
                val remote = Desktop(invite.origin.removePrefix("https://"), "", wifi = wifi)
                check(invite.pin.length in setOf(12,64) && remote.identify().startsWith(invite.pin) && wifi == context.wifiNetwork()) {
                    "电脑证书不一致或 Wi-Fi 已变化，未发送配对码"
                }
                Base64.encodeToString(checkNotNull(remote.certificate), Base64.NO_WRAP)
            }
            val session = CloudLogin(invite.origin, token, check, cert)
            val conn = session.open(context, URI(invite.origin + "/cloud/v1/projects/pair").toURL())
            // Persist before sending. A lost reply (including process death)
            // must not strand an approved device without its original secret.
            try { session.save(context) } catch (_: Exception) {
                error("安全存储不可用，未提交申请")
            }
            try {
                conn.requestMethod = "POST"
                conn.instanceFollowRedirects = false
                conn.useCaches = false
                conn.connectTimeout = 6000
                conn.readTimeout = 10000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type","application/json")
                val body = JSONObject().put("code", invite.code).put("digest", candidate).toString().toByteArray()
                conn.setFixedLengthStreamingMode(body.size)
                conn.outputStream.use { it.write(body) }
                val status = conn.responseCode
                if (pairingRejected(status)) {
                    session.file(context).delete()
                    when (status) {
                        410 -> error("配对码已失效，请重新生成")
                        429 -> error("申请过于频繁，请稍后重试")
                        else -> error("无法登记，请确认服务器支持新版配对")
                    }
                }
                // A reply, including HTTP 200, never grants access by itself.
                // The next authenticated directory read verifies approval.
                return session
            } catch (_: java.io.IOException) {
                // The server may have received the request. Recover through
                // the authenticated connection check, never resubmit the code.
                return session
            } finally { conn.disconnect() }
        }
    }
}

internal fun cloudKey(row: JSONObject, upload: Boolean): String {
    require(row.optBoolean(if (upload) "canUpload" else "canDownload"))
    return (if (upload) "upload:" else "download:") + row.getString("key")
}
