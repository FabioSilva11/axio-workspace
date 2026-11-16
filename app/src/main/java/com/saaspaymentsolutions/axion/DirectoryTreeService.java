package com.saaspaymentsolutions.axion;

import com.saaspaymentsolutions.axion.workspace.WorkspaceFileSystem;
import com.saaspaymentsolutions.axion.workspace.WorkspacePath;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

public final class DirectoryTreeService {
    private static final int MAX_FILES_TOTAL = 1000;
    private static final int DEFAULT_MAX_DEPTH = 3;
    private static final int DEFAULT_MAX_ITEMS_PER_DIR = 3;

    private DirectoryTreeService() {
    }

    public static boolean shouldExcludeDirectory(String name) {
        if (name == null) {
            return false;
        }
        if (name.equals(".git")
                || name.equals("node_modules")
                || name.startsWith(".")
                || name.equals("dist")
                || name.equals("build")
                || name.equals("out")
                || name.equals("bin")
                || name.equals("coverage")
                || name.equals("__pycache__")
                || name.equals("env")
                || name.equals("venv")
                || name.equals("tmp")
                || name.equals("temp")
                || name.equals("artifacts")
                || name.equals("target")
                || name.equals("obj")
                || name.equals("vendor")
                || name.equals("logs")
                || name.equals("cache")
                || name.equals("resource")
                || name.equals("resources")) {
            return true;
        }

        return name.matches(".*\\bout\\b.*") || name.matches(".*\\bbuild\\b.*");
    }

    public static List<File> getAllFilesInDirectory(File directory, int maxResults) {
        if (directory == null || !directory.isDirectory()) {
            return Collections.emptyList();
        }
        List<File> result = new ArrayList<>();
        visitAll(directory, maxResults, result);
        return result;
    }

    public static String getDirectoryStrTool(File root) {
        if (root == null || !root.exists()) {
            throw new IllegalArgumentException("The folder does not exist.");
        }
        return buildDirectoryStrTool(fileTreeNode(root), root.getAbsolutePath());
    }

    /** Renders a directory tree directly from an active {@link WorkspaceFileSystem}. */
    public static String getDirectoryStrTool(WorkspaceFileSystem fs, String relativePath) {
        if (fs == null) {
            throw new IllegalArgumentException("The workspace filesystem is unavailable.");
        }
        String norm = WorkspacePath.normalize(relativePath);
        if (!norm.isEmpty() && (!fs.exists(norm) || !fs.isDirectory(norm))) {
            throw new IllegalArgumentException("The folder does not exist.");
        }
        String rootName = norm.isEmpty() ? "." : WorkspacePath.getFilename(norm);
        String headerPath = norm.isEmpty() ? "." : norm;
        return buildDirectoryStrTool(workspaceTreeNode(fs, rootName, norm, true), headerPath);
    }

    private static String buildDirectoryStrTool(TreeNode root, String headerPath) {
        TreeResult result = computeAndStringifyDirectoryTree(
                root,
                PromptConstants.MAX_DIRSTR_CHARS_TOTAL_TOOL,
                new Counter(),
                Integer.MAX_VALUE,
                0,
                Integer.MAX_VALUE);

        if (result.wasCutOff) {
            result = computeAndStringifyDirectoryTree(
                    root,
                    PromptConstants.MAX_DIRSTR_CHARS_TOTAL_TOOL,
                    new Counter(),
                    DEFAULT_MAX_DEPTH,
                    0,
                    DEFAULT_MAX_ITEMS_PER_DIR);
        }

        String content = result.content;
        if (content.length() > PromptConstants.MAX_DIRSTR_CHARS_TOTAL_TOOL) {
            content = content.substring(0, PromptConstants.MAX_DIRSTR_CHARS_TOTAL_TOOL);
        }
        String answer = "Directory of " + headerPath + ":\n" + content;
        return result.wasCutOff ? answer + "\n...Result was truncated..." : answer;
    }

    private static boolean visitAll(File folder, int maxResults, List<File> result) {
        if (result.size() >= maxResults) {
            return false;
        }
        File[] children = folder.listFiles();
        if (children == null) {
            return true;
        }
        List<File> sorted = sortedChildren(children);

        for (File child : sorted) {
            if (!child.isDirectory()) {
                result.add(child);
                if (result.size() >= maxResults) {
                    return false;
                }
            }
        }

        for (File child : sorted) {
            if (child.isDirectory() && !shouldExcludeDirectory(child.getName())) {
                boolean shouldContinue = visitAll(child, maxResults, result);
                if (!shouldContinue) {
                    return false;
                }
            }
        }
        return true;
    }

    private static TreeResult computeAndStringifyDirectoryTree(TreeNode item, int maxChars, Counter fileCount,
                                                               int maxDepth, int currentDepth,
                                                               int maxItemsPerDir) {
        if (currentDepth > maxDepth || fileCount.count >= MAX_FILES_TOTAL || maxChars <= 0) {
            return new TreeResult("", true);
        }

        fileCount.count += 1;
        String nodeLine = item.name() + (item.isDirectory() ? "/" : "") + "\n";
        if (nodeLine.length() > maxChars) {
            return new TreeResult("", true);
        }

        StringBuilder content = new StringBuilder(nodeLine);
        boolean wasCutOff = false;
        int remainingChars = maxChars - nodeLine.length();

        if (item.isDirectory() && (currentDepth == 0 || !shouldExcludeDirectory(item.name()))) {
            List<TreeNode> children = item.children();
            if (!children.isEmpty()) {
                TreeResult childrenResult = renderChildrenCombined(
                        children,
                        remainingChars,
                        "",
                        fileCount,
                        maxDepth,
                        currentDepth,
                        maxItemsPerDir);
                content.append(childrenResult.content);
                wasCutOff = childrenResult.wasCutOff;
            }
        }

        return new TreeResult(content.toString(), wasCutOff);
    }

