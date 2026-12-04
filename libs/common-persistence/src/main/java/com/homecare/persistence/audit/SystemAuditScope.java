package com.homecare.persistence.audit;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Explicit thread-local audit actor scope for trusted background workers, startup seeding,
 * and internal system workloads where no authenticated user principal exists.
 */
public final class SystemAuditScope {

    private static final ThreadLocal<Deque<Scope>> ACTOR_STACK = new ThreadLocal<>();

    private SystemAuditScope() {
    }

    public static Optional<String> currentActor() {
        Deque<Scope> stack = ACTOR_STACK.get();
        return stack == null || stack.isEmpty() ? Optional.empty() : Optional.of(stack.peek().actor);
    }

    public static Scope open(String actor) {
        if (actor == null || actor.isBlank()) {
            throw new IllegalArgumentException("System audit actor must not be null or blank.");
        }
        String normalized = actor.trim();
        Deque<Scope> stack = ACTOR_STACK.get();
        if (stack == null) {
            stack = new ArrayDeque<>();
            ACTOR_STACK.set(stack);
        }
        Scope scope = new Scope(normalized);
        stack.push(scope);
        return scope;
    }

    public static <T> T runAs(String actor, Supplier<T> action) {
        try (Scope ignored = open(actor)) {
            return action.get();
        }
    }

    public static void runAs(String actor, Runnable action) {
        try (Scope ignored = open(actor)) {
            action.run();
        }
    }

    public static final class Scope implements AutoCloseable {
        private final String actor;
        private boolean closed;

        private Scope(String actor) {
            this.actor = actor;
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            Deque<Scope> stack = ACTOR_STACK.get();
            if (stack == null || stack.peek() != this) {
                throw new IllegalStateException("System audit scopes must close on their owning thread in reverse order.");
            }
            stack.pop();
            closed = true;
            if (stack.isEmpty()) {
                ACTOR_STACK.remove();
            }
        }
    }
}
