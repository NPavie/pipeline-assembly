package api;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Queue;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Context {@link ClassLoader} that narrows {@code META-INF/services/*} discovery to the
 * transitive module JARs required by a single DAISY Pipeline script.
 *
 * <p>DAISY Pipeline's SPI layer eagerly instantiates every {@code XProcStepProvider},
 * {@code ExtensionFunctionProvider}, {@code Module}, and {@code ScriptServiceProvider} on the
 * classpath at startup. For single-script CLI runs (e.g. {@code word-to-dtbook}), filtering SPI
 * resources to the script's reachable module closure avoids unpacking and initializing unrelated
 * heavy subsystems (Liblouis, Libhyphen, MathCAT, TTS engines, Pipeline 1, etc.).
 *
 * <p>Falls back transparently to the unfiltered parent {@link ClassLoader} when:
 * <ul>
 *   <li>{@code -Dorg.daisy.pipeline.cli.filter=false} is set;</li>
 *   <li>the requested script is not a known Pipeline 2 module script (e.g. Pipeline 1 or custom
 *       dynamic scripts); or</li>
 *   <li>any error occurs while inspecting the classpath JARs.</li>
 * </ul>
 */
public class ScriptScopeClassLoader extends ClassLoader {

    private static final String FILTER_PROP = "org.daisy.pipeline.cli.filter";
    private static final String MODULE_JAR_PREFIX = "org.daisy.pipeline.modules.";
    private static final String PIPELINE1_JAR_PREFIX = "org.daisy.pipeline.pipeline1-adapter-";
    private static final String SERVICES_PREFIX = "META-INF/services/";
    private static final String CACHE_FILE_NAME = "cli-script-modules.cache";
    private static final String CACHE_VERSION = "v2";

    private static final Pattern URI_ATTR_NAME_FIRST =
        Pattern.compile("<uri\\s+[^>]*name=\"([^\"]+)\"[^>]*uri=\"([^\"]+)\"");
    private static final Pattern URI_ATTR_URI_FIRST =
        Pattern.compile("<uri\\s+[^>]*uri=\"([^\"]+)\"[^>]*name=\"([^\"]+)\"");
    private static final Pattern SCRIPT_ID_PATTERN =
        Pattern.compile("name=\"script\\.id\"[^>]*value=\"([^\"]+)\"");
    private static final Pattern SCRIPT_URL_PATTERN =
        Pattern.compile("name=\"script\\.url\"[^>]*value=\"([^\"]+)\"");
    private static final Pattern DATATYPE_ID_PATTERN =
        Pattern.compile("name=\"data-type\\.id\"[^>]*value=\"([^\"]+)\"");
    private static final Pattern MODULE_URI_PATTERN =
        Pattern.compile("http://www\\.daisy\\.org/pipeline/modules/[^\"'\\s)\\><]+");
    private static final Pattern RELATIVE_REF_PATTERN =
        Pattern.compile("(?:href|uri|schema|stylesheet)\\s*=\\s*\"([^\"#?]+)\"");
    private static final Pattern DATATYPE_REF_PATTERN =
        Pattern.compile("type=\"(px:[^\"]+)\"");

    /**
     * Composite scripts in {@code word-to-dtbook} that chain two or more static scripts via
     * {@code ScriptRegistry}.
     */
    private static final Map<String, List<String>> COMPOSITE_SCRIPTS;
    static {
        Map<String, List<String>> m = new HashMap<>();
        m.put("word-to-html", Arrays.asList("word-to-dtbook", "dtbook-to-html"));
        m.put("word-to-daisy3", Arrays.asList("word-to-dtbook", "dtbook-to-daisy3"));
        m.put("word-to-epub3", Arrays.asList("word-to-dtbook", "dtbook-to-epub3"));
        m.put("word-to-ebraille", Arrays.asList("word-to-dtbook", "dtbook-to-ebraille"));
        m.put("word-to-daisy202", Arrays.asList("word-to-dtbook", "dtbook-to-epub3", "epub3-to-daisy202"));
        m.put("word-to-mp3", Arrays.asList("word-to-dtbook", "dtbook-to-daisy3", "daisy3-to-mp3"));
        COMPOSITE_SCRIPTS = Collections.unmodifiableMap(m);
    }

    private final Set<String> allowedModuleJars;

    private ScriptScopeClassLoader(ClassLoader parent, Set<String> allowedModuleJars) {
        super(parent);
        this.allowedModuleJars = allowedModuleJars;
    }

    /**
     * Create a {@link ScriptScopeClassLoader} restricting module SPI discovery to the given JAR
     * file names.
     */
    public static ClassLoader create(ClassLoader parent, Set<String> allowedModuleJars) {
        return new ScriptScopeClassLoader(parent, Collections.unmodifiableSet(new HashSet<>(allowedModuleJars)));
    }

    /**
     * Resolve the set of allowed module JAR file names for the given {@code scriptId} and CLI
     * {@code options}, or return {@code null} if filtering is disabled or the script cannot be
     * scoped safely (caller should use the unfiltered classpath).
     */
    public static Set<String> resolveAllowedJars(String scriptId, Map<String, List<String>> options) {
        if (scriptId == null || scriptId.isEmpty()) {
            return null;
        }
        if ("false".equalsIgnoreCase(System.getProperty(FILTER_PROP))) {
            return null;
        }
        try {
            List<File> moduleJars = discoverModuleJars();
            if (moduleJars.isEmpty()) {
                return null;
            }
            Set<String> base = resolveBaseModuleJars(scriptId, moduleJars);
            if (base == null || base.isEmpty()) {
                return null;
            }
            return expandOptionalSubsystems(scriptId, options, base, moduleJars);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Build a script-scoped context {@link ClassLoader} for the given {@code scriptId} without
     * CLI option context (e.g. for metadata commands like {@code script --id ...}).
     */
    public static ClassLoader forScript(String scriptId, ClassLoader parent) {
        return forScript(scriptId, Collections.<String, List<String>>emptyMap(), parent);
    }

    /**
     * Build a script-scoped context {@link ClassLoader} for the given {@code scriptId} and CLI
     * {@code options}, or return {@code parent} unchanged if filtering is disabled or the script
     * cannot be scoped safely.
     *
     * <p>Heavy optional subsystems (Braille translators/Liblouis/Libhyphen/Dotify, TTS engines,
     * MathCAT) are only expanded into the allowed JAR set when the script itself requires them or
     * the supplied CLI options enable them. Host modules ({@code braille-common},
     * {@code tts-common}, {@code audio-common}) remain present whenever statically imported by
     * XProc libraries so pipelines compile cleanly with zero providers bound.
     */
    public static ClassLoader forScript(String scriptId, Map<String, List<String>> options, ClassLoader parent) {
        Set<String> allowed = resolveAllowedJars(scriptId, options);
        if (allowed == null || allowed.isEmpty()) {
            return parent;
        }
        return create(parent, allowed);
    }

    @Override
    public Enumeration<URL> getResources(String name) throws IOException {
        Enumeration<URL> all = super.getResources(name);
        if (name == null || !name.startsWith(SERVICES_PREFIX)) {
            return all;
        }
        List<URL> kept = new ArrayList<>();
        while (all.hasMoreElements()) {
            URL url = all.nextElement();
            if (isAllowedServiceUrl(url)) {
                kept.add(url);
            }
        }
        return Collections.enumeration(kept);
    }

    private boolean isAllowedServiceUrl(URL url) {
        String s = url.toString();
        int bang = s.indexOf("!/");
        if (bang < 0) {
            // Directory or non-JAR resource (e.g. system/simple-api)
            return true;
        }
        String jarPath = s.substring(0, bang);
        int lastSlash = Math.max(jarPath.lastIndexOf('/'), jarPath.lastIndexOf('\\'));
        String jarName = lastSlash >= 0 ? jarPath.substring(lastSlash + 1) : jarPath;

        if (jarName.startsWith(PIPELINE1_JAR_PREFIX)) {
            return false;
        }
        if (jarName.startsWith(MODULE_JAR_PREFIX)) {
            return allowedModuleJars.contains(jarName);
        }
        return true;
    }

    private static List<File> discoverModuleJars() {
        String cp = System.getProperty("java.class.path", "");
        if (cp.isEmpty()) {
            return Collections.emptyList();
        }
        Map<String, File> byName = new TreeMap<>();
        String[] entries = cp.split(Pattern.quote(File.pathSeparator));
        for (String entry : entries) {
            if (entry == null || entry.isEmpty()) {
                continue;
            }
            if (entry.endsWith("*")) {
                File dir = new File(entry.substring(0, entry.length() - 1));
                File[] files = dir.listFiles();
                if (files != null) {
                    for (File f : files) {
                        if (f.isFile() && f.getName().startsWith(MODULE_JAR_PREFIX) && f.getName().endsWith(".jar")) {
                            byName.put(f.getName(), f);
                        }
                    }
                }
            } else {
                File f = new File(entry);
                if (f.isFile() && f.getName().startsWith(MODULE_JAR_PREFIX) && f.getName().endsWith(".jar")) {
                    byName.put(f.getName(), f);
                }
            }
        }
        return new ArrayList<>(byName.values());
    }

    private static Set<String> resolveBaseModuleJars(String scriptId, List<File> moduleJars) throws Exception {
        String fingerprint = computeFingerprint(moduleJars);
        File cacheFile = getCacheFile();
        Properties cache = loadCache(cacheFile, fingerprint);

        String cached = cache.getProperty("script." + scriptId);
        if (cached != null) {
            if (cached.isEmpty()) {
                return null; // Known non-module / dynamic script -> unfiltered fallback
            }
            Set<String> result = new HashSet<>();
            for (String jar : cached.split(",")) {
                if (!jar.isEmpty()) {
                    result.add(jar);
                }
            }
            return result;
        }

        // Cache miss: compute base transitive module JAR closure via file-level reachability
        Set<String> resolved = computeBaseScriptClosure(scriptId, moduleJars);
        if (resolved == null) {
            cache.setProperty("script." + scriptId, "");
        } else {
            List<String> sorted = new ArrayList<>(resolved);
            Collections.sort(sorted);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < sorted.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(sorted.get(i));
            }
            cache.setProperty("script." + scriptId, sb.toString());
        }
        saveCache(cacheFile, fingerprint, cache);
        return resolved;
    }

    private static Set<String> expandOptionalSubsystems(
            String scriptId,
            Map<String, List<String>> options,
            Set<String> baseJars,
            List<File> moduleJars) {
        List<String> allJarNames = new ArrayList<>(moduleJars.size());
        for (File jar : moduleJars) {
            allJarNames.add(jar.getName());
        }

        boolean includeBraille = needsBraille(scriptId, options);
        boolean includeTts = needsTts(scriptId, options);

        Set<String> expanded = new HashSet<>(baseJars);
        for (String j : baseJars) {
            if (j.contains("file-utils-")) {
                addMatchingJars(allJarNames, expanded, "html-utils-");
            }
            if (includeBraille && (j.contains("braille-common-") || j.contains("braille-css-utils-")
                    || j.contains("dotify-utils-") || j.contains("pef-utils-"))) {
                addMatchingJars(allJarNames, expanded, ".braille.");
                addMatchingJars(allJarNames, expanded, "mathcat-adapter-");
                addMatchingJars(allJarNames, expanded, "asciimath-utils-");
            }
            if (includeTts && (j.contains("tts-common-") || j.contains("audio-common-"))) {
                addMatchingJars(allJarNames, expanded, ".tts-");
                addMatchingJars(allJarNames, expanded, ".audio-");
                addMatchingJars(allJarNames, expanded, "mathcat-adapter-");
                addMatchingJars(allJarNames, expanded, "asciimath-utils-");
            }
            if (j.contains("ocr-utils-")) {
                addMatchingJars(allJarNames, expanded, ".ocr-");
            }
        }

        // Include native platform fragment JARs (e.g. liblouis-utils-6.5.0-windows.jar)
        Set<String> withFragments = new HashSet<>(expanded);
        for (String j : expanded) {
            if (j.endsWith(".jar")) {
                String prefix = j.substring(0, j.length() - 4) + "-";
                for (String cand : allJarNames) {
                    if (cand.startsWith(prefix)) {
                        withFragments.add(cand);
                    }
                }
            }
        }
        return withFragments;
    }

    private static boolean needsBraille(String scriptId, Map<String, List<String>> options) {
        String id = scriptId.toLowerCase();
        if (id.contains("pef") || id.contains("braille")) {
            return true;
        }
        if (options == null || options.isEmpty()) {
            return false;
        }
        for (Map.Entry<String, List<String>> e : options.entrySet()) {
            String key = e.getKey().toLowerCase();
            if (key.contains("braille") || key.contains("pef") || key.equals("transform")) {
                if (hasTruthyOptionValue(e.getValue())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean needsTts(String scriptId, Map<String, List<String>> options) {
        String id = scriptId.toLowerCase();
        if (id.contains("mp3") || id.contains("audio") || id.contains("tts")) {
            return true;
        }
        // epub3-to-epub3 defaults --audio to 'default' (which may run TTS unless explicitly disabled)
        if ("epub3-to-epub3".equals(id)) {
            if (options == null || !options.containsKey("audio")) {
                return true;
            }
            return hasTruthyOptionValue(options.get("audio"));
        }
        // daisy3-to-epub3 / daisy202-to-epub3 may transcode existing audio unless mediaoverlays=false
        if ("daisy3-to-epub3".equals(id) || "daisy202-to-epub3".equals(id)) {
            if (options != null && options.containsKey("mediaoverlays")
                    && !hasTruthyOptionValue(options.get("mediaoverlays"))) {
                return false;
            }
            return true;
        }
        if (options == null || options.isEmpty()) {
            return false;
        }
        for (Map.Entry<String, List<String>> e : options.entrySet()) {
            String key = e.getKey().toLowerCase();
            if (key.equals("audio") || key.equals("tts-config") || key.equals("include-tts-log")) {
                if (hasTruthyOptionValue(e.getValue())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasTruthyOptionValue(List<String> values) {
        if (values == null || values.isEmpty()) {
            return false;
        }
        for (String v : values) {
            if (v == null) continue;
            String trimmed = v.trim();
            if (!trimmed.isEmpty()
                    && !"false".equalsIgnoreCase(trimmed)
                    && !"none".equalsIgnoreCase(trimmed)
                    && !"off".equalsIgnoreCase(trimmed)) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> computeBaseScriptClosure(String scriptId, List<File> moduleJars) throws IOException {
        List<String> rootScripts = COMPOSITE_SCRIPTS.containsKey(scriptId)
            ? COMPOSITE_SCRIPTS.get(scriptId)
            : Collections.singletonList(scriptId);

        Map<String, ZipFile> zipFiles = new HashMap<>();
        Map<String, JarEntryRef> exactUriMap = new HashMap<>();
        Map<String, JarEntryRef> prefixUriMap = new HashMap<>();
        Map<String, JarEntryRef> scriptEntryMap = new HashMap<>();
        Map<String, String> datatypeToJar = new HashMap<>();
        Set<String> lexServiceJars = new HashSet<>();
        List<String> allJarNames = new ArrayList<>(moduleJars.size());

        try {
            for (File jar : moduleJars) {
                String jarName = jar.getName();
                allJarNames.add(jarName);
                ZipFile zf = new ZipFile(jar);
                zipFiles.put(jarName, zf);

                // 1. Parse META-INF/catalog.xml
                ZipEntry catalog = zf.getEntry("META-INF/catalog.xml");
                if (catalog != null) {
                    String txt = readEntryAsString(zf, catalog);
                    parseCatalogUris(txt, URI_ATTR_NAME_FIRST, true, jarName, exactUriMap, prefixUriMap);
                    parseCatalogUris(txt, URI_ATTR_URI_FIRST, false, jarName, exactUriMap, prefixUriMap);
                }

                // 2. Scan OSGI-INF/*.xml and META-INF/services/*
                Enumeration<? extends ZipEntry> entries = zf.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry e = entries.nextElement();
                    String fn = e.getName();
                    if (fn.startsWith("OSGI-INF/") && fn.endsWith(".xml")) {
                        String txt = readEntryAsString(zf, e);
                        Matcher sidM = SCRIPT_ID_PATTERN.matcher(txt);
                        Matcher surlM = SCRIPT_URL_PATTERN.matcher(txt);
                        if (sidM.find() && surlM.find()) {
                            String sid = sidM.group(1);
                            String surl = surlM.group(1);
                            if (surl.startsWith("/")) {
                                surl = surl.substring(1);
                            }
                            scriptEntryMap.put(sid, new JarEntryRef(jarName, surl));
                        }
                        Matcher dtM = DATATYPE_ID_PATTERN.matcher(txt);
                        if (dtM.find()) {
                            datatypeToJar.put(dtM.group(1), jarName);
                        }
                    } else if ("META-INF/services/org.daisy.pipeline.nlp.lexing.LexService".equals(fn)) {
                        lexServiceJars.add(jarName);
                    }
                }
            }

            // Ensure all root scripts exist as static XProc scripts
            Queue<JarEntryRef> queue = new ArrayDeque<>();
            Set<String> visitedFiles = new HashSet<>();
            Set<String> visitedJars = new HashSet<>();

            for (String rootId : rootScripts) {
                JarEntryRef start = scriptEntryMap.get(rootId);
                if (start == null) {
                    return null; // Unknown / dynamic / Pipeline 1 script -> fall back to unfiltered
                }
                visitedJars.add(start.jarName);
                String key = start.jarName + "|" + start.entryPath;
                if (visitedFiles.add(key)) {
                    queue.add(start);
                }
            }

            // BFS file-level reachability over XPL/XSL/XML/CSS/RNG/SCH files
            while (!queue.isEmpty()) {
                JarEntryRef ref = queue.poll();
                ZipFile zf = zipFiles.get(ref.jarName);
                if (zf == null) continue;
                ZipEntry entry = zf.getEntry(ref.entryPath);
                if (entry == null || entry.isDirectory()) continue;

                String txt = readEntryAsString(zf, entry);
                int lastSlash = ref.entryPath.lastIndexOf('/');
                String baseDir = lastSlash >= 0 ? ref.entryPath.substring(0, lastSlash + 1) : "";

                // 1. Absolute DAISY Pipeline module URIs
                Matcher mUri = MODULE_URI_PATTERN.matcher(txt);
                while (mUri.find()) {
                    String uri = mUri.group();
                    JarEntryRef target = resolveCatalogUri(uri, exactUriMap, prefixUriMap);
                    if (target != null) {
                        visitedJars.add(target.jarName);
                        String tk = target.jarName + "|" + target.entryPath;
                        if (visitedFiles.add(tk)) {
                            queue.add(target);
                        }
                    }
                }

                // 2. Relative href/uri/schema/stylesheet paths inside the same JAR
                Matcher mRel = RELATIVE_REF_PATTERN.matcher(txt);
                while (mRel.find()) {
                    String rel = mRel.group(1);
                    if (rel.isEmpty() || rel.indexOf(':') >= 0 || rel.indexOf('{') >= 0 || rel.startsWith("$")) {
                        continue;
                    }
                    String norm = normalizePath(baseDir + rel);
                    if (zf.getEntry(norm) != null) {
                        String tk = ref.jarName + "|" + norm;
                        if (visitedFiles.add(tk)) {
                            queue.add(new JarEntryRef(ref.jarName, norm));
                        }
                    }
                }

                // 3. Datatype references (type="px:...")
                Matcher mDt = DATATYPE_REF_PATTERN.matcher(txt);
                while (mDt.find()) {
                    String dtJar = datatypeToJar.get(mDt.group(1));
                    if (dtJar != null) {
                        visitedJars.add(dtJar);
                    }
                }
            }

            // Always include LexService providers when nlp-common is reached (lightweight)
            Set<String> base = new HashSet<>(visitedJars);
            for (String j : visitedJars) {
                if (j.contains("nlp-common-")) {
                    base.addAll(lexServiceJars);
                }
            }
            return base;
        } finally {
            for (ZipFile zf : zipFiles.values()) {
                try {
                    zf.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static void addMatchingJars(List<String> allJarNames, Set<String> target, String substring) {
        for (String j : allJarNames) {
            if (j.contains(substring)) {
                target.add(j);
            }
        }
    }

    private static void parseCatalogUris(
            String txt, Pattern p, boolean nameFirst, String jarName,
            Map<String, JarEntryRef> exactUriMap, Map<String, JarEntryRef> prefixUriMap) {
        Matcher m = p.matcher(txt);
        while (m.find()) {
            String name = nameFirst ? m.group(1) : m.group(2);
            String uri = nameFirst ? m.group(2) : m.group(1);
            if (uri.startsWith("http:") || uri.startsWith("https:")) {
                continue;
            }
            String resolved = normalizePath("META-INF/" + uri);
            if (name.endsWith("/")) {
                if (!resolved.isEmpty() && !resolved.endsWith("/")) {
                    resolved = resolved + "/";
                }
                prefixUriMap.put(name, new JarEntryRef(jarName, resolved));
            } else {
                exactUriMap.put(name, new JarEntryRef(jarName, resolved));
            }
        }
    }

    private static JarEntryRef resolveCatalogUri(
            String uri, Map<String, JarEntryRef> exactUriMap, Map<String, JarEntryRef> prefixUriMap) {
        JarEntryRef exact = exactUriMap.get(uri);
        if (exact != null) {
            return exact;
        }
        String bestPrefix = null;
        JarEntryRef bestRef = null;
        for (Map.Entry<String, JarEntryRef> e : prefixUriMap.entrySet()) {
            String prefix = e.getKey();
            if (uri.startsWith(prefix) && (bestPrefix == null || prefix.length() > bestPrefix.length())) {
                bestPrefix = prefix;
                bestRef = e.getValue();
            }
        }
        if (bestRef != null) {
            String suffix = uri.substring(bestPrefix.length());
            return new JarEntryRef(bestRef.jarName, normalizePath(bestRef.entryPath + suffix));
        }
        return null;
    }

    private static String normalizePath(String path) {
        String[] parts = path.replace('\\', '/').split("/");
        List<String> stack = new ArrayList<>(parts.length);
        for (String seg : parts) {
            if (seg.isEmpty() || ".".equals(seg)) {
                continue;
            }
            if ("..".equals(seg)) {
                if (!stack.isEmpty()) {
                    stack.remove(stack.size() - 1);
                }
            } else {
                stack.add(seg);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < stack.size(); i++) {
            if (i > 0) sb.append('/');
            sb.append(stack.get(i));
        }
        return sb.toString();
    }

    private static String readEntryAsString(ZipFile zf, ZipEntry entry) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (InputStream is = zf.getInputStream(entry);
             BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            char[] buf = new char[4096];
            int n;
            while ((n = br.read(buf)) >= 0) {
                sb.append(buf, 0, n);
            }
        }
        return sb.toString();
    }

    private static String computeFingerprint(List<File> moduleJars) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        md.update(CACHE_VERSION.getBytes(StandardCharsets.UTF_8));
        for (File f : moduleJars) {
            String sig = f.getName() + ":" + f.length() + ":" + f.lastModified() + "\n";
            md.update(sig.getBytes(StandardCharsets.UTF_8));
        }
        byte[] digest = md.digest();
        StringBuilder hex = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            hex.append(Character.forDigit((b >> 4) & 0xF, 16));
            hex.append(Character.forDigit(b & 0xF, 16));
        }
        return hex.toString();
    }

    private static File getCacheFile() {
        String dataDir = System.getenv("PIPELINE2_DATA");
        if (dataDir != null && !dataDir.isEmpty()) {
            File dir = new File(dataDir);
            if (dir.isDirectory() || dir.mkdirs()) {
                return new File(dir, CACHE_FILE_NAME);
            }
        }
        String logDir = System.getProperty("org.daisy.pipeline.logdir");
        if (logDir != null && !logDir.isEmpty()) {
            File parent = new File(logDir).getParentFile();
            if (parent != null && (parent.isDirectory() || parent.mkdirs())) {
                return new File(parent, CACHE_FILE_NAME);
            }
        }
        return null;
    }

    private static Properties loadCache(File cacheFile, String fingerprint) {
        Properties props = new Properties();
        if (cacheFile == null || !cacheFile.isFile()) {
            return props;
        }
        try (FileInputStream fis = new FileInputStream(cacheFile)) {
            props.load(fis);
            if (!fingerprint.equals(props.getProperty("fingerprint"))) {
                props.clear();
            }
        } catch (IOException ignored) {
            props.clear();
        }
        return props;
    }

    private static void saveCache(File cacheFile, String fingerprint, Properties props) {
        if (cacheFile == null) {
            return;
        }
        props.setProperty("fingerprint", fingerprint);
        try (FileOutputStream fos = new FileOutputStream(cacheFile)) {
            props.store(fos, "DAISY Pipeline CLI script module dependency cache");
        } catch (IOException ignored) {
            // Read-only data directory: proceed without caching
        }
    }

    private static final class JarEntryRef {
        final String jarName;
        final String entryPath;

        JarEntryRef(String jarName, String entryPath) {
            this.jarName = jarName;
            this.entryPath = entryPath;
        }
    }
}
