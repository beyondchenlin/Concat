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
    using var inventory=JsonDocument.Parse("""{"models":[{"model":"qwen3-asr","installed":false},{"model":"seaco-paraformer","installed":true},{"model":"other"}]}""");
    Require(LocalAi.MissingModels(inventory.RootElement).SetEquals(["qwen3-asr"]));
    var sample = new Input("captions","seaco-paraformer","",new byte[32044]);
    JsonNode Transcript(Input input,string data) => JsonNode.Parse(LocalAi.Normalize(input,Encoding.UTF8.GetBytes(data)))!;
    var plain=LocalAi.Normalize(sample with {Kind="text"},"""{"text":"早上好。","timestamps":[[10,20]],"internal":"omit"}"""u8.ToArray());
    Require(Encoding.UTF8.GetString(plain)=="""{"text":"早上好。"}""");
    var chinese=Transcript(sample,"""{"text":"测试","segments":[{"text":"测试","start":125,"end":900}]}""");
    Require(chinese["segments"]![0]!["start"]!.GetValue<double>()==.125);
    var english=Transcript(sample with {Model="whisper-large-v3"},"""{"text":"test","chunks":[{"text":"test","timestamp":[0.25,0.6]}]}""");
    Require(english["segments"]![0]!["end"]!.GetValue<double>()==.6);
    var partial=Transcript(sample with {Model="whisper-large-v3"},"""{"text":"one two","chunks":[{"text":"one","timestamp":[0,0.5]}]}""");
    Require(partial["segments"]==null && partial["text"]!.GetValue<string>()=="one two");
    var punctuated=Transcript(sample,"""{"text":"早安，朋友！","segments":[{"text":"早安","start":0,"end":400},{"text":"朋友","start":500,"end":900}]}""");
    Require(punctuated["segments"]![0]!["text"]!.GetValue<string>()=="早安，");
    Require(punctuated["segments"]![1]!["text"]!.GetValue<string>()=="朋友！");
    var estimated=Transcript(sample with {Model="qwen3-asr"},"""{"text":"ok","words":[{"word":"ok","start":0,"end":0.5,"estimated":true}]}""");
    Require(estimated["segments"]==null);
    foreach(var modelId in new[]{"qwen3-asr", LocalAi.Nano}) {
        var sentences=Transcript(sample with {Model=modelId},"""{"text":"你好世界","segments":[{"text":"你好","start":0.1,"end":0.4},{"text":"世界","start":0.5,"end":0.9}]}""");
        Require(sentences["segments"]!.AsArray().Count==2 && sentences["segments"]![0]!["words"]==null);
        Require(sentences["segments"]![1]!["start"]!.GetValue<double>()==.5);
    }
    foreach(var invalid in new[] {
        """{"text":"ok","segments":[{"start":5,"end":1050,"text":"ok"}]}""",
        """{"text":"ok","segments":[{"start":5,"end":500,"text":"other"}]}""",
        """{"text":"ok","segments":[{"start":5,"end":500,"text":"ok","estimated":true}]}""",
        """{"text":"ok","segments":[{"start":0,"end":400,"text":"o"},{"start":300,"end":600,"text":"k"}]}""",
        """{"text":"ok"}"""
    }) {
        var fallback=Transcript(sample,invalid);
        Require(fallback["segments"]==null && fallback["text"]!.GetValue<string>()=="ok");
    }
    var aligned=Transcript(sample with {Model="qwen3-asr"},"""{"text":"你好，世界！","words":[{"word":"你好","start":0.1,"end":0.3},{"word":"世界","start":0.4,"end":0.98}]}""");
    Require(aligned["segments"]![0]!["words"]![0]!["text"]!.GetValue<string>()=="你好，");
    Require(aligned["segments"]![1]!["start"]!.GetValue<double>()==.4);
    var nano=Transcript(sample with {Model=LocalAi.Nano},"""{"text":"测试。","timestamps":[{"token":"测","start_time":0.1,"end_time":0.2},{"token":"试","start_time":0.3,"end_time":0.5},{"token":"。","start_time":0.5,"end_time":0.5}]}""");
    Require(nano["segments"]![0]!["words"]![1]!["text"]!.GetValue<string>()=="试。");
    var characters=Transcript(sample,"""{"text":"测试。","timestamps":[[0,250],[270,900]]}""");
    Require(characters["segments"]![0]!["words"]![1]!["start"]!.GetValue<double>()==.27);
    var mismatch=Transcript(sample,"""{"text":"测试。","timestamps":[[0,250]]}""");
    Require(mismatch["segments"]==null);
    Console.WriteLine("PASS LocalAI timestamp units, punctuation, word timing and text-only fallback");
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
