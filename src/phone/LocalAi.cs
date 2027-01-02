// SPDX-License-Identifier: AGPL-3.0-or-later
using System.Net.Http.Headers;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;

namespace BKCut.Phone;

// Messages can be shown on the paired device. Never include backend responses,
// exception details, user text, keys, or paths from LocalAI in these messages.
sealed class ModelError(string message) : Exception(message);

sealed class LocalAi(string root) {
    internal const ushort Port = 17425;
    internal const int MaxInput = 600 * 32000 + 44;
    internal const string DefaultVoice = "default";
    internal static readonly string[] Speech = ["omnivoice"];
    internal const string Nano = "fun-asr-nano-2512";
    internal static readonly string[] Text = ["qwen3-asr",Nano,"seaco-paraformer","whisper-large-v3"];
    internal sealed record Catalog(string[] Tts,string[] Asr,string Status);
    internal sealed record Settings(ushort Port, string Token) {
        public override string ToString() => $"LocalAI on port {Port}";
    }
    static readonly HttpClient Http = new(new HttpClientHandler {
        AllowAutoRedirect=false, UseProxy=false, UseCookies=false
    }) { Timeout = Timeout.InfiniteTimeSpan };
    string Config => Path.Combine(root,"model-center.bin");
    internal Settings? Load() {
        if(!File.Exists(Config))return null;
        var decoded=ProtectedData.Unprotect(File.ReadAllBytes(Config),null,DataProtectionScope.CurrentUser);
        try {return JsonSerializer.Deserialize<Settings>(decoded);}
        finally {CryptographicOperations.ZeroMemory(decoded);}
    }

    readonly SemaphoreSlim check=new(1);
    volatile Catalog catalog=new([],[],"尚未连接模型中心");
    long next;
    // The local management catalog is optional and can take seconds to
    // inspect installations. Never issue that request on a phone heartbeat.
    long nextInventory;
    HashSet<string> missing=[];
    internal static HashSet<string> MissingModels(JsonElement response) {
        var result=new HashSet<string>();
        foreach(var row in response.GetProperty("models").EnumerateArray()) {
            if(row.TryGetProperty("installed",out var installed) && installed.ValueKind==JsonValueKind.False &&
               row.TryGetProperty("model",out var model) && model.GetString() is string id)
                result.Add(id);
        }
        return result;
    }
    async Task<HashSet<string>?> ReadInventory(Settings settings) {
        try {
            using var timeout=new CancellationTokenSource(TimeSpan.FromSeconds(18));
            using var req=Request(settings,HttpMethod.Get,"models");
            req.RequestUri=new Uri(req.RequestUri!,"/api/model-setup/catalog");
            using var json=JsonDocument.Parse(await Send(req,1024*1024,timeout.Token));
            return MissingModels(json.RootElement);
        } catch(Exception e) when(e is ModelError or HttpRequestException or OperationCanceledException
            or JsonException or InvalidOperationException or KeyNotFoundException or IOException) {return null;}
    }
    internal async Task<Catalog> Refresh() {
        var settings=Load();
        if(settings!=null && Environment.TickCount64>=Interlocked.Read(ref nextInventory)) {
            var unavailable=await ReadInventory(settings);
            await check.WaitAsync();
            try {
                if(settings==Load()) {
                    Interlocked.Exchange(ref nextInventory,Environment.TickCount64+180000);
                    if(unavailable!=null){missing=unavailable; next=0;}
                }
            } finally {check.Release();}
        }
        return await Connect();
    }
    internal Catalog Current => catalog;
    internal async Task<Catalog> Connect(Settings? replacement=null,CancellationToken ct=default) {
        await check.WaitAsync(ct);
        try {
            if(replacement==null && Environment.TickCount64<next)return catalog;
            var settings=replacement??Load()??throw new ModelError("请在模型电脑配置 LocalAI");
            using var timeout=CancellationTokenSource.CreateLinkedTokenSource(ct);
            timeout.CancelAfter(TimeSpan.FromSeconds(4));
            using var req=Request(settings,HttpMethod.Get,"models");
            using var json=JsonDocument.Parse(await Send(req,1024*1024,timeout.Token));
            var ids=json.RootElement.GetProperty("data").EnumerateArray()
                .Select(x=>x.GetProperty("id").GetString()).ToHashSet();
            if(!Speech.Any(ids.Contains) && !Text.Any(ids.Contains))throw new ModelError("目录里没有支持的语音模型");
            var excluded=replacement==null ? missing : await ReadInventory(settings) ?? [];
            ids.ExceptWith(excluded);
            var tts=Speech.Where(ids.Contains).ToArray();
            var asr=Text.Where(ids.Contains).ToArray();
            var found=new Catalog(tts,asr,tts.Length+asr.Length==0?"请在模型电脑安装语音模型":"");
            if(replacement!=null) {
                var bytes=JsonSerializer.SerializeToUtf8Bytes(settings);
                try {Disk.Write(Config,ProtectedData.Protect(bytes,null,DataProtectionScope.CurrentUser));}
                finally {CryptographicOperations.ZeroMemory(bytes);}
                missing=excluded;
                Interlocked.Exchange(ref nextInventory,Environment.TickCount64+180000);
            }
            catalog=found;
            next=Environment.TickCount64+10000;
        } catch(Exception e) when(!ct.IsCancellationRequested) {
            var message=e is ModelError ? e.Message : "模型中心不可用，请检查本机端口、密钥与服务状态";
            if(replacement!=null)throw new ModelError(message);
            catalog=new([],[],message);
            next=Environment.TickCount64+3000;
        } finally {check.Release();}
        return catalog;
    }

