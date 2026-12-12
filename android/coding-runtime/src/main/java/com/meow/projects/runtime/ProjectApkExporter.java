package com.meow.projects.runtime;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import com.android.apksig.ApkSigner;
import com.android.apksig.ApkVerifier;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.Collections;
import java.util.Comparator;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import javax.security.auth.x500.X500Principal;

/** Signs generated apps for installation under their own Android package. */
public final class ProjectApkExporter {
    private static final String KEY_ALIAS = "meow-workspace-app-signing-v1";
    private static final String MANIFEST = "AndroidManifest.xml";
    private static final String RESOURCES = "resources.arsc";
    private static final String APP_ASSETS = "assets/app/";
    private final Context context;
    private final Path projects;

    ProjectApkExporter(Context context, Path root) {
        this.context = context;
        this.projects = root.resolve("coding_projects");
    }

    public void build(String projectPath, String name, String packageName, int revision) throws Exception {
        Path project = checkedProject(projectPath, name, packageName, revision);
        Path page = project.resolve("app.html");
        sign(project, page, null, readSource(page), name, packageName, ProjectManifest.SHELL_ACTIVITY, revision);
    }

    public String buildNative(String projectPath, String sourcePath, String name, String packageName,
                              String activity, int revision) throws Exception {
        return compileNative(projectPath, sourcePath, name, packageName, activity, revision, true);
    }

    public String checkNative(String projectPath, String sourcePath, String name, String packageName,
                              String activity, int revision) throws Exception {
        return compileNative(projectPath, sourcePath, name, packageName, activity, revision, false);
    }

    private String compileNative(String projectPath, String sourcePath, String name, String packageName,
                                 String activity, int revision, boolean publishApk) throws Exception {
        Path project = checkedProject(projectPath, name, packageName, revision);
        Path sources = Paths.get(sourcePath).toRealPath();
        if (!project.equals(sources.getParent()) || !Files.isDirectory(sources)
            || !sources.getFileName().toString().startsWith(".java-")
            || !activity.matches("(?:[A-Za-z_][A-Za-z0-9_]*\\.){2,}MainActivity")) {
            throw new IOException("Invalid Java sources or entry activity.");
        }
        Path scratch = Files.createTempDirectory(project, ".compile-");
        try {
            Path api = scratch.resolve("android.jar");
            try (InputStream asset = context.getAssets().open("meow_workspace/native-api.jar")) {
                Files.copy(asset, api);
            }
            Path dex = NativeJavaCompiler.compile(api, sources, scratch, activity);
            if (!publishApk) return null;
            StringBuilder contents = new StringBuilder();
            try (var files = Files.newDirectoryStream(sources, "*.java")) {
                for (Path file : files) contents.append(readSource(file)).append('\n');
            }
            sign(project, null, dex, contents.toString(), name, packageName, activity, revision);
            return null;
        } catch (NativeJavaCompiler.SourceErrors errors) {
            return errors.getMessage();
        } catch (LinkageError error) {
            throw new IOException("The Android compiler could not start on this phone. " + error.getMessage(), error);
        } finally {
            try (var files = Files.walk(scratch)) {
                for (Path file : (Iterable<Path>) files.sorted(Comparator.reverseOrder())::iterator) Files.delete(file);
            }
        }
    }

    private Path checkedProject(String projectPath, String name, String packageName, int revision) throws IOException {
        Path project = Paths.get(projectPath).toRealPath();
        if (!projects.toRealPath().equals(project.getParent())
            || !project.getFileName().toString().matches("[0-9a-f]{12}")
            || !packageName.matches("com\\.meow\\.projects\\.a[a-z0-9]{9,32}")
            || name.trim().isEmpty() || name.length() > 96 || name.codePoints().anyMatch(Character::isISOControl)
            || revision < 1) {
            throw new IOException("Invalid app name, id, or revision.");
        }
        return project;
    }

