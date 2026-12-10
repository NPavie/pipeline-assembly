# Upstream Startup Performance Recommendations (DAISY Pipeline 2)

## Context & Executive Summary

Profiling single-shot embedded CLI execution (`pipeline2 cli word-to-dtbook ...`) on Windows (OpenJDK 17.0.7, DAISY Pipeline assembly `1.15.5` / framework `1.15.7` / modules `1.15.5`) shows **~10–13 seconds** of startup latency before the conversion job even begins:

- **~6–8 seconds** inside `SimpleAPI.getInstance()` (SPI initialization)
- **~3.5–4.8 seconds** inside `ScriptRegistry.getScript("word-to-dtbook")` + `scriptService.load()`

Sampling stack traces and timestamped DEBUG logs show that **~85–90% of startup time** is spent in a small set of upstream bottlenecks—most notably repeated `ZipFileSystem` open/close thrashing on Windows, synchronous initialization of `Pipeline1ScriptProvider` even when a Pipeline 2 script was already found, and eager native-library/resource unpacking in SPI constructors for subsystems that are never used during the run.

Fixing these upstream will improve startup time across **all** execution modes (embedded CLI, embedded Swing UI, webservice cold start, and Braille/TTS scripts alike), without needing assembly-side SPI filtering workarounds.

---

## Profiling Breakdown

Measured on Windows 10/11, embedded Temurin JRE 17.0.7, 161 JARs on classpath (`system/common/*`):

| Bottleneck | Measured Cost | Upstream Artifact(s) |
|---|---:|---|
| 1. Repeated `ZipFileSystem` open/close per JAR resource (Liblouis tables, Module catalogs, MathCAT rules, Pipeline 1 JAR scan) | **~4.5–5.5s** *(spread across items below)* | `common-utils`, `modules-registry` |
| 2. Synchronous `ScriptServiceProvider` loading → `Pipeline1ClassLoader` scanning/extracting nested JARs | **~3.4s** | `framework-core`, `pipeline1-adapter` |
| 3. Eager Braille / Liblouis / Libhyphen / `file2brl` unpacking & initialization | **~3.3s** | `calabash-adapter`, `braille-common`, `liblouis-utils`, `libhyphen-utils` |
| 4. Eager MathCAT native DLL + recursive rules directory extraction to temp disk | **~0.9–1.0s** | `saxon-adapter`, `mathcat-adapter` |
| 5. Eager `DefaultModuleRegistry` catalog loading across all 50+ modules | **~1.3s** | `modules-registry` |
| 6. Eager `Ace` / `ESpeak` / `Qfrency` PATH scanning (`BinaryFinder`) + DEBUG log flushing | **~0.7s** | `common-utils`, `ace-adapter`, `tts-adapter-*` |

Top leaf (self-time) native frames on the main thread during startup:

1. `sun.nio.fs.WindowsNativeDispatcher.FindFirstFile0` (`ZipFileSystem.close()` → `ZipFileSystemProvider.removeFileSystem` → `WindowsPath.toRealPath`)
2. `sun.nio.fs.WindowsNativeDispatcher.CreateFile0` (`ZipFileSystem.<init>` + `Files.copy` extracting nested JARs/rules)
3. `java.io.WinNTFileSystem.getBooleanAttributes` (`BinaryFinder.find` + `URLs.getCurrentJAR` / `File.exists`)
4. `sun.nio.fs.WindowsNativeDispatcher.GetFileAttributesEx0` (`ZipPath.toUri` / `Files.readAttributes` / `Files.isWritable`)
5. `sun.nio.fs.WindowsNativeDispatcher.GetFileSecurity0` (`ZipFileSystem.<init>` checking `Files.isWritable` via Windows ACLs)

---

## Recommendations

### 1. Stop Opening & Closing a New `ZipFileSystem` per Resource Lookup *(Highest cross-cutting impact)*

