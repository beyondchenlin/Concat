// SPDX-License-Identifier: AGPL-3.0-or-later
package app.bkcut.m0;

import android.app.Instrumentation;
import android.net.nsd.*;
import android.os.Bundle;
import java.io.*;
import java.net.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

/** Separate emulator on AndroidWifi. Advertise an opaque TLS tunnel to the host. */
public final class Relay extends Instrumentation {
    private Bundle options;
    public void onCreate(Bundle args) {
        super.onCreate(args);
        options = args;
        start();
    }

    private static void pipe(Socket in, Socket out) {
        try {
            byte[] buf = new byte[32768];
            int n;
            while ((n=in.getInputStream().read(buf))>0) out.getOutputStream().write(buf,0,n);
        } catch(IOException e) {
            android.util.Log.i("BkCutRelay","pipe: "+e.getClass().getSimpleName());
        } finally {
            try { out.shutdownOutput(); } catch(IOException ignored) {}
        }
    }

    private static void forward(Socket child, int port) {
        try (Socket client=child; Socket server=new Socket()) {
            server.connect(new InetSocketAddress("10.0.2.2",port),5000);
            client.setSoTimeout(430000);
            server.setSoTimeout(430000);
            Thread upload = new Thread(() -> pipe(client,server));
            upload.start();
            pipe(server,client);
            upload.join(5000);
        } catch(IOException | InterruptedException e) {
            android.util.Log.i("BkCutRelay","connect: "+e.getClass().getSimpleName());
        }
    }

    public void onStart() {
        Bundle result=new Bundle();
        NsdManager nsd=getContext().getSystemService(NsdManager.class);
        CountDownLatch joined=new CountDownLatch(1);
        AtomicReference<String> registered=new AtomicReference<>();
        NsdManager.RegistrationListener listener=new NsdManager.RegistrationListener() {
            public void onRegistrationFailed(NsdServiceInfo i,int n){ joined.countDown(); }
            public void onServiceRegistered(NsdServiceInfo i){ registered.set(i.getServiceName()); joined.countDown(); }
            public void onServiceUnregistered(NsdServiceInfo i) {}
            public void onUnregistrationFailed(NsdServiceInfo i,int n) {}
        };
        try (ServerSocket socket = new ServerSocket()) {
            String name=options.getString("service");
            String host=options.getString("host");
            int port=Integer.parseInt(options.getString("port"));
            if(!android.os.Build.HARDWARE.startsWith("ranchu") ||
               !host.startsWith("10.0.2.") || !name.matches("BKCutTest-[0-9a-f]{8}") || port<1024)
                throw new IOException("requires isolated test emulator");
            socket.bind(new InetSocketAddress(host,0));
            socket.setSoTimeout(480000);
            NsdServiceInfo info=new NsdServiceInfo();
            info.setServiceName(name);
            info.setServiceType("_bkcut-gen._tcp");
            info.setPort(socket.getLocalPort());
            info.setAttribute("major","1");
            nsd.registerService(info,NsdManager.PROTOCOL_DNS_SD,listener);
            if(!joined.await(10,TimeUnit.SECONDS) || !name.equals(registered.get()))
                throw new IOException("registration failed");
            result.putString("service",name);
            sendStatus(1,result);
            // One discovery round needs at least two TLS sockets (identify and test).
            int limit = "yes".equals(options.getString("repeat")) ? 100 : 20;
            for(int i=0;i<limit;i++) {
                Socket client=socket.accept();
                if(!client.getInetAddress().getHostAddress().equals(options.getString("peer"))) {
                    client.close();
                    continue;
                }
                new Thread(() -> forward(client,port)).start();
            }
        } catch(Exception e) {
            result.putString("failure",e.toString());
        } finally {
            if(registered.get()!=null) nsd.unregisterService(listener);
            finish(0,result);
        }
    }
}
