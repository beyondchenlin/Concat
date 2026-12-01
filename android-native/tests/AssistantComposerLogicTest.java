package app.concat.editor.ui.editor;

/** Pure regression tests for the original cursor-local interactions and
 * explicit, version-bound model consent. No model calls or fake native edits. */
public final class AssistantComposerLogicTest {
    private static int passed;
    private static void check(boolean yes, String name) {
        if(!yes) throw new AssertionError(name);
        passed++;
        System.out.println("PASS "+name);
    }
    public static void main(String[] args) {
        var t=AssistantComposerLogic.find("@",1);
        check(t!=null && t.marker=='@' && t.query.isEmpty(),"at opens media menu");
        var c=AssistantComposerLogic.find("/",1);
        check(c!=null && c.marker=='/',"slash opens command menu");
        String text="请使用 @视频001 后剪辑";
        int cursor=text.indexOf("001");
        t=AssistantComposerLogic.find(text,cursor);
        check(t!=null && t.query.equals("视频") && t.end==text.indexOf(" 后"),"Chinese query at interior cursor");
        check("请使用  后剪辑".equals(AssistantComposerLogic.replace(text,cursor,t,"")),"remove only selected token and keep surrounding draft");
        check(AssistantComposerLogic.replace(text+"!",cursor,t,"")==null,"reject stale draft completion");
        check(AssistantComposerLogic.replace(text,cursor+1,t,"")==null,"reject stale cursor completion");
        check(AssistantComposerLogic.find("name@example.com",16)==null,"email is not a media trigger");
        check(AssistantComposerLogic.find("https://site/video",18)==null,"URL is not a slash command");
        check(AssistantComposerLogic.find("x @a",4)!=null,"whitespace-delimited mention");
        check(AssistantComposerLogic.find("剪辑，@",4)!=null,"Chinese punctuation trigger");
        check(AssistantComposerLogic.find("x /model",8).query.equals("model"),"English alias");
        check(AssistantComposerLogic.matches("视频","我的视频.mp4"),"Chinese filename filtering");
        check(AssistantComposerLogic.matches("CLIP","clip.mp4"),"case-insensitive search");
        check("@".equals(AssistantComposerLogic.replace("/素材",3,AssistantComposerLogic.find("/素材",3),"@")),"media command becomes a reference trigger");
        check(AssistantComposerLogic.find("@😀",2)==null,"do not split surrogate pairs");
        check(AssistantComposerLogic.find("@"+ "x".repeat(257),258)==null,"bound token length");
        check(AssistantComposerLogic.find("@x ",3)==null,"trailing space dismisses completion");
        var grant=new AssistantComposerLogic.Grant("session-1","channel-1","7",1L);
        check(grant.matches("session-1","channel-1","7",1L),"explicit grant reusable on identical live session");
        check(!grant.matches("session-2","channel-1","7",1L),"project session change revokes grant");
        check(!grant.matches("session-1","channel-2","7",1L),"channel change revokes grant");
        check(!grant.matches("session-1","channel-1","8",1L),"configuration version change revokes grant");
        check(!grant.matches("session-1","channel-1","7",2L),"owner retirement revokes grant");
        try{new AssistantComposerLogic.Grant("","channel-1","7",1L);throw new AssertionError("empty session accepted");}
        catch(IllegalArgumentException ok){check(true,"reject incomplete grant");}
        System.out.println("PASS_COUNT="+passed);
    }
}
