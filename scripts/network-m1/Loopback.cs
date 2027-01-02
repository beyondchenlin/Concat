// SPDX-License-Identifier: AGPL-3.0-or-later
// Test host only. No production listener or real user profile.
using BKCut.Phone;
using System.Net;

string root=Path.GetFullPath(args[0]);
if(Path.GetFileName(root)!="bkcut-sync-test-data" ||
    File.ReadAllText(Path.Combine(root,".bkcut-sync-test")).Trim()!="BK CUT isolated sync data v1") return;
Environment.SetEnvironmentVariable("BK_CUT_SYNC_TEST_ROOT",root);
LocalAi? center=null;
if(args.Length==3 && args[2]=="localai") {
    center=new LocalAi(root);
    await center.Connect(new LocalAi.Settings(ushort.Parse(args[1]),Console.ReadLine()??""));
}
var engines=new Engines(args[1],root,root,center);
if(args.Length==3 && args[2]=="retention") {
    Retention.Verify(engines);
    dynamic manager=Activator.CreateInstance(Type.GetTypeFromCLSID(
        new Guid("DCB00C01-570F-4A9B-8D69-199FDBA5723B"),true)!)!;
    var ids=System.Net.NetworkInformation.NetworkInterface.GetAllNetworkInterfaces().Select(n=>n.Id).ToArray();
    foreach(dynamic connection in manager.GetNetworkConnections()) {
        var id=Adapters.Id((object)connection);
        if(!ids.Any(i=>Guid.TryParse(i,out var g) && g==id))throw new Exception("Unknown adapter");
        Console.WriteLine("PASS: Windows adapter matched, profile category "+connection.GetNetwork().GetCategory());
    }
    return;
}
// The parallel fixture must never stop or revoke devices on the phone soak host.
var parallel=Directory.GetParent(root)?.Name=="parallel";
var service=new Service(root,engines);
var app=await service.Start(parallel ? IPAddress.Parse("127.0.0.2") : IPAddress.Loopback);
Console.WriteLine("Listening on loopback.");
async Task Ready() {
    if(center!=null) { Console.WriteLine("Ready. LocalAI"); return; }
    await engines.Warmup();
    Console.WriteLine($"Ready. ASR {engines.Asr}, TTS {engines.Tts}");
}
_=Ready();
var action=Path.Combine(root,"action");
while(!app.Lifetime.ApplicationStopping.IsCancellationRequested) {
    if(File.Exists(action)) {
        // Windows can expose the path while the controller still has it open.
        // Leave the command intact for the next tick on a sharing violation.
        string command;
        try {
            command=File.ReadAllText(action).Trim();
            File.Delete(action);
        } catch(IOException) {
            await Task.Delay(100);
            continue;
        }
        if(command=="stop") break;
        if(parallel && command is "measure" or "sample") {
            // Diagnostic control only. Never force GC on the Android endurance listener.
            using var process=System.Diagnostics.Process.GetCurrentProcess();
            string Snapshot() {
                process.Refresh();
                return $"handles={process.HandleCount} privateKiB={process.PrivateMemorySize64/1024} managedKiB={GC.GetTotalMemory(false)/1024} gen0={GC.CollectionCount(0)} gen2={GC.CollectionCount(2)}";
            }
            if(command=="sample") Console.WriteLine($"sample {Snapshot()}");
            else {
                Console.WriteLine($"before {Snapshot()}");
                GC.Collect();
                GC.WaitForPendingFinalizers();
                GC.Collect();
                Console.WriteLine($"after {Snapshot()}");
            }
            File.WriteAllText(Path.Combine(root,"measured"),"done");
        }
        if(command=="revoke")foreach(var d in service.Devices)service.Revoke(d);
        if(parallel && command.StartsWith("revoke:",StringComparison.Ordinal))
            service.Revoke(service.Devices.Single(d=>d.Id==command[7..]));
        if(service.Code!=null && command==service.Code)service.Approve(service.Pending);
    }
    File.WriteAllText(Path.Combine(root,"pending"),service.Code??"");
    await Task.Delay(250);
}
service.Stop();
await app.StopAsync();
