// SPDX-License-Identifier: AGPL-3.0-or-later
using System.Net;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Text.Json;
using Microsoft.AspNetCore.Server.Kestrel.Core;

namespace BKCut.Phone;

record Invitation(Device Device, string Nonce, DateTime Expires);
record Pair(string Name, string Digest);

sealed class Service {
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
    public string Name => $"BK CUT {Environment.MachineName} {Pin[..6]}";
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

    public Service(string root,Engines engines) {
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
            return d;
        }).ToList();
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
        lock(gate) {
            foreach(var id in retryRevoke.ToArray()) {
                string path=Grant(grants,id);
                try { File.Delete(path); }
                catch(Exception e) when(e is IOException or UnauthorizedAccessException) {
                    // A scanner may have opened the grant without delete sharing.
                    // A separate denial survives process exit while the lock is held.
                    Disk.Write(path+".revoked",[1]);
                }
                retryRevoke.Remove(id);
            }
        }
    }
    public void Approve(string? displayed) {
        lock(gate) {
            if(!accepting || displayed==null || displayed!=Pending || devices.Count>=32) return;
            Disk.Write(Grant(grants,invite!.Device.Id),JsonSerializer.SerializeToUtf8Bytes(invite.Device));
            devices.Add(invite.Device);
            invite=null;
        }
    }
    public void Reject() { lock(gate) invite=null; }
    public void Revoke(Device device) {
        lock(gate) {
            if(!devices.Remove(device))return;
            retryRevoke.Add(device.Id);
            try { RetryRevocations(); }
            catch {
                accepting=false;
                invite=null;
                throw;
            } finally { jobs.Stop(device.Id); }
        }
    }
    IResult RequestPair(Pair p) {
        lock(gate) {
            if(!accepting || next>DateTime.UtcNow || Code!=null) return Results.StatusCode(429);
            next=DateTime.UtcNow.AddSeconds(3);
            if(p.Digest is not {Length:64} || !p.Digest.All(char.IsAsciiHexDigit)
                || p.Name is not {Length:>0 and <=32} || p.Name.Any(c=>!(char.IsLetterOrDigit(c) || " _-.".Contains(c)))
                || devices.Any(d=>d.Id==p.Digest) || File.Exists(Grant(grants,p.Digest)+".revoked")
                || !consumed.Add(p.Digest)) return Results.BadRequest();
            invite=new Invitation(new Device(p.Digest,p.Name),Disk.Random(),DateTime.UtcNow.AddMinutes(2));
            return Results.Json(new {invite.Nonce});
        }
    }
    IResult Auth(HttpContext c,Func<string,IResult> action) {
        var bearer=c.Request.Headers.Authorization.ToString();
        if(!bearer.StartsWith("Bearer ",StringComparison.Ordinal) || bearer.Length!=71) return Results.Unauthorized();
        var id=Disk.Hash(Encoding.ASCII.GetBytes(bearer[7..]));
        lock(gate) {
            if(!accepting || !devices.Any(d=>d.Id==id)) return Results.Unauthorized();
            return action(id);
        }
    }
    public async Task<WebApplication> Start(IPAddress address) {
        RetryRevocations();
        _=engines.Warmup();
        var b=WebApplication.CreateEmptyBuilder(new WebApplicationOptions{Args=[]});
        b.Logging.ClearProviders();
        b.WebHost.UseKestrel(k=>{
            k.AddServerHeader=false;
            k.Limits.MaxRequestBodySize=32000044;
            k.Limits.MaxConcurrentConnections=12;
            k.Limits.MaxRequestHeadersTotalSize=8192;
            k.Limits.KeepAliveTimeout=TimeSpan.FromSeconds(10);
            k.Listen(address,Port,o=>{o.Protocols=HttpProtocols.Http1; o.UseHttps(cert);});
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
        app.MapGet("/v1/info",()=>Results.Json(new {version=1,name=Name}));
        app.MapPost("/v1/pair",(Pair pair)=>RequestPair(pair));
        app.MapGet("/v1/capabilities",(HttpContext c)=>{
            var authenticated=Auth(c,_=>Results.Ok());
            if(authenticated is not IStatusCodeHttpResult { StatusCode:200 })return authenticated;
            // Never hold the authorization lock while hashing gigabytes of weights.
            var (checking,checkFailed,checkedModels,totalModels,checkingModel)=engines.Preparation();
            var ttsModels=checking || checkFailed ? Array.Empty<string>() : engines.SpeechModels;
            var asrModels=checking || checkFailed ? Array.Empty<string>() : engines.RecognitionModels;
            return Auth(c,id=>Results.Json(new {
                version=1,name=Name,execution="desktop-local",language="zh",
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
            if(c.Request.ContentLength is not long n || n<=0 || n>(kind=="tts"?1600:32000044))
                return Results.StatusCode(413);
            byte[] bytes=new byte[(int)n];
            await c.Request.Body.ReadExactlyAsync(bytes,c.RequestAborted);
            var script=c.Request.Query["script"].ToString();
            if(script is not ("" or "Hans" or "Hant"))return Results.BadRequest();
            var input=new Input(kind,model,voice??"",bytes,script);
            var selected=engines.Resolve(input,c.Request.Query["routing"]=="quality");
            return Auth(c,id=>jobs.Submit(id,request,input,selected));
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
        lock(gate) { accepting=false; invite=null; jobs.Stop(); }
    }
    public int Unsaved=>jobs.Unsaved;
    public void Sweep()=>jobs.Sweep();
}