**Affected components:**
- `org.daisy.pipeline:common-utils` (`6.7.0`)
  - `org.daisy.common.file.URLs.getResourceFromJAR(String, Class<?>)` / `getResourceFromJAR(String, Path)`
  - `org.daisy.common.file.URLs.listResourcesFromJAR(String, Path)`
- `org.daisy.pipeline:modules-registry` (`5.0.2`)
  - `org.daisy.pipeline.modules.Module$1.loadResource(String)`

**Root cause:**
Both `URLs.getResourceFromJAR` and `Module$1.loadResource` call `FileSystems.newFileSystem(...)` to check whether a single entry exists inside a JAR, build a `jar:file:...!/...` URL, and immediately call `fs.close()`.

On Windows, every `ZipFileSystem` lifecycle triggers:
- `Files.isWritable` → `GetFileSecurity0` (NTFS ACL query) + `GetFileAttributesEx0`
- Full ZIP Central Directory parsing (`initCEN` + `buildNodeTree`)
- `ZipFileSystem.close()` → `removeFileSystem` → `WindowsPath.toRealPath()` → `FindFirstFile0` per path segment

Because `BundledResourcePath.activate()` (e.g. `LiblouisTablePath_default_liblouis_tables`) calls `URLs.getResourceFromJAR` for **every table file** in the JAR, `Module.parseCatalog()` calls `Module$1.loadResource` for **every `<uri>` / `<public>` entry** across all ~50 module catalogs, and `JarIsolatedClassLoader.listClasses()` calls `URLs.listResourcesFromJAR` recursively for **every directory**, the same JAR files are opened, indexed, ACL-checked, and closed **hundreds to thousands of times** during a single startup.

**Recommended fix:**
- Use `java.util.zip.ZipFile` / `java.util.jar.JarFile` (or a thread-safe cached `Map<Path, Set<String>>` of JAR entry names / cached read-only `ZipFile` instances) instead of `FileSystems.newFileSystem(...)` for read-only existence checks and directory listings.
- Note that `JarFile` / `ZipFile` opens read-only without NTFS ACL writeability checks (`GetFileSecurity0`) and without `toRealPath()` cleanup, and indexing a JAR's entry names once per JAR makes subsequent existence/listing checks O(1) in-memory lookups (~0 ms).
- Additionally, in `URLs.getCurrentJAR(Class<?>)`, cache `Class<?> -> File` (or `CodeSource -> File`) to avoid repeated `File.exists()` syscalls.

**Expected impact:** Eliminates ~4–5 seconds of Windows syscall overhead across Liblouis, Module initialization, MathCAT, and Pipeline 1 startup.

---

### 2. Short-Circuit `ScriptRegistry.getScript(String)` Before Loading `ScriptServiceProvider`s

**Affected components:**
- `org.daisy.pipeline:framework-core` (`12.1.0`): `org.daisy.pipeline.script.ScriptRegistry`

**Root cause:**
In `ScriptRegistry.getScript(String id)`:
1. `scripts.get(id)` is initially empty, so it calls `update()`.
2. Inside `update()` (`lambda$update$1`), static scripts from `SPIHelper.getScripts()` are registered in **~100ms** (at which point `word-to-dtbook` and all other 35 static Pipeline 2 scripts are already in `this.scripts`).
3. However, `update()` then **synchronously** executes:
   ```java
   List<ScriptServiceProvider> providers = Lists.newArrayList(SPIHelper.getScriptProviders());
   ```
   before submitting provider tasks to the thread pool and returning.
4. Instantiating `Pipeline1ScriptProvider_SPI` inside `ServiceLoader` blocks the calling thread for **~3.3 seconds**—even though the requested script was already registered in step 2.

