// SPDX-License-Identifier: AGPL-3.0-or-later
using System.Net;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Text.Json;
using Microsoft.AspNetCore.Server.Kestrel.Core;
using Microsoft.AspNetCore.Server.Kestrel.Core.Features;

namespace BKCut.Phone;

record Invitation(Device Device, string Nonce, DateTime Expires);
record Pair(string Name, string Digest);

sealed partial class Service {
    sealed class Lifetime {
        public readonly CancellationTokenSource Device=new();
        public CancellationTokenSource Sync=new();
    }
    internal record Access(string Id,bool Enabled,CancellationToken Device,CancellationToken Sync);
    readonly Dictionary<string,Lifetime> sessions=new();
    readonly object grantIo=new();
    internal event Action<string>? SyncClosed;

    readonly object gate = new();
    readonly X509Certificate2 cert;
    readonly string grants;
    readonly HashSet<string> retryRevoke = new();
    readonly Engines engines;
    readonly Jobs jobs;
    readonly List<Device> devices;
    readonly HashSet<string> consumed = new();
    Invitation? invite;
    DateTime next;
    bool accepting;
    public const int Port=17421;
    public string Pin { get; }
    public ushort ListenPort => engines.Center==null ? (ushort)Port : LocalAi.Port;
    public string Name => $"{(engines.Center==null ? "BK CUT" : "LocalAI")} {Environment.MachineName} {Pin[..6]}";
    public Device[] Devices { get { lock(gate) return devices.ToArray(); } }
    public string? Code {
        get {
            lock(gate) {
                if (invite == null || DateTime.UtcNow>=invite.Expires) return null;
                return Disk.Hash(Encoding.ASCII.GetBytes(Pin+invite.Device.Id+invite.Nonce))[..16];
            }
        }
    }
    public string? Pending { get { lock(gate) return Code is string c ? $"{invite!.Device.Name}    {c}" : null; } }

