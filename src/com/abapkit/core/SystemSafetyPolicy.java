package com.abapkit.core;

import com.abapkit.core.PermissionPolicy.ChatMode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Per-system permission safety locks (e.g. automatically lock QAS/PRD profiles
 * to Ask read-only mode while allowing Edit/Agent on DEV/Sandbox).
 */
public final class SystemSafetyPolicy {
    public enum EnvironmentTier { SANDBOX, DEV, QAS, PRD }

    private final Path file;

    public SystemSafetyPolicy() {
        this(Path.of(System.getProperty("user.home", "."), ".abapkit", "system_policies.json"));
    }

    public SystemSafetyPolicy(Path file) {
        this.file = file;
    }

    public static EnvironmentTier inferTier(SapSystemProfile profile) {
        if (profile == null) return EnvironmentTier.DEV;
        String label = ((profile.name() == null ? "" : profile.name()) + " "
                + (profile.url() == null ? "" : profile.url())).toUpperCase();
        if (label.matches(".*\\b(PRD|PROD|PRODUCTION|P01|P10|P00)\\b.*")) return EnvironmentTier.PRD;
        if (label.matches(".*\\b(QAS|QA|TEST|UAT|Q01|Q10|PREPROD)\\b.*")) return EnvironmentTier.QAS;
        if (label.matches(".*\\b(SBX|SANDBOX|TRIAL|TMP|LOCAL)\\b.*")) return EnvironmentTier.SANDBOX;
        return EnvironmentTier.DEV;
    }

    public ChatMode maxAllowedMode(SapSystemProfile profile) {
        if (profile == null) return ChatMode.AGENT_AUTO;
        Map<String, String> overrides = loadOverrides();
        String explicit = overrides.get(profile.id());
        if (explicit != null && !explicit.isBlank()) {
            try {
                return ChatMode.valueOf(explicit.trim().toUpperCase());
            } catch (IllegalArgumentException ignored) {
                // Fall back to tier default
            }
        }
        return switch (inferTier(profile)) {
            case PRD, QAS -> ChatMode.ASK;
            case DEV, SANDBOX -> ChatMode.AGENT_AUTO;
        };
    }

    public ChatMode clampMode(SapSystemProfile profile, ChatMode requested) {
        ChatMode safeReq = requested == null ? ChatMode.EDIT_CONFIRM : requested;
        ChatMode max = maxAllowedMode(profile);
        return safeReq.ordinal() > max.ordinal() ? max : safeReq;
    }

    public void setMaxAllowedMode(String systemId, ChatMode mode) throws IOException {
        if (systemId == null || systemId.isBlank() || mode == null) return;
        Map<String, String> map = new LinkedHashMap<>(loadOverrides());
        map.put(systemId, mode.name());
        if (file.getParent() != null) Files.createDirectories(file.getParent());
        Files.writeString(file, Json.stringify(map), StandardCharsets.UTF_8);
    }

    private Map<String, String> loadOverrides() {
        if (!Files.exists(file)) return Map.of();
        try {
            Map<String, Object> raw = Json.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            Map<String, String> out = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : raw.entrySet()) {
                if (e.getValue() != null) out.put(e.getKey(), String.valueOf(e.getValue()));
            }
            return out;
        } catch (Exception ignored) {
            return Map.of();
        }
    }
}
