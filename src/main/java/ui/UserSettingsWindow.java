package ui;

import javax.swing.*;

import api.SimpleAPI;
import api.UserSettings;

import java.awt.*;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import ui.UserDataStore.DatatypeDef;
import ui.UserDataStore.OptionDef;
import ui.UserDataStore.PropertyDef;
import ui.UserDataStore.ScriptDef;

/**
 * Settings dialog of the embedded UI. Allows to load, modify and store back the
 * settings in the user data folder of the DAISY Pipeline 2
 * ({@code user-settings.xml}), managed by {@link UserSettings}:
 * <ul>
 *   <li>"General" tab: default output folder and the pipeline properties (typed
 *       editors deduced from the default values), excluding the external services;</li>
 *   <li>"External services" tab: Azure / Google / Amazon Polly TTS properties and the
 *       hidden Mistral / Datalab OCR properties (added manually);</li>
 *   <li>"Scripts options" tab: per-script default conversion options, persisted per
 *       script id and reused when building the conversion form.</li>
 * </ul>
 * Saving applies the properties through {@link SimpleAPI#setProperty(String, String)},
 * recomputes the cached {@code scripts.xml}/{@code datatypes.xml} (a "Reenabling..."
 * label next to the save button indicates the recomputation) and then closes the
 * dialog, running the {@code onClose} callback.
 */
public class UserSettingsWindow {

    /** TTS/OCR property prefixes extracted under the "External services" tab. */
    private static final String[] EXTERNAL_PREFIXES = {
        "org.daisy.pipeline.tts.azure.",
        "org.daisy.pipeline.tts.google.",
        "org.daisy.pipeline.tts.aws.",
    };

    /**
     * Hidden OCR properties, not formally exposed in properties.xml yet and added
     * manually here.
     */
    private static final String[][] HIDDEN_EXTERNAL_PROPERTIES = {
        { "Mistral OCR", "org.daisy.pipeline.ocr.mistral.enabled", "Enable Mistral OCR" },
        { "Mistral OCR", "org.daisy.pipeline.ocr.mistral.api-key", "API key for Mistral OCR" },
        { "Mistral OCR", "org.daisy.pipeline.ocr.mistral.model", "Mistral OCR model" },
        { "Datalab OCR", "org.daisy.pipeline.ocr.datalab.enabled", "Enable Datalab OCR" },
        { "Datalab OCR", "org.daisy.pipeline.ocr.datalab.api-key", "API key for Datalab OCR" },
        { "Datalab OCR", "org.daisy.pipeline.ocr.datalab.endpoint", "Datalab OCR endpoint" },
    };

    private final Frame owner;
    private final Runnable onClose;
    private JDialog dialog;

    private JTextField defaultResultField;
    private final Map<String, JComponent> propertyEditors = new LinkedHashMap<>();
    private final Map<String, PropertyDef> propertyDefs = new LinkedHashMap<>();
    private JPanel generalPropertiesPanel;
    private JPanel externalServicesPanel;
    private JLabel loadingLabel;

    private JList<ScriptDef> scriptsList;
    private DefaultListModel<ScriptDef> scriptsListModel;
    private JPanel scriptOptionsPanel;
    private List<ScriptDef> scripts = new ArrayList<>();
    private Map<String, DatatypeDef> datatypes;
    private final Map<String, Map<String, String>> editedScriptOptions = new LinkedHashMap<>();
    private String currentScriptId;
    private final Map<String, JComponent> currentScriptEditors = new LinkedHashMap<>();

    private JButton saveButton;
    private JLabel statusLabel;

    public UserSettingsWindow(Frame owner, Runnable onClose) {
        this.owner = owner;
        this.onClose = onClose;
        UserSettings.getInstance().load();
        buildDialog();
        loadPropertiesAsync();
        loadScriptsAsync();
        dialog.setVisible(true);
    }

