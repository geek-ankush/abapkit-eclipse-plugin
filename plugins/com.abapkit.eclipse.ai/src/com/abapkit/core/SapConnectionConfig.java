package com.abapkit.core;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Configuration for launching the local ABAPKIT MCP stdio server against an SAP system.
 */
public record SapConnectionConfig(
        String nodeExecutable,
        String mcpServerPath,
        String sapUrl,
        String sapClient,
        String sapSysnr,
        String sapUser,
        String sapPassword,
        boolean leanTools,
        boolean tlsVerify,
        boolean cleanupRunners,
        boolean wireTrace,
        String caFile,
        String clientCertFile,
        String clientKeyFile,
        String sncMode,
        String sncPartnerName,
        String sncQop,
        String sncMyName,
        String sncLib,
        String configPolicyPath
) {
    public SapConnectionConfig(
            String nodeExecutable,
            String mcpServerPath,
            String sapUrl,
            String sapClient,
            String sapSysnr,
            String sapUser,
            String sapPassword,
            boolean leanTools,
            boolean tlsVerify,
            boolean cleanupRunners,
            boolean wireTrace,
            String caFile,
            String clientCertFile,
            String clientKeyFile,
            String sncMode,
            String sncPartnerName,
            String sncQop,
            String sncMyName,
            String sncLib
    ) {
        this(
                nodeExecutable, mcpServerPath, sapUrl, sapClient, sapSysnr, sapUser, sapPassword,
                leanTools, tlsVerify, cleanupRunners, wireTrace,
                caFile, clientCertFile, clientKeyFile, sncMode, sncPartnerName, sncQop, sncMyName, sncLib,
                ""
        );
    }

    public SapConnectionConfig(
            String nodeExecutable,
            String mcpServerPath,
            String sapUrl,
            String sapClient,
            String sapSysnr,
            String sapUser,
            String sapPassword,
            boolean leanTools,
            boolean tlsVerify,
            boolean cleanupRunners,
            boolean wireTrace
    ) {
        this(
                nodeExecutable, mcpServerPath, sapUrl, sapClient, sapSysnr, sapUser, sapPassword,
                leanTools, tlsVerify, cleanupRunners, wireTrace,
                "", "", "", "", "", "", "", "", ""
        );
    }

    public Map<String, String> toEnvironment() {
        Map<String, String> env = new LinkedHashMap<>();
        putIfSet(env, "SAP_URL", sapUrl);
        putIfSet(env, "SAP_CLIENT", sapClient);
        putIfSet(env, "SAP_SYSNR", sapSysnr);
        putIfSet(env, "SAP_USER", sapUser);
        if (sapPassword != null && !sapPassword.isEmpty()) env.put("SAP_PASSWORD", sapPassword);
        env.put("ABAPKIT_LEAN_TOOLS", String.valueOf(leanTools));
        env.put("SAP_TLS_VERIFY", String.valueOf(tlsVerify));
        env.put("ABAPKIT_CLEANUP_RUNNERS", String.valueOf(cleanupRunners));
        env.put("ABAPKIT_SKIP_BOOT_PROBE", "1");
        if (wireTrace) env.put("MCP_WIRE_TRACE", "1");
        putIfSet(env, "SAP_CA_FILE", caFile);
        putIfSet(env, "SAP_CLIENT_CERT_FILE", clientCertFile);
        putIfSet(env, "SAP_CLIENT_KEY_FILE", clientKeyFile);
        putIfSet(env, "SAP_SNC_MODE", sncMode);
        putIfSet(env, "SAP_SNC_PARTNERNAME", sncPartnerName);
        putIfSet(env, "SAP_SNC_QOP", sncQop);
        putIfSet(env, "SAP_SNC_MYNAME", sncMyName);
        putIfSet(env, "SAP_SNC_LIB", sncLib);
        putIfSet(env, "ABAPKIT_CONFIG_POLICY", configPolicyPath);
        return env;
    }

    private static void putIfSet(Map<String, String> env, String key, String value) {
        if (value != null && !value.isBlank()) env.put(key, value.trim());
    }

    public String guardKey() {
        return (sapUrl == null ? "" : sapUrl.trim().toLowerCase())
                + "|" + (sapClient == null ? "" : sapClient.trim())
                + "|" + (sapUser == null ? "" : sapUser.trim().toUpperCase());
    }
}
