package ui;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamReader;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import api.SimpleAPI;

/**
 * Resolves the DAISY Pipeline 2 user data folder ("appdata") and manages the cached
 * {@code scripts.xml} / {@code datatypes.xml} definitions stored there. When the cache
 * files are missing they are recomputed through {@link SimpleAPI} (same calls as the
 * {@code scripts} / {@code datatypes} CLI commands) and written back to the folder.
 *
 * Also provides parsing helpers for the three XML formats (scripts, datatypes,
 * properties) and detection of the input file kind used to filter the available
 * conversion scripts.
 */
public class UserDataStore {

    private UserDataStore() {
    }

    /**
     * Resolve the user data folder.
     * Order: system property {@code org.daisy.pipeline.data}, environment variable
     * {@code PIPELINE2_DATA}, then {@code %APPDATA%/DAISY Pipeline 2} on Windows,
     * {@code $XDG_DATA_HOME/DAISY Pipeline 2} (or {@code ~/.local/share/DAISY Pipeline 2})
     * on Linux, {@code ~/Library/Application Support/DAISY Pipeline 2} on macOS.
     * The folder is created if missing.
     */
    public static File getUserDataFolder() {
        String fromProperty = System.getProperty("org.daisy.pipeline.data");
        if (fromProperty != null && !fromProperty.trim().isEmpty())
            return createIfMissing(new File(fromProperty.trim()));
        String fromEnv = System.getenv("PIPELINE2_DATA");
        if (fromEnv != null && !fromEnv.trim().isEmpty())
            return createIfMissing(new File(fromEnv.trim()));
        String os = System.getProperty("os.name", "").toLowerCase();
        File dir;
        if (os.contains("win")) {
            String appData = System.getenv("APPDATA");
            if (appData == null || appData.trim().isEmpty())
                appData = System.getProperty("user.home") + "\\AppData\\Roaming";
            dir = new File(appData, "DAISY Pipeline 2");
        } else if (os.contains("mac")) {
            dir = new File(System.getProperty("user.home"), "Library/Application Support/DAISY Pipeline 2");
        } else {
            String xdg = System.getenv("XDG_DATA_HOME");
            if (xdg == null || xdg.trim().isEmpty())
                xdg = System.getProperty("user.home") + "/.local/share";
            dir = new File(xdg, "DAISY Pipeline 2");
        }
        return createIfMissing(dir);
    }

    private static File createIfMissing(File dir) {
        if (!dir.exists())
            dir.mkdirs();
        return dir;
    }

    public static File getScriptsCacheFile() {
        return new File(getUserDataFolder(), "scripts.xml");
    }

    public static File getDatatypesCacheFile() {
        return new File(getUserDataFolder(), "datatypes.xml");
    }

    public static File getPropertiesCacheFile() {
        return new File(getUserDataFolder(), "properties.xml");
    }

    public static File getUserSettingsFile() {
        return new File(getUserDataFolder(), "user-settings.xml");
    }

    /**
     * Get the cached scripts XML, computing and caching it through
     * {@link SimpleAPI#getScripts(boolean)} when missing.
     */
    public static String getScriptsXml() throws Exception {
        File f = getScriptsCacheFile();
        if (f.isFile())
            return readFile(f);
        return computeAndCacheScripts();
    }

    /**
     * Get the cached datatypes XML, computing and caching it through
     * {@link SimpleAPI#getDatatypes()} when missing.
     */
    public static String getDatatypesXml() throws Exception {
        File f = getDatatypesCacheFile();
        if (f.isFile())
            return readFile(f);
        return computeAndCacheDatatypes();
    }

    /**
     * Get the cached settable properties XML, computing and caching it through
     * {@link SimpleAPI#getSettableProperties()} when missing.
     */
    public static String getPropertiesXml() throws Exception {
        File f = getPropertiesCacheFile();
        if (f.isFile())
            return readFile(f);
        return computeAndCacheProperties();
    }

    public static String computeAndCacheScripts() throws Exception {
        String xml = SimpleAPI.getUnfilteredInstance().getScripts(true);
        writeFile(getScriptsCacheFile(), xml);
        return xml;
    }

    public static String computeAndCacheDatatypes() throws Exception {
        String xml = SimpleAPI.getUnfilteredInstance().getDatatypes();
        writeFile(getDatatypesCacheFile(), xml);
        return xml;
    }

    public static String computeAndCacheProperties() throws Exception {
        String xml = SimpleAPI.getUnfilteredInstance().getSettableProperties();
        writeFile(getPropertiesCacheFile(), xml);
        return xml;
    }

