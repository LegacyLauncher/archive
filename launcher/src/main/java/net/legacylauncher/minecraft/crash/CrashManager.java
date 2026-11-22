package net.legacylauncher.minecraft.crash;

import com.google.gson.*;
import com.moandjiezana.toml.Toml;
import joptsimple.OptionSet;
import joptsimple.OptionSpec;
import lombok.extern.slf4j.Slf4j;
import net.legacylauncher.LegacyLauncher;
import net.legacylauncher.configuration.ConfigurationDefaults;
import net.legacylauncher.minecraft.launcher.ChildProcessLogger;
import net.legacylauncher.minecraft.launcher.MinecraftLauncher;
import net.legacylauncher.repository.Repository;
import net.legacylauncher.ui.alert.Alert;
import net.legacylauncher.ui.scenes.DefaultScene;
import net.legacylauncher.util.Compressor;
import net.legacylauncher.util.FileUtil;
import net.legacylauncher.util.OS;
import net.legacylauncher.util.Time;
import net.legacylauncher.util.async.ExtendedThread;
import net.legacylauncher.util.sysinfo.*;
import net.minecraft.launcher.versions.json.LowerCaseEnumTypeAdapterFactory;
import net.minecraft.options.OptionsFile;
import org.apache.commons.io.IOUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.Pair;
import org.barfuin.texttree.api.DefaultNode;
import org.barfuin.texttree.api.TextTree;
import org.barfuin.texttree.api.TreeOptions;
import org.barfuin.texttree.api.style.AnnotationPosition;
import org.barfuin.texttree.api.style.TreeStyle;
import org.slf4j.Marker;
import org.slf4j.MarkerFactory;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.io.*;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.ExecutionException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

@Slf4j
public final class CrashManager {
    private static final Marker LOG_FLUSHER = MarkerFactory.getMarker("log_flusher");

    private static final TextTree textTree = createTextTreeInstance();

    private final ArrayList<CrashManagerListener> listeners = new ArrayList<>();
    private final Watchdog watchdog = new Watchdog();

    private final Gson gson;
    private final Crash crash;

    private final MinecraftLauncher launcher;
    private final String version;
    private final ChildProcessLogger processLogger;
    private final Charset charset;
    private final int exitCode;

    private final CrashEntryList.ListDeserializer listDeserializer;

    private final Map<String, IEntry> crashEntries = new LinkedHashMap<>();
    private final Map<String, BindableAction> actionsMap = new HashMap<>();
    private final SystemInfoReporter systemInfoReporter = initSystemInfoPrinter();
    private final Entry
            generatedFilesSeekerEntry = new GeneratedFilesSeeker(),
            crashDescriptionSeeker = new CrashDescriptionSeeker(),
            logFlusherEntry = new LogFlusherEntry();
    private final List<String> modVersionsFilter = Arrays.asList("forge", "fabric", "rift", "liteloader", "quilt", "betterfoamfix");
    private List<String> skipFolders = new ArrayList<>();
    private volatile boolean cancelled;

    private CrashManager(MinecraftLauncher launcher, String version,
                         ChildProcessLogger processLogger, Charset charset, int exitCode) {
        this.launcher = launcher;
        this.version = version;
        this.processLogger = processLogger;
        this.charset = Objects.requireNonNull(charset, "charset");
        this.exitCode = exitCode;

        gson = new GsonBuilder()
                .registerTypeAdapterFactory(new LowerCaseEnumTypeAdapterFactory())
                .registerTypeAdapter(CrashEntryList.class, listDeserializer = new CrashEntryList.ListDeserializer(this))
                .create();

        crash = new Crash(this);
    }

    public CrashManager(MinecraftLauncher launcher) {
        this(launcher, launcher.getVersion(), launcher.getProcessLogger(),
                launcher.getCharset(), launcher.getExitCode());
    }

    public CrashManager(String version, ChildProcessLogger processLogger,
                        Charset charset, int exitCode) {
        this(null, version, processLogger, charset, exitCode);
    }

    private static TextTree createTextTreeInstance() {
        TreeOptions to = new TreeOptions();
        TreeStyle ts = new TreeStyle("├ ", "│ ", "└ ", "‹", "›");
        to.setStyle(ts);
        to.setAnnotationPosition(AnnotationPosition.InlineRight);
        return TextTree.newInstance(to);
    }

    private static String joinAnnotations(List<String> list) {
        return list.stream().map(str -> String.format(Locale.ROOT, "[%s]", str)).collect(Collectors.joining(" "));
    }

    private void setupActions() {
        actionsMap.clear();

        addAction(new BrowseAction(launcher == null ? new File("") : launcher.getGameDir()));
        addAction(new SetAction());
        addAction(new GuiAction());
        addAction(new ExitAction());
        addAction(new SetOptionAction(launcher == null ? new OptionsFile(new File("test.txt")) : launcher.getOptionsFile()));
        addAction(new ForceUpdateAction());
    }

    SystemInfoReporter getSystemInfoReporter() {
        return systemInfoReporter;
    }

    private void setupEntries() {
        crashEntries.clear();

        addEntry(new Java16Entry(this));
        addEntry(generatedFilesSeekerEntry);
        addEntry(crashDescriptionSeeker);
        addEntry(new ErroredModListAnalyzer());

        CrashEntryList internal = buildInternalSignatures();
        CrashEntryList external = buildExternalSignatures(internal);

        if (external == null) {
            addAllEntries(internal, "internal");
            skipFolders = internal.getSkipFolders();
        } else {
            addAllEntries(external, "external");
            skipFolders = external.getSkipFolders();

            log.info("Using external entries, because their revision ({}) is newer than the revision " +
                    "of the internal ones ({})", external.getRevision(), internal.getRevision());
        }

        addEntry(new GraphicsEntry(this));
        addEntry(new BadMainClassEntry(this));
        addEntry(logFlusherEntry);
    }

