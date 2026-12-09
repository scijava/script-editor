/*-
 * #%L
 * Language Server Protocol bridge for SciJava code intelligence.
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

package org.scijava.lsp;

import java.io.File;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import javax.script.Bindings;
import javax.script.ScriptContext;

import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionList;
import org.eclipse.lsp4j.CompletionParams;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DidChangeTextDocumentParams;
import org.eclipse.lsp4j.DidCloseTextDocumentParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.HoverParams;
import org.eclipse.lsp4j.InitializeParams;
import org.eclipse.lsp4j.InitializeResult;
import org.eclipse.lsp4j.InitializedParams;
import org.eclipse.lsp4j.InsertReplaceEdit;
import org.eclipse.lsp4j.MessageActionItem;
import org.eclipse.lsp4j.MessageParams;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.SignatureHelp;
import org.eclipse.lsp4j.ShowMessageRequestParams;
import org.eclipse.lsp4j.SignatureHelpParams;
import org.eclipse.lsp4j.TextDocumentContentChangeEvent;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.LanguageClientAware;
import org.eclipse.lsp4j.services.LanguageServer;
import org.scijava.lsp.ScriptDialect.Variable;
import org.scijava.log.LogService;
import org.scijava.log.Logger;
import org.scijava.script.ScriptLanguage;

/**
 * A {@link LanguageServer} session for a SciJava script.
 *
 * @author Gabriel Selzer
 */
public final class ScriptSession implements AutoCloseable {

	private static final AtomicInteger UNTITLED = new AtomicInteger();

	/** How long to wait for a server to initialize, in milliseconds. */
	private static final long INITIALIZE_TIMEOUT = 10_000;

	/** Where sessions talk to their servers (each in order). */
	private static final ExecutorService TALK = Executors.newCachedThreadPool(
		r -> {
			final Thread t = new Thread(r, "scijava-lsp-session");
			t.setDaemon(true);
			return t;
		});

	private final Function<Environment, LanguageServer> launch;
	private final Function<String, ScriptDocument> transform;
	/** Whether typed into a live interpreter, whose variables may change. */
	private final boolean live;
	private final String untitled;
	private volatile Supplier<File> file = () -> null;
	private final Logger log;
	private volatile Consumer<List<Diagnostic>> diagnosticsListener;

	/**
	 * Guards the {@link #status}. Held as changes are reported, so that
	 * listeners hear each change in order.
	 */
	private final Object statusLock = new Object();
	private volatile Consumer<ConnectionStatus> statusListener;
	private ConnectionStatus status = ConnectionStatus.DISCONNECTED;

	/** The server, once all it was told or asked so far is sent. */
	private CompletableFuture<Optional<LanguageServer>> server =
		CompletableFuture.completedFuture(Optional.empty());
	/** Where the script runs, as the server is launched for. */
	private Optional<Environment> environment = Optional.empty();
	/** How many servers were moved to: which one is meant, as of now. */
	private int generation;
	/** The server whose messages are heard (set as it is launched). */
	private volatile LanguageServer current;
	/** Whether closed: then, servers are told nothing more. */
	private boolean closed;
	/** The server that made the last completions (see {@link #resolve}). */
	private int completedBy;

	private String uri;
	private String text;
	/** The text, as the server sees it. */
	private ScriptDocument doc;
	private int version;

	/**
	 * Starts a session about a script of the given language: its servers are
	 * of the LSP language its dialect says, from the highest-priority plugin
	 * serving it (see {@link LanguageServerService#launch}), and see the script
	 * as plain code of that language. If the language has no dialect, or no
	 * plugin serves it, the session completes nothing.
	 *
	 * @param servers Where the dialect and servers come from.
	 * @param language The script's language.
	 */
	public ScriptSession(final LanguageServerService servers,
		final ScriptLanguage language)
	{
		this(servers, language, Optional.empty());
	}

