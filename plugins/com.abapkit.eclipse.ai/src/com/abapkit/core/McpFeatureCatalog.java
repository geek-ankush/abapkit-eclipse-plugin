package com.abapkit.core;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Self-contained catalog and operational playbook for all 286 abapkit-mcp tools
 * (87 visible in --lean mode). Keeps Eclipse and VS Code plugins aligned with the
 * MCP server even when docs move or the server runs in --lean mode.
 */
public final class McpFeatureCatalog {
    public record FeatureFamily(String id, String title, String summary, List<String> keyTools) {}

    public static final int KNOWN_ALL_TOOLS_COUNT = 286;
    public static final int KNOWN_LEAN_TOOLS_COUNT = 87;

    private static final List<FeatureFamily> FAMILIES = List.of(
            new FeatureFamily("graph", "Relationship Graph & Inspection",
                    "Trace SRVB -> SRVD -> DDLS -> BDEF -> CLAS -> TABL (+ DCLS/DDLX) stacks in one call, inspect versions and structure.",
                    List.of("TraceObjectRelationships", "GetObjectStructure", "GetDependencies", "GetSourceLines", "GetActiveSource", "CompareObjectVersions", "GetObjectVersionSource", "ListObjectsByType", "GetPackageContents", "GetPackageTree")),
            new FeatureFamily("naming", "Naming, Validation & Schemas",
                    "Validate ABAP/DDIC/RAP naming rules locally and on SAP, check release contracts and live /$schema JSON.",
                    List.of("CheckNamingConvention", "ValidateObjectName", "CheckReleaseContract", "ListReleaseStates", "GetObjectSchema", "DiscoverObjectTypes", "CreateGenericAdtObject")),
            new FeatureFamily("recovery", "Inactive Recovery & Formatting",
                    "Inspect inactive objects, run syntax checks, recover stuck activations, release locks, pretty-print source.",
                    List.of("GetInactiveObjects", "CleanupInactiveObjects", "ReleaseLock", "FormatSource")),
            new FeatureFamily("debug", "Interactive Debugging & Dumps",
                    "Check listeners, run one-shot captures or interactive breakpoints, inspect stacks/variables, analyze ST22/SM21.",
                    List.of("CheckDebugListener", "ListBreakpoints", "ListDebugStatements", "StartDebugSession", "StartMethodDebugSession", "StartMultiBreakpointDebugSession", "StartExceptionDebugSession", "StartStatementDebugSession", "StartMessageDebugSession", "WaitDebugSession", "TraceDebugSession", "CaptureDebugSession", "CaptureClassRun", "ControlDebugSession", "SetBreakpoint", "DeleteBreakpoint", "ModifyBreakpoint", "GetCallStack", "InspectVariables", "GetDebugSession", "StepDebugger", "ListRuntimeDumps", "GetRuntimeDumpById", "GetDumpDetail", "GetDumpFullDetail", "ListRuntimeSystemMessages", "AnalyzeRuntimeError")),
            new FeatureFamily("trace", "Performance & SQL Traces",
                    "Inspect ABAP traces (hitlist/statements/dbaccesses), ST05 state, memory snapshots, Cross Traces, and SQLM.",
                    List.of("ListPerformanceTraces", "GetPerformanceTrace", "GetSt05TraceState", "ListMemorySnapshots", "GetCrossTraces", "GetSqlmData")),
            new FeatureFamily("config", "Governed SAP Config Layer",
                    "Policy-ceiling allow-list, SHA-256 package approval (human terminal only), hash-chained audit log, Markdown run docs.",
                    List.of("ConfigGetPolicyStatus", "ConfigProposePackage", "ConfigListPackages", "ConfigStartRun", "ConfigCheckpointRun", "ConfigEndRun", "ConfigVerifyAudit")),
            new FeatureFamily("customizing", "Native ADT Customizing",
                    "Manage BC Sets (SCP1), Business Config Objects (SMBC), App Log Objects (APLO/SLG0), and read TOBJ/FTG2.",
                    List.of("GetBcSet", "CreateBcSet", "ModifyBcSet", "GetBusinessConfigObject", "CreateBusinessConfigObject", "ModifyBusinessConfigObject", "GetAppLogObject", "CreateAppLogObject", "ModifyAppLogObject", "GetTransportObject", "GetFeatureToggle")),
            new FeatureFamily("gui", "Optional Windows SAP GUI Bridge",
                    "HMAC-SHA256 signed file-channel bridge for classic GUI-only transactions (OBB8, OB52, SPRO, SM30, PFCG, SM59).",
                    List.of("GuiBridgeStatus", "GuiListSessions", "GuiSelectSession", "GuiStartTransaction", "GuiGetScreen", "GuiFillForm", "GuiVerifyFields", "GuiRecover")),
            new FeatureFamily("web", "SAP Help, Notes & Static Lint (No SAP Required)",
                    "Search SAP Help/Community, preview SAP Notes/KBAs in batch, check ABAP feature release matrix, run AbapLint.",
                    List.of("SapHelpSearch", "SapHelpFetch", "SapHelpReferences", "SapCommunitySearch", "SapKnowledgeSearchLink", "SapNotePreview", "SapNoteBatchLookup", "SapPrerequisiteNotes", "WebFetch", "AbapFeatureMatrix", "AbapLint")),
            new FeatureFamily("cloud", "Cloud / Events / IAM / Jobs / SOAP",
                    "Server-driven abap-file-formats objects: Events, Comm Targets/Scenarios/Arrangements, IAM, Auth, NROB, APJC/APJT, SOAP, ENQU, XSLT.",
                    List.of("GetEventObject", "CreateEventObject", "GetEventBinding", "GetEventConsumptionModel", "GetCommunicationTarget", "GetCommunicationScenario", "GetCommunicationArrangement", "GetIamApp", "GetBusinessCatalog", "GetAuthObject", "GetAuthField", "GetNumberRangeObject", "GetJobCatalog", "GetJobTemplate", "GetSoapProvider", "GetLockObject", "CreateLockObject", "GetTransformation", "GetSearchHelp", "GetServiceConsumptionModel", "GetEnhancementSpot", "GetEnhancementImplementation")),
            new FeatureFamily("ddic_rap", "DDIC, CDS, RAP & OData Testing",
                    "Bottom-up DDIC, full RAP stack, metadata extensions, DCL, service binding publish & live OData CRUD testing.",
                    List.of("GetTypeInfo", "CreateDomain", "ModifyDomain", "CreateDataElement", "ModifyDataElement", "CreateStructure", "ModifyStructure", "CreateTableType", "ModifyTableType", "CreateTable", "ModifyTable", "PreviewCdsData", "CreateCDS", "ModifyCdsSource", "CreateBehaviorDefinition", "CreateBehaviorImplementation", "CreateMetadataExtension", "CreateDcl", "CreateServiceDefinition", "CreateServiceBinding", "PublishServiceBinding", "TestServiceBinding", "ODataTestCrud")),
            new FeatureFamily("meta", "Lean-Mode Discovery Meta Tools",
                    "Discover, inspect schemas, and invoke any of the 286 MCP tools even in --lean mode (87 visible initially).",
                    List.of("ListSapTools", "DescribeSapTool", "CallSapTool"))
    );

