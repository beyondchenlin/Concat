// SPDX-License-Identifier: AGPL-3.0-or-later
using System.Diagnostics;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Text;

namespace BKCut.Phone;

static class Program {
    [STAThread]
    public static void Main(string[] args) {
        if(args is ["--localai"] or []) {
            ApplicationConfiguration.Initialize();
            var home=Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),"BK-CUT-LocalAI");
            using var wake=new EventWaitHandle(false,EventResetMode.AutoReset,@"Local\BKCutModelCenter",out var primary);
            if(!primary){wake.Set();return;}
            try {
                Directory.CreateDirectory(home);
                var engines=new Engines("",home,home,new LocalAi(home));
                var window=new Panel(home,engines,null,wake,null);
                window.Show();
                Application.Run();
            } catch(Exception) {
                MessageBox.Show("模型连接器启动失败，请检查本机用户目录和证书。","BK CUT · LocalAI");
            }
            return;
        }
        using var bridge=Bridge.Take(args.Length==5 ? args[3] : "");
        if(args.Length!=5 || !int.TryParse(args[0],out int pid)) return;
        var owner=Process.GetProcessById(pid);
        if(!string.Equals(owner.MainModule?.FileName,args[1],StringComparison.OrdinalIgnoreCase)) return;
        ApplicationConfiguration.Initialize();
        var root=Path.Combine(args[2],"phone");
        Directory.CreateDirectory(root);
        var name=@"Local\BKCutPhone"+Disk.Hash(Encoding.UTF8.GetBytes(root));
        using var show=new EventWaitHandle(false,EventResetMode.AutoReset,name,out var first);
        var open=args[4]=="settings";
        if(!first) { if(open) show.Set(); return; }
        try {
            var panel=new Panel(root,new Engines(args[1],args[2],args[3]),owner,show,bridge);
            if(open) panel.Show();
            Application.Run();
        } catch(Exception) {
            if(open) MessageBox.Show("无法启动手机协同，请检查用户目录、证书和安装文件。","BK CUT");
        }
    }
}

