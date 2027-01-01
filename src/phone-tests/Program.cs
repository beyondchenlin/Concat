// SPDX-License-Identifier: AGPL-3.0-or-later
using BKCut.Phone;
using System.Text.Json.Nodes;
using System.Net.Http.Json;
using System.Net;
using System.Text;
using System.Text.Json;

static void Require(bool ok) { if(!ok)throw new InvalidOperationException("phone regression"); }
if(args is ["traffic"]){
    var pin=Console.ReadLine()!;
    using var http=new HttpClient(new HttpClientHandler{
        UseProxy=false,AllowAutoRedirect=false,
        ServerCertificateCustomValidationCallback=(_,cert,_,_)=>cert!=null && Disk.Hash(cert.RawData)==pin
    }){BaseAddress=new Uri($"https://127.0.0.1:{Service.Port}"),Timeout=TimeSpan.FromSeconds(10)};
    http.DefaultRequestHeaders.Authorization=new("Bearer",Console.ReadLine());
    await Transport.Check(http,new Fixture(Console.ReadLine()!));
    return;
}
if(args is ["bridge",var rootDir]) {
    using var actual=Bridge.Take(rootDir)!;
    var status=await actual.Call("sync.status",new {});
    Require(status["workCount"]!.GetValue<int>()==2);
    await Task.WhenAll(Enumerable.Range(0,32).Select(_=>actual.Call("sync.status",new {})));
    var digest=Disk.Hash("fixture"u8.ToArray()).ToLowerInvariant();
    var lease=await actual.Call("sync.lease_acquire",new {deviceId="test",sha256=digest});
    var argsLease=new {deviceId="test",leaseId=lease["leaseId"]!.ToString()};
    var slow=actual.Call("test.delay",new {});
    await Task.Delay(100);
    await actual.Call("sync.lease_renew",argsLease);
    Require(!slow.IsCompleted);
    await actual.Call("sync.lease_release",argsLease);
    await slow;
    Console.WriteLine("PASS Windows CurrentUserOnly IPC, 32 concurrent requests and renewal during slow work");
    return;
}
if(args.Length==0){
Environment.SetEnvironmentVariable("BKCUT_BRIDGE_PIPE","BKCut-Workbench-"+new string('a',16));
Environment.SetEnvironmentVariable("BKCUT_BRIDGE_TOKEN",new string('b',64));
using var captured=Bridge.Take("fixture");
Require(captured!=null && Environment.GetEnvironmentVariable("BKCUT_BRIDGE_PIPE")==null && Environment.GetEnvironmentVariable("BKCUT_BRIDGE_TOKEN")==null);
}
var root=Directory.CreateTempSubdirectory("bkcut-phone-").FullName;
try {
    var bearer=Disk.Random();
    var id=Disk.Hash(Encoding.ASCII.GetBytes(bearer));
    Directory.CreateDirectory(Path.Combine(root,"grants"));
    string path=Path.Combine(root,"grants",id+".json");
    Disk.Write(path,JsonSerializer.SerializeToUtf8Bytes(new { Id=id, Name="legacy" }));
    using var live=args is ["e2e",var folder] ? Bridge.Take(folder) : null;
    IBridge pipe=live!=null?live:new Fixture(root);
    var service=new Service(root,new Engines("",root,root),pipe);
    var old=service.Devices.Single();
    Require(!old.AllowMaterialSync);
    await using var app=await service.Start(IPAddress.Loopback);
    using var client=new HttpClient(new HttpClientHandler{
        UseProxy=false,AllowAutoRedirect=false,
        ServerCertificateCustomValidationCallback=(_,cert,_,_)=>cert!=null && Disk.Hash(cert.RawData)==service.Pin
    }){BaseAddress=new Uri($"https://127.0.0.1:{Service.Port}"),Timeout=TimeSpan.FromMilliseconds(2500)};
    Require((await client.GetAsync("/v1/capabilities")).StatusCode==HttpStatusCode.Unauthorized);
    client.DefaultRequestHeaders.Authorization=new("Bearer",bearer);
    var denied=await client.GetAsync("/v2/sync/changes");
    Require(denied.StatusCode==HttpStatusCode.Forbidden && (await denied.Content.ReadAsStringAsync()).Contains("material_sync_disabled"));
    Service.Access Access(){
        var c=new DefaultHttpContext();
        c.Request.Headers.Authorization="Bearer "+bearer;
        return service.TryAuthenticate(c)!;
    }
    service.SetSync(id,true);
    var first=Access();
    if(pipe is Fixture){
        var caps=await client.GetFromJsonAsync<JsonObject>("/v1/capabilities");
        Require(caps?["materialSync"]?["cursor"]?.GetValue<int>()==42);
    }
    Require(first.Enabled && File.ReadAllText(path).Contains("\"allowMaterialSync\":true"));
    if(pipe is Fixture large && Environment.GetEnvironmentVariable("BKCUT_LARGE_TRANSFER")=="1"){
        // Keep the load generator's buffers out of the measured server process.
        using var traffic=System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo(Environment.ProcessPath!,"traffic"){
            UseShellExecute=false,RedirectStandardInput=true,CreateNoWindow=true
        })!;
        await traffic.StandardInput.WriteLineAsync(service.Pin);
        await traffic.StandardInput.WriteLineAsync(bearer);
        await traffic.StandardInput.WriteLineAsync(root);
        traffic.StandardInput.Close();
        int beats=0;
        while(!traffic.HasExited){
            Require((await client.GetAsync("/v1/capabilities")).IsSuccessStatusCode);
            beats++;
            await Task.Delay(500);
        }
        using var server=System.Diagnostics.Process.GetCurrentProcess();
        Console.WriteLine($"Loopback gateway test host peak working set {server.PeakWorkingSet64} bytes, renewals={large.Renewals}, heartbeats={beats}");
        Require(traffic.ExitCode==0 && large.Renewals>=3 && server.PeakWorkingSet64<100L*1024*1024);
    }
    else if(pipe is Fixture fake)await Transport.Check(client,fake);
    else {
        await EndToEnd.Check(client,args[1]);
        if(Environment.GetEnvironmentVariable("BKCUT_LAN_AVD") is string emulator)
            await EndToEnd.Android(service,emulator);
        await EndToEnd.CheckRemote(client,pipe);
    }
    if(pipe is Fixture fixture){
        fixture.Hold=true;
        var pending=client.GetAsync("/v2/sync/changes");
        await fixture.Flowing.Task.WaitAsync(TimeSpan.FromSeconds(2));
        Require((await client.GetAsync("/v1/capabilities")).IsSuccessStatusCode);
        service.SetSync(id,false);
        await fixture.Cancelled.Task.WaitAsync(TimeSpan.FromSeconds(1));
        try{using var interrupted=await pending;Require(!interrupted.IsSuccessStatusCode);}
        catch(HttpRequestException){}
        catch(TaskCanceledException){}
        Console.WriteLine("PASS cancellation of in-flight sync, speech heartbeat still available");
    }else service.SetSync(id,false);
    Require(first.Sync.IsCancellationRequested && !first.Device.IsCancellationRequested);
    await Task.WhenAll(Enumerable.Range(0,12).Select(async _=>Require((await client.GetAsync("/v1/capabilities")).IsSuccessStatusCode)));
    service.SetSync(id,true);
    var second=Access();
    Require(!second.Sync.IsCancellationRequested);
    service.Revoke(old);
    Require(second.Sync.IsCancellationRequested && first.Device.IsCancellationRequested && Access()==null);
    Require((await client.GetAsync("/v1/capabilities")).StatusCode==HttpStatusCode.Unauthorized);
    await app.StopAsync();
    service.Stop();
    Console.WriteLine("PASS legacy grants, 401/403, independent cancellation and concurrent v1 heartbeats");
} finally {Directory.Delete(root,true);}
