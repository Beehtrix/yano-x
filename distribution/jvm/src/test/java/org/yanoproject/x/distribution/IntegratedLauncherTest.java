package org.yanoproject.x.distribution;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** The `appchain` dispatch that the integrated distribution adds to Yano's launcher (ADR-064 D8). */
class IntegratedLauncherTest {

    private static final Path LAUNCHER = Path.of(System.getProperty("yano.x.test.launcher"));

    @TempDir
    Path root;

    @Test
    void dispatchesEveryCommandToTheBundledToolingFromTheCallerDirectory() throws Exception {
        tool(root.resolve("tools/yano-appchain/bin/yano-appchain"));
        Path caller = Files.createDirectories(root.resolve("caller"));

        Result result = run(caller, Map.of(), "appchain", "cluster", "status", "--json");

        assertThat(result.exitCode()).isZero();
        assertThat(result.stdout()).isEqualTo("cwd=" + caller.toRealPath() + "\nargs=cluster status --json\n");
    }

    @Test
    void ignoresLegacyDevtoolsInstallations() throws Exception {
        tool(root.resolve("yano-devtools/bin/yano-appchain"));
        tool(root.resolve("yano-devtools-1.0/bin/yano-appchain"));

        Result result = run(root, Map.of(), "appchain", "try");

        assertThat(result.exitCode()).isEqualTo(1);
        assertThat(result.stderr()).contains("requires version-matched app-chain tooling");
    }

    @Test
    void helpWithoutToolingExplainsWhereTheCommandsComeFrom() throws Exception {
        Result result = run(root, Map.of(), "appchain");

        assertThat(result.exitCode()).isZero();
        assertThat(result.stdout()).contains("Usage: ./yano.sh appchain <command>");
    }

    @Test
    void anExplicitCliOverrideResolvesAgainstTheCallerDirectory() throws Exception {
        Path caller = Files.createDirectories(root.resolve("caller"));
        tool(caller.resolve("custom-cli"));

        Result result = run(caller, Map.of("YANO_APPCHAIN_CLI", "custom-cli"), "appchain", "new");

        assertThat(result.exitCode()).isZero();
        assertThat(result.stdout()).endsWith("args=new\n");
    }

    /** ADR-068 D7: {@code appchain cutover} runs the tool from the node's own yano.jar, in the caller directory. */
    @Test
    void cutoverRunsFromTheNodeJarInTheCallerDirectory() throws Exception {
        tool(root.resolve("tools/yano-appchain/bin/yano-appchain"));
        stubNodeJar(root.resolve("yano.jar"));
        Path caller = Files.createDirectories(root.resolve("caller"));

        Result result = run(caller, Map.of(), "appchain", "cutover", "report", "--store", "rel/store");

        assertThat(result.exitCode()).as(result.stderr()).isZero();
        assertThat(result.stdout()).isEqualTo("cutover cwd=" + caller.toRealPath() + "\nargs=report --store rel/store\n");
    }

    @Test
    void cutoverWithoutTheNodeJarFails() throws Exception {
        tool(root.resolve("tools/yano-appchain/bin/yano-appchain"));

        Result result = run(root, Map.of(), "appchain", "cutover", "build");

        assertThat(result.exitCode()).isNotZero();
        assertThat(result.stderr()).contains("yano.jar not found");
    }

    /** ADR-076 D8: {@code appchain history} runs the tooling CLI with the node's yano.jar on the classpath. */
    @Test
    void historyRunsTheToolingWithTheNodeJar() throws Exception {
        stubJar(root.resolve("tools/lib/yano-appchain-cli.jar"), "org.yanoproject.x.appchain.cli", "AppChainCli",
                "System.out.println(\"history cwd=\" + System.getProperty(\"user.dir\"));"
                        + "System.out.println(\"cp=\" + System.getProperty(\"java.class.path\"));"
                        + "System.out.println(\"args=\" + String.join(\" \", args));");
        Files.writeString(root.resolve("yano.jar"), "");
        Path caller = Files.createDirectories(root.resolve("caller"));

        Result result = run(caller, Map.of(), "appchain", "history", "verify", "--archive", "rel/archive");

        assertThat(result.exitCode()).as(result.stderr()).isZero();
        assertThat(result.stdout()).contains("history cwd=" + caller.toRealPath() + "\n")
                .contains(root.resolve("yano.jar").toString())
                .endsWith("args=history verify --archive rel/archive\n");
    }