	/**
	 * As {@link #ScriptSession(LanguageServerService, ScriptLanguage)}, for
	 * code typed into a running interpreter: its state reaches the servers via
	 * their {@link Environment#live()}. If the language has no dialect, or no
	 * plugin serves it, the interpreter's variables are completed.
	 *
	 * @param servers Where the dialect and servers come from.
	 * @param language The interpreter's language.
	 * @param live The interpreter's state: its own context, whose bindings
	 *          change as code runs in it. They are read anew each time the
	 *          code is sent, so later variables are declared too.
	 */
	public ScriptSession(final LanguageServerService servers,
		final ScriptLanguage language, final ScriptContext live)
	{
		this(servers, language, Optional.of(live));
	}

	private ScriptSession(final LanguageServerService servers,
		final ScriptLanguage language, final Optional<ScriptContext> live)
	{
		this.launch = launcher(servers, language, live);
		this.transform = transformer(servers, language, live);
		this.live = live.isPresent();
		untitled = "untitled:/script-" + UNTITLED.incrementAndGet();
		log = servers.context().getService(LogService.class);
	}

	/**
	 * Sets a supplier of the script's file, asked each time the script is
	 * updated, e.g. so that Save As is followed.
	 */
	public void setFile(final Supplier<File> file) {
		this.file = file == null ? () -> null : file;
	}

	/**
	 * Sets who to tell about the problems in the script, each time the server
	 * reports them (on the server's thread): those of the text last sent, with
	 * positions in the script.
	 */
	public void setDiagnosticsListener(
		final Consumer<List<Diagnostic>> listener)
	{
		diagnosticsListener = listener;
	}

	/**
	 * Sets who to tell how the session is connected to its server: at once, then
	 * each time that changes.
	 * <p>
	 * The listener is called on the session's or the server's thread, while the
	 * status is locked so that changes are heard in order: it should return
	 * quickly (e.g. passing the status on to a UI thread).
	 * </p>
	 */
	public void setStatusListener(final Consumer<ConnectionStatus> listener) {
		synchronized (statusLock) {
			statusListener = listener;
			tellStatus();
		}
	}

	/** How the session is connected to its server, as of now. */
	public ConnectionStatus status() {
		synchronized (statusLock) {
			return status;
		}
	}

	/**
	 * Tells the server the script's text: opening it, the first time (or under
	 * a new name, or on a new server); otherwise, if it changed, sending it as
	 * the new version. First, if where the script runs changed (which it may,
	 * even if its text did not), moves to a server of where it runs now.
	 */
	public synchronized void update(final String newText) {
		final String current = currentUri();
		if (uri != null && !uri.equals(current)) closeDocument();
		if (uri == null) {
			uri = current;
			version = 1;
			text = newText;
			doc = transform.apply(text);
			follow();
			open();
		}
		else {
			final String sent = doc.text();
			final boolean edited = !newText.equals(text);
			// NB: The code may change without the text changing, as a live
			// interpreter's variables do.
			if (edited || live) {
				text = newText;
				doc = transform.apply(text);
			}
			if (edited || !doc.text().equals(sent)) {
				version++;
				if (follow()) open();
				else {
					final VersionedTextDocumentIdentifier id =
						new VersionedTextDocumentIdentifier(uri, version);
					final String code = doc.text();
					tell(s -> s.getTextDocumentService().didChange(
						new DidChangeTextDocumentParams(id, Collections.singletonList(
							new TextDocumentContentChangeEvent(code)))));
				}
			}
			// NB: Where it runs may change without its text changing, e.g. once
			// its environment is built.
			else if (follow()) open();
		}
	}

	// -- Requests: about the given text (sent first, if new), at an offset --

	/** Completions at an offset: all servers', once all have answered. */
	public synchronized CompletableFuture<CompletionList> completion(
		final String script, final int offset)
	{
		update(script);
		final ScriptDocument d = doc;
		final CompletionParams params = new CompletionParams(identifier(),
			position(offset));
		completedBy = generation;
		return ask(s -> s.getTextDocumentService().completion(params))
			.thenApply(
			answer -> answer == null ? new CompletionList() : back(d, answer
				.isRight() ? answer.getRight() : new CompletionList(false, answer
					.getLeft())));
	}

	/**
	 * A completion, with what it takes long to know (e.g. documentation); or
	 * null, if the server that made it is gone (e.g. as where the script runs
	 * changed since).
	 */
	public synchronized CompletableFuture<CompletionItem> resolve(
		final CompletionItem item)
	{
		return ask(completedBy, s -> s.getTextDocumentService()
			.resolveCompletionItem(item));
	}