    private SystemInfoReporter initSystemInfoPrinter() {
        Optional<SystemInfoReporter> oshi = OSHISystemInfoReporter.createIfAvailable();
        if (OS.WINDOWS.isCurrent()) {
            DxDiagSystemInfoReporter dxDiag = new DxDiagSystemInfoReporter();
            return oshi.isPresent() ? new SequentialSystemInfoReporter(oshi.get(), dxDiag) : dxDiag;
        }
        return oshi.orElseGet(NoopSystemInfoReporter::new);
    }

    @Nonnull
    private CrashEntryList buildInternalSignatures() {
        try {
            return loadEntries(getClass().getResourceAsStream("signature.json"), "internal");
        } catch (Exception e) {
            throw new RuntimeException("could not load local signatures", e);
        }
    }

    @Nullable
    private CrashEntryList buildExternalSignatures(CrashEntryList internal) {
        CrashEntryList external;
        try {
            external = loadEntries(Compressor.uncompressMarked(Repository.EXTRA_VERSION_REPO.get("libraries/signature.json")), "external");
        } catch (Exception e) {
            log.warn("Could not load external entries", e);
            return null;
        }

        if (external.getRevision() <= internal.getRevision()) {
            log.info("External signatures are older or the same: {}", external.getRevision());
            return null;
        }

        return external;
    }

    public void startAndJoin() {
        synchronized (watchdog) {
            checkWorking();
            watchdog.unlockThread("start");

            try {
                watchdog.join();
            } catch (InterruptedException e) {
                log.debug("Thread was interrupted", e);
            }
        }
    }

    public void cancel() {
        cancelled = true;
        if (watchdog.executor != null) {
            watchdog.executor.interrupt();
        }
    }

    private void addAction(BindableAction action) {
        actionsMap.put(Objects.requireNonNull(action).getName(), action);
    }

    private <T extends IEntry> T addEntry(T entry) {
        if (crashEntries.containsKey(entry.getName())) {
            log.trace("Removing {}", crashEntries.get(entry.getName()));
        }
        crashEntries.put(entry.getName(), entry);
        return entry;
    }

    private CrashEntry addEntry(String name) {
        return addEntry(new CrashEntry(this, name));
    }

    private PatternEntry addEntry(String name, boolean fake, Pattern pattern) {
        PatternEntry entry = new PatternEntry(this, name, pattern);
        entry.setFake(fake);
        return addEntry(entry);
    }

    private PatternEntry addEntry(String name, Pattern pattern) {
        return addEntry(name, false, pattern);
    }

    private void addAllEntries(CrashEntryList entryList, String type) {
        for (CrashEntry entry : entryList.getSignatures()) {
            //log("Processing", type, "entry:", entry);
            addEntry(entry);
        }
    }

    private CrashEntryList loadEntries(InputStream input, String type) throws Exception {
        log.trace("Loading {} entries...", type);

        try (Reader reader = new InputStreamReader(input, StandardCharsets.UTF_8)) {
            return gson.fromJson(reader, CrashEntryList.class);
        }
    }

    public MinecraftLauncher getLauncher() {
        return launcher;
    }

    public String getVersion() {
        return version;
    }

    public ChildProcessLogger getProcessLogger() {
        return Objects.requireNonNull(processLogger, "processLogger");
    }

    public boolean hasProcessLogger() {
        return processLogger != null;
    }

    public int getExitCode() {
        return exitCode;
    }

    public Crash getCrash() {
        if (Thread.currentThread() != watchdog && Thread.currentThread() != watchdog.executor) {
            checkAlive();
        }
        synchronized (watchdog) {
            return crash;
        }
    }

    BindableAction getAction(String name) {
        return actionsMap.get(name);
    }

    String getVar(String key) {
        return listDeserializer.getVars().get(key);
    }

    Button getButton(String name) {
        return listDeserializer.getButtons().get(name);
    }

    public Exception getError() {
        checkAlive();
        return watchdog.executor.error;
    }

    public void addListener(CrashManagerListener listener) {
        checkWorking();
        listeners.add(Objects.requireNonNull(listener, "listener"));
    }

    private void checkAlive() {
        if (watchdog.isAlive()) {
            throw new IllegalStateException("thread is alive");
        }
    }

    private void checkWorking() {
        if (watchdog.isWorking()) {
            throw new IllegalStateException("thread is working");
        }
    }

    private Scanner getCrashFileScanner() throws IOException {
        File crashFile = crash.getCrashFile();
        if (crashFile == null || !crashFile.isFile()) {
            log.info("Crash report file doesn't exist. May be looking into logs?");
            return PatternEntry.getScanner(getProcessLogger());
        } else {
            log.info("Crash report file exist. We'll scan it.");
            return new Scanner(new InputStreamReader(Files.newInputStream(crashFile.toPath()), StandardCharsets.UTF_8));
        }
    }

    private static class CrashManagerInterrupted extends Exception {
        CrashManagerInterrupted() {
        }

        CrashManagerInterrupted(Throwable cause) {
            super(cause);
        }
    }

    private static class CrashEntryException extends Exception {
        CrashEntryException(IEntry entry, Throwable cause) {
            super(entry.toString(), cause);
        }
    }

    private static class ErroredMod {
        private final String name, fileName;

        ErroredMod(String name, String fileName) {
            this.name = name;
            this.fileName = fileName;
        }

        ErroredMod(Matcher matcher) {
            this(matcher.group(2), matcher.group(3));
        }

        public String toString() {
            return name;
        }

        void append(StringBuilder b) {
            b.append(name).append(" (").append(fileName).append(")");
        }
    }

    private static class BrowseAction extends ArgsAction {
        private final File gameDir;

        BrowseAction(File gameDir) {
            super("browse", new String[]{"www", "folder"});
            this.gameDir = gameDir;
        }

