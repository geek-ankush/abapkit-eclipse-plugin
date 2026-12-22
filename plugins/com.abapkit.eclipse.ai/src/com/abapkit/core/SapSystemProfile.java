package com.abapkit.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Lightweight named SAP system profile (passwords are stored separately in Secure Storage).
 */
public record SapSystemProfile(
        String id,
        String name,
        String url,
        String client,
        String sysnr,
        String user,
        boolean tlsVerify,
        String caFile,
        String clientCertFile,
        String clientKeyFile,
        String sncMode,
        String sncPartnerName,
        String sncQop,
        String sncMyName,
        String sncLib
) {
    public SapSystemProfile(
            String id,
            String name,
            String url,
            String client,
            String sysnr,
            String user,
            boolean tlsVerify
    ) {
        this(id, name, url, client, sysnr, user, tlsVerify, "", "", "", "", "", "", "", "");
    }

    public String displayLabel() {
        String n = (name == null || name.isBlank()) ? "SAP" : name.trim();
        String c = (client == null || client.isBlank()) ? "" : " (" + client.trim() + ")";
        return n + c;
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("name", name);
        m.put("url", url);
        m.put("client", client);
        m.put("sysnr", sysnr);
        m.put("user", user);
        m.put("tlsVerify", tlsVerify);
        m.put("caFile", nonNull(caFile));
        m.put("clientCertFile", nonNull(clientCertFile));
        m.put("clientKeyFile", nonNull(clientKeyFile));
        m.put("sncMode", nonNull(sncMode));
        m.put("sncPartnerName", nonNull(sncPartnerName));
        m.put("sncQop", nonNull(sncQop));
        m.put("sncMyName", nonNull(sncMyName));
        m.put("sncLib", nonNull(sncLib));
        return m;
    }

    public static SapSystemProfile fromMap(Map<String, Object> m) {
        boolean verify = m.containsKey("tlsVerify") ? Boolean.TRUE.equals(m.get("tlsVerify")) : true;
        return new SapSystemProfile(
                String.valueOf(m.getOrDefault("id", "default")),
                String.valueOf(m.getOrDefault("name", "Default SAP")),
                String.valueOf(m.getOrDefault("url", "")),
                String.valueOf(m.getOrDefault("client", "100")),
                String.valueOf(m.getOrDefault("sysnr", "00")),
                String.valueOf(m.getOrDefault("user", "")),
                verify,
                str(m, "caFile"),
                str(m, "clientCertFile"),
                str(m, "clientKeyFile"),
                str(m, "sncMode"),
                str(m, "sncPartnerName"),
                str(m, "sncQop"),
                str(m, "sncMyName"),
                str(m, "sncLib")
        );
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }

    private static String str(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v == null ? "" : String.valueOf(v);
    }

    public static String serializeList(List<SapSystemProfile> profiles) {
        List<Map<String, Object>> list = new ArrayList<>(profiles.size());
        for (SapSystemProfile p : profiles) list.add(p.toMap());
        return Json.stringify(list);
    }

    @SuppressWarnings("unchecked")
    public static List<SapSystemProfile> parseList(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        try {
            Object parsed = Json.parse(raw);
            if (!(parsed instanceof List<?> list)) return List.of();
            List<SapSystemProfile> out = new ArrayList<>();
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    out.add(fromMap((Map<String, Object>) m));
                }
            }
            return out;
        } catch (Exception ignored) {
            return List.of();
        }
    }
}
