// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.generation

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.io.*
import java.net.*
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.*

internal fun ByteArray.hex() = joinToString("") { "%02X".format(it.toInt() and 255) }
internal fun ByteArray.sha() = MessageDigest.getInstance("SHA-256").digest(this).hex()
internal fun String.sha() = toByteArray().sha()

internal object Credentials {
    private const val alias = "bkcut.generation.v1"
    @Synchronized private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return store.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes("GCM").setEncryptionPaddings("NoPadding").build())
            generateKey()
        }
    }
    fun wrap(pin: String, token: String): String = Cipher.getInstance("AES/GCM/NoPadding").run {
        init(Cipher.ENCRYPT_MODE, key())
        updateAAD(pin.toByteArray())
        Base64.encodeToString(iv + doFinal(token.toByteArray()), Base64.NO_WRAP)
    }
    fun read(device: JSONObject): String = Cipher.getInstance("AES/GCM/NoPadding").run {
        val bytes = Base64.decode(device.getString("key"), Base64.NO_WRAP)
        init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
        updateAAD(device.getString("pin").toByteArray())
        String(doFinal(bytes, 12, bytes.size - 12))
    }
}

internal class Refusal(val status: Int) : IOException(when (status) {
    403 -> "请在电脑端勾选允许同步素材库"
    401 -> "电脑未授权或已撤销，请重新配对"
    404 -> "未查到原任务，请核对电脑和提交记录"
    409 -> "任务内容冲突，已停止提交"
    410 -> "电脑上的结果已过期或已领取"
    413 -> "内容超过单次上限，请缩短"
    422 -> "输入不支持或电脑模型已移除，请重新测试"
    429 -> "电脑正忙，请稍后重试"
    in 300..399 -> "拒绝跳转到其他地址"
    else -> "服务暂不可用（$status）"
})

internal fun Throwable.reason(): String = when(this) {
    is Refusal, is IllegalStateException, is IllegalArgumentException -> message ?: "请检查任务"
    is SSLException -> if(generateSequence(this as Throwable?) { it.cause }.take(8).any { it is CertificateException })
        "电脑身份已变化或证书无效，请重新核对设备"
    else "无法建立安全连接，请检查电脑是否开启协同、网络和端口"
    is IOException -> "连接中断或文件读写失败，请检查同一局域网、端口、防火墙与存储空间"
    else -> "操作失败，请检查服务、模型与原工程"
}

internal fun endpoint(value: String): String {
    val parts = value.trim().split(':')
    val ip = parts.first().split('.')
    require(parts.size <= 2 && ip.size == 4 && ip.all { it.toIntOrNull() in 0..255 && it.toInt().toString() == it }) {
        "请填写局域网 IPv4 地址和端口"
    }
    require(ip[0]=="10" || ip[0]=="192" && ip[1]=="168" || ip[0]=="172" && ip[1].toInt() in 16..31) {
        "仅支持专用局域网地址"
    }
    val port = parts.getOrNull(1) ?: "17421"
    require(port.toIntOrNull() in 1..65535) { "端口不正确" }
    return parts.first() + ":" + port.toInt()
}

