package ui;

import javax.accessibility.AccessibleContext;

import javax.swing.*;

import api.CommandLineJob;
import api.MessageQueueItem;
import api.SimpleAPI;
import api.UserSettings;

import java.awt.*;
import java.awt.datatransfer.DataFlavor;
import java.awt.dnd.DnDConstants;
import java.awt.dnd.DropTarget;
import java.awt.dnd.DropTargetAdapter;
import java.awt.dnd.DropTargetDropEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.File;
import java.io.FileNotFoundException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import ui.UserDataStore.DatatypeDef;
import ui.UserDataStore.InputKind;
import ui.UserDataStore.OptionDef;
import ui.UserDataStore.PortDef;
import ui.UserDataStore.ScriptDef;

/**
 * Single-window conversion UI. Depending on how it is opened it behaves as:
 * <ul>
 *   <li>a one-shot progress window ({@code pipeline2 ui &lt;script&gt; --source f --result d}),
 *       monitoring the job exactly like the former progress dialog;</li>
 *   <li>a full conversion window ({@code pipeline2 ui} with no argument, or
 *       {@code pipeline2 ui convert &lt;file&gt; ...}): input file selection
 *       (browse or drag-and-drop), input analysis, script selection filtered from the
 *       cached {@code scripts.xml}, a conversion form built from the script details,
 *       and a "Convert" button launching the job with the progress bar and live label
 *       on top of the form and a toggleable "Details" log area on the right.</li>
 * </ul>
 */
public class ConversionWindow {

    private final boolean oneshot;

    private JFrame frame;
    private JPanel topPanel;
    private JProgressBar progressBar;
    private JLabel progressLabel;
    private JSplitPane mainSplit;
    private JPanel centerPanel;
    private CardLayout cards;
    private JPanel inputPanel;
    private JTextField inputFileField;
    private JTextField outputFolderField;
    private JPanel workPanel;
    private JList<ScriptDef> scriptList;
    private DefaultListModel<ScriptDef> scriptListModel;
    private JPanel formPanel;
    private JScrollPane logScrollPane;
    private JTextArea logTextArea;
    private JButton detailsButton;
    private JButton settingsButton;
    private JButton convertButton;
    private JButton cancelButton;

    private AtomicBoolean cancelled = new AtomicBoolean(false);
    private SwingWorker<Void, String> worker;
    private int exitCode = 0;
    private boolean running = false;

    // state
    private File inputFile;
    private InputKind inputKind;
    private List<ScriptDef> allScripts;
    private Map<String, DatatypeDef> datatypes;
    private List<ScriptDef> matchingScripts = new ArrayList<>();
    private ScriptDef selectedScript;
    private final Map<String, JComponent> optionEditors = new LinkedHashMap<>();
    private final Map<String, JTextField> portFields = new LinkedHashMap<>();
    private final Map<String, List<String>> cliOptions;
    private String cliScriptId;
    private boolean cliRun;
    private boolean convertCommand;

    /**
     * Full GUI mode: input file selection state.
     */
    public ConversionWindow() {
        this.oneshot = false;
        this.cliOptions = null;
        this.cliScriptId = null;
        this.cliRun = false;
        initializeUI("DAISY Pipeline 2");
        showInputSelection();
        ensureDefinitionsLoaded(null);
    }

    /**
     * One-shot progress mode: {@code ui <script> [--opt value ...]}.
     */
    public ConversionWindow(String script, Map<String, List<String>> options) {
        this.oneshot = true;
        this.cliOptions = options;
        this.cliScriptId = script;
        this.cliRun = true;
        initializeUI("Running " + script);
        showProgressOnly();
        startAsyncTask(script, options);
    }

    /**
     * Convert command mode: {@code ui convert <file> [--with-script id [--opt value ...] [--run]]}.
     */
    public ConversionWindow(File file, String scriptId, Map<String, List<String>> options, boolean run) {
        this.oneshot = false;
        this.cliOptions = options != null ? options : new LinkedHashMap<String, List<String>>();
        this.cliScriptId = scriptId;
        this.cliRun = run;
        this.convertCommand = true;
        this.inputFile = file;
        initializeUI("DAISY Pipeline 2");
        // prefill the output folder from --result when provided
        if (cliOptions.containsKey("result"))
            outputFolderField.setText(cliOptions.get("result").get(0));
        inputFileField.setText(file != null ? file.getAbsolutePath() : "");
        ensureDefinitionsLoaded(new Runnable() {
            public void run() {
                proceedWithInputFile();
            }
        });
    }

    // ------------------------------------------------------------------
    // UI construction
    // ------------------------------------------------------------------