        @Override
        void execute(OptionSet args) {
            if (args.has("www")) {
                OS.openLink(args.valueOf("www").toString());
                return;
            }

            if (args.has("folder")) {
                String folderName = args.valueOf("folder").toString();
                File folder;
                if (folderName.startsWith(".")) {
                    folder = new File(gameDir, folderName.substring(1));
                } else {
                    folder = new File(folderName);
                }
                if (folder.isDirectory()) {
                    OS.openFolder(folder);
                }
            }
        }
    }

    private static class SetOptionAction extends BindableAction {
        private final OptionsFile file;

        public SetOptionAction(OptionsFile file) {
            super("option");
            this.file = Objects.requireNonNull(file, "file");
        }

        @Override
        public void execute(String arg) throws Exception {
            for (String optionPair : StringUtils.split(arg, ';')) {
                String[] pair = StringUtils.split(optionPair, ':');
                String key = pair[0], value = pair[1];
                file.set(key, value);
            }
            file.save();
            Alert.showLocMessage("crash.actions.set-options");
        }
    }

    @Slf4j
    private static class SetAction extends ArgsAction {
        private final Map<OptionSpec<String>, String> optionMap = new HashMap<>();

        SetAction() {
            super("set");

            for (String key : ConfigurationDefaults.getInstance().getMap().keySet()) {
                optionMap.put(parser.accepts(key).withRequiredArg().ofType(String.class), key);
            }
        }

        @Override
        void execute(OptionSet args) {
            for (OptionSpec<?> spec : args.specs()) {
                String key = optionMap.get(spec);

                if (key == null) {
                    log.warn("Could not find key for spec {}", spec);
                    continue;
                }


                String value = (String) spec.value(args);

                if ("minecraft.memory".equals(key) && "fix".equals(value)) {
                    log.info("Migrating minecraft.memory = fix => minecraft.xmx = \"auto\"");
                    key = "minecraft.xmx";
                    value = "auto";
                }
                log.info("Set configuration key {} = {}", key, value);
                LegacyLauncher.getInstance().getSettings().set(key, value);
                if (LegacyLauncher.getInstance().getFrame().mp.defaultScene.settingsForm.isLoaded()) {
                    LegacyLauncher.getInstance().getFrame().mp.defaultScene.settingsForm.get().updateValues();
                }
            }
        }
    }

    private static class GuiAction extends BindableAction {
        public GuiAction() {
            super("gui");
        }

        @Override
        public void execute(String args) {
            if (args.startsWith("settings")) {
                LegacyLauncher.getInstance().getFrame().mp.setScene(LegacyLauncher.getInstance().getFrame().mp.defaultScene);
                LegacyLauncher.getInstance().getFrame().mp.defaultScene.setSidePanel(DefaultScene.SidePanel.SETTINGS);
                if (args.equals("settings-tlauncher")) {
                    LegacyLauncher.getInstance().getFrame().mp.defaultScene.settingsForm.get().getTabPane().setSelectedIndex(1);
                }
                return;
            }

            if (args.equals("accounts")) {
                LegacyLauncher.getInstance().getFrame().mp.setScene(LegacyLauncher.getInstance().getFrame().mp.accountManager.get());
            }

            if (args.equals("versions")) {
                LegacyLauncher.getInstance().getFrame().mp.setScene(LegacyLauncher.getInstance().getFrame().mp.versionManager.get());
            }
        }
    }

    private static class ExitAction extends BindableAction {
        public ExitAction() {
            super("exit");
        }

        @Override
        public void execute(String arg) {
            LegacyLauncher.getInstance().getUiListeners().getMinecraftUIListener().getCrashProcessingFrame().get().getCrashFrame().setVisible(false);
        }
    }

    private static class ForceUpdateAction extends BindableAction {
        public ForceUpdateAction() {
            super("force-update");
        }

        @Override
        public void execute(String arg) {
            LegacyLauncher.getInstance().getUiListeners().getMinecraftUIListener().getCrashProcessingFrame().get().getCrashFrame().setVisible(false);
            LegacyLauncher.getInstance().getFrame().mp.defaultScene.loginForm.checkbox.forceupdate.setSelected(true);
            LegacyLauncher.getInstance().getFrame().mp.defaultScene.loginForm.startLauncher();
        }
    }

    private class Watchdog extends ExtendedThread {
        private final Executor executor;

        Watchdog() {
            executor = new Executor();
            startAndWait();
        }

        boolean isWorking() {
            return isAlive() && !isThreadLocked();
        }

        @Override
        public void run() {
            lockThread("start");

            for (CrashManagerListener listener : listeners) {
                listener.onCrashManagerProcessing(CrashManager.this);
            }

            try {
                watchExecutor();
            } catch (CrashManagerInterrupted interrupted) {
                for (CrashManagerListener listener : listeners) {
                    listener.onCrashManagerCancelled(CrashManager.this);
                }
                return;
            } catch (Exception e) {
                for (CrashManagerListener listener : listeners) {
                    listener.onCrashManagerFailed(CrashManager.this, e);
                }
                return;
            }
            for (CrashManagerListener listener : listeners) {
                listener.onCrashManagerComplete(CrashManager.this, crash);
            }
        }

        private void watchExecutor() throws Exception {
            executor.unlockThread("start");
            try {
                executor.join();
            } catch (InterruptedException e) {
                throw new CrashManagerInterrupted(e);
            }

            if (executor.error != null) {
                throw executor.error;
            }
        }
    }

    private class Executor extends ExtendedThread {
        private Exception error;

        Executor() {
            startAndWait();
        }

