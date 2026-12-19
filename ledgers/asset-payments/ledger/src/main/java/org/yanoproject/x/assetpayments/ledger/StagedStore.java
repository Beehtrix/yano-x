package org.yanoproject.x.assetpayments.ledger;

import org.yanoproject.x.assets.contracts.AssetAccounts;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.replay.ReplayWindow;

import org.yanoproject.x.framework.api.appchain.transition.StateMutation;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * A write buffer over a parent store that reads its own writes. A command or observation runs
 * against one of these and is committed to the parent only when it completes, so a rejection or
 * an unexpected failure leaves no partial writes. Writes are kept in key order, so a commit is
 * deterministic.
 */
final class StagedStore implements AssetAccounts.Store {
    private final AssetAccounts.Store parent;
    private final TreeMap<String, Optional<byte[]>> writes = new TreeMap<>();

    StagedStore(AssetAccounts.Store parent) {
        this.parent = parent;
    }

    static AssetAccounts.Store over(AppStateWriter writer) {
        return new AssetAccounts.Store() {
            @Override public Optional<byte[]> get(byte[] key) { return writer.get(key); }
            @Override public void put(byte[] key, byte[] value) { writer.put(key, value); }
            @Override public void delete(byte[] key) { writer.delete(key); }
        };
    }

    /** {@code store} as a replay window's store (ADR-071 D6): reads, puts and deletes pass straight through. */
    static ReplayWindow.Store window(AssetAccounts.Store store) {
        return new ReplayWindow.Store() {
            @Override public Optional<byte[]> get(byte[] key) { return store.get(key); }
            @Override public void put(byte[] key, byte[] value) { store.put(key, value); }
            @Override public void delete(byte[] key) { store.delete(key); }
        };
    }

    /**
     * A failure of the chain's state store itself (a read, a write or a commit), as opposed to an error in the data a
     * transition interprets. It carries the store's own exception, which the handler rethrows, so the block's
     * application fails as a whole and is retried; no handler's input-error catch can mistake it for bad L1 content.
     */
    static final class StoreFailure extends RuntimeException {
        private final RuntimeException original;

        StoreFailure(RuntimeException original) {
            super(original.getMessage(), original, false, false);
            this.original = original;
        }

        RuntimeException original() {
            return original;
        }
    }

    /** {@code store} with every exception it raises wrapped in {@link StoreFailure}. */
    static AssetAccounts.Store guarded(AssetAccounts.Store store) {
        return new AssetAccounts.Store() {
            @Override
            public Optional<byte[]> get(byte[] key) {
                try {
                    return store.get(key);
                } catch (StoreFailure failure) {
                    throw failure;
                } catch (RuntimeException failure) {
                    throw new StoreFailure(failure);
                }
            }

            @Override
            public void put(byte[] key, byte[] value) {
                try {
                    store.put(key, value);
                } catch (StoreFailure failure) {
                    throw failure;
                } catch (RuntimeException failure) {
                    throw new StoreFailure(failure);
                }
            }

            @Override
            public void delete(byte[] key) {
                try {
                    store.delete(key);
                } catch (StoreFailure failure) {
                    throw failure;
                } catch (RuntimeException failure) {
                    throw new StoreFailure(failure);
                }
            }
        };
    }

    /** A read-only store over committed state; any write is a programming error. */
    static AssetAccounts.Store readOnly(AppStateReader reader) {
        return new AssetAccounts.Store() {
            @Override public Optional<byte[]> get(byte[] key) { return reader.get(key); }
            @Override public void put(byte[] key, byte[] value) { throw new IllegalStateException("read-only"); }
            @Override public void delete(byte[] key) { throw new IllegalStateException("read-only"); }
        };
    }

    /** A read-only view of {@code store}; any write is a programming error. */
    static AssetAccounts.Store readOnly(AssetAccounts.Store store) {
        return new AssetAccounts.Store() {
            @Override public Optional<byte[]> get(byte[] key) { return store.get(key); }
            @Override public void put(byte[] key, byte[] value) { throw new IllegalStateException("read-only"); }
            @Override public void delete(byte[] key) { throw new IllegalStateException("read-only"); }
        };
    }

    /** The staged writes in key order, the order {@link #commit()} applies them, as transition mutations. */
    List<StateMutation> mutations() {
        List<StateMutation> out = new ArrayList<>();
        for (Map.Entry<String, Optional<byte[]>> write : writes.entrySet()) {
            byte[] key = HexFormat.of().parseHex(write.getKey());
            out.add(write.getValue().map(value -> StateMutation.put(key, value))
                    .orElseGet(() -> StateMutation.delete(key)));
        }
        return out;
    }

    @Override
    public Optional<byte[]> get(byte[] key) {
        Optional<byte[]> staged = writes.get(HexFormat.of().formatHex(key));
        if (staged != null) return staged.map(byte[]::clone);
        return parent.get(key);
    }

    @Override
    public void put(byte[] key, byte[] value) {
        writes.put(HexFormat.of().formatHex(key), Optional.of(value.clone()));
    }

    @Override
    public void delete(byte[] key) {
        writes.put(HexFormat.of().formatHex(key), Optional.empty());
    }

    void commit() {
        for (Map.Entry<String, Optional<byte[]>> write : writes.entrySet()) {
            byte[] key = HexFormat.of().parseHex(write.getKey());
            if (write.getValue().isPresent()) {
                parent.put(key, write.getValue().get());
            } else {
                parent.delete(key);
            }
        }
        writes.clear();
    }
}
