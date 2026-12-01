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
    public static String statusKey(boolean requested, boolean opening, String phase,
                                   boolean running, String taskTitle) {
        // A real task or recovery/stop status remains visible, even during
        // initial catalogue loading. A synthetic disconnected value does not.
        if ("recovery".equals(phase)) return "agent.recoveryWaiting";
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
