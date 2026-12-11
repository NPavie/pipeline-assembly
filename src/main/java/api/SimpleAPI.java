package api;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.StringWriter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URISyntaxException;
import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import java.lang.Thread;

import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerException;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;

import org.daisy.common.spi.CreateOnStart;
import org.daisy.common.spi.ServiceLoader;
import org.daisy.pipeline.datatypes.DatatypeRegistry;
import org.daisy.pipeline.datatypes.DatatypeService;
import org.daisy.pipeline.job.JobFactory;
import org.daisy.pipeline.script.Script;
import org.daisy.pipeline.script.ScriptOption;
import org.daisy.pipeline.script.ScriptRegistry;
import org.daisy.pipeline.script.ScriptService;
import org.daisy.pipeline.script.XProcScriptService;
import org.daisy.pipeline.script.impl.StaxXProcScriptParser;

import org.daisy.common.properties.Properties;
import org.daisy.common.properties.Properties.SettableProperty;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.component.annotations.ReferenceCardinality;
import org.osgi.service.component.annotations.ReferencePolicy;

import xml.DatatypesXmlWriter;
import xml.PropertiesXmlWriter;
import xml.ScriptXmlWriter;
import xml.ScriptsXmlWriter;
import org.w3c.dom.Document;
import com.google.common.base.Optional;


/**
 * A simplified Java API consisting of a {@link #startJob()} method that starts a job based on a
 * script name and a list of options and returns a {@link CommandLineJob}. This object provices
 * convenience methods for monitoring the status and messages. This class is used to build a simple
 * Java CLI (see the {@link CommandLineInterface#main()} method). The simplified API also makes it easier to bridge with
 * other programming languages using JNI.
 */
@Component(
	name = "SimpleAPI",
	immediate = true
)
public class SimpleAPI {

	private ScriptRegistry scriptRegistry;
	private DatatypeRegistry datatypeRegistry;
	private JobFactory jobFactory;

	@Reference(
		name = "script-registry",
		unbind = "-",
		service = ScriptRegistry.class,
		cardinality = ReferenceCardinality.MANDATORY,
		policy = ReferencePolicy.STATIC
	)
	public void setScriptRegistry(ScriptRegistry scriptRegistry) {
		//System.out.println(dateFormat.format(new java.util.Date()) + " : setting script registry ");
		this.scriptRegistry = scriptRegistry;
	}

	@Reference(
		name = "datatype-registry",
		unbind = "-",
		service = DatatypeRegistry.class,
		cardinality = ReferenceCardinality.MANDATORY,
		policy = ReferencePolicy.STATIC
	)
	public void setDatatypeRegistry(DatatypeRegistry datatypeRegistry) {
		//System.out.println(dateFormat.format(new java.util.Date()) + " : setting datatype registry ");
		this.datatypeRegistry = datatypeRegistry;
	}

	@Reference(
		name = "job-factory",
		unbind = "-",
		service = JobFactory.class,
		cardinality = ReferenceCardinality.MANDATORY,
		policy = ReferencePolicy.STATIC
	)
	public void setJobFactory(JobFactory jobFactory) {
		this.jobFactory = jobFactory;
	}

	private Script loadScript(String scriptName) {
		// Fast path: check static XProcScriptService and ScriptService providers directly before
		// calling scriptRegistry.getScript(), which synchronously initializes all ScriptServiceProviders
		// (including Pipeline1ScriptProvider / Pipeline1ClassLoader).
		for (XProcScriptService s : ServiceLoader.load(XProcScriptService.class)) {
			if (scriptName.equals(s.getId())) {
				for (StaxXProcScriptParser parser : ServiceLoader.load(StaxXProcScriptParser.class)) {
					return parseXProcScript(s, parser);
				}
				break;
			}
		}
		for (ScriptService<?> s : ServiceLoader.load(ScriptService.class)) {
			if (scriptName.equals(s.getId())) {
				return s.load();
			}
		}
		ScriptService<?> scriptService = scriptRegistry.getScript(scriptName);
		if (scriptService == null)
			throw new IllegalArgumentException(scriptName + " script not found");
		return scriptService.load();
	}