    private static final Map<String, String> ERROR_HINTS = new LinkedHashMap<>();
    static {
        ERROR_HINTS.put("not_found", "Verify object name, type, or URI with SearchObject before retrying.");
        ERROR_HINTS.put("auth", "Stop immediately and report missing SAP authorization or Cloud entitlement.");
        ERROR_HINTS.put("locked", "Wait briefly or call ReleaseLock (or ask user to close the object in Eclipse ADT / SM12).");
        ERROR_HINTS.put("syntax", "Fix the exact reported syntax line/column before attempting activation.");
        ERROR_HINTS.put("activation", "Inspect messages[] and run CleanupInactiveObjects(action='syntax_check').");
        ERROR_HINTS.put("validation", "Fix payload fields/schema or run CheckNamingConvention.");
        ERROR_HINTS.put("conflict", "Read the existing object first; ask before overwriting.");
        ERROR_HINTS.put("timeout", "Retry once with smaller scope; check ST22 dumps if persistent.");
        ERROR_HINTS.put("network", "Check SAP_URL, TLS settings, and VPN/proxy connectivity.");
        ERROR_HINTS.put("server_error", "Check GetDumpDetail / GetDumpFullDetail for ST22 runtime dumps.");
    }

    private McpFeatureCatalog() {}

    public static List<FeatureFamily> families() {
        return FAMILIES;
    }

