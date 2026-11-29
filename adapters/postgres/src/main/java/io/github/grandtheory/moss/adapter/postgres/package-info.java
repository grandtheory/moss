/**
 * PostgreSQL adapter: principals, workspaces, agents, sessions and audit.
 *
 * <p>PostgreSQL is the management-plane authority. Session bytes stay on the
 * filesystem adapter; they are not stored here.
 */
package io.github.grandtheory.moss.adapter.postgres;
