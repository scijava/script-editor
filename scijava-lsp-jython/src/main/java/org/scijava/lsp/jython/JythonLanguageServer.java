/*-
 * #%L
 * Jython code intelligence for SciJava, via Jython's own parser.
 * %%
 * Copyright (C) 2026 SciJava developers.
 * %%
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 * 
 * 1. Redistributions of source code must retain the above copyright notice,
 *    this list of conditions and the following disclaimer.
 * 2. Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 * 
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
 * ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDERS OR CONTRIBUTORS BE
 * LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR
 * CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF
 * SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS
 * INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN
 * CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
 * ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE
 * POSSIBILITY OF SUCH DAMAGE.
 * #L%
 */
package org.scijava.lsp.jython;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import javax.script.ScriptContext;

import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionItemKind;
import org.eclipse.lsp4j.CompletionList;
import org.eclipse.lsp4j.CompletionParams;
import org.eclipse.lsp4j.DidChangeTextDocumentParams;
import org.eclipse.lsp4j.DidChangeWatchedFilesParams;
import org.eclipse.lsp4j.DidCloseTextDocumentParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.FileEvent;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.HoverParams;
import org.eclipse.lsp4j.InitializeParams;
import org.eclipse.lsp4j.InitializedParams;
import org.eclipse.lsp4j.SignatureHelp;
import org.eclipse.lsp4j.SignatureHelpParams;
import org.eclipse.lsp4j.TextDocumentContentChangeEvent;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError;
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode;
import org.eclipse.lsp4j.services.LanguageServer;
import org.eclipse.lsp4j.services.TextDocumentService;
import org.scijava.lsp.Environment;
import org.scijava.lsp.LanguageServerService;
import org.scijava.lsp.Positions;
import org.scijava.lsp.jvm.AbstractInProcessLanguageServer;
import org.scijava.lsp.jvm.ClassIndex;

/**
 * A language server for Jython. Leans upon a Python server, with
 * added Python stubs for Java types.
 * <p>
 * FIXME Diagnostics: the Python server reads scripts as Python 3, and so would
 * report Jython's Python 2 (e.g. {@code print "x"}) as problems; it is never
 * asked for them.
 * FIXME Python 2: completions are of Python 3's builtins and standard library
 * (mostly the same as Jython's); only names like {@code __name__} are kept to
 * Jython's.
 * FIXME Overloads: signature help shows only the last of a Java method's
 * overloads, not all of them rated against the arguments typed.
 * FIXME Arguments: in a call, the variables of the parameter's type are not
 * offered first.
 * FIXME Parameter names: Java methods' are named after their types (e.g.
 * {@code long1}), as reflection does not know them.
 *
 * @author Albert Cardona
 * @author Curtis Rueden
 * @author Gabriel Selzer
 */
class JythonLanguageServer extends AbstractInProcessLanguageServer {

	static {
		// Warm the class index in the background, as completion needs it.
		new Thread(ClassIndex::ensureCache, "Jython-ClassIndex-warmup").start();
	}

	/** Marks the completions made here, rather than by the Python server. */
	private static final String OWN = "jython-class-name";

	private static final Pattern //
	fromImport = Pattern.compile(
		"^((from|import)[ \\t]+)([a-zA-Z_][a-zA-Z0-9._]*)$"), //
		fastImport = Pattern.compile(
			"^(from[ \\t]+)([a-zA-Z_][a-zA-Z0-9._]*)[ \\t]+$"), //
		importStatement = Pattern.compile(
			"^((from[ \\t]+([a-zA-Z0-9._]+)[ \\t]+|[ \\t]*)import[ \\t]+)([a-zA-Z0-9_., \\t]*)$"), //
		simpleClassName = Pattern.compile("^(.*[ \\t]+|)([A-Z_][a-zA-Z0-9_]+)$");

