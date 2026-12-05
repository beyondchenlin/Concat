// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor;

/** Do not interpret placeholders as real connection or configuration facts. */
public final class AssistantConnectionPresentation {
    private AssistantConnectionPresentation() {}
    public static boolean startupPending(boolean requested, boolean opening) {
        return !requested || opening;
    }
    public static boolean missingModelConfirmed(boolean requested, boolean opening,
                                                 boolean catalogueReady, boolean selected) {
        return !startupPending(requested, opening) && catalogueReady && !selected;
    }
    /** Only the shared native presentation verdict exposes recovery controls. */
    public static boolean showRecoveryReview(String phase, String recoveryPresentation) {
        return "recovery".equals(phase) && "review".equals(recoveryPresentation);
    }
    public static boolean showSpinner(boolean requested, boolean opening, String phase,
                                      String recoveryPresentation, boolean loaded, boolean catalogueReady,
                                      boolean running, boolean approval, boolean failed) {
        if (running || approval || showRecoveryReview(phase, recoveryPresentation)
                || "stopping".equals(phase) || "failed".equals(recoveryPresentation)) return false;
        // Errors from a previous binding are not evidence about a new attempt.
        // Once an attempt completes, genuine errors are visible and persistent.
        if (!requested || opening) return true;
        if (failed || "closed".equals(phase) || "disconnected".equals(phase)) return false;
        return !"ready".equals(phase) || !loaded || !catalogueReady;
    }
    public static boolean showEmptyGuide(boolean spinner, boolean confirmed,
                                         boolean ready, boolean running,
                                         boolean approval, boolean failed,
                                         boolean empty) {
        return !spinner && confirmed && ready && !running && !approval && !failed && empty;
    }
    public static boolean reuseReady(boolean ready, boolean loaded, boolean catalogueReady,
                                     boolean opening, boolean released, boolean failed) {
        return ready && loaded && catalogueReady && !opening && !released && !failed;
    }
    public static String statusKey(boolean requested, boolean opening, String phase,
                                   String recoveryPresentation, boolean running, String taskTitle) {
        // An actual recovery/stop remains visible during catalogue loading.
        // The transport's transient recovery phase is merely connecting.
        if (showRecoveryReview(phase, recoveryPresentation)) return "agent.recoveryWaiting";
        if ("failed".equals(recoveryPresentation)) return "agent.failed";
        if ("stopping".equals(phase)) return "agent.stopping";
        if ("ready".equals(phase) && running)
            return taskTitle == null || taskTitle.isBlank() ? "agent.connecting" : taskTitle;
        if (startupPending(requested, opening)) return "agent.connecting";
        switch (phase) {
            case "ready": return "agent.idle";
            case "closed": return "agent.closed";
            case "disconnected": return "agent.disconnected";
            default: return "agent.connecting";
        }
    }
}
