package com.abapkit.eclipse.ai.preferences;

public final class PreferenceConstants {
    public static final String LLM_PROVIDER = "abapkit.llm.provider";
    public static final String LLM_API_KEY = "abapkit.llm.apiKey";
    public static final String LLM_BASE_URL = "abapkit.llm.baseUrl";
    public static final String LLM_MODEL = "abapkit.llm.model";
    public static final String LLM_AUTO_MODEL = "abapkit.llm.autoModel";
    public static final String LLM_MAX_STEPS = "abapkit.llm.maxSteps";
    public static final String LLM_CACHED_MODELS = "abapkit.llm.cachedModels";

    public static final String NODE_PATH = "abapkit.mcp.nodePath";
    public static final String MCP_SERVER_PATH = "abapkit.mcp.serverPath";
    public static final String MCP_LEAN_TOOLS = "abapkit.mcp.leanTools";
    public static final String MCP_CLEANUP_RUNNERS = "abapkit.mcp.cleanupRunners";
    public static final String MCP_WIRE_TRACE = "abapkit.mcp.wireTrace";
    public static final String MCP_CONFIG_POLICY_PATH = "abapkit.mcp.configPolicyPath";

    public static final String SAP_URL = "abapkit.sap.url";
    public static final String SAP_CLIENT = "abapkit.sap.client";
    public static final String SAP_SYSNR = "abapkit.sap.sysnr";
    public static final String SAP_USER = "abapkit.sap.user";
    public static final String SAP_PASSWORD = "abapkit.sap.password";
    public static final String SAP_TLS_VERIFY = "abapkit.sap.tlsVerify";
    public static final String SAP_SYSTEMS_JSON = "abapkit.sap.systemsJson";
    public static final String SAP_ACTIVE_SYSTEM_ID = "abapkit.sap.activeSystemId";

    public static final String ATC_DEFAULT_VARIANT = "abapkit.atc.defaultVariant";
    public static final String ATC_AUTO_CHECK = "abapkit.atc.autoCheck";
    public static final String CLEAN_CORE_ENABLED = "abapkit.cleanCore.enabled";

    private PreferenceConstants() {}
}
