package app.concat.editor.ui.editor;
public final class CaptionDisplayTextTest {
    private static int count;
    private static void eq(String in,String want) {
        String out=CaptionDisplayText.clean(in);
        if (!want.equals(out)) throw new AssertionError(in+" => "+out+" != "+want);
        count++;
    }
    public static void main(String[] args) {
        eq("大家好，今天我们聊聊血糖。","大家好 今天我们聊聊血糖");
        eq("为什么会出现这种情况？！","为什么会出现这种情况");
        eq("饮食、运动、睡眠都很重要。","饮食 运动 睡眠都很重要");
        eq("你知道吗？其实并不是这样！","你知道吗 其实并不是这样");
        eq("  ！！你好，，，  世界！   ","你好 世界");
        eq("血糖6.5，比例12.5%。","血糖6.5 比例12.5%");
        eq("血糖6.5%。","血糖6.5%");
        eq("2026-12-01，12:30。","2026-12-01 12:30");
        eq("3–5次，-2℃。","3–5次 -2℃");
        eq("don't stop，version 1.2.3.","don't stop version 1.2.3");
        eq("“你好”！","你好");
        eq("一、二；三：四。","一 二 三 四");
        eq("！？……","");eq("","");eq(null,"");
        eq("今天　明天\n后天","今天 明天 后天");
        eq("😀，你好。","😀 你好");
        eq("他说（很重要）然后离开。","他说 很重要 然后离开");
        eq("原始文本  不应该改动", "原始文本 不应该改动");
        eq("pH7.2，HbA1c 6.5%","pH7.2 HbA1c 6.5%");
        eq("1,000，3.14，10-12。","1,000 3.14 10-12");
        eq("结尾—","结尾");
        eq("血糖６．５，比例１２．５%。","血糖６．５ 比例１２．５%");
        System.out.println("PASS_COUNT="+count);
    }
}