	/**
	 * The names like {@code __name__} that Jython 2.7 has, unqualified: its
	 * module globals, builtins and modules. (The Python server knows Python 3's,
	 * e.g. {@code __build_class__}.)
	 */
	private static final Set<String> DUNDERS = new HashSet<>(Arrays.asList(
		"__builtins__", "__doc__", "__file__", "__name__", "__package__",
		"__debug__", "__import__", "__future__", "__main__", "__builtin__"));

	/** A name like {@code __name__}. */
	private static final Pattern DUNDER = Pattern.compile("__\\w+__");

	/** The Python server. */
	private final LanguageServer python;
	private final JavaStubs stubs = JavaStubs.instance();

	/** Tells the Python server of the stubs written, which it may have cached. */
	private final Consumer<List<FileEvent>> written;

	/** The scripts' texts, by URI: to know the names they mention. */
	private final Map<String, String> texts = new ConcurrentHashMap<>();

	/**
	 * How long to wait, at most, for the stubs of the packages a script imports
	 * before asking the Python server about it (in seconds).
	 */
	private static final long STUB_TIMEOUT = 10;

	/**
	 * How many times to ask the Python server again when an answer is
	 * invalidated as it is made (e.g. by stubs written meanwhile).
	 */
	private static final int RETRIES = 5;

	/** How long to wait before asking again, in milliseconds. */
	private static final long RETRY_DELAY = 100;

	/**
	 * @param environment Where the scripts run (e.g. a live interpreter).
	 * @param servers Launches the Python server.
	 */
	JythonLanguageServer(final Environment environment,
		final LanguageServerService servers)
	{
		super(environment);
		// NB: The server may refuse a search path that is not (yet) a directory,
		// as before the first stubs are written.
		stubs.dir().mkdirs();
		python = servers.launch("python", new Environment().withPaths(Collections
			.singletonList(stubs.dir().getAbsolutePath())));
		written = events -> python.getWorkspaceService().didChangeWatchedFiles(
			new DidChangeWatchedFilesParams(events));
		stubs.listen(written);
		python.initialize(new InitializeParams()).thenRun(() -> python
			.initialized(new InitializedParams()));
	}

	// -- LanguageServer, with the Python server --

	@Override
	public void didOpen(final DidOpenTextDocumentParams params) {
		super.didOpen(params);
		final TextDocumentItem item = params.getTextDocument();
		texts.put(item.getUri(), item.getText());
		writeStubs(item.getText());
		documents().didOpen(new DidOpenTextDocumentParams(new TextDocumentItem(
			item.getUri(), "python", item.getVersion(), item.getText())));
	}

	@Override
	public void didChange(final DidChangeTextDocumentParams params) {
		super.didChange(params);
		if (params.getContentChanges().isEmpty()) return;
		final String text = params.getContentChanges().get(params
			.getContentChanges().size() - 1).getText();
		texts.put(params.getTextDocument().getUri(), text);
		writeStubs(text);
		documents().didChange(new DidChangeTextDocumentParams(params
			.getTextDocument(), Collections.singletonList(
				new TextDocumentContentChangeEvent(text))));
	}

	@Override
	public void didClose(final DidCloseTextDocumentParams params) {
		super.didClose(params);
		texts.remove(params.getTextDocument().getUri());
		documents().didClose(params);
	}

	/**
	 * The server's completions, then those of Java classes not imported yet,
	 * whose names the server has not completed; without names like
	 * {@code __name__} that Jython does not have.
	 */
	@Override
	public CompletableFuture<Either<List<CompletionItem>, CompletionList>>
		completion(final CompletionParams params)
	{
		final CompletionList own = super.completion(params).join().getRight();
		final Set<String> dunders = dunders(params);
		// TODO: In a call's arguments, with nothing typed, offer the variables of
		// the parameter's type first, as Jython's own analysis did.
		return whenReady(params.getTextDocument().getUri(), () -> documents()
			.completion(params)).thenApply(answer -> {
			final CompletionList merged = merge(list(answer), own);
			if (dunders != null) merged.getItems().removeIf(item -> DUNDER.matcher(
				item.getLabel()).matches() && !dunders.contains(item.getLabel()));
			return Either.forRight(merged);
		});
	}