    static HttpRequestMessage Request(Settings cfg,HttpMethod method,string path) {
        if(cfg.Port==0 || string.IsNullOrWhiteSpace(cfg.Token) || cfg.Token.Length>4096 || cfg.Token.Any(char.IsControl))
            throw new ModelError("请检查模型端口与密钥");
        var req=new HttpRequestMessage(method,$"http://127.0.0.1:{cfg.Port}/v1/{path}");
        req.Headers.Authorization=new AuthenticationHeaderValue("Bearer",cfg.Token);
        return req;
    }

    static async Task<byte[]> Send(HttpRequestMessage request,int limit,CancellationToken ct) {
        using var response=await Http.SendAsync(request,HttpCompletionOption.ResponseHeadersRead,ct);
        if(!response.IsSuccessStatusCode) {
            if((int)response.StatusCode is 500 or 502) {
                await using var failure=await response.Content.ReadAsStreamAsync(ct);
                var bytes=new byte[4096];
                var size=await failure.ReadAtLeastAsync(bytes,bytes.Length,false,ct);
                var detail=Encoding.UTF8.GetString(bytes,0,size);
                if(detail.Contains("资产目录缺失") || detail.Contains("backend not found"))
                    throw new ModelError("LocalAI 缺少模型文件或运行组件，请在模型电脑安装并测试所选模型");
            }
            throw new ModelError((int)response.StatusCode switch {
                401 or 403=>"LocalAI 鉴权失败，请在模型电脑更新密钥",
                409 or 429=>"模型中心繁忙，请稍后重试",
                413=>"选段超过模型中心限制，请缩短",
                _=>"模型中心拒绝或执行失败，请在电脑检查模型及工作流"
            });
        }
        if(response.Content.Headers.ContentLength>limit)throw new ModelError("模型结果过大");
        await using var source=await response.Content.ReadAsStreamAsync(ct);
        using var buffer=new MemoryStream();
        var block=new byte[65536];
        int count;
        while((count=await source.ReadAsync(block,ct))>0) {
            if(buffer.Length+count>limit)throw new ModelError("模型结果过大");
            buffer.Write(block,0,count);
        }
        return buffer.ToArray();
    }

    internal bool Accepts(Input i) => i.Kind switch {
        "tts"=>i.Voice==DefaultVoice && Current.Tts.Contains(i.Model),
        "text" or "captions"=>i.Voice=="" && i.Body.Length<=MaxInput && Current.Asr.Contains(i.Model),
        _=>false
    };

