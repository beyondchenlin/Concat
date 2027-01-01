// SPDX-License-Identifier: AGPL-3.0-or-later
using System.Collections.Concurrent;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Buffers.Binary;

namespace BKCut.Phone;

sealed partial class Service {
    readonly Transfers? transfers;
    readonly SemaphoreSlim streams=new(2);
    readonly SemaphoreSlim metadata=new(4);
    readonly ConcurrentDictionary<string,SemaphoreSlim> lanes=new();
    volatile JsonObject? status;
    readonly object statusGate=new();
    Task? refreshing;
    Task RefreshStatus(){
        lock(statusGate){
            if(bridge==null)return Task.CompletedTask;
            if(refreshing is { IsCompleted:false })return refreshing;
            return refreshing=Task.Run(async ()=>{
                try{status=await bridge.Call("sync.status",new {});}
                catch(IOException){} catch(OperationCanceledException){}
            });
        }
    }
    async Task<object?> Capabilities(Access auth){
        if(!auth.Enabled || bridge==null)return null;
        // Never wait on indexing or a stalled pipe for a v1 heartbeat.
        await Task.WhenAny(RefreshStatus(),Task.Delay(120));
        var s=status;
        if(s==null)return null;
        return new { protocol=2,enabled=true,libraryId=s["libraryId"],cursor=s["cursor"],minRetainedCursor=s["minRetainedCursor"],
            maxWorkBytes=512<<20,maxAlbumPageImageBytes=48<<20,maxPreviewImageBytes=10<<20,maxAlbumPages=100,chunkBytes=Transfers.Chunk,
            features=new[]{"changes","push","previewsBatch","chunkedUpload","rangeBlob","remoteDownload","projects"}};
    }
    static async Task<JsonObject> Body(HttpContext c){
        using var m=new MemoryStream();var buffer=new byte[65536];
        while(true){
            int n=await c.Request.Body.ReadAsync(buffer,c.RequestAborted);
            if(n==0)break;
            if(m.Length+n>7*1024*1024)throw new BridgeError("too_large");
            m.Write(buffer,0,n);
        }
        m.Position=0;
        return JsonNode.Parse(m) as JsonObject ?? throw new BridgeError("invalid");
    }
    void MapSync(WebApplication app){
        if(Devices.Any(d=>d.AllowMaterialSync))_=RefreshStatus();
        app.MapMethods("/v2/{**path}",["GET","POST","PUT","DELETE"],async (HttpContext c,string path)=>{
            if(bridge==null || transfers==null){c.Response.StatusCode=503;return;}
            var id=Principal(c).Id.ToLowerInvariant();
            var ct=c.RequestAborted;
            // Keep lightweight metadata off the two stream slots. Preserve
            // one file transfer per device, with bounded queueing for races.
            var small=path is "sync/changes" or "material/downloads";
            var pool=small ? metadata : streams;
            var lane=lanes.GetOrAdd((small?"meta:":"data:")+id,_=>new(1));
            if(!await lane.WaitAsync(2000,ct)){c.Response.StatusCode=429;return;}
            try {
                if(!await pool.WaitAsync(2000,ct)){c.Response.StatusCode=429;return;}
                try {
                    var result=await Route(c,id,path,bridge,transfers);
                    if(result!=null)await c.Response.WriteAsJsonAsync(result,Bridge.Options,ct);
                }finally{pool.Release();}
            }catch(Exception e) when(!ct.IsCancellationRequested){
                if(c.Response.HasStarted){c.Abort();return;}
                string code=e switch{BridgeError be=>be.Code, IOException=>"busy",OperationCanceledException=>"busy",_=>"invalid"};
                c.Response.StatusCode=code switch{
                    "full_resync_required"=>410,"missing"=>404,"range"=>416,"too_large"=>413,
                    "busy"=>503,"offset" or "referenced"=>409,"storage"=>507,"limit"=>429,_=>400};
                await c.Response.WriteAsJsonAsync(new {code},ct);
            }finally{lane.Release();}
        });
    }
    static async Task<JsonObject?> Route(HttpContext c,string id,string path,IBridge pipe,Transfers transfers){
        var r=c.Request;var ct=c.RequestAborted;
        if(r.Headers.ContentEncoding.ToString() is not ("" or "identity"))throw new BridgeError("invalid");
        switch((r.Method,path)){
        case ("GET","sync/changes"):
            var args=new JsonObject {["deviceId"]=id};
            foreach(var key in new[]{"sinceCursor","toCursor","afterSeq","limit"})if(r.Query.ContainsKey(key)){
                if(!long.TryParse(r.Query[key],out var number)||number<0)throw new BridgeError("invalid");
                args[key]=number;
            }
            if(r.Query.ContainsKey("libraryId"))args["libraryId"]=r.Query["libraryId"].ToString();
            return await pipe.Call("sync.changes",args,ct);
        case ("POST","sync/push"):
            var ops=await Body(c);ops["deviceId"]=id;
            return await pipe.Call("sync.apply",ops,ct);
        case ("POST","sync/uploads"):
            var result=await transfers.Begin(id,await Body(c),ct);
            if(result["uploadId"]!=null)c.Response.StatusCode=201;
            return result;
        case ("POST","sync/previews/batch"):
            var body=await Body(c);
            if(body["sha256"] is not JsonArray hashes || hashes.Count>64 || hashes.Any(v=>!Transfers.Valid(v?.ToString())))throw new BridgeError("invalid");
            c.Response.ContentType="application/octet-stream";
            foreach(var hash in hashes)await Preview(c,pipe,id,hash!.ToString());
            return null;
        case ("POST","material/downloads"):
            var request=await Body(c);
            if(request.Any(x=>x.Key is not ("url" or "origin" or "autoPull")))throw new BridgeError("invalid");
            return await pipe.Call("download.enqueue",new {deviceId=id,url=request["url"],origin=request["origin"],autoPull=request["autoPull"]},ct);
        case ("GET","material/downloads"):
        case ("DELETE","material/downloads"):
            return await pipe.Call(r.Method=="GET"?"download.status":"download.cancel",new {deviceId=id,key=r.Query["key"].ToString()},ct);
        case ("GET","projects"):
            return await pipe.Call("project.list",new {deviceId=id},ct);
        case ("POST","projects/handoff"):
            var project=await Body(c);project["deviceId"]=id;
            return await pipe.Call("project.handoff_commit",project,ct);
        }
        var parts=path.Split('/');
        if(parts is ["sync","blobs",var sha] && r.Method=="GET" && Transfers.Valid(sha)){await Send(c,pipe,id,sha);return null;}
        if(parts is ["sync","uploads",var upload] && r.Method=="PUT" && long.TryParse(r.Query["offset"],out var offset))
            return await transfers.Append(id,upload,offset,r.Headers["X-Chunk-Sha256"].ToString(),r.Body,ct);
        if(parts is ["sync","uploads",var ticket,"commit"] && r.Method=="POST")return await transfers.Commit(id,ticket,ct);
        if(parts is ["projects",var projectId] && r.Method=="GET")return await pipe.Call("project.manifest",new {deviceId=id,projectId},ct);
        throw new BridgeError("missing");
    }
    static async Task Preview(HttpContext c,IBridge pipe,string deviceId,string sha256){
        var ct=c.RequestAborted;
        string? leaseId=null;
        byte[] image=[];
        try {
            var lease=await pipe.Call("sync.lease_acquire",new {deviceId,sha256,preview=true},ct);
            leaseId=lease["leaseId"]!.ToString();
            var length=lease["bytes"]!.GetValue<long>();
            if(length is >0 and <=10485760){
                await using var file=new FileStream(lease["path"]!.ToString(),FileMode.Open,FileAccess.Read,FileShare.Read,65536,true);
                if(file.Length==length){
                    var data=new byte[(int)length];
                    await file.ReadExactlyAsync(data,ct);
                    if(Disk.Hash(data).ToLowerInvariant()==sha256)image=data;
                }
            }
        }catch(IOException) when(!ct.IsCancellationRequested){
            // A missing or unreadable preview is an empty frame, even mid-batch.
        }finally{
            if(leaseId!=null)try{await pipe.Call("sync.lease_release",new {deviceId,leaseId});}catch(IOException){}
        }
        var prefix=new byte[68];
        BinaryPrimitives.WriteUInt32LittleEndian(prefix,(uint)image.Length);
        Encoding.ASCII.GetBytes(sha256,prefix.AsSpan(4));
        await c.Response.Body.WriteAsync(prefix,ct);
        if(image.Length>0)await c.Response.Body.WriteAsync(image,ct);
    }
    static async Task Send(HttpContext c,IBridge pipe,string deviceId,string sha256){
        var ct=c.RequestAborted;
        var lease=await pipe.Call("sync.lease_acquire",new {deviceId,sha256,preview=false},ct);
        var leaseId=lease["leaseId"]!.ToString();
        using var life=CancellationTokenSource.CreateLinkedTokenSource(ct);
        async Task Renew(){
            try{while(true){
                await Task.Delay(TimeSpan.FromSeconds(20),life.Token);
                await pipe.Call("sync.lease_renew",new {deviceId,leaseId},life.Token);
            }}catch(Exception){if(!life.IsCancellationRequested)c.Abort();}
        }
        var renewal=Renew();
        try {
            await using var file=new FileStream(lease["path"]!.ToString(),FileMode.Open,FileAccess.Read,FileShare.Read,65536,true);
            long bytes=file.Length;
            if(bytes!=lease["bytes"]!.GetValue<long>())throw new BridgeError("missing");
            {
                var tag="\""+sha256+"\"";
                c.Response.Headers.ETag=tag;c.Response.Headers.ContentEncoding="identity";c.Response.Headers.AcceptRanges="bytes";
                var range=c.Request.Headers.Range.ToString();
                var match=c.Request.Headers.IfRange.ToString();
                long start=0,end=bytes-1;
                if(range!="" && (match==""||match==tag)){
                    if(!System.Net.Http.Headers.RangeHeaderValue.TryParse(range,out var header)||header.Unit!="bytes"||header.Ranges.Count!=1)throw new BridgeError("range");
                    var r=header.Ranges.Single();
                    start=r.From??Math.Max(0,bytes-r.To!.Value);
                    if(r.From!=null && r.To!=null)end=Math.Min(end,r.To.Value);
                    if(start>end){c.Response.Headers.ContentRange=$"bytes */{bytes}";throw new BridgeError("range");}
                    c.Response.StatusCode=206;c.Response.Headers.ContentRange=$"bytes {start}-{end}/{bytes}";
                }
                file.Position=start;
                c.Response.ContentType="application/octet-stream";c.Response.ContentLength=end-start+1;
            }
            long left=c.Response.ContentLength??bytes;
            var buffer=new byte[65536];
            while(left>0){
                int n=await file.ReadAsync(buffer.AsMemory(0,(int)Math.Min(left,buffer.Length)),ct);
                if(n==0)throw new EndOfStreamException();
                await c.Response.Body.WriteAsync(buffer.AsMemory(0,n),ct);
                left-=n;
            }
        }finally{
            life.Cancel();await renewal;
            try{await pipe.Call("sync.lease_release",new {deviceId,leaseId});}catch(Exception){}
        }
    }
}
