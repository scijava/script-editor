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

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.eclipse.lsp4j.FileChangeType;
import org.eclipse.lsp4j.FileEvent;
import org.scijava.lsp.jvm.ClassIndex;

/**
 * Writes Python type stubs ({@code .pyi}) of Java packages, so that a Python
 * language server knows the Java classes a Jython script uses.
 * <p>
 * For example, for {@code from ij import IJ}, the server finds
 * {@code ij/__init__.pyi}, with {@code IJ}'s methods, their parameters and
 * return types.
 * </p>
 * <p>
 * Stubs are written on demand, asynchronously, per package, recursively (as
 * the given class loader loads them) within a limit. Java types become
 * Python ones when Jython automatically converts them (e.g.
 * {@code String} becomes {@code str}); overloads become
 * {@code typing.overload}s; getters become properties too, as Jython offers
 * them.
 * </p>
 * <p>
 * All servers attached to the same JVM share one instance, obtainable with
 * {@link #instance()}
 * </p>
 * <p>
 * TODO: Consider scyjava's stubs instead (see
 * <a href="https://github.com/scijava/scyjava/pull/86">scyjava.types</a>).
 * </p>
 *
 * @author Gabriel Selzer
 */
class JavaStubs {

	/** How many steps to follow the packages signatures refer to. */
	private static final int DEPTH = 2;

	/** Names Python reserves (and so cannot be members' names in stubs). */
	private static final Set<String> KEYWORDS = new HashSet<>(Arrays.asList(
		"False", "None", "True", "and", "as", "assert", "async", "await", "break",
		"class", "continue", "def", "del", "elif", "else", "except", "finally",
		"for", "from", "global", "if", "import", "in", "is", "lambda", "nonlocal",
		"not", "or", "pass", "raise", "return", "try", "while", "with", "yield"));

	private final File dir;
	private final ClassLoader loader;

	/**
	 * Links each java package to the task writing out its stubs.
	 */
	private final Map<String, CompletableFuture<Void>> done =
		new ConcurrentHashMap<>();

	/** Told of the files written. */
	private final List<Consumer<List<FileEvent>>> listeners =
		new CopyOnWriteArrayList<>();

	private final ExecutorService writer = Executors.newSingleThreadExecutor(
		r -> {
			final Thread t = new Thread(r, "Jython-stubs");
			t.setDaemon(true);
			return t;
		});

	/**
	 * @param dir Where to write the stubs.
	 * @param loader Loads the classes.
	 */
	private JavaStubs(final File dir, final ClassLoader loader) {
		this.dir = dir;
		this.loader = loader;
	}

	/**
	 * Gets the stubs all servers share, as written to one directory: the
	 * {@code scijava.jython.stubs} property, or else
	 * {@code ~/.cache/scijava/jython-stubs}.
	 */
	static JavaStubs instance() {
		return Holder.INSTANCE;
	}

	/** Creates the shared stubs on first use. */
	private static final class Holder {

		private static final JavaStubs INSTANCE = new JavaStubs(dir(), Thread
			.currentThread().getContextClassLoader());

		private static File dir() {
			final String dir = System.getProperty("scijava.jython.stubs");
			return dir != null ? new File(dir) : new File(System.getProperty(
				"user.home"), ".cache" + File.separator + "scijava" + File.separator +
					"jython-stubs");
		}
	}

	/** Where the stubs are written: a Python search path. */
	public File dir() {
		return dir;
	}

	/**
	 * Tells {@code listener} of the files written from now on, e.g. so that a
	 * server reads them anew (as written in the background, after it may have
	 * looked for them).
	 */
	public void listen(final Consumer<List<FileEvent>> listener) {
		listeners.add(listener);
	}

	/**
	 * Stops telling {@code listener} of the files written, once those being
	 * written are.
	 */
	public void unlisten(final Consumer<List<FileEvent>> listener) {
		// NB: Not at once: a server may have looked for the stubs being written
		// (e.g. a script's, closed as soon as it was asked about).
		writer.execute(() -> listeners.remove(listener));
	}

