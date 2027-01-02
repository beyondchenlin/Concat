// SPDX-License-Identifier: AGPL-3.0-or-later
using System.Diagnostics;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Encodings.Web;
using System.Runtime.InteropServices;

namespace BKCut.Phone;

sealed class Engines(string exe, string config, string data, LocalAi? center=null) {
    internal LocalAi? Center {get;}=center;
    readonly string cli = Path.Combine(AppContext.BaseDirectory, "audiocpp_cli.exe");
    string VoiceModel(string id) {
        var folder=Path.Combine(data,"tts-models",id);
        return id=="qwen-17" ? Path.Combine(folder,"q17.gguf") : folder;
    }
    readonly Dictionary<string,(long Stamp,string Hash)> known = new();
    readonly JsonElement files = center!=null ? default : JsonSerializer.Deserialize<JsonElement>(
        File.ReadAllBytes(Path.Combine(AppContext.BaseDirectory, "tts-models.json")));
    public static readonly string[] Voices = ["Serena", "Dylan", "Eric"];
    // Ordered by preference. Whisper hashes match concat-speech's multilingual catalog.
    static readonly string[] SpeechIds=["qwen-17","qwen-06"];
    static readonly string[] RecognitionIds=["small","base","tiny"];
    public string[] SpeechModels => SpeechIds.Where(Ready).ToArray();
    public string[] RecognitionModels => RecognitionIds.Where(Ready).ToArray();
    public bool Tts => SpeechIds.Any(Ready);
    public bool Asr => RecognitionIds.Any(Ready);

    // A cold hash of several gigabytes must not delay authentication or job recovery.
    // Only publish complete catalogs. Recheck file stamps when capabilities are requested.
    readonly object catalogLock = new();
    Task? initialCheck;
    static readonly string[] CheckOrder = [..RecognitionIds, ..SpeechIds];
    int checkedCount;
    public Task Warmup() {
        if(Center!=null)return Task.CompletedTask;
        lock(catalogLock) {
            return initialCheck ??= Task.Run(()=> {
                foreach(var id in CheckOrder) {
                    _=Ready(id);
                    Interlocked.Increment(ref checkedCount);
                }
            });
        }
    }

    // Never wait on the file hash lock to report progress. Count catalog entries
    // checked, including absent models. This is not a percentage of file bytes.
    public (bool Checking,bool Failed,int Done,int Total,string? Current) Preparation() {
        var task=Warmup();
        var done=Volatile.Read(ref checkedCount);
        var status=task.Status;
        bool failed=status is TaskStatus.Faulted or TaskStatus.Canceled;
        bool checking=!failed && status!=TaskStatus.RanToCompletion;
        return (checking,failed,checking || failed ? done : CheckOrder.Length,CheckOrder.Length,
            checking && done<CheckOrder.Length ? CheckOrder[done] : null);
    }

    bool Ready(string id) {
        if(SpeechIds.Contains(id)) {
            return File.Exists(cli) && files.GetProperty(id).EnumerateArray().All(it =>
                Verified(Path.Combine(data,"tts-models",id,it.GetProperty("path").GetString()!),
                    it.GetProperty("bytes").GetInt64(),it.GetProperty("sha256").GetString()!));
        }
        if(!File.Exists(exe)) return false;
        var path=Path.Combine(data,"whisper-models",$"ggml-{id}.bin");
        return id switch {
            "small"=>Verified(path,487601967,"1BE3A9B2063867B937E64E2EC7483364A79917E157FA98C5D94B5C1FFFEA987B"),
            "base"=>Verified(path,147951465,"60ED5BC3DD14EEA856493D334349B405782DDCAF0028D4B5DF4088345FBA2EFE"),
            "tiny"=>Verified(path,77691713,"BE07E048E1E599AD46341C8D2A135645097A538221678B7ACDD1B1919C6E1B21"),
            _=>false
        };
    }
    public string? Resolve(Input input,bool quality) {
        if(Center!=null)return Valid(input)?input.Model:null;
        var ids=input.Kind=="tts"?SpeechIds:RecognitionIds;
        // Older APKs verify a fixed model ID for auto. Only opt-in clients accept a different one.
        var id=input.Model=="auto" ? (quality ? ids.FirstOrDefault(Ready) : ids[^1]) : input.Model;
        return id!=null && ids.Contains(id) && Valid(input with {Model=id}) ? id : null;
    }

    bool Verified(string file,long size,string hash) {
        try {
            lock(known) {
                var info = new FileInfo(file);
                if(!info.Exists || info.Length!=size) { known.Remove(file); return false; }
                long stamp = info.LastWriteTimeUtc.Ticks;
                if(!known.TryGetValue(file,out var item) || stamp!=item.Stamp) {
                    using var stream = File.OpenRead(file);
                    known[file] = item = (stamp,Convert.ToHexString(SHA256.HashData(stream)));
                }
                return item.Hash.Equals(hash,StringComparison.OrdinalIgnoreCase);
            }
        } catch(Exception e) when(e is IOException or UnauthorizedAccessException) { return false; }
    }