	private Script parseXProcScript(XProcScriptService service, StaxXProcScriptParser parser) {
		// Attach parser via package-private XProcScriptService.setParser(...) and delegate to
		// ScriptService.load() so we remain binary-compatible across framework-core versions where
		// StaxXProcScriptParser.parse(...) changed signature (e.g. 12.1.0 parse(XProcScriptService)
		// vs 12.1.1+ parse(XProcScriptService, Map<String,String>)) and preserve global property
		// snapshot handling in newer versions.
		try {
			Method setParser = XProcScriptService.class.getDeclaredMethod("setParser", StaxXProcScriptParser.class);
			setParser.setAccessible(true);
			setParser.invoke(service, parser);
			ScriptService<?> scriptService = service;
			return scriptService.load();
		} catch (InvocationTargetException e) {
			Throwable cause = e.getCause();
			if (cause instanceof RuntimeException) {
				throw (RuntimeException) cause;
			}
			if (cause instanceof Error) {
				throw (Error) cause;
			}
			throw new RuntimeException(cause);
		} catch (ReflectiveOperationException e) {
			ScriptService<?> scriptService = scriptRegistry.getScript(service.getId());
			if (scriptService != null) {
				return scriptService.load();
			}
			throw new RuntimeException("Failed to initialize XProcScriptService parser for " + service.getId(), e);
		}
	}

	public CommandLineJob startJob(String scriptName, Map<String,? extends Iterable<String>> options)
			throws IllegalArgumentException, FileNotFoundException, URISyntaxException {
		System.out.println(dateFormat.format(new java.util.Date()) + " : Loading conversion script ... ");
		Script script = loadScript(scriptName);
		System.out.println(dateFormat.format(new java.util.Date()) + " : Creating a conversion job ... ");
		File fileBase = new File(System.getProperty("org.daisy.pipeline.cli.cwd", "."));
		// DEBUG : Print list of options for checking available script options
		// for (ScriptOption opt : script.getOptions()) {
		// 	System.out.println("[INFO] Available option: " + opt.getName());
		// }
		CommandLineJobParser parser = new CommandLineJobParser(script, fileBase);
		for (Map.Entry<String,? extends Iterable<String>> e : options.entrySet())
			for (String value : e.getValue()) {
				try{
					parser.withArgument(e.getKey(), value);
				} catch (IllegalArgumentException ex) {
					System.out.println("[WARNING] ignoring " + e.getKey() + " : " + ex.getMessage());
				}
				
			}
		CommandLineJob job = parser.createJob(jobFactory);
		System.out.println(dateFormat.format(new java.util.Date()) + " : Starting conversion ... ");
		new Thread(job).start();
		return job;
	}

	/**
	 * Start a new job
	 *
	 * @param scriptName the name of the script
	 * @param options the command line arguments, providing the inputs and option values for the
	 *                job, and file locations where results must be stored.
	 * @return The job, wrapped in a {@link CommandLineJob} object for easy monitoring.
	 */
	// public static CommandLineJob startJob(String scriptName, Map<String,? extends Iterable<String>> options)
	// 		throws IllegalArgumentException, FileNotFoundException, URISyntaxException {
	// 	return getInstance()._startJob(scriptName, options);
	// }

	/**
	 * Get the XML descriptors for all available scripts.
	 *
	 * @param withDetails whether to include detailed information about the scripts in the XML descriptors
	 * @return A string containing the XML descriptors for all scripts.
	 * @throws Exception If an error occurs while generating the XML descriptors.
	 */
	public String getScripts(boolean withDetails) throws Exception {
		List<Script> scripts = new ArrayList<>();
		try {
			for (ScriptService<?> s : this.scriptRegistry.getScripts()) {
				try{
					ScriptService<?> _s = this.scriptRegistry.getScript(s.getId());
					scripts.add(_s.load());
				} catch (Exception e) {
					System.err.println("could not load script " + s.getId() + ": " + e.getMessage());
				}
				// ScriptService<?> _s = this.scriptRegistry.getScript(s.getId());
				// scripts.add(_s.load());
			}
			TransformerFactory t = TransformerFactory.newInstance();
			Transformer transformer = t.newTransformer();
			transformer.setOutputProperty(OutputKeys.INDENT, "yes");

			Document scriptsXml = new ScriptsXmlWriter(scripts,"file:///.", withDetails).getXmlDocument();
			DOMSource source = new DOMSource(scriptsXml);
			StringWriter writer = new StringWriter();
			StreamResult result = new StreamResult(writer);
			transformer.transform(source, result);
			writer.close();
			return writer.toString();
		} 
		catch (TransformerException e) {
			throw new Exception("Could not export scripts xml descriptors", e);
		}
		catch (Exception e) {
			throw new Exception("Could not export scripts xml descriptors", e);
		}
	}

