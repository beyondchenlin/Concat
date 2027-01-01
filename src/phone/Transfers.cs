// SPDX-License-Identifier: AGPL-3.0-or-later
using System.Security.Cryptography;
using System.Text.Json;
using System.Text.Json.Nodes;
namespace BKCut.Phone;

sealed class Transfers {
    public const int Chunk=4<<20;
    internal static bool Valid(string? hash)=>hash is {Length:64} && hash.All(c=>c is >= '0' and <= '9' or >= 'a' and <= 'f');
    sealed record Upload(string deviceId,string sha256,long bytes,string ext,string role,string uploadId){
        [System.Text.Json.Serialization.JsonIgnore]public readonly SemaphoreSlim Gate=new(1);
    }
    readonly object gate=new();
    readonly Dictionary<string,Upload> active=new();
    readonly IBridge pipe;
    string Folder(string id)=>Path.Combine(pipe.Stage,id);
    string Part(Upload u)=>Path.Combine(Folder(u.deviceId),u.uploadId+".part");
    static bool Plain(string dir){
        for(var d=new DirectoryInfo(dir);d!=null;d=d.Parent)if(d.Exists && (d.Attributes&FileAttributes.ReparsePoint)!=0)return false;
        return true;
    }
    public Transfers(IBridge pipe){
        this.pipe=pipe;
        if(!Directory.Exists(pipe.Stage)||!Plain(pipe.Stage))return;
        foreach(var dir in Directory.EnumerateDirectories(pipe.Stage)){
            if(!Valid(Path.GetFileName(dir))||!Plain(dir))continue;
            foreach(var meta in Directory.EnumerateFiles(dir,"*.part.json"))try{
                if(!PlainFile(meta) || new FileInfo(meta).Length>4096)continue;
                var u=JsonSerializer.Deserialize<Upload>(File.ReadAllBytes(meta));
                if(u!=null && Valid(u.deviceId) && Valid(u.sha256) && Guid.TryParseExact(u.uploadId,"N",out _) && Part(u)+".json"==meta && PlainFile(Part(u)))
                    active[u.uploadId]=u;
            }catch(Exception e)when(e is JsonException or IOException){}
        }
        Sweep();
    }
    static bool PlainFile(string path)=>File.Exists(path) && (File.GetAttributes(path)&FileAttributes.ReparsePoint)==0;
    public async Task<JsonObject> Begin(string id,JsonObject body,CancellationToken ct){
        var sha=body["sha256"]?.ToString();var ext=body["ext"]?.ToString();var role=body["role"]?.ToString();
        long bytes=body["bytes"]!.GetValue<long>();
        if(!Valid(id)||!Valid(sha)||ext is not ("mp4" or "webm" or "m4a" or "mp3" or "wav" or "flac" or "aac" or "png" or "jpg" or "jpeg" or "webp"))throw new BridgeError("invalid");
        long max=role switch{"video" or "audio"=>512<<20,"image"=>48<<20,"thumb" or "cover" or "avatar"=>10<<20,_=>throw new BridgeError("invalid")};
        if(bytes<=0||bytes>max)throw new BridgeError("too_large");
        var candidate=new Upload(id,sha!,bytes,ext,role!,Guid.NewGuid().ToString("N"));
        if((await pipe.Call("sync.exists",candidate,ct))["exists"]?.GetValue<bool>()==true)return new(){["exists"]=true};
        lock(gate){
            ct.ThrowIfCancellationRequested();
            if(!Plain(Folder(id)))throw new BridgeError("invalid");
            Directory.CreateDirectory(Folder(id));
            var u=active.Values.FirstOrDefault(x=>x.deviceId==id && x.sha256==sha);
            if(u==null){
                if(active.Values.Count(x=>x.deviceId==id)>=4)throw new BridgeError("limit");
                if(active.Values.Sum(x=>x.bytes)+bytes>2L<<30 || new DriveInfo(Path.GetPathRoot(pipe.Stage)!).AvailableFreeSpace<bytes+(512L<<20))throw new BridgeError("storage");
                u=candidate;
                using(File.Open(Part(u),FileMode.CreateNew,FileAccess.Write)){}
                try{Disk.Write(Part(u)+".json",JsonSerializer.SerializeToUtf8Bytes(u));}
                catch{File.Delete(Part(u));throw;}
                active.Add(u.uploadId,u);
            }
            if(!PlainFile(Part(u))||u.bytes!=bytes||u.ext!=ext)throw new BridgeError("invalid");
            return new(){["uploadId"]=u.uploadId,["offset"]=new FileInfo(Part(u)).Length,["chunkSize"]=Chunk};
        }
    }
    Upload Find(string id,string ticket){
        lock(gate)return active.TryGetValue(ticket,out var u) && u.deviceId==id && Plain(Folder(id)) && PlainFile(Part(u))?u:throw new BridgeError("missing");
    }
    public async Task<JsonObject> Append(string id,string ticket,long offset,string hash,Stream input,CancellationToken ct){
        if(!Valid(hash))throw new BridgeError("invalid");
        var u=Find(id,ticket);
        await u.Gate.WaitAsync(ct);
        try {
            if(new DriveInfo(Path.GetPathRoot(pipe.Stage)!).AvailableFreeSpace<(512L<<20)+Chunk)throw new BridgeError("storage");
            await using var file=new FileStream(Part(u),FileMode.Open,FileAccess.Write,FileShare.None,65536,true);
            if(offset!=file.Length)throw new BridgeError("offset");
            file.Position=offset;
            var buffer=new byte[65536];
            using var digest=IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
            int count=0;
            try{
                while(true){
                    int n=await input.ReadAsync(buffer.AsMemory(0,Math.Min(buffer.Length,Chunk+1-count)),ct);
                    if(n==0)break;
                    count+=n;
                    if(count>Chunk||offset+count>u.bytes)throw new BridgeError("too_large");
                    digest.AppendData(buffer,0,n);
                    await file.WriteAsync(buffer.AsMemory(0,n),ct);
                }
                if(count==0 || Convert.ToHexString(digest.GetHashAndReset()).ToLowerInvariant()!=hash)throw new BridgeError("invalid");
                file.Flush(true);
                return new(){["offset"]=file.Position};
            }catch{file.SetLength(offset);file.Flush(true);throw;}
        }finally{u.Gate.Release();}
    }
    public async Task<JsonObject> Commit(string id,string ticket,CancellationToken ct){
        var u=Find(id,ticket);
        await u.Gate.WaitAsync(ct);
        try{
            if(new FileInfo(Part(u)).Length!=u.bytes)throw new BridgeError("offset");
            JsonObject result;
            try{result=await pipe.Call("sync.commit",u,ct);}
            catch(BridgeError e)when(e.Code=="invalid"){
                lock(gate){File.Delete(Part(u));File.Delete(Part(u)+".json");active.Remove(ticket);}
                throw;
            }
            lock(gate){active.Remove(ticket);File.Delete(Part(u)+".json");}
            return result;
        }finally{u.Gate.Release();}
    }
    public void Sweep()=>Clear(null);
    public void Clear(string? id){
        Upload[] rows;
        lock(gate)rows=active.Values.Where(u=>id==null||u.deviceId==id).ToArray();
        foreach(var u in rows){
            if(!u.Gate.Wait(id==null?0:1000))continue;
            try{
                lock(gate){
                    if(!Plain(Folder(u.deviceId))||id==null&&DateTime.UtcNow-File.GetLastWriteTimeUtc(Part(u))<TimeSpan.FromHours(2))continue;
                    File.Delete(Part(u));File.Delete(Part(u)+".json");active.Remove(u.uploadId);
                }
            }catch(IOException){}catch(UnauthorizedAccessException){}finally{u.Gate.Release();}
        }
    }
}
