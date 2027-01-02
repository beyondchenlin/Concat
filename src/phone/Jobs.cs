// SPDX-License-Identifier: AGPL-3.0-or-later

using System.Security.Cryptography;
using System.Text;
using System.Text.Json;


namespace BKCut.Phone;

record Input(string Kind, string Model, string Voice, byte[] Body, string Script="");
record Ticket(string Owner, Guid Request, Guid Id, string Digest, string Kind, string Model,
    string State, DateTimeOffset Updated, string? Sha256 = null, int Bytes = 0, string? Error = null);
record Device(string Id, string Name, [property:System.Text.Json.Serialization.JsonPropertyName("allowMaterialSync")] bool AllowMaterialSync=false) {
    public string Display => Name+" · "+Id[..8];
}

static class Disk {
    public static void Write(string path, byte[] bytes) {
        using (var file = File.Create(path + ".tmp")) {
            file.Write(bytes);
            file.Flush(true);
        }
        File.Move(path + ".tmp", path, true);
    }
    public static string Hash(byte[] data) => Convert.ToHexString(SHA256.HashData(data));
    public static string Random() => Convert.ToHexString(RandomNumberGenerator.GetBytes(32));
}

sealed class Jobs {
    readonly object gate = new();
    readonly Dictionary<Guid,Ticket> tickets = new();
    readonly Dictionary<Guid,CancellationTokenSource> pending = new();
    readonly HashSet<Guid> dirty = new();
    readonly SemaphoreSlim worker = new(1);
    readonly string folder;
    readonly Engines engines;
    readonly TimeProvider clock;
    DateTimeOffset Now => clock.GetUtcNow();
    string Record(Guid id) => Path.Combine(folder, id + ".json");
    string Output(Guid id) => Path.Combine(folder, id + ".result");
    void Save(Ticket item) {
        Disk.Write(Record(item.Id), JsonSerializer.SerializeToUtf8Bytes(item));
        tickets[item.Id] = item;
    }
    // Terminal failures and cancellation must be visible even on a full disk.
    // The previous durable running receipt becomes interrupted on a crash.
    void End(Ticket item) {
        tickets[item.Id]=item;
        try {
            Save(item);
            dirty.Remove(item.Id);
        } catch(Exception e) when(e is IOException or UnauthorizedAccessException) {
            dirty.Add(item.Id);
        }
    }
    static void Cleanup(Action action) {
        try { action(); }
        catch(Exception e) when(e is IOException or UnauthorizedAccessException) { /* sweep retries */ }
    }
    public int Unsaved { get { lock(gate) return dirty.Count; } }

    public Jobs(string folder, Engines engines, TimeProvider? clock = null) {
        this.folder = folder;
        this.engines = engines;
        this.clock = clock ?? TimeProvider.System;
        Directory.CreateDirectory(folder);
        foreach (var file in Directory.GetFiles(folder, "*.json")) {
            var t = JsonSerializer.Deserialize<Ticket>(File.ReadAllBytes(file))!;
            if (t.State is "queued" or "running")
                End(t with { State = "interrupted", Updated = Now });
            else tickets.Add(t.Id,t);
        }
        Sweep();
    }

    public void Sweep() {
        lock(gate) {
            foreach(var id in dirty.ToArray()) End(tickets[id]);
            foreach(var t in tickets.Values.ToArray()) {
                if (pending.ContainsKey(t.Id)) continue;
                var age = Now - t.Updated;
                if (t.State == "ready" && (age >= TimeSpan.FromHours(24) || !File.Exists(Output(t.Id))))
                    End(t with { State = "expired" });
                if (age >= TimeSpan.FromHours(48)) {
                    File.Delete(Record(t.Id));
                    dirty.Remove(t.Id);
                    tickets.Remove(t.Id);
                }
            }
            foreach (var f in Directory.GetFiles(folder, "*.result*"))
                if (!Guid.TryParse(Path.GetFileNameWithoutExtension(f), out var id)
                    || !tickets.TryGetValue(id, out var t) || t.State != "ready") Cleanup(()=>File.Delete(f));
            foreach(var dir in Directory.GetDirectories(folder))
                if(Guid.TryParse(Path.GetFileName(dir),out var id) && !pending.ContainsKey(id))
                    Cleanup(()=>Directory.Delete(dir,true));
        }
    }

