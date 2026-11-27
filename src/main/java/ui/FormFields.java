package ui;

import java.awt.event.ActionListener;
import java.util.Map;

import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JTextField;

import ui.UserDataStore.DatatypeDef;
import ui.UserDataStore.OptionDef;

/**
 * Factory for the typed input editors used in the conversion form and in the
 * settings dialog. The editor type is deduced from the option/property type and
 * default value:
 * <ul>
 *   <li>{@code boolean} type or a {@code true}/{@code false} default &rarr; {@link JCheckBox}</li>
 *   <li>{@code integer} type or an integer default &rarr; numeric {@link JTextField}</li>
 *   <li>a type referencing a {@code <choice>} datatype &rarr; {@link JComboBox} of the
 *       documented values</li>
 *   <li>otherwise a plain {@link JTextField}</li>
 * </ul>
 */
public class FormFields {

    private FormFields() {
    }

    public static boolean isBoolean(String type, String defaultValue) {
        if ("boolean".equals(type))
            return true;
        return defaultValue != null && (defaultValue.equals("true") || defaultValue.equals("false"));
    }

    public static boolean isInteger(String type, String defaultValue) {
        if ("integer".equals(type) || "int".equals(type) || "long".equals(type))
            return true;
        if (defaultValue != null) {
            try {
                Long.parseLong(defaultValue.trim());
                return true;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return false;
    }

    /**
     * Create a typed editor for an option (or property) definition.
     *
     * @param type the option {@code type} attribute (may be null)
     * @param defaultValue the default value (may be null)
     * @param datatypes the parsed datatypes, used to resolve {@code <choice>} types
     */
    public static JComponent createEditor(String type, String defaultValue, Map<String, DatatypeDef> datatypes) {
        if (isBoolean(type, defaultValue)) {
            JCheckBox checkBox = new JCheckBox();
            checkBox.setSelected(defaultValue != null && Boolean.parseBoolean(defaultValue));
            return checkBox;
        }
        DatatypeDef datatype = type != null && datatypes != null ? datatypes.get(type) : null;
        if (datatype != null && datatype.choice && !datatype.values.isEmpty()) {
            JComboBox<String> combo = new JComboBox<>(datatype.values.toArray(new String[datatype.values.size()]));
            StringBuilder doc = new StringBuilder();
            for (int i = 0; i < datatype.values.size(); i++) {
                String d = i < datatype.documentations.size() ? datatype.documentations.get(i) : null;
                if (d != null && !d.isEmpty()) {
                    if (doc.length() > 0)
                        doc.append("\n");
                    doc.append(datatype.values.get(i)).append(": ").append(d);
                }
            }
            if (doc.length() > 0)
                combo.setToolTipText(doc.toString());
            if (defaultValue != null && datatype.values.contains(defaultValue))
                combo.setSelectedItem(defaultValue);
            else if (!datatype.values.isEmpty())
                combo.setSelectedIndex(0);
            return combo;
        }
        JTextField field = new JTextField(20);
        if (isInteger(type, defaultValue))
            field.setToolTipText("Integer value");
        if (defaultValue != null)
            field.setText(defaultValue);
        return field;
    }

    public static JComponent createEditor(OptionDef option, Map<String, DatatypeDef> datatypes) {
        return createEditor(option.type, option.defaultValue, datatypes);
    }

    /**
     * Get the current value of an editor created by {@link #createEditor}.
     */
    public static String getValue(JComponent editor) {
        if (editor instanceof JCheckBox)
            return Boolean.toString(((JCheckBox) editor).isSelected());
        if (editor instanceof JComboBox) {
            Object item = ((JComboBox<?>) editor).getSelectedItem();
            return item == null ? "" : item.toString();
        }
        if (editor instanceof JTextField)
            return ((JTextField) editor).getText().trim();
        return "";
    }

    public static void setValue(JComponent editor, String value) {
        if (editor instanceof JCheckBox) {
            ((JCheckBox) editor).setSelected(value != null && Boolean.parseBoolean(value));
        } else if (editor instanceof JComboBox) {
            JComboBox<?> combo = (JComboBox<?>) editor;
            if (value != null) {
                boolean found = false;
                for (int i = 0; i < combo.getItemCount(); i++)
                    if (value.equals(combo.getItemAt(i))) { found = true; break; }
                if (found)
                    combo.setSelectedItem(value);
            }
        } else if (editor instanceof JTextField) {
            ((JTextField) editor).setText(value == null ? "" : value);
        }
    }

    /**
     * Whether the editor currently holds an acceptable value for a required field.
     */
    public static boolean hasValue(JComponent editor) {
        if (editor instanceof JCheckBox || editor instanceof JComboBox)
            return true;
        return !getValue(editor).isEmpty();
    }

    public static void setEditable(JComponent editor, boolean editable) {
        if (editor instanceof JCheckBox)
            ((JCheckBox) editor).setEnabled(editable);
        else if (editor instanceof JComboBox)
            ((JComboBox<?>) editor).setEnabled(editable);
        else if (editor instanceof JTextField)
            ((JTextField) editor).setEditable(editable);
    }

    /**
     * Register a listener fired whenever the editor value changes (used to
     * enable/disable the Convert button when required options are filled).
     */
    public static void addChangeListener(JComponent editor, final Runnable listener) {
        if (editor instanceof JCheckBox) {
            ((JCheckBox) editor).addActionListener(new ActionListener() {
                public void actionPerformed(java.awt.event.ActionEvent e) { listener.run(); }
            });
        } else if (editor instanceof JComboBox) {
            ((JComboBox<?>) editor).addActionListener(new ActionListener() {
                public void actionPerformed(java.awt.event.ActionEvent e) { listener.run(); }
            });
        } else if (editor instanceof JTextField) {
            ((JTextField) editor).getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
                public void insertUpdate(javax.swing.event.DocumentEvent e) { listener.run(); }
                public void removeUpdate(javax.swing.event.DocumentEvent e) { listener.run(); }
                public void changedUpdate(javax.swing.event.DocumentEvent e) { listener.run(); }
            });
        }
    }
}