	/** The signatures of the call around an offset (null if none). */
	public synchronized CompletableFuture<SignatureHelp> signatureHelp(
		final String script, final int offset)
	{
		update(script);
		final SignatureHelpParams params = new SignatureHelpParams(identifier(),
			position(offset));
		return ask(s -> s.getTextDocumentService().signatureHelp(
			params));
	}

	/** What is known about the code at an offset (null if nothing). */
	public synchronized CompletableFuture<Hover> hover(final String script,
		final int offset)
	{
		update(script);
		final ScriptDocument d = doc;
		final HoverParams params = new HoverParams(identifier(), position(
			offset));
		return ask(s -> s.getTextDocumentService().hover(params))
			.thenApply(h -> {
			if (h == null || h.getRange() == null) return h;
			final Hover out = new Hover();
			out.setContents(h.getContents());
			out.setRange(d.toOriginal(h.getRange()));
			return out;
		});
	}

	/**
	 * Closes the server's copy of the script, and shuts the server down
	 * (waiting a while for all it was told to be sent). A closed session tells
	 * servers nothing more, and answers nothing.
	 */
	@Override
	public void close() {
		final CompletableFuture<Optional<LanguageServer>> done;
		synchronized (this) {
			if (closed) return;
			closeDocument();
			closed = true;
			server = server.thenApplyAsync(s -> {
				s.ifPresent(this::stop);
				stopped();
				return Optional.empty();
			}, TALK);
			done = server;
		}
		try {
			done.get(INITIALIZE_TIMEOUT, TimeUnit.MILLISECONDS);
		}
		catch (final Exception exc) {
			final Logger l = log;
			if (l != null) l.debug("Language server shutdown failed", exc);
		}
	}

	// -- Helper methods --

	/**
	 * Gets servers for scripts of a language: of the LSP language its dialect
	 * says, if any; otherwise, of plain text (see
	 * {@link ScriptDocument#of(String)}). The service gives its fallback if no
	 * plugin serves the language (see {@link LanguageServerService#launch}).
	 */
	private static Function<Environment, LanguageServer> launcher(
		final LanguageServerService servers, final ScriptLanguage language,
		final Optional<ScriptContext> live)
	{
		String output;
		try {
			output = servers.dialect(language).outputLanguage();
		}
		catch (final IllegalArgumentException exc) {
			// NB: The language has no dialect.
			output = ScriptDocument.of("").language();
		}
		final String outputLanguage = output;
		return env -> servers.launch(outputLanguage, live.map(env::withLive)
			.orElse(env));
	}

	/**
	 * Makes scripts of a language plain code of the LSP language its dialect
	 * says, if served (declaring a live interpreter's variables too, as of each
	 * transformation); otherwise, shows them as they are.
	 */
	private static Function<String, ScriptDocument> transformer(
		final LanguageServerService servers, final ScriptLanguage language,
		final Optional<ScriptContext> live)
	{
		try {
			final ScriptDialect dialect = servers.dialect(language);
			if (servers.supports(dialect.outputLanguage())) {
				final ScriptProcessing processing = new ScriptProcessing(
					servers::context);
				return text -> document(processing, text, dialect, live.map(
					ScriptSession::variables).orElse(Collections.emptyMap()));
			}
		}
		catch (final IllegalArgumentException exc) {
			// NB: The language has no dialect.
		}
		return ScriptDocument::of;
	}

	/**
	 * A script as plain code of the LSP language of the given dialect: its
	 * parameters declared, and the lines SciJava removes before it runs
	 * blanked, as SciJava's own script processors find them.
	 *
	 * @param variables Others to declare too (e.g. a live interpreter's),
	 *          which its parameters of the same names win over.
	 */
	private static ScriptDocument document(final ScriptProcessing processing,
		final String script, final ScriptDialect dialect,
		final Map<String, ScriptDialect.Variable> variables)
	{
		final ScriptProcessing.Processed p = processing.of(script);
		final Map<String, ScriptDialect.Variable> all = new LinkedHashMap<>(
			variables);
		// NB: Parameters win, declared last.
		all.keySet().removeAll(p.parameters.keySet());
		p.parameters.forEach((name, type) -> all.put(name, ScriptDialect.Variable
			.ofType(type)));
		return ScriptDocument.of(script, all, p.removedLines, dialect);
	}