    private void initializeUI(String title) {
        frame = new JFrame(title);
        frame.setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
        frame.addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                closeWindow();
            }
        });
        frame.setSize(900, 600);
        frame.setLocationRelativeTo(null);

        progressBar = new JProgressBar(0, 100);
        progressBar.setValue(0);
        progressBar.setStringPainted(true);

        progressLabel = new LiveJLabel("Initializing...", SwingConstants.CENTER);
        progressLabel.setLabelFor(progressBar);
        progressLabel.setFocusable(true);
        progressLabel.setRequestFocusEnabled(true);
        progressLabel.getAccessibleContext().setAccessibleName("Conversion progress");

        topPanel = new JPanel(new BorderLayout(10, 10));
        topPanel.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));
        topPanel.add(progressLabel, BorderLayout.NORTH);
        topPanel.add(progressBar, BorderLayout.CENTER);

        logTextArea = new JTextArea();
        logTextArea.setEditable(false);
        logTextArea.setLineWrap(true);
        logTextArea.setWrapStyleWord(true);
        logTextArea.getAccessibleContext().setAccessibleName("Conversion log");
        logScrollPane = new JScrollPane(logTextArea);

        cards = new CardLayout();
        centerPanel = new JPanel(cards);
        centerPanel.add(buildInputPanel(), "input");
        centerPanel.add(buildWorkPanel(), "work");

        mainSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, centerPanel, logScrollPane);
        mainSplit.setResizeWeight(1.0);

        detailsButton = new JButton("Details");
        detailsButton.getAccessibleContext().setAccessibleName("Show or hide the conversion log");
        detailsButton.addActionListener(e -> toggleDetails());

        settingsButton = new JButton("Settings");
        settingsButton.getAccessibleContext().setAccessibleName("Open the settings dialog");
        settingsButton.addActionListener(e -> openSettings());

        convertButton = new JButton("Convert");
        convertButton.setVisible(false);
        convertButton.getAccessibleContext().setAccessibleName("Start the conversion");
        convertButton.addActionListener(e -> startConversion());

        cancelButton = new JButton("Annuler");
        cancelButton.addActionListener(e -> cancelTask());

        JPanel bottomPanel = new JPanel(new FlowLayout(FlowLayout.CENTER));
        bottomPanel.add(detailsButton);
        bottomPanel.add(settingsButton);
        bottomPanel.add(convertButton);
        bottomPanel.add(cancelButton);

        frame.setLayout(new BorderLayout());
        frame.add(topPanel, BorderLayout.NORTH);
        frame.add(mainSplit, BorderLayout.CENTER);
        frame.add(bottomPanel, BorderLayout.SOUTH);

        setDetailsVisible(oneshot);
        frame.setVisible(true);
    }

    private JPanel buildInputPanel() {
        inputPanel = new JPanel(new GridBagLayout());
        inputPanel.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(4, 4, 4, 4);
        gbc.fill = GridBagConstraints.HORIZONTAL;

        JLabel inputLabel = new JLabel("Input file:");
        inputFileField = new JTextField(40);
        inputFileField.getAccessibleContext().setAccessibleName("Input file to convert");
        inputLabel.setLabelFor(inputFileField);
        JButton browseInput = new JButton("Browse...");
        browseInput.addActionListener(e -> {
            JFileChooser chooser = new JFileChooser();
            chooser.setDialogTitle("Select the input file");
            if (chooser.showOpenDialog(frame) == JFileChooser.APPROVE_OPTION) {
                inputFileField.setText(chooser.getSelectedFile().getAbsolutePath());
                inputFile = chooser.getSelectedFile();
            }
        });

        JLabel outputLabel = new JLabel("Output folder:");
        outputFolderField = new JTextField(40);
        outputFolderField.getAccessibleContext().setAccessibleName("Default output folder for conversions");
        outputLabel.setLabelFor(outputFolderField);
        outputFolderField.setText(UserSettings.getInstance().getDefaultResultFolder().getAbsolutePath());
        JButton browseOutput = new JButton("Browse...");
        browseOutput.addActionListener(e -> {
            JFileChooser chooser = new JFileChooser();
            chooser.setDialogTitle("Select the output folder");
            chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
            if (chooser.showOpenDialog(frame) == JFileChooser.APPROVE_OPTION)
                outputFolderField.setText(chooser.getSelectedFile().getAbsolutePath());
        });

        JButton nextButton = new JButton("Next");
        nextButton.getAccessibleContext().setAccessibleName("Analyze the input file and list the available conversions");
        nextButton.addActionListener(e -> onNext());

        gbc.gridx = 0; gbc.gridy = 0; gbc.weightx = 0;
        inputPanel.add(inputLabel, gbc);
        gbc.gridx = 1; gbc.weightx = 1;
        inputPanel.add(inputFileField, gbc);
        gbc.gridx = 2; gbc.weightx = 0;
        inputPanel.add(browseInput, gbc);

        gbc.gridx = 0; gbc.gridy = 1;
        inputPanel.add(outputLabel, gbc);
        gbc.gridx = 1; gbc.weightx = 1;
        inputPanel.add(outputFolderField, gbc);
        gbc.gridx = 2; gbc.weightx = 0;
        inputPanel.add(browseOutput, gbc);

        gbc.gridx = 1; gbc.gridy = 2;
        JPanel nextPanel = new JPanel(new FlowLayout(FlowLayout.LEFT));
        nextPanel.add(nextButton);
        inputPanel.add(nextPanel, gbc);

        // drag-and-drop of a file on the input panel
        inputPanel.setDropTarget(new DropTarget(inputPanel, DnDConstants.ACTION_COPY,
            new DropTargetAdapter() {
                @Override
                public void drop(DropTargetDropEvent dtde) {
                    acceptFileDrop(dtde, inputFileField);
                }
            }));
        frame.setDropTarget(new DropTarget(frame, DnDConstants.ACTION_COPY,
            new DropTargetAdapter() {
                @Override
                public void drop(DropTargetDropEvent dtde) {
                    acceptFileDrop(dtde, inputFileField);
                }
            }));

        return inputPanel;
    }

    @SuppressWarnings("unchecked")
    private static void acceptFileDrop(DropTargetDropEvent dtde, JTextField field) {
        try {
            dtde.acceptDrop(DnDConstants.ACTION_COPY);
            List<File> files = (List<File>) dtde.getTransferable().getTransferData(DataFlavor.javaFileListFlavor);
            if (files != null && !files.isEmpty())
                field.setText(files.get(0).getAbsolutePath());
            dtde.dropComplete(true);
        } catch (Exception e) {
            dtde.dropComplete(false);
        }
    }

    private JPanel buildWorkPanel() {
        workPanel = new JPanel(new BorderLayout(5, 5));
        workPanel.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));

        scriptListModel = new DefaultListModel<>();
        scriptList = new JList<>(scriptListModel);
        scriptList.setCellRenderer(new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(JList<?> list, Object value, int index,
                    boolean isSelected, boolean cellHasFocus) {
                ScriptDef s = (ScriptDef) value;
                String text = (s.nicename != null && !s.nicename.isEmpty() ? s.nicename : s.id)
                        + "  (" + s.id + ")";
                return super.getListCellRendererComponent(list, text, index, isSelected, cellHasFocus);
            }
        });
        scriptList.getAccessibleContext().setAccessibleName("List of available conversions");
        scriptList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        scriptList.addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                ScriptDef selected = scriptList.getSelectedValue();
                if (selected != null && selected != selectedScript)
                    buildForm(selected);
            }
        });
        JPanel listPanel = new JPanel(new BorderLayout(5, 5));
        JLabel listLabel = new JLabel("Available conversions:");
        listLabel.setLabelFor(scriptList);
        listPanel.add(listLabel, BorderLayout.NORTH);
        listPanel.add(new JScrollPane(scriptList), BorderLayout.CENTER);

        formPanel = new JPanel(new BorderLayout());
        JScrollPane formScroll = new JScrollPane(formPanel);
        formScroll.getAccessibleContext().setAccessibleName("Conversion form");

        JSplitPane workSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, listPanel, formScroll);
        workSplit.setResizeWeight(0.3);
        workSplit.setDividerLocation(250);
        workPanel.add(workSplit, BorderLayout.CENTER);
        return workPanel;
    }

    // ------------------------------------------------------------------
    // States
    // ------------------------------------------------------------------

    private void showInputSelection() {
        topPanel.setVisible(false);
        convertButton.setVisible(false);
        cards.show(centerPanel, "input");
    }

    private void showProgressOnly() {
        topPanel.setVisible(true);
        cards.show(centerPanel, "work");
        formPanel.removeAll();
        JLabel label = new JLabel("The conversion is running...", SwingConstants.CENTER);
        formPanel.add(label, BorderLayout.NORTH);
        formPanel.revalidate();
        formPanel.repaint();
    }

    private void onNext() {
        String path = inputFileField.getText().trim();
        if (path.isEmpty()) {
            JOptionPane.showMessageDialog(frame, "Please select an input file.", "No input file",
                JOptionPane.WARNING_MESSAGE);
            return;
        }
        inputFile = new File(path);
        if (!inputFile.isFile()) {
            JOptionPane.showMessageDialog(frame, "The file does not exist: " + path, "Invalid input file",
                JOptionPane.WARNING_MESSAGE);
            return;
        }
        String out = outputFolderField.getText().trim();
        if (out.isEmpty()) {
            JOptionPane.showMessageDialog(frame, "Please select an output folder.", "No output folder",
                JOptionPane.WARNING_MESSAGE);
            return;
        }
        ensureDefinitionsLoaded(new Runnable() {
            public void run() {
                proceedWithInputFile();
            }
        });
    }

    private void proceedWithInputFile() {
        if (allScripts == null)
            return;
        inputKind = UserDataStore.detectInputKind(inputFile);
        if (!inputKind.isSupported()) {
            JOptionPane.showMessageDialog(frame,
                "The format of the selected file is not supported:\n" + inputFile.getName(),
                "Unsupported file format", JOptionPane.WARNING_MESSAGE);
            if (convertCommand)
                closeWindowWithExit(1);
            return;
        }
        matchingScripts = UserDataStore.filterScripts(allScripts, inputKind);
        if (matchingScripts.isEmpty()) {
            JOptionPane.showMessageDialog(frame,
                "No conversion script is available for this file format (" + inputKind.label + ").",
                "No script available", JOptionPane.WARNING_MESSAGE);
            if (convertCommand)
                closeWindowWithExit(1);
            return;
        }
        showScriptSelection();
        if (cliScriptId != null) {
            ScriptDef match = null;
            for (ScriptDef s : matchingScripts)
                if (s.id.equals(cliScriptId))
                    match = s;
            if (match == null) {
                JOptionPane.showMessageDialog(frame,
                    "The script '" + cliScriptId + "' cannot take the selected file as input.",
                    "Script not available for this file", JOptionPane.ERROR_MESSAGE);
                closeWindowWithExit(1);
                return;
            }
            scriptList.setSelectedValue(match, true);
            if (cliRun)
                startConversion();
        }
    }

    private void showScriptSelection() {
        topPanel.setVisible(true);
        updateProgressLabel("Select a conversion script");
        scriptListModel.clear();
        for (ScriptDef s : matchingScripts)
            scriptListModel.addElement(s);
        cards.show(centerPanel, "work");
        formPanel.removeAll();
        selectedScript = null;
        optionEditors.clear();
        portFields.clear();
        convertButton.setVisible(false);
        formPanel.revalidate();
        formPanel.repaint();
    }

    // ------------------------------------------------------------------
    // Conversion form
    // ------------------------------------------------------------------

    private void buildForm(ScriptDef script) {
        selectedScript = script;
        formPanel.removeAll();
        optionEditors.clear();
        portFields.clear();

        JPanel portsPanel = new JPanel(new GridBagLayout());
        portsPanel.setBorder(BorderFactory.createTitledBorder("Inputs and outputs"));
        int row = 0;
        // the source input and the result output always come first
        PortDef source = script.getInput("source");
        if (source != null)
            row = addPortRow(portsPanel, row, source, true);
        PortDef result = script.getOutput("result");
        if (result != null)
            row = addPortRow(portsPanel, row, result, false);
        for (PortDef in : script.inputs)
            if (!"source".equals(in.name))
                row = addPortRow(portsPanel, row, in, true);
        for (PortDef out : script.outputs)
            if (!"result".equals(out.name))
                row = addPortRow(portsPanel, row, out, false);

        JTabbedPane optionsTabs = buildOptionsTabs(script);

        formPanel.add(portsPanel, BorderLayout.NORTH);
        formPanel.add(optionsTabs, BorderLayout.CENTER);
        formPanel.revalidate();
        formPanel.repaint();
        convertButton.setVisible(true);
        updateConvertEnabled();
    }

    private int addPortRow(JPanel portsPanel, int row, PortDef port, boolean isInput) {
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(2, 4, 2, 4);
        gbc.fill = GridBagConstraints.HORIZONTAL;
        String labelText = port.nicename != null && !port.nicename.isEmpty() ? port.nicename : port.name;
        JLabel label = new JLabel(labelText + (port.required ? " *" : "") + ":");
        JTextField field = new JTextField(30);
        field.getAccessibleContext().setAccessibleName(labelText);
        label.setLabelFor(field);
        if (port.desc != null && !port.desc.isEmpty()) {
            label.setToolTipText(port.desc);
            field.setToolTipText(port.desc);
        }
        // only the result output port is configurable for now
        boolean configurable = isInput || "result".equals(port.name);
        field.setEditable(configurable);
        if (!configurable)
            field.setEnabled(false);
        // prefill
        if (isInput && "source".equals(port.name) && inputFile != null)
            field.setText(inputFile.getAbsolutePath());
        else if (!isInput && "result".equals(port.name)) {
            if (cliOptions != null && cliOptions.containsKey("result"))
                field.setText(cliOptions.get("result").get(0));
            else if (outputFolderField.getText().trim().length() > 0)
                field.setText(outputFolderField.getText().trim());
            else
                field.setText(UserSettings.getInstance().getDefaultResultFolder().getAbsolutePath());
        }
        if (cliOptions != null && cliOptions.containsKey(port.name) && isInput && !"source".equals(port.name))
            field.setText(cliOptions.get(port.name).get(0));
        if (configurable)
            portFields.put(port.name, field);

        JButton browse = new JButton("Browse...");
        browse.setEnabled(configurable);
        final boolean directoriesOnly = !isInput || "result".equals(port.name);
        browse.addActionListener(e -> {
            JFileChooser chooser = new JFileChooser();
            chooser.setFileSelectionMode(directoriesOnly ? JFileChooser.DIRECTORIES_ONLY
                                                          : JFileChooser.FILES_AND_DIRECTORIES);
            if (field.getText().trim().length() > 0)
                chooser.setSelectedFile(new File(field.getText().trim()));
            if (chooser.showOpenDialog(frame) == JFileChooser.APPROVE_OPTION)
                field.setText(chooser.getSelectedFile().getAbsolutePath());
        });

        gbc.gridx = 0; gbc.gridy = row; gbc.weightx = 0;
        portsPanel.add(label, gbc);
        gbc.gridx = 1; gbc.weightx = 1;
        portsPanel.add(field, gbc);
        gbc.gridx = 2; gbc.weightx = 0;
        portsPanel.add(browse, gbc);
        return row + 1;
    }

    private JTabbedPane buildOptionsTabs(ScriptDef script) {
        // group options by their first word; words shared by several options get
        // their own tab, the others go to the "General options" tab
        Map<String, List<OptionDef>> groups = new LinkedHashMap<>();
        Map<String, Integer> wordCounts = new LinkedHashMap<>();
        for (OptionDef o : script.options) {
            String word = firstWord(o.name);
            Integer c = wordCounts.get(word);
            wordCounts.put(word, c == null ? 1 : c + 1);
        }
        List<String> tabOrder = new ArrayList<>();
        for (OptionDef o : script.options) {
            String word = firstWord(o.name);
            String tab = wordCounts.get(word) > 1 ? capitalize(word) : "General options";
            if (!groups.containsKey(tab)) {
                groups.put(tab, new ArrayList<OptionDef>());
                tabOrder.add(tab);
            }
            groups.get(tab).add(o);
        }
        // "General options" first
        List<String> ordered = new ArrayList<>();
        if (groups.containsKey("General options"))
            ordered.add("General options");
        for (String t : tabOrder)
            if (!"General options".equals(t))
                ordered.add(t);

        JTabbedPane tabs = new JTabbedPane();
        Map<String, String> scriptDefaults = UserSettings.getInstance().getScriptDefaultOptions(script.id);
        for (String tab : ordered) {
            JPanel panel = new JPanel(new GridBagLayout());
            panel.setBorder(BorderFactory.createEmptyBorder(5, 5, 5, 5));
            int row = 0;
            for (OptionDef option : groups.get(tab)) {
                row = addOptionRow(panel, row, script, option, scriptDefaults);
            }
            // filler
            GridBagConstraints gbc = new GridBagConstraints();
            gbc.gridx = 0; gbc.gridy = row; gbc.weighty = 1;
            panel.add(Box.createVerticalGlue(), gbc);
            tabs.addTab(tab, new JScrollPane(panel));
        }
        return tabs;
    }

    private int addOptionRow(JPanel panel, int row, ScriptDef script, OptionDef option,
            Map<String, String> scriptDefaults) {
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(2, 4, 2, 4);
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.anchor = GridBagConstraints.WEST;

        String labelText = option.nicename != null && !option.nicename.isEmpty() ? option.nicename : option.name;
        JLabel label = new JLabel(labelText + (option.required ? " *" : "") + ":");
        JComponent editor = FormFields.createEditor(option.type, option.defaultValue, datatypes);
        editor.getAccessibleContext().setAccessibleName(labelText);
        label.setLabelFor(editor);
        if (option.desc != null && !option.desc.isEmpty()) {
            label.setToolTipText(option.desc);
            editor.setToolTipText(option.desc);
        }
        // prefill: script default settings, then command line values (take precedence)
        if (scriptDefaults.containsKey(option.name))
            FormFields.setValue(editor, scriptDefaults.get(option.name));
        if (cliOptions != null && cliOptions.containsKey(option.name))
            FormFields.setValue(editor, cliOptions.get(option.name).get(0));

        optionEditors.put(option.name, editor);
        FormFields.addChangeListener(editor, this::updateConvertEnabled);

        gbc.gridx = 0; gbc.gridy = row; gbc.weightx = 0;
        panel.add(label, gbc);
        gbc.gridx = 1; gbc.weightx = 1;
        panel.add(editor, gbc);
        return row + 1;
    }

    private static String firstWord(String name) {
        if (name == null)
            return "";
        int dash = name.indexOf('-');
        return dash > 0 ? name.substring(0, dash) : name;
    }

    private static String capitalize(String word) {
        if (word == null || word.isEmpty())
            return word;
        return Character.toUpperCase(word.charAt(0)) + word.substring(1);
    }

    private void updateConvertEnabled() {
        boolean enabled = selectedScript != null && !running;
        if (enabled) {
            for (PortDef in : selectedScript.inputs)
                if (in.required) {
                    JTextField f = portFields.get(in.name);
                    if (f == null || f.getText().trim().isEmpty())
                        enabled = false;
                }
            if (enabled)
                for (OptionDef o : selectedScript.options)
                    if (o.required) {
                        JComponent editor = optionEditors.get(o.name);
                        if (editor == null || !FormFields.hasValue(editor))
                            enabled = false;
                    }
        }
        convertButton.setEnabled(enabled);
    }

    private void setFormEditable(boolean editable) {
        for (JTextField f : portFields.values())
            f.setEditable(editable && f.isEnabled());
        for (JComponent editor : optionEditors.values())
            FormFields.setEditable(editor, editable);
        scriptList.setEnabled(editable);
        running = !editable;
        updateConvertEnabled();
    }

    private Map<String, List<String>> collectOptions() {
        Map<String, List<String>> options = new LinkedHashMap<>();
        for (Map.Entry<String, JTextField> e : portFields.entrySet()) {
            String value = e.getValue().getText().trim();
            if (!value.isEmpty()) {
                List<String> list = new ArrayList<>();
                list.add(value);
                options.put(e.getKey(), list);
            }
        }
        if (!options.containsKey("result")) {
            List<String> list = new ArrayList<>();
            list.add(UserSettings.getInstance().getDefaultResultFolder().getAbsolutePath());
            options.put("result", list);
        }
        for (Map.Entry<String, JComponent> e : optionEditors.entrySet()) {
            String value = FormFields.getValue(e.getValue());
            if (!value.isEmpty()) {
                List<String> list = new ArrayList<>();
                list.add(value);
                options.put(e.getKey(), list);
            }
        }
        return options;
    }

    // ------------------------------------------------------------------
    // Definitions loading (cached scripts.xml / datatypes.xml)
    // ------------------------------------------------------------------

    private void ensureDefinitionsLoaded(final Runnable after) {
        if (allScripts != null) {
            if (after != null)
                SwingUtilities.invokeLater(after);
            return;
        }
        updateProgressLabel("Loading scripts and datatypes definitions...");
        new SwingWorker<Void, Void>() {
            @Override
            protected Void doInBackground() throws Exception {
                String scriptsXml = UserDataStore.getScriptsXml();
                String datatypesXml = UserDataStore.getDatatypesXml();
                allScripts = UserDataStore.parseScripts(scriptsXml);
                datatypes = UserDataStore.parseDatatypes(datatypesXml);
                return null;
            }
            @Override
            protected void done() {
                try {
                    get();
                } catch (Exception e) {
                    logMessage("Could not load the scripts definitions: " + e.getMessage());
                }
                if (after != null)
                    after.run();
            }
        }.execute();
    }

    // ------------------------------------------------------------------
    // Settings
    // ------------------------------------------------------------------

    private void openSettings() {
        new UserSettingsWindow(frame, new Runnable() {
            public void run() {
                onSettingsClosed();
            }
        });
    }

    private void onSettingsClosed() {
        // reload the caches and the script list
        try {
            allScripts = UserDataStore.parseScripts(UserDataStore.getScriptsXml());
            datatypes = UserDataStore.parseDatatypes(UserDataStore.getDatatypesXml());
        } catch (Exception e) {
            logMessage("Could not reload the scripts definitions: " + e.getMessage());
            return;
        }
        if (inputFile == null)
            return;
        matchingScripts = UserDataStore.filterScripts(allScripts, inputKind);
        if (selectedScript != null && !containsScript(matchingScripts, selectedScript.id)) {
            JOptionPane.showMessageDialog(frame,
                "The script '" + selectedScript.id + "' is not available anymore.",
                "Script not available", JOptionPane.WARNING_MESSAGE);
            selectedScript = null;
        }
        if (matchingScripts.isEmpty()) {
            JOptionPane.showMessageDialog(frame,
                "No conversion script is available anymore for the selected file.",
                "No script available", JOptionPane.WARNING_MESSAGE);
            showInputSelection();
            return;
        }
        // refresh the list, keeping the selection when still available
        String selectedId = selectedScript != null ? selectedScript.id : null;
        scriptListModel.clear();
        for (ScriptDef s : matchingScripts)
            scriptListModel.addElement(s);
        if (selectedId != null) {
            for (ScriptDef s : matchingScripts)
                if (s.id.equals(selectedId))
                    scriptList.setSelectedValue(s, true);
        } else {
            formPanel.removeAll();
            formPanel.revalidate();
            formPanel.repaint();
            convertButton.setVisible(false);
        }
    }

    private static boolean containsScript(List<ScriptDef> scripts, String id) {
        for (ScriptDef s : scripts)
            if (s.id.equals(id))
                return true;
        return false;
    }

    // ------------------------------------------------------------------
    // Conversion
    // ------------------------------------------------------------------

    private void startConversion() {
        if (selectedScript == null || running)
            return;
        // required fields must be filled
        for (PortDef in : selectedScript.inputs)
            if (in.required) {
                JTextField f = portFields.get(in.name);
                if (f == null || f.getText().trim().isEmpty()) {
                    JOptionPane.showMessageDialog(frame,
                        "The field '" + in.name + "' is required.", "Missing required input",
                        JOptionPane.WARNING_MESSAGE);
                    return;
                }
            }
        for (OptionDef o : selectedScript.options)
            if (o.required) {
                JComponent editor = optionEditors.get(o.name);
                if (editor == null || !FormFields.hasValue(editor)) {
                    JOptionPane.showMessageDialog(frame,
                        "The option '" + o.name + "' is required.", "Missing required option",
                        JOptionPane.WARNING_MESSAGE);
                    return;
                }
            }
        Map<String, List<String>> options = collectOptions();
        setFormEditable(false);
        convertButton.setEnabled(false);
        startAsyncTask(selectedScript.id, options);
    }

    private void toggleDetails() {
        setDetailsVisible(!logScrollPane.isVisible());
    }

    private void setDetailsVisible(boolean visible) {
        logScrollPane.setVisible(visible);
        if (visible)
            mainSplit.setDividerLocation(0.7);
        mainSplit.revalidate();
    }

    private void cancelTask() {
        if (worker != null && !worker.isDone()) {
            cancelled.set(true);
            worker.cancel(true);
            logMessage("Task cancelled by user");
            cancelButton.setEnabled(false);
            if (!oneshot) {
                // in the full GUI the cancel button cancels the conversion and closes the window
                closeWindowWithExit(2);
            }
        } else {
            closeWindowWithExit(exitCode);
        }
    }

    private void closeWindow() {
        if (worker != null && !worker.isDone()) {
            cancelled.set(true);
            worker.cancel(true);
            exitCode = 2;
        }
        frame.dispose();
        System.exit(exitCode);
    }

    private void closeWindowWithExit(int code) {
        exitCode = code;
        frame.dispose();
        System.exit(code);
    }

    private void logMessage(String message) {
        SwingUtilities.invokeLater(() -> {
            logTextArea.append(message + "\n");
            logTextArea.setCaretPosition(logTextArea.getDocument().getLength());
        });
    }

    private void updateProgressLabel(String message) {
        String oldMessage = progressLabel.getText();
        if (!message.equals(oldMessage)) {
            progressLabel.setText(message);
            AccessibleContext ctx = progressLabel.getAccessibleContext();
            ctx.firePropertyChange(AccessibleContext.ACCESSIBLE_NAME_PROPERTY, oldMessage, message);
        }
    }

    private void updateProgress(int value, String message) {
        SwingUtilities.invokeLater(() -> {
            progressBar.setValue(value);
            progressLabel.requestFocusInWindow();
            updateProgressLabel(message);
        });
    }

    private void startAsyncTask(String script, Map<String, List<String>> options) {
        worker = new SwingWorker<Void, String>() {

            @Override
            protected Void doInBackground() throws Exception {
                final int[] choice = new int[] { JOptionPane.NO_OPTION };
                // Redirect stdout and stderr to logMessage
                System.setOut(new java.io.PrintStream(new java.io.OutputStream() {
                    private StringBuilder sb = new StringBuilder();
                    @Override
                    public void write(int b) {
                        sb.append((char) b);
                        if ((char) b == '\n') {
                            logMessage(sb.toString().trim());
                            sb = new StringBuilder();
                        }
                    }
                }));
                System.setErr(new java.io.PrintStream(new java.io.OutputStream() {
                    private StringBuilder sb = new StringBuilder();
                    @Override
                    public void write(int b) {
                        sb.append((char) b);
                        if ((char) b == '\n') {
                            logMessage("[ERROR] " + sb.toString().trim());
                            sb = new StringBuilder();
                        }
                    }
                }));
                logMessage("Starting job for script : " + script + " with options: ");
                for (Map.Entry<String, List<String>> entry : options.entrySet())
                    logMessage("--" + entry.getKey() + " = " + entry.getValue());
                updateProgress(0, "Starting conversion ... ");
                CommandLineJob job = null;
                try {
                    job = SimpleAPI.getInstanceForScript(script, options).startJob(script, options);
                } catch (IllegalArgumentException e) {
                    System.err.println(e.getMessage());
                    System.exit(1);
                } catch (FileNotFoundException | URISyntaxException e) {
                    System.err.println("File does not exist: " + e.getMessage());
                    System.exit(1);
                }
                boolean finished = false;
                String lastMessage = "";
                while (!finished && !cancelled.get()) {
                    for (MessageQueueItem mqi : job.getNewMessagesQueueItem()) {
                        logMessage(mqi.toString(true));
                        if (mqi.getLevel() < 1 && mqi.toString(false).length() > 0)
                            lastMessage = mqi.toString(false);
                    }
                    if (job.isProgressUpdated()) {
                        int i = (int) (job.getUpdatedProgress() * 100);
                        updateProgress(i, lastMessage);
                    }
                    switch (job.getStatus()) {
                    case SUCCESS:
                        updateProgress(100, "Job finished with status: " + job.getStatus());
                        finished = true;
                        break;
                    case FAIL:
                    case ERROR:
                        updateProgress(100, "Job finished with status: " + job.getStatus());
                        finished = true;
                        String logFilePath = job.getLogFile();
                        if (logFilePath.startsWith("file:")) {
                            try {
                                logFilePath = new File(new URL(logFilePath).toURI()).getAbsolutePath();
                            } catch (Exception e) {
                                logMessage("Unable to convert log file URL to path: " + e.getMessage());
                            }
                        }
                        String message = "The conversion failed.\r\n" +
                                 "Do you want to open the conversion log file?\r\n" +
                                 "(Please send those logs after review to the DAISY Pipeline team if you need additional troubleshooting.)";
                        choice[0] = JOptionPane.showConfirmDialog(
                            frame,
                            message,
                            "Conversion failed",
                            JOptionPane.YES_NO_OPTION,
                            JOptionPane.ERROR_MESSAGE
                        );
                        if (choice[0] == JOptionPane.YES_OPTION) {
                            if (!logFilePath.endsWith(".txt")) {
                                File originalLogFile = new File(logFilePath);
                                File txtLogFile = new File(logFilePath + ".txt");
                                try {
                                    Files.copy(originalLogFile.toPath(), txtLogFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
                                    logFilePath = txtLogFile.getAbsolutePath();
                                } catch (java.io.IOException e) {
                                    logMessage("Unable to copy log file to .txt: " + e.getMessage());
                                }
                            }
                            logMessage("Opening log file: " + logFilePath);
                            if (logFilePath == null || logFilePath.trim().isEmpty()) {
                                logMessage("No log file path was provided by the job.");
                                break;
                            }
                            File logFile = new File(logFilePath);
                            if (!logFile.exists()) {
                                logMessage("Log file not found: " + logFilePath);
                                break;
                            }
                            if (!Desktop.isDesktopSupported()) {
                                logMessage("Desktop integration is not supported on this system.");
                                break;
                            }
                            try {
                                Desktop desktop = Desktop.getDesktop();
                                if (desktop.isSupported(Desktop.Action.EDIT)) {
                                    desktop.edit(logFile);
                                } else if (desktop.isSupported(Desktop.Action.OPEN)) {
                                    desktop.open(logFile);
                                } else {
                                    logMessage("No supported desktop action to open log file: " + logFilePath);
                                }
                            } catch (java.io.IOException e) {
                                logMessage("Unable to open log file: " + e.getMessage());
                            }
                        }
                        throw new RuntimeException("Job failed with status: " + job.getStatus());
                    case IDLE:
                    case RUNNING:
                    default:
                        Thread.sleep(1000);
                    }
                }
                if (cancelled.get()) {
                    logMessage("Task was cancelled");
                    updateProgress(100, "Conversion cancelled");
                    return null;
                }
                updateProgress(100, "Conversion completed successfully");
                return null;
            }

            @Override
            protected void process(List<String> chunks) {
                for (String message : chunks)
                    logMessage(message);
            }

            @Override
            protected void done() {
                cancelButton.setEnabled(true);
                if (cancelled.get() || isCancelled()) {
                    exitCode = 2; // Task was cancelled by user
                } else {
                    try {
                        get(); // Check if there was an exception
                        exitCode = 0; // Success
                    } catch (Exception e) {
                        exitCode = 1; // Error occurred
                        logMessage("Task failed: " + e.getMessage());
                    }
                }
                if (oneshot) {
                    cancelButton.setEnabled(false);
                    // Schedule window to close after 3 seconds with appropriate exit code
                    Timer timer = new Timer(3000, e -> {
                        frame.dispose();
                        System.exit(exitCode);
                    });
                    timer.setRepeats(false);
                    timer.start();
                } else {
                    // full GUI: keep the window open, re-enable the form
                    setFormEditable(true);
                    updateConvertEnabled();
                    if (cancelled.get())
                        closeWindowWithExit(2);
                }
            }
        };
        worker.execute();
    }
}
