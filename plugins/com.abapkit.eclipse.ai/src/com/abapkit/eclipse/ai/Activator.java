package com.abapkit.eclipse.ai;

import com.abapkit.core.AdtProjectScanner;
import com.abapkit.core.AgentOrchestrator;
import com.abapkit.core.ByokLlmClient;
import com.abapkit.core.LlmConfig;
import com.abapkit.core.LlmProvider;
import com.abapkit.core.McpStdioClient;
import com.abapkit.core.ModelCatalogService;
import com.abapkit.core.PermissionPolicy;
import com.abapkit.core.SapConnectionConfig;
import com.abapkit.core.SapSystemProfile;
import com.abapkit.core.SubAgentManager;
import com.abapkit.eclipse.ai.preferences.PreferenceConstants;
import java.util.ArrayList;
import java.util.List;
import org.eclipse.equinox.security.storage.ISecurePreferences;
import org.eclipse.equinox.security.storage.SecurePreferencesFactory;
import org.eclipse.equinox.security.storage.StorageException;
import org.eclipse.jface.preference.IPreferenceStore;
import org.eclipse.ui.plugin.AbstractUIPlugin;
import org.osgi.framework.BundleContext;

public class Activator extends AbstractUIPlugin {
    public static final String PLUGIN_ID = "com.abapkit.eclipse.ai";
    private static final String SECURE_NODE = PLUGIN_ID + "/secrets";

    private static Activator plugin;
    private McpStdioClient mcpClient;
    private SubAgentManager subAgentManager;
    private AgentOrchestrator orchestrator;
    private final ByokLlmClient llmClient = new ByokLlmClient();
    private final ModelCatalogService modelCatalogService = new ModelCatalogService();
    private volatile String sessionApiKey = null;
    private volatile boolean usingSavedDefaultKey = true;
    private volatile PermissionPolicy.ApprovalHandler defaultApprovalHandler;
    private volatile PermissionPolicy.ChatMode defaultChatMode = PermissionPolicy.ChatMode.EDIT_CONFIRM;

    @Override
    public void start(BundleContext context) throws Exception {
        super.start(context);
        plugin = this;
        restoreCachedModels();
    }

    @Override
    public void stop(BundleContext context) throws Exception {
        resetMcpClient();
        plugin = null;
        super.stop(context);
    }

    public static Activator getDefault() {
        return plugin;
    }

    public synchronized void resetMcpClient() {
        if (subAgentManager != null) {
            subAgentManager.shutdown();
            subAgentManager = null;
        }
        if (mcpClient != null) {
            mcpClient.close();
            mcpClient = null;
        }
        orchestrator = null;
    }

    public synchronized McpStdioClient getOrCreateMcpClient() {
        if (mcpClient == null) {
            mcpClient = new McpStdioClient(loadSapConfig());
        }
        return mcpClient;
    }

    public synchronized SubAgentManager getOrCreateSubAgentManager() {
        if (subAgentManager == null) {
            subAgentManager = new SubAgentManager(llmClient, getOrCreateMcpClient());
        }
        return subAgentManager;
    }

    public void setDefaultApprovalHandler(PermissionPolicy.ApprovalHandler handler) {
        this.defaultApprovalHandler = handler;
        if (orchestrator != null) {
            orchestrator.setApprovalHandler(handler);
        }
    }

    public void setDefaultChatMode(PermissionPolicy.ChatMode mode) {
        this.defaultChatMode = mode == null ? PermissionPolicy.ChatMode.EDIT_CONFIRM : mode;
        if (orchestrator != null) {
            orchestrator.setChatMode(this.defaultChatMode);
        }
    }

    public synchronized AgentOrchestrator getOrCreateOrchestrator() {
        if (orchestrator == null) {
            orchestrator = new AgentOrchestrator(
                    llmClient,
                    getOrCreateMcpClient(),
                    getOrCreateSubAgentManager()
            );
            orchestrator.setChatMode(defaultChatMode);
            if (defaultApprovalHandler != null) {
                orchestrator.setApprovalHandler(defaultApprovalHandler);
            }
        }
        return orchestrator;
    }

    public ModelCatalogService getModelCatalogService() {
        return modelCatalogService;
    }

    public void persistCachedModels(LlmProvider provider, String baseUrl, List<ModelCatalogService.ModelInfo> models) {
        ModelCatalogService.putCache(provider, baseUrl, models);
        StringBuilder sb = new StringBuilder();
        for (ModelCatalogService.ModelInfo m : models) {
            if (!sb.isEmpty()) sb.append('\n');
            sb.append(m.id());
        }
        getPreferenceStore().setValue(PreferenceConstants.LLM_CACHED_MODELS, sb.toString());
    }

