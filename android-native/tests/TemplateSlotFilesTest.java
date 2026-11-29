package app.concat.editor.ui.projects;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

/** Real filesystem tests of the production filename helper, without Android. */
public final class TemplateSlotFilesTest {
    private static int passed;
    private interface Checked { void run() throws Exception; }
    private static void test(String name, Checked check) throws Exception {
        check.run(); passed++; System.out.println("passed: " + name);
    }
    private static void equal(Object expected, Object actual) {
        if (!expected.equals(actual)) throw new AssertionError(expected + " != " + actual);
    }
    private static void check(boolean value) { if (!value) throw new AssertionError(); }
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("bkcut-template-names-");
        try {
            test("observed filename has no internal prefix", () -> {
                File file=TemplateSlotFiles.create(root.toFile(),0,"R12-landscape.mp4");
                equal("R12-landscape.mp4",file.getName()); check(file.isFile());
            });
            test("unicode spaces and supplementary characters are preserved", () -> {
                File file=TemplateSlotFiles.create(root.toFile(),1,"旅行 素材 \ud83c\udfac.mp4");
                equal("旅行 素材 \ud83c\udfac.mp4",file.getName()); check(file.isFile());
            });
            test("identically named slots keep independent bytes", () -> {
                File first=TemplateSlotFiles.create(root.toFile(),2,"same.mp4");
                File second=TemplateSlotFiles.create(root.toFile(),3,"same.mp4");
                Files.writeString(first.toPath(),"first");Files.writeString(second.toPath(),"second");
                equal("first",Files.readString(first.toPath()));equal("second",Files.readString(second.toPath()));
                equal(first.getName(),second.getName());check(!first.getParentFile().equals(second.getParentFile()));
            });
            test("reusing a slot refuses to replace prior media", () -> {
                boolean failed=false;
                try {TemplateSlotFiles.create(root.toFile(),2,"replacement.mp4");} catch(IOException expected){failed=true;}
                check(failed);equal("first",Files.readString(root.resolve("slot-2/same.mp4")));
                check(!root.resolve("slot-2/replacement.mp4").toFile().exists());
            });
            test("provider path syntax remains a single owned leaf", () -> {
                File file=TemplateSlotFiles.create(root.toFile(),4,"../folder\\escape:*.mp4");
                equal(root.resolve("slot-4").toRealPath(),file.toPath().toRealPath().getParent());
                check(!file.getName().contains("/") && !file.getName().contains("\\") && !file.getName().contains(":"));
            });
            test("null empty and dot names cannot address a directory", () -> {
                for(String value:new String[]{null,""," ",".","..","... "}) equal("media",TemplateSlotFiles.leafName(value));
            });
            test("controls and malformed surrogates are neutralized", () -> {
                equal("a_b_c_.mp4",TemplateSlotFiles.leafName("a\u0000b\nc\ud800.mp4"));
            });
            test("reserved portable leaf names are made usable", () -> {
                equal("_CON.mp4",TemplateSlotFiles.leafName("CON.mp4"));
                equal("_lpt1.wav",TemplateSlotFiles.leafName("lpt1.wav"));
            });
            test("valid extension case and spaces remain unchanged", () -> {
                equal("Trip final.MOV",TemplateSlotFiles.leafName("Trip final.MOV"));
            });
            test("oversized UTF-8 leaf is refused before making a slot", () -> {
                equal(255,TemplateSlotFiles.leafName("x".repeat(251)+".mp4").getBytes(StandardCharsets.UTF_8).length);
                boolean failed=false;
                try {TemplateSlotFiles.create(root.toFile(),5,"旅".repeat(84)+".mp4");} catch(IOException expected){failed=true;}
                check(failed);check(!root.resolve("slot-5").toFile().exists());
            });
            System.out.println("passed:"+passed);
        } finally {
            try(var paths=Files.walk(root)){for(Path path:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(path);}
        }
    }
}