	@Override
	public CompletableFuture<CompletionItem> resolveCompletionItem(
		final CompletionItem item)
	{
		if (OWN.equals(item.getData())) {
			return CompletableFuture.completedFuture(item);
		}
		return documents().resolveCompletionItem(item);
	}

	@Override
	public CompletableFuture<SignatureHelp> signatureHelp(
		final SignatureHelpParams params)
	{
		// TODO: All of a Java method's overloads, rated against the arguments
		// typed, as Jython's own analysis did.
		return whenReady(params.getTextDocument().getUri(), () -> documents()
			.signatureHelp(params));
	}

	@Override
	public CompletableFuture<Hover> hover(final HoverParams params) {
		return whenReady(params.getTextDocument().getUri(), () -> documents()
			.hover(params));
	}

	@Override
	public CompletableFuture<Object> shutdown() {
		stubs.unlisten(written);
		return python.shutdown().thenCompose(done -> super.shutdown());
	}

	// -- AbstractInProcessLanguageServer --

	/** Java classes, and their packages, as the caret's line is typed. */
	@Override
	protected CompletionList complete(final Document doc, final int caret) {
		final String line = doc.lineTo(caret);
		if (line.trim().startsWith("#")) {
			return list(doc, caret, caret, new ArrayList<>());
		}
		final String typed = alreadyEnteredText(line);
		final List<CompletionItem> items = classNames(typed, doc.text());
		for (final CompletionItem item : items) item.setData(OWN);
		return list(doc, caret - typed.length(), caret, items);
	}

	// -- Helper methods --

	/**
	 * The names like {@code __name__} to complete unqualified, at the position
	 * asked about: Jython's, and those the script or the live interpreter has;
	 * or null if completing a member (e.g. after {@code x.}), whose names the
	 * server knows.
	 */
	private Set<String> dunders(final CompletionParams params) {
		final String text = texts.getOrDefault(params.getTextDocument().getUri(),
			"");
		int start = Math.min(Positions.offset(text, params.getPosition()), text
			.length());
		while (start > 0 && (Character.isLetterOrDigit(text.charAt(start - 1)) ||
			text.charAt(start - 1) == '_')) start--;
		if (start > 0 && text.charAt(start - 1) == '.') return null;
		final Set<String> names = new HashSet<>(DUNDERS);
		final Matcher m = DUNDER.matcher(text);
		while (m.find()) names.add(m.group());
		environment().live().map(l -> l.getBindings(ScriptContext.ENGINE_SCOPE))
			.ifPresent(b -> names.addAll(b.keySet()));
		return names;
	}

	private TextDocumentService documents() {
		return python.getTextDocumentService();
	}

	/**
	 * Starts writing the stubs of the packages a script imports, so that they
	 * are likely written by the time a request about it waits for them (see
	 * {@link #whenReady}).
	 * <p>
	 * NB: A live interpreter's variables are declared, and their packages
	 * imported, in the script's header (see {@code ScriptDialect#header}), so
	 * their stubs are written too.
	 * </p>
	 */
	private void writeStubs(final String text) {
		stubs.ensure(JavaStubs.imports(text));
	}

