package org.yanoproject.x.framework.api.plugin.domain;

import org.yanoproject.x.framework.api.appchain.AppAnchorCommitment;
import org.yanoproject.x.framework.api.appchain.AppQueryPath;
import org.yanoproject.x.framework.api.appchain.AppQueryResult;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProofLookup;
import org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationSettings;

import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;

/** Query-only view of the app chains hosted by this node. */
public interface DomainQueryService {
    int MAX_CHAIN_IDS = 256;
    int MAX_CHAIN_ID_LENGTH = 160;
    int MAX_PATH_LENGTH = AppQueryPath.MAX_LENGTH;
    int MAX_PATH_SEGMENTS = AppQueryPath.MAX_SEGMENTS;
    int MAX_REQUEST_BYTES = 64 * 1024;

    /** Returns a stable snapshot of hosted chain ids in deterministic order. */
    List<String> chainIds();

    /**
     * Queries the host-selected state machine for {@code chainId} against one
     * root-fixed committed view. The returned result names the machine and
     * committed root selected by the host.
     */
    AppQueryResult query(String chainId, String path, byte[] params);

    /**
     * ADR-059 §7 framework addition 15: the composed proof of the outcome record of {@code source} (a machine or
     * component id) with {@code lookupKey}, against the state root at {@code rootHeight} (the latest committed one
     * when empty), as {@code GET .../outcomes/{source}/{lookupKeyHex}/proof} serves it. Without {@code recordHeight}
     * and {@code ordinal} the record is found through the node's lookup index, and a miss is
     * {@link OutcomeProofLookup.Status#NOT_INDEXED} (never an authenticated absence); with them (a saved record), it
     * is read at that position of the block. An integrity failure is raised as an {@link IllegalStateException}. The
     * default knows no outcomes.
     */
    default OutcomeProofLookup outcomeProof(String chainId, String source, byte[] lookupKey,
                                            OptionalLong recordHeight, OptionalInt ordinal, OptionalLong rootHeight) {
        return OutcomeProofLookup.of(OutcomeProofLookup.Status.NOT_INDEXED);
    }

    /** The chain's latest L1-confirmed anchor, empty when it has none or this node cannot tell. */
    default Optional<AppAnchorCommitment> latestAnchor(String chainId) {
        return Optional.empty();
    }

    /**
     * ADR-059 §7 framework addition 12: this node's publication settings for the chain, node-local and never
     * consensus, for a domain API that shows what this node's own stores add to a trust label. Empty when unknown.
     */
    default Optional<AnchorPublicationSettings> anchorPublication(String chainId) {
        return Optional.empty();
    }

    /**
     * ADR-072 D8: the public document an effect executor on this node serves under {@code name} for the chain (the
     * asset gateway's deployment manifest), node-local and never consensus. Empty when no executor offers it.
     */
    default Optional<String> effectDocument(String chainId, String name) {
        return Optional.empty();
    }

    /**
     * ADR-059 §7 framework addition 14: this node's publication status for the chain (backfill pending, an
     * independent store lagging), node-local and never consensus. Empty when this node does not publish.
     */
    default Optional<org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationStatus>
    anchorPublicationStatus(String chainId) {
        return Optional.empty();
    }
}
