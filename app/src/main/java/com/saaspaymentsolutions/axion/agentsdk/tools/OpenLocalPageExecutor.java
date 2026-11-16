package com.saaspaymentsolutions.axion.agentsdk.tools;

import android.content.Context;
import android.content.Intent;

import com.saaspaymentsolutions.axion.agentsdk.AgentToolResult;
import com.saaspaymentsolutions.axion.workspace.WorkspaceFileSystem;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Locale;
import java.util.UUID;

/** Stages a workspace web page and opens it in Axion's isolated preview activity. */
final class OpenLocalPageExecutor implements ToolExecutor {

    private static final int MAX_WEB_FILES = 500;
    private static final int MAX_DIRECTORY_DEPTH = 14;
    private static final long MAX_FILE_BYTES = 12L * 1024L * 1024L;
    private static final long MAX_PROJECT_BYTES = 32L * 1024L * 1024L;

    private static final class CopyBudget {
        int files;
        long bytes;
    }

    private final Context appContext;

    OpenLocalPageExecutor(Context context) {
        this.appContext = context.getApplicationContext();
    }

    @Override
    public AgentToolResult execute(ToolExecutionContext ctx) {
        JSONObject args = ctx == null ? null : ctx.functionArguments();
        String requestedPath = args == null ? "" : args.optString("path", "").trim();
        String safePath = normalizeWorkspacePath(requestedPath);
        if (safePath.isEmpty()) {
            return AgentToolResult.error(
                    "Error: provide a workspace-relative HTML, XHTML, SVG, or web-project path.");
        }

        WorkspaceFileSystem filesystem = ctx.runContext() == null
                ? null : ctx.runContext().filesystem();
        if (filesystem == null) {
            return AgentToolResult.error("Error: the current chat has no local workspace to preview.");
        }

        try {
            String entryPath = safePath;
            if (filesystem.isDirectory(safePath)) {
                entryPath = findDirectoryEntry(filesystem, safePath);
                if (entryPath.isEmpty()) {
                    return AgentToolResult.error(
                            "Error: the selected folder has no index.html, index.htm, or index.xhtml page.");
                }
            } else if (!isRenderablePage(safePath)) {
                return AgentToolResult.error(
                        "Error: open an HTML, XHTML, or SVG page, or a folder containing an index page.");
            }

            String pageDirectory = parentOf(entryPath);
            String relativeEntry = fileNameOf(entryPath);
            if (!filesystem.exists(entryPath) || filesystem.isDirectory(entryPath)) {
                return AgentToolResult.error("Error: web page not found in the workspace: " + entryPath);
            }

            File previewBase = new File(appContext.getCacheDir(), "local_web_previews");
            File previewRoot = new File(previewBase, UUID.randomUUID().toString());
            if (!previewRoot.mkdirs()) {
                return AgentToolResult.error("Error: could not prepare a temporary web preview.");
            }

            CopyBudget budget = new CopyBudget();
            copyWebDirectory(filesystem, pageDirectory, previewRoot, budget, 0);
            File stagedEntry = new File(previewRoot, relativeEntry).getCanonicalFile();
            if (!stagedEntry.isFile()) {
                return AgentToolResult.error("Error: the selected page could not be staged for preview.");
            }

            Intent intent = new Intent(appContext,
                    com.saaspaymentsolutions.axion.WebPreviewActivity.class)
                    .putExtra(com.saaspaymentsolutions.axion.WebPreviewActivity.EXTRA_ROOT_PATH,
                            previewRoot.getCanonicalPath())
                    .putExtra(com.saaspaymentsolutions.axion.WebPreviewActivity.EXTRA_ENTRY_PATH,
                            relativeEntry)
                    .putExtra(com.saaspaymentsolutions.axion.WebPreviewActivity.EXTRA_SOURCE_PATH,
                            entryPath)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            appContext.startActivity(intent);

            return AgentToolResult.success("Opened local web page " + entryPath
                    + " in Axion's preview. Staged " + budget.files + " web files ("
                    + formatBytes(budget.bytes) + "). The preview captures JavaScript console errors, "
                    + "page errors, failed requests, and lets the user copy the log.");
        } catch (Exception e) {
            String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return AgentToolResult.error("Error: could not open local web page: " + reason);
        }
    }