	/**
	 * Asks the Python server about a script once the stubs of the packages it
	 * imports are written (or, failing that, after {@link #STUB_TIMEOUT}), so
	 * that it knows their Java types. If the server fails, so does the answer;
	 * if it reports the content modified as it answered (e.g. by the stubs of
	 * other packages, written meanwhile), asks again (see {@link #RETRIES}).
	 * <p>
	 * If the script changes before the server is asked (or asked again), the
	 * answer fails with {@link ResponseErrorCode#ContentModified}, without
	 * asking: the request's position is in the earlier text.
	 * </p>
	 * <p>
	 * NB: The server is told of each stub before it counts as written (see
	 * {@link JavaStubs#listen}); as it reads its messages in order, it knows of
	 * them before the question. The stubs were asked for as the script was
	 * opened or changed (see {@link #writeStubs}); asking again just finds
	 * them.
	 * </p>
	 */
	private <T> CompletableFuture<T> whenReady(final String uri,
		final Supplier<CompletableFuture<T>> ask)
	{
		final String requestContent = texts.get(uri);
		if (requestContent == null) {
			// Client asked about a document it hasn't opened yet.
			return CompletableFuture.completedFuture(null);
		}
		// Generate any needed Java stubs
		CompletableFuture<Void> generateStubs = stubs
			.ensure(JavaStubs.imports(requestContent)) //
			.exceptionally(error -> null) //
			.completeOnTimeout(null, STUB_TIMEOUT, TimeUnit.SECONDS);
		// Then ask the question
		return generateStubs.thenCompose(written -> askRetrying(uri,
				requestContent, ask, RETRIES));
	}

	/**
	 * Asks {@code ask} (up to {@code numRetries} times, in case content like
	 * stubs files is modified), so long as the document text remains
	 * {@code requestContent}
	 */
	private <T> CompletableFuture<T> askRetrying(final String uri,
		final String requestContent, final Supplier<CompletableFuture<T>> ask,
		final int numRetries)
	{
		if (!requestContent.equals(texts.get(uri))) {
			// Document text changed; cancel this request
			return CompletableFuture.failedFuture(new ResponseErrorException(
				new ResponseError(ResponseErrorCode.ContentModified,
					"Script changed before the server was asked", null)));
		}
		return ask.get().handle((answer, error) -> {
			if (error == null) {
				// Answered.
				return CompletableFuture.completedFuture(answer);
			}
			if (numRetries > 0 && contentModified(error)) {
				// Invalidated as it was made: ask again, after a while.
				return CompletableFuture.runAsync(() -> {}, CompletableFuture
					.delayedExecutor(RETRY_DELAY, TimeUnit.MILLISECONDS)) //
					.thenCompose(waited -> askRetrying(uri, requestContent, ask,
						numRetries - 1));
			}
			// Another error, or out of retries: give up.
			return CompletableFuture.<T> failedFuture(error);
		}).thenCompose(next -> next);
	}

	/** Whether the server reported the content modified as it answered. */
	private static boolean contentModified(final Throwable error) {
		final Throwable cause = cause(error);
		return cause instanceof ResponseErrorException &&
			((ResponseErrorException) cause).getResponseError()
				.getCode() == ResponseErrorCode.ContentModified.getValue();
	}

	/** The error itself, unwrapped from any futures' exceptions. */
	private static Throwable cause(Throwable error) {
		while ((error instanceof CompletionException ||
			error instanceof ExecutionException) && error.getCause() != null)
		{
			error = error.getCause();
		}
		return error;
	}

	/**
	 * The server's completions first; then those made here, whose names it has
	 * not completed. Each keeps its own order.
	 */
	static CompletionList merge(final CompletionList theirs,
		final CompletionList own)
	{
		final List<CompletionItem> out = new ArrayList<>();
		final Set<String> names = new HashSet<>();
		if (theirs != null && theirs.getItems() != null) {
			for (final CompletionItem item : theirs.getItems()) {
				names.add(name(item));
				out.add(item);
			}
		}
		int i = 0;
		for (final CompletionItem item : own.getItems()) {
			if (names.contains(name(item))) continue;
			// NB: After the server's.
			item.setSortText(String.format("~%06d", i++));
			out.add(item);
		}
		return new CompletionList(theirs != null && theirs.isIncomplete(), out);
	}

	/** What a completion completes: its label, without any parameters. */
	private static String name(final CompletionItem item) {
		final String label = item.getLabel();
		final int paren = label.indexOf('(');
		return (paren < 0 ? label : label.substring(0, paren)).trim();
	}

	private static CompletionList list(
		final Either<List<CompletionItem>, CompletionList> answer)
	{
		if (answer == null) return null;
		return answer.isRight() ? answer.getRight() : new CompletionList(answer
			.getLeft());
	}

