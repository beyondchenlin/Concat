// SPDX-License-Identifier: AGPL-3.0-or-later
package app.bkcut.m0;

import android.app.Instrumentation;
import android.content.Intent;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.net.nsd.*;
import org.json.*;
import javax.net.ssl.*;
import java.io.*;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

/** Emulated device only. A private, ephemeral invitation is supplied by the host. */
public final class M0 extends Instrumentation {
    private static final String PKG = "com.beyondchenlin.bkcut.synctest";
    private SSLSocketFactory sockets;
    private String base, token;
    private Object engine;
    private final Bundle report = new Bundle();

    public void onCreate(Bundle args) { super.onCreate(args); start(); }

    private static void check(boolean ok, String detail) throws IOException {
        if (!ok) throw new IOException(detail);
    }

    private byte[] post(String path, byte[] body, int expected) throws Exception {
        HttpsURLConnection c = (HttpsURLConnection)new URL(base + path).openConnection();
        c.setSSLSocketFactory(sockets);
        c.setInstanceFollowRedirects(false);
        c.setRequestProperty("Connection","close");
        c.setConnectTimeout(5000);
        c.setReadTimeout(420000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/octet-stream");
        c.setFixedLengthStreamingMode(body.length);
        if (token != null) c.setRequestProperty("Authorization", "Bearer " + token);
        try {
            try (OutputStream out = c.getOutputStream()) { out.write(body); }
            check(c.getResponseCode() == expected, path + " HTTP " + c.getResponseCode());
            if (expected != 200) return new byte[0];
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) {
                    check(bytes.size()+n <= 8388608, "response too large");
                    bytes.write(buf,0,n);
                }
                return bytes.toByteArray();
            }
        } finally { c.disconnect(); }
    }

    private void discover(String name, boolean relay) throws Exception {
        NsdManager nsd = getTargetContext().getSystemService(NsdManager.class);
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<String> state = new AtomicReference<>("timeout");
        NsdManager.DiscoveryListener listener = new NsdManager.DiscoveryListener() {
            public void onDiscoveryStarted(String s) {}
            public void onDiscoveryStopped(String s) {}
            public void onServiceLost(NsdServiceInfo i) {}
            public void onServiceFound(NsdServiceInfo i) {
                if (!name.equals(i.getServiceName())) return;
                nsd.resolveService(i,new NsdManager.ResolveListener(){
                    public void onResolveFailed(NsdServiceInfo service,int n) {
                        state.set("resolve:"+n); done.countDown();
                    }
                    public void onServiceResolved(NsdServiceInfo service) {
                        for(java.net.InetAddress ip:service.getHostAddresses()) {
                            if(ip instanceof java.net.Inet4Address && ip.getHostAddress().startsWith("10.0.2.")) {
                                base="https://"+ip.getHostAddress()+":"+service.getPort();
                                state.set("resolved");
                                break;
                            }
                        }
                        done.countDown();
                    }
                });
            }
            public void onStartDiscoveryFailed(String s, int n) { state.set("failed:"+n); done.countDown(); }
            public void onStopDiscoveryFailed(String s, int n) {}
        };
        long started = android.os.SystemClock.elapsedRealtime();
        nsd.discoverServices("_bkcut-gen._tcp", NsdManager.PROTOCOL_DNS_SD,listener);
        done.await(5,TimeUnit.SECONDS);
        report.putLong("nsdMs",android.os.SystemClock.elapsedRealtime()-started);
        try { nsd.stopServiceDiscovery(listener); } catch (IllegalArgumentException ignored) {}
        report.putString("nsd",state.get());
        if(relay) check("resolved".equals(state.get()),"relay discovery failed");
    }

    private JSONObject call(String method,Object... fields) throws Exception {
        JSONObject request = new JSONObject().put("method",method);
        for (int i=0;i<fields.length;i+=2) request.put((String)fields[i],fields[i+1]);
        JSONObject reply = new JSONObject((String)engine.getClass().getMethod("call",String.class)
            .invoke(engine,request.toString()));
        check(!reply.has("error"),method+" "+reply.optJSONObject("error"));
        return reply.optJSONObject("result");
    }

    private String insert(String project,File file) throws Exception {
        String id = call("media.import","path",project,"file",file.getAbsolutePath()).getString("createdId");
        JSONObject command = new JSONObject().put("op","addClipsInSequence")
            .put("mediaIds",new JSONArray().put(id)).put("start",0.0);
        return call("edit.apply","path",project,"command",command).getString("createdId");
    }

    private void exercise() throws Exception {
        check(PKG.equals(getTargetContext().getPackageName()),"unexpected package");
        File files = getTargetContext().getFilesDir();
        File invitation = new File(files,"m0.json");
        JSONObject config = new JSONObject(new String(Files.readAllBytes(invitation.toPath()),StandardCharsets.UTF_8));
        Files.delete(invitation.toPath());
        base = "https://10.0.2.2:" + config.getInt("port");
        KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
        store.load(null);
        store.setCertificateEntry("test",CertificateFactory.getInstance("X.509").generateCertificate(
            new ByteArrayInputStream(config.getString("cert").getBytes(StandardCharsets.US_ASCII))));
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(store);
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(null,trust.getTrustManagers(),null);
        sockets = ssl.getSocketFactory();
        Object app = startActivitySync(new Intent().setClassName(PKG,"app.concat.editor.MainActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)).getApplication();
        Object profile = app.getClass().getMethod("getProfileTransfers").invoke(app);
        for (int i=0;i<200 && !(Boolean)profile.getClass().getMethod("hasStarted").invoke(profile);i++)
            Thread.sleep(100);
        Object api = app.getClass().getMethod("getApi").invoke(app);
        engine = api.getClass().getMethod("getEngine").invoke(api);
        discover(config.getString("name"),config.getBoolean("relay"));
        byte[] invite = config.getString("invite").getBytes(StandardCharsets.US_ASCII);
        byte[] empty = new byte[0];
        post("/caps",empty,401);
        post("/pair",new byte[]{0},403);
        token = new String(post("/pair",invite,200),StandardCharsets.US_ASCII);
        post("/pair",invite,403);
        String accepted = token;
        token = "invalid";
        post("/caps",empty,401);
        token = accepted;
        report.putString("pair","TLS, missing and invalid token blocked, bad and replayed invitation blocked");
        JSONObject caps = new JSONObject(new String(post("/caps",empty,200),StandardCharsets.UTF_8));
        check(caps.getBoolean("speech"),"no speech");
        String name = "M0-"+System.currentTimeMillis();
        String project = call("project.create","location",app.getClass().getMethod("getProjectsDir")
            .invoke(app).toString(),"name",name).getString("createdPath");
        File dir = (File)app.getClass().getMethod("getMediaDir").invoke(app);
        File wav = new File(dir,name+".wav");
        byte[] phrase = "清晨六点，第一班列车穿过山谷。".getBytes(StandardCharsets.UTF_8);
        byte[] audio = post("/speech",phrase,200);
        if (config.getBoolean("withdraw")) {
            JSONObject refreshed = new JSONObject(new String(post("/caps",empty,200),StandardCharsets.UTF_8));
            check(!refreshed.getBoolean("speech"),"missing model advertised");
            post("/speech",phrase,409);
            report.putBoolean("withdrawalVerified",true);
        }
        Files.write(wav.toPath(),audio);
        MediaPlayer player = new MediaPlayer();
        try {
            player.setDataSource(wav.getAbsolutePath());
            player.prepare();
            report.putInt("auditionMs",player.getDuration());
            CountDownLatch completed = new CountDownLatch(1);
            player.setOnCompletionListener(p -> completed.countDown());
            player.start();
            report.putBoolean("auditionComplete",completed.await(20,TimeUnit.SECONDS));
        } finally { player.release(); }
        check(clips(call("project.get","path",project)).length()==0,"audition edited project");
        String clip = insert(project,wav);
        // Test window only: canonical 24 kHz mono PCM16 WAV. Omit both ends.
        byte[] window = trim(audio,2400);
        JSONObject asr = new JSONObject(new String(post("/transcribe",window,200),StandardCharsets.UTF_8));
        JSONArray segments = asr.getJSONArray("segments");
        check(segments.length()>0,"no speech detected");
        for(int i=0;i<segments.length();i++) {
            JSONObject seg = segments.getJSONObject(i);
            for(String field:new String[]{"start","end"})
                seg.put(field,seg.getDouble(field)+0.1);
        }
        call("captions.place","path",project,"clipId",clip,"segments",segments,
            "placement","bottom","size","medium","style","concat.classic","autoLayout",false);
        report.putInt("segments",segments.length());
        if(caps.getBoolean("image")) {
            File png = new File(dir,name+".png");
            byte[] img = post("/image",config.getString("prompt").getBytes(StandardCharsets.UTF_8),200);
            android.graphics.Bitmap picture = android.graphics.BitmapFactory.decodeByteArray(img,0,img.length);
            check(picture!=null && picture.getWidth()==768 && picture.getHeight()==512,"invalid image");
            picture.recycle();
            Files.write(png.toPath(),img);
            insert(project,png);
        }
        call("project.save","path",project);
        call("project.close","path",project,"save",false);
        post("/finish",empty,200);
        JSONArray items = clips(call("project.open","path",project));
        int sounds=0,pictures=0,subtitles=0;
        for(int i=0;i<items.length();i++) {
            JSONObject c=items.getJSONObject(i);
            switch(c.getString("kind")) {
                case "audio":
                    check(Math.abs(c.getDouble("duration")-report.getInt("auditionMs")/1000.0)<0.05,
                        "audio duration changed");
                    sounds++;
                    break;
                case "image": pictures++;break;
                case "text":
                    check(c.optBoolean("caption"),"expected a caption");
                    report.putString("captionSpan",c.getDouble("start")+"+"+c.getDouble("duration"));
                    subtitles++;
                    break;
            }
        }
        report.putString("reopened","audio="+sounds+" image="+pictures+" text="+subtitles);
        check(sounds==1 && pictures==(caps.getBoolean("image")?1:0) && subtitles>0,"reopen mismatch");
        check(report.getBoolean("auditionComplete"),"preview not complete");
        report.putString("project",name);
        call("project.close","path",project,"save",false);
    }

    private JSONArray clips(JSONObject view) throws Exception {
        return view.getJSONObject("project").getJSONArray("timelines").getJSONObject(0).getJSONArray("clips");
    }

    private byte[] trim(byte[] input,int frames) throws Exception {
        java.nio.ByteBuffer src = java.nio.ByteBuffer.wrap(input).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        check(src.getInt(24)==24000 && src.getShort(22)==1 && src.getShort(34)==16 &&
            src.getInt(40)==input.length-44,"unexpected test WAV");
        int length = input.length-44-frames*4;
        check(length>0,"empty window");
        byte[] out=java.util.Arrays.copyOf(input,44+length);
        System.arraycopy(input,44+frames*2,out,44,length);
        java.nio.ByteBuffer.wrap(out).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(4,36+length).putInt(40,length);
        return out;
    }

    public void onStart() {
        try { exercise(); report.putString("probe","PASS"); finish(-1,report); }
        catch(Throwable error) {
            report.putString("failure",android.util.Log.getStackTraceString(error)); finish(0,report);
        }
    }
}
