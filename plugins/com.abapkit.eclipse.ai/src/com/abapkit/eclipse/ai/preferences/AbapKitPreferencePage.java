package com.abapkit.eclipse.ai.preferences;

import com.abapkit.core.LlmProvider;
import com.abapkit.core.ModelCatalogService;
import com.abapkit.core.ModelCatalogService.DetectedProvider;
import com.abapkit.core.ModelCatalogService.ModelInfo;
import com.abapkit.eclipse.ai.Activator;
import java.util.ArrayList;
import java.util.List;
import org.eclipse.jface.preference.IPreferenceStore;
import org.eclipse.jface.preference.PreferencePage;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Combo;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Spinner;
import org.eclipse.swt.widgets.Text;
import org.eclipse.ui.IWorkbench;
import org.eclipse.ui.IWorkbenchPreferencePage;

/**
 * Industry-level BYOK LLM configuration page with API-key provider auto-detection,
 * live model discovery, and Auto task-based model selection.
 */
public class AbapKitPreferencePage extends PreferencePage implements IWorkbenchPreferencePage {
    private static final String AUTO_ITEM = "Auto (smart selection per task)";

    private Text apiKeyText;
    private Button saveAsDefaultCheck;
    private Button clearKeyBtn;
    private Label detectStatusLabel;
    private Combo providerCombo;
    private Text baseUrlText;
    private Button autoModelCheck;
    private Combo modelCombo;
    private Button refreshModelsBtn;
    private Spinner maxStepsSpinner;
    private Combo atcVariantCombo;
    private Button atcAutoCheck;
    private Button cleanCoreCheck;

    private List<ModelInfo> loadedModels = new ArrayList<>();

    @Override
    public void init(IWorkbench workbench) {
        setPreferenceStore(Activator.getDefault().getPreferenceStore());
        setDescription(
                "Paste your API key to auto-detect the provider and fetch available models live. "
                        + "Enable Auto mode for Antigravity-style smart model routing per task."
        );
    }

