package org.yanoproject.x.appchain.cli;

import com.fasterxml.jackson.databind.JsonNode;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex;
import org.yanoproject.x.framework.proof.AppChainProofVerifier;
import org.yanoproject.x.framework.runtime.appchain.StateHistoryRebuilder;
import org.yanoproject.x.framework.runtime.appchain.StateHistoryRefusal;

import java.io.IOException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The ADR-071 Q-A package of {@code appchain history prove} (ADR-076 D8, §3): a trusted root at a height A ≥ H, the
 * MPF proof of {@code entry(H+1)} under it, whose {@code parentStateRoot} is {@code stateRoot(H)} (left out when
 * A = H), and the archive's state proof under {@code stateRoot(H)}.
 *
 * <p>The trusted root is the certified header of the trusted node's tip, or, with {@code --anchor}, an L1 anchor the
 * node has confirmed (its existing anchor records, carried with the Cardano transaction so a verifier checks it on L1
 * itself). The entry proof comes from the node at A, or, for an anchor outside the node's trie-version window, from a
 * second rebuild at A from the archive. Before the package is printed the tool checks it as a verifier would: the
 * entry proof against the trusted root with the release-matched verifier, and the entry's {@code parentStateRoot}
 * against the root the archive rebuilt for H.</p>
 */
final class HistoryProofPackage {
    private static final HexFormat HEX = HexFormat.of();

    private HistoryProofPackage() {
    }

    /** The {@code trustedRoot} and {@code nextEntry} fields for {@code answer}, checked. */
    static Map<String, Object> build(HistoryCommand.Session session, StateHistoryRebuilder.Answer answer,
                                     String anchorOption) throws IOException {
        long height = answer.height();
        String chain = "/api/v1/app-chain/chains/" + session.chainId;
        Map<String, Object> trustedRoot = new LinkedHashMap<>();
        long rootHeight;
        byte[] root;
        if (anchorOption != null) {
            JsonNode anchor = anchor(session, chain, anchorOption);
            rootHeight = anchor.path("anchoredHeight").asLong();
            root = hex(anchor, "stateRoot");
            if (!session.chainId.equals(anchor.path("chainId").asText()) || rootHeight < 1 || root.length != 32) {
                throw CliException.failure("The trusted node's anchor record is not this chain's or is malformed");
            }
            if (!"latest".equals(anchorOption) && rootHeight != Long.parseLong(anchorOption)) {
                throw CliException.failure("Refused: asked for the anchor at height " + anchorOption
                        + ", the trusted node answered one at height " + rootHeight);
            }
            if (rootHeight < height) {
                throw CliException.failure("The anchor at height " + rootHeight + " is below height " + height
                        + ": an anchor proves heights at or below its own. Give a later anchor (--anchor <height> or "
                        + "--anchor latest)");
            }
            byte[] header = headerRoot(session, rootHeight);
            if (!Arrays.equals(header, root)) {
                throw CliException.failure("Refused: the anchor's state root differs from the trusted node's header "
                        + "root at height " + rootHeight);
            }
            trustedRoot.put("source", "l1-anchor");
            trustedRoot.put("height", rootHeight);
            trustedRoot.put("stateRoot", HEX.formatHex(root));
            Map<String, Object> reference = new LinkedHashMap<>();
            for (String field : new String[]{"chainId", "mode", "anchoredHeight", "stateRoot", "blockHash",
                    "transactionHash", "l1Slot"}) {
                if (anchor.has(field)) {
                    reference.put(field, anchor.get(field));
                }
            }
            trustedRoot.put("anchor", reference);
            trustedRoot.put("provenance", "L1-confirmed by the trusted node " + session.trust.describe());
            trustedRoot.put("trustWarning", "Verify the Cardano transaction and anchor datum independently before "
                    + "trusting this root");
        } else {
            try {
                rootHeight = session.trust.tipHeight();
            } catch (StateHistoryRebuilder.TrustUnavailable unavailable) {
                throw CliException.failure("Stopped: " + unavailable.getMessage());
            }
            root = headerRoot(session, rootHeight);
            trustedRoot.put("source", "certified-header");
            trustedRoot.put("height", rootHeight);
            trustedRoot.put("stateRoot", HEX.formatHex(root));
        }

        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("trustedRoot", trustedRoot);
        if (rootHeight == height) {
            if (!Arrays.equals(root, answer.stateRoot())) {
                throw CliException.failure("Refused: the trusted root at height " + height + " differs from the "
                        + "rebuilt one");
            }
            if (anchorOption == null) {
                // The certified header of H itself; the tip is always in the node's trie-version window.
                NodeClient.Reply reply = session.client.fetch(chain + "/state/proof/" + HEX.formatHex(answer.key())
                        + "?height=" + height);
                requireOk(reply, "the certified header of height " + height);
                certified(trustedRoot, reply.body(), root);
            }
            return fields;
        }

        byte[] entryKey = FinalizedBlockMessageRootIndex.blockKey(height + 1);
        byte[] entryValue;
        byte[] entryProof;
        String provenBy;
        NodeClient.Reply reply = session.client.fetch(chain + "/state/proof/" + HEX.formatHex(entryKey) + "?height="
                + rootHeight);
        if (reply.status() == 200) {
            JsonNode body = reply.body();
            if (body.path("committedHeight").asLong() != rootHeight || !Arrays.equals(hex(body, "stateRoot"), root)
                    || !"PRESENT".equals(body.path("presence").asText())) {
                throw CliException.failure("Refused: the trusted node's proof of entry(" + (height + 1) + ") is not "
                        + "at the trusted root of height " + rootHeight);
            }
            entryValue = hex(body, "valueHex");
            entryProof = hex(body, "proofWireHex");
            provenBy = "node";
            if (anchorOption == null) {
                certified(trustedRoot, body, root);
            }
        } else if (reply.status() == 410 && anchorOption == null) {
            // The tip read a moment ago is always in the node's window; it left it only if the tip moved on.
            throw CliException.failure("Stopped: the trusted node no longer keeps height " + rootHeight
                    + "; the tip moved, run again");
        } else if (reply.status() == 410) {
            // ADR-076 D8: outside the node's trie-version window; a second rebuild at A from the archive.
            StateHistoryRebuilder.Answer second;
            try {
                second = session.rebuilder.state(rootHeight, entryKey);
            } catch (StateHistoryRefusal refused) {
                throw CliException.failure("Refused: " + refused.getMessage());
            } catch (StateHistoryRebuilder.TrustUnavailable unavailable) {
                throw CliException.failure("Stopped: the trusted node gave no state root to check against: "
                        + unavailable.getMessage());
            }
            if (second.status() != StateHistoryRebuilder.Status.ANSWERED) {
                throw CliException.failure("The node no longer keeps height " + rootHeight + " and the archive "
                        + "cannot rebuild it: " + second.detail());
            }
            if (!Arrays.equals(second.stateRoot(), root) || !second.present()) {
                throw CliException.failure("Refused: the archive's state at height " + rootHeight + " does not hold "
                        + "entry(" + (height + 1) + ") under the trusted root");
            }
            entryValue = second.value();
            entryProof = second.proofWire();
            provenBy = "archive";
        } else {
            requireOk(reply, "the proof of entry(" + (height + 1) + ") at height " + rootHeight);
            throw new IllegalStateException("unreachable");
        }

        if (!AppChainProofVerifier.verify(session.profile, AppChainProofVerifier.Presence.PRESENT, root, entryKey,
                entryValue, entryProof)) {
            throw CliException.failure("Refused: the proof of entry(" + (height + 1) + ") does not verify against the "
                    + "trusted root of height " + rootHeight);
        }
        byte[] parent;
        try {
            parent = FinalizedBlockMessageRootIndex.decode(entryValue).parentStateRoot();
        } catch (RuntimeException malformed) {
            throw CliException.failure("Refused: entry(" + (height + 1) + ") is not a valid per-block entry");
        }
        if (!Arrays.equals(parent, answer.stateRoot())) {
            throw CliException.failure("Refused: entry(" + (height + 1) + ") commits a state root for height " + height
                    + " that differs from the rebuilt one");
        }
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("height", height + 1);
        entry.put("key", HEX.formatHex(entryKey));
        entry.put("valueHex", HEX.formatHex(entryValue));
        entry.put("parentStateRoot", HEX.formatHex(parent));
        entry.put("proofWireHex", HEX.formatHex(entryProof));
        entry.put("provenBy", provenBy);
        fields.put("nextEntry", entry);
        return fields;
    }

