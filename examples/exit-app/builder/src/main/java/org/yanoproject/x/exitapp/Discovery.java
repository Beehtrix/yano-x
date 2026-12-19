package org.yanoproject.x.exitapp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.yanoproject.x.assets.cardano.support.settlement.AcceptTxBuilder;
import org.yanoproject.x.assets.cardano.support.settlement.DedicatedUserExits;
import org.yanoproject.x.assets.cardano.support.settlement.EnterExitMode;
import org.yanoproject.x.assets.cardano.support.settlement.OpenVaultTxBuilder;
import org.yanoproject.x.assets.cardano.support.settlement.PayoutTxBuilder;
import org.yanoproject.x.assets.cardano.support.settlement.ProgrammableBackend;
import org.yanoproject.x.assets.cardano.support.settlement.ProgrammableUserExits;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.cardano.support.settlement.ShardMirror;
import org.yanoproject.x.assets.cardano.support.settlement.StateProof;
import org.yanoproject.x.assets.cardano.support.settlement.UserExits;
import org.yanoproject.x.assets.cardano.support.settlement.VaultPins;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.ClaimEligibility;
import org.yanoproject.x.assets.contracts.ClaimKind;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.DepositAdmission;
import org.yanoproject.x.assets.contracts.DepositDatumV1;
import org.yanoproject.x.assets.contracts.DepositRecordV1;
import org.yanoproject.x.assets.contracts.DomainStatusV1;
import org.yanoproject.x.assets.contracts.ExitLeafV1;
import org.yanoproject.x.assets.contracts.ForcedWithdrawalDatumV1;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.ProgrammableDepositDatumV1;
import org.yanoproject.x.assets.contracts.SettlementBatchV1;
import org.yanoproject.x.assets.contracts.SettlementQueries;
import org.yanoproject.x.assets.contracts.SettlementRecords;
import org.yanoproject.x.assets.contracts.VaultOutputShape;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * {@code GET /api/status} and {@code POST /api/discover}: the domain's mode and exit-mode triggers, and the wallet's
 * exits, each {@code READY}, {@code NOT_YET} (with the time it can be, when there is one) or {@code BLOCKED} (with the
 * reason). The rule: nothing is {@code READY} that the build would refuse for a reason knowable here (mode, missing
 * proof source or proof, exit delay, anchoring, already paid on L1, the leaf's holder key). Items found on L1 (the
 * user's deposits and forced requests) are always listed, {@code BLOCKED} with the reason when no proof source covers
 * them.
 */
public final class Discovery {
    private final ExitPlanner planner;
    private final Deployment deployment;

    public Discovery(ExitPlanner planner) {
        this.planner = planner;
        this.deployment = planner.deployment();
    }

    // ------------------------------------------------------------------ status

    public ObjectNode status(Proofs proofs) {
        ExitPlanner.ChainView chain = planner.chain();
        ObjectNode out = ExitPlanner.JSON.createObjectNode();
        out.put("mode", chain.exit() ? "EXIT" : "NORMAL");
        if (chain.exit()) {
            out.put("frozenHeight", chain.mode().frozenHeight());
            out.put("frozenRoot", Codec.hex(chain.mode().frozenRoot()));
            out.put("frozenAtMs", chain.mode().frozenAtMs());
        }
        chain.anchor().ifPresentOrElse(live -> {
            ObjectNode anchor = out.putObject("anchor");
            anchor.put("height", live.anchored().height());
            anchor.put("root", live.anchored().stateRoot().hex());
            anchor.put("postedAtMs", live.anchored().updatedAtMs());
            anchor.put("outpoint", Codec.outpoint(live.output().outpoint()));
        }, () -> out.putNull("anchor"));
        if (chain.exit()) {
            out.putNull("exitModeTriggers");
        } else {
            out.set("exitModeTriggers", triggers(chain, proofs, Optional.empty()));
        }
        out.put("nowMs", planner.now());
        return out;
    }

    /**
     * The exit-mode triggers (ADR-059 D8g §3) as {@code [{name, satisfied, readyAtMs?, reason?}]}: {@code stale},
     * {@code paused}, and one {@code censored} entry per evaluated pending forced request (with its {@code request}
     * outpoint, which {@code ENTER_EXIT_MODE} takes back), or one unsatisfied {@code censored} entry when there is
     * none.
     * When more requests are pending than are evaluated, one more {@code censored} entry without a request carries
     * their count ({@code unevaluated}): a request's outpoint can be entered to evaluate it directly.
     */
    private ArrayNode triggers(ExitPlanner.ChainView chain, Proofs proofs, Optional<WalletIdentity> wallet) {
        ArrayNode triggers = ExitPlanner.JSON.createArrayNode();
        EnterExitMode.Pins pins = deployment.exitPins();
        long lb = planner.window().validFromMs();
        long lead = planner.now() - lb;
        Optional<ExitPlanner.LiveAnchor> live = chain.anchor();
        if (live.isEmpty()) {
            for (String name : List.of("stale", "censored", "paused")) {
                triggers.addObject().put("name", name).put("satisfied", false)
                        .put("reason", "no live anchor of this chain on L1");
            }
            return triggers;
        }
        long height = live.get().anchored().height();
        byte[] root = live.get().anchored().stateRoot().bytes();
        long staleAt = saturatedAdd(live.get().anchored().updatedAtMs(), pins.heartbeatTimeoutMs());
        ObjectNode stale = triggers.addObject().put("name", "stale").put("satisfied", lb >= staleAt);
        if (lb < staleAt) stale.put("readyAtMs", staleAt + lead);

        Censorships pending = censorship(live.get(), proofs, wallet);
        for (Censorship c : pending.evaluated()) {
            ObjectNode r = triggers.addObject().put("name", "censored").put("satisfied", c.satisfied());
            if (c.readyAtMs() != null) r.put("readyAtMs", c.readyAtMs() + lead);
            if (c.reason() != null) r.put("reason", c.reason());
            r.put("request", Codec.outpoint(c.request().outpoint()));
            r.put("requestId", c.requestId().hex());
            r.put("deadlineMs", c.deadlineMs());
            if (c.recorded() == null) r.putNull("recorded");
            else r.put("recorded", c.recorded());
        }
        if (pending.unevaluated() > 0) {
            triggers.addObject().put("name", "censored").put("satisfied", false)
                    .put("unevaluated", pending.unevaluated())
                    .put("reason", pending.unevaluated() + " more pending forced requests were not evaluated (the "
                            + MAX_EVALUATED_REQUESTS + " evaluated are the wallet's own, then the oldest): enter a"
                            + " request's outpoint to evaluate it");
        } else if (pending.evaluated().isEmpty()) {
            triggers.addObject().put("name", "censored").put("satisfied", false)
                    .put("reason", "no pending forced request at the inbox");
        }

        ObjectNode pause = triggers.addObject().put("name", "paused");
        if (!proofs.covers(height, root)) {
            pause.put("satisfied", false).put("reason", proofs.uncovered(height, root));
        } else {
            Optional<StateProof> status = proofs.at(height, root).inclusion(pins.domainStatusKey());
            if (status.isEmpty()) {
                pause.put("satisfied", false).put("reason", "no proof of the domain status leaf under the anchored"
                        + " root");
            } else {
                DomainStatusV1 decoded = DomainStatusV1.decode(status.get().value());
                pause.put("status", decoded.status().name());
                if (decoded.status() == DomainStatusV1.Status.ACTIVE) {
                    pause.put("satisfied", false).put("reason", "the anchored domain status is ACTIVE");
                } else {
                    long expires = saturatedAdd(decoded.sinceMs(), pins.maxPauseMs());
                    pause.put("satisfied", lb >= expires);
                    if (lb < expires) pause.put("readyAtMs", expires + lead);
                }
            }
        }
        return triggers;
    }

    /** The most pending forced requests whose records one status or discovery looks up proofs for. */
    static final int MAX_EVALUATED_REQUESTS = 50;

    record Censorship(ResolvedOutput request, Hash32 requestId, long deadlineMs, Boolean recorded, boolean satisfied,
                      Long readyAtMs, String reason) {
    }

    /** The evaluated pending requests, and how many more are pending unevaluated. */
    record Censorships(List<Censorship> evaluated, int unevaluated) {
    }

    private record Pending(ResolvedOutput request, Hash32 requestId, ForcedWithdrawalDatumV1 datum, boolean own) {
    }

    /**
     * Every pending request at the inbox, decoded locally, and whether trigger (b) holds for each of the first
     * {@value #MAX_EVALUATED_REQUESTS}: the wallet's own requests first, then the oldest posted. Only the proof
     * lookups are bounded, so no request is hidden by the inbox's order.
     */
    Censorships censorship(ExitPlanner.LiveAnchor live, Proofs proofs, Optional<WalletIdentity> wallet) {
        EnterExitMode.Pins pins = deployment.exitPins();
        List<Pending> all = new ArrayList<>();
        for (ResolvedOutput request : planner.l1().outputsAt(pins.inboxAddress())) {
            try {
                Hash32 id = EnterExitMode.requestId(pins, request);
                Optional<ForcedWithdrawalDatumV1> datum = request.inlineDatum()
                        .flatMap(ForcedWithdrawalDatumV1::decode);
                if (datum.isEmpty()) continue;
                boolean own = wallet.map(w -> w.paymentKey(datum.get().requesterKeyHash())).orElse(false);
                all.add(new Pending(request, id, datum.get(), own));
            } catch (RuntimeException notARequest) {
                // Not a request of this inbox.
            }
        }
        all.sort(Comparator.comparing((Pending p) -> !p.own()).thenComparingLong(p -> p.datum().postedAtMs())
                .thenComparing(p -> p.request().outpoint()));
        long lb = planner.window().validFromMs();
        long height = live.anchored().height();
        byte[] root = live.anchored().stateRoot().bytes();
        List<Censorship> out = new ArrayList<>();
        for (Pending p : all.subList(0, Math.min(all.size(), MAX_EVALUATED_REQUESTS))) {
            long deadline = saturatedAdd(p.datum().postedAtMs(), pins.forcedDeadlineMs());
            byte[] key = pins.forcedKey(p.requestId());
            Boolean recorded = null;
            if (proofs.covers(height, root)) {
                if (proofs.at(height, root).inclusion(key).isPresent()) recorded = true;
                else if (proofs.absence(height, root, key).isPresent()) recorded = false;
            }
            String reason = null;
            Long ready = null;
            boolean satisfied = false;
            if (Boolean.TRUE.equals(recorded)) {
                reason = "the ledger recorded it";
            } else if (lb < deadline) {
                ready = deadline;
                reason = "within its deadline";
            } else if (live.anchored().updatedAtMs() < deadline) {
                reason = "the live anchor predates the deadline: it needs an anchor after the deadline (or trigger a)";
            } else if (recorded == null) {
                reason = proofs.covers(height, root) ? "no proof of its record's absence under the anchored root"
                        : proofs.uncovered(height, root);
            } else {
                satisfied = true;
            }
            out.add(new Censorship(p.request(), p.requestId(), deadline, recorded, satisfied, ready, reason));
        }
        return new Censorships(out, all.size() - out.size());
    }

    // ------------------------------------------------------------------ discovery

    public ObjectNode discover(WalletIdentity wallet, Proofs proofs) {
        return discover(wallet, proofs, List.of());
    }

    /**
     * The wallet's exits; {@code claimIds} are claims the user entered (at most {@value #MAX_ENTERED_CLAIMS}), each
     * looked up directly in the snapshot and the nodes and always listed, {@code BLOCKED} with the reason when it
     * cannot be exited from this wallet.
     */
    public ObjectNode discover(WalletIdentity wallet, Proofs proofs, List<Hash32> claimIds) {
        if (claimIds.size() > MAX_ENTERED_CLAIMS) {
            throw new BadRequest("claimIds is a list of at most " + MAX_ENTERED_CLAIMS);
        }
        ExitPlanner.ChainView chain = planner.chain();
        ObjectNode out = ExitPlanner.JSON.createObjectNode();
        out.put("mode", chain.exit() ? "EXIT" : "NORMAL");
        Optional<Long> height = Optional.empty();
        byte[] root = null;
        if (chain.exit() || chain.anchor().isPresent()) {
            height = Optional.of(chain.height());
            root = chain.root();
            out.put("height", height.get());
            out.put("root", Codec.hex(root));
        }
        ObjectNode source = out.putObject("proofSource");
        source.put("nodes", proofs.nodes().nodesConfigured());
        source.put("published", proofs.nodes().published());
        if (proofs.snapshot().isPresent()) {
            ObjectNode snap = source.putObject("snapshot");
            snap.put("height", proofs.snapshot().get().height());
            snap.put("matches", root != null && proofs.snapshot().get().at(height.get(), root));
            if (root != null) proofs.snapshotMismatch(height.get(), root).ifPresent(r -> snap.put("reason", r));
        }
        out.set("accounts", accounts(wallet));
        Context context = new Context(chain, wallet, proofs, claimIds, out.putArray("exits"));
        claims(context);
        if (chain.exit()) balances(context);
        deposits(context);
        maintenance(context);
        if (!chain.exit()) enterExitMode(context);
        forcedBurns(context);
        return out;
    }

    /** The most claim ids one discovery looks up directly. */
    static final int MAX_ENTERED_CLAIMS = 16;
    /** The most pages of an account's withdrawals a node scan follows. */
    static final int MAX_WITHDRAWAL_PAGES = 10;

    /** One discovery: the chain view, the wallet, the proof sources and the exits found so far. */
    private final class Context {
        final ExitPlanner.ChainView chain;
        final WalletIdentity wallet;
        final Proofs proofs;
        final List<Hash32> claimIds;
        final ArrayNode exits;
        final Map<String, Optional<ShardMirror>> mirrors = new HashMap<>();
        final Map<String, String> mirrorFailures = new HashMap<>();
        final Map<String, List<ResolvedOutput>> listings = new HashMap<>();
        final long lb = planner.window().validFromMs();
        final long lead = planner.now() - lb;
        List<Deployment.Target> targets;

        Context(ExitPlanner.ChainView chain, WalletIdentity wallet, Proofs proofs, List<Hash32> claimIds,
                ArrayNode exits) {
            this.chain = chain;
            this.wallet = wallet;
            this.proofs = proofs;
            this.claimIds = List.copyOf(claimIds);
            this.exits = exits;
        }

        /** The manifest's vaults and lanes and the lanes found in the open vault's custody, read once. */
        List<Deployment.Target> targets() {
            if (targets == null) targets = planner.targets();
            return targets;
        }

        /** The outputs at {@code address}, read once per discovery. */
        List<ResolvedOutput> outputsAt(byte[] address) {
            return listings.computeIfAbsent(Codec.hex(address), ignored -> planner.l1().outputsAt(address));
        }

        boolean covered() {
            return (chain.exit() || chain.anchor().isPresent()) && proofs.covers(chain.height(), chain.root());
        }

        String uncovered() {
            if (!chain.exit() && chain.anchor().isEmpty()) return "no live anchor of this chain on L1";
            return proofs.uncovered(chain.height(), chain.root());
        }

        StateProof.Source source() {
            return proofs.at(chain.height(), chain.root());
        }

        /** The shard's paid set, computed once per discovery; empty with the reason recorded when it cannot be. */
        Optional<ShardMirror> mirror(VaultPins pins, int shard) {
            String key = Codec.hex(pins.shardPolicyId()) + "/" + shard;
            return mirrors.computeIfAbsent(key, ignored -> {
                try {
                    ResolvedOutput input = planner.shard(pins, shard);
                    return Optional.of(planner.mirror(pins, shard, input, proofs.nodes()));
                } catch (RuntimeException unavailable) {
                    mirrorFailures.put(key, String.valueOf(unavailable.getMessage()));
                    return Optional.empty();
                }
            });
        }

        String mirrorFailure(VaultPins pins, int shard) {
            return "the shard set cannot be rebuilt from L1: " + mirrorFailures.getOrDefault(
                    Codec.hex(pins.shardPolicyId()) + "/" + shard, "unavailable");
        }

        ObjectNode add(String id, ExitAction.Kind kind, Deployment.Target target, ObjectNode amount, String state,
                       Long readyAtMs, String reason, byte[] signer, ExitAction action) {
            ObjectNode exit = exits.addObject();
            exit.put("id", id);
            exit.put("kind", kind.name());
            if (target == null) exit.putNull("vault");
            else exit.set("vault", ExitPlanner.JSON.valueToTree(ExitAction.VaultRef.of(target)));
            if (amount == null) exit.putNull("amount");
            else exit.set("amount", amount);
            exit.put("state", state);
            if (readyAtMs != null) exit.put("readyAtMs", readyAtMs + lead);
            if (reason != null) exit.put("reason", reason);
            if (signer == null) exit.putNull("signer");
            else exit.put("signer", Codec.hex(signer));
            exit.set("action", ExitPlanner.JSON.valueToTree(action));
            return exit;
        }
    }

    private ArrayNode accounts(WalletIdentity wallet) {
        ArrayNode accounts = ExitPlanner.JSON.createArrayNode();
        int network = deployment.networkId();
        for (byte[] account : wallet.accountIds()) {
            ObjectNode a = accounts.addObject();
            a.put("accountId", Codec.hex(account));
            Optional<byte[]> payment = wallet.paymentKeys().stream().filter(k -> Arrays.equals(
                    WalletIdentity.paymentAccount(k, network), account)).findFirst();
            Optional<byte[]> stake = wallet.stakeKeys().stream().filter(k -> Arrays.equals(
                    WalletIdentity.stakeAccount(k, network), account)).findFirst();
            if (payment.isPresent()) {
                a.put("credentialKind", "PAYMENT_KEY");
                a.put("keyHash", Codec.hex(payment.get()));
                a.put("forcedRequests", "READY");
            } else if (stake.isPresent()) {
                a.put("credentialKind", "STAKE_KEY");
                a.put("keyHash", Codec.hex(stake.get()));
                a.put("forcedRequests", "BLOCKED");
                a.put("reason", "a stake-key account's forced request is funded from the stake key's enterprise"
                        + " address, which a CIP-30 wallet cannot hold outputs at; use the payment-key account");
            } else {
                a.put("credentialKind", "ENTERED");
                a.put("forcedRequests", "BLOCKED");
                a.put("reason", "this wallet holds neither key of the account (after an owner rotation, the"
                        + " owner's current payment key must request)");
            }
        }
        return accounts;
    }

    // ------------------------------------------------------------------ EXIT_CLAIM

    private record ClaimCandidate(ClaimLeafV1 leaf, SettlementRecords.ClaimStatus status, boolean fromSnapshot) {
    }

    private void claims(Context c) {
        Map<Hash32, ClaimCandidate> candidates = new LinkedHashMap<>();
        c.proofs.snapshot().ifPresent(snapshot -> snapshot.claims().keySet().forEach(id -> {
            if (!id.matches("[0-9a-f]{64}")) return;
            snapshotLeaf(snapshot, Hash32.ofHex(id)).filter(leaf -> paysWallet(leaf, c.wallet)).ifPresent(leaf ->
                    candidates.put(leaf.claimId(), new ClaimCandidate(leaf, SettlementRecords.ClaimStatus.RESERVED,
                            true)));
        }));
        if (c.proofs.nodes().configured()) nodeClaims(c, candidates);
        for (Hash32 id : c.claimIds) {
            if (!candidates.containsKey(id)) entered(c, id, candidates);
        }
        for (ClaimCandidate candidate : candidates.values()) claim(c, candidate);
    }

    /** The claim leaf the snapshot saved for {@code id}, when it holds one that decodes as that claim. */
    private Optional<ClaimLeafV1> snapshotLeaf(Snapshot snapshot, Hash32 id) {
        if (!snapshot.claims().containsKey(id.hex())) return Optional.empty();
        JsonNode proof = snapshot.proofs().get(Codec.hex(Codec.concat(deployment.claimPrefix(), id.bytes())));
        if (proof == null) return Optional.empty();
        try {
            ClaimLeafV1 leaf = ClaimLeafV1.decode(Codec.HEX.parseHex(proof.path("valueHex").asText("")));
            return leaf.claimId().equals(id) ? Optional.of(leaf) : Optional.empty();
        } catch (RuntimeException malformed) {
            // A leaf that does not decode is no claim.
            return Optional.empty();
        }
    }

    /**
     * The claim leaf the snapshot saved for an entered {@code id}: the indexed one, or, when the claims index does not
     * list it, the leaf of a saved PRESENT proof of {@code claimPrefix || id} that decodes as that claim.
     */
    private Optional<ClaimLeafV1> enteredLeaf(Snapshot snapshot, Hash32 id) {
        if (snapshot.claims().containsKey(id.hex())) return snapshotLeaf(snapshot, id);
        JsonNode proof = snapshot.proofs().get(Codec.hex(Codec.concat(deployment.claimPrefix(), id.bytes())));
        if (proof == null || !proof.path("presence").asText().equals("PRESENT")) return Optional.empty();
        try {
            ClaimLeafV1 leaf = ClaimLeafV1.decode(Codec.HEX.parseHex(proof.path("valueHex").asText("")));
            return leaf.claimId().equals(id) ? Optional.of(leaf) : Optional.empty();
        } catch (RuntimeException malformed) {
            return Optional.empty();
        }
    }

    /**
     * A claim id the user entered, looked up directly (snapshot first, then the nodes): a candidate when it is a
     * reserved claim paying this wallet, otherwise listed {@code BLOCKED} with the reason.
     */
    private void entered(Context c, Hash32 id, Map<Hash32, ClaimCandidate> candidates) {
        String exitId = "EXIT_CLAIM:" + id.hex();
        ExitAction action = ExitAction.of(ExitAction.Kind.EXIT_CLAIM, null).claimId(id.hex()).build();
        Optional<ClaimCandidate> found = c.proofs.snapshot().flatMap(snapshot -> enteredLeaf(snapshot, id))
                .map(leaf -> new ClaimCandidate(leaf, SettlementRecords.ClaimStatus.RESERVED, true));
        if (found.isEmpty() && c.proofs.nodes().configured()) {
            try {
                found = c.proofs.nodes().query(SettlementQueries.CLAIM, id.bytes()).flatMap(bytes -> SettlementQueries
                        .decodeClaim(id, bytes)).map(view -> new ClaimCandidate(view.leaf(), view.status().status(),
                        false));
            } catch (RuntimeException unavailable) {
                found = Optional.empty();
            }
        }
        if (found.isEmpty()) {
            c.add(exitId, ExitAction.Kind.EXIT_CLAIM, null, null, "BLOCKED", null, "no proof source knows claim "
                    + id.hex() + (c.proofs.nodes().configured() ? "" : ": upload a snapshot that holds it, or ask a"
                    + " builder configured with a node"), null, action);
            return;
        }
        ClaimCandidate candidate = found.get();
        String blocked = !paysWallet(candidate.leaf(), c.wallet) ? "the claim pays "
                + Codec.hex(candidate.leaf().recipient()) + ", an address of no key of this wallet"
                : candidate.status() != SettlementRecords.ClaimStatus.RESERVED ? "the claim is "
                + candidate.status() + ", not reserved" : null;
        if (blocked == null) {
            candidates.put(id, candidate);
            return;
        }
        ExitPlanner.Expected payout = ExitPlanner.claimPayout(candidate.leaf());
        AssetId unit = payout.assets().isEmpty() ? AssetId.ADA : payout.assets().keySet().iterator().next();
        c.add(exitId, ExitAction.Kind.EXIT_CLAIM, null, amount(unit, payout), "BLOCKED", null, blocked, null, action);
    }

    /**
     * Whether a claim pays this wallet: a key address of one of its payment keys, or, for a CIP-113 vault's claim, the
     * smart wallet of that vault's PLB owned by one of its payment or stake keys (ADR-061: a token claim pays a PLB
     * script payment credential with the owner key as stake credential).
     */
    private boolean paysWallet(ClaimLeafV1 leaf, WalletIdentity wallet) {
        int network = deployment.networkId();
        if (wallet.paymentKeys().stream().anyMatch(key -> UserExits.paysKey(leaf.recipient(), key, network))) {
            return true;
        }
        Optional<Deployment.Cip113> vault = deployment.cip113(leaf.vaultId());
        if (vault.isEmpty()) return false;
        byte[] plb = vault.get().pins().programmable().orElseThrow().deployment().plbHash();
        List<byte[]> keys = new ArrayList<>(wallet.paymentKeys());
        keys.addAll(wallet.stakeKeys());
        return keys.stream().anyMatch(key -> Arrays.equals(leaf.recipient(), ProgrammableBackend.keySmartWallet(plb,
                key, network)));
    }

    /**
     * The node's RESERVED claims paying a wallet key: each account's own (every page, following {@code nextBefore},
     * up to {@value #MAX_WITHDRAWAL_PAGES} pages), then the committed claims, newest first. With the account listing
     * the scan reads the newest {@code claimScanLimit} claims; without it (published data, which has no domain API:
     * ADR-059 D8g §7) it pages through the whole disclosed claim index, since nothing else can find an older claim.
     */
    private void nodeClaims(Context c, Map<Hash32, ClaimCandidate> candidates) {
        Nodes nodes = c.proofs.nodes();
        boolean listed = false;
        for (byte[] account : c.wallet.accountIds()) {
            try {
                listed |= accountClaims(c, candidates, account);
            } catch (RuntimeException unavailable) {
                // One account's listing failing hides no other source.
            }
        }
        try {
            long total = nodes.query(SettlementQueries.CLAIM_COUNT, new byte[0]).map(SettlementQueries::decodeCount)
                    .orElse(0L);
            long first = listed ? Math.max(0, total - planner.settings().claimScanLimit()) : 0;
            for (long i = total - 1; i >= first; i--) {
                Optional<byte[]> id = nodes.query(SettlementQueries.CLAIM_BY_SEQUENCE,
                        SettlementQueries.encodeSequence(i));
                if (id.isEmpty() || id.get().length != 32) continue;
                considerNodeClaim(c, candidates, Hash32.of(id.get()));
            }
        } catch (RuntimeException unavailable) {
            // The node's claims only find candidates; the accounts' own and the snapshot's are still read.
        }
    }

    /** Follows one account's withdrawal pages; true when the node's account listing answered at all. */
    private boolean accountClaims(Context c, Map<Hash32, ClaimCandidate> candidates, byte[] account) {
        long before = 0;
        boolean answered = false;
        for (int page = 0; page < MAX_WITHDRAWAL_PAGES; page++) {
            Optional<JsonNode> answer = c.proofs.nodes().plugin("accounts/" + Codec.hex(account)
                    + "/withdrawals?limit=64" + (before > 0 ? "&before=" + before : ""));
            if (answer.isEmpty()) return answered;
            answered = true;
            for (JsonNode w : answer.get().path("withdrawals")) {
                String status = w.path("status").asText();
                String id = w.path("claimId").asText("");
                if (!status.equals("RESERVED") || !id.matches("[0-9a-f]{64}")) continue;
                considerNodeClaim(c, candidates, Hash32.ofHex(id));
            }
            JsonNode next = answer.get().path("nextBefore");
            if (!next.isIntegralNumber() || next.asLong() <= 0 || (before > 0 && next.asLong() >= before)) {
                return true;
            }
            before = next.asLong();
        }
        return answered;
    }

    private void considerNodeClaim(Context c, Map<Hash32, ClaimCandidate> candidates, Hash32 id) {
        if (candidates.containsKey(id)) return;
        c.proofs.nodes().query(SettlementQueries.CLAIM, id.bytes()).flatMap(bytes -> SettlementQueries
                .decodeClaim(id, bytes)).ifPresent(view -> {
                    if (view.status().status() == SettlementRecords.ClaimStatus.RESERVED
                            && paysWallet(view.leaf(), c.wallet)) {
                        candidates.put(id, new ClaimCandidate(view.leaf(), view.status().status(), false));
                    }
                });
    }

    private void claim(Context c, ClaimCandidate candidate) {
        ClaimLeafV1 leaf = candidate.leaf();
        String id = "EXIT_CLAIM:" + leaf.claimId().hex();
        Deployment.Target target;
        try {
            target = candidate.fromSnapshot() ? planner.claimView(leaf.claimId(), c.proofs).target()
                    : planner.target(leaf.vaultId(), c.proofs.nodes());
        } catch (RuntimeException unknown) {
            ExitPlanner.Expected payout = ExitPlanner.claimPayout(leaf);
            AssetId unit = payout.assets().isEmpty() ? AssetId.ADA : payout.assets().keySet().iterator().next();
            c.add(id, ExitAction.Kind.EXIT_CLAIM, null, amount(unit, payout), "BLOCKED", null, unknown.getMessage(),
                    null,
                    ExitAction.of(ExitAction.Kind.EXIT_CLAIM, null).claimId(leaf.claimId().hex()).build());
            return;
        }
        ExitAction action = ExitAction.of(ExitAction.Kind.EXIT_CLAIM, target).claimId(leaf.claimId().hex()).build();
        ObjectNode amount = amount(target.asset(), ExitPlanner.claimPayout(leaf));
        if (!c.covered()) {
            c.add(id, ExitAction.Kind.EXIT_CLAIM, target, amount, "BLOCKED", null, c.uncovered(), null, action);
            return;
        }
        byte[] key = Codec.concat(deployment.claimPrefix(), leaf.claimId().bytes());
        boolean proved = c.source().inclusion(key).filter(p -> Arrays.equals(p.value(), leaf.encode())).isPresent();
        if (c.chain.exit()) {
            if (leaf.kind() != ClaimKind.USER_WITHDRAWAL) {
                c.add(id, ExitAction.Kind.EXIT_CLAIM, target, amount, "BLOCKED", null, "a " + leaf.kind()
                        + " claim: in exit mode only user withdrawals exit", null, action);
                return;
            }
            if (!proved) {
                c.add(id, ExitAction.Kind.EXIT_CLAIM, target, amount, "BLOCKED", null, "no proof of the claim's leaf"
                        + " at the frozen root (height " + c.chain.height() + ") from this proof source", null,
                        action);
                return;
            }
        } else {
            long anchorHeight = c.chain.height();
            if (leaf.reservedHeight() > anchorHeight) {
                c.add(id, ExitAction.Kind.EXIT_CLAIM, target, amount, "NOT_YET", null, "not anchored yet: reserved at"
                        + " height " + leaf.reservedHeight() + ", the live anchor is at " + anchorHeight
                        + "; ready after the next anchor", null, action);
                return;
            }
            Optional<StateProof> statusProof = c.source().inclusion(deployment.statusKey());
            if (!proved || statusProof.isEmpty()) {
                c.add(id, ExitAction.Kind.EXIT_CLAIM, target, amount, "BLOCKED", null, "no proof of the claim's leaf"
                        + " and the domain status at the anchored root (height " + anchorHeight + ") from this proof"
                        + " source", null, action);
                return;
            }
            DomainStatusV1 status = DomainStatusV1.decode(statusProof.get().value());
            long matured = saturatedAdd(leaf.reservedAtMs(), status.exitDelayMs());
            if (matured > c.lb) {
                c.add(id, ExitAction.Kind.EXIT_CLAIM, target, amount, "NOT_YET", matured, "the exit delay has not"
                        + " elapsed", null, action);
                return;
            }
            if (ClaimEligibility.view(leaf, candidate.status(), anchorHeight, status, c.lb, target.pins()
                    .maxPauseMs()) != ClaimEligibility.View.EXIT_ELIGIBLE) {
                if (leaf.kind() == ClaimKind.USER_WITHDRAWAL) {
                    c.add(id, ExitAction.Kind.EXIT_CLAIM, target, amount, "NOT_YET", saturatedAdd(matured,
                            target.pins().maxPauseMs()), "the anchored domain status is " + status.status()
                            + "; a user claim becomes eligible after the maximum pause", null, action);
                } else {
                    c.add(id, ExitAction.Kind.EXIT_CLAIM, target, amount, "BLOCKED", null, "the anchored domain"
                            + " status is " + status.status(), null, action);
                }
                return;
            }
        }
        int shard = SettlementBatchV1.shardOf(leaf.claimId());
        Optional<ShardMirror> mirror = c.mirror(target.pins(), shard);
        if (mirror.isEmpty()) {
            c.add(id, ExitAction.Kind.EXIT_CLAIM, target, amount, "BLOCKED", null, c.mirrorFailure(target.pins(),
                    shard), null, action);
            return;
        }
        if (mirror.get().contains(leaf.claimId())) return;
        c.add(id, ExitAction.Kind.EXIT_CLAIM, target, amount, "READY", null, null, null, action);
    }

    // ------------------------------------------------------------------ BALANCE_EXIT

    private record Leaf(Hash32 vaultId, byte[] holder, ExitLeafV1 leaf) {
    }

    private void balances(Context c) {
        Map<String, Leaf> leaves = new LinkedHashMap<>();
        byte[] prefix = deployment.exitPrefix();
        if (!c.covered()) {
            c.proofs.snapshot().ifPresent(snapshot -> scanSnapshotLeaves(snapshot, prefix, c.wallet, leaves));
            for (Leaf leaf : leaves.values()) balance(c, leaf, c.uncovered());
            return;
        }
        c.proofs.snapshot().filter(s -> s.at(c.chain.height(), c.chain.root()))
                .ifPresent(snapshot -> scanSnapshotLeaves(snapshot, prefix, c.wallet, leaves));
        if (c.proofs.nodes().configured()) {
            StateProof.Source source = c.source();
            for (byte[] account : c.wallet.accountIds()) {
                for (Deployment.Target target : c.targets()) {
                    String key = target.vaultId().hex() + "/" + Codec.hex(account);
                    if (leaves.containsKey(key)) continue;
                    source.inclusion(Codec.concat(prefix, target.vaultId().bytes(), account)).ifPresent(proof -> {
                        try {
                            ExitLeafV1 leaf = ExitLeafV1.decode(proof.value());
                            if (c.wallet.anyKey(leaf.holderKeyHash())) {
                                leaves.put(key, new Leaf(target.vaultId(), account, leaf));
                            }
                        } catch (RuntimeException malformed) {
                            // Not an exit leaf: nothing to exit here.
                        }
                    });
                }
            }
        }
        for (Leaf leaf : leaves.values()) balance(c, leaf, null);
    }

    /** The snapshot's exit leaves whose holder key is one of the wallet's (B2: also finds rotated accounts). */
    private static void scanSnapshotLeaves(Snapshot snapshot, byte[] prefix, WalletIdentity wallet,
                                           Map<String, Leaf> leaves) {
        String hexPrefix = Codec.hex(prefix);
        int length = 2 * (prefix.length + 32 + 28);
        for (Map.Entry<String, JsonNode> entry : snapshot.proofs().entrySet()) {
            String key = entry.getKey();
            if (!key.startsWith(hexPrefix) || key.length() != length
                    || !"PRESENT".equals(entry.getValue().path("presence").asText())) {
                continue;
            }
            try {
                ExitLeafV1 leaf = ExitLeafV1.decode(Codec.HEX.parseHex(entry.getValue().path("valueHex").asText()));
                if (!wallet.anyKey(leaf.holderKeyHash())) continue;
                byte[] raw = Codec.HEX.parseHex(key);
                Hash32 vaultId = Hash32.of(Arrays.copyOfRange(raw, prefix.length, prefix.length + 32));
                byte[] holder = Arrays.copyOfRange(raw, prefix.length + 32, raw.length);
                leaves.put(vaultId.hex() + "/" + Codec.hex(holder), new Leaf(vaultId, holder, leaf));
            } catch (RuntimeException malformed) {
                // Not an exit leaf.
            }
        }
    }

    private void balance(Context c, Leaf found, String blocked) {
        ExitLeafV1 leaf = found.leaf();
        if (leaf.amount().signum() == 0 && leaf.vaultLovelace().signum() == 0) return;
        String id = "BALANCE_EXIT:" + found.vaultId().hex() + ":" + Codec.hex(found.holder());
        Deployment.Target target;
        try {
            target = planner.target(found.vaultId(), c.proofs.nodes());
        } catch (RuntimeException unknown) {
            ObjectNode unknownAmount = ExitPlanner.JSON.createObjectNode().put("unit", "unknown")
                    .put("quantity", leaf.amount().toString()).put("lovelace", leaf.vaultLovelace().toString());
            c.add(id, ExitAction.Kind.BALANCE_EXIT, null, unknownAmount, "BLOCKED", null, unknown.getMessage(),
                    leaf.holderKeyHash(), ExitAction.of(ExitAction.Kind.BALANCE_EXIT, null).build());
            return;
        }
        BigInteger lovelace = leaf.vaultLovelace();
        Map<AssetId, BigInteger> assets = new TreeMap<>();
        if (target.asset().isAda()) lovelace = lovelace.add(leaf.amount());
        else if (leaf.amount().signum() > 0) assets.put(target.asset(), leaf.amount());
        ObjectNode amount = amount(target.asset(), new ExitPlanner.Expected(new byte[0], lovelace, assets));
        ExitAction action = ExitAction.of(ExitAction.Kind.BALANCE_EXIT, target).holder(Codec.hex(found.holder()),
                Codec.hex(leaf.holderKeyHash()), suggestedRecipient(c.wallet, target, leaf)).build();
        if (blocked != null) {
            c.add(id, ExitAction.Kind.BALANCE_EXIT, target, amount, "BLOCKED", null, blocked, leaf.holderKeyHash(),
                    action);
            return;
        }
        if (found.holder().length != 28) {
            c.add(id, ExitAction.Kind.BALANCE_EXIT, target, amount, "BLOCKED", null, "the leaf's holder id is not a"
                    + " 28-byte account id", leaf.holderKeyHash(), action);
            return;
        }
        int shard = SettlementBatchV1.shardOf(GatewayIds.escapeNullifier(target.vaultId(), found.holder()));
        Optional<ShardMirror> mirror = c.mirror(target.pins(), shard);
        if (mirror.isEmpty()) {
            c.add(id, ExitAction.Kind.BALANCE_EXIT, target, amount, "BLOCKED", null, c.mirrorFailure(target.pins(),
                    shard), leaf.holderKeyHash(), action);
            return;
        }
        if (mirror.get().contains(GatewayIds.escapeNullifier(target.vaultId(), found.holder()))) return;
        c.add(id, ExitAction.Kind.BALANCE_EXIT, target, amount, "READY", null, null, leaf.holderKeyHash(), action);
    }

    /**
     * A recipient the browser may replace (B6: it supplies the one used): for a CIP-113 token the holder key's smart
     * wallet, otherwise a reported address of the holder key, else its enterprise address.
     */
    private String suggestedRecipient(WalletIdentity wallet, Deployment.Target target, ExitLeafV1 leaf) {
        int network = deployment.networkId();
        if (target.kind() == Deployment.VaultKind.CIP113 && leaf.amount().signum() > 0) {
            byte[] plb = target.pins().programmable().orElseThrow().deployment().plbHash();
            return Codec.hex(ProgrammableBackend.keySmartWallet(plb, leaf.holderKeyHash(), network));
        }
        return Codec.hex(wallet.addressOf(leaf.holderKeyHash()).orElseGet(() -> wallet.addresses().isEmpty()
                ? Codec.enterpriseKey(leaf.holderKeyHash(), network) : wallet.addresses().getFirst()));
    }

    // ------------------------------------------------------------------ refunds and forced releases

    private record Refundable(ResolvedOutput deposit, ExitPlanner.DepositVault vault, byte[] refundKey,
                              byte[] refundAddress, byte[] recordKey, Optional<byte[]> beneficiary) {
    }

    private void deposits(Context c) {
        for (Refundable r : refundables(c.wallet, c.chain.exit())) {
            String id = (c.chain.exit() ? "REFUND:" : "REFUND_RELEASED:") + Codec.outpoint(r.deposit().outpoint());
            ObjectNode amount = amount(r.deposit());
            Deployment.Target target = vaultTarget(r);
            ExitAction.Kind kind = c.chain.exit() ? ExitAction.Kind.REFUND_UNCREDITED
                    : ExitAction.Kind.REFUND_RELEASED;
            ExitAction action = ExitAction.of(kind, target).outpoint(Codec.outpoint(r.deposit().outpoint())).build();
            if (!c.covered()) {
                c.add(id, kind, target, amount, "BLOCKED", null, c.uncovered(), r.refundKey(), action);
                continue;
            }
            Optional<StateProof> record = c.source().inclusion(r.recordKey());
            Optional<DepositRecordV1> decoded = record.flatMap(p -> {
                try {
                    return Optional.of(DepositRecordV1.decode(p.value()));
                } catch (RuntimeException malformed) {
                    return Optional.empty();
                }
            });
            if (c.chain.exit()) {
                if (decoded.isPresent()) {
                    if (decoded.get().status() != DepositRecordV1.Status.UNCREDITED) continue;
                    c.add(id, kind, target, amount, "READY", null, null, r.refundKey(), action);
                } else if (c.proofs.absence(c.chain.height(), c.chain.root(), r.recordKey()).isPresent()) {
                    ExitAction absent = ExitAction.of(ExitAction.Kind.REFUND_ABSENT, target)
                            .outpoint(Codec.outpoint(r.deposit().outpoint())).build();
                    c.add(id, ExitAction.Kind.REFUND_ABSENT, target, amount, "READY", null, null, r.refundKey(),
                            absent);
                } else {
                    c.add(id, kind, target, amount, "BLOCKED", null, "no proof of the deposit's record, or of its"
                            + " absence, at the frozen root (height " + c.chain.height() + ") from this proof source",
                            r.refundKey(), action);
                }
                continue;
            }
            if (decoded.isEmpty()) {
                c.add(id, kind, target, amount, "NOT_YET", null, "the deposit has no record at the anchored root"
                        + " (height " + c.chain.height() + ") yet", r.refundKey(), action);
                continue;
            }
            DepositRecordV1 rec = decoded.get();
            if (rec.status() == DepositRecordV1.Status.UNCREDITED && rec.reason() == DepositAdmission.Reason.RELEASED) {
                c.add(id, kind, target, amount, "READY", null, null, r.refundKey(), action);
            } else if (rec.status() == DepositRecordV1.Status.UNCREDITED) {
                c.add(id, kind, target, amount, "BLOCKED", null, "the deposit is held (" + rec.reason() + "), not"
                        + " released: ask the operator to release it, or post a forced release", r.refundKey(),
                        action);
                forcedRelease(c, r, target, amount);
            }
        }
    }

    /** A held open-vault deposit whose beneficiary is a wallet account: its D18 forced release. */
    private void forcedRelease(Context c, Refundable r, Deployment.Target target, ObjectNode amount) {
        if (r.vault().kind() != Deployment.VaultKind.OPEN_LANE || r.beneficiary().isEmpty()) return;
        byte[] beneficiary = r.beneficiary().get();
        if (!c.wallet.account(beneficiary)) return;
        int network = deployment.networkId();
        Optional<byte[]> payment = c.wallet.paymentKeys().stream().filter(k -> Arrays.equals(
                WalletIdentity.paymentAccount(k, network), beneficiary)).findFirst();
        String id = "FORCED_RELEASE:" + Codec.outpoint(r.deposit().outpoint());
        String depositId = OpenVaultTxBuilder.depositId(deployment.open().orElseThrow().pins(), r.deposit()).hex();
        if (payment.isEmpty()) {
            c.add(id, ExitAction.Kind.FORCED_RELEASE, target, amount, "BLOCKED", null, "the beneficiary is a"
                    + " stake-key or rotated account: its forced request is funded from a key this wallet holds no"
                    + " outputs at", null, ExitAction.of(ExitAction.Kind.FORCED_RELEASE, target)
                    .release(Codec.hex(beneficiary), depositId, null).build());
            return;
        }
        ExitAction action = ExitAction.of(ExitAction.Kind.FORCED_RELEASE, target).release(Codec.hex(beneficiary),
                depositId, Codec.hex(payment.get())).build();
        c.add(id, ExitAction.Kind.FORCED_RELEASE, target, amount, "READY", null, null, payment.get(), action);
    }

    private Deployment.Target vaultTarget(Refundable r) {
        return switch (r.vault().kind()) {
            case DEDICATED -> deployment.dedicated(r.vault().index()).map(d -> new Deployment.Target(
                    Deployment.VaultKind.DEDICATED, d.index(), d.pins().asset(), d.pins())).orElse(null);
            case CIP113 -> deployment.cip113(r.vault().index()).map(v -> new Deployment.Target(
                    Deployment.VaultKind.CIP113, v.index(), v.pins().asset(), v.pins())).orElse(null);
            case OPEN_LANE -> r.deposit().assets().size() == 1
                    ? deployment.lane(r.deposit().assets().firstKey()).orElse(null) : null;
        };
    }

    /** The deposits at the vaults whose refund key is a wallet payment key (open vault only before exit mode). */
    private List<Refundable> refundables(WalletIdentity wallet, boolean exit) {
        List<Refundable> out = new ArrayList<>();
        int network = deployment.networkId();
        if (exit) {
            for (Deployment.Dedicated d : deployment.dedicated()) {
                for (ResolvedOutput out1 : planner.l1().outputsAt(d.pins().vaultAddress())) {
                    if (!depositShape(out1, false)) continue;
                    refundPins(out1).filter(p -> wallet.paymentKey(p.refundKeyHash())).ifPresent(p -> out.add(
                            new Refundable(out1, new ExitPlanner.DepositVault(Deployment.VaultKind.DEDICATED,
                                    d.index()), p.refundKeyHash(), p.refundAddress(),
                                    DedicatedUserExits.depositKey(d.pins(), out1), Optional.empty())));
                }
            }
            for (Deployment.Cip113 v : deployment.cip113()) {
                byte[] plb = v.pins().programmable().orElseThrow().deployment().plbHash();
                for (ResolvedOutput out1 : planner.l1().outputsAt(v.pins().vaultAddress())) {
                    if (out1.inlineDatum().isEmpty()) continue;
                    ProgrammableDepositDatumV1.depositShaped(out1.inlineDatum().get(), plb, network)
                            .filter(datum -> wallet.paymentKey(datum.refundKeyHash()))
                            .ifPresent(datum -> out.add(new Refundable(out1, new ExitPlanner.DepositVault(
                                    Deployment.VaultKind.CIP113, v.index()), datum.refundKeyHash(),
                                    datum.refundAddress(), ProgrammableUserExits.depositKey(v.pins(), out1),
                                    Optional.empty())));
                }
            }
        }
        deployment.open().ifPresent(open -> {
            for (ResolvedOutput out1 : planner.l1().outputsAt(open.pins().address())) {
                if (!depositShape(out1, true)) continue;
                refundPins(out1).filter(p -> wallet.paymentKey(p.refundKeyHash())).ifPresent(p -> {
                    Optional<byte[]> beneficiary;
                    try {
                        beneficiary = Optional.of(DepositDatumV1.decode(out1.inlineDatum().get())
                                .beneficiaryAccount());
                    } catch (RuntimeException malformed) {
                        beneficiary = Optional.empty();
                    }
                    out.add(new Refundable(out1, new ExitPlanner.DepositVault(Deployment.VaultKind.OPEN_LANE, -1),
                            p.refundKeyHash(), p.refundAddress(), OpenVaultTxBuilder.depositKey(open.pins(), out1),
                            beneficiary));
                });
            }
        });
        return out;
    }

    private static boolean depositShape(ResolvedOutput out, boolean open) {
        if (out.inlineDatum().isEmpty()) return false;
        try {
            return (open ? VaultOutputShape.classifyOpen(out.inlineDatum().get())
                    : VaultOutputShape.classify(out.inlineDatum().get())) == VaultOutputShape.DEPOSIT;
        } catch (RuntimeException malformed) {
            return false;
        }
    }

    private static Optional<OpenVaultTxBuilder.RefundPins> refundPins(ResolvedOutput out) {
        try {
            return Optional.of(OpenVaultTxBuilder.refundPins(out.inlineDatum().orElseThrow()));
        } catch (RuntimeException noRefund) {
            return Optional.empty();
        }
    }

    // ------------------------------------------------------------------ maintenance

    /**
     * The maintenance anyone may run, per vault and lane (the manifest's and those found in the open vault's
     * custody). Its card carries no payout: {@code amount} is null and {@code detail} counts what it acts on
     * ({@code {deposits}} to accept, {@code {outputs}} to consolidate).
     */
    private void maintenance(Context c) {
        for (Deployment.Target target : c.targets()) {
            VaultPins pins = target.pins();
            if (c.covered()) {
                try {
                    List<ResolvedOutput> credited = planner.credited(target, c.source(), AcceptTxBuilder.MAX_PROVED,
                            c.outputsAt(pins.vaultAddress()));
                    if (!credited.isEmpty()) {
                        c.add("ACCEPT_PROVED:" + target.vaultId().hex(), ExitAction.Kind.ACCEPT_PROVED, target, null,
                                "READY", null, null, null, ExitAction.of(ExitAction.Kind.ACCEPT_PROVED, target)
                                        .build()).putObject("detail").put("deposits", credited.size());
                    }
                } catch (RuntimeException unavailable) {
                    // Maintenance is offered when it can be shown; a failed read omits it.
                }
            }
            if (c.chain.exit()) {
                long accepted = c.outputsAt(pins.vaultAddress()).stream()
                        .filter(out -> PayoutTxBuilder.accepted(out, pins)).count();
                if (accepted >= 2) {
                    c.add("CONSOLIDATE:" + target.vaultId().hex(), ExitAction.Kind.CONSOLIDATE, target, null, "READY",
                            null, null, null, ExitAction.of(ExitAction.Kind.CONSOLIDATE, target)
                                    .maxInputs((int) Math.min(8, accepted)).build())
                            .putObject("detail").put("outputs", accepted);
                }
            }
        }
    }

    private void enterExitMode(Context c) {
        for (JsonNode trigger : triggers(c.chain, c.proofs, Optional.of(c.wallet))) {
            if (trigger.path("recorded").asBoolean(false)) continue;
            String name = trigger.path("name").asText();
            String request = trigger.path("request").asText(null);
            if (name.equals("censored") && request == null) continue;
            ExitAction action = ExitAction.of(ExitAction.Kind.ENTER_EXIT_MODE, null).trigger(name, request).build();
            String id = "ENTER_EXIT_MODE:" + name + (request == null ? "" : ":" + request);
            boolean satisfied = trigger.path("satisfied").asBoolean(false);
            Long ready = trigger.hasNonNull("readyAtMs") ? trigger.get("readyAtMs").asLong() - c.lead : null;
            String state = satisfied ? "READY" : ready != null ? "NOT_YET" : "BLOCKED";
            c.add(id, ExitAction.Kind.ENTER_EXIT_MODE, null, null, state, satisfied ? null : ready,
                    satisfied ? null : trigger.path("reason").asText(null), null, action);
        }
    }

    private void forcedBurns(Context c) {
        var pins = deployment.forcedPins();
        for (ResolvedOutput request : planner.l1().outputsAt(pins.inboxAddress())) {
            Optional<ForcedWithdrawalDatumV1> datum = request.inlineDatum().flatMap(ForcedWithdrawalDatumV1::decode);
            if (datum.isEmpty() || !c.wallet.paymentKey(datum.get().requesterKeyHash())) continue;
            Hash32 requestId;
            try {
                requestId = EnterExitMode.requestId(deployment.exitPins(), request);
            } catch (RuntimeException notARequest) {
                continue;
            }
            String id = "FORCED_BURN:" + requestId.hex();
            ExitAction action = ExitAction.of(ExitAction.Kind.FORCED_BURN, null).requestId(requestId.hex()).build();
            ObjectNode amount = burnRefund(request, pins.inboxPolicyId());
            if (c.chain.exit()) {
                c.add(id, ExitAction.Kind.FORCED_BURN, null, amount, "READY", null, null, null, action);
            } else if (!c.covered()) {
                c.add(id, ExitAction.Kind.FORCED_BURN, null, amount, "BLOCKED", null, c.uncovered(), null, action);
            } else if (c.source().inclusion(pins.forcedKey(requestId)).isPresent()) {
                c.add(id, ExitAction.Kind.FORCED_BURN, null, amount, "READY", null, null, null, action);
            } else {
                long deadline = saturatedAdd(datum.get().postedAtMs(), deployment.exitPins().forcedDeadlineMs());
                c.add(id, ExitAction.Kind.FORCED_BURN, null, amount, "NOT_YET", null, "the request is not recorded"
                        + " under the live anchor yet (the ledger has until " + java.time.Instant.ofEpochMilli(deadline)
                        + "; if it never records it, the request is censored: enter exit mode)", null, action);
            }
        }
    }

    // ------------------------------------------------------------------ amounts

    /** {@code {unit, quantity, lovelace}} of a payout in {@code asset}'s vault. */
    static ObjectNode amount(AssetId asset, ExitPlanner.Expected value) {
        ObjectNode amount = ExitPlanner.JSON.createObjectNode();
        amount.put("unit", Codec.unit(asset));
        amount.put("quantity", asset.isAda() ? value.lovelace().toString()
                : value.assets().getOrDefault(asset, BigInteger.ZERO).toString());
        amount.put("lovelace", value.lovelace().toString());
        return amount;
    }

    /** {@code {unit, quantity, lovelace, assets}} of a whole output (a refund, a forced request). */
    static ObjectNode amount(ResolvedOutput out) {
        ObjectNode amount = ExitPlanner.JSON.createObjectNode();
        if (out.assets().size() == 1) {
            amount.put("unit", Codec.unit(out.assets().firstKey()));
            amount.put("quantity", out.assets().firstEntry().getValue().toString());
        } else {
            amount.put("unit", "lovelace");
            amount.put("quantity", out.lovelace().toString());
        }
        amount.put("lovelace", out.lovelace().toString());
        ArrayNode assets = amount.putArray("assets");
        out.assets().forEach((asset, quantity) -> assets.addObject().put("unit", Codec.unit(asset))
                .put("quantity", quantity.toString()));
        return amount;
    }

    /**
     * What a forced request's burn returns, {@code {unit: "lovelace", quantity, lovelace, assets}}: the request
     * output's lovelace, and in {@code assets} every token it carries except its inbox tokens, which the burn
     * destroys. The browser requires a payout of at least this lovelace and every listed token.
     */
    static ObjectNode burnRefund(ResolvedOutput request, byte[] inboxPolicyId) {
        ObjectNode amount = ExitPlanner.JSON.createObjectNode();
        amount.put("unit", "lovelace");
        amount.put("quantity", request.lovelace().toString());
        amount.put("lovelace", request.lovelace().toString());
        ArrayNode assets = amount.putArray("assets");
        request.assets().forEach((asset, quantity) -> {
            if (!Arrays.equals(asset.policyId(), inboxPolicyId)) {
                assets.addObject().put("unit", Codec.unit(asset)).put("quantity", quantity.toString());
            }
        });
        return amount;
    }

    static long saturatedAdd(long left, long right) {
        long sum = left + right;
        return ((left ^ sum) & (right ^ sum)) < 0 ? Long.MAX_VALUE : sum;
    }
}