sealed class Panel : Form {
    readonly CheckBox enabled=new(){Text="允许手机使用本机算力（仅专用网络）",AutoSize=true};
    readonly Label status=new(){AutoSize=true};
    readonly Label models=new(){AutoSize=true};
    readonly Label invite=new(){AutoSize=true};
    readonly Button approve=new(){Text="核对一致，允许",AutoSize=true};
    readonly Button qr=new(){Text="显示局域网配对二维码",AutoSize=true,Enabled=false};
    readonly Button reject=new(){Text="拒绝",AutoSize=true};
    readonly Button revoke=new(){Text="撤销所选授权",AutoSize=true};
    readonly ListBox list;
    readonly System.Windows.Forms.Timer timer=new(){Interval=500};
    readonly Service service;
    readonly string flag;
    readonly Engines engines;
    readonly Process? owner;
    readonly EventWaitHandle show;
    WebApplication? server;
    Discovery? ad;
    IPAddress? active;
    bool refreshing;
    bool busy,quit,changed=true,checkingModels;
    int ticks;
    public Panel(string root,Engines engines,Process? owner,EventWaitHandle show,Bridge? bridge) {
        this.owner=owner; this.show=show; this.engines=engines;
        service=new Service(root,engines,bridge);
        flag=Path.Combine(root,"enabled");
        Text="BK CUT  ·  手机协同";
        AutoSize=true; AutoSizeMode=AutoSizeMode.GrowAndShrink;
        FormBorderStyle=FormBorderStyle.FixedDialog;
        MaximizeBox=false; StartPosition=FormStartPosition.CenterScreen;
        var column=new FlowLayoutPanel {FlowDirection=FlowDirection.TopDown,AutoSize=true,
            WrapContents=false,Padding=new Padding(18),Dock=DockStyle.Fill};
        Controls.Add(column);
        var standalone=engines.Center!=null;
        list=standalone ? new ListBox() : new CheckedListBox{CheckOnClick=true};
        list.Width=410;
        list.Height=90;
        list.DisplayMember="Display";
        if(standalone) {
            Text="BK CUT · LocalAI 模型连接器";
            enabled.Text="允许已配对手机使用语音服务（仅专用网络）";
            var settings=new Button {Text="配置 / 测试 LocalAI", AutoSize=true};
            settings.Click+=(_,_)=>{
                if(enabled.Checked || server!=null) {
                    MessageBox.Show(this,"请先关闭语音服务并等待停止，再更改模型中心配置。");return;
                }
                using var dialog=new CenterSettings(engines.Center!);
                if(dialog.ShowDialog(this)==DialogResult.OK)_=RefreshModels();
            };
            column.Controls.AddRange([new Label{Text="仅处理配音、转文字和字幕。工程和素材同步请单独连接。",AutoSize=true},settings]);
        }
        column.Controls.AddRange([enabled,status,models,qr,
            new Label{Text="请在手机「模型中心与网络服务」选择本机。两端核对码一致后允许。",AutoSize=true},
            invite,approve,reject,new Label{Text=standalone?"已授权手机 · 仅语音服务":"已授权手机 · 勾选允许同步素材库",AutoSize=true},list,revoke]);
        foreach(Control c in column.Controls) c.Margin=new Padding(4,5,4,5);
        enabled.Checked=File.Exists(flag);
        qr.Click+=(_,_)=>{
            if(active is null || server is null)return;
            // This is only a discovery hint. Never put an access credential
            // into the QR, and never approve the phone on the user's behalf.
            var payload=System.Text.Json.JsonSerializer.Serialize(new {
                kind="bkcut-lan-pair",version=1,address=$"{active}:{service.ListenPort}",pin=service.Pin
            });
            using var generator=new QRCoder.QRCodeGenerator();
            using var data=generator.CreateQrCode(payload,QRCoder.QRCodeGenerator.ECCLevel.M);
            using var png=new QRCoder.PngByteQRCode(data);
            using var stream=new MemoryStream(png.GetGraphic(6));
            using var image=Image.FromStream(stream);
            using var popup=new Form { Text="BK CUT · 扫码后关闭此窗口，在两端核对代码",
                StartPosition=FormStartPosition.CenterParent,ClientSize=image.Size,
                MaximizeBox=false,MinimizeBox=false,FormBorderStyle=FormBorderStyle.FixedDialog };
            popup.Controls.Add(new PictureBox {Image=image,Dock=DockStyle.Fill,SizeMode=PictureBoxSizeMode.Zoom});
            popup.ShowDialog(this);
        };
        enabled.CheckedChanged+=(_,_)=>{
            try {
                if(enabled.Checked) Disk.Write(flag,[1]); else File.Delete(flag);
                changed=true;
            } catch(IOException) {status.Text="无法保存，请检查磁盘空间";enabled.Checked=File.Exists(flag);}
        };
        if(list is CheckedListBox permissions) permissions.ItemCheck+=(_,e)=>{
            if(standalone || refreshing || list.Items[e.Index] is not Device d)return;
            try {service.SetSync(d.Id,e.NewValue==CheckState.Checked);}
            catch(Exception error) when(error is IOException or UnauthorizedAccessException){
                e.NewValue=CheckState.Unchecked;
                MessageBox.Show(this,"授权未能保存，请检查磁盘空间和权限。","手机协同");
            }
        };
        approve.Click+=(_,_)=>{
            try { service.Approve(invite.Text); }
            catch(Exception e) when(e is IOException or UnauthorizedAccessException) {
                MessageBox.Show(this,"未能保存授权，请检查目录权限与空间。","手机协同");
            }
        };
        reject.Click+=(_,_)=>service.Reject();
        revoke.Click+=(_,_)=>{
            if(list.SelectedItem is not Device d)return;
            try { service.Revoke(d); }
            catch(Exception e) when(e is IOException or UnauthorizedAccessException) {
                changed=true;
                MessageBox.Show(this,"撤权未写入磁盘，已暂停接单。请恢复目录权限或可用空间，重启前确认撤权成功。","手机协同");
            }
        };
        FormClosing+=(_,e)=>{if(!quit && e.CloseReason==CloseReason.UserClosing && enabled.Checked && !standalone){e.Cancel=true;Hide();}
            else if(!quit){e.Cancel=true;Hide();quit=true;}};
        timer.Tick+=async (_,_)=>await UpdateService();
        timer.Start();
    }
    static string ModelName(string id) => id switch {
        "qwen-17"=>"Qwen 1.7B","qwen-06"=>"Qwen 0.6B",
        "small"=>"Whisper Small","base"=>"Whisper Base",_=>"Whisper Tiny"
    };
    async Task RefreshModels() {
        if(checkingModels)return;
        checkingModels=true;
        try {
            if(engines.Center is LocalAi center) {
                var state=await center.Refresh();
                if(!quit)models.Text=state.Status!=""?state.Status:
                    $"LocalAI 目录 · 配音 {state.Tts.Length} 个 / 识别 {state.Asr.Length} 个（推理需实测）";
                return;
            }
            static string List(string[] models,string missing) =>
                models.Length==0 ? missing : string.Join("、",models.Select(ModelName));
            await engines.Warmup();
            var text=await Task.Run(()=>"配音 · "+List(engines.SpeechModels,"缺少模型或组件")+
                "\n转写 · "+List(engines.RecognitionModels,"未安装"));
            if(!quit)models.Text=text;
        } catch(Exception) { if(!quit)models.Text="模型校验失败，请检查模型文件后重启协同服务。"; }
        finally { checkingModels=false; }
    }

