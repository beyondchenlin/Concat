// SPDX-License-Identifier: AGPL-3.0-or-later
namespace BKCut.Phone;

sealed class CenterSettings : Form {
    public CenterSettings(LocalAi center) {
        Text="本机模型中心 · LocalAI";
        AutoSize=true;
        AutoSizeMode=AutoSizeMode.GrowAndShrink;
        FormBorderStyle=FormBorderStyle.FixedDialog;
        MaximizeBox=false;
        StartPosition=FormStartPosition.CenterParent;
        var stack=new FlowLayoutPanel{AutoSize=true,FlowDirection=FlowDirection.TopDown,
            Dock=DockStyle.Fill,Padding=new Padding(16),WrapContents=false};
        Controls.Add(stack);
        LocalAi.Settings? saved=null;
        try {saved=center.Load();} catch(Exception) { /* Let this user replace an unreadable credential. */ }
        var port=new NumericUpDown{Minimum=1,Maximum=65535,Value=saved?.Port??18082};
        var token=new TextBox{Width=410,UseSystemPasswordChar=true,MaxLength=4096,
            PlaceholderText=saved==null?"请填本机模型中心密钥":"已加密保存，留空沿用原密钥"};
        var apply=new Button{Text="测试目录并保存",AutoSize=true};
        var result=new Label{Text="仅同机回环访问，密钥不发给手机。",AutoSize=true};
        stack.Controls.AddRange([new Label{Text="本机地址 http://127.0.0.1 · 服务端口",AutoSize=true},
            port,new Label{Text="访问密钥",AutoSize=true},token,result,apply]);
        bool testing=false;
        FormClosing+=(_,e)=>{if(testing && e.CloseReason==CloseReason.UserClosing)e.Cancel=true;};
        apply.Click+=async (_,_)=>{
            testing=true;
            stack.Enabled=false;
            result.Text="正在核对密钥、模型目录和安装状态…";
            try {
                var secret=token.Text.Trim();
                if(secret=="" && saved?.Port==port.Value)secret=saved.Token;
                if(secret=="")throw new ModelError("请为当前端口填写密钥。");
                var state=await center.Connect(new LocalAi.Settings((ushort)port.Value,secret));
                MessageBox.Show(this,"目录验证通过。\n"+(state.Status!=""?state.Status:string.Join("、",state.Tts.Concat(state.Asr)))+
                    "\n实际可用性请通过试听和识别确认。","LocalAI");
                DialogResult=DialogResult.OK;
            } catch(ModelError e){result.Text=e.Message;}
            finally {testing=false;stack.Enabled=true;}
        };
    }
}