    private void sign(Path project, Path page, Path dex, String source, String name, String packageName,
                      String activity, int revision) throws Exception {
        Path unsigned = Files.createTempFile(project, "unsigned-", ".apk");
        Path signed = Files.createTempFile(project, "signed-", ".apk");
        try {
            writeApk(unsigned, page, dex, project.resolve("media"), source, name, packageName, activity, revision);
            var signer = new ApkSigner.Builder(Collections.singletonList(signingKey()))
                .setInputApk(unsigned.toFile()).setOutputApk(signed.toFile())
                .setMinSdkVersion(31).setV1SigningEnabled(false).setV2SigningEnabled(true)
                .setV3SigningEnabled(true).setV4SigningEnabled(false).setAlignmentPreserved(false).build();
            signer.sign();
            if (!new ApkVerifier.Builder(signed.toFile()).setMinCheckedPlatformVersion(31).build().verify().isVerified()) {
                throw new IOException("Android could not verify this APK signature.");
            }
            Files.move(signed, project.resolve("App.apk"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(unsigned);
            Files.deleteIfExists(signed);
        }
    }

    private void writeApk(Path output, Path page, Path dex, Path media, String source, String name,
                          String packageName, String activity, int revision) throws IOException {
        try (var template = new ZipInputStream(context.getAssets().open("meow_workspace/template.apk"));
             var apk = new ZipOutputStream(Files.newOutputStream(output))) {
            for (ZipEntry entry; (entry = template.getNextEntry()) != null;) {
                String file = entry.getName();
                if (entry.isDirectory() || file.startsWith("META-INF/") || file.startsWith(APP_ASSETS)) continue;
                if (dex != null && file.matches("classes[0-9]*\\.dex")) continue;
                var outputEntry = new ZipEntry(file);
                // Android reads the resource table directly from an aligned, uncompressed ZIP entry.
                if (file.equals(RESOURCES)) {
                    var raw = new ByteArrayOutputStream();
                    copy(template, raw);
                    byte[] table = raw.toByteArray();
                    var crc = new CRC32();
                    crc.update(table);
                    outputEntry.setMethod(ZipEntry.STORED);
                    outputEntry.setSize(table.length);
                    outputEntry.setCrc(crc.getValue());
                    apk.putNextEntry(outputEntry);
                    apk.write(table);
                    apk.closeEntry();
                    continue;
                }
                apk.putNextEntry(outputEntry);
                if (file.equals(MANIFEST)) {
                    var raw = new ByteArrayOutputStream();
                    copy(template, raw);
                    apk.write(ProjectManifest.forProject(raw.toByteArray(), packageName, name, activity, revision));
                } else {
                    copy(template, apk);
                }
                apk.closeEntry();
            }
            if (page != null) addFile(apk, APP_ASSETS + "index.html", page);
            if (dex != null) addFile(apk, "classes.dex", dex);
            String assets = page != null ? APP_ASSETS : "assets/";
            try (var files = Files.newDirectoryStream(media)) {
                for (Path file : files) {
                    String filename = file.getFileName().toString();
                    if (filename.matches("[0-9a-f]{16}\\.[a-z0-9]+") && source.contains("media/" + filename)) {
                        addFile(apk, assets + "media/" + filename, file);
                    }
                }
            }
        }
    }

    private synchronized ApkSigner.SignerConfig signingKey() throws Exception {
        KeyStore keys = KeyStore.getInstance("AndroidKeyStore");
        keys.load(null);
        if (!keys.containsAlias(KEY_ALIAS)) {
            var spec = new KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_VERIFY)
                .setKeySize(2048)
                .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA512)
                .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1, KeyProperties.SIGNATURE_PADDING_RSA_PSS)
                .setCertificateSubject(new X500Principal("CN=Meow App Builder"))
                .setCertificateNotBefore(Date.from(Instant.now().minus(1, ChronoUnit.DAYS)))
                .setCertificateNotAfter(Date.from(Instant.now().plus(3650, ChronoUnit.DAYS)))
                .build();
            var generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore");
            generator.initialize(spec);
            generator.generateKeyPair();
        }
        var entry = (KeyStore.PrivateKeyEntry) keys.getEntry(KEY_ALIAS, null);
        return new ApkSigner.SignerConfig.Builder("Meow", entry.getPrivateKey(),
            Collections.singletonList((X509Certificate) entry.getCertificate())).build();
    }

    private static void addFile(ZipOutputStream apk, String name, Path path) throws IOException {
        apk.putNextEntry(new ZipEntry(name));
        try (InputStream data = Files.newInputStream(path)) { copy(data, apk); }
        apk.closeEntry();
    }

    private static String readSource(Path path) throws IOException {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    private static void copy(InputStream input, OutputStream output) throws IOException {
        var buffer = new byte[128 * 1024];
        for (int size; (size = input.read(buffer)) != -1;) output.write(buffer, 0, size);
    }
}