    private void restoreCachedModels() {
        IPreferenceStore store = getPreferenceStore();
        String raw = store.getString(PreferenceConstants.LLM_CACHED_MODELS);
        if (raw == null || raw.isBlank()) return;
        LlmProvider provider = LlmProvider.fromName(store.getString(PreferenceConstants.LLM_PROVIDER));
        String baseUrl = store.getString(PreferenceConstants.LLM_BASE_URL);
        List<ModelCatalogService.ModelInfo> list = new ArrayList<>();
        for (String line : raw.split("\\r?\\n")) {
            String id = line.trim();
            if (!id.isEmpty() && !ModelCatalogService.isNonChatModel(id)) {
                list.add(new ModelCatalogService.ModelInfo(id, ModelCatalogService.classifyTier(id)));
            }
        }
        if (!list.isEmpty()) {
            list.sort((a, b) -> Integer.compare(
                    ModelCatalogService.modelQualityScore(b.id()),
                    ModelCatalogService.modelQualityScore(a.id())
            ));
            ModelCatalogService.putCache(provider, baseUrl, list);
        }
    }

    public synchronized void saveApiKey(String apiKey, boolean saveAsDefault) {
        String clean = apiKey == null ? "" : apiKey.trim();
        this.sessionApiKey = clean;
        this.usingSavedDefaultKey = saveAsDefault;
        if (saveAsDefault) {
            writeSecret(PreferenceConstants.LLM_API_KEY, clean);
        }
    }

    public synchronized void clearSavedApiKey() {
        this.sessionApiKey = "";
        this.usingSavedDefaultKey = false;
        removeSecret(PreferenceConstants.LLM_API_KEY);
        ModelCatalogService.clearCache();
        getPreferenceStore().setValue(PreferenceConstants.LLM_CACHED_MODELS, "");
    }

    public List<SapSystemProfile> loadSapSystems() {
        IPreferenceStore store = getPreferenceStore();
        List<SapSystemProfile> saved = SapSystemProfile.parseList(store.getString(PreferenceConstants.SAP_SYSTEMS_JSON));
        if (saved.isEmpty()) {
            // Legacy single-connection migration
            String legacyUrl = store.getString(PreferenceConstants.SAP_URL);
            if (legacyUrl != null && !legacyUrl.isBlank()) {
                saved = List.of(new SapSystemProfile(
                        "default",
                        hostLabel(legacyUrl),
                        legacyUrl,
                        store.getString(PreferenceConstants.SAP_CLIENT),
                        store.getString(PreferenceConstants.SAP_SYSNR),
                        store.getString(PreferenceConstants.SAP_USER),
                        store.getBoolean(PreferenceConstants.SAP_TLS_VERIFY)
                ));
            }
        }
        List<SapSystemProfile> discovered = discoverAdtWorkspaceSystems();
        return AdtProjectScanner.mergeWithSaved(saved, discovered);
    }

    private List<SapSystemProfile> discoverAdtWorkspaceSystems() {
        try {
            var root = org.eclipse.core.resources.ResourcesPlugin.getWorkspace().getRoot();
            if (root != null && root.getLocation() != null) {
                return AdtProjectScanner.scanWorkspace(root.getLocation().toFile().toPath());
            }
        } catch (Exception e) {
            PluginLog.warn("Could not scan Eclipse ADT workspace projects for SAP destinations.", e);
        }
        return List.of();
    }

    public void saveSapSystems(List<SapSystemProfile> profiles, String activeId) {
        IPreferenceStore store = getPreferenceStore();
        store.setValue(PreferenceConstants.SAP_SYSTEMS_JSON, SapSystemProfile.serializeList(profiles));
        if (activeId != null) {
            store.setValue(PreferenceConstants.SAP_ACTIVE_SYSTEM_ID, activeId);
        }
        resetMcpClient();
    }

    public String getActiveSapSystemId() {
        String id = getPreferenceStore().getString(PreferenceConstants.SAP_ACTIVE_SYSTEM_ID);
        List<SapSystemProfile> list = loadSapSystems();
        if (list.isEmpty()) return "";
        for (SapSystemProfile p : list) {
            if (p.id().equals(id)) return id;
        }
        return list.get(0).id();
    }

    public void setActiveSapSystemId(String id) {
        getPreferenceStore().setValue(PreferenceConstants.SAP_ACTIVE_SYSTEM_ID, id == null ? "" : id);
        resetMcpClient();
    }

    public SapSystemProfile getActiveSapSystem() {
        String activeId = getActiveSapSystemId();
        for (SapSystemProfile p : loadSapSystems()) {
            if (p.id().equals(activeId)) return p;
        }
        return null;
    }

    public String sapPasswordKey(String systemId) {
        return PreferenceConstants.SAP_PASSWORD + "." + (systemId == null || systemId.isBlank() ? "default" : systemId);
    }

