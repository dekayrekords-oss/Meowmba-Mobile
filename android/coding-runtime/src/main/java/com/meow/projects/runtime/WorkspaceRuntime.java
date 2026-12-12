package com.meow.projects.runtime;

import android.content.Context;
import android.util.Log;
import com.chaquo.python.Python;
import com.chaquo.python.android.AndroidPlatform;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** Starts the project workspace on demand and keeps its state with the app. */
public final class WorkspaceRuntime {
    public interface Model {
        String generate(String prompt, String profile, DraftTask draft) throws Exception;
    }

    /** Connects the workspace's Stop button to the child that owns the local draft. */
    public static final class DraftTask {
        private boolean stopped;
        private Process child;

        public synchronized boolean isStopped() { return stopped; }

        public synchronized void attach(Process process) {
            child = process;
            if (stopped) child.destroyForcibly();
        }

        public synchronized void detach() { child = null; }

        public synchronized void stop() {
            stopped = true;
            if (child != null) child.destroyForcibly();
        }
    }

    private static String url;

    private WorkspaceRuntime() {}

    public static synchronized String start(Context context, Model model) throws IOException {
        if (url != null) return url;
        Context app = context.getApplicationContext();
        Path root = app.getNoBackupFilesDir().toPath().resolve("meow-projects");
        Path web = Files.createDirectories(root.resolve("web"));
        for (String name : new String[]{"workspace.html", "workspace.css", "workspace.js"}) {
            try (var asset = app.getAssets().open("meow_workspace/" + name)) {
                Files.copy(asset, web.resolve(name), StandardCopyOption.REPLACE_EXISTING);
            }
        }
        try {
            if (!Python.isStarted()) Python.start(new AndroidPlatform(app));
            url = Python.getInstance().getModule("embedded_workspace")
                .callAttr("start", root.toString(), model, new ProjectApkExporter(app, root), app).toString();
            return url;
        } catch (RuntimeException error) {
            Log.w("MeowProjects", "Workspace startup failed", error);
            throw error;
        }
    }
}
