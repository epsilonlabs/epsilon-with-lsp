package org.eclipse.epsilon.lsp;

import com.google.common.graph.GraphBuilder;
import com.google.common.graph.MutableGraph;
import com.google.common.graph.Graphs;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.eclipse.epsilon.common.module.ModuleElement;
import org.eclipse.epsilon.common.module.ModuleMarker;
import org.eclipse.epsilon.common.parse.Region;
import org.eclipse.epsilon.common.parse.problem.ParseProblem;
import org.eclipse.epsilon.ecl.EclModule;
import org.eclipse.epsilon.ecl.analyse.EclStaticAnalyser;
import org.eclipse.epsilon.egl.EglModule;
import org.eclipse.epsilon.egl.EgxModule;
import org.eclipse.epsilon.egl.analyse.EglStaticAnalyser;
import org.eclipse.epsilon.egl.analyse.EgxStaticAnalyser;
import org.eclipse.epsilon.emg.EmgModule;
import org.eclipse.epsilon.emg.analyse.EmgStaticAnalyser;
import org.eclipse.epsilon.eml.EmlModule;
import org.eclipse.epsilon.eml.analyse.EmlStaticAnalyser;
import org.eclipse.epsilon.eol.EolModule;
import org.eclipse.epsilon.eol.IEolModule;
import org.eclipse.epsilon.eol.analyse.EolStaticAnalyser;
import org.eclipse.epsilon.eol.analyse.completions.EolCompletion;
import org.eclipse.epsilon.eol.analyse.completions.EolCompletionKind;
import org.eclipse.epsilon.eol.analyse.completions.EolCompletionParseRepairer;
import org.eclipse.epsilon.eol.dom.Import;
import org.eclipse.epsilon.epl.EplModule;
import org.eclipse.epsilon.epl.analyse.EplStaticAnalyser;
import org.eclipse.epsilon.etl.EtlModule;
import org.eclipse.epsilon.etl.analyse.EtlStaticAnalyser;
import org.eclipse.epsilon.evl.EvlModule;
import org.eclipse.epsilon.evl.analyse.EvlStaticAnalyser;
import org.eclipse.epsilon.flock.FlockModule;
import org.eclipse.epsilon.flock.analyse.FlockStaticAnalyser;
import org.eclipse.epsilon.lsp.snippets.EclSnippets;
import org.eclipse.epsilon.lsp.snippets.EglSnippets;
import org.eclipse.epsilon.lsp.snippets.EgxSnippets;
import org.eclipse.epsilon.lsp.snippets.EmlSnippets;
import org.eclipse.epsilon.lsp.snippets.EolSnippets;
import org.eclipse.epsilon.lsp.snippets.EplSnippets;
import org.eclipse.epsilon.lsp.snippets.ErlSnippets;
import org.eclipse.epsilon.lsp.snippets.EtlSnippets;
import org.eclipse.epsilon.lsp.snippets.EvlSnippets;
import org.eclipse.epsilon.lsp.snippets.FlockSnippets;
import org.eclipse.epsilon.lsp.snippets.Snippets;
import org.eclipse.epsilon.pinset.PinsetModule;
import org.eclipse.epsilon.pinset.analyse.PinsetStaticAnalyser;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionItemKind;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.DocumentSymbol;
import org.eclipse.lsp4j.InsertTextFormat;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.WorkspaceFolder;

public class Analyser {
    public static final String LANGUAGE_EVL = "evl";
    public static final String LANGUAGE_ETL = "etl";
    public static final String LANGUAGE_EGL = "egl";
    public static final String LANGUAGE_EGX = "egx";
    public static final String LANGUAGE_ECL = "ecl";
    public static final String LANGUAGE_EML = "eml";
    public static final String LANGUAGE_FLOCK = "mig";
    public static final String LANGUAGE_PINSET = "pinset";
    public static final String LANGUAGE_EPL = "epl";
    public static final String LANGUAGE_EMG = "emg";
    public static final String LANGUAGE_EOL = "eol";