    readonly IBridge? bridge;
    public Service(string root,Engines engines,IBridge? bridge=null) {
        this.bridge=bridge;
        if(bridge!=null) {
            transfers=new Transfers(bridge);
            SyncClosed+=id=>_ = Task.Run(()=>transfers.Clear(id.ToLowerInvariant()));
        }
        if(bridge!=null)SyncClosed+=id=>_ = Task.Run(async ()=>{
            try {await bridge.Call("sync.close",new {deviceId=id.ToLowerInvariant()});} catch(Exception) { /* EOF also releases leases. */ }
        });
        this.engines=engines;
        grants=Path.Combine(root,"grants");
        // A per-device file can be unlinked without rewriting a shared list
        // when the volume is full. Publish migration as a single directory.
        string legacy=Path.Combine(root,"devices.json");
        if(!Directory.Exists(grants)) {
            var old=File.Exists(legacy) ? JsonSerializer.Deserialize<List<Device>>(File.ReadAllBytes(legacy))! : [];
            var stage=Directory.CreateDirectory(Path.Combine(root,"grants-"+Guid.NewGuid()));
            foreach(var d in old) Disk.Write(Grant(stage.FullName,d.Id),JsonSerializer.SerializeToUtf8Bytes(d));
            Directory.Move(stage.FullName,grants);
        }
        if(File.Exists(legacy)) File.Delete(legacy);
        devices=Directory.GetFiles(grants,"*.json").Where(path=>!File.Exists(path+".revoked")).Select(path=>{
            var d=JsonSerializer.Deserialize<Device>(File.ReadAllBytes(path))!;
            if(path!=Grant(grants,d.Id)) throw new InvalidDataException();
            return File.Exists(path+".nosync") ? d with {AllowMaterialSync=false} : d;
        }).ToList();
        foreach(var d in devices)sessions.Add(d.Id,new());
        string key=Path.Combine(root,"identity");
        if(!File.Exists(key)) {
            using var rsa=RSA.Create(3072);
            var req=new CertificateRequest("CN=BK CUT Phone",rsa,HashAlgorithmName.SHA256,RSASignaturePadding.Pkcs1);
            req.CertificateExtensions.Add(new X509BasicConstraintsExtension(false,false,0,true));
            req.CertificateExtensions.Add(new X509EnhancedKeyUsageExtension(new OidCollection { new Oid("1.3.6.1.5.5.7.3.1") },false));
            using var identity=req.CreateSelfSigned(DateTimeOffset.UtcNow.AddDays(-1),DateTimeOffset.UtcNow.AddYears(5));
            Disk.Write(key,ProtectedData.Protect(identity.Export(X509ContentType.Pfx),null,DataProtectionScope.CurrentUser));
        }
        cert=new X509Certificate2(ProtectedData.Unprotect(File.ReadAllBytes(key),null,DataProtectionScope.CurrentUser),
            (string?)null,X509KeyStorageFlags.UserKeySet);
        Pin=Disk.Hash(cert.RawData);
        jobs=new Jobs(Path.Combine(root,"jobs"),engines);
    }
    static string Grant(string root,string id) {
        if(id.Length!=64 || !id.All(char.IsAsciiHexDigit))throw new InvalidDataException();
        return Path.Combine(root,id+".json");
    }
    public bool Blocked { get {lock(gate) return retryRevoke.Count!=0;} }
    public void RetryRevocations() {
        lock(grantIo) {
            string[] blocked;
            lock(gate) blocked=retryRevoke.ToArray();
            foreach(var id in blocked) {
                string path=Grant(grants,id);
                try { File.Delete(path); }
                catch(Exception e) when(e is IOException or UnauthorizedAccessException) {
                    Disk.Write(path+".revoked",[1]);
                }
                lock(gate) retryRevoke.Remove(id);
            }
        }
    }
    public void Approve(string? displayed) {
        lock(grantIo) {
            Device device;
            lock(gate) {
                if(!accepting || displayed==null || displayed!=Pending || devices.Count>=32)return;
                device=invite!.Device;
                invite=null;
            }
            Disk.Write(Grant(grants,device.Id),JsonSerializer.SerializeToUtf8Bytes(device));
            lock(gate) { devices.Add(device);sessions.Add(device.Id,new()); }
        }
    }
    public void Reject() { lock(gate) invite=null; }
    public void SetSync(string id,bool enabled) {
        lock(grantIo) {
            Device updated;
            CancellationTokenSource? stop=null;
            lock(gate) {
                var old=devices.Find(d=>d.Id==id);
                if(old==null || old.AllowMaterialSync==enabled)return;
                updated=old with {AllowMaterialSync=enabled};
                if(!enabled) {
                    devices[devices.FindIndex(d=>d.Id==id)]=updated;
                    stop=sessions[id].Sync;
                }
            }
            if(stop!=null){stop.Cancel();SyncClosed?.Invoke(id);}
            try { Disk.Write(Grant(grants,id),JsonSerializer.SerializeToUtf8Bytes(updated)); }
            catch when(!enabled) {
                // Never restore a denied grant on restart after a failed persistence attempt.
                Disk.Write(Grant(grants,id)+".nosync",[1]);
                throw;
            }
            if(enabled) File.Delete(Grant(grants,id)+".nosync");
            if(enabled)lock(gate) {
                sessions[id].Sync.Dispose();
                sessions[id].Sync=new();
                devices[devices.FindIndex(d=>d.Id==id)]=updated;
            }
        }
        if(enabled)_=RefreshStatus();
    }
    public void Revoke(Device device) {
        lock(grantIo) {
            Lifetime lifetime;
            lock(gate) {
                if(devices.RemoveAll(d=>d.Id==device.Id)==0)return;
                lifetime=sessions[device.Id];sessions.Remove(device.Id);
                retryRevoke.Add(device.Id);
            }
            lifetime.Device.Cancel();lifetime.Sync.Cancel();
            try { RetryRevocations(); }
            catch { lock(gate){accepting=false;invite=null;} throw; }
            finally { jobs.Stop(device.Id); SyncClosed?.Invoke(device.Id); }
        }
    }
    IResult RequestPair(Pair p) {
        if(p.Digest is not {Length:64} || !p.Digest.All(char.IsAsciiHexDigit)
            || p.Name is not {Length:>0 and <=32} || p.Name.Any(c=>!(char.IsLetterOrDigit(c) || " _-.".Contains(c)))
            || File.Exists(Grant(grants,p.Digest)+".revoked")) return Results.BadRequest();
        var nonce=Disk.Random();
        lock(gate) {
            if(!accepting || next>DateTime.UtcNow || Code!=null)return Results.StatusCode(429);
            next=DateTime.UtcNow.AddSeconds(3);
            if(devices.Any(d=>d.Id==p.Digest) || retryRevoke.Contains(p.Digest) || !consumed.Add(p.Digest))return Results.BadRequest();
            invite=new Invitation(new Device(p.Digest,p.Name),nonce,DateTime.UtcNow.AddMinutes(2));
            return Results.Json(new {invite.Nonce});
        }
    }
    internal Access? TryAuthenticate(HttpContext c) {
        var bearer=c.Request.Headers.Authorization.ToString();
        if(!bearer.StartsWith("Bearer ",StringComparison.Ordinal) || bearer.Length!=71)return null;
        var id=Disk.Hash(Encoding.ASCII.GetBytes(bearer[7..]));
        lock(gate) {
            if(!accepting || !sessions.TryGetValue(id,out var lifetime))return null;
            return new(id,devices.First(d=>d.Id==id).AllowMaterialSync,lifetime.Device.Token,lifetime.Sync.Token);
        }
    }
    static Access Principal(HttpContext ctx)=>(Access)ctx.Items[typeof(Access)]!;
    static IResult Auth(HttpContext c,Func<string,IResult> action) {
        var auth=Principal(c);
        return auth.Device.IsCancellationRequested ? Results.Unauthorized() : action(auth.Id);
    }
    internal async Task Authorize(HttpContext ctx,RequestDelegate next) {
        var path=ctx.Request.Path;
        if(path=="/v1/pair" || path=="/v1/info") {await next(ctx);return;}
        var auth=TryAuthenticate(ctx);
        if(auth==null){ctx.Response.StatusCode=401;return;}
        var sync=path.StartsWithSegments("/v2");
        if(sync && !auth.Enabled){
            ctx.Response.StatusCode=403;
            await ctx.Response.WriteAsJsonAsync(new {code="material_sync_disabled"});
            return;
        }
        ctx.Items[typeof(Access)]=auth;
        using var device=auth.Device.Register(ctx.Abort);
        using var limited=sync ? auth.Sync.Register(ctx.Abort) : default;
        if(path.StartsWithSegments("/v2/sync")){
            var rate=new MinDataRate(240,TimeSpan.FromSeconds(30));
            if(ctx.Features.Get<IHttpMinRequestBodyDataRateFeature>() is {} r)r.MinDataRate=rate;
            if(ctx.Features.Get<IHttpMinResponseDataRateFeature>() is {} w)w.MinDataRate=rate;
        }
        if(!ctx.RequestAborted.IsCancellationRequested)await next(ctx);
    }
    public async Task<WebApplication> Start(IPAddress address) {
        RetryRevocations();
        _=engines.Warmup();
        var b=WebApplication.CreateEmptyBuilder(new WebApplicationOptions{Args=[]});
        b.Logging.ClearProviders();
        b.WebHost.UseKestrel(k=>{
            k.AddServerHeader=false;
            k.Limits.MaxRequestBodySize=32000044;
            k.Limits.MaxConcurrentConnections=32;
            k.Limits.MaxRequestHeadersTotalSize=8192;
            k.Limits.KeepAliveTimeout=TimeSpan.FromSeconds(60);
            k.Listen(address,ListenPort,o=>{o.Protocols=HttpProtocols.Http1; o.UseHttps(cert);});
        });
        b.Services.AddRouting();
        var app=b.Build();
        app.Use(async (ctx,next)=>{
            ctx.Response.Headers.CacheControl="no-store";
            if(ctx.Request.Path=="/v1/pair" && ctx.Request.ContentLength is not (>0 and <=512)) {
                ctx.Response.StatusCode=413; return;
            }
            await next();
        });
        app.Use(next=>ctx=>Authorize(ctx,next));
        if(engines.Center==null)MapSync(app);
        app.MapGet("/v1/info",()=>Results.Json(new {version=1,name=Name}));
        app.MapPost("/v1/pair",(Pair pair)=>RequestPair(pair));
        app.MapGet("/v1/capabilities",async (HttpContext c)=>{
            var authenticated=Auth(c,_=>Results.Ok());
            if(authenticated is not IStatusCodeHttpResult { StatusCode:200 })return authenticated;
            if(engines.Center is LocalAi center) {
                var catalog=await center.Connect(ct:c.RequestAborted);
                return Auth(c,_=>Results.Json(new {
                    version=1,execution="localai",name=Name,language="zh",providerStatus=catalog.Status,
                    tts=catalog.Tts.Length>0,asr=catalog.Asr.Length>0,voices=new[]{LocalAi.DefaultVoice},
                    ttsModels=catalog.Tts,asrModels=catalog.Asr,queued=jobs.Count,concurrency=1,
                    maxInput=LocalAi.MaxInput,maxText=200,maxResult=67108864,format="audio/wav"
                }));
            }
            // Never hold the authorization lock while hashing gigabytes of weights.
            var (checking,checkFailed,checkedModels,totalModels,checkingModel)=engines.Preparation();
            var ttsModels=checking || checkFailed ? Array.Empty<string>() : engines.SpeechModels;
            var asrModels=checking || checkFailed ? Array.Empty<string>() : engines.RecognitionModels;
            var access=Principal(c);
            var material=await Capabilities(access);
            return Auth(c,id=>Results.Json(new {
                materialSync=access.Sync.IsCancellationRequested ? null : material,version=1,name=Name,execution="desktop-local",language="zh",
                tts=ttsModels.Length>0,asr=asrModels.Length>0,voices=Engines.Voices,
                checking,checkFailed,checkedModels,totalModels,checkingModel,
                ttsModels,asrModels,ttsModel=ttsModels.FirstOrDefault(),asrModel=asrModels.FirstOrDefault(),
                timing="segment",queued=jobs.Count,
                maxInput=32000044,maxText=200,maxResult=67108864,concurrency=1,format="audio/wav"
            }));
        });
        app.MapPost("/v1/jobs",async (HttpContext c,Guid request,string kind,string model,string? voice)=>{
            var authenticated=Auth(c,_=>Results.Ok());
            if(authenticated is not IStatusCodeHttpResult { StatusCode:200 }) return authenticated;
            var maxAudio=engines.Center==null ? 32000044 : LocalAi.MaxInput;
            if(c.Request.ContentLength is not long n || n<=0 || n>(kind=="tts"?1600:maxAudio))
                return Results.StatusCode(413);
            byte[] bytes=new byte[(int)n];
            await c.Request.Body.ReadExactlyAsync(bytes,c.RequestAborted);
            var script=c.Request.Query["script"].ToString();
            if(script is not ("" or "Hans" or "Hant"))return Results.BadRequest();
            var input=new Input(kind,model,voice??"",bytes,script);
            var selected=engines.Resolve(input,c.Request.Query["routing"]=="quality");
            return Auth(c,id=>jobs.Submit(id,request,input,selected,Principal(c).Device));
        });
        app.MapGet("/v1/requests/{key:guid}",(HttpContext c,Guid key)=>Auth(c,id=>jobs.Find(id,key,true)));
        app.MapGet("/v1/jobs/{key:guid}",(HttpContext c,Guid key)=>Auth(c,id=>jobs.Find(id,key)));
        app.MapDelete("/v1/jobs/{key:guid}",(HttpContext c,Guid key)=>Auth(c,id=>jobs.Stop(id,key)));
        app.MapGet("/v1/jobs/{key:guid}/results/1",(HttpContext c,Guid key)=>Auth(c,id=>jobs.Result(id,key,false)));
        app.MapPost("/v1/jobs/{key:guid}/results/1/ack",(HttpContext c,Guid key)=>Auth(c,id=>jobs.Result(id,key,true)));
        try { await app.StartAsync(); }
        catch { await app.DisposeAsync(); throw; }
        lock(gate) accepting=true;
        return app;
    }
    public void Stop() {
        Lifetime[] old;
        lock(gate) {
            accepting=false; invite=null;
            old=sessions.Values.ToArray();
            foreach(var d in devices)sessions[d.Id]=new();
        }
        foreach(var session in old){session.Device.Cancel();session.Sync.Cancel();}
        jobs.Stop();
    }
    public int Unsaved=>jobs.Unsaved;
    public void Sweep(){jobs.Sweep();if(transfers!=null)_=Task.Run(transfers.Sweep);}
}