    private static TreeResult renderChildrenCombined(List<TreeNode> children, int maxChars, String parentPrefix,
                                                     Counter fileCount, int maxDepth, int currentDepth,
                                                     int maxItemsPerDir) {
        int effectiveMaxItemsPerDir = currentDepth == 0 ? Integer.MAX_VALUE : maxItemsPerDir;
        int nextDepth = currentDepth + 1;
        StringBuilder childrenContent = new StringBuilder();
        boolean childrenCutOff = false;
        int remainingChars = maxChars;

        if (nextDepth > maxDepth) {
            return new TreeResult("", true);
        }

        List<TreeNode> itemsToProcess = children;
        boolean hasMoreItems = false;
        if (children.size() > effectiveMaxItemsPerDir) {
            itemsToProcess = children.subList(0, effectiveMaxItemsPerDir);
            hasMoreItems = true;
        }

        for (int i = 0; i < itemsToProcess.size(); i++) {
            if (fileCount.count >= MAX_FILES_TOTAL) {
                childrenCutOff = true;
                break;
            }

            TreeNode child = itemsToProcess.get(i);
            boolean isLast = i == itemsToProcess.size() - 1 && !hasMoreItems;
            String branchSymbol = isLast ? "`-- " : "|-- ";
            String childLine = parentPrefix + branchSymbol + child.name() + (child.isDirectory() ? "/" : "") + "\n";

            if (childLine.length() > remainingChars) {
                childrenCutOff = true;
                break;
            }

            childrenContent.append(childLine);
            remainingChars -= childLine.length();
            fileCount.count += 1;

            String nextLevelPrefix = parentPrefix + (isLast ? "    " : "|   ");
            if (child.isDirectory() && !shouldExcludeDirectory(child.name())) {
                List<TreeNode> childNodes = child.children();
                if (!childNodes.isEmpty()) {
                    TreeResult grandChildrenResult = renderChildrenCombined(
                            childNodes,
                            remainingChars,
                            nextLevelPrefix,
                            fileCount,
                            maxDepth,
                            nextDepth,
                            maxItemsPerDir);
                    if (!grandChildrenResult.content.isEmpty()) {
                        childrenContent.append(grandChildrenResult.content);
                        remainingChars -= grandChildrenResult.content.length();
                    }
                    if (grandChildrenResult.wasCutOff) {
                        childrenCutOff = true;
                    }
                }
            }
        }

        if (hasMoreItems) {
            int remainingCount = children.size() - itemsToProcess.size();
            String truncatedLine = parentPrefix + "`-- (" + remainingCount + " more items not shown...)\n";
            if (truncatedLine.length() <= remainingChars) {
                childrenContent.append(truncatedLine);
            }
            childrenCutOff = true;
        }

        return new TreeResult(childrenContent.toString(), childrenCutOff);
    }

    private interface TreeNode {
        String name();
        boolean isDirectory();
        List<TreeNode> children();
    }

    private static TreeNode fileTreeNode(final File file) {
        return new TreeNode() {
            @Override
            public String name() {
                return file.getName();
            }

            @Override
            public boolean isDirectory() {
                return file.isDirectory();
            }

            @Override
            public List<TreeNode> children() {
                File[] files = file.listFiles();
                if (files == null || files.length == 0) {
                    return Collections.emptyList();
                }
                List<File> sorted = sortedChildren(files);
                List<TreeNode> nodes = new ArrayList<>(sorted.size());
                for (File child : sorted) {
                    nodes.add(fileTreeNode(child));
                }
                return nodes;
            }
        };
    }

    private static TreeNode workspaceTreeNode(final WorkspaceFileSystem fs,
                                              final String name,
                                              final String relativePath,
                                              final boolean directory) {
        return new TreeNode() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public boolean isDirectory() {
                return directory;
            }

            @Override
            public List<TreeNode> children() {
                if (!directory) {
                    return Collections.emptyList();
                }
                List<WorkspaceFileSystem.FileEntry> entries = fs.list(relativePath);
                if (entries == null || entries.isEmpty()) {
                    return Collections.emptyList();
                }
                List<WorkspaceFileSystem.FileEntry> sorted = new ArrayList<>(entries);
                sorted.sort(Comparator
                        .comparing((WorkspaceFileSystem.FileEntry e) -> !e.isDirectory())
                        .thenComparing(WorkspaceFileSystem.FileEntry::getName, String.CASE_INSENSITIVE_ORDER));
                List<TreeNode> nodes = new ArrayList<>(sorted.size());
                for (WorkspaceFileSystem.FileEntry entry : sorted) {
                    nodes.add(workspaceTreeNode(fs, entry.getName(), entry.getRelativePath(), entry.isDirectory()));
                }
                return nodes;
            }
        };
    }

    private static List<File> sortedChildren(File[] children) {
        List<File> files = new ArrayList<>(Arrays.asList(children));
        files.sort(Comparator
                .comparing((File file) -> !file.isDirectory())
                .thenComparing(File::getName, String.CASE_INSENSITIVE_ORDER));
        return files;
    }

    private static final class Counter {
        int count;
    }

    private static final class TreeResult {
        final String content;
        final boolean wasCutOff;

        TreeResult(String content, boolean wasCutOff) {
            this.content = content;
            this.wasCutOff = wasCutOff;
        }
    }
}