**Recommended fix:**
1. Split static script registration from dynamic `ScriptServiceProvider` loading, or check `scripts.get(id)` immediately after registering `SPIHelper.getScripts()` and return immediately on a hit without calling `SPIHelper.getScriptProviders()`.
2. Move `SPIHelper.getScriptProviders()` iteration itself onto the background executor thread (instead of calling `Lists.newArrayList(...)` synchronously on the caller's thread) so `getScript(id)` only waits on providers when `id` is not a static script—and can return as soon as the matching provider registers `id`.
3. Optionally, mark the thread pool created in `ScriptRegistry.update()` with daemon threads (currently `Executors.newFixedThreadPool(...)` creates non-daemon threads that can keep the JVM alive if `main()` exits via an uncaught exception).

**Expected impact:** Saves **~3.3–3.5 seconds** on every CLI/embedded invocation of any static Pipeline 2 script (and avoids blocking on `Pipeline1ScriptProvider` for non-Pipeline 1 dynamic scripts as well).

---

### 3. Defer Heavy Initialization in `Pipeline1ScriptProvider`, `Liblouis`, `Libhyphen`, and `MathCAT`

**Affected components:**
- `org.daisy.pipeline:pipeline1-adapter` (`1.1.3`): `Pipeline1ScriptProvider` / `Pipeline1ClassLoader` / `JarIsolatedClassLoader`
- `org.daisy.pipeline.modules:braille-liblouis-utils` (`6.5.0`): `LiblouisTableJnaImplProvider`, `LiblouisTranslatorJnaImplProvider`, `LiblouisutdmlProcessBuilderImpl`
- `org.daisy.pipeline.modules:braille-libhyphen-utils` (`3.5.1`): `LibhyphenJnaImpl`
- `org.daisy.pipeline.modules:mathcat-adapter` (`1.0.2`): `MathCAT`

**Root cause:**
Because `ds-to-spi` instantiates and activates components inside their `*_SPI` constructors when `ServiceLoader` iterates them, any heavy work performed in constructors, `<clinit>`, or `@Activate` runs unconditionally on startup—even if the service is never invoked:

- **`Pipeline1ScriptProvider` / `Pipeline1ClassLoader` (~3.3s):** `Pipeline1ClassLoader.<init>` calls `JarIsolatedClassLoader.addJarRecursively()` and `listClasses()`, unpacking nested JARs to temporary files and scanning every class via `ZipFileSystem` before any Pipeline 1 script is run.
  - *Fix:* Defer `Pipeline1ClassLoader` creation / nested JAR extraction until a Pipeline 1 script is actually loaded or executed (metadata for available Pipeline 1 scripts can be read cheaply from XML descriptors without initializing the isolated classloader).
- **`Liblouis` & `Libhyphen` (~3.3s):** `LiblouisTableJnaImplProvider.activate()` unpacks `liblouis.dll`, `libxml2.dll`, `liblouisutdml.dll`, `file2brl.exe`, loads `jnidispatch.dll` and `liblouis.dll` via JNA, and `LiblouisTranslatorJnaImplProvider.<clinit>` parses Braille CSS eagerly.
  - *Fix:* Defer native DLL unpacking, `Louis.getLibrary()` loading, table path indexing, and static CSS parsing to first actual translation/table lookup (lazy holder / `Suppliers.memoize`).
- **`MathCAT` (~0.9–1.0s):** `MathCAT.<init>` extracts the native MathCAT DLL via JNA and runs `MathCAT.copyFromJarRecursively(...)` to copy the entire rules directory tree to a new temp directory on **every** JVM startup.
  - *Fix:* Defer native library extraction and rules copying until the first MathML-to-speech/braille call. Furthermore, extract into a deterministic versioned cache directory (e.g. under `$PIPELINE2_DATA/cache/mathcat-<version>/`) so rules are extracted once instead of re-copied on every CLI run.

**Expected impact:** Eliminates **~4–7 seconds** of unnecessary disk I/O, decompression, and native DLL loading whenever those subsystems aren't used, and speeds up repeat runs even when they are used.

---

### 4. Make `XProcStepProvider` and `ExtensionFunctionProvider` Binding Lazy (or Lightweight)

**Affected components:**
- `org.daisy.pipeline:calabash-adapter` (`7.1.1`): `XProcRuntimeFactoryImpl` / `XProcRuntimeFactoryImpl_SPI`
- `org.daisy.pipeline:saxon-adapter` (`5.8.2`): `XPathFunctionRegistry` / `XPathFunctionRegistry_SPI`
- `org.daisy.pipeline:ds-to-spi` (annotation processor / runtime)

**Root cause:**
`XProcRuntimeFactoryImpl_SPI.<init>()` eagerly instantiates **all 39 `XProcStepProvider`s**, even though `XProcRuntimeFactoryImpl.addStep(provider, props)` only reads `props.get("type")` and stores `provider` in a map—never calling `provider.newStep(...)` unless a pipeline actually executes that step.

Similarly, `XPathFunctionRegistry_SPI.<init>()` eagerly instantiates **all 32 `ExtensionFunctionProvider`s**, and `SynthesizeProvider_SPI` / `AceProvider_SPI` eagerly initialize every TTS engine (`ESpeakService`, `QfrencyService`, `Sapi`, `Acapela`, etc.) and external binary checker.

**Recommended fix:**
- Either ensure every `XProcStepProvider` / `ExtensionFunctionProvider` / `TTSService` / `AceProvider` keeps its constructor and `@Activate` method free of I/O, PATH scanning, and native loading (deferring initialization to `newStep(...)` / `call(...)` / `newEngine(...)`), **or**
- Enhance `ds-to-spi` / `XProcRuntimeFactoryImpl` to support lazy service references (reading component properties such as `type` from lightweight metadata / proxy wrappers and only instantiating the real provider when `newStep(QName, ...)` is called for that `QName`).

---

### 5. Optimize `BinaryFinder` PATH Probing and Logging

**Affected components:**
- `org.daisy.pipeline:common-utils` (`6.7.0`): `org.daisy.common.shell.BinaryFinder`
- `org.daisy.pipeline.modules:ace-adapter`, `tts-adapter-espeak`, `tts-adapter-qfrency`, `audio-encoder-lame`

**Root cause:**
On Windows, `BinaryFinder.find()` checks 5 extensions (`.exe`, `.bat`, `.cmd`, `.bin`, `""`) across every directory in `%PATH%` (~50+ entries on typical developer machines) and logs every probe at `DEBUG`. Combined with eager initialization of `AceProvider`, `ESpeakService`, `QfrencyService`, and `LameEncoderService`, this generated **6,375 DEBUG log lines** (each flushed to disk) and hundreds of `File.isFile()` syscalls on startup—taking ~0.7s.

**Recommended fix:**
1. Defer `BinaryFinder.find(...)` calls out of component `@Activate` / constructors until the service is actually queried for availability or executed (or run asynchronously / lazily).
2. Lower per-directory probe logs in `BinaryFinder` from `DEBUG` to `TRACE` (keep a single `DEBUG` summary line per binary lookup), and/or suppress `org.daisy.common.shell.BinaryFinder` to `INFO` in default `logback.xml`.

---

## Suggested Implementation Priority

1. **Quick wins (low risk, immediate ~4–5s gain):**
   - Short-circuit `ScriptRegistry.getScript(id)` before loading `ScriptServiceProvider`s (#2).
   - Defer `Pipeline1ClassLoader` nested JAR extraction (#3).
   - Change `BinaryFinder` per-directory logs to `TRACE` and defer `BinaryFinder.find` out of `@Activate` (#5).
2. **Core architectural fix (biggest broad impact across Windows & all modes):**
   - Replace per-lookup `FileSystems.newFileSystem` + `close()` in `URLs` and `Module` with cached `ZipFile` / `JarFile` entry lookup (#1).
3. **Eliminate remaining unused startup work:**
   - Lazy-initialize `Liblouis`, `Libhyphen`, `MathCAT` (with persistent versioned rules cache), and heavy `XProcStepProvider` / `TTSService` implementations (#3, #4).