        private void scan() throws CrashManagerInterrupted, CrashEntryException {
            if (processLogger == null) {
                log.warn("Process logger not found. Assuming it is unknown crash");
                return;
            }

            Object timer = Time.start(new Object());

            setupActions();
            setupEntries();

            systemInfoReporter.queueReport();

            CrashEntry capableEntry = null;

            for (IEntry entry : crashEntries.values()) {
                if (cancelled) {
                    throw new CrashManagerInterrupted();
                }

                if (capableEntry != null && capableEntry.isFake()) {
                    break;
                }

                if (capableEntry == null && entry instanceof CrashEntry) {
                    //log("Checking entry:", entry.getName());
                    boolean capable;

                    try {
                        capable = ((CrashEntry) entry).checkCapability();
                    } catch (Exception e) {
                        throw new CrashEntryException(entry, e);
                    }

                    if (capable) {
                        capableEntry = (CrashEntry) entry;

                        log.info("Found relevant: {}", capableEntry.getName());
                        crash.setEntry(capableEntry);

                        if (capableEntry.isFake()) {
                            log.info("It is a \"fake\" crash, skipping remaining...");
                        }
                    }
                } else if (entry instanceof Entry) {
                    if (capableEntry != null) {
                        if (!((Entry) entry).isCapable(capableEntry)) {
                            log.trace("Skipping: {}", entry.getName());
                            continue;
                        }
                    }
                    log.trace("Executing: {}", entry.getName());
                    try {
                        ((Entry) entry).execute();
                    } catch (Exception e) {
                        throw new CrashEntryException(entry, e);
                    }
                }
            }

            log.info("Done in {} ms", Time.stop(timer));
        }

        @Override
        public void run() {
            lockThread("start");
            try {
                scan();
            } catch (Exception e) {
                log.error("Error", e);
                error = e;
            }
        }
    }

    private class ErroredModListAnalyzer extends CrashEntry {
        private final Pattern modPattern;
        private final ArrayList<Pattern> patterns = new ArrayList<>();

        ErroredModListAnalyzer() {
            super(CrashManager.this, "errored mod list analyzer");
            modPattern = Pattern.compile("^[\\W]+[ULCHIJAD]*([ULCHIJADE])[\\W]+.+\\{.+}[\\W]+\\[(.+)][\\W]+\\((.+)\\).*");

            patterns.add(Pattern.compile("^-- System Details --$"));
            patterns.add(Pattern.compile("^[\\W]+FML: MCP .+$"));

            // last pattern should always be before mod list
            patterns.add(Pattern.compile("^[\\W]+States: .+$"));
        }

        protected boolean checkCapability() throws Exception {
            final List<ErroredMod> errorModList = new ArrayList<>();

            try (Scanner scanner = getCrashFileScanner()) {
                if (PatternEntry.matchPatterns(scanner, patterns, null)) {
                    log.debug("Not all patterns met. Skipping");
                    return false;
                }
                log.debug("All patterns are met. Working on a mod list");
                while (scanner.hasNextLine()) {
                    String line = scanner.nextLine();
                    Matcher matcher = modPattern.matcher(line);


                    // check if the last state is "E"
                    if (matcher.matches() && "e".equalsIgnoreCase(matcher.group(1))) {
                        // add its name to the list
                        ErroredMod mod = new ErroredMod(matcher);
                        errorModList.add(mod);
                        log.debug("Added: {}", mod);
                    }
                }
            }

            if (errorModList.isEmpty()) {
                log.info("Could not find mods that caused the crash.");
                return false;
            } else {
                log.info("Crash probably caused by the following mods: {}", errorModList);
            }

            boolean multiple = errorModList.size() > 1;

            setTitle("crash.analyzer.errored-mod.title", (multiple ? StringUtils.join(errorModList, ", ") : errorModList.get(0)));

            StringBuilder body = new StringBuilder();
            if (multiple) {
                for (ErroredMod mod : errorModList) {
                    body.append("– ");
                    mod.append(body);
                    body.append("\n");
                }
            } else {
                body.append(errorModList.get(0).name);
            }
            setBody("crash.analyzer.errored-mod.body." + (multiple ? "multiple" : "single"), body.toString(), errorModList.get(0).fileName);
            addButton(getButton("logs"));
            if (getLauncher() != null) {
                newButton("errored-mod-delete." + (multiple ? "multiple" : "single"), () -> {
                    final String prefix = "crash.analyzer.buttons.errored-mod-delete.";

                    File modsDir = new File(getLauncher().getGameDir(), "mods");
                    if (!modsDir.isDirectory()) {
                        Alert.showLocError(prefix + "error.title", prefix + "error.no-mods-folder");
                        return;
                    }

                    boolean success = true;

                    for (ErroredMod mod : errorModList) {
                        File modFile = new File(modsDir, mod.fileName);
                        if (!modFile.delete() && modFile.isFile()) {
                            Alert.showLocError(prefix + "error.title", prefix + "error.could-not-delete", modFile);
                            success = false;
                        }
                    }

                    if (success) {
                        Alert.showLocMessage(prefix + "success.title", prefix + "success." + (errorModList.size() > 1 ? "multiple" : "single"), null);
                    }
                    getAction("exit").execute("");
                });
            }
            crash.addExtra("erroredModList", errorModList.toString());
            return true;
        }
    }

    private class CrashDescriptionSeeker extends Entry {
        private final List<Pattern> patternList = Arrays.asList(
                Pattern.compile(".*[-]+.*Minecraft Crash Report.*[-]+"),
                Pattern.compile(".*Description: (?i:(?!.*debug.*))(.*)")
        );

        CrashDescriptionSeeker() {
            super(CrashManager.this, "crash description seeker");
        }