    public static final List<String> PROGRAM_EXTENSIONS =
        List.of(LANGUAGE_EOL, LANGUAGE_EVL, LANGUAGE_EGL, LANGUAGE_EGX, LANGUAGE_ETL, LANGUAGE_ECL,
            LANGUAGE_EML, LANGUAGE_FLOCK, LANGUAGE_PINSET, LANGUAGE_EPL, LANGUAGE_EMG);

    /**
     * Returns whether a path or URI ends with the extension of one of the supported languages.
     */
    public static boolean hasProgramExtension(String pathOrUri) {
        return PROGRAM_EXTENSIONS.stream().anyMatch(extension -> pathOrUri.endsWith("." + extension));
    }

    private static final Logger LOGGER = Logger.getLogger(Analyser.class.getName());

    protected final EpsilonLanguageServer languageServer;
	private MutableGraph<URI> dependencyGraph = GraphBuilder.directed().build();
	private final Map<URI, URI> publishedDocumentUris = new HashMap<>();
	
    public Analyser(EpsilonLanguageServer languageServer) {
        this.languageServer = languageServer;
    }
    
	public void initialize() {
		if (languageServer.workspaceFolders == null)
			return;

		for (WorkspaceFolder wf : languageServer.workspaceFolders) {
			Path path = Paths.get(URI.create(wf.getUri()));
			try (Stream<Path> stream = Files.walk(path)) {
				stream.filter(Files::isRegularFile).filter(f -> hasProgramExtension(f.toString())).forEach(p -> {
							processDocument(p.toUri());
						});

			} catch (IOException e) {
				e.printStackTrace();
			}
		}
	}
	
	public void checkChangedDocument(URI uri, String code) throws URISyntaxException {
		//Update the in-memory contents of the document
		MapEntryRegistry
		.getInstance()
		.putCode(uri.getPath(), code);
		URI documentUri = MapEntryRegistry.canonicalFileUri(uri);
		publishedDocumentUris.putIfAbsent(documentUri, toFileUri(uri));
		// The document is not in the dependency graph if it could not be
		// analysed before (e.g. as parsing it threw an exception)
		Set<URI> affectedDocumentUris = new LinkedHashSet<>();
		affectedDocumentUris.add(documentUri);
		affectedDocumentUris.addAll(getDependents(documentUri));
		for (URI affectedDocumentUri : affectedDocumentUris) {
			processDocument(withScheme(affectedDocumentUri, MapEntryRegistry.PROTOCOL));
		}
	}

	/**
	 * Updates the diagnostics after Epsilon programs have been created, changed
	 * or deleted on disk (e.g. by a version control operation), by re-analysing
	 * them and the programs that import them. Programs that are open in an editor
	 * are not re-analysed when they change on disk, as their contents come from
	 * the editor instead.
	 */
	public void checkChangedFiles(Collection<URI> changedFiles, Collection<URI> deletedFiles) {
		Set<URI> deletedDocumentUris = new HashSet<>();
		Set<URI> affectedDocumentUris = new LinkedHashSet<>();
		for (URI deletedFile : deletedFiles) {
			if (!isEpsilonProgram(deletedFile)) {
				continue;
			}
			URI documentUri = MapEntryRegistry.canonicalFileUri(deletedFile);
			deletedDocumentUris.add(documentUri);
			// Programs importing the deleted program now have unresolved imports
			affectedDocumentUris.addAll(getDependents(documentUri));
			dependencyGraph.removeNode(documentUri);
			URI publishedUri = publishedDocumentUris.remove(documentUri);
			languageServer.getClient().publishDiagnostics(new PublishDiagnosticsParams(
				(publishedUri != null ? publishedUri : toFileUri(deletedFile)).toString(),
				Collections.emptyList()));
		}
		for (URI changedFile : changedFiles) {
			if (!isEpsilonProgram(changedFile) || isOpen(changedFile)) {
				continue;
			}
			URI documentUri = MapEntryRegistry.canonicalFileUri(changedFile);
			publishedDocumentUris.putIfAbsent(documentUri, toFileUri(changedFile));
			affectedDocumentUris.add(documentUri);
			affectedDocumentUris.addAll(getDependents(documentUri));
		}

		affectedDocumentUris.removeAll(deletedDocumentUris);
		for (URI documentUri : affectedDocumentUris) {
			try {
				// Parse through the mapentry scheme, so that dependents which are
				// open in an editor are analysed with their unsaved contents
				processDocument(withScheme(documentUri, MapEntryRegistry.PROTOCOL));
			} catch (URISyntaxException e) {
				LOGGER.warning("Failed to analyse " + documentUri + ": " + e.getMessage());
			}
		}
	}