    async Task CloseListener() {
        var listener=server;
        server=null;
        active=null;
        try { service.Stop(); }
        finally {
            try { ad?.Dispose(); ad=null; }
            finally {
                if(listener!=null) {
                    try { await listener.StopAsync(TimeSpan.FromSeconds(2)); }
                    finally { await listener.DisposeAsync(); }
                }
            }
        }
    }
    async Task UpdateService() {
        if(busy)return;
        busy=true;
        try {
            if(owner?.HasExited==true) quit=true;
            if(show.WaitOne(0)) { Show(); Activate(); }
            if(quit || changed || ticks%4==0) {
                changed=false;
                var target=enabled.Checked&&!quit&&!service.Blocked ? PrivateAddress() : null;
                if(server!=null && !Equals(active,target)) await CloseListener();
                if(service.Blocked) {
                    try { service.RetryRevocations(); changed=true; }
                    catch(Exception) {
                        status.Text="撤权尚未保存，已暂停接单，请恢复目录写入权限。";
                        if(!quit)return;
                    }
                }
                if(quit) { timer.Stop(); Application.Exit(); return; }
                if(server==null && target!=null) {
                    server=await service.Start(target);
                    active=target;
                }
                if(server!=null && target!=null && (ad==null || ad.Failed && ticks%60==0)) {
                    ad?.Dispose();
                    ad=new Discovery(target,service.Pin[..8],service.ListenPort);
                }
                qr.Enabled=server!=null && active!=null;
                status.Text=server!=null ? $"{service.Name}    {active}:{service.ListenPort}    {ad?.Status}" :
                    enabled.Checked ? "未找到专用网络，请检查 Windows 网络配置。" : "已关闭";
            }
            if(ticks++%60==0) {
                service.Sweep();
                _=RefreshModels();
            }
            if(engines.Center==null && checkingModels && engines.Preparation() is { Checking:true, Current: {} id } progress)
                models.Text=$"模型预热中 · 正在校验 {ModelName(id)}（第 {progress.Done+1}/{progress.Total} 项）\n完成后手机会自动刷新。";
            if(service.Unsaved>0)status.Text="部分任务状态写入失败，请检查存储空间。";
            var pending=service.Pending;
            invite.Text=pending??"等待手机发起配对（有效期 2 分钟）";
            approve.Enabled=reject.Enabled=pending!=null;
            var devices=service.Devices;
            if(!devices.SequenceEqual(list.Items.Cast<Device>())) {
                var selectedId=(list.SelectedItem as Device)?.Id;
                refreshing=true;
                try {
                    list.Items.Clear();
                    foreach(var d in devices) {
                        if(list is CheckedListBox grants)grants.Items.Add(d,d.AllowMaterialSync);
                        else list.Items.Add(d);
                    }
                    list.SelectedIndex=Array.FindIndex(devices,d=>d.Id==selectedId);
                } finally {refreshing=false;}
            }
            revoke.Enabled=list.SelectedIndex>=0;
        } catch(Exception) { status.Text=$"启动或写入失败，请检查端口 {service.ListenPort}、专用网络与磁盘空间。"; }
        finally { busy=false; }
    }