    private static String hostLabel(String rawUrl) {
        try {
            return new java.net.URI(rawUrl).getHost();
        } catch (Exception ignored) {
            return "Default SAP";
        }
    }

    public boolean isUsingSavedDefaultKey() {
        return usingSavedDefaultKey;
    }

    public boolean hasApiKey() {
        String key = activeApiKey();
        return key != null && !key.isBlank();
    }

    public boolean hasSavedDefaultKey() {
        String saved = readSecret(PreferenceConstants.LLM_API_KEY, "");
        return saved != null && !saved.isBlank();
    }

    private String activeApiKey() {
        String s = sessionApiKey;
        if (s != null) return s;
        return readSecret(PreferenceConstants.LLM_API_KEY, "");
    }

    public LlmConfig loadLlmConfig() {
        IPreferenceStore store = getPreferenceStore();
        LlmProvider provider = LlmProvider.fromName(store.getString(PreferenceConstants.LLM_PROVIDER));
        String apiKey = activeApiKey();
        return new LlmConfig(
                provider,
                apiKey,
                store.getString(PreferenceConstants.LLM_BASE_URL),
                store.getString(PreferenceConstants.LLM_MODEL),
                store.getInt(PreferenceConstants.LLM_MAX_STEPS),
                45,
                store.getBoolean(PreferenceConstants.LLM_AUTO_MODEL)
        );
    }

    public SapConnectionConfig loadSapConfig() {
        IPreferenceStore store = getPreferenceStore();
        SapSystemProfile active = getActiveSapSystem();
        if (active != null) {
            String pw = readSecret(sapPasswordKey(active.id()), readSecret(PreferenceConstants.SAP_PASSWORD, ""));
            return new SapConnectionConfig(
                    store.getString(PreferenceConstants.NODE_PATH),
                    store.getString(PreferenceConstants.MCP_SERVER_PATH),
                    active.url(),
                    active.client(),
                    active.sysnr(),
                    active.user(),
                    pw,
                    store.getBoolean(PreferenceConstants.MCP_LEAN_TOOLS),
                    active.tlsVerify(),
                    store.getBoolean(PreferenceConstants.MCP_CLEANUP_RUNNERS),
                    store.getBoolean(PreferenceConstants.MCP_WIRE_TRACE),
                    active.caFile(),
                    active.clientCertFile(),
                    active.clientKeyFile(),
                    active.sncMode(),
                    active.sncPartnerName(),
                    active.sncQop(),
                    active.sncMyName(),
                    active.sncLib(),
                    store.getString(PreferenceConstants.MCP_CONFIG_POLICY_PATH)
            );
        }
        String password = readSecret(PreferenceConstants.SAP_PASSWORD, "");
        return new SapConnectionConfig(
                store.getString(PreferenceConstants.NODE_PATH),
                store.getString(PreferenceConstants.MCP_SERVER_PATH),
                store.getString(PreferenceConstants.SAP_URL),
                store.getString(PreferenceConstants.SAP_CLIENT),
                store.getString(PreferenceConstants.SAP_SYSNR),
                store.getString(PreferenceConstants.SAP_USER),
                password,
                store.getBoolean(PreferenceConstants.MCP_LEAN_TOOLS),
                store.getBoolean(PreferenceConstants.SAP_TLS_VERIFY),
                store.getBoolean(PreferenceConstants.MCP_CLEANUP_RUNNERS),
                store.getBoolean(PreferenceConstants.MCP_WIRE_TRACE)
        );
    }

    public static void writeSecret(String key, String value) {
        try {
            ISecurePreferences root = SecurePreferencesFactory.getDefault();
            ISecurePreferences node = root.node(SECURE_NODE);
            node.put(key, value == null ? "" : value, true);
            node.flush();
        } catch (Exception e) {
            PluginLog.error("Failed to write secret '" + key + "' to Eclipse Secure Storage.", e);
        }
    }

    public static String readSecret(String key, String fallback) {
        try {
            ISecurePreferences root = SecurePreferencesFactory.getDefault();
            if (!root.nodeExists(SECURE_NODE)) return fallback;
            return root.node(SECURE_NODE).get(key, fallback);
        } catch (StorageException e) {
            PluginLog.warn("Failed to read secret '" + key + "' from Eclipse Secure Storage.", e);
            return fallback;
        }
    }

    public static void removeSecret(String key) {
        try {
            ISecurePreferences root = SecurePreferencesFactory.getDefault();
            if (!root.nodeExists(SECURE_NODE)) return;
            ISecurePreferences node = root.node(SECURE_NODE);
            node.remove(key);
            node.flush();
        } catch (Exception e) {
            PluginLog.error("Failed to remove secret '" + key + "' from Eclipse Secure Storage.", e);
        }
    }
}