	/**
	 * Schedules stub writing for the given packages not written yet, and then
	 * for the packages they refer to. Returns at once.
	 *
	 * @param packages The packages to write stubs for.
	 * @return Completed once the given packages' stubs are written (or have
	 *         failed to be), including those another call is already writing;
	 *         the packages they refer to may still be in progress.
	 */
	CompletableFuture<Void> ensure(final Collection<String> packages) {
		return CompletableFuture.allOf(packages.stream() //
			.map(p -> ensure(p, 0)) //
			.toArray(CompletableFuture[]::new));
	}

	/**
	 * Schedules the writing of stubs for any packages not seen before,
	 * returning a {@link CompletableFuture} that finishes when the stub has:
	 * <ul>
	 * <li>been written and listeners notified</li>
	 * <li>been skipped (e.g. when already written)</li>
	 * <li>failed to be written</li>
	 * </ul>
	 * <p>
	 * This package almost certainly contains references to other java
	 * packages. (parameter types, return types, superclasses, etc.)
	 * Because we want that information as well, this method will recursively
	 * enqueue referenced packages, up to depth {@link #DEPTH}, as new
	 * asynchronous tasks (so they are written breadth-first).
	 * </p>
	 * <p>
	 * Note that the returned {@link CompletableFuture} does <b>not</b>
	 * wait upon referenced packages. This could be implemented later,
	 * but there are a few pitfalls (such as cyclic package references).
	 * </p>
	 *
	 * @return Completed once the package's stub has been written or has
	 *         failed.
	 */
	private CompletableFuture<Void> ensure(final String pkg, final int depth) {
		return done.computeIfAbsent(pkg, p -> CompletableFuture.runAsync(() -> {
			final Set<String> refs = new TreeSet<>();
			try {
				write(p, stub(p, refs));
			}
			catch (final IOException | RuntimeException | LinkageError exc) {
				// NB: No stubs for this package, then.
			}
			if (depth < DEPTH) refs.forEach(r -> ensure(r, depth + 1));
		}, writer));
	}

	/**
	 * Gets the Java packages a Jython script imports from, e.g. {@code ij} for
	 * {@code from ij import IJ}, and {@code java.util} for
	 * {@code import java.util}.
	 */
	static Set<String> imports(final String script) {
		final Set<String> packages = new TreeSet<>();
		// NB: Statements on one line are separated by semicolons.
		for (final String line : script.split("[\n;]")) {
			final String l = line.trim();
			String module = null;
			if (l.startsWith("from ")) {
				final int imp = l.indexOf(" import");
				module = imp < 0 ? l.substring(5) : l.substring(5, imp);
			}
			else if (l.startsWith("import ")) {
				module = l.substring(7).split("[ ,]")[0];
			}
			if (module == null) continue;
			module = module.trim();
			if (module.matches("[\\w.]+") && !module.endsWith(".")) {
				packages.add(module);
			}
		}
		return packages;
	}

	// -- Stub writing --

	/**
	 * Writes a package's stub, and its parents' (empty, if missing); then tells
	 * the listeners which files it wrote.
	 */
	private void write(final String pkg, final String stub) throws IOException {
		if (stub == null) return; // NB: Not a Java package.
		final List<FileEvent> events = new ArrayList<>();
		File d = dir;
		for (final String part : pkg.split("\\.")) {
			d = new File(d, part);
			// NB: New directories are told of too: a server may find the files in
			// a new directory only then.
			if (d.mkdirs()) events.add(event(d, FileChangeType.Created));
			final File init = new File(d, "__init__.pyi");
			if (!init.exists()) {
				Files.write(init.toPath(), new byte[0]);
				events.add(event(init, FileChangeType.Created));
			}
		}
		final File init = new File(d, "__init__.pyi");
		final byte[] bytes = stub.getBytes(StandardCharsets.UTF_8);
		// NB: Unchanged files stay as they are, so the server need not reload.
		if (!Arrays.equals(Files.readAllBytes(init.toPath()), bytes)) {
			Files.write(init.toPath(), bytes);
			events.add(event(init, FileChangeType.Changed));
		}
		if (events.isEmpty()) return;
		for (final Consumer<List<FileEvent>> l : listeners) l.accept(events);
	}

	private static FileEvent event(final File file, final FileChangeType type) {
		return new FileEvent(file.toPath().toUri().toString(), type);
	}

