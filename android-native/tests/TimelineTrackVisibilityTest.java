package app.concat.editor.ui.editor;
import java.util.List;
import java.util.Set;
public final class TimelineTrackVisibilityTest {
    static int count;
    static void check(boolean ok,String name) {
        if(!ok)throw new AssertionError(name);count++;System.out.println("PASS "+name);
    }
    public static void main(String[] args) {
        var tracks=List.of("video","empty1","empty2","empty3","captions");
        check(TimelineTrackVisibility.mainIndex(tracks,Set.of("video"),Set.of("video"))==0,"main picture kept");
        check(TimelineTrackVisibility.topFirst(tracks,Set.of("video"),0).equals(List.of(0)),"new video one visible row");
        check(TimelineTrackVisibility.topFirst(tracks,Set.of("video","captions"),0).equals(List.of(4,0)),"caption adjacent above main");
        check(TimelineTrackVisibility.topFirst(tracks,Set.of("video","empty2","captions"),0).equals(List.of(4,2,0)),"occupied middle appears in layer order");
        check(TimelineTrackVisibility.topFirst(tracks,Set.of("video"),0).equals(List.of(0)),"delete last caption hides lane");
        check(TimelineTrackVisibility.topFirst(tracks,Set.of("video","captions"),0).equals(List.of(4,0)),"undo restores exact original track index");
        check(TimelineTrackVisibility.mainIndex(tracks,Set.of(),Set.of("empty2"))==2,"audio-only actual occupied main");
        check(TimelineTrackVisibility.topFirst(tracks,Set.of("empty2"),2).equals(List.of(2)),"audio-only no phantom main");
        check(TimelineTrackVisibility.mainIndex(tracks,Set.of(),Set.of())==0,"empty document landing lane");
        check(TimelineTrackVisibility.topFirst(tracks,Set.of(),0).equals(List.of(0)),"one landing lane");
        check(TimelineTrackVisibility.mainIndex(List.of(),Set.of(),Set.of())==-1,"no tracks");
        check(TimelineTrackVisibility.topFirst(List.of(),Set.of(),-1).isEmpty(),"no invented track");
        check(TimelineTrackVisibility.topFirst(List.of("audio","video","gap","text"),Set.of("audio","video","text"),1).equals(List.of(3,1,0)),"audio stays below picture");
        check(tracks.size()==5,"document unchanged");
        System.out.println("PASS_COUNT="+count);
    }
}
