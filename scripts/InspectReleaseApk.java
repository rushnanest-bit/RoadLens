import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Release APK security inspection tool for RoadLens.
 * Inspects merged manifest, permissions, exported components, debuggable/backup flags,
 * network security configuration, embedded key files, and secret patterns.
 */
public class InspectReleaseApk {

    private static final Set<String> ALLOWED_PERMISSIONS = Set.of(
        "android.permission.INTERNET",
        "android.permission.ACCESS_NETWORK_STATE",
        "android.permission.CAMERA",
        "android.permission.ACCESS_FINE_LOCATION",
        "android.permission.ACCESS_COARSE_LOCATION",
        "android.permission.ACCESS_WIFI_STATE",
        "com.roadlens.app.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
    );

    private static final List<Pattern> SECRET_PATTERNS = List.of(
        Pattern.compile("-----BEGIN [A-Z ]*PRIVATE KEY-----"),
        Pattern.compile("AKIA[0-9A-Z]{16}"),
        Pattern.compile("AIza[0-9A-Za-z\\-_]{35}"),
        Pattern.compile("ghp_[0-9A-Za-z]{36}"),
        Pattern.compile("github_pat_[0-9A-Za-z_]{22,}"),
        Pattern.compile("sk-[A-Za-z0-9]{20,}")
    );

    private static final List<String> SENSITIVE_EXTENSIONS = List.of(
        ".jks", ".keystore", ".p12", ".pfx", ".pem", ".key", "local.properties"
    );

