package app.concat.editor.ui.editor;
public final class AssistantLauncherGestureTest {
    static int count;
    static void check(boolean ok,String name) {
        if(!ok)throw new AssertionError(name);count++;System.out.println("PASS "+name);
    }
    public static void main(String[] args) {
        var g=new AssistantLauncherGesture(8);
        check(g.release(true),"short tap opens once");
        check(!g.release(true),"duplicate release ignored");
        g=new AssistantLauncherGesture(8);check(!g.move(2,1)&&g.release(true),"small jitter still opens");
        g=new AssistantLauncherGesture(8);check(!g.move(3,0)&&g.move(5,0),"slop reached");
        check(g.x()==8&&!g.release(true),"drag does not open");
        g=new AssistantLauncherGesture(8);check(g.move(10,0)&&g.move(-10,0)&&!g.release(true),"drag back never becomes tap");
        g=new AssistantLauncherGesture(8);g.cancel();check(!g.release(true),"cancel or second pointer does not open");
        g=new AssistantLauncherGesture(8);check(!g.release(false),"outside release ignored");
        g=new AssistantLauncherGesture(8);check(!g.move(Float.NaN,0)&&!g.release(true),"invalid delta cancels");
        g=new AssistantLauncherGesture(8);check(g.move(6,6),"diagonal slop");
        System.out.println("PASS_COUNT="+count);
    }
}