	/**
	 * Builds the stub of a package, noting the other packages it refers to;
	 * or returns null if the package has no (public) classes.
	 */
	String stub(final String pkg, final Set<String> refs) {
		final List<Class<?>> classes = new ArrayList<>();
		for (final String name : classNames(pkg)) {
			if (name.indexOf('$') >= 0) continue; // NB: Nested ones, in their outer.
			try {
				final Class<?> c = Class.forName(name, false, loader);
				if (Modifier.isPublic(c.getModifiers()) && !c.isSynthetic()) {
					classes.add(c);
				}
			}
			catch (final ClassNotFoundException | LinkageError exc) {
				// NB: Not loadable here; skip it.
			}
		}
		if (classes.isEmpty()) return null;
		classes.sort(Comparator.comparing(Class::getSimpleName));
		final StringBuilder body = new StringBuilder();
		for (final Class<?> c : classes) {
			try {
				classStub(c, pkg, refs, "", body);
			}
			catch (final LinkageError | SecurityException exc) {
				// NB: Its members refer to classes not loadable here; skip it.
			}
		}
		refs.remove(pkg);
		final StringBuilder sb = new StringBuilder("# Stubs of the Java package " +
			pkg + ", for code completion. Generated; do not edit.\n");
		sb.append("import typing\n");
		for (final String r : refs) sb.append("import ").append(r).append('\n');
		return sb.append(body).toString();
	}

