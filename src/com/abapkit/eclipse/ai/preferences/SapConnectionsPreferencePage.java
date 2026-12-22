package com.abapkit.eclipse.ai.preferences;

import com.abapkit.core.McpStdioClient;
import com.abapkit.core.SapConnectionConfig;
import com.abapkit.core.SapLogonGuard;
import com.abapkit.core.SapSystemProfile;
import com.abapkit.eclipse.ai.Activator;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.jface.preference.IPreferenceStore;
import org.eclipse.jface.preference.PreferencePage;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Combo;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Group;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Text;
import org.eclipse.ui.IWorkbench;
import org.eclipse.ui.IWorkbenchPreferencePage;

/**
 * Manages multiple named SAP system profiles (switchable directly from the Chat sidebar)
 * plus local AbapKit MCP runtime settings.
 */
public class SapConnectionsPreferencePage extends PreferencePage implements IWorkbenchPreferencePage {
    private Combo systemCombo;
    private Text nameText;
    private Text sapUrlText;
    private Text sapClientText;
    private Text sapSysnrText;
    private Text sapUserText;
    private Text sapPasswordText;
    private Button tlsVerifyCheck;
    private Text caFileText;
    private Text clientCertText;
    private Text clientKeyText;
    private Text sncModeText;
    private Text sncPartnerText;
    private Text sncQopText;
    private Text sncMyNameText;
    private Text sncLibText;

    private Text nodePathText;
    private Text mcpPathText;
    private Button leanCheck;
    private Button cleanupCheck;
    private Button wireTraceCheck;

    private List<SapSystemProfile> profiles = new ArrayList<>();
    private final Map<String, String> pendingPasswords = new LinkedHashMap<>();
    private int currentIdx = -1;

    @Override
    public void init(IWorkbench workbench) {
        setPreferenceStore(Activator.getDefault().getPreferenceStore());
        setDescription("Add one or more SAP systems (switchable right inside AbapKit Chat) and configure the local MCP server.");
    }

