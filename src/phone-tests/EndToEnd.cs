// SPDX-License-Identifier: AGPL-3.0-or-later
using System.Net.Http.Json;
using System.Text.Json.Nodes;
using System.Text;
using BKCut.Phone;

static class EndToEnd {
    public static async Task Android(Service service,string emulator) {
        if(!System.Text.RegularExpressions.Regex.IsMatch(emulator,"^emulator-[0-9]{4}$"))
            throw new ArgumentException("Requires a clean isolated emulator");
        var adb=Path.Combine(Environment.GetEnvironmentVariable("ANDROID_HOME")!,"platform-tools","adb.exe");
        using var process=System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo(adb,
            $"-s {emulator} shell am instrument -w -e phase lan com.beyondchenlin.bkcut.synctest.test/app.concat.editor.material.DownloadInstrumentation") {
                UseShellExecute=false,CreateNoWindow=true,RedirectStandardOutput=true
            })!;
        bool passed=false;
        using var timeout=new CancellationTokenSource(TimeSpan.FromSeconds(48));
        while(await process.StandardOutput.ReadLineAsync(timeout.Token) is string line){
            const string prefix="INSTRUMENTATION_STATUS: matchCode=";
            if(line.StartsWith(prefix)){
                var pending=service.Pending;
                if(pending==null || service.Code!=line[prefix.Length..].Trim())throw new Exception("pairing mismatch");
                service.Approve(pending);
                service.SetSync(service.Devices.Single(d=>d.Name!="legacy").Id,true);
            }else if(line=="INSTRUMENTATION_STATUS: grant=disable"){
                service.SetSync(service.Devices.Single(d=>d.Name!="legacy").Id,false);
            }else if(line=="INSTRUMENTATION_STATUS: grant=revoke"){
                service.Revoke(service.Devices.Single(d=>d.Name!="legacy"));
            }else if(line.Contains("passed-lan"))passed=true;
            else Console.WriteLine(line);
        }
        if(!passed)throw new Exception("Android integration failed");
        Console.WriteLine("PASS Android pairing, conflict, Range, 100-page album, FGS, native round trip, 403, v1 heartbeat and 401");
    }
    public static async Task CheckRemote(HttpClient client,IBridge pipe) {
        var gone=await client.GetAsync("/v2/sync/changes?sinceCursor=1&libraryId="+Guid.NewGuid());
        if((int)gone.StatusCode!=410 || !(await gone.Content.ReadAsStringAsync()).Contains("full_resync_required"))
            throw new Exception("library mismatch not rejected");
        const string route="/v2/material/downloads";
        const string url="https://www.xiaohongshu.com/explore/1234567890abcdef";
        foreach(var bad in new object[]{new {url,cookie="invalid"},new {url=url+"?signed=redacted"},
                  new {url="https://media.example.invalid/video.mp4?signature=redacted"}}) {
            if((int)(await client.PostAsJsonAsync(route,bad)).StatusCode!=400)throw new Exception("unsafe download accepted");
        }
        async Task<JsonObject> Page()=> (await client.GetFromJsonAsync<JsonObject>("/v2/sync/changes?sinceCursor=0"))!;
        var page=await Page();
        var existing=page["changes"]!.AsArray().Single(r=>r!["key"]!.ToString()=="DY-1234567890123456789")!;
        var op=new {key="XHS-1234567890abcdef",baseRev=0,media=existing["media"]};
        var result=await client.PostAsJsonAsync("/v2/sync/push",new {libraryId=page["libraryId"],sinceCursor=page["toCursor"],ops=new[]{op}});
        result.EnsureSuccessStatusCode();
        var response=await client.PostAsJsonAsync(route,new {url=url+"?xsec_token=temporary123&xsec_source=pc",autoPull=true});
        var body=await response.Content.ReadAsStringAsync();
        if(!body.Contains("already_downloaded") || body.Contains("temporary123"))throw new Exception("remote dedup");
        var after=await Page();
        if(after.ToString().Contains("temporary123"))throw new Exception("sensitive link leaked");
        Console.WriteLine("PASS 410, remote link validation, XHS dedup and redaction");
        var key=existing["key"]!.ToString();
        var sha=existing["media"]!["pages"]![0]!["sha256"]!.ToString();
        var held=await pipe.Call("sync.lease_acquire",new {deviceId="reader",sha256=sha});
        try {
            var mixed=new object[]{
                new {key,baseRev=existing["changeSeq"],lifecycleRev=existing["lifecycleRev"],trashed=true,
                     @public=new {bytes="1",title="fresh title"}},
                new {key="DY-9988776655443322110",baseRev=0,trashed=true,@public=new {title="edited and moved"}}
            };
            var responseBatch=await client.PostAsJsonAsync("/v2/sync/push",new {libraryId=after["libraryId"],sinceCursor=after["toCursor"],ops=mixed});
            responseBatch.EnsureSuccessStatusCode();
            var receipt=await responseBatch.Content.ReadFromJsonAsync<JsonObject>();
            var refused=receipt!["trashRefused"]!.AsArray();
            if(refused.Count!=1 || refused[0]!["key"]!.ToString()!=key || refused[0]!["reason"]!.ToString()!="referenced")
                throw new Exception("wrong per-material refusal");
            for(int i=0;i<40;i++){
                var rows=await Page();
                if(rows["toCursor"]!.GetValue<long>()>=receipt["cursor"]!.GetValue<long>()){
                    var moved=rows["changes"]!.AsArray().Single(r=>r!["key"]!.ToString()=="DY-9988776655443322110")!;
                    if(!moved["trashed"]!.GetValue<bool>())throw new Exception("lost simultaneous edit and trash");
                    Console.WriteLine("PASS leased original retained, unrelated edit and trash committed");
                    return;
                }
                await Task.Delay(50);
            }
            throw new Exception("missing mixed batch");
        } finally {
            await pipe.Call("sync.lease_release",new {deviceId="reader",leaseId=held["leaseId"]!.ToString()});
        }
    }
    public static async Task Check(HttpClient client,string data) {
        string Hash(byte[] bytes)=>Disk.Hash(bytes).ToLowerInvariant();
        async Task<JsonObject> Json(HttpResponseMessage response){
            var text=await response.Content.ReadAsStringAsync();
            if(!response.IsSuccessStatusCode)throw new Exception(response.StatusCode+" "+text);
            return JsonNode.Parse(text)!.AsObject();
        }
        var file=Path.Combine(data,"fixture.mp4");
        var bytes=await File.ReadAllBytesAsync(file);
        var sha=Hash(bytes);
        JsonObject? page=null;
        for(int i=0;i<40 && page==null;i++){
            using var reply=await client.GetAsync("/v2/sync/changes?sinceCursor=0");
            if((int)reply.StatusCode==503){await Task.Delay(50);continue;}
            page=await Json(reply);
        }
        if(page==null)throw new Exception("initial snapshot");
        if(page.ToString().Contains("sig=private")||page.ToString().Contains("noMedia"))throw new Exception("leak");
        var row=page["changes"]![0]!;
        string route="/v2/sync/uploads";
        var ticket=await Json(await client.PostAsJsonAsync(route,new {sha256=sha,bytes=bytes.Length,ext="mp4",role="video"}));
        route+="/"+ticket["uploadId"];
        using var chunk=new ByteArrayContent(bytes);
        chunk.Headers.Add("X-Chunk-Sha256",sha);
        await Json(await client.PutAsync(route+"?offset=0",chunk));
        await Json(await client.PostAsync(route+"/commit",null));
        var op=new {key=row["key"]!.ToString(),baseRev=row["changeSeq"]!.GetValue<long>(),baseDraftSha=Hash(Encoding.UTF8.GetBytes("base")),studyDraft="phone draft",
            media=new {kind="video",pages=new[]{new{index=0,sha256=sha,bytes=bytes.Length,ext="mp4",isVideo=true}}}};
        var result=await Json(await client.PostAsJsonAsync("/v2/sync/push",new {libraryId=page["libraryId"]!.ToString(),sinceCursor=page["toCursor"]!.GetValue<long>(),ops=new[]{op}}));
        for(int i=0;i<50;i++){
            await Task.Delay(50);
            var changes=await Json(await client.GetAsync("/v2/sync/changes?sinceCursor=0"));
            if(changes["cursor"]==null && changes["toCursor"]!.GetValue<long>()<result["cursor"]!.GetValue<long>())continue;
            if(changes["changes"]![0]!["review"]!.ToString()!="conflict")throw new Exception("draft conflict lost");
            if(Hash(await client.GetByteArrayAsync("/v2/sync/blobs/"+sha))!=sha)throw new Exception("wrong media");
            Console.WriteLine("PASS TLS to pipe to Slint, uncommitted draft, upload, pull and leased readback");
            return;
        }
        throw new Exception("stale snapshot");
    }
}
