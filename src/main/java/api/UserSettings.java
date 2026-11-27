package api;

import java.io.File;
import java.io.StringReader;
import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import ui.UserDataStore;

/**
 * Singleton managing the user settings of the embedded UI, stored as
 * {@code user-settings.xml} in the DAISY Pipeline 2 user data folder:
 *
 * <pre>
 * &lt;user-settings version="1" modified="..."&gt;
 *   &lt;default-result&gt;path/to/folder&lt;/default-result&gt;
 *   &lt;property name="org.daisy.pipeline.property.name" value="true"/&gt;
 *   &lt;script-default id="word-to-dtbook"&gt;
 *     &lt;option name="tidy"&gt;true&lt;/option&gt;
 *   &lt;/script-default&gt;
 * &lt;/user-settings&gt;
 * </pre>
 */
public class UserSettings {

    private static UserSettings INSTANCE;

    private String defaultResult = "";
    private final Map<String, String> properties = new LinkedHashMap<>();
    private final Map<String, Map<String, String>> scriptDefaults = new LinkedHashMap<>();
    private boolean loaded = false;

    private UserSettings() {
    }

    public static synchronized UserSettings getInstance() {
        if (INSTANCE == null)
            INSTANCE = new UserSettings();
        return INSTANCE;
    }

    /**
     * Load the settings from {@code user-settings.xml} if present.
     */
    public synchronized void load() {
        properties.clear();
        scriptDefaults.clear();
        defaultResult = "";
        loaded = true;
        File f = UserDataStore.getUserSettingsFile();
        if (!f.isFile())
            return;
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            DocumentBuilder builder = factory.newDocumentBuilder();
            Document doc = builder.parse(new org.xml.sax.InputSource(new StringReader(readFile(f))));
            Element root = doc.getDocumentElement();
            if (root == null || !"user-settings".equals(root.getNodeName()))
                return;
            NodeList children = root.getChildNodes();
            for (int i = 0; i < children.getLength(); i++) {
                Node n = children.item(i);
                if (n.getNodeType() != Node.ELEMENT_NODE)
                    continue;
                Element e = (Element) n;
                String name = e.getNodeName();
                if ("default-result".equals(name)) {
                    defaultResult = e.getTextContent().trim();
                } else if ("property".equals(name)) {
                    String pname = e.getAttribute("name");
                    if (pname != null && !pname.isEmpty())
                        properties.put(pname, e.getAttribute("value"));
                } else if ("script-default".equals(name)) {
                    String id = e.getAttribute("id");
                    if (id == null || id.isEmpty())
                        continue;
                    Map<String, String> options = new LinkedHashMap<>();
                    NodeList opts = e.getChildNodes();
                    for (int j = 0; j < opts.getLength(); j++) {
                        Node o = opts.item(j);
                        if (o.getNodeType() == Node.ELEMENT_NODE && "option".equals(o.getNodeName())) {
                            Element oe = (Element) o;
                            String oname = oe.getAttribute("name");
                            if (oname != null && !oname.isEmpty())
                                options.put(oname, oe.getTextContent().trim());
                        }
                    }
                    scriptDefaults.put(id, options);
                }
            }
        } catch (Exception e) {
            System.err.println("Could not load user settings from " + f + ": " + e.getMessage());
        }
    }

    public synchronized boolean isLoaded() {
        return loaded;
    }

    /**
     * Save the settings to {@code user-settings.xml} in the user data folder.
     */
    public synchronized void save() throws Exception {
        loaded = true;
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        DocumentBuilder builder = factory.newDocumentBuilder();
        Document doc = builder.newDocument();
        Element root = doc.createElement("user-settings");
        root.setAttribute("version", "1");
        root.setAttribute("modified", new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSX").format(new Date()));
        doc.appendChild(root);
        Element dr = doc.createElement("default-result");
        dr.setTextContent(defaultResult == null ? "" : defaultResult);
        root.appendChild(dr);
        for (Map.Entry<String, String> e : properties.entrySet()) {
            Element pe = doc.createElement("property");
            pe.setAttribute("name", e.getKey());
            pe.setAttribute("value", e.getValue() == null ? "" : e.getValue());
            root.appendChild(pe);
        }
        for (Map.Entry<String, Map<String, String>> se : scriptDefaults.entrySet()) {
            Element sde = doc.createElement("script-default");
            sde.setAttribute("id", se.getKey());
            for (Map.Entry<String, String> oe : se.getValue().entrySet()) {
                Element oeEl = doc.createElement("option");
                oeEl.setAttribute("name", oe.getKey());
                oeEl.setTextContent(oe.getValue() == null ? "" : oe.getValue());
                sde.appendChild(oeEl);
            }
            root.appendChild(sde);
        }
        File f = UserDataStore.getUserSettingsFile();
        TransformerFactory tf = TransformerFactory.newInstance();
        Transformer transformer = tf.newTransformer();
        transformer.setOutputProperty(OutputKeys.INDENT, "yes");
        transformer.setOutputProperty(OutputKeys.ENCODING, "UTF-8");
        transformer.setOutputProperty("{http://xml.apache.org/xslt}indent-amount", "2");
        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(f)) {
            transformer.transform(new DOMSource(doc), new StreamResult(fos));
        }
    }

    // --------------------------------------------------------------
    // default result folder
    // --------------------------------------------------------------

    public synchronized String getDefaultResult() {
        if (!loaded)
            load();
        return defaultResult;
    }

    public synchronized void setDefaultResult(String path) {
        if (!loaded)
            load();
        this.defaultResult = path == null ? "" : path;
    }

    /**
     * The default output folder for conversions: the configured default result if
     * set, otherwise a "DAISY Pipeline results" folder under the user documents
     * folder (created if it does not exist).
     */
    public File getDefaultResultFolder() {
        String configured = getDefaultResult();
        if (configured != null && !configured.trim().isEmpty())
            return new File(configured.trim());
        File documents = javax.swing.filechooser.FileSystemView.getFileSystemView().getDefaultDirectory();
        if (documents == null)
            documents = new File(System.getProperty("user.home"), "Documents");
        File dir = new File(documents, "DAISY Pipeline results");
        if (!dir.exists())
            dir.mkdirs();
        return dir;
    }

    // --------------------------------------------------------------
    // pipeline properties
    // --------------------------------------------------------------

    public synchronized Map<String, String> getProperties() {
        if (!loaded)
            load();
        return Collections.unmodifiableMap(properties);
    }

    public synchronized String getPropertyValue(String name) {
        if (!loaded)
            load();
        return properties.get(name);
    }

    /**
     * Set a property value in the settings (not yet applied to the pipeline).
     * A null value removes the property from the settings.
     */
    public synchronized void setPropertyValue(String name, String value) {
        if (!loaded)
            load();
        if (value == null)
            properties.remove(name);
        else
            properties.put(name, value);
    }

    /**
     * Apply all the settings properties to the pipeline through
     * {@link SimpleAPI#setProperty(String, String)}. Properties that are not
     * (or no longer) settable (e.g. hidden properties added manually) are
     * ignored with a warning.
     */
    public void applyPropertiesToPipeline() {
        for (Map.Entry<String, String> e : getProperties().entrySet()) {
            try {
                SimpleAPI.getInstance().setProperty(e.getKey(), e.getValue());
            } catch (IllegalArgumentException ex) {
                System.out.println("[WARNING] ignoring property " + e.getKey() + " : " + ex.getMessage());
            } catch (Exception ex) {
                System.err.println("[WARNING] could not set property " + e.getKey() + " : " + ex.getMessage());
            }
        }
    }

    // --------------------------------------------------------------
    // per-script default options
    // --------------------------------------------------------------

    public synchronized Map<String, String> getScriptDefaultOptions(String scriptId) {
        if (!loaded)
            load();
        Map<String, String> options = scriptDefaults.get(scriptId);
        return options == null ? Collections.<String, String>emptyMap()
                               : Collections.unmodifiableMap(options);
    }

    public synchronized void setScriptOptionDefault(String scriptId, String option, String value) {
        if (!loaded)
            load();
        Map<String, String> options = scriptDefaults.get(scriptId);
        if (options == null) {
            options = new LinkedHashMap<>();
            scriptDefaults.put(scriptId, options);
        }
        if (value == null)
            options.remove(option);
        else
            options.put(option, value);
    }

    public synchronized void clearScriptDefaults(String scriptId) {
        if (!loaded)
            load();
        scriptDefaults.remove(scriptId);
    }

    private static String readFile(File f) throws Exception {
        byte[] bytes = java.nio.file.Files.readAllBytes(f.toPath());
        return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
    }
}
