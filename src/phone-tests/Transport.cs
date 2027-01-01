// SPDX-License-Identifier: AGPL-3.0-or-later
using BKCut.Phone;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Net.Http.Json;
using System.Security.Cryptography;
using System.Net.Http.Headers;

sealed class Fixture(string root):IBridge {
    public string Stage=>Path.Combine(root,"sync-stage");
    public string Media=>Path.Combine(root,"fixture.mp4");
    public int Renewals;
    public readonly TaskCompletionSource Flowing=new(TaskCreationOptions.RunContinuationsAsynchronously);
    public readonly TaskCompletionSource Cancelled=new(TaskCreationOptions.RunContinuationsAsynchronously);
    public bool Hold;
    async Task<JsonObject> HoldTransfer(CancellationToken ct){
        Flowing.TrySetResult();
        try { await Task.Delay(Timeout.InfiniteTimeSpan,ct); }
        finally { Cancelled.TrySetResult(); }
        throw new IOException();
    }
    public Task<JsonObject> Call(string cmd,object args,CancellationToken ct=default){
        if(Hold && cmd=="sync.changes")return HoldTransfer(ct);
        var a=JsonSerializer.SerializeToNode(args)!;
        JsonObject result=new();
        switch(cmd){
        case "sync.status":result=new(){["cursor"]=42,["libraryId"]="library",["minRetainedCursor"]=0};break;
        case "sync.exists":result["exists"]=false;break;
        case "sync.commit":
            var staged=Path.Combine(Stage,a["deviceId"]!.ToString(),a["uploadId"]+".part");
            using(var f=File.OpenRead(staged))if(Convert.ToHexString(SHA256.HashData(f)).ToLowerInvariant()!=a["sha256"]!.ToString())throw new BridgeError("invalid");
            File.Move(staged,Media);result["ok"]=true;break;
        case "sync.lease_acquire":
            if((bool?)a["preview"]==true && a["sha256"]!.ToString()==new string('0',64))throw new BridgeError("missing");
            result=new(){["path"]=Media,["bytes"]=new FileInfo(Media).Length,["leaseId"]="lease"};break;
        case "sync.lease_renew":Interlocked.Increment(ref Renewals);break;
        }
        return Task.FromResult(result);
    }
}
static class Transport {
    static void CheckThat(bool ok){if(!ok)throw new InvalidDataException("transfer assertion");}
    public static async Task Check(HttpClient http,Fixture pipe){
        const string start="/v2/sync/uploads";
        await File.WriteAllBytesAsync(pipe.Media,"sample"u8.ToArray());
        var good=Disk.Hash("sample"u8.ToArray()).ToLowerInvariant();
        var missing=new string('0',64);
        using(var batch=await http.PostAsJsonAsync("/v2/sync/previews/batch",new {sha256=new[]{missing,good,missing,good}})){
            var frames=await batch.Content.ReadAsByteArrayAsync();
            CheckThat(batch.IsSuccessStatusCode && frames.Length==284 && frames[0]==0 && frames[68]==6 && frames[142]==0 && frames[210]==6);
        }
        File.Delete(pipe.Media);
        Console.WriteLine("PASS missing first and middle previews");

        var block=new byte[Transfers.Chunk];new Random(42).NextBytes(block);
        var digest=Disk.Hash(block).ToLowerInvariant();
        var large=Environment.GetEnvironmentVariable("BKCUT_LARGE_TRANSFER")=="1";
        int count=large?75:2;
        using var hash=IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
        for(int i=0;i<count;i++)hash.AppendData(block);
        var sha=Convert.ToHexString(hash.GetHashAndReset()).ToLowerInvariant();
        async Task<JsonObject> Begin(){
            var r=await http.PostAsJsonAsync(start,new {sha256=sha,bytes=block.Length*count,ext="mp4",role="video"});
            if((int)r.StatusCode!=201)throw new Exception(await r.Content.ReadAsStringAsync());
            return (await r.Content.ReadFromJsonAsync<JsonObject>())!;
        }
        var ticket=(await Begin())["uploadId"]!.ToString();
        async Task<int> Put(long offset,byte[] data,string chunkHash){
            using var req=new HttpRequestMessage(HttpMethod.Put,$"{start}/{ticket}?offset={offset}"){Content=new ByteArrayContent(data)};
            req.Headers.TransferEncodingChunked=true;req.Headers.Add("X-Chunk-Sha256",chunkHash);
            using var r=await http.SendAsync(req);
            return (int)r.StatusCode;
        }
        using(var encoded=new HttpRequestMessage(HttpMethod.Put,$"{start}/{ticket}?offset=0"){Content=new ByteArrayContent([1])}){
            encoded.Content.Headers.ContentEncoding.Add("gzip");
            CheckThat((int)(await http.SendAsync(encoded)).StatusCode==400);
        }
        var crash=new Transfers(pipe);
        var request=new JsonObject {["sha256"]=sha,["bytes"]=(long)count*block.Length,["ext"]="mp4",["role"]="video"};
        var session=Directory.GetDirectories(pipe.Stage).Single();
        var id=Path.GetFileName(session);
        try {await crash.Append(id,ticket,0,digest,new BrokenStream(block),default);throw new Exception("stream accepted");}
        catch(EndOfStreamException){}
        var reopened=new Transfers(pipe);
        CheckThat((await reopened.Begin(id,request,default))["offset"]!.GetValue<long>()==0);
        CheckThat(await Put(1,block,digest)==409);
        CheckThat(await Put(0,block,new string('0',64))==400);
        CheckThat(await Put(0,new byte[block.Length+1],digest)==413);
        CheckThat((await Begin())["offset"]!.GetValue<long>()==0);
        for(int i=0;i<count;i++){
            if(i==count*4/5){
                try{await reopened.Append(id,ticket,(long)i*block.Length,digest,new BrokenStream(block),default);throw new Exception("stream accepted");}
                catch(EndOfStreamException){}
                var resume=await Begin();
                CheckThat(resume["uploadId"]!.ToString()==ticket && resume["offset"]!.GetValue<long>()==(long)i*block.Length);
                CheckThat((await http.GetAsync("/v1/capabilities")).IsSuccessStatusCode);
            }
            CheckThat(await Put((long)i*block.Length,block,digest)==200);
        }
        (await http.PostAsync($"{start}/{ticket}/commit",null)).EnsureSuccessStatusCode();
        using var range=new HttpRequestMessage(HttpMethod.Get,"/v2/sync/blobs/"+sha);
        long offset=large?(long)block.Length*count*4/5:block.Length;
        if(large){
            using var get=await http.GetAsync("/v2/sync/blobs/"+sha,HttpCompletionOption.ResponseHeadersRead);
            using var source=await get.Content.ReadAsStreamAsync();
            byte[] buffer=new byte[65536];
            long left=offset;
            while(left>0){
                int n=await source.ReadAsync(buffer.AsMemory(0,(int)Math.Min(buffer.Length,left)));
                if(n==0)throw new EndOfStreamException();
                hash.AppendData(buffer,0,n);
                left-=n;
                if(left%(1<<20)<n)await Task.Delay(325);
            }
        }else hash.AppendData(block);
        range.Headers.Range=new RangeHeaderValue(offset,null);
        range.Headers.IfRange=new RangeConditionHeaderValue("\""+sha+"\"");
        using var partial=await http.SendAsync(range,HttpCompletionOption.ResponseHeadersRead);
        CheckThat((int)partial.StatusCode==206);
        using var stream=await partial.Content.ReadAsStreamAsync();
        var buf=new byte[65536];
        for(int n;(n=await stream.ReadAsync(buf))>0;){
            hash.AppendData(buf,0,n);

        }
        CheckThat(Convert.ToHexString(hash.GetHashAndReset()).ToLowerInvariant()==sha);

        Console.WriteLine($"PASS {4*count} MiB, chunked overflow, rollback, resume, If-Range, SHA-256");
    }
}

sealed class BrokenStream(byte[] bytes):MemoryStream(bytes){
    public override ValueTask<int> ReadAsync(Memory<byte> b,CancellationToken ct=default){
        if(Position>=1024*1024)throw new EndOfStreamException();
        return base.ReadAsync(b,ct);
    }
}
