package app.concat.editor;

import app.concat.editor.material.HtmlSnippet;
import app.concat.editor.material.MaterialReasonException;
import app.concat.editor.material.MaterialSite;
import app.concat.editor.material.MaterialSourceParser;
import app.concat.editor.material.MaterialWorkTable;
import app.concat.editor.quickcut.BgmSortLogic;
import app.concat.editor.quickcut.BgmTrack;
import app.concat.editor.quickcut.CopyFileParser;
import app.concat.editor.quickcut.CopyImportResult;
import app.concat.editor.quickcut.CopyPack;
import app.concat.editor.quickcut.CopySortLogic;
import app.concat.editor.quickcut.TextLayoutFormatter;
import app.concat.editor.quickcut.TextWrapMode;
import kotlin.Pair;
import kotlin.Triple;

import java.net.URL;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;

public final class WorkbenchCoreLogicTest {
    private static int passed;

    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError("FAIL: " + label);
        passed++;
        System.out.println("PASS " + label);
    }

    public static void main(String[] args) throws Exception {
        testCopyFileParser();
        testTextLayoutFormatter();
        testMaterialSiteAndSecurity();
        testMaterialWorkTableSchema();
        testHtmlSnippet();
        testBgmSortLogic();
        testCopySortAndAudioDefaults();
        System.out.println("PASS_COUNT=" + passed);
    }

    private static void testCopySortAndAudioDefaults() {
        BgmTrack defaultBgm = new BgmTrack("d1", "背景音", "/d1.m4a", 30000L, "本地导入", false, false, 0, 1L, 0.25, 1.5);
        check("25%".equals(defaultBgm.getVolumePercentLabel()), "BGM default volume label is 25%");
        check(defaultBgm.getFadeOutSec() == 1.5, "BGM default fade-out is 1.5s");

        List<CopyPack> packs = java.util.Arrays.asList(
            new CopyPack("p1", "人设A.txt", java.util.Arrays.asList("句1"), 100L, false, false, 0),
            new CopyPack("p2", "人设B.txt", java.util.Arrays.asList("句2"), 200L, false, true, 1),
            new CopyPack("p3", "人设C.txt", java.util.Arrays.asList("句3"), 300L, false, false, 2)
        );
        List<CopyPack> pinned3 = CopySortLogic.INSTANCE.togglePin(packs, "p3");
        check("p3".equals(pinned3.get(0).getId()) && pinned3.get(0).getPinned(), "pinning copy pack moves it to top");
        List<CopyPack> pinned23 = CopySortLogic.INSTANCE.togglePin(pinned3, "p2");
        check("p2".equals(pinned23.get(0).getId()) && "p3".equals(pinned23.get(1).getId()), "second pinned copy pack sits ahead of first");
        List<CopyPack> swapped = CopySortLogic.INSTANCE.move(pinned23, "p2", 1);
        check("p3".equals(swapped.get(0).getId()) && "p2".equals(swapped.get(1).getId()) && "p1".equals(swapped.get(2).getId()),
            "copy pack move reorders within pinned group");
        List<CopyPack> bounded = CopySortLogic.INSTANCE.move(swapped, "p1", -1);
        check("p1".equals(bounded.get(2).getId()), "unpinned copy pack cannot cross pinned packs");
    }

    private static void testBgmSortLogic() {
        List<BgmTrack> init = java.util.Arrays.asList(
            new BgmTrack("a", "Track A", "/a.m4a", 30000L, "本地导入", false, false, 0, 100L, 0.25, 1.5),
            new BgmTrack("b", "Track B", "/b.m4a", 45000L, "本地导入", false, true, 1, 200L, 0.25, 1.5),
            new BgmTrack("c", "Track C", "/c.m4a", 60000L, "素材库音频", false, false, 2, 300L, 0.25, 1.5)
        );
        // Pin C -> C jumps to index 0
        List<BgmTrack> pinnedC = BgmSortLogic.INSTANCE.togglePin(init, "c");
        check("c".equals(pinnedC.get(0).getId()) && pinnedC.get(0).getPinned(), "pinning C places C at top");
        check("a".equals(pinnedC.get(1).getId()) && "b".equals(pinnedC.get(2).getId()), "unpinned order preserved after pin");

        // Pin B -> B jumps ahead of C (both pinned)
        List<BgmTrack> pinnedBC = BgmSortLogic.INSTANCE.togglePin(pinnedC, "b");
        check("b".equals(pinnedBC.get(0).getId()) && "c".equals(pinnedBC.get(1).getId()), "newly pinned B sits at index 0 ahead of C");

        // Move B down -> swaps with C inside pinned group, A stays unpinned at index 2
        List<BgmTrack> moved = BgmSortLogic.INSTANCE.move(pinnedBC, "b", 1);
        check("c".equals(moved.get(0).getId()) && "b".equals(moved.get(1).getId()) && "a".equals(moved.get(2).getId()),
            "moving B down reorders within pinned group without crossing unpinned items");

        // Moving unpinned A up must NOT cross into pinned group
        List<BgmTrack> bounded = BgmSortLogic.INSTANCE.move(moved, "a", -1);
        check("c".equals(bounded.get(0).getId()) && "b".equals(bounded.get(1).getId()) && "a".equals(bounded.get(2).getId()),
            "unpinned track cannot cross above pinned tracks");

        // Unpin C -> drops below pinned B
        List<BgmTrack> unpinned = BgmSortLogic.INSTANCE.togglePin(bounded, "c");
        check("b".equals(unpinned.get(0).getId()) && !unpinned.get(1).getPinned(), "unpinning C moves it below pinned B");
    }

    private static void testCopyFileParser() {
        byte[] badBom = {(byte) 0xef, (byte) 0xbb, (byte) 0xbf, (byte) 0xff};
        check(CopyFileParser.INSTANCE.parseBytes("bad.txt", badBom, false) instanceof CopyImportResult.BinaryRejected,
            "invalid UTF-8 after a BOM is not saved as replacement characters");
        byte[] oversized = new byte[8 * 1024 * 1024 + 1];
        java.util.Arrays.fill(oversized, (byte) 'x');
        check(CopyFileParser.INSTANCE.read("large.txt", new java.io.ByteArrayInputStream(oversized), false)
            instanceof CopyImportResult.BinaryRejected, "oversized text is rejected before parsing");
        oversized[0] = (byte) 0x89;
        oversized[1] = 'P';
        oversized[2] = 'N';
        oversized[3] = 'G';
        java.io.ByteArrayInputStream image = new java.io.ByteArrayInputStream(oversized);
        check(CopyFileParser.INSTANCE.read("overlay.png", image, false) instanceof CopyImportResult.ImageMedia
            && image.available() > 0, "large images are routed without buffering the whole file");
        // 1. UTF-8 numbered copy pack (人设.txt style)
        String numbered = "\uFEFF1. 第一条人设开场文案\n2、第二条核心观点文案\n3) 第三条结尾引导文案\n";
        CopyImportResult r1 = CopyFileParser.INSTANCE.parseBytes("人设.txt", numbered.getBytes(StandardCharsets.UTF_8), false);
        check(r1 instanceof CopyImportResult.TextPack, "UTF-8 BOM numbered text parsed as TextPack");
        CopyImportResult.TextPack tp1 = (CopyImportResult.TextPack) r1;
        check(tp1.getLines().size() == 3, "numbered copy split into 3 items");
        check("第一条人设开场文案".equals(tp1.getLines().get(0)), "stripped leading number prefix 1.");
        check("第二条核心观点文案".equals(tp1.getLines().get(1)), "stripped leading number prefix 2、");
        check("UTF-8".equals(tp1.getCharset()), "detected UTF-8 charset");

        // 2. GBK / GB18030 Chinese copy pack
        String gbkText = "早起三件事\n\n坚持拍短视频\n\n每天复盘数据";
        byte[] gbkBytes = gbkText.getBytes(Charset.forName("GB18030"));
        CopyImportResult r2 = CopyFileParser.INSTANCE.parseBytes("人设_gbk.txt", gbkBytes, false);
        check(r2 instanceof CopyImportResult.TextPack, "GBK text parsed as TextPack");
        CopyImportResult.TextPack tp2 = (CopyImportResult.TextPack) r2;
        check(tp2.getLines().size() == 3 && "早起三件事".equals(tp2.getLines().get(0)), "GBK blank-line split intact");
        check("GB18030".equals(tp2.getCharset()) || "GBK".equals(tp2.getCharset()), "detected GBK/GB18030 charset");

        // 3. PNG / JPEG / WebP must be detected as ImageMedia, never decoded as garbled text
        byte[] pngHeader = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0};
        CopyImportResult rPng = CopyFileParser.INSTANCE.parseBytes("cover.png", pngHeader, false);
        check(rPng instanceof CopyImportResult.ImageMedia && "png".equals(((CopyImportResult.ImageMedia) rPng).getKind()),
            "PNG magic bytes routed to ImageMedia");

        byte[] jpgHeader = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 16};
        CopyImportResult rJpg = CopyFileParser.INSTANCE.parseBytes("photo.jpg", jpgHeader, false);
        check(rJpg instanceof CopyImportResult.ImageMedia && "jpeg".equals(((CopyImportResult.ImageMedia) rJpg).getKind()),
            "JPEG magic bytes routed to ImageMedia");

        byte[] webpHeader = "RIFF\u0000\u0000\u0000\u0000WEBP".getBytes(StandardCharsets.ISO_8859_1);
        CopyImportResult rWebp = CopyFileParser.INSTANCE.parseBytes("sticker.webp", webpHeader, false);
        check(rWebp instanceof CopyImportResult.ImageMedia && "webp".equals(((CopyImportResult.ImageMedia) rWebp).getKind()),
            "WebP magic bytes routed to ImageMedia");

        // 4. Binary files (ZIP, PDF, MP4, NUL bytes) must be rejected cleanly
        CopyImportResult rZip = CopyFileParser.INSTANCE.parseBytes("archive.zip", new byte[]{'P', 'K', 3, 4, 0, 0}, false);
        check(rZip instanceof CopyImportResult.BinaryRejected, "ZIP rejected as BinaryRejected");

        CopyImportResult rPdf = CopyFileParser.INSTANCE.parseBytes("doc.pdf", "%PDF-1.7\n".getBytes(StandardCharsets.US_ASCII), false);
        check(rPdf instanceof CopyImportResult.BinaryRejected, "PDF rejected as BinaryRejected");

        CopyImportResult rMp4 = CopyFileParser.INSTANCE.parseBytes("clip.mp4", new byte[]{0, 0, 0, 24, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'}, false);
        check(rMp4 instanceof CopyImportResult.BinaryRejected, "MP4 ftyp rejected as BinaryRejected");

        CopyImportResult rNul = CopyFileParser.INSTANCE.parseBytes("weird.txt", new byte[]{'a', 'b', 0, 'c', 'd'}, false);
        check(rNul instanceof CopyImportResult.BinaryRejected, "NUL-containing blob rejected as BinaryRejected");
    }

    private static void testTextLayoutFormatter() {
        String sample = "每天拍一条短视频，其实最重要的不是设备多贵，而是持续输出！记住这句话。";
        String wrapped = TextLayoutFormatter.INSTANCE.wrapPreventLineStartPunctuation(sample, 16, null);
        String forbidden = "，。！？；：、）】》」』”’…—·,.!?;:)]}";
        for (String line : wrapped.split("\n")) {
            check(!line.isEmpty() && forbidden.indexOf(line.charAt(0)) < 0,
                "no forbidden line-start punctuation in line: " + line);
        }

        String byPunct = TextLayoutFormatter.INSTANCE.format(sample, TextWrapMode.PUNCTUATION, 12, null);
        check(byPunct.contains("\n"), "punctuation mode breaks clauses cleanly");

        String manual = TextLayoutFormatter.INSTANCE.format("第一行\r\n第二行", TextWrapMode.MANUAL, 12, null);
        check("第一行\n第二行".equals(manual), "manual mode preserves explicit newlines");

        Triple<Double, Double, Pair<Boolean, Boolean>> snapped = TextLayoutFormatter.INSTANCE.applyMagneticSnap(0.02, -0.01, 0.035);
        check(snapped.getFirst() == 0.0 && snapped.getSecond() == 0.0
                && snapped.getThird().getFirst() && snapped.getThird().getSecond(),
            "magnetic snap locks near-center offsets to (0, 0)");

        Triple<Double, Double, Pair<Boolean, Boolean>> unsnapped = TextLayoutFormatter.INSTANCE.applyMagneticSnap(0.25, -0.50, 0.035);
        check(unsnapped.getFirst() == 0.25 && unsnapped.getSecond() == -0.42
                && !unsnapped.getThird().getFirst() && !unsnapped.getThird().getSecond(),
            "outside threshold preserves X and clamps Y to -0.42");
    }

    private static void testMaterialSiteAndSecurity() throws Exception {
        check(MaterialSite.Companion.fromCode("dy") == MaterialSite.DY, "fromCode dy");
        check(MaterialSite.Companion.fromCode("抖音") == MaterialSite.DY, "fromCode 抖音");
        check(MaterialSite.Companion.fromCode("快手") == MaterialSite.KS, "fromCode 快手");
        check(MaterialSite.Companion.fromCode("小红书") == MaterialSite.XHS, "fromCode 小红书");
        check(MaterialSite.Companion.fromCode("Instagram") == MaterialSite.IG, "fromCode Instagram");

        // HTTPS domain allowlist enforcement
        check(MaterialSite.Companion.permitted(new URL("https://www.douyin.com/video/7312345678901234567"), MaterialSite.DY.getPageDomains()),
            "valid HTTPS douyin domain permitted");
        check(!MaterialSite.Companion.permitted(new URL("http://www.douyin.com/video/7312345678901234567"), MaterialSite.DY.getPageDomains()),
            "plaintext HTTP rejected");
        check(!MaterialSite.Companion.permitted(new URL("https://www.douyin.com.evil.example/video/123"), MaterialSite.DY.getPageDomains()),
            "spoofed suffix domain rejected");
        check(!MaterialSite.Companion.permitted(new URL("https://user:pass@www.douyin.com/video/123"), MaterialSite.DY.getPageDomains()),
            "userinfo URL rejected");

        // Work ID & profile extraction across all 4 platforms
        check("7312345678901234567".equals(MaterialSite.DY.extractWorkId(new URL("https://www.douyin.com/video/7312345678901234567"))),
            "DY video work ID extracted");
        check("3xabcde12345".equals(MaterialSite.KS.extractWorkId(new URL("https://www.kuaishou.com/short-video/3xabcde12345"))),
            "KS short-video work ID extracted");
        check("66a1b2c3000000001e01a2b3".equals(MaterialSite.XHS.extractWorkId(new URL("https://www.xiaohongshu.com/explore/66a1b2c3000000001e01a2b3"))),
            "XHS explore work ID extracted");
        check("C8xYz123AbC".equals(MaterialSite.IG.extractWorkId(new URL("https://www.instagram.com/reel/C8xYz123AbC/"))),
            "IG reel work ID extracted");

        MaterialSourceParser dyShare = new MaterialSourceParser("复制打开抖音 https://www.douyin.com/video/7312345678901234567 看看这个");
        check(dyShare.getSite() == MaterialSite.DY && "DY-7312345678901234567".equals(dyShare.getWorkKey()) && !dyShare.isProfile(),
            "MaterialSourceParser parses embedded DY share text");

        MaterialSourceParser dyProfile = new MaterialSourceParser("https://www.douyin.com/user/MS4wLjABAAAA12345");
        check(dyProfile.isProfile(), "MaterialSourceParser detects DY creator profile URL");

        boolean rejectedMulti = false;
        try {
            new MaterialSourceParser("https://www.douyin.com/video/111111111111111 https://www.douyin.com/video/222222222222222");
        } catch (Exception expected) {
            rejectedMulti = expected instanceof MaterialReasonException;
        }
        check(rejectedMulti, "MaterialSourceParser rejects multi-link paste");

        boolean rejectedUnknown = false;
        try {
            new MaterialSourceParser("https://example.com/video/123");
        } catch (Exception expected) {
            rejectedUnknown = expected instanceof MaterialReasonException;
        }
        check(rejectedUnknown, "MaterialSourceParser rejects unsupported host");
    }

    private static void testMaterialWorkTableSchema() {
        List<String> cols = MaterialWorkTable.INSTANCE.getCOLUMNS();
        List<String> keys = MaterialWorkTable.INSTANCE.getKEYS();
        check(cols.size() == 40, "WorkTable has exact 40 columns");
        check(keys.size() == 40, "WorkTable has exact 40 keys aligned with columns");
        check("标题".equals(cols.get(0)) && "总页数".equals(cols.get(39)), "WorkTable first & last column headers match");
        check("Download/BK CUT/".equals(MaterialWorkTable.EXPORT_DOWNLOAD_DIR), "export download dir uses BK CUT brand");
        check("Music/BK CUT/".equals(MaterialWorkTable.EXPORT_MUSIC_DIR), "export music dir uses BK CUT brand");
    }

    private static void testHtmlSnippet() {
        String html = "<html><head><title>测试 &amp; 标题</title>"
            + "<meta property=\"og:description\" content=\"一段 &quot;引用&quot; 描述\"/>"
            + "</head><body><script type=\"application/json\">{\"ok\":true}</script></body></html>";
        check("测试 & 标题".equals(HtmlSnippet.INSTANCE.title(html)), "HtmlSnippet extracts unescaped title");
        check("一段 \"引用\" 描述".equals(HtmlSnippet.INSTANCE.metaProperty(html, "og:description")), "HtmlSnippet extracts meta property");
        check(HtmlSnippet.INSTANCE.scripts(html).size() == 1
                && "application/json".equals(HtmlSnippet.INSTANCE.scripts(html).get(0).getType())
                && "{\"ok\":true}".equals(HtmlSnippet.INSTANCE.scripts(html).get(0).getData()),
            "HtmlSnippet extracts script type and body");
    }
}