	/**
	 * A live interpreter's variables (its bindings), by name: their values,
	 * with the most specific public types of them, by which code can refer to
	 * them.
	 */
	private static Map<String, Variable> variables(final ScriptContext live) {
		final Map<String, Variable> vars = new LinkedHashMap<>();
		final Bindings bindings = live.getBindings(ScriptContext.ENGINE_SCOPE);
		if (bindings == null) return vars;
		for (final Map.Entry<String, Object> entry : bindings.entrySet()) {
			final String name = entry.getKey();
			if (!isIdentifier(name) || name.startsWith("__")) continue;
			final Object value = entry.getValue();
			vars.put(name, Variable.ofValue(value, value == null ? Object.class
				: publicType(value.getClass())));
		}
		return vars;
	}

	private static boolean isIdentifier(final String name) {
		if (name == null || name.isEmpty() || !Character.isJavaIdentifierStart(
			name.charAt(0))) return false;
		for (int i = 1; i < name.length(); i++) {
			if (!Character.isJavaIdentifierPart(name.charAt(i))) return false;
		}
		return true;
	}

	/** The most specific public class or interface of {@code c}. */
	private static Class<?> publicType(final Class<?> c) {
		for (Class<?> t = c; t != null; t = t.getSuperclass()) {
			if (isAccessible(t)) return t;
		}
		for (final Class<?> i : c.getInterfaces()) {
			if (isAccessible(i)) return i;
		}
		return Object.class;
	}

	private static boolean isAccessible(final Class<?> c) {
		for (Class<?> t = c; t != null; t = t.getEnclosingClass()) {
			if (!Modifier.isPublic(t.getModifiers())) return false;
		}
		return !c.isAnonymousClass() && !c.isLocalClass();
	}

	/**
	 * Moves to a server of where the script runs now, if that changed (or if
	 * there is none yet), unless closed: shutting down the server moved away
	 * from, after all it was told and asked so far.
	 *
	 * @return Whether it moved: if so, the new server knows nothing yet (e.g.
	 *         of the open document).
	 */
	private boolean follow() {
		final Environment env = doc.environment(file.get());
		if (closed || environment.equals(Optional.of(env))) return false;
		environment = Optional.of(env);
		generation++;
		server = server.thenApplyAsync(old -> {
			old.ifPresent(this::stop);
			starting();
			try {
				return Optional.of(start(env));
			}
			catch (final RuntimeException | LinkageError exc) {
				final Logger l = log;
				if (l != null) l.warn("Could not start a language server", exc);
				started(exc);
				return Optional.empty();
			}
		}, TALK);
		return true;
	}

	/** Tells the server something, after all it was told so far. */
	private void tell(final Consumer<LanguageServer> message) {
		if (closed) return;
		server = server.thenApplyAsync(s -> {
			try {
				s.ifPresent(message);
			}
			catch (final RuntimeException | LinkageError exc) {
				final Logger l = log;
				if (l != null) l.debug("Language server failed", exc);
			}
			return s;
		}, TALK);
	}

	/**
	 * Asks the server something, after all it was told so far. The answer is
	 * null if there is no server (e.g. once closed).
	 */
	private <T> CompletableFuture<T> ask(
		final Function<LanguageServer, CompletableFuture<T>> question)
	{
		return ask(generation, question);
	}

	/**
	 * Asks the server moved to {@code of}-th something, if it is still the one
	 * meant: e.g. about something it made. Otherwise, the answer is null.
	 */
	private <T> CompletableFuture<T> ask(final int of,
		final Function<LanguageServer, CompletableFuture<T>> question)
	{
		if (closed || of != generation) {
			return CompletableFuture.completedFuture(null);
		}
		final CompletableFuture<T> answer = new CompletableFuture<>();
		server = server.thenApplyAsync(s -> {
			try {
				final CompletableFuture<T> a = s.isPresent() ? question.apply(s.get())
					: null;
				if (a == null) answer.complete(null);
				else a.whenComplete((r, exc) -> {
					if (exc != null) answer.completeExceptionally(exc);
					else answer.complete(r);
				});
			}
			catch (final RuntimeException | LinkageError exc) {
				answer.completeExceptionally(exc);
			}
			return s;
		}, TALK);
		return answer;
	}

