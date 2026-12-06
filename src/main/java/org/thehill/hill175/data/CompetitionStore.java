package org.thehill.hill175.data;

import org.thehill.hill175.model.Account;
import org.thehill.hill175.model.Category;
import org.thehill.hill175.model.Entry;

import java.util.Collection;
import java.util.Optional;
import java.util.UUID;

public interface CompetitionStore {
    Optional<Account> account(String nicknameKey);

    void saveAccount(Account account);

    Optional<Entry> entry(UUID id);

    Collection<Entry> entries();

    void saveEntry(Entry entry);

    void deleteEntry(UUID id);

    int nextAllocation(Category category);

    void recordConnection(String nicknameKey, String address, String event);

    /** Requests persistence of the current state. Never blocks on disk IO; the write happens in the background. */
    void flush();

    /** Persists the current state and blocks (bounded) until it is on disk. Returns false if it could not be saved in time. */
    default boolean flushNow() {
        flush();
        return true;
    }

    /** Final blocking save used on plugin disable. Later flushes write synchronously. */
    default void close() {
        flushNow();
    }
}
