package com.meow.projects.runtime;

import com.android.tools.r8.D8;
import com.android.tools.r8.D8Command;
import com.android.tools.r8.OutputMode;
import org.eclipse.jdt.internal.compiler.batch.Main;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

/** Compiles a project into DEX without loading the project's code into Meow. */
final class NativeJavaCompiler {
    private NativeJavaCompiler() {}

    static final class SourceErrors extends IOException {
        SourceErrors(String report) { super(report); }
    }

    static Path compile(Path apiJar, Path sources, Path scratch, String activity) throws Exception {
        Path classes = Files.createDirectory(scratch.resolve("classes"));
        Path dex = Files.createDirectory(scratch.resolve("dex"));
        var arguments = new ArrayList<>(List.of("-source", "8", "-target", "8", "-proc:none",
            "-encoding", "UTF-8", "-bootclasspath", apiJar.toString(), "-d", classes.toString()));
        try (var files = Files.list(sources)) {
            arguments.addAll(files.sorted().filter(file -> file.getFileName().toString().matches("[A-Z][A-Za-z0-9_]{0,63}\\.java"))
                .map(Path::toString).collect(Collectors.toList()));
        }
        var diagnostics = new StringWriter();
        var printer = new PrintWriter(diagnostics);
        if (!new Main(printer, printer, false, null, null).compile(arguments.toArray(new String[0]))) {
            throw new SourceErrors(diagnostics.toString().trim().replace(sources.toString() + "/", ""));
        }
        if (!Files.isRegularFile(classes.resolve(activity.replace('.', '/') + ".class"))) {
            throw new IOException("Include a public MainActivity in this Android project.");
        }
        List<Path> classFiles;
        try (var tree = Files.walk(classes)) {
            classFiles = tree.filter(path -> path.toString().endsWith(".class")).sorted().collect(Collectors.toList());
        }
        var dexer = Executors.newFixedThreadPool(2);
        try {
            D8.run(D8Command.builder().addProgramFiles(classFiles).addLibraryFiles(apiJar)
                .setMinApiLevel(31).setOutput(dex, OutputMode.DexIndexed).build(), dexer);
        } finally {
            dexer.shutdownNow();
        }
        return dex.resolve("classes.dex");
    }
}
