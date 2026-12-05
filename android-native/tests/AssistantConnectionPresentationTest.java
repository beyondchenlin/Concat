package app.concat.editor.ui.editor;
public final class AssistantConnectionPresentationTest {
    private static int count;
    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
        count++; System.out.println("PASS " + label);
    }
    private static String state(boolean requested, boolean opening, String phase) {
        return AssistantConnectionPresentation.statusKey(requested, opening, phase, "none", false, "");
    }
    private static boolean missing(boolean requested, boolean opening, boolean loaded, boolean selected) {
        return AssistantConnectionPresentation.missingModelConfirmed(requested, opening, loaded, selected);
    }
    public static void main(String[] args) {
        check(state(false,false,"disconnected").equals("agent.connecting"),"first frame does not show disconnected placeholder");
        check(state(true,true,"disconnected").equals("agent.connecting"),"native connection pending");
        check(state(true,true,"ready").equals("agent.connecting"),"catalogue still loading");
        check(!missing(false,false,false,false),"unknown catalogue is not missing model");
        check(!missing(true,true,true,false),"wait for initial connection readback");
        check(!missing(true,false,false,false),"failed catalogue read is not missing model");
        check(missing(true,false,true,false),"confirmed empty catalogue prompts setup");
        check(!missing(true,false,true,true),"configured model never prompts setup");
        check(state(true,false,"ready").equals("agent.idle"),"ready or warm reopen stays ready");
        check(state(true,false,"disconnected").equals("agent.disconnected"),"real connection failure visible");
        check(state(true,false,"closed").equals("agent.closed"),"real closure visible");
        check(state(true,true,"stopping").equals("agent.stopping"),"stop state not masked");
        check(state(true,true,"recovery").equals("agent.connecting"),"unknown recovery evidence is not a manual request");
        check(AssistantConnectionPresentation.statusKey(true,true,"recovery","review",false,"").equals("agent.recoveryWaiting"),"confirmed interrupted recovery not masked");
        check(AssistantConnectionPresentation.statusKey(true,false,"recovery","checking",false,"").equals("agent.connecting"),"clean auto-bind stays connecting");
        check(AssistantConnectionPresentation.statusKey(true,false,"recovery","failed",false,"").equals("agent.failed"),"native refusal visible");
        check(AssistantConnectionPresentation.statusKey(true,true,"ready","none",true,"task").equals("task"),"actual task status retained");
        check(state(true,false,"starting").equals("agent.connecting"),"native startup still connecting");
        check(AssistantConnectionPresentation.showSpinner(false,false,"disconnected","none",false,false,false,false,false),"first frame spinner only");
        for (String phase: new String[]{"loading","new","acquiring","activating"})
            check(AssistantConnectionPresentation.showSpinner(true,false,phase,"none",true,true,false,false,false),"pending native phase "+phase);
        check(AssistantConnectionPresentation.showSpinner(true,true,"ready","none",true,true,false,false,false),"wait for connect readback");
        check(!AssistantConnectionPresentation.showSpinner(true,false,"ready","none",true,true,false,false,false),"verified ready");
        check(!AssistantConnectionPresentation.showSpinner(true,false,"closed","none",true,false,false,false,true),"terminal failure visible");
        for (boolean opening : new boolean[]{true,false}) {
            for (String verdict : new String[]{"none","checking"}) {
                check(AssistantConnectionPresentation.showSpinner(true,opening,"recovery",verdict,true,true,false,false,false),"startup spinner "+verdict+" "+opening);
                check(!AssistantConnectionPresentation.showRecoveryReview("recovery",verdict),"no manual buttons "+verdict);
            }
            check(!AssistantConnectionPresentation.showSpinner(true,opening,"recovery","review",true,false,false,false,false),"real recovery visible");
            check(AssistantConnectionPresentation.showRecoveryReview("recovery","review"),"native review controls");
        }
        check(!AssistantConnectionPresentation.showSpinner(true,true,"recovery","failed",true,false,false,false,true),"native failure not hidden by startup");
        check(!AssistantConnectionPresentation.showRecoveryReview("ready","review"),"stale review after ready");
        check(!AssistantConnectionPresentation.showRecoveryReview("stopping","review"),"stale review after stop");
        check(!AssistantConnectionPresentation.showSpinner(true,true,"ready","none",true,false,false,true,false),"approval visible");
        check(!AssistantConnectionPresentation.showSpinner(true,true,"ready","none",true,true,true,false,false),"running task visible");
        check(!AssistantConnectionPresentation.showEmptyGuide(true,false,false,false,false,false,true),"no initial empty guide");
        check(!AssistantConnectionPresentation.showEmptyGuide(false,false,true,false,false,false,true),"absent snapshot not empty");
        check(AssistantConnectionPresentation.showEmptyGuide(false,true,true,false,false,false,true),"confirmed empty only");
        check(!AssistantConnectionPresentation.showEmptyGuide(false,true,true,true,false,false,true),"no guide while task runs");
        check(!AssistantConnectionPresentation.showEmptyGuide(false,true,true,false,true,false,true),"no guide with approval");
        check(!AssistantConnectionPresentation.showEmptyGuide(false,true,true,false,false,true,true),"no guide after error");
        check(AssistantConnectionPresentation.reuseReady(true,true,true,false,false,false),"warm open preserves binding");
        check(!AssistantConnectionPresentation.reuseReady(true,true,true,false,true,false),"retired binding reconnects");
        check(!AssistantConnectionPresentation.reuseReady(true,true,true,false,false,true),"failed binding reconnects");
        System.out.println("PASS_COUNT="+count);
    }
}