	private void classStub(final Class<?> c, final String pkg,
		final Set<String> refs, final String indent, final StringBuilder sb)
	{
		final List<String> bases = new ArrayList<>();
		final Class<?> sup = c.getSuperclass();
		if (sup != null && sup != Object.class && Modifier.isPublic(sup
			.getModifiers())) bases.add(type(sup, pkg, refs));
		for (final Class<?> i : c.getInterfaces()) {
			if (Modifier.isPublic(i.getModifiers())) bases.add(type(i, pkg, refs));
		}
		if (bases.isEmpty() && c != Object.class) {
			bases.add(type(Object.class, pkg, refs));
		}
		sb.append('\n').append(indent).append("class ").append(c.getSimpleName());
		if (!bases.isEmpty()) sb.append('(').append(String.join(", ", bases))
			.append(')');
		sb.append(":\n");
		final String in = indent + "    ";
		final int length = sb.length();
		final Set<String> names = new HashSet<>();

		// Fields.
		for (final Field f : sorted(c.getDeclaredFields(), Field::getName)) {
			if (!Modifier.isPublic(f.getModifiers()) || f.isSynthetic() || !valid(f
				.getName())) continue;
			names.add(f.getName());
			final String t = type(f.getType(), pkg, refs);
			sb.append(in).append(f.getName()).append(": ").append(Modifier.isStatic(
				f.getModifiers()) ? "typing.ClassVar[" + t + "]" : t).append('\n');
		}

		// Constructors.
		final List<Constructor<?>> ctors = new ArrayList<>();
		for (final Constructor<?> ctor : c.getDeclaredConstructors()) {
			if (Modifier.isPublic(ctor.getModifiers()) && !ctor.isSynthetic()) {
				ctors.add(ctor);
			}
		}
		ctors.sort(Comparator.comparing(JavaStubs::signatureKey));
		for (final Constructor<?> ctor : ctors) {
			if (ctors.size() > 1) sb.append(in).append("@typing.overload\n");
			sb.append(in).append("def __init__(self").append(parameters(ctor, pkg,
				refs)).append(") -> None: ...\n");
		}

		// Methods, by name.
		final Map<String, List<Method>> methods = new LinkedHashMap<>();
		for (final Method m : sorted(c.getDeclaredMethods(), JavaStubs::signatureKey)) {
			if (!Modifier.isPublic(m.getModifiers()) || m.isSynthetic() || m
				.isBridge() || !valid(m.getName())) continue;
			methods.computeIfAbsent(m.getName(), k -> new ArrayList<>()).add(m);
		}
		for (final Map.Entry<String, List<Method>> e : methods.entrySet()) {
			names.add(e.getKey());
			for (final Method m : e.getValue()) {
				final boolean isStatic = Modifier.isStatic(m.getModifiers());
				if (e.getValue().size() > 1) sb.append(in).append(
					"@typing.overload\n");
				if (isStatic) sb.append(in).append("@staticmethod\n");
				sb.append(in).append("def ").append(m.getName()).append('(').append(
					isStatic ? parameters(m, pkg, refs).replaceFirst("^, ", "")
						: "self" + parameters(m, pkg, refs)).append(") -> ").append(
							type(m.getReturnType(), pkg, refs)).append(": ...\n");
			}
		}

		// Jython uses Bean properties. Without a setter, it is read-only; with a
		// setter but no getter, write-only. The getter or setter may be inherited;
		// the property is stubbed where either is declared.
		final Map<String, Method> getters = new LinkedHashMap<>();
		final Map<String, List<Method>> setters = new HashMap<>();
		for (final Method m : sorted(c.getMethods(), JavaStubs::signatureKey)) {
			if (m.isSynthetic() || m.isBridge()) continue;
			final String g = property(m);
			if (g != null) getters.putIfAbsent(g, m);
			final String s = setProperty(m);
			if (s != null) setters.computeIfAbsent(s, k -> new ArrayList<>()).add(m);
		}
		final Set<String> properties = new TreeSet<>(getters.keySet());
		properties.addAll(setters.keySet());
		for (final String property : properties) {
			final Method getter = getters.get(property);
			final List<Method> candidates = setters.getOrDefault(property,
				Collections.emptyList());
			// NB: Jython sets with the setter of the getter's type; with no getter,
			// only with a lone setter.
			final Method setter = getter != null ? candidates.stream().filter(
				s -> s.getParameterTypes()[0] == getter.getReturnType()).findFirst()
				.orElse(null) : candidates.size() == 1 ? candidates.get(0) : null;
			if (getter == null && setter == null) continue;
			if ((getter == null || getter.getDeclaringClass() != c) &&
				(setter == null || setter.getDeclaringClass() != c)) continue;
			if (!names.add(property)) continue;
			if (setter == null) {
				sb.append(in).append("@property\n").append(in).append("def ").append(
					property).append("(self) -> ").append(type(getter.getReturnType(),
						pkg, refs)).append(": ...\n");
			}
			else {
				sb.append(in).append(property).append(": ").append(type(getter != null
					? getter.getReturnType() : setter.getParameterTypes()[0], pkg, refs))
					.append('\n');
			}
		}

		// Nested classes.
		for (final Class<?> nested : sorted(c.getDeclaredClasses(),
			Class::getSimpleName))
		{
			if (Modifier.isPublic(nested.getModifiers()) && !nested.isSynthetic() &&
				valid(nested.getSimpleName()) && names.add(nested.getSimpleName()))
			{
				classStub(nested, pkg, refs, in, sb);
			}
		}
		if (sb.length() == length) sb.append(in).append("...\n");
	}

	/** Renders the parameters, each preceded by ", ". */
	private String parameters(final Executable e, final String pkg,
		final Set<String> refs)
	{
		final StringBuilder sb = new StringBuilder();
		final Set<String> used = new HashSet<>();
		used.add("self");
		final Parameter[] params = e.getParameters();
		for (int i = 0; i < params.length; i++) {
			final Parameter p = params[i];
			String name = p.isNamePresent() ? p.getName() : derivedName(p.getType());
			if (KEYWORDS.contains(name)) name += "_";
			while (!used.add(name)) name += i;
			final Class<?> type = e.isVarArgs() && i == params.length - 1 ? p
				.getType().getComponentType() : p.getType();
			sb.append(", ");
			if (e.isVarArgs() && i == params.length - 1) sb.append('*');
			sb.append(name).append(": ").append(type(type, pkg, refs));
		}
		return sb.toString();
	}

