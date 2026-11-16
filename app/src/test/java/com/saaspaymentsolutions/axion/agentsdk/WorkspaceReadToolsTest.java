package com.saaspaymentsolutions.axion.agentsdk;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.saaspaymentsolutions.axion.port.VoidPortToolsService;
import com.saaspaymentsolutions.axion.workspace.LocalFolderWorkspaceFileSystem;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;

/**
 * Verifies that read, directory listing, tree, and search tools read from the
 * active {@link RuntimeFileContext} workspace rather than the legacy project dir.
 */
public class WorkspaceReadToolsTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private File workspaceDir;
    private LocalFolderWorkspaceFileSystem fs;

    @Before
    public void setUp() throws Exception {
        RuntimeFileContext.clearForTest();
        workspaceDir = tempFolder.newFolder("AxionWebDemo");
        fs = new LocalFolderWorkspaceFileSystem(workspaceDir);
        RuntimeFileContext.pin("run_ws_read",
                new WorkspaceIdentity("sc_unlinked", "ws-demo",
                        workspaceDir.getAbsolutePath(), "AxionWebDemo",
                        workspaceDir.getAbsolutePath()),
                fs);

        VoidPortToolsService.executeTool("sc_unlinked", "rewrite_file",
                new JSONObject().put("uri", "comodoro/index.html")
                        .put("new_content", "<title>Timer Comodoro</title>\n<div>25:00</div>\n"));
        VoidPortToolsService.executeTool("sc_unlinked", "rewrite_file",
                new JSONObject().put("uri", "comodoro/style.css")
                        .put("new_content", "body { color: #fff; }\n"));
        VoidPortToolsService.executeTool("sc_unlinked", "rewrite_file",
                new JSONObject().put("uri", "comodoro/app.js")
                        .put("new_content", "const INITIAL_TIME = 25 * 60;\n"));
        VoidPortToolsService.executeTool("sc_unlinked", "rewrite_file",
                new JSONObject().put("uri", "comodoro2/other.html")
                        .put("new_content", "<div>25:00</div>\n"));
    }

    @After
    public void tearDown() {
        RuntimeFileContext.clearForTest();
    }

    @Test
    public void lsDir_listsWorkspaceRootAndSubfolderCreatedByRewriteFile() throws Exception {
        String rootOut = VoidPortToolsService.executeTool("sc_unlinked", "ls_dir",
                new JSONObject().put("uri", "."));
        assertTrue("root ls_dir must show comodoro: " + rootOut, rootOut.contains("comodoro"));

        String emptyOut = VoidPortToolsService.executeTool("sc_unlinked", "ls_dir",
                new JSONObject().put("uri", ""));
        assertTrue("empty uri ls_dir must show comodoro: " + emptyOut, emptyOut.contains("comodoro"));

        String subOut = VoidPortToolsService.executeTool("sc_unlinked", "ls_dir",
                new JSONObject().put("uri", "comodoro"));
        assertTrue("subfolder must contain index.html: " + subOut, subOut.contains("index.html"));
        assertTrue("subfolder must contain style.css: " + subOut, subOut.contains("style.css"));
        assertTrue("subfolder must contain app.js: " + subOut, subOut.contains("app.js"));

        String missingOut = VoidPortToolsService.executeTool("sc_unlinked", "ls_dir",
                new JSONObject().put("uri", "missing"));
        assertTrue(missingOut.contains("Directory not found: missing"));
    }

    @Test
    public void getDirTree_rendersWorkspaceDirectoriesAndFiles() throws Exception {
        String rootTree = VoidPortToolsService.executeTool("sc_unlinked", "get_dir_tree",
                new JSONObject().put("uri", "."));
        assertTrue(rootTree.contains("comodoro/"));
        assertTrue(rootTree.contains("index.html"));
        assertTrue(rootTree.contains("app.js"));

        String subTree = VoidPortToolsService.executeTool("sc_unlinked", "get_dir_tree",
                new JSONObject().put("uri", "comodoro"));
        assertTrue(subTree.contains("style.css"));
    }

    @Test
    public void searchPathnamesOnly_findsWorkspaceFilesAndSupportsGlob() throws Exception {
        String out = VoidPortToolsService.executeTool("sc_unlinked", "search_pathnames_only",
                new JSONObject().put("query", "comodoro"));
        assertTrue(out.contains("comodoro/index.html"));
        assertTrue(out.contains("comodoro/style.css"));
        assertTrue(out.contains("comodoro/app.js"));

        String filtered = VoidPortToolsService.executeTool("sc_unlinked", "search_pathnames_only",
                new JSONObject().put("query", "comodoro").put("include_pattern", "*.html"));
        assertTrue(filtered.contains("comodoro/index.html"));
        assertFalse(filtered.contains("comodoro/style.css"));
    }

    @Test
    public void searchForFiles_findsWorkspaceTextAndRegexWithExactFolderFilter() throws Exception {
        String textOut = VoidPortToolsService.executeTool("sc_unlinked", "search_for_files",
                new JSONObject().put("query", "25:00").put("search_in_folder", "comodoro"));
        assertTrue(textOut.contains("comodoro/index.html"));
        assertFalse("folder filter must not prefix-match comodoro2: " + textOut,
                textOut.contains("comodoro2/other.html"));

        String regexOut = VoidPortToolsService.executeTool("sc_unlinked", "search_for_files",
                new JSONObject().put("query", "Timer\\s+Comodoro")
                        .put("is_regex", true)
                        .put("search_in_folder", "."));
        assertTrue(regexOut.contains("comodoro/index.html"));
    }

    @Test
    public void readFile_readsWorkspaceFilesAndBlocksExternalPaths() throws Exception {
        String relRead = VoidPortToolsService.executeTool("sc_unlinked", "read_file",
                new JSONObject().put("uri", "comodoro/index.html"));
        assertTrue(relRead.contains("Timer Comodoro"));

        String outsideRead = VoidPortToolsService.executeTool("sc_unlinked", "read_file",
                new JSONObject().put("uri", "/abs/outside.txt"));
        assertTrue(outsideRead.contains("outside project scope"));

        String traversalRead = VoidPortToolsService.executeTool("sc_unlinked", "read_file",
                new JSONObject().put("uri", "../escape.txt"));
        assertTrue(traversalRead.contains("outside project scope"));
    }

    @Test
    public void readFile_stripsSlashRootedWorkspaceIdentityPrefixOnAndroidPaths() throws Exception {
        try (AutoCloseable ignored = RuntimeFileContext.pin("run_android_prefix",
                new WorkspaceIdentity("sc_unlinked", "ws-android",
                        "/storage/emulated/0/AxionWebDemo", "AxionWebDemo",
                        "/storage/emulated/0/AxionWebDemo"),
                fs)) {
            String inWorkspaceAbs = VoidPortToolsService.executeTool("sc_unlinked", "read_file",
                    new JSONObject().put("uri", "/storage/emulated/0/AxionWebDemo/comodoro/app.js"));
            assertTrue("android-style workspace absolute path must read: " + inWorkspaceAbs,
                    inWorkspaceAbs.contains("INITIAL_TIME"));

            String siblingAbs = VoidPortToolsService.executeTool("sc_unlinked", "read_file",
                    new JSONObject().put("uri", "/storage/emulated/0/AxionWebDemo2/comodoro/app.js"));
            assertTrue("sibling folder prefix must stay blocked: " + siblingAbs,
                    siblingAbs.contains("outside project scope"));
        }
    }
}