        @Override
        protected void execute() throws Exception {
            log.debug("Looking for crash description...");
            try (Scanner scanner = getCrashFileScanner()) {
                ArrayList<String> matches = new ArrayList<>();
                String description = null;
                if (PatternEntry.matchPatterns(scanner, patternList, matches)) {
                    if (matches.isEmpty()) {
                        log.debug("No description?");
                    } else {
                        description = matches.get(0);
                    }
                }
                if (description == null) {
                    log.info("Could not find crash description");
                    return;
                }
                String line = null;
                if (scanner.hasNextLine()) {
                    line = scanner.nextLine();
                    if (StringUtils.isBlank(line) || line.endsWith("[STDOUT] ")) { // must be empty after "Description" line
                        line = scanner.nextLine();
                    }
                }
                if (StringUtils.isBlank(line) || line.endsWith("[STDOUT] ")) {
                    log.debug("Stack trace line is empty?");

                    StringBuilder moreLines = new StringBuilder();
                    int additionalLines = 0;

                    while (scanner.hasNextLine() && additionalLines < 10) {
                        additionalLines++;
                        moreLines.append('\n').append(scanner.nextLine());
                    }
                    crash.addExtra("moreLines", moreLines.toString());
                    crash.addExtra("stackTraceLineIsEmpty", "");

                    return;
                }
                crash.setJavaDescription(line);
                StringBuilder stackTraceBuilder = new StringBuilder();
                while (scanner.hasNextLine()) {
                    line = scanner.nextLine();
                    if (StringUtils.isBlank(line)) {
                        break;
                    } else {
                        stackTraceBuilder.append('\n').append(line);
                    }
                }
                if (stackTraceBuilder.length() > 1) {
                    crash.setStackTrace(stackTraceBuilder.substring(1));
                }
            }
        }
    }

    private class GeneratedFilesSeeker extends Entry {
        final Pattern
                crashFilePattern = Pattern.compile("^.*#@!@# Game crashed!.+@!@# (.+)$"),
                nativeCrashFilePattern = Pattern.compile("# (.+)$");

        GeneratedFilesSeeker() {
            super(CrashManager.this, "generated files seeker");
        }

        @Override
        protected void execute() throws Exception {
            try (Scanner scanner = PatternEntry.getScanner(getProcessLogger())) {
                while (scanner.hasNextLine()) {
                    String line = scanner.nextLine();
                    String crashFile = get(crashFilePattern, line);
                    if (crashFile != null) {
                        crash.setCrashFile(crashFile);
                        continue;
                    }
                    if (line.equals("# An error report file with more information is saved as:") && scanner.hasNextLine()) {
                        String nativeCrashFile = get(nativeCrashFilePattern, line = scanner.nextLine());
                        if (nativeCrashFile != null) {
                            crash.setNativeCrashFile(nativeCrashFile);
                        }
                    }
                }
            }
        }

        private String get(Pattern pattern, String line) {
            Matcher matcher = pattern.matcher(line);
            if (matcher.matches() && matcher.groupCount() == 1) {
                return matcher.group(1);
            }
            return null;
        }
    }

    private class LogFlusherEntry extends Entry {

        public LogFlusherEntry() {
            super(CrashManager.this, "log flusher");
        }

        @Override
        protected void execute() {
            readFile(getCrash().getCrashFile());
            readFile(getCrash().getNativeCrashFile());

            if (getLauncher() != null
                    && modVersionsFilter.stream().anyMatch(getVersion().toLowerCase(java.util.Locale.ROOT)::contains)) {
                File modsDir = new File(getLauncher().getGameDir(), "mods");
                if (!modsDir.isDirectory()) {
                    log.info("No \"mods\" folder found");
                } else {
                    treeDir(modsDir, 2);
                }
                writeDelimiter();
            }

            if (LegacyLauncher.getInstance() != null) {
                SystemInfo systemInfo;
                try {
                    systemInfo = systemInfoReporter.getReport().get();
                } catch (InterruptedException | ExecutionException e) {
                    log.warn("Could not retrieve system info", e);
                    systemInfo = null;
                }
                if (systemInfo == null) {
                    log.warn("No system info is available");
                } else {
                    log.info("System info:");
                    systemInfo.getLines().forEach(log::info);
                }
            }
        }

        private void writeDelimiter() {
            log.info("++++++++++++++++++++++++++++++++++");
        }

        private void readFile(File file) {
            if (file == null) {
                return;
            }

            try {
                if (!file.isFile()) {
                    log.warn("File doesn't exist: {}", file);
                    return;
                }

                log.info("Reading file: {}", file);

                try (Scanner scanner = new Scanner(
                        new InputStreamReader(Files.newInputStream(file.toPath()), charset)
                )) {
                    while (scanner.hasNextLine()) {
                        log.info(LOG_FLUSHER, scanner.nextLine());
                    }
                } catch (Exception e) {
                    log.warn("Could not read file: {}", file, e);
                }
            } finally {
                writeDelimiter();
            }
        }

        private void treeDir(File dir, int levelLimit) {
            log.info(LOG_FLUSHER, textTree.render(treeDir(dir, 0, levelLimit)));
        }

