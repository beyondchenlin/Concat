// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import app.concat.editor.generation.*
import java.io.*
import java.net.*
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.*
import org.json.JSONArray
import org.json.JSONObject

internal const val CHUNK=4194304
internal const val WORK=536870912L
internal val hashPattern=Regex("[a-f0-9]{64}")
internal fun InputStream.copyExact(out:OutputStream?,bytes:Long):String {
    require(bytes in 0..WORK)
    val hash=MessageDigest.getInstance("SHA-256")
    val buf=ByteArray(65536)
    var remaining=bytes
    while(remaining>0) {
        val n=read(buf,0,minOf(buf.size.toLong(),remaining).toInt())
        if(n<0)throw EOFException()
        hash.update(buf,0,n)
        out?.write(buf,0,n)
        remaining-=n
    }
    return hash.digest().hex().lowercase()
}
internal fun File.syncHash()=inputStream().use {it.copyExact(null,length())}
internal fun Context.wifiNetwork()=getSystemService(ConnectivityManager::class.java).let {cm->
    cm.activeNetwork?.takeIf{cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)==true}
}
internal class MaterialSyncClient(val g:Generation,val device:JSONObject) {
    val pin=device.getString("pin")
    private val host=endpoint(device.getString("host"))
    private val token=Credentials.read(device)
    @Volatile private var connection:HttpsURLConnection?=null
    @Volatile private var stopped=false
    fun stop(){stopped=true;connection?.disconnect()}
    private val tls=SSLContext.getInstance("TLS").apply {
        init(null,arrayOf<TrustManager>(object:X509TrustManager{
            override fun getAcceptedIssuers()=emptyArray<X509Certificate>()
            override fun checkClientTrusted(c:Array<X509Certificate>,a:String)=throw CertificateException()
            override fun checkServerTrusted(c:Array<X509Certificate>,a:String){
                val cert=c.firstOrNull()?:throw CertificateException()
                cert.checkValidity()
                if(cert.encoded.sha()!=pin)throw CertificateException()
            }
        }),null)
    }.socketFactory
    // Android's HTTP pool belongs to the Network instance. Reuse the verifier as well:
    // a different identity for either forces a new TLS connection for every page/chunk.
    private val network=g.app.wifiNetwork()
    private val verifier=HostnameVerifier {_,session->session.peerCertificates.first().encoded.sha()==pin}
    private fun <T> request(path:String,method:String="GET",write:(HttpsURLConnection)->Unit={},read:(HttpsURLConnection,InputStream)->T):T{
        val current=g.device(pin)
        check(!stopped && current!=null && current.enabledDevice() && current.str("account")==device.str("account"))
        val net=network?.takeIf{it==g.app.wifiNetwork()}?:throw IOException("等待局域网 Wi-Fi")
        val c=net.openConnection(URL("https://$host/v2/$path"),Proxy.NO_PROXY) as HttpsURLConnection
        connection=c
        val timeout=if(method=="PUT")timeouts.schedule({c.disconnect()},30,java.util.concurrent.TimeUnit.SECONDS)else null
        try{
            c.sslSocketFactory=tls
            c.hostnameVerifier=verifier
            c.connectTimeout=10000
            c.readTimeout=if(path.endsWith("/commit") || path=="sync/push" || path.startsWith("projects/"))190000 else 30000
            c.instanceFollowRedirects=false
            c.useCaches=false
            c.requestMethod=method
            c.setRequestProperty("Authorization","Bearer $token")
            c.setRequestProperty("Accept-Encoding","identity")
            c.setRequestProperty("Connection","keep-alive")
            check(!stopped)
            write(c)
            val code=c.responseCode
            if(code !in 200..299){
                if(code==401)g.revoked(pin,device.str("account"))
                if (code == 400 && path.startsWith("projects/")) {
                    val reason = runCatching {
                        c.errorStream?.use { readJson(it, 1024).optString("code") }
                    }.getOrNull()
                    if (reason == "unsupported_font") {
                        throw DesktopFontUnavailable("电脑端无法识别工程字体，请更新电脑端或检查工程中引用过的自定义字体。")
                    }
                }
                throw Refusal(code)
            }
            require(c.contentEncoding in listOf(null,"identity"))
            return c.inputStream.use {read(c,it)}
        }catch(e:Exception){c.disconnect();throw e}
        finally{timeout?.cancel(false);connection=null}
    }
    private fun readJson(input: InputStream, limit: Int = 8 * 1024 * 1024): JSONObject {
        val out=ByteArrayOutputStream()
        val buf=ByteArray(minOf(65536, limit))
        while(true){
            val n=input.read(buf)
            if(n<0)break
            require(out.size()+n<=limit)
            out.write(buf,0,n)
        }
        return JSONObject(out.toString("UTF-8"))
    }
    private fun body(c:HttpsURLConnection,obj:JSONObject){
        val bytes=obj.toString().toByteArray()
        require(bytes.size<=7*1024*1024)
        c.setRequestProperty("Content-Type","application/json")
        c.doOutput=true
        c.setFixedLengthStreamingMode(bytes.size.toLong())
        c.outputStream.use{it.write(bytes)}
    }
    fun call(path:String,obj:JSONObject?=null)=request(path,if(obj==null)"GET" else "POST",{if(obj!=null)body(it,obj)}){_,input->readJson(input)}
    fun upload(file:File,info:JSONObject){
        val total=file.length()
        require(total==info.getLong("bytes") && total in 1..WORK)
        val ticket=call("sync/uploads",info)
        if(ticket.optBoolean("exists"))return
        val id=ticket.getString("uploadId")
        require(id.matches(Regex("[a-f0-9]{32}")) && ticket.getInt("chunkSize")==CHUNK)
        var pos=ticket.getLong("offset")
        require(pos in 0..total)
        file.inputStream().use {source->
            while(pos<total){
                val size=minOf(CHUNK.toLong(),total-pos)
                source.channel.position(pos)
                val digest=source.copyExact(null,size)
                val ack=request("sync/uploads/$id?offset=$pos","PUT",{c->
                    c.doOutput=true
                    c.setFixedLengthStreamingMode(size)
                    c.setRequestProperty("X-Chunk-Sha256",digest)
                    source.channel.position(pos)
                    c.outputStream.use{require(source.copyExact(it,size)==digest)}
                }){_,input->readJson(input)}
                pos+=size
                require(ack.getLong("offset")==pos)
            }
        }
        check(call("sync/uploads/$id/commit",JSONObject()).getString("sha256")==info.getString("sha256"))
    }
    fun receive(dir:File,info:JSONObject):File{
        val sha=info.getString("sha256")
        val bytes=info.getLong("bytes")
        require(hashPattern.matches(sha) && bytes in 1..WORK)
        val file=File(dir,"$sha.part")
        if(file.length()>bytes)check(file.delete())
        val offset=file.length()
        if(offset<bytes){
            check(dir.usableSpace>=bytes-offset+WORK)
            request("sync/blobs/$sha",write={c->
                if(offset>0){c.setRequestProperty("Range","bytes=$offset-");c.setRequestProperty("If-Range","\"$sha\"")}
            }){c,input->
                val resume=c.responseCode==206
                require(c.getHeaderField("ETag")=="\"$sha\"")
                val size=if(resume)bytes-offset else bytes
                if(resume)require(c.getHeaderField("Content-Range")=="bytes $offset-${bytes-1}/$bytes")
                require(c.getHeaderField("Content-Length")?.toLong()==size)
                FileOutputStream(file,resume).use{out->input.copyExact(out,size);out.fd.sync()}
            }
        }
        if(file.length()!=bytes||file.syncHash()!=sha){file.delete();error("原片校验失败")}
        return file
    }
    companion object {
        private val timeouts=java.util.concurrent.ScheduledThreadPoolExecutor(1).apply{removeOnCancelPolicy=true}
    }
    fun previews(hashes:List<String>,save:(String,InputStream,Long)->Unit){
        require(hashes.size in 1..64 && hashes.all{hashPattern.matches(it)})
        request("sync/previews/batch","POST",{body(it,JSONObject().put("sha256",JSONArray(hashes)))}){_,input->
            readPreviewFrames(input,hashes,save)
        }
    }
}
internal fun readPreviewFrames(input:InputStream,hashes:List<String>,save:(String,InputStream,Long)->Unit){
    val data=DataInputStream(input)
    for(expected in hashes){
        val size=Integer.reverseBytes(data.readInt()).toLong()
        require(size in 0..10485760)
        val hash=ByteArray(64)
        data.readFully(hash)
        require(hash.decodeToString()==expected)
        if(size>0)save(expected,data,size)
    }
    require(input.read()==-1)
}