	/**
	 * Launches a server of an environment, becomes its client, and initializes
	 * it: as LSP says, it awaits the server's answer before telling it anything
	 * else. (Servers in process answer at once.)
	 */
	private LanguageServer start(final Environment env) {
		final LanguageServer s = launch.apply(env);
		current = s;
		if (s instanceof LanguageClientAware) {
			((LanguageClientAware) s).connect(new Client(s));
		}
		Throwable failure = null;
		try {
			final CompletableFuture<InitializeResult> init = s.initialize(
				new InitializeParams());
			if (init != null) init.get(INITIALIZE_TIMEOUT, TimeUnit.MILLISECONDS);
		}
		catch (final ExecutionException exc) {
			failure = exc.getCause() == null ? exc : exc.getCause();
		}
		catch (final Exception exc) {
			failure = exc;
		}
		s.initialized(new InitializedParams());
		// NB: The server is used even if it failed to initialize in time.
		started(failure);
		return s;
	}

	// -- Server status --

	/**
	 * Notes that a new server is starting (once the one moved away from is
	 * stopped).
	 */
	private void starting() {
		synchronized (statusLock) {
			status = ConnectionStatus.INITIALIZING;
			tellStatus();
		}
	}

	/**
	 * Notes that the server started: initialized, if {@code failure} is null;
	 * otherwise failed to start or initialize (in time).
	 */
	private void started(final Throwable failure) {
		synchronized (statusLock) {
			status = failure == null ? ConnectionStatus.CONNECTED : ConnectionStatus
				.failed(failure);
			tellStatus();
		}
	}

	/** Notes that the server stopped, as the session closed. */
	private void stopped() {
		synchronized (statusLock) {
			status = ConnectionStatus.DISCONNECTED;
			tellStatus();
		}
	}

	/**
	 * Tells the status listener, if any, the status as of now. NB: Called with
	 * {@link #statusLock} held, so that it hears each change in order.
	 */
	private void tellStatus() {
		final Consumer<ConnectionStatus> listener = statusListener;
		if (listener == null) return;
		try {
			listener.accept(status);
		}
		catch (final RuntimeException exc) {
			final Logger l = log;
			if (l != null) l.debug("Session listener failed", exc);
		}
	}

	/** Shuts a server down. */
	private void stop(final LanguageServer s) {
		try {
			final CompletableFuture<Object> done = s.shutdown();
			if (done != null) done.thenRun(s::exit);
		}
		catch (final RuntimeException | LinkageError exc) {
			final Logger l = log;
			if (l != null) l.debug("Language server shutdown failed", exc);
		}
	}

	/** Opens the server's copy of the script. */
	private void open() {
		final TextDocumentItem item = new TextDocumentItem(uri, doc.language(),
			version, doc.text());
		tell(s -> s.getTextDocumentService().didOpen(
			new DidOpenTextDocumentParams(item)));
	}

	/** Closes the server's copy of the script, if open. */
	private void closeDocument() {
		if (uri == null) return;
		final TextDocumentIdentifier id = new TextDocumentIdentifier(uri);
		tell(s -> s.getTextDocumentService().didClose(
			new DidCloseTextDocumentParams(id)));
		uri = null;
		text = null;
		doc = null;
	}

	/** Where an offset into the script is, in what the server sees. */
	private Position position(final int offset) {
		return Positions.position(doc.text(), doc.toTransformed(offset));
	}

	private TextDocumentIdentifier identifier() {
		return new TextDocumentIdentifier(uri);
	}

	private String currentUri() {
		final File f = file.get();
		return f == null ? untitled : f.getAbsoluteFile().toURI().toString();
	}

