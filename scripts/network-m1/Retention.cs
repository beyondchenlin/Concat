// SPDX-License-Identifier: AGPL-3.0-or-later
using BKCut.Phone;
using System.Text.Json;

sealed class Retention : TimeProvider {
    DateTimeOffset now = DateTimeOffset.UtcNow;
    public override DateTimeOffset GetUtcNow() => now;
    public static void Verify(Engines engines) {
        if(Engines.DisplayText("圖書館 BK 123","Hans")!="图书馆 BK 123" ||
            Engines.DisplayText("图书馆","Hant")!="圖書館" || Engines.DisplayText("圖書館","")!="圖書館")
            throw new Exception("Chinese script mapping failed");
        Console.WriteLine("PASS: simplified, traditional and original text modes");
        var clock=new Retention();
        var directory=Directory.CreateTempSubdirectory("bkcut-m1-");
        string FileFor(Guid id,string ext) => Path.Combine(directory.FullName,id+ext);
        Guid Add(string state) {
            var id=Guid.NewGuid();
            var item=new Ticket("phone",Guid.NewGuid(),id,"digest","text","tiny",state,clock.now);
            Disk.Write(FileFor(id,".json"),JsonSerializer.SerializeToUtf8Bytes(item));
            if(state=="ready") Disk.Write(FileFor(id,".result"),[1]);
            return id;
        }
        static void Check(bool ok) { if(!ok)throw new Exception("retention failed"); }
        string State(Guid id)=>JsonSerializer.Deserialize<Ticket>(File.ReadAllBytes(FileFor(id,".json")))!.State;
        try {
            Guid first=Add("ready"),active=Add("running");
            for(int i=0;i<33;i++)Add("received");
            var jobs=new Jobs(directory.FullName,engines,clock);
            Check(State(active)=="interrupted" && jobs.Count==0);
            Check(jobs.Result("phone",first,false) is IFileHttpResult);
            clock.now=clock.now.AddHours(24);
            jobs.Sweep();
            Check(!File.Exists(FileFor(first,".result")) && State(first)=="expired");
            clock.now=clock.now.AddHours(24);
            jobs.Sweep();
            Check(!File.Exists(FileFor(first,".json")));
            Console.WriteLine("PASS: restored 35 receipts, interrupted crashed job, expired result at 24h, mapping at 48h");

            var locked=Add("ready");
            var other=Add("ready");
            var running=Add("running");
            using(var block=File.Open(FileFor(running,".json"),FileMode.Open,FileAccess.Read,FileShare.Read))
            using(var block2=File.Open(FileFor(locked,".json"),FileMode.Open,FileAccess.Read,FileShare.Read)) {
                jobs=new Jobs(directory.FullName,engines,clock);
                jobs.Stop("phone");
                Check(jobs.Unsaved==2 && jobs.Count==0 && State(other)=="cancelled");
                Check(jobs.Result("phone",locked,false) is IStatusCodeHttpResult {StatusCode:410});
                jobs.Stop();
            }
            jobs.Sweep();
            Check(jobs.Unsaved==0 && State(locked)=="cancelled" && State(running)=="interrupted");
            Console.WriteLine("PASS: locked receipts do not block cancellation, shutdown or retry");

            var phone=new Device(Disk.Random(),"First");
            var second=new Device(Disk.Random(),"Second");
            Disk.Write(Path.Combine(directory.FullName,"devices.json"),JsonSerializer.SerializeToUtf8Bytes(new[]{phone,second}));
            var service=new Service(directory.FullName,engines);
            Check(service.Devices.Length==2);
            using(var block=File.Open(Path.Combine(directory.FullName,"grants",phone.Id+".json"),FileMode.Open,FileAccess.Read,FileShare.None)) {
                service.Revoke(phone);
                Check(!service.Blocked && service.Devices.Single()==second);
                Check(new Service(directory.FullName,engines).Devices.Single()==second);
            }
            Console.WriteLine("PASS: authorization migration, locked grant revoked across restart, other phone preserved");
        } finally { directory.Delete(true); }
    }
}
