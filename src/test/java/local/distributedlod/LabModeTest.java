package local.distributedlod;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

public final class LabModeTest {
    private static int checks;
    private static Path stand;
    private static int caseNumber;

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
        checks++;
    }
    private static Properties properties(String... entries) {
        var p = new Properties();
        for (int i=0; i<entries.length; i+=2) p.setProperty(entries[i], entries[i+1]);
        return p;
    }
    private static Properties optedIn(String role) {
        return properties("dlod.lab", "true", "dlod.role", role);
    }
    private static Path directory(String markerRole) throws Exception {
        Path directory = Files.createDirectory(stand.resolve("case-" + caseNumber++));
        if (markerRole != null) Files.writeString(directory.resolve(LabMode.MARKER_FILE), LabMode.MARKER_PREFIX + markerRole + "\n");
        return directory;
    }
    private static void disabled(Properties p, boolean client, Path directory, String reason) {
        var mode = LabMode.resolve(p, client, directory);
        check(!mode.enabled() && mode.role() == LabMode.Role.DISABLED
                && !mode.contributing() && mode.mailbox() == null && mode.reason().equals(reason), reason);
    }
    public static void main(String[] args) throws Exception {
        Path build = Path.of("build").toAbsolutePath();
        Files.createDirectories(build);
        stand = Files.createTempDirectory(build, "activation-test-");
        disabled(properties(), false, null, "lab-not-enabled");
        disabled(properties("dlod.role", "coordinator"), false, null, "lab-not-enabled");
        disabled(properties("dlod.worker", "true"), true, null, "lab-not-enabled");
        disabled(properties("dlod.lab", "false", "dlod.role", "coordinator"), false, null, "lab-not-enabled");
        disabled(properties("dlod.lab", "yes", "dlod.role", "coordinator"), false, null, "lab-not-enabled");
        disabled(optedIn("unknown"), false, null, "invalid-lab-role");
        disabled(properties("dlod.lab", "true"), false, null, "invalid-lab-role");
        disabled(optedIn("client"), false, null, "lab-role-side-mismatch");
        disabled(optedIn("coordinator"), true, null, "lab-role-side-mismatch");
        disabled(optedIn("worker"), true, null, "lab-role-side-mismatch");
        disabled(optedIn("coordinator"), false, directory(null), "missing-or-wrong-lab-marker");
        disabled(optedIn("coordinator"), false, directory("worker"), "missing-or-wrong-lab-marker");

        Path oversized = directory(null);
        Files.writeString(oversized.resolve(LabMode.MARKER_FILE), "x".repeat(129));
        disabled(optedIn("coordinator"), false, oversized, "missing-or-wrong-lab-marker");
        Path badUtf8 = directory(null);
        Files.write(badUtf8.resolve(LabMode.MARKER_FILE), new byte[]{(byte)0x80});
        disabled(optedIn("coordinator"), false, badUtf8, "unreadable-lab-marker");
        Path markerDirectory = directory(null);
        Files.createDirectory(markerDirectory.resolve(LabMode.MARKER_FILE));
        disabled(optedIn("coordinator"), false, markerDirectory, "missing-or-wrong-lab-marker");

        var coordinator = LabMode.resolve(optedIn("coordinator"), false, directory("coordinator"));
        check(coordinator.enabled() && coordinator.role() == LabMode.Role.COORDINATOR && !coordinator.contributing(), "coordinator opt-in");
        var viewer = LabMode.resolve(optedIn("client"), true, directory("client"));
        check(viewer.enabled() && viewer.role() == LabMode.Role.CLIENT && !viewer.contributing() && viewer.mailbox() == null, "viewer opt-in without worker");
        var inheritedWorker = optedIn("coordinator");
        inheritedWorker.setProperty("dlod.worker", "true");
        check(!LabMode.resolve(inheritedWorker, false, directory("coordinator")).contributing(), "server cannot advertise client contribution");

        Path workerDirectory = directory("worker");
        disabled(optedIn("worker"), false, workerDirectory, "missing-lab-mailbox");
        var worker = optedIn("worker");
        worker.setProperty("dlod.mailbox", stand.resolve("mailbox").toString());
        var workerMode = LabMode.resolve(worker, false, workerDirectory);
        check(workerMode.enabled() && workerMode.role() == LabMode.Role.WORKER && workerMode.mailbox().equals(stand.resolve("mailbox")), "isolated worker opt-in");
        worker.setProperty("dlod.mailbox", stand.resolve("elsewhere").toString());
        disabled(worker, false, workerDirectory, "lab-mailbox-outside-stand");
        worker.setProperty("dlod.mailbox", "bad\0path");
        disabled(worker, false, workerDirectory, "invalid-lab-mailbox");

        var contributor = optedIn("client");
        contributor.setProperty("dlod.worker", "true");
        Path clientDirectory = directory("client");
        disabled(contributor, true, clientDirectory, "missing-lab-mailbox");
        contributor.setProperty("dlod.mailbox", stand.resolve("mailbox").toString());
        var contributing = LabMode.resolve(contributor, true, clientDirectory);
        check(contributing.enabled() && contributing.contributing() && contributing.mailbox().equals(stand.resolve("mailbox")), "client explicitly contributes");
        contributor.setProperty("dlod.worker", "false");
        check(!LabMode.resolve(contributor, true, clientDirectory).contributing(), "contribution independently disabled");
        contributor.setProperty("dlod.lab", "false");
        disabled(contributor, true, clientDirectory, "lab-not-enabled");
        System.out.println("LAB_MODE_TEST_PASS checks=" + checks);
    }
}
