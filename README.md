[![Build Status](https://github.com/scijava/scripting/actions/workflows/build.yml/badge.svg)](https://github.com/scijava/scripting/actions/workflows/build.yml)

# SciJava Scripting

This repository houses the scripting components of the SciJava platform:
the script language plugins, the script editor, and the code intelligence
layer (completion, hover, signature help, diagnostics) that the editor
builds upon.

These components are used by [ImageJ2](https://imagej.net/software/imagej2)
and [Fiji](https://fiji.sc), among others, and build on the
[SciJava Common](https://github.com/scijava/scijava-common) scripting
framework (`ScriptService`, `ScriptLanguage`, script parameters).

## Modules

### Script languages

Each module is a SciJava `ScriptLanguage` plugin, most of them wrapping a
JSR-223 script engine.

| Module | Language |
|--------|----------|
| [scripting-beanshell](scripting-beanshell) | [BeanShell](https://github.com/beanshell/beanshell) |
| [scripting-clojure](scripting-clojure) | [Clojure](https://clojure.org/) |
| [scripting-groovy](scripting-groovy) | [Groovy](https://groovy-lang.org/) |
| [scripting-java](scripting-java) | Java, compiled on the fly |
| [scripting-javascript](scripting-javascript) | JavaScript |
| [scripting-jruby](scripting-jruby) | Ruby, via [JRuby](https://www.jruby.org/) |
| [scripting-jython](scripting-jython) | Python 2, via [Jython](https://www.jython.org/) |
| [scripting-kotlin](scripting-kotlin) | [Kotlin](https://kotlinlang.org/) |
| [scripting-matlab](scripting-matlab) | [MATLAB](https://www.mathworks.com/products/matlab.html) |
| [scripting-python](scripting-python) | Python 3, via [scyjava](https://github.com/scijava/scyjava) |
| [scripting-renjin](scripting-renjin) | R, via [Renjin](https://www.renjin.org/) |
| [scripting-scala](scripting-scala) | [Scala](https://www.scala-lang.org/) |

### Script editor

| Module | Description |
|--------|-------------|
| [script-editor](script-editor) | Script Editor and Interpreter for SciJava script languages |

### Code intelligence

Code intelligence is provided through the
[Language Server Protocol](https://microsoft.github.io/language-server-protocol/),
using [lsp4j](https://github.com/eclipse-lsp4j/lsp4j).

| Module | Description |
|--------|-------------|
| [scijava-lsp](scijava-lsp) | Language Server Protocol bridge for SciJava code intelligence |
| [scijava-lsp-groovy](scijava-lsp-groovy) | Groovy code intelligence, via Groovy's own compiler |
| [scijava-lsp-jython](scijava-lsp-jython) | Jython code intelligence, via Jython's own parser |
| [scijava-lsp-ty](scijava-lsp-ty) | Python code intelligence, via [ty](https://github.com/astral-sh/ty) |

## Building

```
mvn
```

The root `pom.xml` is only an aggregator: each module extends
[pom-scijava](https://github.com/scijava/pom-scijava) directly, and is
versioned and released independently.

## History

The script language and script editor modules began life in their own
repositories (scijava/scripting-groovy, scijava/script-editor, etc.). Their
histories were merged here with their original commit hashes intact, so
commits from before the merge show each component at its repository root;
use `git log --follow` to trace a file across the move.

The scijava-lsp modules began life in
[scijava/scijava](https://github.com/scijava/scijava), originally named
scijava-code-lsp*. Their history was extracted from there, keeping only
these modules, and so has rewritten commit hashes.

## Support

For support, please visit https://forum.image.sc.
