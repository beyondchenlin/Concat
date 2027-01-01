// SPDX-License-Identifier: AGPL-3.0-or-later
// Called by the isolated Windows Beta launcher after it validates the profile.
// Only seed a new profile. Removing a model in Settings must be permanent.
using System;
using System.IO;
using System.Security.Cryptography;

internal static class SenseSeed {
    const string Id = "sensevoice-small-int8";
    static void CopyVerified(string src, string dst, string name, string hash) {
        string dest = Path.Combine(dst, name);
        File.Copy(Path.Combine(src, name), dest, false);
        using (var file = File.OpenRead(dest))
        using (var sha = SHA256.Create()) {
            if (BitConverter.ToString(sha.ComputeHash(file)).Replace("-", "") != hash)
                throw new IOException("Invalid SenseVoice asset: " + name);
        }
    }

    public static void Install(string program, string profile, Action<string> checkDir) {
        string bundled = Path.Combine(program, "speech", Id);
        string models = Path.Combine(profile, "whisper-models");
        checkDir(models);
        string final = Path.Combine(models, Id);
        if (Directory.Exists(final) || !Directory.Exists(bundled)) return;
        string temp = Path.Combine(models, ".seed-" + Guid.NewGuid().ToString("N"));
        checkDir(temp);
        try {
            CopyVerified(bundled, temp, "sensevoice.int8.onnx",
                "C71F0CE00BEC95B07744E116345E33D8CBBE08CEF896382CF907BF4B51A2CD51");
            CopyVerified(bundled, temp, "sensevoice.tokens.txt",
                "F449EB28DC567533D7FA59BE34E2ABCA8784F771850C78A47FB731A31429A1DC");
            File.WriteAllText(Path.Combine(temp, "verified-v1"), Id);
            Directory.Move(temp, final);
        } catch (Exception e) {
            if (!(e is IOException) && !(e is UnauthorizedAccessException)) throw;
            // Low disk space or damaged payload should not block editing.
            Console.Error.WriteLine("SenseVoice setup: " + e.Message);
            try {
                foreach (string name in new[]{"verified-v1","sensevoice.int8.onnx","sensevoice.tokens.txt"})
                    File.Delete(Path.Combine(temp, name));
                Directory.Delete(temp, false);
            } catch (IOException) {
            } catch (UnauthorizedAccessException) {
            }
        }
    }
}