    /**
     * ADR-076 D7: the s3 and file store bundles, installed or optional, follow yano.jar on the history classpath, so
     * {@code --store s3} and {@code --store-dir} find their providers through ServiceLoader.
     */
    @Test
    void historyPutsTheStoreBundlesOnTheClasspath() throws Exception {
        String services = "META-INF/services/org.yanoproject.x.framework.api.appchain.publication."
                + "StatePublicationStoreFactory";
        stubJar(root.resolve("tools/lib/yano-appchain-cli.jar"), "org.yanoproject.x.appchain.cli", "AppChainCli",
                "try { var found = AppChainCli.class.getClassLoader().getResources(\"" + services + "\");"
                        + " while (found.hasMoreElements()) { try (var in = found.nextElement().openStream()) {"
                        + " System.out.println(\"provider=\" + new String(in.readAllBytes()).trim()); } } }"
                        + " catch (Exception e) { throw new RuntimeException(e); }");
        Files.writeString(root.resolve("yano.jar"), "");
        serviceJar(root.resolve("plugins/yano-x-publication-file-bundle-1.0.jar"), services,
                "org.yanoproject.x.publication.file.FilePublicationStoreFactory");
        serviceJar(root.resolve("optional-plugins/yano-x-objectstore-s3-bundle-1.0.jar"), services,
                "org.yanoproject.x.objectstore.s3.publication.S3PublicationStoreFactory");
        serviceJar(root.resolve("plugins/yano-x-ipfs-bundle-1.0.jar"), services,
                "org.yanoproject.x.ipfs.IpfsPublicationStoreFactory");

        Result result = run(root, Map.of(), "appchain", "history", "verify", "--store-dir", "bucket");

        assertThat(result.exitCode()).as(result.stderr()).isZero();
        assertThat(result.stdout())
                .contains("provider=org.yanoproject.x.publication.file.FilePublicationStoreFactory")
                .contains("provider=org.yanoproject.x.objectstore.s3.publication.S3PublicationStoreFactory")
                .doesNotContain("Ipfs");
    }

    private static void serviceJar(Path jar, String entry, String provider) throws IOException {
        Files.createDirectories(jar.getParent());
        try (var out = new java.util.jar.JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new java.util.jar.JarEntry(entry));
            out.write((provider + "\n").getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
    }

    @Test
    void historyWithoutTheNodeJarFails() throws Exception {
        Files.createDirectories(root.resolve("tools/lib"));

        Result result = run(root, Map.of(), "appchain", "history", "verify");

        assertThat(result.exitCode()).isNotZero();
        assertThat(result.stderr()).contains("needs the Yano X JVM distribution");
    }

    /** A jar whose only class is the cutover entry point, printing its directory and arguments. */
    private void stubNodeJar(Path jar) throws IOException {
        Path sources = Files.createDirectories(root.resolve("stub-src/org/yanoproject/x/framework/runtime/appchain"));
        Path source = sources.resolve("AppChainCutover.java");
        Files.writeString(source, """
                package org.yanoproject.x.framework.runtime.appchain;
                public final class AppChainCutover {
                    public static void main(String[] args) {
                        System.out.println("cutover cwd=" + System.getProperty("user.dir"));
                        System.out.println("args=" + String.join(" ", args));
                    }
                }
                """);
        Path classes = Files.createDirectories(root.resolve("stub-classes"));
        javax.tools.JavaCompiler compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        assertThat(compiler.run(null, null, null, "-d", classes.toString(), source.toString())).isZero();
        Path compiled = classes.resolve("org/yanoproject/x/framework/runtime/appchain/AppChainCutover.class");
        try (var out = new java.util.jar.JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new java.util.jar.JarEntry(
                    "org/yanoproject/x/framework/runtime/appchain/AppChainCutover.class"));
            out.write(Files.readAllBytes(compiled));
            out.closeEntry();
        }
    }

    /** A jar holding one class whose main runs {@code body}. */
    private void stubJar(Path jar, String packageName, String className, String body) throws IOException {
        Path sources = Files.createDirectories(root.resolve("stub-src-" + className + "/"
                + packageName.replace('.', '/')));
        Path source = sources.resolve(className + ".java");
        Files.writeString(source, "package " + packageName + ";\npublic final class " + className
                + " { public static void main(String[] args) { " + body + " } }\n");
        Path classes = Files.createDirectories(root.resolve("stub-classes-" + className));
        javax.tools.JavaCompiler compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        assertThat(compiler.run(null, null, null, "-d", classes.toString(), source.toString())).isZero();
        String entry = packageName.replace('.', '/') + "/" + className + ".class";
        Files.createDirectories(jar.getParent());
        try (var out = new java.util.jar.JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new java.util.jar.JarEntry(entry));
            out.write(Files.readAllBytes(classes.resolve(entry)));
            out.closeEntry();
        }
    }

    private static void tool(Path path) throws IOException {
        Files.createDirectories(path.getParent());
        Files.writeString(path, "#!/usr/bin/env bash\necho \"cwd=$PWD\"\necho \"args=$*\"\n");
        assertThat(path.toFile().setExecutable(true)).isTrue();
    }

    private Result run(Path directory, Map<String, String> environment, String... arguments) throws Exception {
        Path launcher = root.resolve("yano.sh");
        if (!Files.exists(launcher)) {
            Files.copy(LAUNCHER, launcher);
        }
        List<String> command = new ArrayList<>(List.of("bash", launcher.toString()));
        command.addAll(List.of(arguments));
        ProcessBuilder builder = new ProcessBuilder(command).directory(directory.toFile());
        builder.environment().remove("YANO_APPCHAIN_CLI");
        builder.environment().putAll(environment);
        Path stdout = root.resolve("stdout.txt");
        Path stderr = root.resolve("stderr.txt");
        Process process = builder.redirectOutput(stdout.toFile()).redirectError(stderr.toFile()).start();
        assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
        return new Result(process.exitValue(), Files.readString(stdout, StandardCharsets.UTF_8),
                Files.readString(stderr, StandardCharsets.UTF_8));
    }

    private record Result(int exitCode, String stdout, String stderr) {
    }
}