    static readonly UTF8Encoding Utf = new(false,true);
    bool Valid(Input input) {
        var b = input.Body;
        if(input.Kind=="tts") {
            if(b.Length>1600 || (Center!=null ? !Center.Accepts(input) :
                !SpeechIds.Contains(input.Model) || !Voices.Contains(input.Voice) || !Ready(input.Model)))
                return false;
            try {
                string text = Utf.GetString(b);
                return text.Trim().Length>0 && text.Length<=200 && !text.Any(char.IsControl);
            } catch(DecoderFallbackException) { return false; }
        }
        return input.Kind is "text" or "captions" && (Center!=null ? Center.Accepts(input) : RecognitionIds.Contains(input.Model))
            && b.Length>44 && b.Length<=32000044 && b.Length%2==0
            && b.AsSpan(0,4).SequenceEqual("RIFF"u8) && BitConverter.ToInt32(b,4)==b.Length-8
            && b.AsSpan(8,32).SequenceEqual(Convert.FromHexString("57415645666D74201000000001000100803E0000007D00000200100064617461"))
            && BitConverter.ToInt32(b,40)==b.Length-44 && (Center!=null || Ready(input.Model));
    }

    // Match the APK's Chinese display script without editing terminology or cue times.
    [DllImport("kernel32.dll",CharSet=CharSet.Unicode,ExactSpelling=true)]
    static extern int LCMapStringEx(string locale,uint flags,string text,int count,
        [Out] char[]? output,int capacity,nint version,nint reserved,nint handle);
    internal static string DisplayText(string text,string script) {
        if(text.Length==0 || script is not ("Hans" or "Hant"))return text;
        const uint simplified=0x02000000, traditional=0x04000000;
        var mode=script=="Hans"?simplified:traditional;
        var locale=script=="Hans"?"zh-CN":"zh-TW";
        int size=LCMapStringEx(locale,mode,text,text.Length,null,0,0,0,0);
        if(size<=0)return text;
        var chars=new char[size];
        int n=LCMapStringEx(locale,mode,text,text.Length,chars,size,0,0,0);
        return n>0 ? new string(chars,0,n) : text;
    }

    public async Task<byte[]> Execute(Input input,string dir,CancellationToken ct) {
        if(!Valid(input)) throw new InvalidDataException();
        if(Center!=null)return await Center.Execute(input,ct);
        var speak = input.Kind=="tts";
        string wave = Path.Combine(dir,"audio.wav");
        var start = new ProcessStartInfo(speak ? cli : exe) {
            UseShellExecute=false, CreateNoWindow=true, WorkingDirectory=dir,
            RedirectStandardInput=true, RedirectStandardOutput=true, RedirectStandardError=true,
            StandardOutputEncoding=Encoding.UTF8, StandardInputEncoding=Utf
        };
        string? order = null;
        if(speak) {
            string prompt = JsonSerializer.Serialize(Utf.GetString(input.Body),new JsonSerializerOptions {
                Encoder=JavaScriptEncoder.UnsafeRelaxedJsonEscaping });
            await File.WriteAllTextAsync(Path.Combine(dir,"input.yaml"),"text: " + prompt,Utf,ct);
            foreach(string s in new[]{"--config-file","input.yaml","--task","tts","--family","qwen3_tts",
                "--model",VoiceModel(input.Model),"--backend","cpu","--threads","8","--speaker",input.Voice,"--language","Chinese",
                "--seed","42","--max-tokens","1200","--out",wave}) start.ArgumentList.Add(s);
        } else {
            await File.WriteAllBytesAsync(wave,input.Body,ct);
            start.ArgumentList.Add("--worker");
            start.ArgumentList.Add("transcribe");
            order = JsonSerializer.Serialize(new {config,data,original_segments=true,request=new {
                path=wave, sourceStart=0, window=(input.Body.Length-44)/32000.0,modelId=input.Model,language="zh"
            }});
        }
        ct.ThrowIfCancellationRequested();
        using var process = Process.Start(start)!;
        using var kill = ct.Register(() => {
            try { process.Kill(true); } catch (InvalidOperationException) {} catch(System.ComponentModel.Win32Exception) {}
        });
        try {
            try { process.PriorityClass = ProcessPriorityClass.BelowNormal; } catch(Exception) {}
            var stderr = process.StandardError.BaseStream.CopyToAsync(Stream.Null);
            byte[]? result = null;
            if(order!=null) {
                await process.StandardInput.WriteLineAsync(order);
                await process.StandardInput.FlushAsync();
                while(await process.StandardOutput.ReadLineAsync(ct) is string line) {
                    using var json = JsonDocument.Parse(line);
                    if(json.RootElement.ValueKind != JsonValueKind.Object ||
                        !json.RootElement.TryGetProperty("done",out var parts)) continue;
                    var segments = parts.EnumerateArray().Select(s => new {
                        text=DisplayText(s.GetProperty("text").GetString()??"",input.Script),
                        start=s.GetProperty("start").GetDouble(),
                        end=s.GetProperty("end").GetDouble(), timing="original"
                    }).ToArray();
                    result = JsonSerializer.SerializeToUtf8Bytes(new {
                        text=string.Join("\n",segments.Select(s=>s.text)),
                        segments=input.Kind=="text" ? null : segments });
                }
            } else await process.StandardOutput.BaseStream.CopyToAsync(Stream.Null,ct);
            await process.WaitForExitAsync(ct);
            await stderr;
            if(process.ExitCode!=0) throw new InvalidDataException();
            if(speak && new FileInfo(wave).Length is >44 and <=67108864)
                return await File.ReadAllBytesAsync(wave,ct);
            return result ?? throw new InvalidDataException();
        } finally {
            if(!process.HasExited) process.Kill(true);
            await process.WaitForExitAsync();
        }
    }
}
