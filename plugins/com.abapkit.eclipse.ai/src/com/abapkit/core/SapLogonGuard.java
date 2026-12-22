package com.abapkit.core;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Prevents repeated automatic SAP logon attempts after SAP rejects a saved password,
 * protecting real SAP accounts from getting locked.
 */
public final class SapLogonGuard {
    private static final ConcurrentHashMap<String, String> REJECTED_BY_KEY = new ConcurrentHashMap<>();

    private SapLogonGuard() {}

    public static boolean isPaused(SapConnectionConfig config) {
        return REJECTED_BY_KEY.containsKey(config.guardKey());
    }

    public static String getPauseReason(SapConnectionConfig config) {
        return REJECTED_BY_KEY.get(config.guardKey());
    }

    public static void recordRejection(SapConnectionConfig config, String reason) {
        REJECTED_BY_KEY.put(config.guardKey(), reason == null ? "SAP rejected credentials" : reason);
    }

    public static void clear(SapConnectionConfig config) {
        REJECTED_BY_KEY.remove(config.guardKey());
    }

    public static void clearAll() {
        REJECTED_BY_KEY.clear();
    }

    public static boolean looksLikeAuthRejection(String text) {
        if (text == null) return false;
        String lower = text.toLowerCase();
        return lower.contains("http 401")
                || lower.contains("unauthorized")
                || lower.contains("name or password is incorrect")
                || lower.contains("rfc_logon_failure")
                || lower.contains("user is locked");
    }
}