    @Override
    protected Control createContents(Composite parent) {
        Composite container = new Composite(parent, SWT.NONE);
        container.setLayout(new GridLayout(3, false));

        // API key + auto-detect button
        new Label(container, SWT.NONE).setText("API Key:");
        apiKeyText = new Text(container, SWT.BORDER | SWT.PASSWORD);
        apiKeyText.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        Button detectBtn = new Button(container, SWT.PUSH);
        detectBtn.setText("Auto-Detect");

        // Use-as-default checkbox + Clear Saved Key button
        new Label(container, SWT.NONE);
        saveAsDefaultCheck = new Button(container, SWT.CHECK);
        saveAsDefaultCheck.setText("Use as default (save in Eclipse Secure Storage)");
        saveAsDefaultCheck.setSelection(Activator.getDefault().isUsingSavedDefaultKey() || Activator.getDefault().hasSavedDefaultKey());
        clearKeyBtn = new Button(container, SWT.PUSH);
        clearKeyBtn.setText("Clear Saved Key");
        clearKeyBtn.setToolTipText("Remove the saved API key from Eclipse Secure Storage and clear the session key");

        new Label(container, SWT.NONE);
        detectStatusLabel = new Label(container, SWT.NONE);
        GridData detGd = new GridData(GridData.FILL_HORIZONTAL);
        detGd.horizontalSpan = 2;
        detectStatusLabel.setLayoutData(detGd);
        detectStatusLabel.setText("Paste a key (sk-ant-, AIza, sk-or-, gsk_, or sk-) to auto-detect.");

        // Provider
        new Label(container, SWT.NONE).setText("Provider:");
        providerCombo = new Combo(container, SWT.DROP_DOWN | SWT.READ_ONLY);
        GridData provGd = new GridData(GridData.FILL_HORIZONTAL);
        provGd.horizontalSpan = 2;
        providerCombo.setLayoutData(provGd);
        for (LlmProvider p : LlmProvider.values()) {
            providerCombo.add(p.label());
        }

        // Base URL
        new Label(container, SWT.NONE).setText("Base URL:");
        baseUrlText = new Text(container, SWT.BORDER);
        GridData urlGd = new GridData(GridData.FILL_HORIZONTAL);
        urlGd.horizontalSpan = 2;
        baseUrlText.setLayoutData(urlGd);

        // Auto model selection toggle
        autoModelCheck = new Button(container, SWT.CHECK);
        autoModelCheck.setText("Auto-select best model per task (FAST / BALANCED / REASONING)");
        GridData autoGd = new GridData(GridData.FILL_HORIZONTAL);
        autoGd.horizontalSpan = 3;
        autoModelCheck.setLayoutData(autoGd);

        // Model dropdown + live refresh button
        new Label(container, SWT.NONE).setText("Model:");
        modelCombo = new Combo(container, SWT.DROP_DOWN);
        modelCombo.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        refreshModelsBtn = new Button(container, SWT.PUSH);
        refreshModelsBtn.setText("Fetch Models");

        // Max tool steps (0 = unlimited)
        new Label(container, SWT.NONE).setText("Max Tool Steps (0 = unlimited):");
        maxStepsSpinner = new Spinner(container, SWT.BORDER);
        maxStepsSpinner.setMinimum(0);
        maxStepsSpinner.setMaximum(999);
        new Label(container, SWT.NONE);

        // ATC default variant & Clean Core guidelines
        new Label(container, SWT.NONE).setText("Default ATC Variant:");
        atcVariantCombo = new Combo(container, SWT.DROP_DOWN);
        atcVariantCombo.setItems(new String[]{
                "DEFAULT",
                "ABAP_CLOUD_DEVELOPMENT_DEFAULT",
                "S4HANA_READINESS_2023",
                "S4HANA_READINESS_2022"
        });
        GridData atcGd = new GridData(GridData.FILL_HORIZONTAL);
        atcGd.horizontalSpan = 2;
        atcVariantCombo.setLayoutData(atcGd);
        atcVariantCombo.setToolTipText("Pick a preset or type your system's custom ATC check variant name");

        atcAutoCheck = new Button(container, SWT.CHECK);
        atcAutoCheck.setText("Automatically run ATC check after creating/modifying SAP objects");
        GridData atcAutoGd = new GridData(GridData.FILL_HORIZONTAL);
        atcAutoGd.horizontalSpan = 3;
        atcAutoCheck.setLayoutData(atcAutoGd);

        cleanCoreCheck = new Button(container, SWT.CHECK);
        cleanCoreCheck.setText("Enforce Clean Core guidelines (released CDS / api.sap.com, avoid direct DB hits, wrapper CDS)");
        GridData ccGd = new GridData(GridData.FILL_HORIZONTAL);
        ccGd.horizontalSpan = 3;
        cleanCoreCheck.setLayoutData(ccGd);

        // Load saved values
        IPreferenceStore store = getPreferenceStore();
        LlmProvider current = LlmProvider.fromName(store.getString(PreferenceConstants.LLM_PROVIDER));
        providerCombo.select(current.ordinal());
        apiKeyText.setText(Activator.getDefault().loadLlmConfig().apiKey());
        baseUrlText.setText(store.getString(PreferenceConstants.LLM_BASE_URL));
        autoModelCheck.setSelection(store.getBoolean(PreferenceConstants.LLM_AUTO_MODEL));
        maxStepsSpinner.setSelection(Math.max(0, store.getInt(PreferenceConstants.LLM_MAX_STEPS)));
        String savedAtcVar = store.getString(PreferenceConstants.ATC_DEFAULT_VARIANT);
        atcVariantCombo.setText(savedAtcVar == null || savedAtcVar.isBlank() ? "DEFAULT" : savedAtcVar);
        atcAutoCheck.setSelection(store.getBoolean(PreferenceConstants.ATC_AUTO_CHECK));
        cleanCoreCheck.setSelection(store.getBoolean(PreferenceConstants.CLEAN_CORE_ENABLED));

        loadedModels = new ArrayList<>(ModelCatalogService.getCachedOrFallback(current, baseUrlText.getText()));
        populateModelCombo(store.getString(PreferenceConstants.LLM_MODEL));

        // Listeners
        apiKeyText.addModifyListener(e -> {
            DetectedProvider detected = ModelCatalogService.detectFromApiKey(apiKeyText.getText());
            if (detected != null) {
                detectStatusLabel.setText("Detected: " + detected.label() + " (" + detected.baseUrl() + ")");
            } else if (apiKeyText.getText().trim().isEmpty()) {
                detectStatusLabel.setText("Paste a key (sk-ant-, AIza, sk-or-, gsk_, or sk-) to auto-detect.");
            } else {
                detectStatusLabel.setText("Custom key — select provider & base URL manually or fetch models.");
            }
        });

        detectBtn.addListener(SWT.Selection, e -> {
            DetectedProvider detected = ModelCatalogService.detectFromApiKey(apiKeyText.getText());
            if (detected != null) {
                providerCombo.select(detected.provider().ordinal());
                baseUrlText.setText(detected.baseUrl());
                detectStatusLabel.setText("Applied: " + detected.label() + " — fetching live models…");
                fetchModelsAsync();
            } else {
                detectStatusLabel.setText("Unrecognized key prefix — set Provider and Base URL, then click Fetch Models.");
            }
        });

        providerCombo.addListener(SWT.Selection, e -> {
            LlmProvider selected = selectedProvider();
            baseUrlText.setText(selected.defaultBaseUrl());
            loadedModels = new ArrayList<>(ModelCatalogService.getCachedOrFallback(selected, selected.defaultBaseUrl()));
            populateModelCombo(selected.defaultModel());
        });

        refreshModelsBtn.addListener(SWT.Selection, e -> fetchModelsAsync());
        clearKeyBtn.addListener(SWT.Selection, e -> {
            Activator.getDefault().clearSavedApiKey();
            apiKeyText.setText("");
            loadedModels = new ArrayList<>(ModelCatalogService.fallbackModels(selectedProvider()));
            populateModelCombo(selectedProvider().defaultModel());
            detectStatusLabel.setText("Saved API key cleared from Secure Storage and current session.");
        });
        autoModelCheck.addListener(SWT.Selection, e -> updateModelComboEnabled());
        updateModelComboEnabled();

        return container;
    }