	/**
	 * Returns the programs that import the given program, directly or
	 * transitively, including the program itself if it has been analysed.
	 */
	private Set<URI> getDependents(URI documentUri) {
		if (!dependencyGraph.nodes().contains(documentUri)) {
			return Collections.emptySet();
		}
		return Graphs.reachableNodes(Graphs.transpose(dependencyGraph), documentUri);
	}

	protected boolean isEpsilonProgram(URI uri) {
		return PROGRAM_EXTENSIONS.contains(getFileExtension(uri));
	}

	private static boolean isOpen(URI uri) {
		return uri.getPath() != null && MapEntryRegistry.getInstance().getCode(uri.getPath()) != null;
	}

	public void processDocument(URI uri){
		IEolModule module = createModule(getFileExtension(uri));
		List<Diagnostic> diagnostics = Collections.emptyList();
		URI documentUri = MapEntryRegistry.canonicalFileUri(uri);
		URI publishedDocumentUri = toFileUri(uri);
		if (MapEntryRegistry.PROTOCOL.equals(uri.getScheme())) {
			publishedDocumentUris.putIfAbsent(documentUri, publishedDocumentUri);
		}
		else {
			publishedDocumentUris.put(documentUri, publishedDocumentUri);
		}
		
		if(module !=null) {
			Exception parseException = null;
			try {
				module.parse(uri);
			} catch (Exception e) {
				// The module keeps the problems it has found before failing, so they
				// are still reported below rather than leaving the document without errors
				parseException = e;
				LOGGER.warning("Failed to parse " + uri + ": " + e.getMessage());
			}

			//parser diagnostics
			diagnostics = getDiagnostics(getReportedParseProblems(module, parseException));

			if (parseException == null) {
				try {
					//build dependency graph
					URI moduleUri = MapEntryRegistry.canonicalFileUri(module.getUri());
					dependencyGraph.addNode(moduleUri);
					for(Import i : module.getImports()) {
						dependencyGraph.putEdge(moduleUri,
							MapEntryRegistry.canonicalFileUri(i.getImportedModule().getUri()));
					}

					if(diagnostics.size() == 0) {
						EolStaticAnalyser staticAnalyser = createStaticAnalyser(module);
						List<ModuleMarker> markers = staticAnalyser.validate(module);
						diagnostics.addAll(markersToDiagnostics(markers));
					}
				} catch (Exception e) {
					LOGGER.warning("Failed to analyse " + uri + ": " + e.getMessage());
				}
			}
		}

		URI diagnosticUri = publishedDocumentUris.getOrDefault(documentUri, publishedDocumentUri);
		languageServer.getClient().publishDiagnostics(
			new PublishDiagnosticsParams(diagnosticUri.toString(), diagnostics));

	}
	
	/**
	 * Parsing can throw when the parser has recovered from syntax errors but the
	 * recovered tree cannot be built into an AST (e.g. <code>for (3 in ...)</code>).
	 * The module then records the exception as an additional parse problem, which is
	 * only reported when there are no other problems to explain it.
	 */
	protected List<ParseProblem> getReportedParseProblems(IEolModule module, Exception parseException) {
		List<ParseProblem> problems = module.getParseProblems();
		if (parseException == null) {
			return problems;
		}
		String exceptionReason = "Exception during parsing: " + parseException.getLocalizedMessage();
		List<ParseProblem> otherProblems = problems.stream()
			.filter(problem -> !exceptionReason.equals(problem.getReason()))
			.collect(Collectors.toList());
		return otherProblems.isEmpty() ? problems : otherProblems;
	}

