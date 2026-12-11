/*
 * #%L
 * JSR-223-compliant JRuby scripting language plugin.
 * %%
 * Copyright (C) 2008 - 2026 Board of Regents of the University of
 * Wisconsin-Madison, Broad Institute of MIT and Harvard, and Max Planck
 * Institute of Molecular Cell Biology and Genetics.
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

package org.scijava.plugins.scripting.jruby;

import javax.script.ScriptEngine;

import org.scijava.plugin.Plugin;
import org.scijava.script.AdaptedScriptLanguage;
import org.scijava.script.ScriptLanguage;

/**
 * An adapter of the JRuby interpreter to the SciJava scripting interface.
 * 
 * @author Curtis Rueden
 * @see ScriptEngine
 */
@Plugin(type = ScriptLanguage.class, name = "Ruby")
public class JRubyScriptLanguage extends AdaptedScriptLanguage {

	/** JRuby's system property for how bindings map to Ruby variables. */
	private static final String BEHAVIOR_PROPERTY =
		"org.jruby.embed.localvariable.behavior";

	public JRubyScriptLanguage() {
		super("jruby");
	}

	// -- ScriptEngineFactory methods --

	@Override
	public ScriptEngine getScriptEngine() {
		// Note: SciJava Ruby scripts access their bindings as global variables
		// (e.g. $x). JRuby 9.1 JSR-223 engines did so by default, but
		// 9.4 ones default to "persistent" local variables instead; so unless told
		// otherwise, we keep the global behavior.
		synchronized (System.class) {
			if (System.getProperty(BEHAVIOR_PROPERTY) == null) {
				System.setProperty(BEHAVIOR_PROPERTY, "global");
			}
		}
		return super.getScriptEngine();
	}

}
