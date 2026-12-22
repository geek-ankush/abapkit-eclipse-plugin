package com.abapkit.core;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Discovers SAP systems from existing Eclipse ADT ABAP projects in a workspace
 * by reading {@code .destination.properties} files stored by the Semantic File System
 * ({@code .metadata/.plugins/org.eclipse.core.resources.semantic/.cache/<project>/.destination.properties})
 * or directly under project directories. Never reads or stores passwords.
 */
public final class AdtProjectScanner {
    private AdtProjectScanner() {}

    public static List<SapSystemProfile> scanWorkspace(Path workspaceRoot) {
        if (workspaceRoot == null || !Files.isDirectory(workspaceRoot)) return List.of();
        List<SapSystemProfile> found = new ArrayList<>();
        Set<String> seenIds = new LinkedHashSet<>();

        Path semanticCache = workspaceRoot
                .resolve(".metadata")
                .resolve(".plugins")
                .resolve("org.eclipse.core.resources.semantic")
                .resolve(".cache");
        scanChildDirectories(semanticCache, found, seenIds);
        scanChildDirectories(workspaceRoot, found, seenIds);
        return found;
    }

    private static void scanChildDirectories(Path parentDir, List<SapSystemProfile> out, Set<String> seenIds) {
        if (!Files.isDirectory(parentDir)) return;
        try (Stream<Path> children = Files.list(parentDir)) {
            children.filter(Files::isDirectory).forEach(dir -> {
                Path destProps = dir.resolve(".destination.properties");
                if (!Files.isRegularFile(destProps)) return;
                try (InputStream in = Files.newInputStream(destProps)) {
                    Properties props = new Properties();
                    props.load(in);
                    SapSystemProfile profile = parseDestinationProperties(props, dir.getFileName().toString());
                    if (profile != null && seenIds.add(profile.id())) {
                        out.add(profile);
                    }
                } catch (IOException ignored) {
                    // Skip unreadable destination metadata
                }
            });
        } catch (IOException ignored) {
            // Skip inaccessible directory
        }
    }

    public static SapSystemProfile parseDestinationProperties(Properties props, String fallbackId) {
        if (props == null) return null;
        String server = firstNonBlank(props.getProperty("server"), props.getProperty("host"), props.getProperty("ashost"));
        if (server.isEmpty()) return null;

        String rawId = firstNonBlank(props.getProperty("id"), fallbackId, server);
        String sysId = firstNonBlank(props.getProperty("systemId"), props.getProperty("sysid"));
        String sysConfig = firstNonBlank(props.getProperty("systemConfiguration"));
        String client = firstNonBlank(props.getProperty("client"), "100");
        String sysnr = padSysnr(firstNonBlank(props.getProperty("systemNumber"), props.getProperty("sysnr"), "00"));
        String user = firstNonBlank(props.getProperty("user"));
        String url = buildAdtUrl(server, sysnr);

        String displayName;
        if (!sysId.isEmpty() && !sysConfig.isEmpty()) {
            displayName = sysId + " · " + sysConfig + " [ADT]";
        } else if (!sysId.isEmpty()) {
            displayName = sysId + " [ADT]";
        } else {
            displayName = rawId + " [ADT]";
        }

        String sncType = firstNonBlank(props.getProperty("SNCType"), props.getProperty("sncType"));
        String sncMode = (!sncType.isEmpty() && !"0".equals(sncType)) ? "1" : "";
        String sncPartner = firstNonBlank(props.getProperty("sncPartnerName"), props.getProperty("SNCPartnerName"));
        String sncQop = firstNonBlank(props.getProperty("sncQop"), props.getProperty("SNCQoP"));
        String sncMyName = firstNonBlank(props.getProperty("sncMyName"), props.getProperty("SNCMyName"));
        String sncLib = firstNonBlank(props.getProperty("sncLib"), props.getProperty("SNCLib"));

        return new SapSystemProfile(
                "adt-" + rawId,
                displayName,
                url,
                client,
                sysnr,
                user,
                true,
                "", "", "",
                sncMode,
                sncPartner,
                sncQop,
                sncMyName,
                sncLib
        );
    }

    /**
     * Merges user-saved profiles with auto-discovered ADT project profiles, skipping any
     * ADT profile whose ID or (url host + client + user) matches an already-saved entry.
     */
    public static List<SapSystemProfile> mergeWithSaved(List<SapSystemProfile> saved, List<SapSystemProfile> discovered) {
        List<SapSystemProfile> out = new ArrayList<>();
        Set<String> seenIds = new LinkedHashSet<>();
        Set<String> seenEndpoints = new LinkedHashSet<>();
        if (saved != null) {
            for (SapSystemProfile p : saved) {
                out.add(p);
                seenIds.add(p.id());
                seenEndpoints.add(endpointKey(p));
            }
        }
        if (discovered != null) {
            for (SapSystemProfile d : discovered) {
                if (!seenIds.contains(d.id()) && !seenEndpoints.contains(endpointKey(d))) {
                    out.add(d);
                    seenIds.add(d.id());
                    seenEndpoints.add(endpointKey(d));
                }
            }
        }
        return out;
    }

    private static String endpointKey(SapSystemProfile p) {
        String host = p.url() == null ? "" : p.url().trim().toLowerCase()
                .replaceFirst("^https?://", "")
                .replaceAll("[:/].*$", "");
        String client = p.client() == null ? "" : p.client().trim();
        String user = p.user() == null ? "" : p.user().trim().toUpperCase();
        return host + "|" + client + "|" + user;
    }

    private static String buildAdtUrl(String server, String sysnr) {
        String trimmed = server.trim();
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            return trimmed;
        }
        if (trimmed.contains(":")) {
            return "https://" + trimmed;
        }
        return "https://" + trimmed + ":443" + sysnr;
    }

    private static String padSysnr(String raw) {
        String digits = raw.replaceAll("\\D", "");
        if (digits.isEmpty()) return "00";
        return digits.length() == 1 ? "0" + digits : digits.substring(0, 2);
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return "";
    }
}
