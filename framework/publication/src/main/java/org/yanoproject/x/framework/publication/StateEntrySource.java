package org.yanoproject.x.framework.publication;

import java.util.function.Consumer;

/**
 * A re-iterable, path-ordered source of entries, such as a trie walk. Writers may iterate it more than once (to
 * count, or to cut parts); every pass must yield the same entries.
 */
@FunctionalInterface
public interface StateEntrySource {
    void forEach(Consumer<? super StateEntry> action);
}