    public async Task<byte[]> Execute(Input input,CancellationToken ct) {
        var settings=Load()??throw new ModelError("模型中心未配置");
        if(input.Kind=="tts") {
            using var req=Request(settings,HttpMethod.Post,"audio/speech");
            // The center's global default can be a persistent OpenMAIC workflow.
            req.Content=JsonContent.Create(new {
                model=input.Model, input=Encoding.UTF8.GetString(input.Body), response_format="wav", workflow_profile="longform"
            });
            await req.Content.LoadIntoBufferAsync();
            var bytes=await Send(req,67108864,ct);
            if(bytes.Length<=44 || !bytes.AsSpan(0,4).SequenceEqual("RIFF"u8) ||
               !bytes.AsSpan(8,4).SequenceEqual("WAVE"u8))throw new ModelError("模型中心未返回有效 WAV");
            return bytes;
        }
        using var request=Request(settings,HttpMethod.Post,"audio/transcriptions");
        var form=new MultipartFormDataContent();
        request.Content=form;
        form.Add(new StringContent(input.Model),"model");
        form.Add(new StringContent("verbose_json"),"response_format");
        if(input.Model is "qwen3-asr" or Nano) {
            form.Add(new StringContent("zh"),"language");
            if(input.Kind=="captions")form.Add(new StringContent("word"),"timestamp_granularities[]");
        }
        bool timed=input.Kind=="captions";
        if(input.Model=="seaco-paraformer")form.Add(new StringContent(JsonSerializer.Serialize(new {sentence_timestamp=timed})),"parameters");
        if(input.Model=="whisper-large-v3")form.Add(new StringContent(JsonSerializer.Serialize(new {return_timestamps=timed})),"parameters");
        var audio=new ByteArrayContent(input.Body);
        audio.Headers.ContentType=new MediaTypeHeaderValue("audio/wav");
        form.Add(audio,"file","selected.wav");
        return Normalize(input,await Send(request,16*1024*1024,ct));
    }

    record Word(double start,double end,string text);
    record Cue(double start,double end,string text,string timing="original",
        [property:System.Text.Json.Serialization.JsonIgnore(Condition=System.Text.Json.Serialization.JsonIgnoreCondition.WhenWritingNull)] List<Word>? words=null);

    static bool Separator(char c)=>char.IsWhiteSpace(c)||char.IsPunctuation(c);
    static bool MatchUnit(string transcript,string token,ref int pos) {
        foreach(char c in token) {
            if(Separator(c))continue;
            while(pos<transcript.Length && Separator(transcript[pos]))pos++;
            if(pos>=transcript.Length || transcript[pos++]!=c)return false;
        }
        while(pos<transcript.Length && Separator(transcript[pos]))pos++;
        return true;
    }
    static bool Estimated(JsonElement row) =>
        row.TryGetProperty("estimated",out var estimated) && estimated.ValueKind==JsonValueKind.True;