// On first contact the TLS handshake deliberately fails, revealing only the
// certificate. No HTTP request, phone secret or content crosses that socket.
internal class Desktop(address: String, private val pin: String, private val token: String? = null,
                       private val wifi: android.net.Network? = null) {
    private val host = endpoint(address)
    private var observed = ""
    var certificate: ByteArray? = null
        private set
    private val factory = SSLContext.getInstance("TLS").apply {
        init(null, arrayOf<TrustManager>(object : X509TrustManager {
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
            override fun checkClientTrusted(c: Array<X509Certificate>, a: String) = throw CertificateException()
            override fun checkServerTrusted(chain: Array<X509Certificate>, auth: String) {
                val cert = chain.firstOrNull() ?: throw CertificateException()
                cert.checkValidity()
                certificate = cert.encoded
                observed = cert.encoded.sha()
                if (pin != observed) throw CertificateException("Unpaired identity")
            }
        }), null)
    }.socketFactory

    fun syncConnection(url: URL): HttpsURLConnection {
        require(pin.length == 64 && url.protocol == "https" && url.authority == host)
        return (checkNotNull(wifi).openConnection(url, Proxy.NO_PROXY) as HttpsURLConnection).apply {
            sslSocketFactory = factory
            hostnameVerifier = HostnameVerifier { _, session -> session.peerCertificates.first().encoded.sha() == pin }
            instanceFollowRedirects = false
        }
    }

    fun identify(): String {
        check(pin.isEmpty() && token == null)
        try {
            (factory.createSocket() as SSLSocket).use {
                wifi?.bindSocket(it)
                it.soTimeout = 3500
                it.connect(InetSocketAddress(host.substringBefore(':'), host.substringAfter(':').toInt()), 3000)
                it.startHandshake()
            }
        } catch (e: SSLException) { if (observed.isEmpty()) throw e }
        check(observed.isNotEmpty()) { "未读到电脑身份" }
        return observed
    }

    fun call(path: String, verb: String = "GET", body: ByteArray? = null, file: File? = null,
             output: File? = null, manifest: JSONObject? = null, heartbeat: Boolean = false): JSONObject {
        check(pin.length == 64)
        val url = URL("https://$host/v1/$path")
        val c = (wifi?.openConnection(url, Proxy.NO_PROXY) ?: url.openConnection(Proxy.NO_PROXY)) as HttpsURLConnection
        try {
            c.sslSocketFactory = factory
            c.hostnameVerifier = HostnameVerifier { _, session -> session.peerCertificates.first().encoded.sha() == pin }
            c.instanceFollowRedirects = false
            c.useCaches = false
            // A blocking stale probe can delay collectLatest on a newly restored link.
            // Leave uploads, task queries and result downloads on their normal budgets.
            c.connectTimeout = if (heartbeat) 1500 else 4500
            c.readTimeout = if (heartbeat) 2500 else 25000
            c.requestMethod = verb
            c.setRequestProperty("Connection","close")
            token?.let { c.setRequestProperty("Authorization","Bearer $it") }
            if (verb=="POST") {
                c.doOutput = true
                c.setRequestProperty("Content-Type", when {
                    file != null -> "audio/wav"
                    path == "pair" -> "application/json"
                    else -> "text/plain; charset=utf-8"
                })
                c.setFixedLengthStreamingMode(file?.length() ?: body?.size?.toLong() ?: 0L)
                c.outputStream.use { sink ->
                    if (file != null) file.inputStream().use { it.copyTo(sink) } else if(body!=null) sink.write(body)
                }
            }
            if (c.responseCode !in 200..299) throw Refusal(c.responseCode)
            val max = manifest?.getInt("bytes") ?: 262144
            require(max in 1..67108864 && c.contentLengthLong <= max) { "结果超过大小限制" }
            val memory = ByteArrayOutputStream()
            val hash = MessageDigest.getInstance("SHA-256")
            var total = 0
            if (manifest != null) require(c.contentType?.substringBefore(';') == manifest.getString("mime")) { "结果类型不符" }
            (output?.outputStream() ?: memory).use { sink ->
                c.inputStream.use { src ->
                    val buf = ByteArray(32768)
                    while(true) {
                        val n = src.read(buf)
                        if(n<0) break
                        total += n
                        require(total<=max) { "结果超限" }
                        hash.update(buf,0,n)
                        sink.write(buf,0,n)
                    }
                    if(sink is FileOutputStream) sink.fd.sync()
                }
            }
            if (manifest!=null) {
                if(total<max)throw EOFException("结果下载中断")
                require(hash.digest().hex()==manifest.getString("sha256")) { "文件校验失败，已停止接收" }
            }
            return if(memory.size()==0) JSONObject() else JSONObject(memory.toString("UTF-8"))
        } finally { c.disconnect() }
    }
}