    /**
     * Recompute all definition caches (called when pipeline properties are changed).
     */
    public static void recomputeCaches() throws Exception {
        computeAndCacheScripts();
        computeAndCacheDatatypes();
        computeAndCacheProperties();
    }

    /**
     * Make sure both cache files exist, computing them in a background thread.
     * The runnable is called on the EDT when done (successfully or not).
     */
    public static void ensureCachesAsync(final Runnable done) {
        new Thread(new Runnable() {
            public void run() {
                try {
                    getScriptsXml();
                    getDatatypesXml();
                } catch (final Exception e) {
                    javax.swing.SwingUtilities.invokeLater(new Runnable() {
                        public void run() {
                            javax.swing.JOptionPane.showMessageDialog(null,
                                "Could not load the scripts and datatypes definitions:\n" + e.getMessage(),
                                "Error", javax.swing.JOptionPane.ERROR_MESSAGE);
                        }
                    });
                } finally {
                    if (done != null)
                        javax.swing.SwingUtilities.invokeLater(done);
                }
            }
        }, "pipeline-scripts-cache").start();
    }

    private static String readFile(File f) throws Exception {
        byte[] bytes = Files.readAllBytes(f.toPath());
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static void writeFile(File f, String content) throws Exception {
        Files.write(f.toPath(), content.getBytes(StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------------
    // XML parsing helpers (match on local names, the exports use a default
    // namespace http://www.daisy.org/ns/pipeline/data)
    // ------------------------------------------------------------------

    public static Document parseXml(String xml) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", false);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        DocumentBuilder builder = factory.newDocumentBuilder();
        return builder.parse(new org.xml.sax.InputSource(new StringReader(xml)));
    }

    public static Document parseXmlFile(File f) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        DocumentBuilder builder = factory.newDocumentBuilder();
        try (InputStream is = new FileInputStream(f)) {
            return builder.parse(is);
        }
    }

    public static List<Element> childElements(Element parent, String localName) {
        List<Element> result = new ArrayList<>();
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node n = children.item(i);
            if (n.getNodeType() == Node.ELEMENT_NODE
                    && localName.equals(n.getLocalName() != null ? n.getLocalName() : n.getNodeName()))
                result.add((Element) n);
        }
        return result;
    }

    public static Element childElement(Element parent, String localName) {
        List<Element> list = childElements(parent, localName);
        return list.isEmpty() ? null : list.get(0);
    }

    public static String attr(Element e, String name) {
        return e.hasAttribute(name) ? e.getAttribute(name) : null;
    }

    public static String text(Element e) {
        return e == null ? null : e.getTextContent().trim();
    }

    // ------------------------------------------------------------------
    // Scripts model
    // ------------------------------------------------------------------

    public static class PortDef {
        public String name;
        public String nicename;
        public String desc;
        public String mediaType;
        public boolean required;
        public boolean sequence;
    }

    public static class OptionDef {
        public String name;
        public String nicename;
        public String desc;
        public String type;
        public String mediaType;
        public boolean required;
        public boolean sequence;
        public boolean ordered;
        public String defaultValue; // may be null
        public String role;
    }

    public static class ScriptDef {
        public String id;
        public String nicename;
        public String description;
        public String version;
        public String homepage;
        public final Set<String> inputFilesets = new LinkedHashSet<>();
        public final Set<String> outputFilesets = new LinkedHashSet<>();
        public final List<PortDef> inputs = new ArrayList<>();
        public final List<PortDef> outputs = new ArrayList<>();
        public final List<OptionDef> options = new ArrayList<>();

        public PortDef getInput(String name) {
            for (PortDef p : inputs)
                if (p.name != null && p.name.equals(name))
                    return p;
            return null;
        }

        public PortDef getOutput(String name) {
            for (PortDef p : outputs)
                if (p.name != null && p.name.equals(name))
                    return p;
            return null;
        }
    }

    public static List<ScriptDef> parseScripts(String xml) throws Exception {
        Document doc = parseXml(xml);
        List<ScriptDef> scripts = new ArrayList<>();
        for (Element se : childElements(doc.getDocumentElement(), "script")) {
            ScriptDef s = new ScriptDef();
            s.id = attr(se, "id");
            s.nicename = text(childElement(se, "nicename"));
            s.description = text(childElement(se, "description"));
            s.version = text(childElement(se, "version"));
            s.homepage = text(childElement(se, "homepage"));
            addAll(s.inputFilesets, attr(se, "input-filesets"));
            addAll(s.outputFilesets, attr(se, "output-filesets"));
            for (Element ie : childElements(se, "input"))
                s.inputs.add(parsePort(ie));
            for (Element oe : childElements(se, "output"))
                s.outputs.add(parsePort(oe));
            for (Element oe : childElements(se, "option"))
                s.options.add(parseOption(oe));
            scripts.add(s);
        }
        return scripts;
    }

    private static void addAll(Set<String> set, String spaceSeparated) {
        if (spaceSeparated == null)
            return;
        for (String token : spaceSeparated.trim().split("\\s+"))
            if (!token.isEmpty())
                set.add(token);
    }

    private static PortDef parsePort(Element e) {
        PortDef p = new PortDef();
        p.name = attr(e, "name");
        p.nicename = attr(e, "nicename");
        p.desc = attr(e, "desc");
        p.mediaType = attr(e, "mediaType");
        p.required = Boolean.parseBoolean(attr(e, "required"));
        p.sequence = Boolean.parseBoolean(attr(e, "sequence"));
        return p;
    }

    private static OptionDef parseOption(Element e) {
        OptionDef o = new OptionDef();
        o.name = attr(e, "name");
        o.nicename = attr(e, "nicename");
        o.desc = attr(e, "desc");
        o.type = attr(e, "type");
        o.mediaType = attr(e, "mediaType");
        o.required = Boolean.parseBoolean(attr(e, "required"));
        o.sequence = Boolean.parseBoolean(attr(e, "sequence"));
        o.ordered = Boolean.parseBoolean(attr(e, "ordered"));
        o.defaultValue = attr(e, "default");
        o.role = attr(e, "role");
        return o;
    }

    // ------------------------------------------------------------------
    // Datatypes model
    // ------------------------------------------------------------------

    public static class DatatypeDef {
        public String id;
        public boolean choice;
        public final List<String> values = new ArrayList<>();
        public final List<String> documentations = new ArrayList<>();
        public String dataType; // for <data type="..."/>
        public String pattern;  // for <param name="pattern"/>
    }

    public static Map<String, DatatypeDef> parseDatatypes(String xml) throws Exception {
        Document doc = parseXml(xml);
        Map<String, DatatypeDef> datatypes = new LinkedHashMap<>();
        for (Element de : childElements(doc.getDocumentElement(), "datatype")) {
            DatatypeDef d = new DatatypeDef();
            d.id = attr(de, "id");
            Element choice = childElement(de, "choice");
            if (choice != null) {
                d.choice = true;
                // pair each <value> with the <a:documentation> that follows it
                NodeList nodes = choice.getChildNodes();
                String lastDoc = null;
                for (int i = 0; i < nodes.getLength(); i++) {
                    Node n = nodes.item(i);
                    if (n.getNodeType() != Node.ELEMENT_NODE)
                        continue;
                    String ln = n.getLocalName() != null ? n.getLocalName() : n.getNodeName();
                    if ("value".equals(ln)) {
                        d.values.add(n.getTextContent().trim());
                        d.documentations.add(lastDoc);
                        lastDoc = null;
                    } else if ("documentation".equals(ln)) {
                        lastDoc = n.getTextContent().trim();
                    }
                }
            } else {
                Element data = childElement(de, "data");
                if (data != null) {
                    d.dataType = attr(data, "type");
                    Element param = childElement(data, "param");
                    if (param != null && "pattern".equals(attr(param, "name")))
                        d.pattern = param.getTextContent().trim();
                }
            }
            datatypes.put(d.id, d);
        }
        return datatypes;
    }

    // ------------------------------------------------------------------
    // Properties model
    // ------------------------------------------------------------------

    public static class PropertyDef {
        public String name;
        public String desc;
        public String value; // may be null (unset)
    }

    public static List<PropertyDef> parseProperties(String xml) throws Exception {
        Document doc = parseXml(xml);
        List<PropertyDef> properties = new ArrayList<>();
        for (Element pe : childElements(doc.getDocumentElement(), "property")) {
            PropertyDef p = new PropertyDef();
            p.name = attr(pe, "name");
            p.desc = attr(pe, "desc");
            p.value = attr(pe, "value");
            properties.add(p);
        }
        return properties;
    }

    // ------------------------------------------------------------------
    // Input file kind detection
    // ------------------------------------------------------------------

    public static class InputKind {
        public static final InputKind DOCX     = new InputKind("docx", "word-to", "docx");
        public static final InputKind DAISY202 = new InputKind("daisy202", "daisy202-to", "daisy202");
        public static final InputKind DAISY3   = new InputKind("daisy3", "daisy3-to", "daisy3");
        public static final InputKind HTML     = new InputKind("html", "html-to", "html");
        public static final InputKind EPUB     = new InputKind("epub", "epub3-to", "epub3");
        public static final InputKind ZEDAI    = new InputKind("zedai", "zedai-to", "zedai");
        public static final InputKind DTBOOK   = new InputKind("dtbook", "dtbook-to", "dtbook");
        public static final InputKind PDF      = new InputKind("pdf", "pdf-to", "pdf");
        public static final InputKind XML      = new InputKind("xml", null, null);
        public static final InputKind UNKNOWN  = new InputKind("unknown", null, null);

        public final String label;
        public final String scriptPrefix; // scripts starting with this prefix accept this input
        public final String fileset;      // matching input-filesets value in scripts.xml

        private InputKind(String label, String scriptPrefix, String fileset) {
            this.label = label;
            this.scriptPrefix = scriptPrefix;
            this.fileset = fileset;
        }

        public boolean isSupported() {
            return scriptPrefix != null;
        }
    }

    /**
     * Analyze a file to determine which conversion scripts can take it as input.
     */
    public static InputKind detectInputKind(File file) {
        if (file == null || !file.isFile())
            return InputKind.UNKNOWN;
        String name = file.getName().toLowerCase();
        if (name.endsWith(".zip")) {
            ZipFile zip = null;
            try {
                zip = new ZipFile(file);
                boolean hasNcc = false;
                boolean hasOpf = false;
                java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    String entry = entries.nextElement().getName().toLowerCase().replace('\\', '/');
                    if (entry.endsWith("ncc.html"))
                        hasNcc = true;
                    if (entry.endsWith(".opf"))
                        hasOpf = true;
                }
                if (hasNcc)
                    return InputKind.DAISY202;
                if (hasOpf)
                    return InputKind.DAISY3;
                return InputKind.UNKNOWN;
            } catch (Exception e) {
                return InputKind.UNKNOWN;
            } finally {
                if (zip != null)
                    try { zip.close(); } catch (Exception e) { }
            }
        }
        if (name.endsWith(".opf"))
            return InputKind.DAISY3;
        if (name.equals("ncc.html"))
            return InputKind.DAISY202;
        if (name.endsWith(".html") || name.endsWith(".htm"))
            return InputKind.HTML;
        if (name.endsWith(".docx"))
            return InputKind.DOCX;
        if (name.endsWith(".epub"))
            return InputKind.EPUB;
        if (name.endsWith(".pdf"))
            return InputKind.PDF;
        if (name.endsWith(".xml")) {
            String root = xmlRootElementName(file);
            if ("dtbook".equals(root))
                return InputKind.DTBOOK;
            if ("document".equals(root))
                return InputKind.ZEDAI;
            return InputKind.XML;
        }
        return InputKind.UNKNOWN;
    }

