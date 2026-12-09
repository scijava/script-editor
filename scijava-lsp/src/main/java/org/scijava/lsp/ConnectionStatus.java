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

import java.util.Objects;
import java.util.Optional;

/**
 * Describes the state of a {@link org.eclipse.lsp4j.services.LanguageServer}
 * managed by a {@link ScriptSession}.
 *
 * @author Gabriel Selzer
 * @see ScriptSession#status()
 * @see ScriptSession#setStatusListener(java.util.function.Consumer)
 */
public final class ConnectionStatus {

	/** General descriptions of connection state. */
	public enum State {

		/** No server currently managed. */
		DISCONNECTED,

		/** A server is launched, and initializing. */
		INITIALIZING,

		/** The server is launched and initialized. */
		CONNECTED,

		/** The server failed to launch. */
		FAILED
	}

	/** No server currently managed. */
	public static final ConnectionStatus DISCONNECTED = new ConnectionStatus(
		State.DISCONNECTED, null);

	/** A server is launched, and initializing. */
	public static final ConnectionStatus INITIALIZING = new ConnectionStatus(
		State.INITIALIZING, null);

	/** The server is launched and initialized. */
	public static final ConnectionStatus CONNECTED = new ConnectionStatus(
		State.CONNECTED, null);

	private final State state;
	private final Throwable failure;

	private ConnectionStatus(final State state, final Throwable failure) {
		this.state = state;
		this.failure = failure;
	}

	/**
	 * The server failed to launch or initialize.
	 *
	 * @param failure Why.
	 */
	public static ConnectionStatus failed(final Throwable failure) {
		return new ConnectionStatus(State.FAILED, Objects.requireNonNull(failure));
	}

	/** The state of the connection. */
	public State state() {
		return state;
	}

	/** Why the server failed. */
	public Optional<Throwable> failure() {
		return Optional.ofNullable(failure);
	}

	@Override
	public boolean equals(final Object o) {
		if (!(o instanceof ConnectionStatus)) return false;
		final ConnectionStatus that = (ConnectionStatus) o;
		return state == that.state && Objects.equals(failure, that.failure);
	}

	@Override
	public int hashCode() {
		return Objects.hash(state, failure);
	}

	@Override
	public String toString() {
		return state + (failure == null ? "" : " (" + failure + ")");
	}
}
