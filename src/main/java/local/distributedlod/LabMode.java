package local.distributedlod;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Properties;

/** Runtime mode resolver: preserves strict lab opt-in while supporting normal multiplayer production launches. */
record LabMode(Role role, boolean contributing, Path mailbox, String reason) {
    static final String MARKER_FILE = "dlod-lab.marker";
    static final String MARKER_PREFIX = "distributed-lod-lab-v1:";

    enum Role {
        DISABLED("disabled"), COORDINATOR("coordinator"), WORKER("worker"), CLIENT("client");
        final String id;
        Role(String id) { this.id = id; }
    }

    boolean enabled() { return role != Role.DISABLED; }
    boolean isLab() { return "explicit-lab-opt-in".equals(reason); }
    boolean isProduction() { return "production".equals(reason); }

    static LabMode production(boolean clientDistribution) {
        return new LabMode(clientDistribution ? Role.CLIENT : Role.COORDINATOR, clientDistribution, null, "production");
    }

    static LabMode resolve(Properties properties, boolean clientDistribution, Path gameDirectory) {
        if (!"true".equalsIgnoreCase(properties.getProperty("dlod.lab"))) {
            return disabled("lab-not-enabled");
        }
        String requested = properties.getProperty("dlod.role", "");
        Role role = switch (requested) {
            case "coordinator" -> Role.COORDINATOR;
            case "worker" -> Role.WORKER;
            case "client" -> Role.CLIENT;
            default -> Role.DISABLED;
        };
        if (role == Role.DISABLED) return disabled("invalid-lab-role");
        if (clientDistribution != (role == Role.CLIENT)) return disabled("lab-role-side-mismatch");

        Path directory = gameDirectory.toAbsolutePath().normalize();
        Path marker = directory.resolve(MARKER_FILE);
        try {
            if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)
                    || Files.size(marker) > 128
                    || !Files.readString(marker).strip().equals(MARKER_PREFIX + role.id)) {
                return disabled("missing-or-wrong-lab-marker");
            }
        } catch (IOException | SecurityException e) {
            return disabled("unreadable-lab-marker");
        }

        boolean contributing = role == Role.CLIENT
                && "true".equalsIgnoreCase(properties.getProperty("dlod.worker"));
        Path mailbox = null;
        if (role == Role.WORKER || contributing) {
            String configured = properties.getProperty("dlod.mailbox", "");
            if (configured.isBlank()) return disabled("missing-lab-mailbox");
            try {
                mailbox = Path.of(configured).toAbsolutePath().normalize();
                Path parent = directory.getParent();
                if (parent == null || !mailbox.equals(parent.resolve("mailbox"))) {
                    return disabled("lab-mailbox-outside-stand");
                }
            } catch (IllegalArgumentException | SecurityException e) {
                return disabled("invalid-lab-mailbox");
            }
        }
        return new LabMode(role, contributing, mailbox, "explicit-lab-opt-in");
    }

    private static LabMode disabled(String reason) {
        return new LabMode(Role.DISABLED, false, null, reason);
    }
}