	/**
	 * Get the XML descriptor for a specific script, including detailed information about the script.
	 * @param scriptName
	 * @return A string containing the XML descriptor for the specified script.
	 * @throws Exception
	 */
	public String getScriptDetails(String scriptName) throws Exception {
		Script script = loadScript(scriptName);
		TransformerFactory t = TransformerFactory.newInstance();
		try {
			Transformer transformer = t.newTransformer();
			transformer.setOutputProperty(OutputKeys.INDENT, "yes");
			ScriptXmlWriter scriptwriter = new ScriptXmlWriter(script,"file:///.").withDetails();
			Document scriptXml = scriptwriter.getXmlDocument();
			DOMSource source = new DOMSource(scriptXml);
			StringWriter writer = new StringWriter();
			StreamResult result = new StreamResult(writer);
			transformer.transform(source, result);
			writer.close();
			return writer.toString();
		} catch (TransformerException e) {
			throw new Exception("Could not export script xml descriptor", e);
		}
	}

	/**
	 * Get the XML descriptors for all available datatypes.
	 *
	 * @return A string containing the XML descriptors for all datatypes.
	 * @throws Exception If an error occurs while generating the XML descriptors.
	 */
	public String getDatatypes() throws Exception {
		TransformerFactory t = TransformerFactory.newInstance();
		try {
			Transformer transformer = t.newTransformer();
			transformer.setOutputProperty(OutputKeys.INDENT, "yes");
			Document datatypesXml = new DatatypesXmlWriter(this.datatypeRegistry.getDatatypes(),"file:///.").getXmlDocument();
			DOMSource source = new DOMSource(datatypesXml);
			StringWriter writer = new StringWriter();
			StreamResult result = new StreamResult(writer);
			transformer.transform(source, result);
			writer.close();
			return writer.toString();
		} catch (TransformerException e) {
			throw new Exception("Could not export datatypes xml descriptors", e);
		}
	}

	/**
	 * Get the XML descriptors for all available datatypes.
	 *
	 * @return A string containing the XML descriptors for all datatypes.
	 * @throws Exception If an error occurs while generating the XML descriptors.
	 */
	public String getDatatypeDetails(String id) throws Exception {
		Optional<DatatypeService> datatypeService = this.datatypeRegistry.getDatatype(id);
		if (!datatypeService.isPresent())
			throw new IllegalArgumentException(id + " datatype not found");
		
		TransformerFactory t = TransformerFactory.newInstance();
		try {
			Transformer transformer = t.newTransformer();
			transformer.setOutputProperty(OutputKeys.INDENT, "yes");
			Document datatypesXml = datatypeService.get().asDocument();
			DOMSource source = new DOMSource(datatypesXml);
			StringWriter writer = new StringWriter();
			StreamResult result = new StreamResult(writer);
			transformer.transform(source, result);
			writer.close();
			return writer.toString();
		} catch (TransformerException e) {
			throw new Exception("Could not export datatypes xml descriptors", e);
		}
	}

	/**
	 * Get the XML descriptors for all settable properties.
	 *
	 * @return A string containing the XML descriptors for all settable properties.
	 * @throws Exception If an error occurs while generating the XML descriptors.
	 */
	public String getSettableProperties() throws Exception {
		TransformerFactory t = TransformerFactory.newInstance();
		try {
			Transformer transformer = t.newTransformer();
			transformer.setOutputProperty(OutputKeys.INDENT, "yes");

			List<SettableProperty> properties = new ArrayList<>(Properties.getSettableProperties());
			Collections.sort(properties, (o1, o2) -> (o1.getName().compareTo(o2.getName())));

			Document propertiesXml = new PropertiesXmlWriter(properties,"file:///.",true).getXmlDocument();
			DOMSource source = new DOMSource(propertiesXml);
			StringWriter writer = new StringWriter();
			StreamResult result = new StreamResult(writer);
			transformer.transform(source, result);
			writer.close();
			return writer.toString();
		} catch (TransformerException e) {
			throw new Exception("Could not export settable properties xml descriptors", e);
		}
	}

	public void setProperty(String name, String value) throws IllegalArgumentException {
		Set<Properties.SettableProperty> properties = Properties.getSettableProperties();
		for (Properties.SettableProperty p : properties) {
			if (p.getName().equals(name)) {
				p.setValue(value);
				return;
			}
		}
		throw new IllegalArgumentException("Unknown or unsettable property: " + name);
	}