    // Match supplied units to the punctuated transcript in order. Spaces and
    // punctuation have no independent clock. Never subdivide a timed word.
    static List<Cue>? Aligned(JsonElement obj,string transcript,double duration,string model,string script) {
        bool chinese=model=="seaco-paraformer";
        bool nativeNano=model==Nano && obj.TryGetProperty("timestamps",out var times) &&
            times.ValueKind==JsonValueKind.Array && times.GetArrayLength()>0;
        if(!obj.TryGetProperty(chinese||nativeNano?"timestamps":"words",out var rows) ||
           rows.ValueKind!=JsonValueKind.Array || rows.GetArrayLength() is <1 or >20000)return null;
        int pos=0;
        double previous=0;
        List<Cue> cues=[];
        List<Word> line=[];
        void Flush() {
            if(line.Count==0)return;
            cues.Add(new(line[0].start,line[^1].end,string.Concat(line.Select(w=>w.text)).Trim(),words:line));
            line=[];
        }
        foreach(var row in rows.EnumerateArray()) {
            JsonElement a,b;
            int from=pos;
            if(chinese) {
                while(pos<transcript.Length && Separator(transcript[pos]))pos++;
                if(pos==transcript.Length)return null;
                // FunASR supplies anonymous millisecond pairs. Accept only an
                // exact one-to-one match. Mixed tokens fall back to sentence_info.
                if(row.ValueKind!=JsonValueKind.Array || row.GetArrayLength()!=2)return null;
                a=row[0]; b=row[1];
                if(!Rune.TryGetRuneAt(transcript,pos,out var rune) || rune.Value<0x3400 || rune.Value>0x9fff)return null;
                pos+=rune.Utf16SequenceLength;
                while(pos<transcript.Length && Separator(transcript[pos]))pos++;
            } else {
                if(row.ValueKind!=JsonValueKind.Object || !row.TryGetProperty(nativeNano?"start_time":"start",out a) ||
                   !row.TryGetProperty(nativeNano?"end_time":"end",out b) ||
                   !(row.TryGetProperty(nativeNano?"token":"word",out var word)||row.TryGetProperty("text",out word)) ||
                   word.ValueKind!=JsonValueKind.String)return null;
                string token=word.GetString()!.Trim();
                if(token.Length==0)return null;
                // Native Nano can attach zero-length punctuation tokens.
                // The punctuation was retained from the transcript above.
                if(token.All(Separator))continue;
                if(Estimated(row) || !MatchUnit(transcript,token,ref pos))return null;
            }
            if(a.ValueKind!=JsonValueKind.Number || b.ValueKind!=JsonValueKind.Number ||
               !a.TryGetDouble(out var start) || !b.TryGetDouble(out var end))return null;
            if(chinese){start/=1000;end/=1000;}
            if(!double.IsFinite(start)||!double.IsFinite(end)||start<previous||end<=start||end>duration)return null;
            if(start-previous>=.6)Flush();
            string unit=Engines.DisplayText(transcript[from..pos],script);
            if(!unit.Any(c=>!Separator(c)))return null;
            line.Add(new(start,end,unit));
            if(line.Count>=20 || unit.IndexOfAny(['。','！','？','!','?','；','，',','])>=0)Flush();
            previous=end;
        }
        Flush();
        return pos==transcript.Length && cues.Count is >0 and <=5000 ? cues : null;
    }
    // JSON is a downloaded file, never injected into HTML. Keep Chinese as
    // UTF-8, and omit unavailable timing fields instead of sending nulls.
    static readonly JsonSerializerOptions TranscriptJson=new() {
        Encoder=System.Text.Encodings.Web.JavaScriptEncoder.Create(System.Text.Unicode.UnicodeRanges.All),
        DefaultIgnoreCondition=System.Text.Json.Serialization.JsonIgnoreCondition.WhenWritingNull
    };
    internal static byte[] Normalize(Input input,byte[] bytes) {
        using var json=JsonDocument.Parse(bytes);
        var obj=json.RootElement;
        var raw=obj.GetProperty("text").GetString()??"";
        var text=Engines.DisplayText(raw,input.Script);
        if(string.IsNullOrWhiteSpace(text))throw new ModelError("没有识别到语音，请检查选段");
        var result=JsonSerializer.SerializeToUtf8Bytes(new {text,segments=input.Kind=="captions"?Cues():null},TranscriptJson);
        if(result.Length>2097152)throw new ModelError("转写结果过长，请缩短选段");
        return result;

        // LocalAI's Chinese sentence_info is in milliseconds. Whisper's
        // transformer chunks use seconds. Never estimate missing cue times.
        List<Cue>? Cues() {
            bool ms=input.Model=="seaco-paraformer";
            bool whisper=input.Model=="whisper-large-v3";
            double duration=(input.Body.Length-44)/32000.0;
            if(input.Model is "qwen3-asr" or Nano || ms) {
                var timed=Aligned(obj,raw,duration,input.Model,input.Script);
                if(timed!=null)return timed;
            }
            // A sentence is not a word, even when both use seconds.
            if(!obj.TryGetProperty(whisper?"chunks":"segments",out var rows) ||
               rows.ValueKind!=JsonValueKind.Array || rows.GetArrayLength() is <1 or >5000)return null;
            List<Cue> cues=[];
            double previous=0;
            int pos=0;
            foreach(var row in rows.EnumerateArray()) {
                if(row.ValueKind!=JsonValueKind.Object || Estimated(row) || !row.TryGetProperty("text",out var value)
                    || value.ValueKind!=JsonValueKind.String)return null;
                // Sentence timestamps must cover the same transcript too. A
                // partial chunk list would otherwise silently drop captions.
                int from=pos;
                string token=value.GetString()!;
                if(token.All(Separator) || !MatchUnit(raw,token,ref pos))return null;
                JsonElement a,b;
                if(!whisper) {
                    if(!row.TryGetProperty("start",out a)||!row.TryGetProperty("end",out b))return null;
                } else {
                    if(!row.TryGetProperty("timestamp",out var ts)||ts.ValueKind!=JsonValueKind.Array||
                        ts.GetArrayLength()!=2)return null;
                    a=ts[0]; b=ts[1];
                }
                if(a.ValueKind!=JsonValueKind.Number || b.ValueKind!=JsonValueKind.Number ||
                    !a.TryGetDouble(out double start) || !b.TryGetDouble(out double end))return null;
                if(ms){start/=1000;end/=1000;}
                if(!double.IsFinite(start)||!double.IsFinite(end)||start<previous||end<=start||end>duration)return null;
                cues.Add(new(start,end,Engines.DisplayText(raw[from..pos].Trim(),input.Script)));
                previous=end;
            }
            return pos==raw.Length ? cues : null;
        }
    }
}