    protected List<Diagnostic> getDiagnostics(List<ParseProblem> problems) {
        List<Diagnostic> diagnostics = new ArrayList<>();
        for (ParseProblem problem : problems) {
            Diagnostic diagnostic = new Diagnostic();
            diagnostic.setSeverity(problem.getSeverity() == ParseProblem.ERROR ? DiagnosticSeverity.Error : DiagnosticSeverity.Warning);
            diagnostic.setMessage(problem.getReason());
            // Problems without a location (e.g. exceptions during parsing) have negative
            // line/column numbers, which are not valid LSP positions
            Position position = new Position(Math.max(problem.getLine() - 1, 0), Math.max(problem.getColumn(), 0));
            diagnostic.setRange(new Range(position, new Position(position.getLine(), position.getCharacter())));
            diagnostics.add(diagnostic);
        }
        return diagnostics;
    }
    
    private List<Diagnostic> markersToDiagnostics(List<ModuleMarker> markers){
    	List<Diagnostic> diagnostics = new ArrayList<Diagnostic>();
    	for(ModuleMarker m : markers) {
    		Diagnostic d = new Diagnostic();
    		if(m.getSeverity() == ModuleMarker.Severity.Error) {
    			d.setSeverity(DiagnosticSeverity.Error);
    		}
    		else if(m.getSeverity() == ModuleMarker.Severity.Warning) {
    			d.setSeverity(DiagnosticSeverity.Warning);
    		}
    		else if (m.getSeverity() == ModuleMarker.Severity.Information) {
    			d.setSeverity(DiagnosticSeverity.Information);
    		}
    		d.setMessage(m.getMessage());
    		m.getRegion().getStart().getLine();
    		Position start = new Position(m.getRegion().getStart().getLine() - 1, m.getRegion().getStart().getColumn());
    		Position end = new Position(m.getRegion().getEnd().getLine() - 1, m.getRegion().getEnd().getColumn());
    		d.setRange(new Range(start,end));
    		diagnostics.add(d);
    	}
    	return diagnostics;
    }
	
