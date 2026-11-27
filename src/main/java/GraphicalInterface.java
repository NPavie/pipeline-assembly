import javax.swing.*;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Entry point of the embedded Swing UI, launched by {@code pipeline2 ui}.
 *
 * Usage:
 * <ul>
 *   <li>{@code pipeline2 ui} — full GUI: input file selection, script selection,
 *       conversion form and progress reporting in a single window
 *       (see {@link ui.ConversionWindow});</li>
 *   <li>{@code pipeline2 ui convert <filepath> [--with-script <script-id> [--<option> <value> ...] [--run]]} —
 *       same window pre-filled with the given file, script and options;</li>
 *   <li>{@code pipeline2 ui settings} — the settings dialog
 *       (see {@link ui.UserSettingsWindow});</li>
 *   <li>{@code pipeline2 ui <script> [--<option> <value> ...]} — one-shot conversion with
 *       a progress window (unchanged behavior);</li>
 *   <li>{@code pipeline2 ui <cli-command> ...} — the {@link CommandLineInterface} commands
 *       ({@code descriptors}, {@code scripts}, {@code datatypes}, ...) are delegated
 *       unchanged.</li>
 * </ul>
 */
public class GraphicalInterface {

    /**
     * Additional/specialized commands that can be run through the embedded graphical interface, in addition to command line commands and running scripts
     */
    public enum Command {

        Help("help"),
        Settings("settings"),
        Convert("convert");

        private final String name;

        Command(String name) {
            this.name = name;
        }
        public String getName() {
            return name;
        }

        public static Command fromName(String name) {
            for (Command command : Command.values()) {
                if (command.getName().equals(name)) {
                    return command;
                }
            }
            throw new IllegalArgumentException("Unknown command: " + name);
        }
    }

    /**
     * Main method to launch the embedded graphical interface.
     */
    public static void main(String[] args) {

        // Disable logging of Java and sun AWT components
        java.util.logging.Logger.getLogger("java.awt").setLevel(java.util.logging.Level.OFF);
        java.util.logging.Logger.getLogger("javax.swing").setLevel(java.util.logging.Level.OFF);
        java.util.logging.Logger.getLogger("sun.awt").setLevel(java.util.logging.Level.OFF);

        // Set look and feel to system default
        try {
            UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
        } catch (Exception e) {
            e.printStackTrace();
        }

        if (args.length < 1) {
            // Scenario 1: no argument, open the full conversion window (input selection state)
            SwingUtilities.invokeLater(() -> new ui.ConversionWindow());
            return;
        }

        String scriptOrCommand = args[0];

        // Embedded UI commands
        try {
            Command command = Command.fromName(scriptOrCommand);
            switch (command) {
            case Help:
                printHelp();
                System.exit(0);
                return;
            case Settings:
                SwingUtilities.invokeLater(() -> new ui.UserSettingsWindow(null, () -> System.exit(0)));
                return;
            case Convert:
                handleConvert(args);
                return;
            }
        } catch (IllegalArgumentException e) {
            // Not an embedded UI command, continue
        }

        // Check if scriptOrCommand is one of the known commands of the CommandLineInterface
        try {
            CommandLineInterface.Command command = CommandLineInterface.Command.fromName(scriptOrCommand);
            try {
                command.run(parseOptions(args));
            } catch (Exception e) {
                System.err.println("Error running the command " + command.getName() + ": " + e.getMessage());
                System.exit(1);
            }
            System.exit(0);
        } catch (Exception e) {
            // Not a CLI command, treat it as a script name (one-shot progress window)
        }

        Map<String, List<String>> options = parseOptions(args);
        final String script = scriptOrCommand;
        final Map<String, List<String>> opts = options;
        SwingUtilities.invokeLater(() -> new ui.ConversionWindow(script, opts));
    }

    private static void printHelp() {
        System.out.println("DAISY Pipeline 2 embedded graphical interface");
        System.out.println("Usage:");
        System.out.println("  pipeline2 ui                                     open the conversion window (select a file, a script, set the options, convert)");
        System.out.println("  pipeline2 ui convert <filepath> [--with-script <script-id> [--<option> <value> ...] [--run]]");
        System.out.println("                                                   open the conversion window pre-filled with the given file");
        System.out.println("  pipeline2 ui settings                            open the settings dialog");
        System.out.println("  pipeline2 ui <script> [--<option> <value> ...]  run a script as a one-shot conversion with a progress window");
        System.out.println("  pipeline2 ui <cli-command> [--result <dir>]      run a command line command (scripts, datatypes, settable-properties, ...)");
    }

    /**
     * Parse the {@code --name value} option pairs of a command line invocation.
     */
    private static Map<String, List<String>> parseOptions(String[] args) {
        Map<String, List<String>> options = new LinkedHashMap<>();
        for (int i = 1; i < args.length; i += 2) {
            if (!args[i].startsWith("--")) {
                System.err.println("Expected option name argument, got " + args[i]);
                System.exit(1);
            }
            String option = args[i].substring(2);
            if (i + 1 >= args.length) {
                System.err.println("Expected option value argument");
                System.exit(1);
            }
            List<String> list = options.get(option);
            if (list == null) {
                list = new ArrayList<>();
                options.put(option, list);
            }
            list.add(args[i + 1]);
        }
        return options;
    }

    /**
     * Handle the {@code convert} command:
     * {@code convert <filepath> [--with-script <script-id> [--<option> <value> ...] [--run]]}.
     */
    private static void handleConvert(String[] args) {
        File file = null;
        String scriptId = null;
        boolean run = false;
        Map<String, List<String>> options = new LinkedHashMap<>();
        for (int i = 1; i < args.length; i++) {
            String arg = args[i];
            if (arg.startsWith("--")) {
                String name = arg.substring(2);
                if ("with-script".equals(name)) {
                    if (i + 1 >= args.length) {
                        System.err.println("Expected a script id after --with-script");
                        System.exit(1);
                    }
                    scriptId = args[++i];
                } else if ("run".equals(name)) {
                    run = true;
                } else {
                    String value = "true";
                    if (i + 1 < args.length && !args[i + 1].startsWith("--"))
                        value = args[++i];
                    List<String> list = options.get(name);
                    if (list == null) {
                        list = new ArrayList<>();
                        options.put(name, list);
                    }
                    list.add(value);
                }
            } else if (file == null) {
                file = new File(arg);
            } else {
                System.err.println("Unexpected argument: " + arg);
                System.exit(1);
            }
        }
        if (file == null) {
            System.err.println("Usage: convert <filepath> [--with-script <script-id> [--<option> <value> ...] [--run]]");
            System.exit(1);
        }
        final File f = file;
        final String sid = scriptId;
        final Map<String, List<String>> opts = options;
        final boolean autorun = run;
        SwingUtilities.invokeLater(() -> new ui.ConversionWindow(f, sid, opts, autorun));
    }
}
