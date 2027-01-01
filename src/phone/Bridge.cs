// SPDX-License-Identifier: AGPL-3.0-or-later
using System.IO.Pipes;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;

namespace BKCut.Phone;

sealed class BridgeError(string code):IOException(code) {
    public string Code=>Message;
}
interface IBridge {
    string Stage {get;}
    Task<JsonObject> Call(string cmd,object args,CancellationToken abort=default);
}
sealed class Bridge(string name,string token,string data):IDisposable,IBridge {
    const int Max=8*1024*1024;
    readonly SemaphoreSlim gate=new(1,1);
    NamedPipeClientStream? pipe;
    public string Stage=>Path.Combine(data,"bkcut-workbench","sync-stage");
    public static Bridge? Take(string data) {
        var name=Environment.GetEnvironmentVariable("BKCUT_BRIDGE_PIPE");
        var token=Environment.GetEnvironmentVariable("BKCUT_BRIDGE_TOKEN");
        Environment.SetEnvironmentVariable("BKCUT_BRIDGE_PIPE",null);
        Environment.SetEnvironmentVariable("BKCUT_BRIDGE_TOKEN",null);
        return name!=null && token!=null && Regex.IsMatch(name,@"\ABKCut-Workbench-[a-f0-9]{16}\z") &&
            Regex.IsMatch(token,@"\A[a-f0-9]{64}\z") ? new(name,token,data) : null;
    }
    public async Task<JsonObject> Call(string cmd,object args,CancellationToken abort=default){
        using var limit=CancellationTokenSource.CreateLinkedTokenSource(abort);
        var fast=cmd is "sync.status" or "sync.lease_acquire" or "sync.lease_renew" or "sync.lease_release" or "sync.close";
        limit.CancelAfter(TimeSpan.FromSeconds(fast ? 10 : 180));
        var ticket=Guid.NewGuid().ToString("N");
        var result=await Frame(ticket,cmd,args,limit.Token);
        while(result==null){
            await Task.Delay(25,limit.Token);
            result=await Frame(Guid.NewGuid().ToString("N"),"bridge.poll",new {ticket},limit.Token);
        }
        return result;
    }
    async Task<JsonObject?> Frame(string reqId,string cmd,object args,CancellationToken abort){
        await gate.WaitAsync(abort);
        // Finish a started frame even when one HTTP client leaves. Discarding
        // a partial reply would desynchronise all devices sharing this pipe.
        using var timeout=new CancellationTokenSource(TimeSpan.FromSeconds(10));
        var ct=timeout.Token;
        try {
            if(pipe==null){
                pipe=new NamedPipeClientStream(".",name,PipeDirection.InOut,PipeOptions.Asynchronous|PipeOptions.CurrentUserOnly);
                await pipe.ConnectAsync(1500,ct);
            }
            var frame=JsonSerializer.SerializeToUtf8Bytes(new {reqId,cmd,args,token},Options);
            if(frame.Length>=Max)throw new BridgeError("too_large");
            await pipe.WriteAsync(frame,ct);
            await pipe.WriteAsync("\n"u8.ToArray(),ct);
            using var response=new MemoryStream();
            var buf=new byte[65536];
            while(true){
                int n=await pipe.ReadAsync(buf,ct);
                if(n==0 || response.Length+n>Max)throw new InvalidDataException();
                response.Write(buf,0,n);
                if(buf[n-1]==10)break;
            }
            response.Position=0;
            var value=JsonNode.Parse(response)!.AsObject();
            if((string?)value["reqId"]!=reqId)throw new InvalidDataException();
            if(value["error"] is {} e)throw new BridgeError(e.ToString());
            return (bool?)value["pending"]==true ? null : value["data"]!.AsObject();
        } catch(BridgeError){throw;}
        catch {pipe?.Dispose();pipe=null;throw;}
        finally {gate.Release();}
    }
    internal static readonly JsonSerializerOptions Options=new(){Encoder=System.Text.Encodings.Web.JavaScriptEncoder.UnsafeRelaxedJsonEscaping};
    public void Dispose()=>pipe?.Dispose();
}