        private DefaultNode treeDir(File dir, int currentLevel, int levelLimit) {
            if (dir == null) {
                return new DefaultNode("skipping null directory");
            }

            DefaultNode node = new DefaultNode(dir.toString());
            if (!dir.isDirectory()) {
                node.setAnnotation("[not a dir]");
                return node;
            }

            File[] list = Objects.requireNonNull(dir.listFiles(), "dir listing: " + dir.getAbsolutePath());

            if (list.length == 0) {
                node.setAnnotation("[empty]");
                return node;
            }

            File file;
            boolean skipDir;
            File[] subList;

            for (int i = 0; i < list.length; i++) {
                file = list[i];
                DefaultNode subNode = new DefaultNode(file.getName());
                node.addChild(subNode);

                subList = null;
                skipDir = false;

                long length = 0L;

                if (file.isDirectory()) {
                    subNode.setAnnotation("[dir]");
                    subList = file.listFiles();

                    for (String skipFolder : skipFolders) {
                        if (file.getName().equalsIgnoreCase(skipFolder)) {
                            skipDir = true;
                            subNode.setAnnotation(subNode.getAnnotation() + " [skipped]");
                            break;
                        }
                    }
                    if (!skipDir && (subList == null || subList.length == 0)) {
                        subNode.setAnnotation(subNode.getAnnotation() + " [empty]");
                        skipDir = true;
                    }
                } else {
                    length = file.length();
                    if (length < 0L) {
                        subNode.setAnnotation("[unknown size]");
                    } else if (length == 0L) {
                        subNode.setAnnotation("[empty]");
                    } else {
                        subNode.setAnnotation(
                                String.format(Locale.ROOT, "[%s]", length < 2048L ? length + " B" : (length / 1024L) + " KiB")
                        );
                    }
                }

                if (file.isFile() && file.getName().endsWith(".jar")) {
                    ZipFile zipFile;
                    try {
                        zipFile = new ZipFile(file, ZipFile.OPEN_READ);
                    } catch (IOException ioE) {
                        subNode.addChild(new DefaultNode("[!!!] Corrupted zip"));
                        continue;
                    }
                    try {
                        // also compute md5 hash, just in case.
                        // curseforge shows md5 of each file on the download page
                        if (length > 0L) {
                            String md5Message;
                            try {
                                md5Message = FileUtil.getMd5(file);
                            } catch (IOException e) {
                                md5Message = e.toString();
                            }
                            subNode.addChild(new DefaultNode("md5 = " + md5Message));
                        }
                        int beforeSize = subNode.getChildren().size();
                        Stream.of(
                                tryMcModInfo(zipFile),
                                tryModsToml(zipFile),
                                tryFabricMod(zipFile),
                                tryQuiltMod(zipFile)
                        ).flatMap(s -> s).forEachOrdered(subNode::addChild);

                        if (beforeSize == subNode.getChildren().size()) {
                            subNode.addChild(new DefaultNode("[unknown mod format]"));
                        }
                    } catch (Exception e) {
                        subNode.addChild(new DefaultNode("[!!!] ModInfoScanner crashed: " + e));
                        continue;
                    } finally {
                        IOUtils.closeQuietly(zipFile);
                    }
                } else if (file.isDirectory() && !skipDir) {
                    if (currentLevel == levelLimit) {
                        String str;
                        if (subList != null) {
                            StringBuilder s = new StringBuilder("[dir] ");

                            int files = 0, directories = 0;
                            for (File subFile : subList) {
                                if (subFile.isFile()) {
                                    files++;
                                }
                                if (subFile.isDirectory()) {
                                    directories++;
                                }
                            }

                            s.append("[");

                            switch (files) {
                                case 0:
                                    s.append("no files");
                                    break;
                                case 1:
                                    s.append("1 file");
                                    break;
                                default:
                                    s.append(files).append(" files");
                            }

                            s.append("; ");

                            switch (directories) {
                                case 0:
                                    s.append("no dirs");
                                    break;
                                case 1:
                                    s.append("1 dir");
                                    break;
                                default:
                                    s.append(directories).append(" dirs");
                            }

                            s.append(']');

                            str = s.toString();
                        } else {
                            str = "[dir] [empty]";
                        }
                        subNode.setAnnotation(str);
                        continue;
                    }
                    treeDir(file, currentLevel + 1, levelLimit).getChildren()
                            .forEach(subNode::addChild);
                }
            }
            return node;
        }

        private Stream<? extends DefaultNode> tryFabricMod(ZipFile zipFile) {
            ZipEntry fabricModZipEntry = zipFile.getEntry("fabric.mod.json");
            if (fabricModZipEntry == null) {
                return Stream.empty();
            }
            DefaultNode node = new DefaultNode("Unknown mod id");
            node.setAnnotation("[Fabric mod]");
            JsonElement fabricModRoot;
            try (InputStreamReader reader = new InputStreamReader(
                    zipFile.getInputStream(fabricModZipEntry),
                    StandardCharsets.UTF_8)) {
                fabricModRoot = Objects.requireNonNull(
                        JsonParser.parseReader(reader), "fabricModRoot");
            } catch (IOException | RuntimeException e) {
                node.addChild(new DefaultNode("[!!!] Couldn't read fabric.mod.json: " + e));
                return Stream.of(node);
            }
            if (!fabricModRoot.isJsonObject()) {
                node.addChild(new DefaultNode("[!!!] Not a JSON object: " + fabricModRoot));
                return Stream.of(node);
            }
            JsonObject fabricModObj = fabricModRoot.getAsJsonObject();
            JsonElement modId = fabricModObj.get("id");
            if (modId == null) {
                node.addChild(new DefaultNode("[!!!] No mod id found: " + fabricModObj));
                return Stream.of(node);
            }
            node.setText(modId.getAsString());
            Stream.of(
                            "version"
                    )
                    .map(key -> Pair.of(key, fabricModObj.get(key)))
                    .filter(p -> p.getValue() != null)
                    .map(keyPair1 -> new DefaultNode(keyPair1.getKey() + " = " + keyPair1.getValue()))
                    .forEach(node::addChild);
            JsonElement fabricModDepObj = fabricModObj.get("depends");
            if (fabricModDepObj != null && fabricModDepObj.isJsonObject() && !fabricModDepObj.getAsJsonObject().entrySet().isEmpty()) {
                DefaultNode depNode = new DefaultNode("[dependencies]");
                Set<Map.Entry<String, JsonElement>> depKeyPairs = fabricModDepObj.getAsJsonObject().entrySet();
                for (Map.Entry<String, ?> keyPair : depKeyPairs) {
                    depNode.addChild(new DefaultNode(keyPair.getKey() + " = " + keyPair.getValue()));
                }
                if (!depNode.getChildren().isEmpty()) {
                    node.addChild(depNode);
                }
            }
            return Stream.of(node);
        }