	public List<CompletionItem> getCompletions(URI fileUri, Position lspPosition) {
		IEolModule module = createModule(getFileExtension(fileUri));
		if (module == null) {
			return Collections.emptyList();
		}

		final String code = readDocumentCode(fileUri);
		final Snippets snippets = createSnippets(getFileExtension(fileUri));
		if (snippets != null && !snippets.isInCode(code, lspPosition)) {
			// e.g. EGL template text, where only static templates are offered
			return getSnippetCompletions(snippets, code, lspPosition);
		}

		// LSP positions are 0-based for both line and character. Epsilon's
		// Position uses 1-based lines and 0-based columns (consistent with
		// how markersToDiagnostics converts the other way around).
		final org.eclipse.epsilon.common.parse.Position epsilonPosition =
			new org.eclipse.epsilon.common.parse.Position(
				lspPosition.getLine() + 1, lspPosition.getCharacter());

		// Always parse through the mapentry scheme so that unsaved buffers
		// are picked up; SingletonMapStreamHandlerService falls back to the
		// file on disk when the registry does not contain the path.
        final URI moduleUri;
        try {
            moduleUri = withScheme(fileUri, MapEntryRegistry.PROTOCOL);
        } catch (URISyntaxException e) {
            e.printStackTrace();
            return Collections.emptyList();
        }

		try {
			module.parse(moduleUri);
		} catch (Exception e) {
			// Parsing can fail while the user is typing; fall through and
			// still try to return completions if a partial AST is available.
			e.printStackTrace();
		}

		// The repair completes the code being typed at the cursor, but it can also break code
		// that was complete, e.g. by ending an ETL guard with a semicolon on the blank line
		// after it; the code is then completed as it is
		IEolModule repairedModule = parseRepairedCompletionModule(fileUri, epsilonPosition);
		if (repairedModule != null
				&& repairedModule.getParseProblems().size() <= module.getParseProblems().size()) {
			module = repairedModule;
		}

		final EolStaticAnalyser staticAnalyser = createStaticAnalyser(module);

		// Best-effort validation: parser recovery can produce a partial AST even
		// when there are parse problems, and autocomplete should still use any
		// visible-variable snapshots that can be collected from that AST.
		try {
			staticAnalyser.validate(module);
		} catch (Exception e) {
			LOGGER.warning("Static analysis failed while computing completions: " + e.getMessage());
		}

		final List<EolCompletion> completions = staticAnalyser.getCompletions(module, epsilonPosition);
        final List<CompletionItem> items = new ArrayList<>(completions.size());
        for (EolCompletion c : completions) {
            final CompletionItem item = new CompletionItem(c.getLabel());
            item.setKind(toCompletionItemKind(c.getKind()));
            item.setDetail(c.getDetail());
            boolean snippet = c.getKind() == EolCompletionKind.OPERATION
                && !c.getParameterNames().isEmpty() && languageServer.supportsCompletionSnippets();
            item.setInsertText(toCompletionItemInsertText(c, snippet));
            if (snippet) {
                item.setInsertTextFormat(InsertTextFormat.Snippet);
            }
            item.setFilterText(c.getName());
            // Completions that match the expected type (e.g. of an operation parameter) come first,
            // and properties come before operations
            item.setSortText((c.isExpectedTypeMatch() ? "0" : "1")
                + (c.getKind() == EolCompletionKind.PROPERTY ? "0" : "1") + item.getLabel());
            items.add(item);
        }
		items.addAll(getSnippetCompletions(snippets, code, lspPosition));
		return items;
	}

	private List<CompletionItem> getSnippetCompletions(Snippets snippets, String code, Position lspPosition) {
		if (snippets == null || !languageServer.supportsCompletionSnippets()) {
			return Collections.emptyList();
		}
		return snippets.getCompletionItems(code, lspPosition);
	}

	public List<Location> getDeclarations(URI fileUri, Position lspPosition) {
		IEolModule module = createModule(getFileExtension(fileUri));
		if (module == null) {
			return Collections.emptyList();
		}

		final org.eclipse.epsilon.common.parse.Position epsilonPosition =
			new org.eclipse.epsilon.common.parse.Position(
				lspPosition.getLine() + 1, lspPosition.getCharacter());

		final URI moduleUri;
		try {
			moduleUri = withScheme(fileUri, MapEntryRegistry.PROTOCOL);
		} catch (URISyntaxException e) {
			e.printStackTrace();
			return Collections.emptyList();
		}

		try {
			module.parse(moduleUri);
		} catch (Exception e) {
			e.printStackTrace();
		}

		final EolStaticAnalyser staticAnalyser = createStaticAnalyser(module);
		try {
			staticAnalyser.validate(module);
		} catch (Exception e) {
			LOGGER.warning("Static analysis failed while resolving declaration: " + e.getMessage());
		}

		List<Location> locations = new ArrayList<Location>();
		for (ModuleElement declaration : staticAnalyser.getDeclarations(module, epsilonPosition)) {
			Location location = toLocation(declaration, fileUri);
			if (location != null) {
				locations.add(location);
			}
		}
		return locations;
	}

	public List<DocumentSymbol> getDocumentSymbols(URI fileUri) {
		return extractDocumentSymbols(fileUri).symbols;
	}

