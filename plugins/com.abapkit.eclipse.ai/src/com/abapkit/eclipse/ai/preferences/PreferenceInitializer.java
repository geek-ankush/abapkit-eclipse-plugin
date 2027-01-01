package com.abapkit.eclipse.ai.preferences;

import com.abapkit.core.LlmProvider;
import com.abapkit.eclipse.ai.Activator;
import org.eclipse.core.runtime.preferences.AbstractPreferenceInitializer;
import org.eclipse.jface.preference.IPreferenceStore;

public class PreferenceInitializer extends AbstractPreferenceInitializer {
    @Override
    public void initializeDefaultPreferences() {
        IPreferenceStore store = Activator.getDefault().getPreferenceStore();
        store.setDefault(PreferenceConstants.LLM_PROVIDER, LlmProvider.ANTHROPIC.name());
        store.setDefault(PreferenceConstants.LLM_BASE_URL, LlmProvider.ANTHROPIC.defaultBaseUrl());
        store.setDefault(PreferenceConstants.LLM_MODEL, LlmProvider.ANTHROPIC.defaultModel());
        store.setDefault(PreferenceConstants.LLM_AUTO_MODEL, true);
        store.setDefault(PreferenceConstants.LLM_MAX_STEPS, 0);
        store.setDefault(PreferenceConstants.LLM_CACHED_MODELS, "");

        store.setDefault(PreferenceConstants.NODE_PATH, "node");
        store.setDefault(PreferenceConstants.MCP_SERVER_PATH, "C:\\Development\\abapkit-mcp\\dist\\src\\index.js");
        store.setDefault(PreferenceConstants.MCP_LEAN_TOOLS, true);
        store.setDefault(PreferenceConstants.MCP_CLEANUP_RUNNERS, true);
        store.setDefault(PreferenceConstants.MCP_WIRE_TRACE, false);
        store.setDefault(PreferenceConstants.MCP_CONFIG_POLICY_PATH, "");

        store.setDefault(PreferenceConstants.SAP_URL, "");
        store.setDefault(PreferenceConstants.SAP_CLIENT, "100");
        store.setDefault(PreferenceConstants.SAP_SYSNR, "00");
        store.setDefault(PreferenceConstants.SAP_USER, "");
        store.setDefault(PreferenceConstants.SAP_TLS_VERIFY, true);
        store.setDefault(PreferenceConstants.SAP_SYSTEMS_JSON, "");
        store.setDefault(PreferenceConstants.SAP_ACTIVE_SYSTEM_ID, "");

        store.setDefault(PreferenceConstants.ATC_DEFAULT_VARIANT, "DEFAULT");
        store.setDefault(PreferenceConstants.ATC_AUTO_CHECK, true);
        store.setDefault(PreferenceConstants.CLEAN_CORE_ENABLED, true);
    }
}