    private static String xmlRootElementName(File file) {
        XMLStreamReader reader = null;
        try {
            XMLInputFactory factory = XMLInputFactory.newInstance();
            factory.setProperty(XMLInputFactory.SUPPORT_DTD, true);
            factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
            try (InputStream is = new FileInputStream(file)) {
                reader = factory.createXMLStreamReader(is);
                while (reader.hasNext()) {
                    if (reader.next() == XMLStreamReader.START_ELEMENT)
                        return reader.getLocalName();
                }
            }
        } catch (Exception e) {
            return null;
        } finally {
            if (reader != null)
                try { reader.close(); } catch (Exception e) { }
        }
        return null;
    }

    /**
     * Filter the scripts that can take the given input kind as source, based on the
     * script id prefix and cross-checked with the {@code input-filesets} attribute
     * when available.
     */
    public static List<ScriptDef> filterScripts(List<ScriptDef> scripts, InputKind kind) {
        List<ScriptDef> result = new ArrayList<>();
        if (kind == null || !kind.isSupported())
            return result;
        for (ScriptDef s : scripts) {
            if (s.id == null)
                continue;
            boolean prefixMatch = kind.scriptPrefix != null && s.id.startsWith(kind.scriptPrefix);
            boolean filesetMatch = kind.fileset != null && s.inputFilesets.contains(kind.fileset);
            if (prefixMatch || filesetMatch)
                result.add(s);
        }
        Collections.sort(result, new java.util.Comparator<ScriptDef>() {
            public int compare(ScriptDef a, ScriptDef b) {
                String na = a.nicename != null ? a.nicename : a.id;
                String nb = b.nicename != null ? b.nicename : b.id;
                return na.compareToIgnoreCase(nb);
            }
        });
        return result;
    }
}
