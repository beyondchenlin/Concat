// SPDX-License-Identifier: AGPL-3.0-or-later
// Compile with JDK 17 and the Android SDK build-tools apksigner.jar.
import com.android.apksig.ApkSigner;
import com.android.apksig.ApkVerifier;
import java.awt.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import javax.swing.*;

public final class BkCutBetaSigner {
    static final String ALIAS = "bkcut-beta";
    static final String ID = "com.beyondchenlin.bkcut.beta";

    static String sha(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    // Passwords never enter command arguments, environment variables, files or logs.
    static char[] prompt(boolean create, String apkName) throws Exception {
        char[][] result = new char[1][];
        SwingUtilities.invokeAndWait(() -> {
            var owner = new JDialog();
            owner.setAlwaysOnTop(true);
            try {
                var first = new JPasswordField(30);
                var repeat = new JPasswordField(30);
                var panel = new JPanel(new GridLayout(0, 1, 4, 5));
                panel.add(new JLabel("BK CUT Beta    ·    " + ID));
                panel.add(new JLabel(apkName));
                panel.add(new JLabel(create ? "设置长期签名密码，至少 12 位，请用英文、数字或英文符号" : "请输入 BK CUT Beta 签名密码"));
                panel.add(first);
                if (create) {
                    panel.add(new JLabel("再次输入相同密码"));
                    panel.add(repeat);
                    panel.add(new JLabel("请自行保管密码。Google Drive 只备份加密密钥库。"));
                }
                while (true) {
                    if (JOptionPane.showConfirmDialog(owner, panel, "BK CUT Beta · 本机签名",
                            JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION) return;
                    char[] value = first.getPassword(), check = repeat.getPassword();
                    first.setText(""); repeat.setText("");
                    boolean valid = !create || (value.length >= 12 && Arrays.equals(value, check));
                    if (create) for (char c : value) valid &= c >= 32 && c <= 126;
                    Arrays.fill(check, '\0');
                    if (valid && value.length > 0) { result[0] = value; break; }
                    Arrays.fill(value, '\0');
                    JOptionPane.showMessageDialog(owner, "请检查密码长度、字符和两次输入是否一致。");
                }
            } finally { owner.dispose(); }
        });
        if (result[0] == null) throw new IOException("Cancelled");
        return result[0];
    }

    static void generate(Path store, char[] password) throws Exception {
        Path tmp = Files.createTempDirectory(store.getParent(), "enroll-");
        Path staged = tmp.resolve("key.p12");
        try {
            var tool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool.exe").toString(),
                "-genkeypair", "-storetype", "PKCS12", "-keystore", staged.toString(),
                "-alias", ALIAS, "-keyalg", "RSA", "-keysize", "4096", "-sigalg", "SHA256withRSA",
                "-validity", "15000", "-dname", "CN=BK CUT Beta, O=BK CUT")
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            try (var input = new OutputStreamWriter(tool.getOutputStream(), StandardCharsets.US_ASCII)) {
                for (int i = 0; i < 2; ++i) { input.write(password); input.write('\n'); }
            }
            if (tool.waitFor() != 0) throw new IOException("Key creation failed");
            load(staged, password);
            Files.move(staged, store);
        } finally {
            Files.deleteIfExists(staged);
            Files.deleteIfExists(tmp);
        }
    }

    static KeyStore load(Path file, char[] password) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(file)) { ks.load(input, password); }
        if (!ks.isKeyEntry(ALIAS)) throw new IOException("Wrong signing identity");
        return ks;
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 5) throw new IllegalArgumentException("unsigned.apk signed.apk key.p12 input-sha256 certificate-sha256|enroll");
        Path apk = Path.of(args[0]), output = Path.of(args[1]), store = Path.of(args[2]);
        boolean create = "enroll".equals(args[4]);
        if (Files.exists(output) || create == Files.exists(store)) throw new IOException("Check output or keystore path");
        if (!sha(Files.readAllBytes(apk)).equals(args[3])) throw new IOException("Input digest mismatch");
        if (new ApkVerifier.Builder(apk.toFile()).build().verify().isVerified()) throw new IOException("Already signed");
        UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
        char[] password = prompt(create, apk.getFileName().toString());
        try {
            if (create) generate(store, password);
            var ks = load(store, password);
            var cert = (X509Certificate)ks.getCertificate(ALIAS);
            String digest = sha(cert.getEncoded());
            if (!create && !digest.equalsIgnoreCase(args[4])) throw new IOException("Unexpected signing certificate");
            cert.checkValidity();
            System.out.println("certificate-sha256=" + digest);
            var signer = new ApkSigner.SignerConfig.Builder(ALIAS,
                (PrivateKey)ks.getKey(ALIAS, password), List.of(cert)).build();
            Arrays.fill(password, '\0');
            if (!sha(Files.readAllBytes(apk)).equals(args[3])) throw new IOException("Input changed");
            var builder = new ApkSigner.Builder(List.of(signer)).setInputApk(apk.toFile())
                .setOutputApk(output.toFile()).setDebuggableApkPermitted(false)
                .setV1SigningEnabled(false).setV2SigningEnabled(true)
                .setV3SigningEnabled(true).setV4SigningEnabled(false);
            builder.build().sign();
            var result = new ApkVerifier.Builder(output.toFile()).build().verify();
            if (!result.isVerified() || !result.isVerifiedUsingV2Scheme() || !result.isVerifiedUsingV3Scheme()
                || !result.getSignerCertificates().equals(List.of(cert))) throw new IOException("Verification failed");
            System.out.println("signed-sha256=" + sha(Files.readAllBytes(output)));
        } finally { Arrays.fill(password, '\0'); }
    }
}