	DocumentSymbolExtractor.Extraction extractDocumentSymbols(URI fileUri) {
		IEolModule module = createModule(getFileExtension(fileUri));
		if (module == null) {
			return DocumentSymbolExtractor.Extraction.empty();
		}

		final URI moduleUri;
		try {
			moduleUri = withScheme(fileUri, MapEntryRegistry.PROTOCOL);
		} catch (URISyntaxException e) {
			LOGGER.warning("Failed to create document symbol URI: " + e.getMessage());
			return DocumentSymbolExtractor.Extraction.empty();
		}

		try {
			module.parse(moduleUri);
		} catch (Exception e) {
			// Parser recovery may still have produced declarations that are useful
			// while the document is being edited.
			LOGGER.warning("Failed to parse document while computing symbols: " + e.getMessage());
		}

		return DocumentSymbolExtractor.extract(module, readDocumentCode(fileUri));
	}

	Location getDocumentSymbolLocation(URI fileUri, int rootLine, int rootCharacter,
			List<String> pathSignatures, List<Integer> childPath,
			List<List<String>> siblingSignatures) {
		if (childPath == null || pathSignatures == null
				|| siblingSignatures == null || pathSignatures.size() != childPath.size() + 1
				|| siblingSignatures.size() != childPath.size()) {
			return null;
		}

		DocumentSymbolExtractor.Extraction extraction = extractDocumentSymbols(fileUri);
		for (DocumentSymbol root : extraction.symbols) {
			if (root.getRange() == null || root.getRange().getStart() == null) {
				continue;
			}
			Position rootPosition = root.getRange().getStart();
			if (rootPosition.getLine() != rootLine || rootPosition.getCharacter() != rootCharacter
					|| !EpsilonWorkspaceService.documentSymbolSignature(root).equals(pathSignatures.get(0))) {
				continue;
			}

			DocumentSymbol selected = root;
			for (int depth = 0; depth < childPath.size(); depth++) {
				Integer childIndex = childPath.get(depth);
				List<DocumentSymbol> children = selected.getChildren();
				if (childIndex == null || childIndex < 0 || children == null) {
					return null;
				}
				String signature = pathSignatures.get(depth + 1);
				if (sameDocumentSymbolSignatures(children, siblingSignatures.get(depth))) {
					if (childIndex >= children.size()) {
						return null;
					}
					selected = children.get(childIndex);
					if (!EpsilonWorkspaceService.documentSymbolSignature(selected).equals(signature)) {
						return null;
					}
				}
				else {
					if (Collections.frequency(siblingSignatures.get(depth), signature) != 1) {
						return null;
					}
					selected = uniqueDocumentSymbol(children, signature);
					if (selected == null) {
						return null;
					}
				}
			}
			Location location = extraction.locations.get(selected);
			return location == null ? null : copy(location);
		}
		return null;
	}

	private static boolean sameDocumentSymbolSignatures(
			List<DocumentSymbol> symbols, List<String> signatures) {
		if (signatures == null || symbols.size() != signatures.size()) {
			return false;
		}
		for (int index = 0; index < symbols.size(); index++) {
			if (!EpsilonWorkspaceService.documentSymbolSignature(symbols.get(index)).equals(signatures.get(index))) {
				return false;
			}
		}
		return true;
	}

	private static DocumentSymbol uniqueDocumentSymbol(List<DocumentSymbol> symbols, String signature) {
		DocumentSymbol match = null;
		for (DocumentSymbol symbol : symbols) {
			if (EpsilonWorkspaceService.documentSymbolSignature(symbol).equals(signature)) {
				if (match != null) {
					return null;
				}
				match = symbol;
			}
		}
		return match;
	}

	private static Location copy(Location location) {
		Range range = location.getRange();
		return new Location(location.getUri(), new Range(
			new Position(range.getStart().getLine(), range.getStart().getCharacter()),
			new Position(range.getEnd().getLine(), range.getEnd().getCharacter())));
	}

	private Location toLocation(ModuleElement element, URI fallbackUri) {
		Region region = element.getRegion();
		if (region == null || region.getStart() == null || region.getEnd() == null) {
			return null;
		}
		return new Location(toLspUri(element.getUri(), fallbackUri), new Range(
			toLspPosition(region.getStart()), toLspPosition(region.getEnd())));
	}