    static IPAddress? PrivateAddress() {
        try {
            var type=Type.GetTypeFromCLSID(new Guid("DCB00C01-570F-4A9B-8D69-199FDBA5723B"),true)!;
            dynamic manager=Activator.CreateInstance(type)!;
            foreach(dynamic conn in manager.GetNetworkConnections()) {
                if((int)conn.GetNetwork().GetCategory()!=1) continue;
                var id=Adapters.Id((object)conn);
                foreach(var nic in NetworkInterface.GetAllNetworkInterfaces()) {
                    if(nic.OperationalStatus!=OperationalStatus.Up || !Guid.TryParse(nic.Id,out var guid) || guid!=id) continue;
                    foreach(var a in nic.GetIPProperties().UnicastAddresses) {
                        if(a.Address.AddressFamily!=AddressFamily.InterNetwork) continue;
                        byte[] b=a.Address.GetAddressBytes();
                        if(b[0]==10 || b[0]==192 && b[1]==168 || b[0]==172 && b[1] is >=16 and <=31)
                            return a.Address;
                    }
                }
            }
        } catch(Exception) {}
        return null;
    }
}

// Windows DNS-SD, scoped to the selected private adapter. The native callback
// outlives the settings window and may run after a network transition.
sealed class Discovery : IDisposable {
    [UnmanagedFunctionPointer(CallingConvention.Winapi)]
    delegate void Callback(uint status,nint context,nint instance);
    [StructLayout(LayoutKind.Sequential)]
    struct Request {
        public uint Version,Index;
        public nint Instance,Completed,Context,Credentials;
        public int Unicast;
    }
    [DllImport("dnsapi.dll",CharSet=CharSet.Unicode,ExactSpelling=true)]
    static extern nint DnsServiceConstructInstance(string service,string host,ref uint ip,nint ipv6,
        ushort port,ushort priority,ushort weight,uint count,nint keys,nint values);
    [DllImport("dnsapi.dll")] static extern uint DnsServiceRegister(ref Request request,nint cancel);
    [DllImport("dnsapi.dll")] static extern uint DnsServiceDeRegister(ref Request request,nint cancel);
    [DllImport("dnsapi.dll")] static extern void DnsServiceFreeInstance(nint instance);
    static readonly Callback Done=Complete;
    static readonly System.Collections.Concurrent.ConcurrentDictionary<nint,Discovery> Live=new();
    static int next;
    Request request;
    bool closing,registered;
    volatile string status="可手动连接";
    volatile bool failed;
    public bool Failed=>failed;
    public string Status=>status;
    public Discovery(IPAddress address,string id,ushort port) {
        var nic=NetworkInterface.GetAllNetworkInterfaces().First(n=>n.GetIPProperties().UnicastAddresses.Any(a=>a.Address.Equals(address)));
        var ip=BitConverter.ToUInt32(address.GetAddressBytes());
        var instance=DnsServiceConstructInstance($"BK-CUT-{(port==LocalAi.Port?"LocalAI":"v1")}-{id}._bkcut-gen._tcp.local.",
            $"{Environment.MachineName}.local.",ref ip,0,port,0,0,0,0,0);
        if(instance==0){failed=true;return;}
        request=new Request{Version=1,Index=(uint)nic.GetIPProperties().GetIPv4Properties().Index,
            Instance=instance,Completed=Marshal.GetFunctionPointerForDelegate(Done),Context=Interlocked.Increment(ref next)};
        Live[request.Context]=this;
        if(DnsServiceRegister(ref request,0)!=9506) { failed=true; Free(); }
    }
    static void Complete(uint error,nint context,nint instance) {
        if(!Live.TryGetValue(context,out var ad))return;
        lock(ad) {
            if(error!=0 || ad.registered){ad.failed=true;ad.Free();return;}
            ad.registered=true;
            ad.status="已开启发现";
            if(ad.closing)ad.Dispose();
        }
    }
    void Free() {
        if(Live.TryRemove(request.Context,out _))DnsServiceFreeInstance(request.Instance);
    }
    public void Dispose() {
        lock(this) {
            closing=true;
            if(registered && DnsServiceDeRegister(ref request,0)!=9506)Free();
        }
    }
}