    public IResult Find(string owner, Guid id, bool request = false) {
        lock(gate) {
            var item = tickets.Values.FirstOrDefault(t => t.Owner == owner && (request ? t.Request : t.Id) == id);
            return item == null ? Results.NotFound() : Describe(item);
        }
    }
    static IResult Describe(Ticket t) => Results.Json(new {
        jobId=t.Id, requestId=t.Request, t.State, t.Model, t.Kind, t.Error, language="zh",
        result = t.State != "ready" ? null : new { id=1, t.Sha256, t.Bytes, mime=Mime(t) }
    });
    static string Mime(Ticket t) => t.Kind=="tts" ? "audio/wav" : "application/json";

    public IResult Submit(string owner, Guid request, Input input, string? model, CancellationToken revoked=default) {
        var script=input.Script=="" ? "" : $"|{input.Script}";
        var digest = Disk.Hash(Encoding.UTF8.GetBytes($"{input.Kind}|{input.Model}|{input.Voice}|{Disk.Hash(input.Body)}{script}"));
        lock(gate) {
            if(revoked.IsCancellationRequested)return Results.Unauthorized();
            var prior = tickets.Values.FirstOrDefault(t => t.Owner == owner && t.Request == request);
            if (prior != null) return prior.Digest == digest ? Describe(prior) : Results.Conflict();
            if (pending.Count >= 5) return Results.StatusCode(429);
            if (model==null) return Results.UnprocessableEntity();
            var t = new Ticket(owner,request,Guid.NewGuid(),digest,input.Kind,model,"queued",Now);
            Save(t);
            var cancel = new CancellationTokenSource();
            pending.Add(t.Id,cancel);
            Volatile.Write(ref count,pending.Count);
            _ = Task.Run(() => Run(t,input with { Model=t.Model },cancel));
            return Describe(t);
        }
    }

    async Task Run(Ticket t, Input input, CancellationTokenSource cancel) {
        var dir = Path.Combine(folder,t.Id.ToString());
        var entered = false;
        try {
            await worker.WaitAsync(cancel.Token);
            entered = true;
            lock(gate) {
                cancel.Token.ThrowIfCancellationRequested();
                Save(t with { State="running" });
            }
            Directory.CreateDirectory(dir);
            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(cancel.Token);
            timeout.CancelAfter(TimeSpan.FromMinutes(15));
            byte[] data = await engines.Execute(input,dir,timeout.Token);
            lock(gate) {
                cancel.Token.ThrowIfCancellationRequested();
                Disk.Write(Output(t.Id),data);
                Save(t with { State="ready", Updated=Now, Sha256=Disk.Hash(data), Bytes=data.Length });
            }
        } catch (Exception ex) {
            lock(gate) {
                if (!cancel.IsCancellationRequested)
                    End(t with { State="failed", Updated=Now, Error=ex is ModelError ? ex.Message : ex is OperationCanceledException ?
                        "计算超时" : "电脑计算失败，请检查模型、运行库和磁盘空间" });
            }
        } finally {
            Cleanup(()=>{ if (Directory.Exists(dir)) Directory.Delete(dir,true); });
            lock(gate) { pending.Remove(t.Id); Volatile.Write(ref count,pending.Count); }
            if (entered) worker.Release();
            cancel.Dispose();
        }
    }

    public IResult Result(string owner,Guid id,bool ack) {
        lock(gate) {
            if(!tickets.TryGetValue(id,out var t) || t.Owner != owner) return Results.NotFound();
            if(ack && t.State=="received") return Results.Ok();
            if(t.State!="ready" || Now-t.Updated>=TimeSpan.FromHours(24)) return Results.StatusCode(410);
            if(!ack) return Results.Bytes(File.ReadAllBytes(Output(id)),Mime(t));
            Save(t with { State="received" });
            File.Delete(Output(id));
            return Results.Ok();
        }
    }

    public IResult Stop(string? owner=null,Guid? id=null) {
        lock(gate) {
            foreach(var t in tickets.Values.ToArray()) {
                if(owner!=null && owner!=t.Owner || id!=null && id!=t.Id) continue;
                if(t.State is "queued" or "running" || owner!=null && t.State=="ready") {
                    if(pending.TryGetValue(t.Id,out var cancel)) {
                        try { cancel.Cancel(); } catch(AggregateException) { /* continue stopping the other jobs */ }
                    }
                    End(t with { State=owner==null ? "interrupted" : "cancelled", Updated=Now });
                    Cleanup(()=>File.Delete(Output(t.Id)));
                }
            }
            return Results.Ok();
        }
    }
    int count;
    public int Count => Volatile.Read(ref count);
}