	private String toLspUri(URI uri, URI fallbackUri) {
		URI targetUri = uri != null ? uri : fallbackUri;
		if (MapEntryRegistry.PROTOCOL.equals(targetUri.getScheme())) {
			try {
				return withScheme(targetUri, "file").toString();
			} catch (URISyntaxException e) {
				e.printStackTrace();
			}
		}
		return targetUri.toString();
	}

	private static URI withScheme(URI uri, String scheme) throws URISyntaxException {
		return new URI(scheme, uri.getAuthority() == null ? "" : uri.getAuthority(),
			uri.getPath(), uri.getQuery(), uri.getFragment());
	}

	private static URI toFileUri(URI uri) {
		if (MapEntryRegistry.PROTOCOL.equals(uri.getScheme())) {
			try {
				return withScheme(uri, "file");
			}
			catch (URISyntaxException ex) {
				return uri;
			}
		}
		return uri;
	}

	private Position toLspPosition(org.eclipse.epsilon.common.parse.Position position) {
		return new Position(position.getLine() - 1, Math.max(position.getColumn(), 0));
	}

	protected EolStaticAnalyser createStaticAnalyser(IEolModule module) {
		EolStaticAnalyser analyser;
		if (module instanceof EvlModule) {
			analyser = new EvlStaticAnalyser(languageServer.getModelFactory());
		}
		else if (module instanceof EglModule) {
			analyser = new EglStaticAnalyser(languageServer.getModelFactory());
		}
		else if (module instanceof EgxModule) {
			analyser = new EgxStaticAnalyser(languageServer.getModelFactory());
		}
		// EML modules are also ETL modules, so they are checked first
		else if (module instanceof EmlModule) {
			analyser = new EmlStaticAnalyser(languageServer.getModelFactory());
		}
		else if (module instanceof EtlModule) {
			analyser = new EtlStaticAnalyser(languageServer.getModelFactory());
		}
		else if (module instanceof EclModule) {
			analyser = new EclStaticAnalyser(languageServer.getModelFactory());
		}
		else if (module instanceof FlockModule) {
			analyser = new FlockStaticAnalyser(languageServer.getModelFactory());
		}
		else if (module instanceof PinsetModule) {
			analyser = new PinsetStaticAnalyser(languageServer.getModelFactory());
		}
		// EMG modules are also EPL modules, so they are checked first
		else if (module instanceof EmgModule) {
			analyser = new EmgStaticAnalyser(languageServer.getModelFactory());
		}
		else if (module instanceof EplModule) {
			analyser = new EplStaticAnalyser(languageServer.getModelFactory());
		}
		else {
			analyser = new EolStaticAnalyser(languageServer.getModelFactory());
		}
		analyser.setNativeTypeClassLoaders(languageServer.getNativeTypeClassLoaders());
		return analyser;
	}

	private static String toCompletionItemInsertText(EolCompletion completion, boolean snippet) {
		if (completion.getKind() == EolCompletionKind.OPERATION) {
			if (!snippet) {
				return completion.getName() + "()";
			}
			StringBuilder insertText = new StringBuilder(escapeSnippetText(completion.getName())).append("(");
			List<String> parameterNames = completion.getParameterNames();
			for (int i = 0; i < parameterNames.size(); i++) {
				if (i > 0) {
					// e.g. select(${1:iterator}|${2:condition})
					insertText.append(i == 1 && completion.isFirstOrder() ? "|" : ", ");
				}
				insertText.append("${").append(i + 1).append(":")
					.append(escapeSnippetText(parameterNames.get(i))).append("}");
			}
			return insertText.append(")$0").toString();
		}
		return completion.getName();
	}

	private static String escapeSnippetText(String text) {
		return text.replace("\\", "\\\\").replace("$", "\\$").replace("}", "\\}");
	}

