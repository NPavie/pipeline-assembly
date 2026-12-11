package ui;

import javax.accessibility.AccessibleContext;
import javax.swing.*;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;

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
import java.io.OutputStream;
import java.io.PrintStream;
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
 * Single-window conversion UI operating across four distinct layout states:
 * <ul>
 *   <li>{@link State#INPUT_SELECTION}: compact file &amp; output folder selector with
 *       drag-and-drop ({@code pipeline2 ui});</li>
 *   <li>{@link State#CONFIGURE}: compact top script selector ({@link JComboBox}) above a
 *       full-width conversion form with ports and tabbed options;</li>
 *   <li>{@link State#RUNNING} / {@link State#FINISHED}: progress header on top, read-only
 *       conversion form in the center, and an expandable right-side {@code Details} log drawer
 *       that widens/restores the window within screen bounds;</li>
 *   <li>{@link State#ONESHOT_PROGRESS}: lightweight progress-only view
 *       ({@code pipeline2 ui &lt;script&gt; --source f --result d}) with progress on top,
 *       full-width log area in the center, and a {@code Cancel} button at the bottom.</li>
 * </ul>
 */
public class ConversionWindow {

    private enum State {
        INPUT_SELECTION,
        CONFIGURE,
        RUNNING,
        FINISHED,
        ONESHOT_PROGRESS
    }

    private static final Dimension INPUT_SIZE = new Dimension(640, 250);
    private static final Dimension INPUT_MIN_SIZE = new Dimension(520, 220);
    private static final Dimension CONFIGURE_SIZE = new Dimension(760, 620);
    private static final Dimension CONFIGURE_MIN_SIZE = new Dimension(620, 480);
    private static final Dimension ONESHOT_SIZE = new Dimension(640, 420);
    private static final Dimension ONESHOT_MIN_SIZE = new Dimension(480, 300);
    private static final int LOG_DRAWER_WIDTH = 420;
    private static final int MIN_LOG_DRAWER_WIDTH = 280;
    private static final int MIN_FORM_WIDTH_WHEN_EXPANDED = 420;

    private final boolean oneshot;

    private JFrame frame;
    private JPanel topPanel;
    private JProgressBar progressBar;
    private JLabel progressLabel;

    private JPanel bodyPanel;
    private JPanel centerPanel;
    private CardLayout cards;

    // Input selection card
    private JPanel inputPanel;
    private JTextField inputFileField;
    private JTextField outputFolderField;
    private JLabel inputStatusLabel;

    // Configure / Running work card
    private JPanel workPanel;
    private JComboBox<ScriptDef> scriptCombo;
    private DefaultComboBoxModel<ScriptDef> scriptComboModel;
    private JButton changeFileButton;
    private JLabel scriptDescriptionLabel;
    private JPanel formPanel;
    private boolean updatingScriptCombo = false;

    // Log drawer / one-shot log
    private JPanel logDrawerPanel;
    private JScrollPane logScrollPane;
    private JTextArea logTextArea;
    private JSplitPane detailsSplitPane;
    private boolean detailsVisible = false;
    private int collapsedWidth = -1;

    // Bottom bar
    private JPanel bottomBarContainer;
    private JPanel buttonBar;
    private JButton detailsButton;
    private JButton settingsButton;
    private JButton nextButton;
    private JButton convertButton;
    private JButton cancelButton;

    // Runtime & job state
    private State state;
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private SwingWorker<Void, String> worker;
    private int exitCode = 0;
    private boolean running = false;
    private boolean streamsRedirected = false;

    // Form & definitions state
    private File inputFile;
    private InputKind inputKind;
    private List<ScriptDef> allScripts;
    private Map<String, DatatypeDef> datatypes;
    private boolean loadingDefinitions = false;
    private Runnable pendingAfterDefinitions;
    private List<ScriptDef> matchingScripts = new ArrayList<>();
    private ScriptDef selectedScript;
    private final Map<String, JComponent> optionEditors = new LinkedHashMap<>();
    private final Map<String, JTextField> portFields = new LinkedHashMap<>();
    private final List<JButton> portBrowseButtons = new ArrayList<>();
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
        showInputSelection(true);
        frame.setVisible(true);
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
        applyState(State.ONESHOT_PROGRESS);
        frame.setVisible(true);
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
        if (cliOptions.containsKey("result"))
            outputFolderField.setText(cliOptions.get("result").get(0));
        inputFileField.setText(file != null ? file.getAbsolutePath() : "");
        showInputSelection(true);
        frame.setVisible(true);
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

        // Progress header (NORTH) — only shown in RUNNING, FINISHED, ONESHOT_PROGRESS
        progressBar = new JProgressBar(0, 100);
        progressBar.setValue(0);
        progressBar.setStringPainted(true);

        progressLabel = new LiveJLabel("Initializing...", SwingConstants.CENTER);
        progressLabel.setLabelFor(progressBar);
        progressLabel.setFocusable(true);
        progressLabel.setRequestFocusEnabled(true);
        progressLabel.getAccessibleContext().setAccessibleName("Conversion progress");

        topPanel = new JPanel(new BorderLayout(0, 6));
        topPanel.setBorder(BorderFactory.createEmptyBorder(10, 12, 8, 12));
        topPanel.add(progressLabel, BorderLayout.NORTH);
        topPanel.add(progressBar, BorderLayout.CENTER);
        topPanel.setVisible(false);

        // Log area & right-side drawer wrapper
        logTextArea = new JTextArea();
        logTextArea.setEditable(false);
        logTextArea.setLineWrap(true);
        logTextArea.setWrapStyleWord(true);
        logTextArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        logTextArea.getAccessibleContext().setAccessibleName("Conversion log");

        logScrollPane = new JScrollPane(logTextArea,
            JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED,
            JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        logScrollPane.getVerticalScrollBar().setUnitIncrement(16);

        logDrawerPanel = new JPanel(new BorderLayout(0, 4));
        logDrawerPanel.setBorder(BorderFactory.createEmptyBorder(10, 6, 8, 12));
        logDrawerPanel.setPreferredSize(new Dimension(LOG_DRAWER_WIDTH, 400));
        logDrawerPanel.setMinimumSize(new Dimension(MIN_LOG_DRAWER_WIDTH, 200));
        JLabel logHeader = new JLabel("Conversion log");
        logHeader.setFont(logHeader.getFont().deriveFont(Font.BOLD));
        logHeader.setLabelFor(logTextArea);
        logDrawerPanel.add(logHeader, BorderLayout.NORTH);
        logDrawerPanel.add(logScrollPane, BorderLayout.CENTER);

        // Center cards (input selection & work form)
        cards = new CardLayout();
        centerPanel = new JPanel(cards);
        centerPanel.add(buildInputPanel(), "input");
        centerPanel.add(buildWorkPanel(), "work");

        // Dynamic body container (holds centerPanel alone, split pane when Details is open,
        // or logScrollPane directly in ONESHOT_PROGRESS)
        bodyPanel = new JPanel(new BorderLayout());

        // Bottom button bar
        detailsButton = new JButton("Details >>");
        detailsButton.getAccessibleContext().setAccessibleName("Show conversion log details");
        detailsButton.addActionListener(e -> toggleDetails());

        settingsButton = new JButton("Settings");
        settingsButton.getAccessibleContext().setAccessibleName("Open the settings dialog");
        settingsButton.addActionListener(e -> openSettings());

        nextButton = new JButton("Next");
        nextButton.getAccessibleContext().setAccessibleName("Analyze the input file and list the available conversions");
        nextButton.addActionListener(e -> onNext());

        convertButton = new JButton("Convert");
        convertButton.getAccessibleContext().setAccessibleName("Start the conversion");
        convertButton.addActionListener(e -> startConversion());

        cancelButton = new JButton("Cancel");
        cancelButton.getAccessibleContext().setAccessibleName("Cancel or close the conversion window");
        cancelButton.addActionListener(e -> cancelTask());

        buttonBar = new JPanel(new FlowLayout(oneshot ? FlowLayout.CENTER : FlowLayout.RIGHT, 8, 8));
        buttonBar.add(detailsButton);
        buttonBar.add(settingsButton);
        buttonBar.add(nextButton);
        buttonBar.add(convertButton);
        buttonBar.add(cancelButton);

        bottomBarContainer = new JPanel(new BorderLayout());
        bottomBarContainer.add(new JSeparator(), BorderLayout.NORTH);
        bottomBarContainer.add(buttonBar, BorderLayout.CENTER);

        frame.setLayout(new BorderLayout());
        frame.add(topPanel, BorderLayout.NORTH);
        frame.add(bodyPanel, BorderLayout.CENTER);
        frame.add(bottomBarContainer, BorderLayout.SOUTH);
    }

    private JPanel buildInputPanel() {
        JPanel outer = new JPanel(new BorderLayout(0, 8));
        outer.setBorder(BorderFactory.createEmptyBorder(14, 16, 10, 16));

        inputPanel = new JPanel(new GridBagLayout());
        inputPanel.setBorder(BorderFactory.createTitledBorder("Drop a file here or browse to select a document"));

        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(6, 8, 6, 8);
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.anchor = GridBagConstraints.WEST;

        JLabel inputLabel = new JLabel("Input file:");
        inputFileField = new JTextField(36);
        inputFileField.getAccessibleContext().setAccessibleName("Input file to convert");
        inputLabel.setLabelFor(inputFileField);

        JButton browseInput = new JButton("Browse...");
        browseInput.getAccessibleContext().setAccessibleName("Browse for input file");
        browseInput.addActionListener(e -> {
            JFileChooser chooser = new JFileChooser();
            chooser.setDialogTitle("Select the input file");
            if (inputFileField.getText().trim().length() > 0)
                chooser.setSelectedFile(new File(inputFileField.getText().trim()));
            if (chooser.showOpenDialog(frame) == JFileChooser.APPROVE_OPTION) {
                inputFile = chooser.getSelectedFile();
                inputFileField.setText(inputFile.getAbsolutePath());
            }
        });

        JLabel outputLabel = new JLabel("Output folder:");
        outputFolderField = new JTextField(36);
        outputFolderField.getAccessibleContext().setAccessibleName("Output folder for conversion results");
        outputLabel.setLabelFor(outputFolderField);
        outputFolderField.setText(UserSettings.getInstance().getDefaultResultFolder().getAbsolutePath());

        JButton browseOutput = new JButton("Browse...");
        browseOutput.getAccessibleContext().setAccessibleName("Browse for output folder");
        browseOutput.addActionListener(e -> {
            JFileChooser chooser = new JFileChooser();
            chooser.setDialogTitle("Select the output folder");
            chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
            if (outputFolderField.getText().trim().length() > 0)
                chooser.setSelectedFile(new File(outputFolderField.getText().trim()));
            if (chooser.showOpenDialog(frame) == JFileChooser.APPROVE_OPTION)
                outputFolderField.setText(chooser.getSelectedFile().getAbsolutePath());
        });

        gbc.gridx = 0; gbc.gridy = 0; gbc.weightx = 0;
        inputPanel.add(inputLabel, gbc);
        gbc.gridx = 1; gbc.weightx = 1;
        inputPanel.add(inputFileField, gbc);
        gbc.gridx = 2; gbc.weightx = 0;
        inputPanel.add(browseInput, gbc);

        gbc.gridx = 0; gbc.gridy = 1; gbc.weightx = 0;
        inputPanel.add(outputLabel, gbc);
        gbc.gridx = 1; gbc.weightx = 1;
        inputPanel.add(outputFolderField, gbc);
        gbc.gridx = 2; gbc.weightx = 0;
        inputPanel.add(browseOutput, gbc);

        inputStatusLabel = new JLabel(" ");
        Color muted = UIManager.getColor("Label.disabledForeground");
        if (muted != null)
            inputStatusLabel.setForeground(muted);
        inputStatusLabel.getAccessibleContext().setAccessibleName("Definition loading status");

        outer.add(inputPanel, BorderLayout.NORTH);
        outer.add(inputStatusLabel, BorderLayout.SOUTH);

        // Drag-and-drop support on the input panel and frame
        DropTargetAdapter dropAdapter = new DropTargetAdapter() {
            @Override
            public void drop(DropTargetDropEvent dtde) {
                if (state == State.INPUT_SELECTION)
                    acceptFileDrop(dtde, inputFileField);
                else
                    dtde.rejectDrop();
            }
        };
        inputPanel.setDropTarget(new DropTarget(inputPanel, DnDConstants.ACTION_COPY, dropAdapter));
        outer.setDropTarget(new DropTarget(outer, DnDConstants.ACTION_COPY, dropAdapter));
        frame.setDropTarget(new DropTarget(frame, DnDConstants.ACTION_COPY, dropAdapter));

        return outer;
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
        workPanel = new JPanel(new BorderLayout(0, 8));
        workPanel.setBorder(BorderFactory.createEmptyBorder(10, 12, 8, 12));

        // Compact top script selector bar (NORTH)
        scriptComboModel = new DefaultComboBoxModel<>();
        scriptCombo = new JComboBox<>(scriptComboModel);
        scriptCombo.setRenderer(new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(JList<?> list, Object value, int index,
                    boolean isSelected, boolean cellHasFocus) {
                String text = "";
                if (value instanceof ScriptDef) {
                    ScriptDef s = (ScriptDef) value;
                    text = (s.nicename != null && !s.nicename.isEmpty() ? s.nicename : s.id)
                            + "  (" + s.id + ")";
                }
                return super.getListCellRendererComponent(list, text, index, isSelected, cellHasFocus);
            }
        });
        scriptCombo.getAccessibleContext().setAccessibleName("Conversion script");
        scriptCombo.addActionListener(e -> {
            if (updatingScriptCombo)
                return;
            ScriptDef selected = (ScriptDef) scriptCombo.getSelectedItem();
            if (selected != null && selected != selectedScript) {
                if (state == State.FINISHED) {
                    applyState(State.CONFIGURE);
                }
                buildForm(selected);
            }
        });

        JLabel scriptLabel = new JLabel("Conversion:");
        scriptLabel.setLabelFor(scriptCombo);

        changeFileButton = new JButton("Change file...");
        changeFileButton.getAccessibleContext().setAccessibleName("Select a different input file");
        changeFileButton.addActionListener(e -> {
            cliScriptId = null;
            cliRun = false;
            convertCommand = false;
            showInputSelection(false);
        });

        JPanel selectorRow = new JPanel(new BorderLayout(8, 0));
        selectorRow.add(scriptLabel, BorderLayout.WEST);
        selectorRow.add(scriptCombo, BorderLayout.CENTER);
        selectorRow.add(changeFileButton, BorderLayout.EAST);

        scriptDescriptionLabel = new JLabel(" ");
        Color muted = UIManager.getColor("Label.disabledForeground");
        if (muted != null)
            scriptDescriptionLabel.setForeground(muted);
        scriptDescriptionLabel.setFont(scriptDescriptionLabel.getFont().deriveFont(
            Math.max(10f, scriptDescriptionLabel.getFont().getSize2D() - 1f)));

        JPanel scriptHeaderPanel = new JPanel(new BorderLayout(0, 4));
        scriptHeaderPanel.add(selectorRow, BorderLayout.NORTH);
        scriptHeaderPanel.add(scriptDescriptionLabel, BorderLayout.SOUTH);

        // Form container directly in workPanel CENTER (no outer JScrollPane!)
        formPanel = new JPanel(new BorderLayout(0, 8));

        workPanel.add(scriptHeaderPanel, BorderLayout.NORTH);
        workPanel.add(formPanel, BorderLayout.CENTER);
        return workPanel;
    }

    // ------------------------------------------------------------------
    // State machine & window sizing
    // ------------------------------------------------------------------

    private void applyState(State newState) {
        State previous = this.state;
        this.state = newState;

        switch (newState) {
        case INPUT_SELECTION:
            if (detailsVisible)
                setDetailsVisible(false);
            running = false;
            frame.setTitle("DAISY Pipeline 2");
            topPanel.setVisible(false);
            attachBodySingle(centerPanel);
            cards.show(centerPanel, "input");

            detailsButton.setVisible(false);
            settingsButton.setVisible(true);
            settingsButton.setEnabled(true);
            nextButton.setVisible(true);
            nextButton.setEnabled(true);
            convertButton.setVisible(false);
            cancelButton.setVisible(true);
            cancelButton.setEnabled(true);
            frame.getRootPane().setDefaultButton(nextButton);

            frame.setMinimumSize(INPUT_MIN_SIZE);
            if (previous == null || previous != State.INPUT_SELECTION) {
                resizeFrameCentered(INPUT_SIZE);
            }
            break;

        case CONFIGURE:
            if (detailsVisible)
                setDetailsVisible(false);
            running = false;
            frame.setTitle("DAISY Pipeline 2");
            topPanel.setVisible(false);
            attachBodySingle(centerPanel);
            cards.show(centerPanel, "work");
            setFormEditable(true);

            detailsButton.setVisible(false);
            settingsButton.setVisible(true);
            settingsButton.setEnabled(true);
            nextButton.setVisible(false);
            convertButton.setVisible(selectedScript != null);
            updateConvertEnabled();
            cancelButton.setVisible(true);
            cancelButton.setEnabled(true);
            frame.getRootPane().setDefaultButton(convertButton);

            frame.setMinimumSize(CONFIGURE_MIN_SIZE);
            if (previous == null || previous == State.INPUT_SELECTION) {
                resizeFrameCentered(CONFIGURE_SIZE);
            }
            break;

        case RUNNING:
            running = true;
            String scriptTitle = selectedScript != null
                ? (selectedScript.nicename != null && !selectedScript.nicename.isEmpty()
                    ? selectedScript.nicename : selectedScript.id)
                : "";
            frame.setTitle("Running " + scriptTitle);
            progressBar.setValue(0);
            updateProgressLabel("Initializing...");
            topPanel.setVisible(true);
            if (!detailsVisible) {
                attachBodySingle(centerPanel);
            }
            cards.show(centerPanel, "work");
            setFormEditable(false);

            convertButton.setVisible(false);
            nextButton.setVisible(false);
            detailsButton.setVisible(true);
            detailsButton.setEnabled(true);
            updateDetailsButtonText();
            settingsButton.setVisible(true);
            settingsButton.setEnabled(false);
            cancelButton.setVisible(true);
            cancelButton.setEnabled(true);
            frame.getRootPane().setDefaultButton(null);
            progressLabel.requestFocusInWindow();
            break;

        case FINISHED:
            running = false;
            topPanel.setVisible(true);
            setFormEditable(true);

            nextButton.setVisible(false);
            detailsButton.setVisible(true);
            detailsButton.setEnabled(true);
            updateDetailsButtonText();
            settingsButton.setVisible(true);
            settingsButton.setEnabled(true);
            convertButton.setVisible(selectedScript != null);
            updateConvertEnabled();
            cancelButton.setVisible(true);
            cancelButton.setEnabled(true);
            frame.getRootPane().setDefaultButton(convertButton);
            break;

        case ONESHOT_PROGRESS:
            running = true;
            frame.setTitle("Running " + cliScriptId);
            progressBar.setValue(0);
            updateProgressLabel("Initializing...");
            topPanel.setVisible(true);

            // Clean progress-only view: logScrollPane directly in bodyPanel
            JPanel oneshotLogWrapper = new JPanel(new BorderLayout());
            oneshotLogWrapper.setBorder(BorderFactory.createEmptyBorder(0, 12, 8, 12));
            oneshotLogWrapper.add(logScrollPane, BorderLayout.CENTER);
            attachBodySingle(oneshotLogWrapper);

            detailsButton.setVisible(false);
            settingsButton.setVisible(false);
            nextButton.setVisible(false);
            convertButton.setVisible(false);
            cancelButton.setVisible(true);
            cancelButton.setEnabled(true);
            frame.getRootPane().setDefaultButton(null);

            frame.setMinimumSize(ONESHOT_MIN_SIZE);
            resizeFrameCentered(ONESHOT_SIZE);
            break;
        }

        frame.revalidate();
        frame.repaint();
    }

    private void attachBodySingle(Component content) {
        bodyPanel.removeAll();
        detailsSplitPane = null;
        bodyPanel.add(content, BorderLayout.CENTER);
        bodyPanel.revalidate();
        bodyPanel.repaint();
    }

    private void resizeFrameCentered(Dimension desired) {
        if ((frame.getExtendedState() & Frame.MAXIMIZED_BOTH) != 0)
            return;
        Rectangle usable = getUsableScreenBounds(frame);
        int w = Math.min(desired.width, usable.width);
        int h = Math.min(desired.height, usable.height);
        int x = usable.x + Math.max(0, (usable.width - w) / 2);
        int y = usable.y + Math.max(0, (usable.height - h) / 2);
        frame.setBounds(x, y, w, h);
    }

    private static Rectangle getUsableScreenBounds(Window window) {
        GraphicsConfiguration gc = window != null ? window.getGraphicsConfiguration() : null;
        if (gc == null) {
            gc = GraphicsEnvironment.getLocalGraphicsEnvironment()
                .getDefaultScreenDevice().getDefaultConfiguration();
        }
        Rectangle bounds = gc.getBounds();
        Insets insets = Toolkit.getDefaultToolkit().getScreenInsets(gc);
        return new Rectangle(
            bounds.x + insets.left,
            bounds.y + insets.top,
            Math.max(400, bounds.width - insets.left - insets.right),
            Math.max(300, bounds.height - insets.top - insets.bottom));
    }

    private void showInputSelection(boolean initial) {
        if (!initial) {
            selectedScript = null;
            optionEditors.clear();
            portFields.clear();
            portBrowseButtons.clear();
        }
        applyState(State.INPUT_SELECTION);
    }

    // ------------------------------------------------------------------
    // Input analysis & script selection
    // ------------------------------------------------------------------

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
        if (inputFile == null || !inputFile.isFile()) {
            JOptionPane.showMessageDialog(frame,
                "The file does not exist: " + (inputFile != null ? inputFile.getPath() : ""),
                "Invalid input file", JOptionPane.WARNING_MESSAGE);
            if (convertCommand)
                closeWindowWithExit(1);
            return;
        }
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

        ScriptDef initialScript = matchingScripts.get(0);
        if (cliScriptId != null) {
            ScriptDef match = null;
            for (ScriptDef s : matchingScripts) {
                if (s.id.equals(cliScriptId)) {
                    match = s;
                    break;
                }
            }
            if (match == null) {
                JOptionPane.showMessageDialog(frame,
                    "The script '" + cliScriptId + "' cannot take the selected file as input.",
                    "Script not available for this file", JOptionPane.ERROR_MESSAGE);
                closeWindowWithExit(1);
                return;
            }
            initialScript = match;
        }

        populateScriptCombo(initialScript);
        buildForm(initialScript);
        applyState(State.CONFIGURE);

        if (cliRun) {
            startConversion();
        }
    }

    private void populateScriptCombo(ScriptDef toSelect) {
        updatingScriptCombo = true;
        try {
            scriptComboModel.removeAllElements();
            for (ScriptDef s : matchingScripts) {
                scriptComboModel.addElement(s);
            }
            if (toSelect != null) {
                scriptCombo.setSelectedItem(toSelect);
            }
        } finally {
            updatingScriptCombo = false;
        }
    }

    // ------------------------------------------------------------------
    // Conversion form
    // ------------------------------------------------------------------

    private void buildForm(ScriptDef script) {
        selectedScript = script;
        formPanel.removeAll();
        optionEditors.clear();
        portFields.clear();
        portBrowseButtons.clear();

        String desc = script.description != null ? script.description.trim() : "";
        scriptDescriptionLabel.setText(desc.isEmpty() ? " " : desc);
        scriptDescriptionLabel.setToolTipText(desc.isEmpty() ? null : desc);

        JPanel portsPanel = new JPanel(new GridBagLayout());
        portsPanel.setBorder(BorderFactory.createTitledBorder("Inputs and outputs"));
        int row = 0;
        // Primary source input and result output always come first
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

        formPanel.add(portsPanel, BorderLayout.NORTH);

        if (script.options.isEmpty()) {
            JLabel noOpts = new JLabel("This conversion has no configurable options.", SwingConstants.CENTER);
            formPanel.add(noOpts, BorderLayout.CENTER);
        } else {
            JTabbedPane optionsTabs = buildOptionsTabs(script);
            formPanel.add(optionsTabs, BorderLayout.CENTER);
        }

        formPanel.revalidate();
        formPanel.repaint();
        if (state == State.CONFIGURE || state == State.FINISHED) {
            convertButton.setVisible(true);
            updateConvertEnabled();
        }
    }

    private int addPortRow(JPanel portsPanel, int row, PortDef port, boolean isInput) {
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(3, 6, 3, 6);
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.anchor = GridBagConstraints.WEST;

        String labelText = port.nicename != null && !port.nicename.isEmpty() ? port.nicename : port.name;
        JLabel label = new JLabel(labelText + (port.required ? " *" : "") + ":");
        JTextField field = new JTextField(30);
        field.getAccessibleContext().setAccessibleName(labelText);
        label.setLabelFor(field);
        if (port.desc != null && !port.desc.isEmpty()) {
            label.setToolTipText(port.desc);
            field.setToolTipText(port.desc);
        }

        // Only inputs and the primary 'result' output port are configurable for now
        boolean configurable = isInput || "result".equals(port.name);
        field.setEditable(configurable);
        if (!configurable)
            field.setEnabled(false);

        // Prefill
        if (isInput && "source".equals(port.name) && inputFile != null) {
            field.setText(inputFile.getAbsolutePath());
        } else if (!isInput && "result".equals(port.name)) {
            if (cliOptions != null && cliOptions.containsKey("result"))
                field.setText(cliOptions.get("result").get(0));
            else if (outputFolderField.getText().trim().length() > 0)
                field.setText(outputFolderField.getText().trim());
            else
                field.setText(UserSettings.getInstance().getDefaultResultFolder().getAbsolutePath());
        } else if (cliOptions != null && cliOptions.containsKey(port.name) && isInput) {
            field.setText(cliOptions.get(port.name).get(0));
        }

        JButton browse = new JButton("Browse...");
        browse.getAccessibleContext().setAccessibleName("Browse for " + labelText);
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

        if (configurable) {
            portFields.put(port.name, field);
            portBrowseButtons.add(browse);
            field.getDocument().addDocumentListener(new DocumentListener() {
                public void insertUpdate(DocumentEvent e) { updateConvertEnabled(); }
                public void removeUpdate(DocumentEvent e) { updateConvertEnabled(); }
                public void changedUpdate(DocumentEvent e) { updateConvertEnabled(); }
            });
        }

        gbc.gridx = 0; gbc.gridy = row; gbc.weightx = 0;
        portsPanel.add(label, gbc);
        gbc.gridx = 1; gbc.weightx = 1;
        portsPanel.add(field, gbc);
        gbc.gridx = 2; gbc.weightx = 0;
        portsPanel.add(browse, gbc);
        return row + 1;
    }

    private JTabbedPane buildOptionsTabs(ScriptDef script) {
        // Group options by their first word; prefixes shared by multiple options get their own tab,
        // all other options go into "General options" (always first).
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
        List<String> ordered = new ArrayList<>();
        if (groups.containsKey("General options"))
            ordered.add("General options");
        for (String t : tabOrder)
            if (!"General options".equals(t))
                ordered.add(t);

        JTabbedPane tabs = new JTabbedPane();
        tabs.getAccessibleContext().setAccessibleName("Conversion options");
        Map<String, String> scriptDefaults = UserSettings.getInstance().getScriptDefaultOptions(script.id);
        for (String tab : ordered) {
            JPanel panel = new JPanel(new GridBagLayout());
            panel.setBorder(BorderFactory.createEmptyBorder(8, 10, 8, 10));
            int row = 0;
            for (OptionDef option : groups.get(tab)) {
                row = addOptionRow(panel, row, option, scriptDefaults);
            }
            // Top-align fields inside the scroll pane
            GridBagConstraints gbc = new GridBagConstraints();
            gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 2; gbc.weighty = 1.0;
            panel.add(Box.createVerticalGlue(), gbc);

            JScrollPane tabScroll = new JScrollPane(panel,
                JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED,
                JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
            tabScroll.setBorder(BorderFactory.createEmptyBorder());
            tabScroll.getVerticalScrollBar().setUnitIncrement(16);
            tabs.addTab(tab, tabScroll);
        }
        return tabs;
    }

    private int addOptionRow(JPanel panel, int row, OptionDef option, Map<String, String> scriptDefaults) {
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(4, 6, 4, 6);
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

        // Prefill priority: script XML default -> user script defaults -> CLI arguments
        if (scriptDefaults.containsKey(option.name))
            FormFields.setValue(editor, scriptDefaults.get(option.name));
        if (cliOptions != null && cliOptions.containsKey(option.name))
            FormFields.setValue(editor, cliOptions.get(option.name).get(0));

        optionEditors.put(option.name, editor);
        FormFields.addChangeListener(editor, this::updateConvertEnabled);

        gbc.gridx = 0; gbc.gridy = row; gbc.weightx = 0; gbc.fill = GridBagConstraints.NONE;
        panel.add(label, gbc);

        gbc.gridx = 1; gbc.weightx = 1;
        gbc.fill = (editor instanceof JCheckBox) ? GridBagConstraints.NONE : GridBagConstraints.HORIZONTAL;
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
            for (PortDef in : selectedScript.inputs) {
                if (in.required) {
                    JTextField f = portFields.get(in.name);
                    if (f == null || f.getText().trim().isEmpty()) {
                        enabled = false;
                        break;
                    }
                }
            }
            if (enabled) {
                for (OptionDef o : selectedScript.options) {
                    if (o.required) {
                        JComponent editor = optionEditors.get(o.name);
                        if (editor == null || !FormFields.hasValue(editor)) {
                            enabled = false;
                            break;
                        }
                    }
                }
            }
        }
        convertButton.setEnabled(enabled);
    }

    private void setFormEditable(boolean editable) {
        for (JTextField f : portFields.values())
            f.setEditable(editable && f.isEnabled());
        for (JButton b : portBrowseButtons)
            b.setEnabled(editable);
        for (JComponent editor : optionEditors.values())
            FormFields.setEditable(editor, editable);
        scriptCombo.setEnabled(editable);
        changeFileButton.setEnabled(editable);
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
        if (after != null) {
            pendingAfterDefinitions = after;
            nextButton.setEnabled(false);
        }
        if (loadingDefinitions) {
            return;
        }
        loadingDefinitions = true;
        inputStatusLabel.setText("Loading scripts and datatypes definitions...");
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
                loadingDefinitions = false;
                inputStatusLabel.setText(" ");
                if (state == State.INPUT_SELECTION)
                    nextButton.setEnabled(true);
                Runnable pending = pendingAfterDefinitions;
                pendingAfterDefinitions = null;
                try {
                    get();
                } catch (Exception e) {
                    logMessage("Could not load the scripts definitions: " + e.getMessage());
                    JOptionPane.showMessageDialog(frame,
                        "Could not load the scripts definitions:\n" + e.getMessage(),
                        "Error loading definitions", JOptionPane.ERROR_MESSAGE);
                    return;
                }
                if (pending != null)
                    pending.run();
            }
        }.execute();
    }

    // ------------------------------------------------------------------
    // Settings
    // ------------------------------------------------------------------

    private void openSettings() {
        if (running)
            return;
        new UserSettingsWindow(frame, new Runnable() {
            public void run() {
                onSettingsClosed();
            }
        });
    }

    private void onSettingsClosed() {
        try {
            allScripts = UserDataStore.parseScripts(UserDataStore.getScriptsXml());
            datatypes = UserDataStore.parseDatatypes(UserDataStore.getDatatypesXml());
        } catch (Exception e) {
            logMessage("Could not reload the scripts definitions: " + e.getMessage());
            return;
        }
        if (outputFolderField.getText().trim().isEmpty()) {
            outputFolderField.setText(UserSettings.getInstance().getDefaultResultFolder().getAbsolutePath());
        }
        if (inputFile == null || state == State.INPUT_SELECTION)
            return;

        matchingScripts = UserDataStore.filterScripts(allScripts, inputKind);
        String previousSelectedId = selectedScript != null ? selectedScript.id : null;
        if (previousSelectedId != null && !containsScript(matchingScripts, previousSelectedId)) {
            JOptionPane.showMessageDialog(frame,
                "The script '" + previousSelectedId + "' is not available anymore.",
                "Script not available", JOptionPane.WARNING_MESSAGE);
            previousSelectedId = null;
            selectedScript = null;
        }
        if (matchingScripts.isEmpty()) {
            JOptionPane.showMessageDialog(frame,
                "No conversion script is available anymore for the selected file.",
                "No script available", JOptionPane.WARNING_MESSAGE);
            showInputSelection(false);
            return;
        }

        ScriptDef nextSelection = matchingScripts.get(0);
        if (previousSelectedId != null) {
            for (ScriptDef s : matchingScripts) {
                if (s.id.equals(previousSelectedId)) {
                    nextSelection = s;
                    break;
                }
            }
        }
        populateScriptCombo(nextSelection);
        buildForm(nextSelection);
        if (state == State.FINISHED && previousSelectedId == null) {
            applyState(State.CONFIGURE);
        }
    }

    private static boolean containsScript(List<ScriptDef> scripts, String id) {
        for (ScriptDef s : scripts)
            if (s.id.equals(id))
                return true;
        return false;
    }

    // ------------------------------------------------------------------
    // Details log drawer (expandable right-side panel)
    // ------------------------------------------------------------------

    private void toggleDetails() {
        setDetailsVisible(!detailsVisible);
    }

    private void updateDetailsButtonText() {
        if (detailsVisible) {
            detailsButton.setText("<< Hide details");
            detailsButton.getAccessibleContext().setAccessibleName("Hide conversion log details");
        } else {
            detailsButton.setText("Details >>");
            detailsButton.getAccessibleContext().setAccessibleName("Show conversion log details");
        }
    }

    private void setDetailsVisible(boolean visible) {
        if (oneshot || this.detailsVisible == visible)
            return;

        this.detailsVisible = visible;
        updateDetailsButtonText();

        boolean maximized = (frame.getExtendedState() & Frame.MAXIMIZED_BOTH) != 0;

        if (visible) {
            int frameWidthBefore = frame.getWidth();
            int contentWidthBefore = frame.getContentPane().getWidth();
            collapsedWidth = frameWidthBefore;

            bodyPanel.removeAll();
            JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, centerPanel, logDrawerPanel);
            split.setContinuousLayout(true);
            split.setResizeWeight(0.65);
            split.setBorder(null);
            detailsSplitPane = split;
            bodyPanel.add(split, BorderLayout.CENTER);

            final int dividerLoc;
            if (!maximized) {
                Rectangle usable = getUsableScreenBounds(frame);
                int currentHeight = frame.getHeight();
                int targetWidth = Math.min(frameWidthBefore + LOG_DRAWER_WIDTH, usable.width);
                int targetX = Math.max(usable.x, Math.min(frame.getX(), usable.x + usable.width - targetWidth));
                int targetY = Math.max(usable.y, Math.min(frame.getY(), usable.y + usable.height - currentHeight));
                frame.setBounds(targetX, targetY, targetWidth, currentHeight);
                int insetWidth = Math.max(0, frameWidthBefore - contentWidthBefore);
                int targetContentWidth = Math.max(MIN_FORM_WIDTH_WHEN_EXPANDED + MIN_LOG_DRAWER_WIDTH,
                    targetWidth - insetWidth);
                dividerLoc = Math.max(MIN_FORM_WIDTH_WHEN_EXPANDED,
                    Math.min(contentWidthBefore, targetContentWidth - MIN_LOG_DRAWER_WIDTH));
            } else {
                dividerLoc = Math.max(MIN_FORM_WIDTH_WHEN_EXPANDED, (int) (contentWidthBefore * 0.65));
            }

            bodyPanel.revalidate();
            bodyPanel.repaint();
            SwingUtilities.invokeLater(() -> {
                if (detailsSplitPane != null) {
                    detailsSplitPane.setDividerLocation(dividerLoc);
                }
            });
        } else {
            attachBodySingle(centerPanel);
            if (!maximized && collapsedWidth > 0) {
                frame.setSize(collapsedWidth, frame.getHeight());
            }
            collapsedWidth = -1;
            frame.revalidate();
            frame.repaint();
        }
    }

    // ------------------------------------------------------------------
    // Conversion execution
    // ------------------------------------------------------------------

    private void startConversion() {
        if (selectedScript == null || running)
            return;
        for (PortDef in : selectedScript.inputs) {
            if (in.required) {
                JTextField f = portFields.get(in.name);
                if (f == null || f.getText().trim().isEmpty()) {
                    JOptionPane.showMessageDialog(frame,
                        "The field '" + in.name + "' is required.", "Missing required input",
                        JOptionPane.WARNING_MESSAGE);
                    return;
                }
            }
        }
        for (OptionDef o : selectedScript.options) {
            if (o.required) {
                JComponent editor = optionEditors.get(o.name);
                if (editor == null || !FormFields.hasValue(editor)) {
                    JOptionPane.showMessageDialog(frame,
                        "The option '" + o.name + "' is required.", "Missing required option",
                        JOptionPane.WARNING_MESSAGE);
                    return;
                }
            }
        }
        Map<String, List<String>> options = collectOptions();
        cancelled.set(false);
        logTextArea.setText("");
        applyState(State.RUNNING);
        startAsyncTask(selectedScript.id, options);
    }

    private void cancelTask() {
        if (worker != null && !worker.isDone()) {
            cancelled.set(true);
            worker.cancel(true);
            logMessage("Task cancelled by user");
            cancelButton.setEnabled(false);
            if (!oneshot) {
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
            if (oneshot) {
                progressLabel.requestFocusInWindow();
            }
            updateProgressLabel(message);
        });
    }

    private void ensureStreamsRedirected() {
        if (streamsRedirected)
            return;
        streamsRedirected = true;
        System.setOut(new PrintStream(new OutputStream() {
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
        System.setErr(new PrintStream(new OutputStream() {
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
    }

    private void startAsyncTask(String script, Map<String, List<String>> options) {
        worker = new SwingWorker<Void, String>() {

            @Override
            protected Void doInBackground() throws Exception {
                final int[] choice = new int[] { JOptionPane.NO_OPTION };
                ensureStreamsRedirected();

                logMessage("Starting job for script : " + script + " with options: ");
                for (Map.Entry<String, List<String>> entry : options.entrySet())
                    logMessage("--" + entry.getKey() + " = " + entry.getValue());
                updateProgress(0, "Starting conversion ... ");

                CommandLineJob job;
                try {
                    job = SimpleAPI.getInstanceForScript(script, options).startJob(script, options);
                } catch (IllegalArgumentException e) {
                    System.err.println(e.getMessage());
                    if (oneshot)
                        System.exit(1);
                    throw e;
                } catch (FileNotFoundException | URISyntaxException e) {
                    System.err.println("File does not exist: " + e.getMessage());
                    if (oneshot)
                        System.exit(1);
                    throw e;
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
                        final String failMessage = "The conversion failed.\r\n" +
                                 "Do you want to open the conversion log file?\r\n" +
                                 "(Please send those logs after review to the DAISY Pipeline team if you need additional troubleshooting.)";
                        try {
                            SwingUtilities.invokeAndWait(() -> {
                                choice[0] = JOptionPane.showConfirmDialog(
                                    frame,
                                    failMessage,
                                    "Conversion failed",
                                    JOptionPane.YES_NO_OPTION,
                                    JOptionPane.ERROR_MESSAGE
                                );
                            });
                        } catch (Exception ex) {
                            choice[0] = JOptionPane.NO_OPTION;
                        }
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
                    exitCode = 2;
                } else {
                    try {
                        get();
                        exitCode = 0;
                    } catch (Exception e) {
                        exitCode = 1;
                        String errMsg = e.getCause() != null ? e.getCause().getMessage() : e.getMessage();
                        logMessage("Task failed: " + (errMsg != null ? errMsg : e.toString()));
                        if (!oneshot && (errMsg == null || !errMsg.startsWith("Job failed with status:"))) {
                            JOptionPane.showMessageDialog(frame,
                                "Could not start the conversion:\n" + (errMsg != null ? errMsg : e.toString()),
                                "Conversion error", JOptionPane.ERROR_MESSAGE);
                        }
                    }
                }
                if (oneshot) {
                    cancelButton.setEnabled(false);
                    Timer timer = new Timer(3000, e -> {
                        frame.dispose();
                        System.exit(exitCode);
                    });
                    timer.setRepeats(false);
                    timer.start();
                } else {
                    if (cancelled.get()) {
                        closeWindowWithExit(2);
                    } else {
                        applyState(State.FINISHED);
                    }
                }
            }
        };
        worker.execute();
    }
}
