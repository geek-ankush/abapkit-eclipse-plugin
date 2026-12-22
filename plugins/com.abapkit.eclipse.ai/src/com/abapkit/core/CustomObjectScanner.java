package com.abapkit.core;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Extracts likely custom SAP Z* / Y* repository object identifiers from ABAP source
 * or tool output so the agent can proactively search for references via WhereUsed
 * or CodeSearch when needed.
 */
public final class CustomObjectScanner {
    private static final Pattern CUSTOM_OBJECT_PATTERN = Pattern.compile(
            "\\b([ZY][A-Z0-9_]{2,29})\\b"
    );

    private static final Set<String> COMMON_WORDS = Set.of(
            "ZERO", "ZONE", "ZONES", "ZIP", "ZOOM", "YES", "YEAR", "YEARS", "YIELD", "YOU", "YOUR"
    );

    private static final Set<String> SOURCE_READ_TOOLS = Set.of(
            "GetClass", "GetClassLocals", "GetClassMethod", "GetProgram", "GetInclude",
            "GetInterface", "GetFunction", "GetFunctionGroup", "GetCDS",
            "GetBehaviorDefinition", "GetServiceDefinition", "GetTable", "GetTableSource"
    );

    private CustomObjectScanner() {}

    public static boolean isSourceReadTool(String toolName) {
        return toolName != null && SOURCE_READ_TOOLS.contains(toolName);
    }

    public static List<String> extractCustomObjects(String text, String excludeName, int limit) {
        if (text == null || text.isBlank() || limit <= 0) {
            return List.of();
        }
        String excluded = excludeName == null ? "" : excludeName.trim().toUpperCase(Locale.ROOT);
        // Strip single-line ABAP comment lines and string literals? Keep simple uppercase scan
        // while excluding obvious English words and Z/Y prefixes without underscores/digits/SAP prefixes.
        Matcher m = CUSTOM_OBJECT_PATTERN.matcher(text.toUpperCase(Locale.ROOT));
        Set<String> found = new LinkedHashSet<>();
        while (m.find() && found.size() < limit) {
            String token = m.group(1);
            if (token.equals(excluded)) continue;
            if (COMMON_WORDS.contains(token)) continue;
            if (!looksLikeCustomSapObject(token)) continue;
            found.add(token);
        }
        return new ArrayList<>(found);
    }

    private static boolean looksLikeCustomSapObject(String token) {
        if (token.contains("_")) return true;
        if (token.startsWith("ZCL") || token.startsWith("YCL")
                || token.startsWith("ZIF") || token.startsWith("YIF")
                || token.startsWith("ZBP") || token.startsWith("YBP")
                || token.startsWith("ZFM") || token.startsWith("YFM")
                || token.startsWith("ZTAB") || token.startsWith("ZSTR")) {
            return true;
        }
        for (int i = 0; i < token.length(); i++) {
            if (Character.isDigit(token.charAt(i))) return true;
        }
        return false;
    }

    public static String buildReferenceHint(String toolName, java.util.Map<String, Object> args, String output) {
        if (!isSourceReadTool(toolName)) return "";
        String selfName = "";
        if (args != null) {
            for (String key : List.of("class_name", "program_name", "include_name", "interface_name",
                    "function_name", "function_group", "table_name", "name", "cds_name", "service_name")) {
                Object v = args.get(key);
                if (v != null && !String.valueOf(v).isBlank()) {
                    selfName = String.valueOf(v);
                    break;
                }
            }
        }
        List<String> refs = extractCustomObjects(output, selfName, 15);
        if (refs.isEmpty()) return "";
        return "\n\n[AbapKit Reference Hint] Detected custom Z*/Y* objects: "
                + String.join(", ", refs)
                + ". If you need to verify definitions, callers, or impact, call SearchObject, WhereUsed, or CodeSearch (or delegate to a read-only researcher/verifier sub-agent).";
    }
}