	/**
	 * Singleton thread safe instance of SimpleAPI.
	 */
	private static SimpleAPI INSTANCE;
	private static ClassLoader BASE_CLASS_LOADER;
	private static ClassLoader INSTANCE_CLASS_LOADER;
	/** {@code null} when {@link #INSTANCE} was initialized with the full unfiltered classpath. */
	private static Set<String> INSTANCE_ALLOWED_JARS;

	private static final DateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSX");

	protected SimpleAPI() {
		// private constructor to prevent instantiation
		System.out.println(dateFormat.format(new java.util.Date()) + " : Starting the embedded pipeline API ... ");
	}

	private static ClassLoader getBaseClassLoader() {
		if (BASE_CLASS_LOADER == null) {
			ClassLoader cl = SimpleAPI.class.getClassLoader();
			BASE_CLASS_LOADER = cl != null ? cl : Thread.currentThread().getContextClassLoader();
		}
		return BASE_CLASS_LOADER;
	}

	private static SimpleAPI initWithClassLoader(ClassLoader cl, Set<String> allowedJars) {
		INSTANCE = null;
		Thread.currentThread().setContextClassLoader(cl);
		for (CreateOnStart o : ServiceLoader.load(CreateOnStart.class))
			if (INSTANCE == null && o instanceof SimpleAPI)
				INSTANCE = (SimpleAPI)o;
		if (INSTANCE == null)
			throw new IllegalStateException();
		INSTANCE_CLASS_LOADER = cl;
		INSTANCE_ALLOWED_JARS = allowedJars;
		return INSTANCE;
	}

	/**
	 * Get the singleton {@link SimpleAPI} instance, reusing the currently initialized scope if
	 * already created.
	 */
	public static synchronized SimpleAPI getInstance() {
		if (INSTANCE != null) {
			Thread.currentThread().setContextClassLoader(INSTANCE_CLASS_LOADER);
			return INSTANCE;
		}
		ClassLoader current = Thread.currentThread().getContextClassLoader();
		if (current == null) {
			current = getBaseClassLoader();
		}
		return initWithClassLoader(current, null);
	}

	/**
	 * Get a {@link SimpleAPI} instance initialized with the full unfiltered classpath (required
	 * for enumerating all scripts, datatypes, or settable properties).
	 */
	public static synchronized SimpleAPI getUnfilteredInstance() {
		ClassLoader base = getBaseClassLoader();
		if (INSTANCE != null && INSTANCE_ALLOWED_JARS == null) {
			Thread.currentThread().setContextClassLoader(base);
			return INSTANCE;
		}
		return initWithClassLoader(base, null);
	}

	/**
	 * Get a {@link SimpleAPI} instance scoped to the transitive module JARs needed for
	 * {@code scriptId} and {@code options}.
	 *
	 * <p>If an unfiltered instance or a scoped instance that already covers all required JARs is
	 * active, it is reused immediately. If a narrower scoped instance is active (e.g. the user
	 * switched to a different script or enabled {@code --audio}/{@code --braille} in the GUI),
	 * the scope is expanded cleanly and the SPI layer is reloaded.
	 */
	public static synchronized SimpleAPI getInstanceForScript(String scriptId, Map<String, List<String>> options) {
		ClassLoader base = getBaseClassLoader();
		if (INSTANCE != null && INSTANCE_ALLOWED_JARS == null) {
			Thread.currentThread().setContextClassLoader(base);
			return INSTANCE;
		}
		Set<String> needed = ScriptScopeClassLoader.resolveAllowedJars(scriptId, options);
		if (needed == null || needed.isEmpty()) {
			return getUnfilteredInstance();
		}
		if (INSTANCE != null && INSTANCE_ALLOWED_JARS.containsAll(needed)) {
			Thread.currentThread().setContextClassLoader(INSTANCE_CLASS_LOADER);
			return INSTANCE;
		}
		Set<String> target = new HashSet<>(needed);
		if (INSTANCE_ALLOWED_JARS != null) {
			target.addAll(INSTANCE_ALLOWED_JARS);
		}
		ClassLoader scoped = ScriptScopeClassLoader.create(base, target);
		return initWithClassLoader(scoped, Collections.unmodifiableSet(target));
	}
}