    private static String findDirectoryEntry(WorkspaceFileSystem filesystem, String directory)
            throws IOException {
        for (String candidateName : new String[]{"index.html", "index.htm", "index.xhtml"}) {
            String candidate = join(directory, candidateName);
            if (filesystem.exists(candidate) && !filesystem.isDirectory(candidate)) {
                return candidate;
            }
        }
        return "";
    }

    private static void copyWebDirectory(WorkspaceFileSystem filesystem, String sourceDirectory,
                                         File destinationDirectory, CopyBudget budget, int depth)
            throws IOException {
        if (depth > MAX_DIRECTORY_DEPTH) {
            throw new IOException("web project has too many nested folders (limit "
                    + MAX_DIRECTORY_DEPTH + ")");
        }
        for (WorkspaceFileSystem.FileEntry entry : filesystem.list(sourceDirectory)) {
            String name = entry.getName();
            if (name == null || name.isEmpty() || ".".equals(name) || "..".equals(name)
                    || shouldSkipDirectory(name)) {
                continue;
            }
            String childPath = join(sourceDirectory, name);
            if (entry.isDirectory()) {
                File childDir = new File(destinationDirectory, name);
                if (childDir.mkdirs() || childDir.isDirectory()) {
                    copyWebDirectory(filesystem, childPath, childDir, budget, depth + 1);
                }
                continue;
            }
            if (!isWebAsset(name)) continue;
            if (entry.getSize() > MAX_FILE_BYTES) {
                throw new IOException("web asset is larger than the 12 MB per-file limit: " + name);
            }
            if (++budget.files > MAX_WEB_FILES) {
                throw new IOException("web project exceeds the 500-file preview limit");
            }
            if (entry.getSize() > 0 && budget.bytes + entry.getSize() > MAX_PROJECT_BYTES) {
                throw new IOException("web project exceeds the 32 MB preview limit");
            }
            byte[] contents = filesystem.readBytes(childPath);
            if (contents.length > MAX_FILE_BYTES || budget.bytes + contents.length > MAX_PROJECT_BYTES) {
                throw new IOException("web project exceeds its preview size limit");
            }
            File target = new File(destinationDirectory, name);
            File parent = target.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                throw new IOException("could not create preview asset folder");
            }
            try (FileOutputStream output = new FileOutputStream(target)) {
                output.write(contents);
            }
            budget.bytes += contents.length;
        }
    }

    private static boolean shouldSkipDirectory(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.startsWith(".") || "node_modules".equals(lower)
                || "vendor".equals(lower) || "bower_components".equals(lower);
    }

    private static boolean isWebAsset(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        int dot = lower.lastIndexOf('.');
        if (dot < 0) return false;
        switch (lower.substring(dot + 1)) {
            case "html": case "htm": case "xhtml": case "svg":
            case "css": case "js": case "mjs": case "json": case "webmanifest":
            case "xml": case "txt": case "wasm":
            case "png": case "jpg": case "jpeg": case "gif": case "webp": case "avif": case "ico":
            case "woff": case "woff2": case "ttf": case "otf":
            case "mp3": case "ogg": case "wav": case "mp4": case "webm":
                return true;
            default:
                return false;
        }
    }

    private static boolean isRenderablePage(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.endsWith(".html") || lower.endsWith(".htm")
                || lower.endsWith(".xhtml") || lower.endsWith(".svg");
    }

    private static String normalizeWorkspacePath(String rawPath) {
        if (rawPath == null) return "";
        String value = rawPath.trim().replace('\\', '/');
        if (value.isEmpty() || value.startsWith("/") || value.matches("^[A-Za-z]:.*")
                || value.contains("://")) {
            return "";
        }
        StringBuilder normalized = new StringBuilder();
        for (String segment : value.split("/+")) {
            if (segment.isEmpty() || ".".equals(segment)) continue;
            if ("..".equals(segment)) return "";
            if (normalized.length() > 0) normalized.append('/');
            normalized.append(segment);
        }
        return normalized.toString();
    }

    private static String parentOf(String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? "" : path.substring(0, slash);
    }

    private static String fileNameOf(String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? path : path.substring(slash + 1);
    }

    private static String join(String parent, String child) {
        return parent == null || parent.isEmpty() ? child : parent + "/" + child;
    }

    private static String formatBytes(long bytes) {
        return bytes < 1024L * 1024L
                ? (bytes / 1024L) + " KB"
                : String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
    }
}