    public static String systemPromptSection() {
        return """

ABAPKIT MCP Extended Capabilities (286 total tools; 87 in --lean mode):
- Lean discovery: If a needed tool is not visible, call ListSapTools({ category }), DescribeSapTool({ name }), then CallSapTool({ name, arguments }).
- Relationship graph: Before guessing RAP/CDS/service wiring, call TraceObjectRelationships({ object_name, include_where_used }).
- Naming & validation: Call CheckNamingConvention before batch creates and ValidateObjectName for SAP-side checks.
- Inactive recovery: On activation issues, use GetInactiveObjects and CleanupInactiveObjects({ action: 'syntax_check' | 'activate', user_only: true }).
- Performance traces: Use ListPerformanceTraces, GetPerformanceTrace(hitlist|statements|dbaccesses), GetSt05TraceState, ListMemorySnapshots, GetCrossTraces, GetSqlmData.
- SAP Help, Notes & Lint (works without SAP): Use AbapFeatureMatrix, SapHelpSearch/SapHelpFetch/SapHelpReferences, SapCommunitySearch, SapNotePreview, SapNoteBatchLookup, SapPrerequisiteNotes, and AbapLint (Cloud/Standard).
- Governed Config Agent (Config*): ALWAYS call ConfigGetPolicyStatus first -> ConfigProposePackage -> STOP for human terminal approval (npm run config-agent -- approve <file>; NO approval tool exists) -> ConfigStartRun -> ConfigCheckpointRun -> ConfigEndRun -> ConfigVerifyAudit.
- Native ADT customizing: SCP1 (GetBcSet/CreateBcSet/ModifyBcSet), SMBC (GetBusinessConfigObject/...), APLO/SLG0 (GetAppLogObject/...), TOBJ (GetTransportObject), FTG2 (GetFeatureToggle).
- Optional Windows SAP GUI Bridge (Gui*): Requires human approval for navigation/writes; never bypass policy or okcd restrictions.
- Safety gates: DeleteObject, DeleteServiceBinding, DeleteTransport, ReleaseTransport, and Cloud deletes require confirm: true ONLY after explicit user approval.
- Structured errors: Respect [category] hints (auth/not_found/validation/conflict = stop & fix, never retry blindly; locked = ReleaseLock).
""";
    }

    public static String formatOverview(String filter) {
        String q = filter == null ? "" : filter.trim().toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder();
        sb.append("ABAPKIT MCP Feature Families (").append(KNOWN_ALL_TOOLS_COUNT).append(" total / ")
                .append(KNOWN_LEAN_TOOLS_COUNT).append(" in --lean mode):\n\n");
        for (FeatureFamily f : FAMILIES) {
            if (!q.isEmpty() && !f.id().toLowerCase(Locale.ROOT).contains(q)
                    && !f.title().toLowerCase(Locale.ROOT).contains(q)
                    && f.keyTools().stream().noneMatch(t -> t.toLowerCase(Locale.ROOT).contains(q))) {
                continue;
            }
            sb.append("- **").append(f.title()).append("** (`").append(f.id()).append("`): ")
                    .append(f.summary()).append("\n  Tools: `")
                    .append(String.join("`, `", f.keyTools())).append("`\n");
        }
        return sb.toString().trim();
    }

    /** Returns an actionable recovery hint when a tool output matches an abapkit-mcp error category. */
    public static String errorRecoveryHint(String toolOutput) {
        if (toolOutput == null || toolOutput.isBlank()) return "";
        String lower = toolOutput.toLowerCase(Locale.ROOT);
        for (Map.Entry<String, String> e : ERROR_HINTS.entrySet()) {
            String cat = e.getKey();
            if (lower.contains("[" + cat + " ") || lower.contains("[" + cat + "]")
                    || lower.contains("\"category\":\"" + cat + "\"")) {
                return "[Recovery hint (" + cat + "): " + e.getValue() + "]";
            }
        }
        if (lower.contains("http 401") || lower.contains("http 403")) {
            return "[Recovery hint (auth): " + ERROR_HINTS.get("auth") + "]";
        }
        if (lower.contains("locked by") || lower.contains("enqueue")) {
            return "[Recovery hint (locked): " + ERROR_HINTS.get("locked") + "]";
        }
        return "";
    }
}
