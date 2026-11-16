package com.saaspaymentsolutions.axion.agentsdk.tools;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.saaspaymentsolutions.axion.agentsdk.AgentToolResult;
import com.saaspaymentsolutions.axion.agentsdk.ApplyPatchTool;
import com.saaspaymentsolutions.axion.agentsdk.EventStream;
import com.saaspaymentsolutions.axion.agentsdk.RunContext;
import com.saaspaymentsolutions.axion.workspace.LocalFolderWorkspaceFileSystem;
import com.saaspaymentsolutions.axion.workspace.WorkspaceFileSystem;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.List;

/**
 * Contracts for function-only apply_patch serialization/unwrapping and error propagation
 * across workspace executors.
 */
public class AgentToolHandlingContractTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void applyPatch_functionOnlySchemaHasPatchPropertyAndNativeStaysFreeform() throws Exception {
        AxionToolRegistry registry = new AxionToolRegistry();
        WorkspaceToolProvider.registerCoreTools(registry, null);
        List<ToolRegistration> visible = registry.modelVisibleTools();

        ProviderCatalogPayload fnOnly = ToolSpecSerializer.toProviderPayload(
                visible, ProviderToolCapabilities.FUNCTION_ONLY);
        JSONObject fnPatch = null;
        for (int i = 0; i < fnOnly.payload().length(); i++) {
            JSONObject item = fnOnly.payload().getJSONObject(i);
            JSONObject fn = item.optJSONObject("function");
            if (fn != null && "apply_patch".equals(fn.optString("name"))) {
                fnPatch = fn;
                break;
            }
        }
        assertNotNull("apply_patch must exist in FUNCTION_ONLY payload", fnPatch);
        JSONObject params = fnPatch.getJSONObject("parameters");
        JSONObject props = params.getJSONObject("properties");
        assertEquals("string", props.getJSONObject("patch").getString("type"));
        JSONArray required = params.getJSONArray("required");
        assertEquals("patch", required.getString(0));

        ProviderCatalogPayload nativeAll = ToolSpecSerializer.toProviderPayload(
                visible, ProviderToolCapabilities.NATIVE_ALL);
        boolean foundFreeform = false;
        for (int i = 0; i < nativeAll.payload().length(); i++) {
            JSONObject item = nativeAll.payload().getJSONObject(i);
            JSONObject freeformObj = item.optJSONObject("freeform");
            if ("freeform".equals(item.optString("type"))
                    && freeformObj != null
                    && "apply_patch".equals(freeformObj.optString("name"))) {
                foundFreeform = true;
                break;
            }
        }
        assertTrue("NATIVE_ALL must preserve apply_patch as freeform", foundFreeform);
    }

    @Test
    public void applyPatchExecutor_acceptsBothWrappedJsonAndRawFreeform() throws Exception {
        WorkspaceFileSystem fs = new LocalFolderWorkspaceFileSystem(temp.newFolder("patch_ws"));
        String patchText = "*** Begin Patch\n*** Add File: src/Hello.txt\n+Hello Axion\n*** End Patch\n";

        assertEquals(patchText, ApplyPatchExecutor.unwrapPatchInput(patchText));
        assertEquals(patchText, ApplyPatchExecutor.unwrapPatchInput(
                new JSONObject().put("patch", patchText).toString()));
        assertEquals(patchText, ApplyPatchExecutor.unwrapPatchInput(
                new JSONObject().put("input", patchText).toString()));
        assertEquals(patchText, ApplyPatchExecutor.unwrapPatchInput(
                new JSONObject().put("content", patchText).toString()));
        assertEquals("{not-json-patch", ApplyPatchExecutor.unwrapPatchInput("{not-json-patch"));

        ApplyPatchExecutor executor = new ApplyPatchExecutor(
                (rc, ev, scId) -> new ApplyPatchTool(scId, ev, fs));
        ToolRegistration reg = ToolRegistration.freeform(
                "apply_patch", "Apply patch", "", executor).build();
        String wrappedWire = new JSONObject().put("patch", patchText).toString();
        ToolExecutionContext ctx = new ToolExecutionContext(
                reg, "sc_patch", "c_1", RunContext.bare("sc_patch", "a", null),
                null, wrappedWire, wrappedWire);

        AgentToolResult result = executor.execute(ctx);
        assertFalse("Wrapped JSON patch must apply cleanly: " + result.output(), result.isError());
        assertEquals("Hello Axion\n", fs.readText("src/Hello.txt"));
    }

    @Test
    public void workspaceExecutors_propagateBlockedOrMissingErrorsAsAgentToolError() {
        AxionToolRegistry registry = new AxionToolRegistry();
        WorkspaceToolProvider.registerCoreTools(registry, null);
        AxionToolRouter router = new AxionToolRouter(registry, null,
                new EventStream(Runnable::run, 8));

        AxionToolRouter.Routed readBlocked = router.route(
                new AxionToolRouter.Route("c_read", "read_file", "{\"uri\":\"../outside.txt\"}"),
                "sc_err", RunContext.bare("sc_err", "a", null), null);
        assertTrue("Blocked read must mark isError=true: " + readBlocked.result().output(),
                readBlocked.result().isError());

        AxionToolRouter.Routed deleteBlocked = router.route(
                new AxionToolRouter.Route("c_del", "delete_file_or_folder", "{\"uri\":\"../outside.txt\"}"),
                "sc_err", RunContext.bare("sc_err", "a", null), null);
        assertTrue("Blocked delete must mark isError=true: " + deleteBlocked.result().output(),
                deleteBlocked.result().isError());
    }
}