	/**
	 * Java classes and packages, as an import statement or a class's simple
	 * name is typed: classes not imported yet import themselves as they are
	 * accepted.
	 */
	private static List<CompletionItem> classNames(final String typed,
		final String code)
	{
		final List<CompletionItem> items = new ArrayList<>();
		if (!ClassIndex.isCacheReady()) return items; // NB: Don't block.

		final Matcher m1 = fromImport.matcher(typed);
		if (m1.find()) {
			ClassIndex.findClassNamesContaining(m1.group(3)).map(
				JythonImports::importStatement).forEach(s -> items.add(item(s,
					CompletionItemKind.Module, null)));
			return items;
		}
		final Matcher m1f = fastImport.matcher(typed);
		if (m1f.find()) {
			ClassIndex.findClassNamesForPackage(m1f.group(2)).map(
				JythonImports::importStatement).forEach(s -> items.add(item(s,
					CompletionItemKind.Module, null)));
			return items;
		}
		final Matcher m2 = importStatement.matcher(typed);
		if (m2.find()) {
			final String packageName = m2.group(3);
			String className = m2.group(4);
			final String[] bycomma = className.split(",");
			String precomma = "";
			if (bycomma.length > 1) {
				className = bycomma[bycomma.length - 1].trim();
				for (int i = 0; i < bycomma.length - 1; ++i)
					precomma += bycomma[0] + ", ";
			}
			final Stream<String> stream;
			if (className.length() > 0) stream = ClassIndex.findClassNamesStartingWith(
				null == packageName ? className : packageName + "." + className);
			else stream = ClassIndex.findClassNamesForPackage(packageName);
			final String pre = m2.group(1) + precomma;
			stream.map(s -> s.substring(Math.max(0, s.lastIndexOf('.') + 1))).forEach(
				s -> items.add(item(pre + s, CompletionItemKind.Module, null)));
			return items;
		}
		final Matcher m3 = simpleClassName.matcher(typed);
		if (m3.find()) {
			final String pre = m3.group(1);
			final List<String> classNames = ClassIndex
				.findSimpleClassNamesStartingWith(m3.group(2));
			// Closest matches first: shortest simple name, then alphabetical.
			classNames.sort(Comparator.comparingInt((String cn) -> cn.length() - cn
				.lastIndexOf('.')).thenComparing(Comparator.naturalOrder()));
			for (final String className : classNames) {
				final String simpleName = className.substring(className.lastIndexOf(
					'.') + 1);
				final String importStmt = JythonImports.importStatement(className);
				// Side effect on accept: insert the import near the top of the file.
				final TextEdit edit = JythonImports.autoImportEdit(code, className,
					importStmt);
				final CompletionItem c = item(pre + simpleName, CompletionItemKind.Class,
					importStmt);
				if (edit != null) c.setAdditionalTextEdits(Collections.singletonList(
					edit));
				items.add(c);
			}
		}
		return items;
	}

	/** A completion of the given text. */
	private static CompletionItem item(final String text,
		final CompletionItemKind kind, final String detail)
	{
		final CompletionItem item = new CompletionItem(text);
		item.setKind(kind);
		item.setInsertText(text);
		item.setDetail(detail);
		return item;
	}

	/**
	 * The portion of the current line to replace: a maximal suffix of letters,
	 * digits, {@code '.'}, {@code '_'} and spaces (spaces let "from x import Y"
	 * complete as a unit), excluding leading spaces.
	 */
	static String alreadyEnteredText(final String lastLine) {
		int start = lastLine.length();
		while (start > 0) {
			final char c = lastLine.charAt(start - 1);
			if (Character.isLetterOrDigit(c) || c == '.' || c == '_' || c == ' ') //
				start--;
			else break;
		}
		// Leading whitespace is not part of what the user is completing.
		while (start < lastLine.length() && lastLine.charAt(start) == ' ') start++;
		return lastLine.substring(start);
	}
}