	/**
	 * Maps completions' edits back, leaving out those in the added lines, and
	 * those of names only the added lines bind.
	 */
	private static CompletionList back(final ScriptDocument doc,
		final CompletionList list)
	{
		final List<CompletionItem> items = new ArrayList<>();
		for (final CompletionItem item : list.getItems()) {
			if (doc.hiddenNames().contains(leadingName(item.getLabel()))) {
				continue;
			}
			if (item.getTextEdit() != null) {
				if (item.getTextEdit().isLeft()) {
					final TextEdit e = item.getTextEdit().getLeft();
					final Range r = doc.toOriginal(e.getRange());
					if (r == null) continue;
					item.setTextEdit(Either.forLeft(new TextEdit(r, e.getNewText())));
				}
				else {
					final InsertReplaceEdit e = item.getTextEdit().getRight();
					final Range insert = doc.toOriginal(e.getInsert());
					final Range replace = doc.toOriginal(e.getReplace());
					if (insert == null || replace == null) continue;
					item.setTextEdit(Either.forRight(new InsertReplaceEdit(e
						.getNewText(), insert, replace)));
				}
			}
			if (item.getAdditionalTextEdits() != null) {
				final List<TextEdit> edits = new ArrayList<>();
				for (final TextEdit e : item.getAdditionalTextEdits()) {
					Range r = doc.toOriginal(e.getRange());
					// HACK: An insertion at the very start, before the header, goes
					// at the start of the script, as it would without a header (e.g.
					// an import, where the script has none, as Jython's server puts
					// it). Only there: nowhere else in the header maps to the script.
					// TODO: In SciJava scripts, imports conventionally come after a
					// SciJava script parameter block. Ideally, we'd instead map
					// imports to that conventional position.
					if (r == null && atStart(e.getRange())) r = new Range(new Position(
						0, 0), new Position(0, 0));
					if (r != null) edits.add(new TextEdit(r, e.getNewText()));
				}
				item.setAdditionalTextEdits(edits);
			}
			items.add(item);
		}
		return new CompletionList(list.isIncomplete(), items);
	}

	/** Whether the range is empty, at the very start of the text. */
	private static boolean atStart(final Range r) {
		final Position start = new Position(0, 0);
		return start.equals(r.getStart()) && start.equals(r.getEnd());
	}

	/**
	 * The name a completion's label starts with, e.g. {@code java} for
	 * {@code java.lang} and {@code max} for {@code max(a, b)}.
	 */
	private static String leadingName(final String label) {
		int end = 0;
		while (end < label.length() && (Character.isLetterOrDigit(label.charAt(
			end)) || label.charAt(end) == '_')) end++;
		return label.substring(0, end);
	}

	/** Maps problems back, leaving out those in the added lines. */
	private static List<Diagnostic> back(final ScriptDocument doc,
		final List<Diagnostic> diagnostics)
	{
		final List<Diagnostic> out = new ArrayList<>();
		for (final Diagnostic d : diagnostics) {
			final Range r = doc.toOriginal(d.getRange());
			if (r == null) continue;
			d.setRange(r);
			out.add(d);
		}
		return out;
	}

	/** Hears the problems the current server finds, on its thread. */
	private void heard(final PublishDiagnosticsParams p) {
		final List<Diagnostic> found;
		synchronized (this) {
			if (!p.getUri().equals(uri)) return;
			// NB: Those of an earlier version are out of date.
			if (p.getVersion() != null && p.getVersion() < version) return;
			found = p.getDiagnostics() == null ? Collections.emptyList() : back(
				doc, p.getDiagnostics());
		}
		final Consumer<List<Diagnostic>> listener = diagnosticsListener;
		if (listener != null) listener.accept(found);
	}

	// -- Helper classes --

	/** Receives a server's messages. */
	private final class Client implements LanguageClient {

		/** The server whose messages these are. */
		private final LanguageServer source;

		private Client(final LanguageServer source) {
			this.source = source;
		}

		@Override
		public void publishDiagnostics(final PublishDiagnosticsParams p) {
			// NB: Those of a server moved away from are out of date.
			if (source == current) heard(p);
		}

		@Override
		public void telemetryEvent(final Object object) {}

		@Override
		public void showMessage(final MessageParams m) {
			logMessage(m);
		}

		@Override
		public CompletableFuture<MessageActionItem> showMessageRequest(
			final ShowMessageRequestParams r)
		{
			return CompletableFuture.completedFuture(null);
		}

		@Override
		public void logMessage(final MessageParams m) {
			final Logger l = log;
			if (l != null) l.debug("Language server: " + m.getMessage());
		}
	}
}
