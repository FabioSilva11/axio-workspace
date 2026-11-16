package com.saaspaymentsolutions.axion.agentsdk.tools;

import com.saaspaymentsolutions.axion.agentsdk.AgentToolResult;
import com.saaspaymentsolutions.axion.port.VoidPortToolsService;

/**
 * Executes one workspace MUTATION tool (create/delete/edit/rewrite/move/
 * rename/copy) through the real implementation in {@link
 * VoidPortToolsService}.
 *
 * <p>This class exists so the call path for every specialized mutation is
 * explicit and auditable:</p>
 *
 * <pre>
 * ToolRegistration -> WorkspaceMutationExecutor -> VoidPortToolsService.executeTool(...)
 * </pre>
 *
 * <p>and never:</p>
 *
 * <pre>
 * ToolRegistration -> exec_command -> shell -> unix command -> indirect file mutation
 * </pre>
 *
 * <p>{@code WorkspaceToolProvider.registerWorkspaceMutationTools} is the only
 * place that wires this executor into the registry, so there is a single,
 * greppable seam between "the model asked to mutate a file" and "the real
 * mutation happened" — the shell is never in that path.</p>
 */
final class WorkspaceMutationExecutor implements ToolExecutor {

    private final String toolName;

    WorkspaceMutationExecutor(String toolName) {
        this.toolName = toolName;
    }

    @Override
    public AgentToolResult execute(ToolExecutionContext context) {
        String result = VoidPortToolsService.executeTool(
                context.scId(), toolName, context.functionArguments());
        if (isToolErrorOutput(result)) {
            return AgentToolResult.error(result);
        }
        return AgentToolResult.success(result);
    }

    private static boolean isToolErrorOutput(String result) {
        if (result == null) {
            return true;
        }
        String lower = result.trim().toLowerCase(java.util.Locale.ROOT);
        return lower.startsWith("erro:")
                || lower.startsWith("erro ")
                || lower.startsWith("error:")
                || lower.startsWith("error ")
                || lower.startsWith("blocked:")
                || lower.startsWith("cannot ")
                || lower.startsWith("file not found")
                || lower.startsWith("falha ao");
    }
}