    record Finding(String severity, String check, String detail) {}

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("Usage: java InspectReleaseApk.java <release-apk-path> <aapt2-path> [report-dir]");
            System.exit(2);
        }
        Path apkPath = Path.of(args[0]);
        Path aapt2Path = Path.of(args[1]);
        Path reportDir = Path.of(args.length >= 3 ? args[2] : "app/build/reports/apk-security");
        Files.createDirectories(reportDir);

        if (!Files.isRegularFile(apkPath)) {
            System.err.println("Release APK not found: " + apkPath);
            System.exit(2);
        }

        List<Finding> findings = new ArrayList<>();
        String manifestTree = runAapt2(aapt2Path, "dump", "xmltree", apkPath.toString(), "--file", "AndroidManifest.xml");
        String netSecPath = resolveNetworkSecurityConfigPath(aapt2Path, apkPath, manifestTree);
        String netSecTree = netSecPath != null
            ? runAapt2Optional(aapt2Path, "dump", "xmltree", apkPath.toString(), "--file", netSecPath)
            : "";

        inspectManifestFlags(manifestTree, findings);
        List<String> permissions = inspectPermissions(manifestTree, findings);
        List<String> exportedComponents = inspectExportedComponents(manifestTree, findings);
        inspectNetworkSecurity(manifestTree, netSecPath, netSecTree, findings);
        inspectApkEntriesAndStrings(apkPath, findings);

        long criticalOrHigh = findings.stream()
            .filter(f -> f.severity.equals("CRITICAL") || f.severity.equals("HIGH"))
            .count();

        String md = buildMarkdownReport(apkPath, permissions, exportedComponents, findings, criticalOrHigh);
        String json = buildJsonReport(apkPath, permissions, exportedComponents, findings, criticalOrHigh);
        Files.writeString(reportDir.resolve("release-apk-security-report.md"), md, StandardCharsets.UTF_8);
        Files.writeString(reportDir.resolve("release-apk-security-report.json"), json, StandardCharsets.UTF_8);

        System.out.println(md);
        if (criticalOrHigh > 0) {
            System.err.println("Release APK security gate FAILED with " + criticalOrHigh + " CRITICAL/HIGH finding(s).");
            System.exit(1);
        }
        System.out.println("Release APK security gate PASSED with 0 CRITICAL/HIGH findings.");
    }

    private static void inspectManifestFlags(String tree, List<Finding> findings) {
        if (containsAttr(tree, "debuggable", "=true")) {
            findings.add(new Finding("CRITICAL", "Debuggable Release", "android:debuggable is true in release manifest."));
        } else {
            findings.add(new Finding("PASS", "Debuggable Release", "android:debuggable is absent/false in release manifest."));
        }
        if (containsAttr(tree, "allowBackup", "=true")) {
            findings.add(new Finding("HIGH", "Backup Policy", "android:allowBackup is true; application data may be backed up."));
        } else if (!containsAttr(tree, "allowBackup", "=false")) {
            findings.add(new Finding("HIGH", "Backup Policy", "android:allowBackup is not explicitly set to false (Android defaults to true)."));
        } else {
            findings.add(new Finding("PASS", "Backup Policy", "android:allowBackup is explicitly false."));
        }
        if (containsAttr(tree, "usesCleartextTraffic", "=true")) {
            findings.add(new Finding("CRITICAL", "Cleartext Flag", "android:usesCleartextTraffic is true in release manifest."));
        } else {
            findings.add(new Finding("PASS", "Cleartext Flag", "android:usesCleartextTraffic is false/disabled."));
        }
    }

    private static List<String> inspectPermissions(String tree, List<Finding> findings) {
        Set<String> permissions = new LinkedHashSet<>();
        String[] lines = tree.split("\\R");
        boolean inPerm = false;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("E: uses-permission ")) {
                inPerm = true;
            } else if (trimmed.startsWith("E: ")) {
                inPerm = false;
            } else if (inPerm && trimmed.contains(":name(")) {
                String val = extractQuotedValue(trimmed);
                if (!val.isEmpty()) permissions.add(val);
            }
        }
        for (String perm : permissions) {
            if (!ALLOWED_PERMISSIONS.contains(perm)) {
                findings.add(new Finding("HIGH", "Unexpected Permission", "Unapproved permission in release APK: " + perm));
            }
        }
        if (findings.stream().noneMatch(f -> f.check.equals("Unexpected Permission"))) {
            findings.add(new Finding("PASS", "Manifest Permissions", "All " + permissions.size() + " permissions match expected allowlist."));
        }
        return new ArrayList<>(permissions);
    }

    private static List<String> inspectExportedComponents(String tree, List<Finding> findings) {
        List<String> exported = new ArrayList<>();
        String[] lines = tree.split("\\R");
        String compType = null;
        int compIndent = -1;
        String compName = "";
        boolean isExported = false;
        boolean hasLauncher = false;
        String compPermission = "";

        for (String raw : lines) {
            int indent = raw.indexOf(raw.trim());
            String trimmed = raw.trim();
            if (trimmed.startsWith("E: activity ") || trimmed.startsWith("E: activity-alias ")
                || trimmed.startsWith("E: service ") || trimmed.startsWith("E: receiver ")
                || trimmed.startsWith("E: provider ")) {
                evaluateComponent(compType, compName, isExported, hasLauncher, compPermission, exported, findings);
                compType = trimmed.split("\\s+")[1];
                compIndent = indent;
                compName = "";
                isExported = false;
                hasLauncher = false;
                compPermission = "";
            } else if (compType != null && indent <= compIndent && trimmed.startsWith("E: ")) {
                evaluateComponent(compType, compName, isExported, hasLauncher, compPermission, exported, findings);
                compType = null;
            } else if (compType != null) {
                if (trimmed.contains(":name(") && compName.isEmpty() && indent <= compIndent + 4) {
                    compName = extractQuotedValue(trimmed);
                } else if (trimmed.contains(":exported(") && trimmed.contains("=true")) {
                    isExported = true;
                } else if (trimmed.contains(":permission(") && indent <= compIndent + 4) {
                    compPermission = extractQuotedValue(trimmed);
                } else if (trimmed.contains("android.intent.category.LAUNCHER")) {
                    hasLauncher = true;
                }
            }
        }
        evaluateComponent(compType, compName, isExported, hasLauncher, compPermission, exported, findings);
        if (findings.stream().noneMatch(f -> f.check.equals("Exported Component"))) {
            findings.add(new Finding("PASS", "Exported Components", "Only launcher MainActivity and permission-protected components are exported."));
        }
        return exported;
    }

    private static void evaluateComponent(
        String type, String name, boolean exported, boolean hasLauncher, String permission,
        List<String> exportedList, List<Finding> findings
    ) {
        if (type == null || !exported) return;
        String desc = type + " " + name + (permission.isEmpty() ? "" : " (permission=" + permission + ")");
        exportedList.add(desc);
        boolean isMainLauncher = "activity".equals(type) && "com.roadlens.app.MainActivity".equals(name) && hasLauncher;
        boolean hasRestrictedPermission = "android.permission.DUMP".equals(permission);
        if (!isMainLauncher && !hasRestrictedPermission) {
            findings.add(new Finding("CRITICAL", "Exported Component", "Unprotected exported component: " + desc));
        }
    }

    private static String resolveNetworkSecurityConfigPath(Path aapt2, Path apkPath, String manifestTree) {
        String resId = null;
        Pattern resIdPattern = Pattern.compile(":networkSecurityConfig\\([^)]*\\)=@(0x[0-9a-fA-F]+)");
        for (String line : manifestTree.split("\\R")) {
            Matcher m = resIdPattern.matcher(line);
            if (m.find()) {
                resId = m.group(1).toLowerCase();
                break;
            }
        }
        if (resId == null) {
            return null;
        }
        String resourcesDump = runAapt2Optional(aapt2, "dump", "resources", apkPath.toString());
        if (!resourcesDump.isBlank()) {
            String[] lines = resourcesDump.split("\\R");
            Pattern filePattern = Pattern.compile("\\(file\\)\\s+(\\S+\\.xml)\\b");
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i].trim();
                if (line.startsWith("resource " + resId + " ") || line.endsWith(" xml/network_security_config")) {
                    for (int j = i + 1; j < Math.min(i + 5, lines.length); j++) {
                        Matcher fm = filePattern.matcher(lines[j]);
                        if (fm.find()) {
                            return fm.group(1);
                        }
                    }
                }
            }
        }
        return "res/xml/network_security_config.xml";
    }

    private static void inspectNetworkSecurity(String manifestTree, String netSecPath, String netSecTree, List<Finding> findings) {
        if (!manifestTree.contains(":networkSecurityConfig(")) {
            findings.add(new Finding("HIGH", "Network Security Config", "android:networkSecurityConfig attribute missing in release manifest."));
            return;
        }
        if (netSecTree == null || netSecTree.isBlank()) {
            findings.add(new Finding("HIGH", "Network Security Config", "Resolved network_security_config.xml (" + netSecPath + ") could not be inspected."));
            return;
        }
        boolean failed = false;
        if (netSecTree.contains("cleartextTrafficPermitted=true")) {
            findings.add(new Finding("CRITICAL", "Network Security Config", "Cleartext traffic permitted in release network_security_config.xml (" + netSecPath + ")."));
            failed = true;
        } else if (!netSecTree.contains("cleartextTrafficPermitted=false")) {
            findings.add(new Finding("HIGH", "Network Security Config", "Explicit cleartextTrafficPermitted=false missing in " + netSecPath + "."));
            failed = true;
        }
        if (netSecTree.contains("127.0.0.1") || netSecTree.contains("localhost")) {
            findings.add(new Finding("CRITICAL", "Network Security Config", "Debug localhost exception leaked into release APK (" + netSecPath + ")."));
            failed = true;
        }
        if (netSecTree.contains("\"user\"")) {
            findings.add(new Finding("HIGH", "Certificate Trust", "User-added CAs trusted in release network_security_config.xml (" + netSecPath + ")."));
            failed = true;
        }
        if (!failed) {
            findings.add(new Finding("PASS", "Network Security Config", "Release config (" + netSecPath + ") enforces HTTPS (cleartextTrafficPermitted=false) with system CAs only."));
        }
    }

    private static void inspectApkEntriesAndStrings(Path apkPath, List<Finding> findings) throws IOException {
        try (ZipFile zip = new ZipFile(apkPath.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) continue;
                String name = entry.getName().toLowerCase();
                for (String ext : SENSITIVE_EXTENSIONS) {
                    if (name.endsWith(ext)) {
                        findings.add(new Finding("CRITICAL", "Embedded Key/Config", "Sensitive file packaged in APK: " + entry.getName()));
                    }
                }
                if (name.startsWith("assets/") || name.endsWith(".dex") || name.endsWith(".properties")) {
                    if (name.endsWith(".onnx") || name.endsWith(".png") || name.endsWith(".jpg") || name.endsWith(".mp4")) {
                        continue;
                    }
                    byte[] data = readAllBytes(zip.getInputStream(entry));
                    String text = new String(data, StandardCharsets.ISO_8859_1);
                    for (Pattern p : SECRET_PATTERNS) {
                        Matcher m = p.matcher(text);
                        if (m.find()) {
                            findings.add(new Finding("CRITICAL", "Embedded Secret", "Secret pattern matched in " + entry.getName() + " (value redacted)."));
                        }
                    }
                }
            }
        }
        if (findings.stream().noneMatch(f -> f.check.equals("Embedded Key/Config") || f.check.equals("Embedded Secret"))) {
            findings.add(new Finding("PASS", "Embedded Secrets", "Zero keystores, private keys, or secret patterns detected inside release APK."));
        }
    }

    private static byte[] readAllBytes(InputStream in) throws IOException {
        try (in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int r;
            while ((r = in.read(buf)) != -1) out.write(buf, 0, r);
            return out.toByteArray();
        }
    }

    private static boolean containsAttr(String tree, String attr, String suffix) {
        return Arrays.stream(tree.split("\\R")).anyMatch(l -> l.contains(":" + attr + "(") && l.contains(suffix));
    }

    private static String extractQuotedValue(String line) {
        int start = line.indexOf('"');
        int end = start >= 0 ? line.indexOf('"', start + 1) : -1;
        return (start >= 0 && end > start) ? line.substring(start + 1, end) : "";
    }

    private static String runAapt2(Path aapt2, String... cmdArgs) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(aapt2.toString());
        cmd.addAll(Arrays.asList(cmdArgs));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = p.waitFor();
        if (code != 0) throw new IllegalStateException("aapt2 failed (" + code + "): " + out);
        return out;
    }

    private static String runAapt2Optional(Path aapt2, String... cmdArgs) {
        try { return runAapt2(aapt2, cmdArgs); } catch (Exception e) { return ""; }
    }

    private static String buildMarkdownReport(
        Path apkPath, List<String> permissions, List<String> exported, List<Finding> findings, long criticalOrHigh
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("# RoadLens Release APK Security Report\n\n");
        sb.append("- **APK:** `").append(apkPath.getFileName()).append("`\n");
        sb.append("- **Size:** ").append(new File(apkPath.toString()).length()).append(" bytes\n");
        sb.append("- **Critical/High Findings:** ").append(criticalOrHigh).append("\n\n");
        sb.append("## Permissions\n");
        for (String p : permissions) sb.append("- `").append(p).append("`\n");
        sb.append("\n## Exported Components\n");
        for (String e : exported) sb.append("- `").append(e).append("`\n");
        sb.append("\n## Security Checks\n");
        for (Finding f : findings) {
            sb.append("- **[").append(f.severity).append("]** ").append(f.check).append(": ").append(f.detail).append("\n");
        }
        return sb.toString();
    }

    private static String buildJsonReport(
        Path apkPath, List<String> permissions, List<String> exported, List<Finding> findings, long criticalOrHigh
    ) {
        StringBuilder sb = new StringBuilder("{\n");
        sb.append("  \"apk\": \"").append(escape(apkPath.getFileName().toString())).append("\",\n");
        sb.append("  \"criticalOrHighCount\": ").append(criticalOrHigh).append(",\n");
        sb.append("  \"findings\": [\n");
        for (int i = 0; i < findings.size(); i++) {
            Finding f = findings.get(i);
            sb.append("    {\"severity\": \"").append(escape(f.severity))
              .append("\", \"check\": \"").append(escape(f.check))
              .append("\", \"detail\": \"").append(escape(f.detail)).append("\"}")
              .append(i + 1 < findings.size() ? "," : "").append("\n");
        }
        sb.append("  ]\n}\n");
        return sb.toString();
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ");
    }
}