    /** The anchor record the trusted node confirmed on L1: the newest, or the one at the height given. */
    private static JsonNode anchor(HistoryCommand.Session session, String chain, String option) {
        String path;
        if ("latest".equals(option)) {
            path = chain + "/anchor/commitment";
        } else {
            long height;
            try {
                height = Long.parseLong(option);
            } catch (NumberFormatException invalid) {
                throw CliException.usage("--anchor takes an anchored height or 'latest'");
            }
            if (height < 1) {
                throw CliException.usage("--anchor takes an anchored height or 'latest'");
            }
            path = chain + "/anchor/commitment?height=" + height;
        }
        NodeClient.Reply reply = session.client.fetch(path);
        if (reply.status() == 404) {
            throw CliException.failure("No anchor: the trusted node has no L1-confirmed anchor "
                    + ("latest".equals(option) ? "for " + session.chainId : "at height " + option)
                    + ". Nothing was concluded about the archive");
        }
        requireOk(reply, "the anchor record");
        return reply.body();
    }

    private static byte[] headerRoot(HistoryCommand.Session session, long height) {
        try {
            return session.trust.stateRoot(height).orElseThrow(() -> CliException.failure("Stopped: the trusted node "
                    + "serves no header at height " + height));
        } catch (StateHistoryRebuilder.TrustUnavailable unavailable) {
            throw CliException.failure("Stopped: " + unavailable.getMessage());
        }
    }

    /** The node's certified header of the root's height (block and finality certificate), as a node serves it. */
    private static void certified(Map<String, Object> trustedRoot, JsonNode body, byte[] root) {
        JsonNode block = body.path("block");
        if (block.isMissingNode() || !Arrays.equals(hex(block, "stateRoot"), root)) {
            throw CliException.failure("Refused: the trusted node's certified header does not carry the trusted "
                    + "root");
        }
        trustedRoot.put("block", block);
        trustedRoot.put("finalityCertificate", body.path("finalityCertificate"));
    }

    private static void requireOk(NodeClient.Reply reply, String what) {
        if (reply.status() / 100 != 2) {
            throw CliException.failure("The trusted node answered HTTP " + reply.status() + " for " + what
                    + (reply.body().has("error") ? ": " + reply.body().path("error").asText() : ""));
        }
    }

    private static byte[] hex(JsonNode node, String field) {
        try {
            return HEX.parseHex(node.path(field).asText(""));
        } catch (IllegalArgumentException invalid) {
            return new byte[0];
        }
    }
}