    private void buildDialog() {
        dialog = new JDialog(owner, "Settings", false);
        dialog.setSize(850, 600);
        dialog.setLocationRelativeTo(owner);
        dialog.addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosed(WindowEvent e) {
                if (onClose != null)
                    onClose.run();
            }
        });

        JTabbedPane tabs = new JTabbedPane();

        // --- General tab ---
        JPanel generalTab = new JPanel(new BorderLayout(5, 5));
        generalTab.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));
        JPanel outputPanel = new JPanel(new BorderLayout(5, 5));
        JLabel outputLabel = new JLabel("Default output folder:");
        defaultResultField = new JTextField(40);
        defaultResultField.getAccessibleContext().setAccessibleName("Default output folder for conversions");
        defaultResultField.setText(UserSettings.getInstance().getDefaultResult());
        outputLabel.setLabelFor(defaultResultField);
        JButton browseOutput = new JButton("Browse...");
        browseOutput.addActionListener(e -> {
            JFileChooser chooser = new JFileChooser();
            chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
            if (chooser.showOpenDialog(dialog) == JFileChooser.APPROVE_OPTION)
                defaultResultField.setText(chooser.getSelectedFile().getAbsolutePath());
        });
        JPanel outputFields = new JPanel(new BorderLayout(5, 5));
        outputFields.add(defaultResultField, BorderLayout.CENTER);
        outputFields.add(browseOutput, BorderLayout.EAST);
        outputPanel.add(outputLabel, BorderLayout.NORTH);
        outputPanel.add(outputFields, BorderLayout.CENTER);
        generalTab.add(outputPanel, BorderLayout.NORTH);

        generalPropertiesPanel = new JPanel(new GridBagLayout());
        loadingLabel = new JLabel("Loading properties...", SwingConstants.CENTER);
        GridBagConstraints loadingGbc = new GridBagConstraints();
        generalPropertiesPanel.add(loadingLabel, loadingGbc);
        generalTab.add(new JScrollPane(generalPropertiesPanel), BorderLayout.CENTER);
        tabs.addTab("General", generalTab);

        // --- External services tab ---
        externalServicesPanel = new JPanel();
        externalServicesPanel.setLayout(new BoxLayout(externalServicesPanel, BoxLayout.Y_AXIS));
        externalServicesPanel.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));
        tabs.addTab("External services", new JScrollPane(externalServicesPanel));

        // --- Scripts options tab ---
        JPanel scriptsTab = new JPanel(new BorderLayout(5, 5));
        scriptsTab.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));
        scriptsListModel = new DefaultListModel<>();
        scriptsList = new JList<>(scriptsListModel);
        scriptsList.getAccessibleContext().setAccessibleName("List of scripts");
        scriptsList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        scriptsList.addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting())
                onScriptSelected();
        });
        JLabel scriptsLabel = new JLabel("Scripts:");
        scriptsLabel.setLabelFor(scriptsList);
        JPanel listPanel = new JPanel(new BorderLayout(5, 5));
        listPanel.add(scriptsLabel, BorderLayout.NORTH);
        listPanel.add(new JScrollPane(scriptsList), BorderLayout.CENTER);
        scriptOptionsPanel = new JPanel(new BorderLayout());
        scriptOptionsPanel.add(new JLabel("Select a script to edit its default options.", SwingConstants.CENTER),
            BorderLayout.CENTER);
        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, listPanel, new JScrollPane(scriptOptionsPanel));
        split.setResizeWeight(0.3);
        split.setDividerLocation(220);
        scriptsTab.add(split, BorderLayout.CENTER);
        tabs.addTab("Scripts options", scriptsTab);

        // --- bottom buttons ---
        saveButton = new JButton("Save");
        saveButton.getAccessibleContext().setAccessibleName("Save the settings");
        saveButton.addActionListener(e -> onSave());
        JButton closeButton = new JButton("Close");
        closeButton.addActionListener(e -> dialog.dispose());
        statusLabel = new JLabel(" ");
        statusLabel.getAccessibleContext().setAccessibleName("Settings save status");
        JPanel bottomPanel = new JPanel(new FlowLayout(FlowLayout.CENTER));
        bottomPanel.add(saveButton);
        bottomPanel.add(statusLabel);
        bottomPanel.add(closeButton);

        dialog.setLayout(new BorderLayout());
        dialog.add(tabs, BorderLayout.CENTER);
        dialog.add(bottomPanel, BorderLayout.SOUTH);
    }

    // ------------------------------------------------------------------
    // Loading
    // ------------------------------------------------------------------

    private void loadPropertiesAsync() {
        new SwingWorker<List<PropertyDef>, Void>() {
            @Override
            protected List<PropertyDef> doInBackground() throws Exception {
                String xml = UserDataStore.getPropertiesXml();
                return UserDataStore.parseProperties(xml);
            }
            @Override
            protected void done() {
                try {
                    buildPropertyEditors(get());
                } catch (Exception e) {
                    loadingLabel.setText("Could not load the properties: " + e.getMessage());
                }
            }
        }.execute();
    }

    private void loadScriptsAsync() {
        new SwingWorker<List<ScriptDef>, Void>() {
            @Override
            protected List<ScriptDef> doInBackground() throws Exception {
                datatypes = UserDataStore.parseDatatypes(UserDataStore.getDatatypesXml());
                return UserDataStore.parseScripts(UserDataStore.getScriptsXml());
            }
            @Override
            protected void done() {
                try {
                    scripts = get();
                    scriptsListModel.clear();
                    for (ScriptDef s : scripts)
                        scriptsListModel.addElement(s);
                    // initialize the working copy of the script default options
                    for (ScriptDef s : scripts) {
                        Map<String, String> defaults = new LinkedHashMap<>();
                        defaults.putAll(UserSettings.getInstance().getScriptDefaultOptions(s.id));
                        editedScriptOptions.put(s.id, defaults);
                    }
                } catch (Exception e) {
                    scriptOptionsPanel.removeAll();
                    scriptOptionsPanel.add(new JLabel("Could not load the scripts: " + e.getMessage(),
                        SwingConstants.CENTER), BorderLayout.CENTER);
                    scriptOptionsPanel.revalidate();
                }
            }
        }.execute();
    }

    // ------------------------------------------------------------------
    // Properties editors
    // ------------------------------------------------------------------

    private void buildPropertyEditors(List<PropertyDef> properties) {
        for (PropertyDef p : properties)
            propertyDefs.put(p.name, p);

        // external services groups
        Map<String, List<PropertyDef>> groups = new LinkedHashMap<>();
        groups.put("Azure TTS", new ArrayList<PropertyDef>());
        groups.put("Google TTS", new ArrayList<PropertyDef>());
        groups.put("Amazon Polly (AWS)", new ArrayList<PropertyDef>());
        groups.put("Mistral OCR", new ArrayList<PropertyDef>());
        groups.put("Datalab OCR", new ArrayList<PropertyDef>());

        List<PropertyDef> general = new ArrayList<>();
        for (PropertyDef p : properties) {
            String group = externalGroupOf(p.name);
            if (group != null)
                groups.get(group).add(p);
            else
                general.add(p);
        }
        // hidden OCR properties added manually
        for (String[] hidden : HIDDEN_EXTERNAL_PROPERTIES) {
            PropertyDef p = new PropertyDef();
            p.name = hidden[1];
            p.desc = hidden[2];
            p.value = null;
            if (!propertyDefs.containsKey(p.name))
                propertyDefs.put(p.name, p);
            groups.get(hidden[0]).add(p);
        }

        // General tab: default output folder already there, add the other properties
        generalPropertiesPanel.removeAll();
        int row = 0;
        for (PropertyDef p : general)
            row = addPropertyRow(generalPropertiesPanel, row, p);
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.gridx = 0; gbc.gridy = row; gbc.weighty = 1;
        generalPropertiesPanel.add(Box.createVerticalGlue(), gbc);

        // External services tab
        externalServicesPanel.removeAll();
        for (Map.Entry<String, List<PropertyDef>> group : groups.entrySet()) {
            JPanel panel = new JPanel(new GridBagLayout());
            panel.setBorder(BorderFactory.createTitledBorder(group.getKey()));
            int r = 0;
            for (PropertyDef p : group.getValue())
                r = addPropertyRow(panel, r, p);
            GridBagConstraints g = new GridBagConstraints();
            g.gridx = 0; g.gridy = r; g.weighty = 1;
            panel.add(Box.createVerticalGlue(), g);
            externalServicesPanel.add(panel);
            externalServicesPanel.add(Box.createVerticalStrut(5));
        }
        externalServicesPanel.add(Box.createVerticalGlue());

        generalPropertiesPanel.revalidate();
        generalPropertiesPanel.repaint();
        externalServicesPanel.revalidate();
        externalServicesPanel.repaint();
    }

    private static String externalGroupOf(String name) {
        if (name.startsWith("org.daisy.pipeline.tts.azure."))
            return "Azure TTS";
        if (name.startsWith("org.daisy.pipeline.tts.google."))
            return "Google TTS";
        if (name.startsWith("org.daisy.pipeline.tts.aws."))
            return "Amazon Polly (AWS)";
        if (name.startsWith("org.daisy.pipeline.ocr.mistral."))
            return "Mistral OCR";
        if (name.startsWith("org.daisy.pipeline.ocr.datalab."))
            return "Datalab OCR";
        return null;
    }

    private int addPropertyRow(JPanel panel, int row, PropertyDef p) {
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(2, 4, 2, 4);
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.anchor = GridBagConstraints.WEST;

        JLabel label = new JLabel(p.name + ":");
        // the current value is the one from the user settings when set, else the default value
        String current = UserSettings.getInstance().getPropertyValue(p.name);
        if (current == null)
            current = p.value;
        JComponent editor = FormFields.createEditor(null, current, null);
        editor.getAccessibleContext().setAccessibleName(p.name);
        label.setLabelFor(editor);
        if (p.desc != null && !p.desc.isEmpty()) {
            label.setToolTipText(p.desc);
            editor.setToolTipText(p.desc);
        }
        propertyEditors.put(p.name, editor);

        gbc.gridx = 0; gbc.gridy = row; gbc.weightx = 0;
        panel.add(label, gbc);
        gbc.gridx = 1; gbc.weightx = 1;
        panel.add(editor, gbc);
        return row + 1;
    }

    // ------------------------------------------------------------------
    // Scripts options tab
    // ------------------------------------------------------------------

    private void onScriptSelected() {
        commitCurrentScriptOptions();
        ScriptDef selected = scriptsList.getSelectedValue();
        currentScriptId = selected != null ? selected.id : null;
        scriptOptionsPanel.removeAll();
        currentScriptEditors.clear();
        if (selected == null) {
            scriptOptionsPanel.add(new JLabel("Select a script to edit its default options.", SwingConstants.CENTER),
                BorderLayout.CENTER);
        } else {
            JPanel panel = new JPanel(new GridBagLayout());
            panel.setBorder(BorderFactory.createTitledBorder(
                (selected.nicename != null ? selected.nicename : selected.id) + "  (" + selected.id + ")"));
            Map<String, String> defaults = editedScriptOptions.get(selected.id);
            int row = 0;
            for (OptionDef option : selected.options) {
                GridBagConstraints gbc = new GridBagConstraints();
                gbc.insets = new Insets(2, 4, 2, 4);
                gbc.fill = GridBagConstraints.HORIZONTAL;
                gbc.anchor = GridBagConstraints.WEST;
                String labelText = option.nicename != null && !option.nicename.isEmpty() ? option.nicename : option.name;
                JLabel label = new JLabel(labelText + ":");
                String value = defaults != null && defaults.containsKey(option.name)
                        ? defaults.get(option.name) : option.defaultValue;
                JComponent editor = FormFields.createEditor(option.type, value, datatypes);
                editor.getAccessibleContext().setAccessibleName(labelText);
                label.setLabelFor(editor);
                if (option.desc != null && !option.desc.isEmpty()) {
                    label.setToolTipText(option.desc);
                    editor.setToolTipText(option.desc);
                }
                currentScriptEditors.put(option.name, editor);
                gbc.gridx = 0; gbc.gridy = row; gbc.weightx = 0;
                panel.add(label, gbc);
                gbc.gridx = 1; gbc.weightx = 1;
                panel.add(editor, gbc);
                row++;
            }
            GridBagConstraints gbc = new GridBagConstraints();
            gbc.gridx = 0; gbc.gridy = row; gbc.weighty = 1;
            panel.add(Box.createVerticalGlue(), gbc);
            scriptOptionsPanel.add(panel, BorderLayout.CENTER);
        }
        scriptOptionsPanel.revalidate();
        scriptOptionsPanel.repaint();
    }

    private void commitCurrentScriptOptions() {
        if (currentScriptId == null)
            return;
        Map<String, String> defaults = editedScriptOptions.get(currentScriptId);
        if (defaults == null) {
            defaults = new LinkedHashMap<>();
            editedScriptOptions.put(currentScriptId, defaults);
        }
        for (Map.Entry<String, JComponent> e : currentScriptEditors.entrySet()) {
            String value = FormFields.getValue(e.getValue());
            if (value.isEmpty())
                defaults.remove(e.getKey());
            else
                defaults.put(e.getKey(), value);
        }
    }

    // ------------------------------------------------------------------
    // Save
    // ------------------------------------------------------------------

    private void onSave() {
        commitCurrentScriptOptions();
        UserSettings settings = UserSettings.getInstance();
        Map<String, String> previousProperties = new LinkedHashMap<>(settings.getProperties());
        settings.setDefaultResult(defaultResultField.getText().trim());
        for (Map.Entry<String, JComponent> e : propertyEditors.entrySet()) {
            String value = FormFields.getValue(e.getValue());
            PropertyDef def = propertyDefs.get(e.getKey());
            if (value.isEmpty() && (def == null || def.value == null))
                settings.setPropertyValue(e.getKey(), null); // unset
            else
                settings.setPropertyValue(e.getKey(), value);
        }
        boolean propertiesChanged = !previousProperties.equals(settings.getProperties());
        for (Map.Entry<String, Map<String, String>> e : editedScriptOptions.entrySet()) {
            settings.clearScriptDefaults(e.getKey());
            for (Map.Entry<String, String> o : e.getValue().entrySet())
                settings.setScriptOptionDefault(e.getKey(), o.getKey(), o.getValue());
        }
        try {
            settings.save();
        } catch (Exception e) {
            JOptionPane.showMessageDialog(dialog, "Could not save the settings:\n" + e.getMessage(),
                "Save error", JOptionPane.ERROR_MESSAGE);
            return;
        }
        boolean cachesExist = UserDataStore.getScriptsCacheFile().isFile()
                && UserDataStore.getDatatypesCacheFile().isFile()
                && UserDataStore.getPropertiesCacheFile().isFile();
        if (!propertiesChanged && cachesExist) {
            dialog.dispose();
            return;
        }
        // apply changed properties to the pipeline and recompute caches off the EDT
        saveButton.setEnabled(false);
        statusLabel.setText("Reenabling...");
        new SwingWorker<Void, Void>() {
            @Override
            protected Void doInBackground() throws Exception {
                SimpleAPI.getUnfilteredInstance();
                settings.applyPropertiesToPipeline();
                UserDataStore.recomputeCaches();
                return null;
            }
            @Override
            protected void done() {
                saveButton.setEnabled(true);
                statusLabel.setText(" ");
                try {
                    get();
                } catch (Exception e) {
                    JOptionPane.showMessageDialog(dialog,
                        "Could not recompute the scripts and datatypes cache:\n" + e.getMessage(),
                        "Cache error", JOptionPane.ERROR_MESSAGE);
                }
                dialog.dispose();
            }
        }.execute();
    }
}