        private Stream<? extends DefaultNode> tryQuiltMod(ZipFile zipFile) {
            ZipEntry fabricModZipEntry = zipFile.getEntry("quilt.mod.json");
            if (fabricModZipEntry == null) {
                return Stream.empty();
            }
            DefaultNode node = new DefaultNode("Unknown mod id");
            node.setAnnotation("[Quilt mod]");
            JsonElement quiltModRoot;
            try (InputStreamReader reader = new InputStreamReader(
                    zipFile.getInputStream(fabricModZipEntry),
                    StandardCharsets.UTF_8)) {
                quiltModRoot = Objects.requireNonNull(
                        JsonParser.parseReader(reader), "quiltModRoot");
            } catch (IOException | RuntimeException e) {
                node.addChild(new DefaultNode("[!!!] Couldn't read fabric.mod.json: " + e));
                return Stream.of(node);
            }
            if (!quiltModRoot.isJsonObject()) {
                node.addChild(new DefaultNode("[!!!] Not a JSON object: " + quiltModRoot));
                return Stream.of(node);
            }
            JsonObject quiltLoaderObj;
            try {
                quiltLoaderObj = quiltModRoot.getAsJsonObject().getAsJsonObject("quilt_loader");
            } catch (ClassCastException e) {
                node.addChild(new DefaultNode("[!!!] Not a JSON object: " + quiltModRoot.getAsJsonObject().get("quilt_loader")));
                return Stream.of(node);
            }
            JsonElement modId = quiltLoaderObj.get("id");
            if (modId == null) {
                node.addChild(new DefaultNode("[!!!] No mod id found: " + quiltLoaderObj));
                return Stream.of(node);
            }
            node.setText(modId.getAsString());
            Stream.of(
                            "group",
                            "version"
                    )
                    .map(key -> Pair.of(key, quiltLoaderObj.get(key)))
                    .filter(p -> p.getValue() != null)
                    .map(keyPair1 -> new DefaultNode(keyPair1.getKey() + " = " + keyPair1.getValue()))
                    .forEach(node::addChild);
            JsonElement quiltModDepObj = quiltLoaderObj.get("depends");
            if (quiltModDepObj != null && quiltModDepObj.isJsonArray() && !quiltModDepObj.getAsJsonArray().isEmpty()) {
                DefaultNode depNode = new DefaultNode("[dependencies]");
                quiltModDepObj.getAsJsonArray().asList().stream().map(e -> {
                    if (e.isJsonObject()) {
                        JsonObject o = (JsonObject) e;
                        JsonPrimitive id = o.has("id") ? o.getAsJsonPrimitive("id") : null;
                        JsonElement versions = o.has("versions") ? o.get("versions") : null;
                        JsonElement unless = o.has("unless") ? o.get("unless") : null;
                        if (id == null) return new DefaultNode("invalid dependency without id");
                        DefaultNode dependencyNode;
                        if (versions != null) {
                            dependencyNode = new DefaultNode(id.getAsString() + " = " + versions);
                        } else {
                            dependencyNode = new DefaultNode(id.getAsString());
                        }
                        if (unless != null) {
                            dependencyNode.setAnnotation("unless " + unless);
                        }
                        return dependencyNode;
                    } else if (e.isJsonPrimitive()) {
                        JsonPrimitive o = ((JsonPrimitive) e);
                        if (o.isString()) {
                            return new DefaultNode(o.getAsString());
                        } else {
                            return new DefaultNode("invalid dependency " + o);
                        }
                    } else {
                        return new DefaultNode("invalid dependency " + e);
                    }
                }).forEachOrdered(depNode::addChild);
                if (!depNode.getChildren().isEmpty()) {
                    node.addChild(depNode);
                }
            }
            return Stream.of(node);
        }

        private Stream<? extends DefaultNode> tryModsToml(ZipFile zipFile) {
            return Stream.concat(
                    tryModsToml("META-INF/mods.toml", zipFile, "Forge"),
                    tryModsToml("META-INF/neoforge.mods.toml", zipFile, "NeoForge")
            );
        }

        @SuppressWarnings("unchecked")
        private Stream<? extends DefaultNode> tryModsToml(String entry, ZipFile zipFile, String modType) {
            ZipEntry modsTomlZipEntry = zipFile.getEntry(entry);
            if (modsTomlZipEntry == null) {
                return Stream.empty();
            }

            String modAnnotation = String.format(Locale.ROOT, "[%s mod]", modType);
            Toml toml = new Toml();
            try (InputStreamReader reader = new InputStreamReader(
                    zipFile.getInputStream(modsTomlZipEntry),
                    StandardCharsets.UTF_8
            )) {
                toml.read(reader);
            } catch (IOException | RuntimeException e) {
                DefaultNode node = new DefaultNode("[!!!] Couldn't read " + entry + ": " + e);
                node.setAnnotation(modAnnotation);
                return Stream.of(node);
            }
            Map<String, Object> map = toml.toMap();
            Object dependenciesObj = map.get("dependencies");
            if (map.containsKey("mods")) {
                Object modsObj = map.get("mods");
                if (modsObj instanceof List) {
                    List<Map<String, Object>> mods = (List<Map<String, Object>>) modsObj;

                    return mods.stream().map(mod -> {
                        DefaultNode modNode = new DefaultNode("Unknown mod id");
                        modNode.setAnnotation(modAnnotation);
                        String modId = getModId(mod);
                        if (modId == null) {
                            modNode.addChild(new DefaultNode("[!!!] Mod ID not found: " + mod));
                            return modNode;
                        }
                        modNode.setText(modId);

                        displayModsTomlMod(
                                mod,
                                findModDependenciesToml(dependenciesObj, getModId(mod))
                        ).forEachOrdered(modNode::addChild);
                        return modNode;
                    });
                }
            }
            return Stream.empty();
        }

        private String getModId(Map<String, Object> mod) {
            Object modIdObj = mod.get("modId");
            if (modIdObj instanceof String) {
                return (String) modIdObj;
            }
            return null;
        }