    @Override
    protected Control createContents(Composite parent) {
        Composite root = new Composite(parent, SWT.NONE);
        root.setLayout(new GridLayout(1, false));

        // System selector bar
        Composite bar = new Composite(root, SWT.NONE);
        bar.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        bar.setLayout(new GridLayout(4, false));

        new Label(bar, SWT.NONE).setText("SAP System:");
        systemCombo = new Combo(bar, SWT.DROP_DOWN | SWT.READ_ONLY);
        systemCombo.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));

        Button addBtn = new Button(bar, SWT.PUSH);
        addBtn.setText("+ Add");
        Button removeBtn = new Button(bar, SWT.PUSH);
        removeBtn.setText("Remove");

        // Selected system details
        Composite form = new Composite(root, SWT.NONE);
        form.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        form.setLayout(new GridLayout(2, false));

        nameText = addField(form, "Display Name (e.g. DEV):", SWT.BORDER);
        sapUrlText = addField(form, "SAP ADT URL:", SWT.BORDER);
        sapClientText = addField(form, "SAP Client:", SWT.BORDER);
        sapSysnrText = addField(form, "System Number (2 digits):", SWT.BORDER);
        sapUserText = addField(form, "SAP User:", SWT.BORDER);
        sapPasswordText = addField(form, "SAP Password (Secure):", SWT.BORDER | SWT.PASSWORD);
        tlsVerifyCheck = addCheck(form, "Verify SAP TLS certificates (SAP_TLS_VERIFY=true)");

        Group secGroup = new Group(root, SWT.NONE);
        secGroup.setText("TLS CA / Client Certificate && SNC (Optional)");
        secGroup.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        secGroup.setLayout(new GridLayout(2, false));
        caFileText = addField(secGroup, "CA Certificate File (SAP_CA_FILE):", SWT.BORDER);
        clientCertText = addField(secGroup, "Client Cert File (mTLS):", SWT.BORDER);
        clientKeyText = addField(secGroup, "Client Key File (mTLS):", SWT.BORDER);
        sncModeText = addField(secGroup, "SNC Mode (0 or 1):", SWT.BORDER);
        sncPartnerText = addField(secGroup, "SNC Partner Name:", SWT.BORDER);
        sncQopText = addField(secGroup, "SNC QoP (1..9):", SWT.BORDER);
        sncMyNameText = addField(secGroup, "SNC My Name:", SWT.BORDER);
        sncLibText = addField(secGroup, "SNC Library Path:", SWT.BORDER);

        Button testBtn = new Button(root, SWT.PUSH);
        testBtn.setText("Test Connection");

        // Separator + MCP runtime settings
        Label sep = new Label(root, SWT.SEPARATOR | SWT.HORIZONTAL);
        sep.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));

        Composite mcp = new Composite(root, SWT.NONE);
        mcp.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        mcp.setLayout(new GridLayout(2, false));

        nodePathText = addField(mcp, "Node.js executable:", SWT.BORDER);
        mcpPathText = addField(mcp, "MCP server (dist/src/index.js):", SWT.BORDER);
        leanCheck = addCheck(mcp, "Enable Lean Mode (52 core + 3 meta tools)");
        cleanupCheck = addCheck(mcp, "Delete temporary ZCL_AK_RT_* runner classes after run");
        wireTraceCheck = addCheck(mcp, "Enable wire trace (~/.abapkit/logs/mcp_wire_trace.jsonl)");

        // Load saved profiles
        IPreferenceStore store = getPreferenceStore();
        profiles = new ArrayList<>(Activator.getDefault().loadSapSystems());
        if (profiles.isEmpty()) {
            profiles.add(new SapSystemProfile("default", "DEV", "", "100", "00", "", true));
        }
        String activeId = Activator.getDefault().getActiveSapSystemId();
        currentIdx = 0;
        for (int i = 0; i < profiles.size(); i++) {
            SapSystemProfile p = profiles.get(i);
            pendingPasswords.put(p.id(), Activator.readSecret(Activator.getDefault().sapPasswordKey(p.id()), ""));
            if (p.id().equals(activeId)) currentIdx = i;
        }
        refreshCombo();
        loadSelectedIntoForm();

        nodePathText.setText(store.getString(PreferenceConstants.NODE_PATH));
        mcpPathText.setText(store.getString(PreferenceConstants.MCP_SERVER_PATH));
        leanCheck.setSelection(store.getBoolean(PreferenceConstants.MCP_LEAN_TOOLS));
        cleanupCheck.setSelection(store.getBoolean(PreferenceConstants.MCP_CLEANUP_RUNNERS));
        wireTraceCheck.setSelection(store.getBoolean(PreferenceConstants.MCP_WIRE_TRACE));

        // Events
        systemCombo.addListener(SWT.Selection, e -> {
            flushFormIntoSelected();
            currentIdx = systemCombo.getSelectionIndex();
            loadSelectedIntoForm();
        });
        addBtn.addListener(SWT.Selection, e -> {
            flushFormIntoSelected();
            String id = "sys-" + UUID.randomUUID().toString().substring(0, 8);
            SapSystemProfile created = new SapSystemProfile(id, "SAP " + (profiles.size() + 1), "", "100", "00", "", true);
            profiles.add(created);
            pendingPasswords.put(id, "");
            currentIdx = profiles.size() - 1;
            refreshCombo();
            loadSelectedIntoForm();
        });
        removeBtn.addListener(SWT.Selection, e -> {
            if (profiles.size() <= 1 || currentIdx < 0) return;
            SapSystemProfile removed = profiles.remove(currentIdx);
            pendingPasswords.remove(removed.id());
            Activator.removeSecret(Activator.getDefault().sapPasswordKey(removed.id()));
            currentIdx = Math.max(0, currentIdx - 1);
            refreshCombo();
            loadSelectedIntoForm();
        });
        testBtn.addListener(SWT.Selection, e -> {
            flushFormIntoSelected();
            runConnectionTest();
        });

        return root;
    }

    private void refreshCombo() {
        systemCombo.removeAll();
        for (SapSystemProfile p : profiles) {
            systemCombo.add(p.displayLabel());
        }
        if (currentIdx >= 0 && currentIdx < profiles.size()) {
            systemCombo.select(currentIdx);
        }
    }

    private void loadSelectedIntoForm() {
        if (currentIdx < 0 || currentIdx >= profiles.size()) return;
        SapSystemProfile p = profiles.get(currentIdx);
        nameText.setText(p.name());
        sapUrlText.setText(p.url());
        sapClientText.setText(p.client());
        sapSysnrText.setText(p.sysnr());
        sapUserText.setText(p.user());
        sapPasswordText.setText(pendingPasswords.getOrDefault(p.id(), ""));
        tlsVerifyCheck.setSelection(p.tlsVerify());
        caFileText.setText(p.caFile() == null ? "" : p.caFile());
        clientCertText.setText(p.clientCertFile() == null ? "" : p.clientCertFile());
        clientKeyText.setText(p.clientKeyFile() == null ? "" : p.clientKeyFile());
        sncModeText.setText(p.sncMode() == null ? "" : p.sncMode());
        sncPartnerText.setText(p.sncPartnerName() == null ? "" : p.sncPartnerName());
        sncQopText.setText(p.sncQop() == null ? "" : p.sncQop());
        sncMyNameText.setText(p.sncMyName() == null ? "" : p.sncMyName());
        sncLibText.setText(p.sncLib() == null ? "" : p.sncLib());
    }

    private void flushFormIntoSelected() {
        if (currentIdx < 0 || currentIdx >= profiles.size()) return;
        SapSystemProfile old = profiles.get(currentIdx);
        SapSystemProfile updated = new SapSystemProfile(
                old.id(),
                nameText.getText().trim().isEmpty() ? "SAP" : nameText.getText().trim(),
                sapUrlText.getText().trim(),
                sapClientText.getText().trim(),
                sapSysnrText.getText().trim(),
                sapUserText.getText().trim(),
                tlsVerifyCheck.getSelection(),
                caFileText.getText().trim(),
                clientCertText.getText().trim(),
                clientKeyText.getText().trim(),
                sncModeText.getText().trim(),
                sncPartnerText.getText().trim(),
                sncQopText.getText().trim(),
                sncMyNameText.getText().trim(),
                sncLibText.getText().trim()
        );
        profiles.set(currentIdx, updated);
        pendingPasswords.put(old.id(), sapPasswordText.getText());
        refreshCombo();
    }

    private Text addField(Composite parent, String label, int style) {
        new Label(parent, SWT.NONE).setText(label);
        Text t = new Text(parent, style);
        t.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        return t;
    }

    private Button addCheck(Composite parent, String label) {
        Button b = new Button(parent, SWT.CHECK);
        b.setText(label);
        GridData gd = new GridData(GridData.FILL_HORIZONTAL);
        gd.horizontalSpan = 2;
        b.setLayoutData(gd);
        return b;
    }

    private SapConnectionConfig buildActiveConfig() {
        SapSystemProfile p = profiles.get(currentIdx);
        return new SapConnectionConfig(
                nodePathText.getText().trim(),
                mcpPathText.getText().trim(),
                p.url(),
                p.client(),
                p.sysnr(),
                p.user(),
                pendingPasswords.getOrDefault(p.id(), ""),
                leanCheck.getSelection(),
                p.tlsVerify(),
                cleanupCheck.getSelection(),
                wireTraceCheck.getSelection(),
                p.caFile(),
                p.clientCertFile(),
                p.clientKeyFile(),
                p.sncMode(),
                p.sncPartnerName(),
                p.sncQop(),
                p.sncMyName(),
                p.sncLib()
        );
    }

    private void runConnectionTest() {
        SapConnectionConfig cfg = buildActiveConfig();
        if (SapLogonGuard.isPaused(cfg)) {
            boolean retry = MessageDialog.openConfirm(
                    getShell(),
                    "SAP Logon Guard",
                    "SAP previously rejected the password for this connection.\n"
                            + SapLogonGuard.getPauseReason(cfg)
                            + "\n\nRetry once anyway?"
            );
            if (!retry) return;
            SapLogonGuard.clear(cfg);
        }
        try (McpStdioClient client = new McpStdioClient(cfg)) {
            client.start();
            int count = client.listTools().size();
            String res = client.callTool("SearchObject", Map.of("query", "T000", "maxResults", 1));
            MessageDialog.openInformation(getShell(), "Connection OK", "MCP tools loaded: " + count + "\n\n" + res);
        } catch (Exception ex) {
            MessageDialog.openError(getShell(), "Connection Failed", ex.getMessage());
        }
    }

    @Override
    public boolean performOk() {
        flushFormIntoSelected();
        IPreferenceStore store = getPreferenceStore();
        store.setValue(PreferenceConstants.NODE_PATH, nodePathText.getText().trim());
        store.setValue(PreferenceConstants.MCP_SERVER_PATH, mcpPathText.getText().trim());
        store.setValue(PreferenceConstants.MCP_LEAN_TOOLS, leanCheck.getSelection());
        store.setValue(PreferenceConstants.MCP_CLEANUP_RUNNERS, cleanupCheck.getSelection());
        store.setValue(PreferenceConstants.MCP_WIRE_TRACE, wireTraceCheck.getSelection());

        for (SapSystemProfile p : profiles) {
            String key = Activator.getDefault().sapPasswordKey(p.id());
            String prev = Activator.readSecret(key, "");
            String next = pendingPasswords.getOrDefault(p.id(), "");
            Activator.writeSecret(key, next);
            if (!prev.equals(next)) {
                SapLogonGuard.clear(new SapConnectionConfig("", "", p.url(), p.client(), p.sysnr(), p.user(), next, true, p.tlsVerify(), true, false));
            }
        }
        String activeId = (currentIdx >= 0 && currentIdx < profiles.size()) ? profiles.get(currentIdx).id() : "";
        Activator.getDefault().saveSapSystems(profiles, activeId);
        return true;
    }
}