	protected IEolModule parseRepairedCompletionModule(URI fileUri,
			org.eclipse.epsilon.common.parse.Position epsilonPosition) {
		String code = readDocumentCode(fileUri);
		if (code == null) {
			return null;
		}

		String repairedCode = new EolCompletionParseRepairer().repair(code, epsilonPosition);
		if (repairedCode == null || repairedCode.equals(code)) {
			return null;
		}

		IEolModule repairedModule = createModule(getFileExtension(fileUri));
		if (repairedModule == null) {
			return null;
		}

		try {
			repairedModule.parse(repairedCode, sourceFileFor(fileUri));
			return repairedModule;
		} catch (Exception e) {
			LOGGER.warning("Failed to parse repaired completion source: " + e.getMessage());
			return null;
		}
	}

	protected String readDocumentCode(URI fileUri) {
		String code = MapEntryRegistry.getInstance().getCode(fileUri.getPath());
		if (code != null) {
			return code;
		}
		try {
			return new String(Files.readAllBytes(Paths.get(fileUri)), StandardCharsets.UTF_8);
		} catch (Exception e) {
			LOGGER.warning("Failed to read document source: " + e.getMessage());
			return null;
		}
	}

	protected File sourceFileFor(URI fileUri) {
		try {
			return "file".equals(fileUri.getScheme()) ? new File(fileUri) : null;
		} catch (IllegalArgumentException e) {
			return null;
		}
	}

	protected String getFileExtension(URI uri) {
		String path = uri.getPath();
		int dot = path != null ? path.lastIndexOf('.') : -1;
		return dot >= 0 ? path.substring(dot + 1) : "";
	}

	private static CompletionItemKind toCompletionItemKind(EolCompletionKind kind) {
        if (kind == null) {
            return CompletionItemKind.Variable;
        }
			switch (kind) {
			case OPERATION:
				return CompletionItemKind.Method;
			case PROPERTY:
				return CompletionItemKind.Property;
			// LSP4J does not have a dedicated `Parameter` kind; `Variable`
			// is the conventional fallback used by most language servers.
			case PARAMETER:
            case VARIABLE:
                return CompletionItemKind.Variable;
            case SPECIAL_VARIABLE:
                // self, loopCount, hasMore are language-level contextual
                // identifiers, so we surface them as keywords for clarity.
                return CompletionItemKind.Keyword;
            case TYPE:
                return CompletionItemKind.Class;
            case MODEL:
                return CompletionItemKind.Module;
            case PACKAGE:
                return CompletionItemKind.Folder;
            case ENUM:
                return CompletionItemKind.Enum;
            case ENUM_LITERAL:
                return CompletionItemKind.EnumMember;
            default:
                return CompletionItemKind.Variable;
        }
    }

    protected IEolModule createModule(String languageId) {
        switch (languageId) {
            case LANGUAGE_EVL: return new EvlModule();
            case LANGUAGE_ETL: return new EtlModule();
            case LANGUAGE_EGL: return new EglModule();
            case LANGUAGE_EGX: return new EgxModule();
            case LANGUAGE_ECL: return new EclModule();
            case LANGUAGE_EML: return new EmlModule();
            case LANGUAGE_FLOCK: return new FlockModule();
            case LANGUAGE_PINSET: return new PinsetModule();
            case LANGUAGE_EPL: return new EplModule();
            case LANGUAGE_EMG: return new EmgModule();
            case LANGUAGE_EOL: return new EolModule();
            default:
                LOGGER.warning("Unknown language " + languageId);
                return null;
        }
    }

    protected Snippets createSnippets(String languageId) {
        switch (languageId) {
            case LANGUAGE_EVL: return new EvlSnippets();
            case LANGUAGE_ETL: return new EtlSnippets();
            case LANGUAGE_EGL: return new EglSnippets();
            case LANGUAGE_EGX: return new EgxSnippets();
            case LANGUAGE_ECL: return new EclSnippets();
            case LANGUAGE_EML: return new EmlSnippets();
            case LANGUAGE_FLOCK: return new FlockSnippets();
            case LANGUAGE_PINSET: return new ErlSnippets();
            case LANGUAGE_EPL:
            case LANGUAGE_EMG: return new EplSnippets();
            case LANGUAGE_EOL: return new EolSnippets();
            default: return null;
        }
    }
}