        @SuppressWarnings("unchecked")
        private List<Map<String, Object>> findModDependenciesToml(Object dependenciesObj,
                                                                  String modId) {
            if (dependenciesObj == null || modId == null) {
                return null;
            }
            if (dependenciesObj instanceof Map) {
                Map<?, ?> dependencies = (Map<?, ?>) dependenciesObj;
                Object modDependencies = dependencies.get(modId);
                if (modDependencies instanceof List) {
                    return (List<Map<String, Object>>) modDependencies;
                }
            } else {
                log.warn("dependenciesObj is not a Map: {}", dependenciesObj);
            }
            return null;
        }

        private Stream<? extends DefaultNode> displayModsTomlMod(
                Map<String, Object> mod,
                List<Map<String, Object>> dependencies) {
            List<Pair<String, Object>> keyPairs = Stream.of(
                            "version",
                            "displayURL"
                    )
                    .map(key -> Pair.of(key, mod.get(key)))
                    .filter(p -> p.getValue() != null)
                    .filter(p -> {
                        // filter values like ${VERSION}, etc.
                        Object v = p.getValue();
                        if (!(v instanceof String)) {
                            return true;
                        }
                        String s = (String) v;
                        return !s.startsWith("${");
                    })
                    .collect(Collectors.toList());

            Stream<? extends DefaultNode> keyPairsNodes;
            if (keyPairs.isEmpty()) {
                keyPairsNodes = Stream.of(new DefaultNode("[no known toml keys: " + mod + "]"));
            } else {
                keyPairsNodes = keyPairs.stream().map(keyPair -> new DefaultNode(keyPair.getKey() + " = " + keyPair.getValue()));
            }

            boolean hasDependencies = dependencies != null && !dependencies.isEmpty();

            if (hasDependencies) {
                DefaultNode depNode = new DefaultNode("[dependencies]");
                dependencies.stream()
                        .filter(d -> {
                            Object side = d.get("side");
                            return "BOTH".equals(side) || "CLIENT".equals(side);
                        })
                        .filter(d -> d.get("mandatory") == Boolean.TRUE)
                        .filter(d -> d.containsKey("modId"))
                        .map(d -> Pair.of(
                                String.valueOf(d.get("modId")),
                                d.getOrDefault("versionRange", "any")
                        ))
                        .map(keyPair -> new DefaultNode(keyPair.getKey() + " = " + keyPair.getValue()))
                        .forEachOrdered(depNode::addChild);
                if (!depNode.getChildren().isEmpty()) {
                    return Stream.concat(keyPairsNodes, Stream.of(depNode));
                }
            }

            return keyPairsNodes;
        }

        private Stream<? extends DefaultNode> tryMcModInfo(ZipFile zipFile) {
            ZipEntry mcmodZipEntry = zipFile.getEntry("mcmod.info");
            if (mcmodZipEntry == null) {
                return Stream.empty();
            }

            JsonElement mcmodRoot;
            try (InputStreamReader reader = new InputStreamReader(
                    zipFile.getInputStream(mcmodZipEntry),
                    StandardCharsets.UTF_8)) {
                mcmodRoot = Objects.requireNonNull(
                        JsonParser.parseReader(reader), "mcmodRoot");
            } catch (IOException | RuntimeException e) {
                DefaultNode node = new DefaultNode("[!!!] Couldn't read mcmod.info: " + e);
                node.setAnnotation("[Legacy Forge mod]");
                return Stream.of(node);
            }

            JsonArray modList = null;

            if (mcmodRoot.isJsonArray()) {
                // modListVersion = 1

                modList = mcmodRoot.getAsJsonArray();
            } else if (mcmodRoot.isJsonObject()) {
                // modListVersion > 1
                JsonElement modListElement = mcmodRoot.getAsJsonObject().get("modList");

                if (modListElement != null && modListElement.isJsonArray()) {
                    modList = modListElement.getAsJsonArray();
                }
            }

            if (modList == null) {
                DefaultNode node = new DefaultNode("[!!!] Unknown or invalid mcmod.info: " + mcmodRoot);
                node.setAnnotation("[Legacy Forge mod]");
                return Stream.of(node);
            }

            return modList.asList().stream().map(entry -> {
                if (entry.isJsonObject()) {
                    return displayMcModInfo(entry.getAsJsonObject());
                } else {
                    return new DefaultNode("[!!!] Not a JSON object: " + mcmodRoot);
                }
            });
        }

        private DefaultNode displayMcModInfo(JsonObject mcmod) {
            DefaultNode node = new DefaultNode("Unknown mod id");
            node.setAnnotation("[Legacy Forge mod]");

            JsonElement modId = mcmod.get("modid");
            if (modId.isJsonPrimitive()) {
                node.setText(modId.getAsString());
            }

            List<? extends DefaultNode> keyPairs = Stream.of(
                            "version",
                            "mcversion",
                            "url",
                            "requiredMods",
                            "dependencies"
                    )
                    .map(key -> Pair.of(key, mcmod.get(key)))
                    .filter(p -> p.getValue() != null)
                    .filter(p -> {
                        // filter values like @VERSION@, etc.
                        JsonElement v = p.getValue();
                        if (!v.isJsonPrimitive()) {
                            return true;
                        }
                        JsonPrimitive pv = v.getAsJsonPrimitive();
                        if (!pv.isString()) {
                            return true;
                        }
                        String s = pv.getAsString();
                        return !s.startsWith("@") || !s.endsWith("@");
                    })
                    .map(p -> new DefaultNode(p.getKey() + " = " + p.getValue()))
                    .collect(Collectors.toList());

            if (keyPairs.isEmpty()) {
                node.addChild(new DefaultNode("[No known mcmod keys]: " + mcmod));
            } else {
                keyPairs.forEach(node::addChild);
            }

            return node;
        }

    }
}