    private void updateModelComboEnabled() {
        modelCombo.setEnabled(!autoModelCheck.getSelection());
    }

    private LlmProvider selectedProvider() {
        return LlmProvider.values()[Math.max(0, providerCombo.getSelectionIndex())];
    }

    private void populateModelCombo(String preferredModelId) {
        modelCombo.removeAll();
        int selectIdx = -1;
        for (int i = 0; i < loadedModels.size(); i++) {
            ModelInfo m = loadedModels.get(i);
            modelCombo.add(m.id() + "  [" + m.tier().name() + "]");
            if (m.id().equals(preferredModelId)) selectIdx = i;
        }
        if (selectIdx >= 0) {
            modelCombo.select(selectIdx);
        } else if (preferredModelId != null && !preferredModelId.isBlank() && !AUTO_ITEM.equals(preferredModelId)) {
            modelCombo.setText(preferredModelId);
        } else if (modelCombo.getItemCount() > 0) {
            modelCombo.select(0);
        }
    }

    private String selectedModelId() {
        int idx = modelCombo.getSelectionIndex();
        if (idx >= 0 && idx < loadedModels.size()) {
            return loadedModels.get(idx).id();
        }
        String raw = modelCombo.getText().trim();
        int bracket = raw.indexOf("  [");
        return bracket > 0 ? raw.substring(0, bracket).trim() : raw;
    }

    private void fetchModelsAsync() {
        LlmProvider provider = selectedProvider();
        String apiKey = apiKeyText.getText().trim();
        String baseUrl = baseUrlText.getText().trim();
        refreshModelsBtn.setEnabled(false);
        detectStatusLabel.setText("Fetching live models from " + provider.label() + "…");

        Thread worker = new Thread(() -> {
            try {
                List<ModelInfo> fetched = Activator.getDefault()
                        .getModelCatalogService()
                        .fetchLiveModels(provider, apiKey, baseUrl);
                Activator.getDefault().persistCachedModels(provider, baseUrl, fetched);
                Display.getDefault().asyncExec(() -> {
                    if (modelCombo.isDisposed()) return;
                    loadedModels = new ArrayList<>(fetched);
                    populateModelCombo(selectedModelId());
                    detectStatusLabel.setText("Discovered " + fetched.size() + " live model(s) from " + provider.label() + ".");
                    refreshModelsBtn.setEnabled(true);
                });
            } catch (Exception ex) {
                String msg = ex.getMessage() == null ? ex.toString() : ex.getMessage();
                Display.getDefault().asyncExec(() -> {
                    if (detectStatusLabel.isDisposed()) return;
                    detectStatusLabel.setText("Fetch failed: " + (msg.length() > 80 ? msg.substring(0, 80) + "…" : msg));
                    refreshModelsBtn.setEnabled(true);
                });
            }
        }, "abapkit-model-fetch");
        worker.setDaemon(true);
        worker.start();
    }

    @Override
    public boolean performOk() {
        IPreferenceStore store = getPreferenceStore();
        LlmProvider selected = selectedProvider();
        store.setValue(PreferenceConstants.LLM_PROVIDER, selected.name());
        store.setValue(PreferenceConstants.LLM_BASE_URL, baseUrlText.getText().trim());
        store.setValue(PreferenceConstants.LLM_AUTO_MODEL, autoModelCheck.getSelection());
        String modelId = selectedModelId();
        store.setValue(PreferenceConstants.LLM_MODEL, modelId.isBlank() ? selected.defaultModel() : modelId);
        store.setValue(PreferenceConstants.LLM_MAX_STEPS, maxStepsSpinner.getSelection());
        String atcVar = atcVariantCombo.getText().trim();
        store.setValue(PreferenceConstants.ATC_DEFAULT_VARIANT, atcVar.isEmpty() ? "DEFAULT" : atcVar);
        store.setValue(PreferenceConstants.ATC_AUTO_CHECK, atcAutoCheck.getSelection());
        store.setValue(PreferenceConstants.CLEAN_CORE_ENABLED, cleanCoreCheck.getSelection());
        Activator.getDefault().saveApiKey(apiKeyText.getText(), saveAsDefaultCheck.getSelection());
        if (!loadedModels.isEmpty()) {
            Activator.getDefault().persistCachedModels(selected, baseUrlText.getText().trim(), loadedModels);
        }
        return true;
    }
}