	/** The Python type of a Java one, as written in a stub of {@code pkg}. */
	String type(final Class<?> c, final String pkg, final Set<String> refs) {
		if (c == void.class) return "None";
		if (c == boolean.class || c == Boolean.class) return "bool";
		if (c == int.class || c == long.class || c == short.class ||
			c == byte.class || c == Integer.class || c == Long.class ||
			c == Short.class || c == Byte.class || c == BigInteger.class)
		{
			return "int";
		}
		if (c == float.class || c == double.class || c == Float.class ||
			c == Double.class || c == BigDecimal.class) return "float";
		if (c == char.class || c == Character.class || c == String.class) {
			return "str";
		}
		if (c.isArray()) return "list[" + type(c.getComponentType(), pkg, refs) +
			"]";
		if (!Modifier.isPublic(c.getModifiers()) || c.isAnonymousClass() || c
			.isLocalClass()) return "typing.Any";
		final Class<?> top = topLevel(c);
		final int dot = top.getName().lastIndexOf('.');
		final String topPkg = dot < 0 ? "" : top.getName().substring(0, dot);
		if (topPkg.isEmpty()) return "typing.Any";
		// NB: Nested classes by their path from the top-level class.
		final String path = c.getName().substring(topPkg.length() + 1).replace('$',
			'.');
		if (topPkg.equals(pkg)) return path;
		refs.add(topPkg);
		return topPkg + "." + path;
	}

	// -- Helper methods --

	private static Class<?> topLevel(Class<?> c) {
		while (c.getEnclosingClass() != null) c = c.getEnclosingClass();
		return c;
	}

	/** The property a getter offers (e.g. title for getTitle()), or null. */
	private static String property(final Method m) {
		if (Modifier.isStatic(m.getModifiers()) || m.getParameterCount() != 0 || m
			.getReturnType() == void.class) return null;
		final String name = m.getName();
		String rest = null;
		if (name.startsWith("get") && name.length() > 3) rest = name.substring(3);
		else if (name.startsWith("is") && name.length() > 2 && (m
			.getReturnType() == boolean.class)) rest = name.substring(2);
		return propertyName(rest);
	}

	/** The property a setter sets (e.g. title for setTitle(t)), or null. */
	private static String setProperty(final Method m) {
		if (Modifier.isStatic(m.getModifiers()) || m.getParameterCount() != 1) {
			return null;
		}
		// NB: Whatever it returns (e.g. this, to chain calls).
		final String name = m.getName();
		return name.startsWith("set") && name.length() > 3 ? propertyName(name
			.substring(3)) : null;
	}

	/** A property's name, from its getter's or setter's (e.g. Title), or null. */
	private static String propertyName(final String rest) {
		if (rest == null || !Character.isUpperCase(rest.charAt(0))) return null;
		// NB: As Jython names them (like JavaBeans): getURL() as URL, not uRL.
		final String property = rest.length() > 1 && Character.isUpperCase(rest
			.charAt(1)) ? rest : Character.toLowerCase(rest.charAt(0)) + rest
				.substring(1);
		return valid(property) ? property : null;
	}

	/** A parameter name from its type, e.g. imageProcessor, or values. */
	private static String derivedName(final Class<?> type) {
		if (type.isArray()) return "array";
		final String simple = type.getSimpleName();
		if (simple.isEmpty()) return "arg";
		return Character.toLowerCase(simple.charAt(0)) + simple.substring(1);
	}

	/** Whether a name can be a Python identifier in a stub. */
	private static boolean valid(final String name) {
		return !name.isEmpty() && !KEYWORDS.contains(name) && name.indexOf(
			'$') < 0 && Character.isJavaIdentifierStart(name.charAt(0));
	}

	/** Orders overloads (and members) the same each time. */
	private static String signatureKey(final Executable e) {
		return e.getName() + Arrays.stream(e.getParameterTypes()).map(
			Class::getName).collect(Collectors.joining(",", "(", ")"));
	}

	private static <T> List<T> sorted(final T[] items,
		final Function<T, String> key)
	{
		final List<T> list = new ArrayList<>(Arrays.asList(items));
		list.sort(Comparator.comparing(key));
		return list;
	}

	/** Lists a package's classes from the {@link ClassIndex}. */
	private static List<String> classNames(final String pkg) {
		final String prefix = pkg + ".";
		return ClassIndex.findClassNamesForPackage(pkg).filter(n -> n.startsWith(
			prefix) && n.indexOf('.', prefix.length()) < 0).collect(Collectors
				.toList());
	}
}
