package checker;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Value;

import java.beans.ConstructorProperties;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Unified checker catalog.
 *
 * <p>Manifest declarations ({@code isovista-checkers.json}) map each checker selection key to one
 * concrete checker name, resolved isolation level, supported history formats, counterexample
 * formats, runtime type and process isolation policy. Code modules (explicit built-in list plus
 * optional {@link CheckerExtension} service providers) supply fresh-instance factories and
 * stateless format adapters. A (selection key, format) pair is runnable only when declared in the
 * manifest AND adapted by the module; startup validation requires the two sets to match exactly.</p>
 *
 * <p>{@link #toJson()} serializes only the manifest file entries and never initializes checker
 * implementation classes, solver native libraries or worker processes.</p>
 */
public final class CheckerCatalog {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Map<String, Entry> MANIFEST_CONFIGS = load();
    private static final Object REGISTRY_LOCK = new Object();

    private CheckerCatalog() {}

    @Value
    public static class Entry {
        String config;
        String checker;
        IsolationLevel isolation;
        String label;
        CheckerRuntime runtime;
        ProcessIsolationPolicy processIsolation;
        List<String> formats;
        List<String> counterexamples;
        boolean registerComparison;

        @ConstructorProperties({"config", "checker", "isolation", "label", "runtime", "processIsolation",
                "formats", "counterexamples", "registerComparison"})
        public Entry(String config, String checker, IsolationLevel isolation, String label,
                     CheckerRuntime runtime, ProcessIsolationPolicy processIsolation,
                     List<String> formats, List<String> counterexamples, boolean registerComparison) {
            this.config = Objects.requireNonNull(config, "config");
            this.checker = Objects.requireNonNull(checker, "checker");
            this.isolation = Objects.requireNonNull(isolation, "isolation");
            this.label = Objects.requireNonNull(label, "label");
            this.runtime = Objects.requireNonNull(runtime, "runtime");
            this.processIsolation = Objects.requireNonNull(processIsolation, "processIsolation");
            this.formats = List.copyOf(Objects.requireNonNull(formats, "formats"));
            this.counterexamples = List.copyOf(Objects.requireNonNull(counterexamples, "counterexamples"));
            this.registerComparison = registerComparison;
        }
    }

    /** Pairing of one manifest selection entry with one code module for dynamic registration. */
    @Value
    public static class Registration {
        Entry entry;
        CheckerModule module;

        @ConstructorProperties({"entry", "module"})
        public Registration(Entry entry, CheckerModule module) {
            this.entry = Objects.requireNonNull(entry, "entry");
            this.module = Objects.requireNonNull(module, "module");
        }
    }

    private static final class Registry {
        final Map<String, Entry> entries = new ConcurrentHashMap<>();
        final Map<String, CheckerModule> modulesByKey = new ConcurrentHashMap<>();
        final Map<Class<?>, CheckerModule> modulesByClass = new ConcurrentHashMap<>();
        final Map<String, Map<String, CheckerBinding>> bindings = new ConcurrentHashMap<>();
    }

    /** Lazy holder: initialized on first run/dispatch query, never on --list-checkers. */
    private static final class RegistryHolder {
        static final Registry STATE = initRegistry();
    }

    private static Map<String, Entry> load() {
        try (var input = CheckerCatalog.class.getResourceAsStream("/isovista-checkers.json")) {
            if (input == null) throw new IllegalStateException("Missing isovista-checkers.json");
            return parse(input);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot load isovista-checkers.json", e);
        }
    }

    /**
     * Validate every active manifest entry against registered modules at startup of checker execution.
     * Called when the lazy execution registry initializes (first require/dispatch), never by toJson().
     */
    public static void validateStartupBindings() {
        Registry state = RegistryHolder.STATE;
        synchronized (state) {
            for (Entry entry : MANIFEST_CONFIGS.values()) {
                CheckerModule module = state.modulesByKey.get(moduleKey(entry.getChecker()));
                if (module == null) {
                    throw new IllegalStateException("Missing module for declared checker " + entry.getChecker()
                            + " (selection " + entry.getConfig() + ")");
                }
                validateRegistration(entry, module);
                if (!state.bindings.containsKey(entry.getConfig())) {
                    throw new IllegalStateException("Missing bindings for " + entry.getConfig());
                }
            }
        }
    }

    private static Registry initRegistry() {
        Registry state = new Registry();
        state.entries.putAll(MANIFEST_CONFIGS);
        synchronized (state) {
            for (CheckerModule module : BuiltinCheckerModules.all()) {
                installModule(state, module, true);
            }
            for (Entry entry : MANIFEST_CONFIGS.values()) {
                CheckerModule module = state.modulesByKey.get(moduleKey(entry.getChecker()));
                if (module == null) {
                    throw new IllegalStateException("No code module for declared checker " + entry.getChecker()
                            + " (selection " + entry.getConfig() + ")");
                }
                installBindings(state, entry, module);
            }
            for (CheckerExtension extension : ServiceLoader.load(CheckerExtension.class,
                    CheckerCatalog.class.getClassLoader())) {
                List<Registration> registrations = Objects.requireNonNull(extension.registrations(),
                        "CheckerExtension " + extension.getClass().getName() + " returned null registrations");
                for (Registration registration : registrations) {
                    registerInto(state, registration.getEntry(), registration.getModule());
                }
            }
        }
        return state;
    }

    static Map<String, Entry> parse(InputStream input) throws IOException {
        Map<String, Entry> entries = new LinkedHashMap<>();
        Set<String> experimentNames = new HashSet<>();
        for (Entry entry : JSON.readValue(input, Entry[].class)) {
            validateEntryShape(entry);
            if (entries.putIfAbsent(entry.config, entry) != null) {
                throw new IllegalArgumentException("Duplicate isolation config: " + entry.config);
            }
            if (entry.registerComparison && (!Set.of(IsolationLevel.SNAPSHOT_ISOLATION, IsolationLevel.SERIALIZABLE).contains(entry.isolation)
                    || !entry.formats.contains("text") || entry.counterexamples.size() != 1
                    || !experimentNames.add(entry.checker.toLowerCase(Locale.ROOT)))) {
                throw new IllegalArgumentException("Invalid register comparison entry: " + entry.config);
            }
        }
        if (entries.isEmpty()) throw new IllegalArgumentException("Empty checker catalog");
        return Collections.unmodifiableMap(entries);
    }

    private static void validateEntryShape(Entry entry) {
        if (entry == null || entry.config == null || entry.config.isBlank()
                || entry.checker == null || entry.checker.isBlank()
                || entry.label == null || entry.label.isBlank()
                || entry.isolation == null || entry.runtime == null || entry.processIsolation == null
                || entry.formats == null || entry.formats.isEmpty() || entry.formats.stream().anyMatch(CheckerCatalog::invalidFormatId)
                || Set.copyOf(entry.formats).size() != entry.formats.size()
                || entry.counterexamples == null || entry.counterexamples.isEmpty()
                || !Set.of("dot", "svg", "none").containsAll(entry.counterexamples)) {
            throw new IllegalArgumentException("Invalid checker declaration: " + (entry == null ? "null" : entry.config));
        }
    }

    private static boolean invalidFormatId(String format) {
        return format == null || format.isBlank() || !format.equals(format.toLowerCase(Locale.ROOT))
                || !format.equals(format.trim());
    }

    /**
     * Validate manifest/module agreement: module checker name matches entry.checker, factory is non-null,
     * and module format adapter set equals the entry's declared format set exactly (bidirectional).
     */
    public static void validateRegistration(Entry entry, CheckerModule module) {
        validateEntryShape(entry);
        if (module == null || module.getFactory() == null) {
            throw new IllegalArgumentException("Missing code module or factory for " + (entry == null ? "null" : entry.config));
        }
        if (!Modifier.isPublic(module.getCheckerClass().getModifiers())
                || Modifier.isAbstract(module.getCheckerClass().getModifiers())) {
            throw new IllegalArgumentException("Module checker class must be a public concrete class: "
                    + module.getCheckerClass().getName());
        }
        if (!module.getName().equals(entry.checker)) {
            throw new IllegalArgumentException("Module name " + module.getName() + " does not match entry checker "
                    + entry.checker + " for " + entry.config);
        }
        Set<String> declared = Set.copyOf(entry.formats);
        Set<String> adapted = module.getFormats().keySet();
        if (!declared.equals(adapted)) {
            Set<String> missing = new HashSet<>(declared);
            missing.removeAll(adapted);
            Set<String> extra = new HashSet<>(adapted);
            extra.removeAll(declared);
            throw new IllegalArgumentException("Formats do not match module adapters for " + entry.config
                    + ": declared-only=" + missing + ", adapted-only=" + extra);
        }
        for (String format : entry.formats) {
            HistoryAdapter<?, ?> adapter = module.getFormats().get(format);
            if (adapter == null || adapter.getInputType() == null) {
                throw new IllegalArgumentException("Missing adapter/input type for " + entry.config + "/" + format);
            }
            if (!adapter.getCheckerType().isAssignableFrom(module.getCheckerClass())) {
                throw new IllegalArgumentException("Adapter checker type " + adapter.getCheckerType().getName()
                        + " cannot accept module checker class " + module.getCheckerClass().getName()
                        + " for " + entry.config + "/" + format);
            }
        }
    }

    private static void installModule(Registry state, CheckerModule module, boolean failOnDuplicate) {
        if (!Modifier.isPublic(module.getCheckerClass().getModifiers())
                || Modifier.isAbstract(module.getCheckerClass().getModifiers())) {
            throw new IllegalArgumentException("Module checker class must be a public concrete class: "
                    + module.getCheckerClass().getName());
        }
        CheckerModule previous = state.modulesByKey.putIfAbsent(moduleKey(module.getName()), module);
        if (previous != null && previous != module && failOnDuplicate) {
            throw new IllegalArgumentException("Duplicate checker module name: " + module.getName());
        }
        state.modulesByClass.putIfAbsent(module.getCheckerClass(), module);
    }

    private static void installBindings(Registry state, Entry entry, CheckerModule module) {
        validateRegistration(entry, module);
        Map<String, CheckerBinding> byFormat = new LinkedHashMap<>();
        for (String format : entry.getFormats()) {
            byFormat.put(format, new CheckerBinding(entry, format, module, module.getFormats().get(format)));
        }
        Map<String, CheckerBinding> previous = state.bindings.putIfAbsent(entry.getConfig(),
                Collections.unmodifiableMap(byFormat));
        if (previous != null) {
            throw new IllegalArgumentException("Duplicate binding for selection key: " + entry.getConfig());
        }
    }

    private static void registerInto(Registry state, Entry entry, CheckerModule module) {
        synchronized (state) {
            validateRegistration(entry, module);
            if (state.entries.containsKey(entry.getConfig()) || state.bindings.containsKey(entry.getConfig())) {
                throw new IllegalArgumentException("Duplicate isolation config: " + entry.getConfig());
            }
            CheckerModule existingModule = state.modulesByKey.get(moduleKey(module.getName()));
            if (existingModule != null && existingModule != module) {
                throw new IllegalArgumentException("Duplicate checker module name with different instance: "
                        + module.getName());
            }
            state.modulesByKey.putIfAbsent(moduleKey(module.getName()), module);
            state.modulesByClass.putIfAbsent(module.getCheckerClass(), module);
            state.entries.put(entry.getConfig(), entry);
            installBindings(state, entry, module);
        }
    }

    /**
     * Register an extension selection/module pair at runtime (tests, external tools).
     * Closing the returned handle removes this entry and its bindings, and releases module
     * indices once no remaining active entry references that module. Idempotent.
     */
    public static AutoCloseable register(Entry entry, CheckerModule module) {
        Registry state = RegistryHolder.STATE;
        boolean[] alreadyClosed = {false};
        registerInto(state, entry, module);
        return () -> {
            synchronized (state) {
                if (alreadyClosed[0]) return;
                alreadyClosed[0] = true;
                state.entries.remove(entry.getConfig(), entry);
                state.bindings.remove(entry.getConfig());
                boolean stillUsed = state.entries.values().stream()
                        .anyMatch(e -> module.getName().equals(e.getChecker()));
                if (!stillUsed) {
                    state.modulesByKey.remove(moduleKey(module.getName()), module);
                    state.modulesByClass.remove(module.getCheckerClass(), module);
                }
            }
        };
    }

    public static Entry find(String config) {
        return RegistryHolder.STATE.entries.get(config);
    }

    public static Entry require(String config) {
        Entry entry = RegistryHolder.STATE.entries.get(config);
        if (entry == null) throw new IllegalArgumentException("Unknown isolation config: " + config);
        return entry;
    }

    public static String label(String config) {
        Entry entry = RegistryHolder.STATE.entries.get(config);
        return entry == null ? config : entry.label;
    }

    /** Manifest-only serialization for --list-checkers; does not load checker implementations. */
    public static String toJson() throws IOException {
        return JSON.writeValueAsString(MANIFEST_CONFIGS.values());
    }

    /** Unmodifiable view of the 16 manifest entries from isovista-checkers.json (no extension entries). */
    public static Map<String, Entry> manifestEntries() {
        return MANIFEST_CONFIGS;
    }

    /** Find the exact (selectionKey, format) binding, or null when unsupported or unknown. */
    public static CheckerBinding findBinding(String selectionKey, String format) {
        if (selectionKey == null || format == null || format.isBlank()) return null;
        Map<String, CheckerBinding> byFormat = RegistryHolder.STATE.bindings.get(selectionKey);
        return byFormat == null ? null : byFormat.get(format.trim().toLowerCase(Locale.ROOT));
    }

    /** Bindings declared and adapted for a selection key (empty map when unknown). */
    public static Map<String, CheckerBinding> bindingsFor(String selectionKey) {
        if (selectionKey == null) return Map.of();
        Map<String, CheckerBinding> byFormat = RegistryHolder.STATE.bindings.get(selectionKey);
        return byFormat == null ? Map.of() : byFormat;
    }

    public static CheckerModule findModule(String name) {
        return name == null ? null : RegistryHolder.STATE.modulesByKey.get(moduleKey(name));
    }

    /** Find module for a checker instance class, walking superclasses for subclasses/probes. */
    public static CheckerModule findModuleForClass(Class<?> checkerClass) {
        if (checkerClass == null) return null;
        Registry state = RegistryHolder.STATE;
        for (Class<?> type = checkerClass; type != null && type != Object.class; type = type.getSuperclass()) {
            CheckerModule module = state.modulesByClass.get(type);
            if (module != null) return module;
        }
        return null;
    }

    /** Stateless adapter for a checker instance's module + format, or null when unsupported. */
    public static HistoryAdapter<?, ?> adapterForInstance(Checker<?, ?> checker, String format) {
        if (checker == null || format == null || format.isBlank()) return null;
        CheckerModule module = findModuleForClass(checker.getClass());
        if (module == null) return null;
        return module.getFormats().get(format.trim().toLowerCase(Locale.ROOT));
    }

    public static CheckerRuntime runtimeForModuleName(String moduleName) {
        CheckerModule module = findModule(moduleName);
        if (module == null) return null;
        Registry state = RegistryHolder.STATE;
        for (Entry entry : MANIFEST_CONFIGS.values()) {
            if (module.getName().equals(entry.getChecker())) return entry.getRuntime();
        }
        for (Entry entry : state.entries.values()) {
            if (module.getName().equals(entry.getChecker())) return entry.getRuntime();
        }
        return null;
    }

    public static ProcessIsolationPolicy policyForModuleName(String moduleName) {
        CheckerModule module = findModule(moduleName);
        if (module == null) return null;
        Registry state = RegistryHolder.STATE;
        for (Entry entry : MANIFEST_CONFIGS.values()) {
            if (module.getName().equals(entry.getChecker())) return entry.getProcessIsolation();
        }
        for (Entry entry : state.entries.values()) {
            if (module.getName().equals(entry.getChecker())) return entry.getProcessIsolation();
        }
        return null;
    }

    private static String moduleKey(String name) {
        return name.trim().toLowerCase(Locale.ROOT);
    }
}
