package org.yanoproject.x.assetpayments.ledger;

import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.ControlRecords;
import org.yanoproject.x.assetpayments.contracts.KycAttestationV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assetpayments.contracts.PaymentsMessageV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords.AccountRecordV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords.ReceiptV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords.RegistryEntryV1;
import org.yanoproject.x.assets.contracts.AssetAccounts;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.DepositAdmission;
import org.yanoproject.x.assets.contracts.DepositRecordV1;
import org.yanoproject.x.assets.contracts.ExitLeafV1;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.Quantities;
import org.yanoproject.x.framework.api.appchain.AdmissionContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachine.AdmissionResult;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.codec.MessageCodec;
import org.yanoproject.x.framework.api.appchain.replay.ReplayWindow;
import org.yanoproject.x.framework.api.appchain.transition.AfterCommitEvents;
import org.yanoproject.x.framework.api.appchain.transition.CommandDescriptor;
import org.yanoproject.x.framework.api.appchain.transition.ConfigurationDescriptor;
import org.yanoproject.x.framework.api.appchain.transition.EventDescriptor;
import org.yanoproject.x.framework.api.appchain.transition.RuleFact;
import org.yanoproject.x.framework.api.appchain.transition.RuleValueView;
import org.yanoproject.x.framework.api.appchain.transition.StateMutation;
import org.yanoproject.x.framework.api.appchain.transition.TransitionContext;
import org.yanoproject.x.framework.api.appchain.transition.TransitionDecision;
import org.yanoproject.x.framework.api.appchain.transition.TransitionEvent;
import org.yanoproject.x.framework.api.appchain.transition.TransitionKernel;
import org.yanoproject.x.framework.api.appchain.transition.TransitionPlan;
import org.yanoproject.x.framework.api.appchain.transition.TransitionScalars;
import org.yanoproject.x.walletauth.CardanoCredential;
import org.yanoproject.x.walletauth.CoseSign1Verifier;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.SessionGrantV1;
import org.yanoproject.x.walletauth.WalletAuthException;
import org.yanoproject.x.walletauth.WalletAuthorizer;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * ADR-066 D7: the payments kernel. It decides one user intent ({@code Owner}, {@code Session} or {@code Rotation}
 * envelope of {@link PaymentsMessageV1}) into a {@link TransitionDecision}; nothing else of the ledger is a kernel
 * command. The standalone {@link AssetPaymentsStateMachine} runs every intent through the same decision, so a chain
 * configured with {@code state-machine=asset-payments} keeps its state roots, receipts and effects (I63; ADR-059 r28
 * moved receipts from state to outcome records, checked by its own parity comparison).
 *
 * <p><b>Facts.</b> {@link #facts} authenticates the intent against the component view it is given (the owner's
 * CIP-8 signature, the session key's signature with its grant, or both signatures of an owner rotation; expiry
 * against the block timestamp only), decides it against that view through a write buffer that never reaches it, and
 * keeps the decision and the verified rule facts. The facts are immutable, so {@link #decide} is a pure function of
 * the command, the context and the facts.
 *
 * <p><b>Decision.</b> An authenticated, unused intent that passes every business check is {@code Approved} with one
 * plan: its writes as mutations and the {@code ACCEPTED} receipt as the plan's one outcome record
 * ({@link TransitionPlan#outcomes()}, ADR-059 r28: never a state write). Every business refusal, the ADR-066 freeze,
 * hold, pause and KYC refusals among them, is {@code Rejected(code)}; the receipt's asset and amount
 * ({@code Result.about}) ride beside it in {@link Decided}, and the standalone driver emits the {@code REJECTED}
 * receipt. Replay protection rests on the intents' replay window alone ({@link AssetPaymentsContract#intentWindow},
 * ADR-071 D6). The standalone driver records the intent in the window once its writes are merged, and closes the
 * window once per block. In a composite the plan carries the window itself: its marker as the plan's only
 * consumption, and the window's bucket, meta and sweep as mutations, so the window opens and closes once per
 * committing intent (ADR-071 D6, plan-carried windows). In a composite a rejection rejects the cascade and consumes
 * nothing, so the intent stays submittable until its {@code notAfterMs}. An intent that does not authenticate or was
 * already used is rejected and writes nothing in either mode.
 *
 * <p><b>Component mode.</b> The kernel {@link AssetPaymentsStateMachine#transitionKernel()} returns also refuses an
 * amount above 2^63-1 with {@code AMOUNT_UNREPRESENTABLE} at admission, so no rule sees a narrowed value; the driver's
 * kernel does not, so standalone parity holds above 2^63-1 (D8).
 *
 * <p>A failure of the state store is never a decision: it escapes as the store's own exception and fails the block.
 */
final class AssetPaymentsKernel implements TransitionKernel<PaymentsMessageV1, AssetPaymentsKernel.Facts> {
    static final String AMOUNT_UNREPRESENTABLE = "AMOUNT_UNREPRESENTABLE";
    /** An unexpected failure while deciding: nothing of the intent is written (the standalone driver drops it). */
    static final String INTENT_FAILED = "INTENT_FAILED";
    private static final BigInteger MAX_INT64 = BigInteger.valueOf(Long.MAX_VALUE);
    private static final AssetAccounts KEYS = new AssetAccounts(AssetPaymentsContract.PREFIX,
            new AssetAccounts.Store() {
                @Override public Optional<byte[]> get(byte[] key) { return Optional.empty(); }
                @Override public void put(byte[] key, byte[] value) { throw new IllegalStateException("keys only"); }
                @Override public void delete(byte[] key) { throw new IllegalStateException("keys only"); }
            });

    private final AssetPaymentsStateMachine ledger;
    private final AssetPaymentsSettings settings;
    private final WalletAuthorizer authorizer;
    /** ADR-071 D6: the intents' replay window ({@code maxSpan = max-intent-ttl-ms}). */
    private final ReplayWindow window;
    private final boolean componentMode;
    private final Dropped dropped;

    /** Node-local diagnostics for an intent whose decision failed unexpectedly: logged and counted, never consensus. */
    @FunctionalInterface
    interface Dropped {
        void dropped(long height, RuntimeException failure);
    }

    AssetPaymentsKernel(AssetPaymentsStateMachine ledger, AssetPaymentsSettings settings, WalletAuthorizer authorizer,
                        boolean componentMode, Dropped dropped) {
        this.ledger = ledger;
        this.settings = settings;
        this.authorizer = authorizer;
        this.window = AssetPaymentsContract.intentWindow(settings.maxIntentTtlMs());
        this.componentMode = componentMode;
        this.dropped = dropped;
    }

    // ------------------------------------------------------------------ admission

    /**
     * D8, component mode: an amount above 2^63-1 is refused {@code AMOUNT_UNREPRESENTABLE} here, before any admission
     * rule reads the facts (031.3 §1.5), so no rule ever sees a narrowed value. The amount is read from the signed
     * envelope without verifying it; the signature is verified when the facts are established. The standalone
     * driver's kernel admits every amount, so standalone parity holds above 2^63-1.
     */
    @Override
    public AdmissionResult admit(PaymentsMessageV1 command) {
        if (!componentMode) return AdmissionResult.accept();
        return unverifiedAmount(command).filter(amount -> amount.compareTo(MAX_INT64) > 0).isPresent()
                ? AdmissionResult.reject(AMOUNT_UNREPRESENTABLE) : AdmissionResult.accept();
    }

    private static Optional<BigInteger> unverifiedAmount(PaymentsMessageV1 message) {
        try {
            IntentEnvelopeV1 decoded = IntentEnvelopeV1.decode(unverifiedEnvelope(message));
            return amount(decoded.action(), decoded.body());
        } catch (RuntimeException malformed) {
            return Optional.empty(); // the facts refuse it
        }
    }

    /** The intent envelope's bytes, read without verifying any signature. */
    private static byte[] unverifiedEnvelope(PaymentsMessageV1 message) {
        return switch (message) {
            case PaymentsMessageV1.Owner owner -> CoseSign1Verifier.unverifiedPayload(owner.coseSign1());
            case PaymentsMessageV1.Session session -> session.envelope();
            case PaymentsMessageV1.Rotation rotation -> CoseSign1Verifier.unverifiedPayload(rotation.currentSign1());
        };
    }

    /**
     * ADR-059 §7 framework addition 16, on a composite's ingress: the stateless checks, then the intent's admission
     * against this component's committed view and the committed tip's timestamp ({@link #admitIntent}).
     */
    @Override
    public AdmissionResult admit(PaymentsMessageV1 command, AdmissionContext context) {
        AdmissionResult stateless = admit(command);
        return stateless.isAccepted() ? admitIntent(command, context) : stateless;
    }

    /**
     * Advisory admission of one intent (D14, r28), standalone and on a composite's ingress: authenticated against the
     * committed view (signatures, owner and grant, without the clock), then refused {@code EXPIRED} only when the
     * committed tip's timestamp is past the {@code notAfterMs} of the envelope that authentication returned, and
     * {@code REPLAYED} while its replay-window marker exists. The TTL cap is not checked here: on an idle chain the tip
     * is old, so it would refuse every fresh intent; {@code apply} checks it against the block's timestamp. A failed
     * read of the committed state escapes, so the message stays in the pool for a later block.
     */
    AdmissionResult admitIntent(PaymentsMessageV1 message, AdmissionContext admission) {
        try {
            AssetAccounts.Store store = StagedStore.guarded(StagedStore.readOnly(admission.committedState()));
            WalletAuthorizer.Authorized authorized = authorize(message, store, Long.MAX_VALUE / 4, false);
            if (admission.tipTimestampMs() > authorized.envelope().notAfterMs()) {
                return AdmissionResult.reject("EXPIRED");
            }
            if (store.get(window.markerKey(authorized.intentId().bytes())).isPresent()) {
                return AdmissionResult.reject("REPLAYED");
            }
            return AdmissionResult.accept();
        } catch (StagedStore.StoreFailure failure) {
            throw failure.original();
        } catch (WalletAuthException unauthenticated) {
            return AdmissionResult.reject("UNAUTHENTICATED");
        } catch (RuntimeException invalid) {
            return AdmissionResult.reject("INVALID_INTENT");
        }
    }

    // ------------------------------------------------------------------ facts

    /**
     * One intent's immutable facts: its whole decision, established in {@link #facts} against the view given there,
     * and its verified rule facts. {@link #decide} is a pure function of the facts: a later change to the view
     * cannot change the decision.
     */
    static final class Facts {
        private final Decided decided;
        private final Map<String, Object> ruleFacts;

        private Facts(Decided decided, Map<String, Object> ruleFacts) {
            this.decided = decided;
            this.ruleFacts = Map.copyOf(ruleFacts);
        }

        Decided decided() {
            return decided;
        }
    }

    /**
     * Authenticates and decides {@code message} at {@code context}'s height and block time against {@code state},
     * which must be read-only and guarded ({@link StagedStore#guarded}): a {@link StagedStore.StoreFailure} escapes,
     * every other failure to authenticate means the intent does not authenticate. Pure: the decision reads the view
     * through a write buffer.
     */
    Facts evaluate(PaymentsMessageV1 message, TransitionContext context, AssetAccounts.Store state) {
        WalletAuthorizer.Authorized authorized;
        try {
            authorized = authorize(message, state, context.timestamp(), true);
        } catch (StagedStore.StoreFailure failure) {
            throw failure; // a failed account or grant read is the store's, never an unauthenticated intent
        } catch (RuntimeException unauthenticated) {
            return new Facts(Decided.nothing(Disposition.UNAUTHENTICATED, "UNAUTHENTICATED", Optional.empty()),
                    Map.of());
        }
        return new Facts(decideIntent(context, authorized, state), ruleFacts(authorized, state));
    }

    /**
     * The facts of one execution. An unexpected decision failure is logged and counted here, once per execution, as
     * node-local diagnostics (as the standalone driver drops it); {@link #decide} only returns the stored decision.
     */
    @Override
    public Facts facts(PaymentsMessageV1 command, TransitionContext context, AppStateReader state) {
        Facts facts;
        try {
            facts = evaluate(command, context, StagedStore.guarded(StagedStore.readOnly(state)));
        } catch (StagedStore.StoreFailure failure) {
            throw failure.original();
        }
        if (facts.decided.disposition() == Disposition.FAILED) {
            dropped.dropped(context.height(), facts.decided.failure().orElseThrow());
        }
        return facts;
    }

    // ------------------------------------------------------------------ decision

    /** How an intent was decided, for the standalone driver and its diagnostics. */
    enum Disposition {
        /** Approved: the plan holds every write and the {@code ACCEPTED} receipt; in a composite, the window. */
        ACCEPTED,
        /** A business refusal of an authenticated, unused intent: standalone, it consumes and emits a receipt. */
        REFUSED,
        /** Not authenticated, expired, past the TTL cap or malformed: nothing is written. */
        UNAUTHENTICATED,
        /** Already used (its window marker exists): nothing is written and no second receipt is emitted. */
        REPLAYED,
        /** An unexpected failure while deciding: nothing is written. */
        FAILED
    }

    /**
     * A decision with what the standalone driver needs beside it: for a refusal, the receipt's asset and amount
     * ({@code Result.about}); for an unexpected failure, the exception.
     */
    record Decided(TransitionDecision decision, Disposition disposition,
                   Optional<WalletAuthorizer.Authorized> authorized, Optional<AssetId> asset, BigInteger amount,
                   Optional<RuntimeException> failure) {
        String code() {
            return decision instanceof TransitionDecision.Rejected rejected ? rejected.rejection().code() : "";
        }

        static Decided nothing(Disposition disposition, String code, Optional<WalletAuthorizer.Authorized> authorized) {
            return new Decided(TransitionDecision.reject(code, ""), disposition, authorized, Optional.empty(),
                    BigInteger.ZERO, Optional.empty());
        }
    }

    /**
     * The decision the facts hold, without side effects: calling it again returns the same decision. An unexpected
     * failure is rejected {@code INTENT_FAILED}, and nothing of the intent is written.
     */
    @Override
    public TransitionDecision decide(PaymentsMessageV1 command, TransitionContext context, Facts facts) {
        return facts.decided.decision();
    }

    /**
     * Decides one authenticated intent at {@code context}'s height and block time against {@code state}; a
     * {@link StagedStore.StoreFailure} escapes. The replay check reads only the intent's replay-window marker (ADR-071
     * D6): a marker is swept only once every later block refuses the intent as expired. The standalone plan holds no
     * window write: the driver records the intent in the block's window when it merges the intent ({@link
     * AssetPaymentsStateMachine#mergeIntent}). In a composite the plan carries the window ({@link #recordInWindow}).
     */
    private Decided decideIntent(TransitionContext context, WalletAuthorizer.Authorized authorized,
                                 AssetAccounts.Store state) {
        Optional<WalletAuthorizer.Authorized> verified = Optional.of(authorized);
        Hash32 intentId = authorized.intentId();
        if (state.get(window.markerKey(intentId.bytes())).isPresent()) {
            return Decided.nothing(Disposition.REPLAYED, "REPLAYED", verified);
        }
        IntentEnvelopeV1 envelope = authorized.envelope();
        try {
            StagedStore action = new StagedStore(state);
            Result result;
            try {
                result = execute(action, authorized, context.height(), context.timestamp());
            } catch (WalletAuthException | IllegalArgumentException | ArithmeticException invalid) {
                result = Result.rejected("INVALID_COMMAND");
            }
            if (!result.rejection().isEmpty()) {
                return new Decided(TransitionDecision.reject(result.rejection(), ""), Disposition.REFUSED, verified,
                        result.asset(), result.amount(), Optional.empty());
            }
            List<StateMutation> mutations = new ArrayList<>(action.mutations());
            List<StateMutation> consumptions = new ArrayList<>();
            if (componentMode) {
                Optional<Decided> refused = recordInWindow(context, authorized, action, mutations, consumptions);
                if (refused.isPresent()) return refused.get();
            }
            byte[] receipt = new ReceiptV1(intentId, envelope.accountId(), envelope.action(), result.asset(),
                    result.amount(), PaymentsRecords.Outcome.ACCEPTED, "", context.height()).encode();
            TransitionPlan plan = new TransitionPlan(mutations, List.of(), consumptions, List.of(),
                    componentMode ? intentEvents(authorized, action, result) : List.of(),
                    List.of(new TransitionPlan.Outcome(intentId.bytes(), receipt)));
            return new Decided(TransitionDecision.approve(plan), Disposition.ACCEPTED, verified, result.asset(),
                    result.amount(), Optional.empty());
        } catch (StagedStore.StoreFailure failure) {
            throw failure;
        } catch (RuntimeException unexpected) {
            // Deterministic on every member; nothing of this intent is written and the chain continues.
            return new Decided(TransitionDecision.reject(INTENT_FAILED, ""), Disposition.FAILED, verified,
                    Optional.empty(), BigInteger.ZERO, Optional.of(unexpected));
        }
    }

    /**
     * ADR-071 D6, a plan-carried window (composite mode): once the intent's writes are final in {@code action}, opens
     * the window at the block's timestamp over them, records the intent and closes it, so the window's writes commit
     * only with this plan. The marker becomes the plan's one consumption; the bucket, the meta and the sweep's deletes
     * join the mutations. The window refuses only what the authorizer already refused, so a refusal here maps to the
     * same answers: {@code REPLAYED} for a marker, and {@code EXPIRED} or {@code TOO_FAR} to the intent-TTL refusal,
     * {@code UNAUTHENTICATED}.
     */
    private Optional<Decided> recordInWindow(TransitionContext context, WalletAuthorizer.Authorized authorized,
                                             StagedStore action, List<StateMutation> mutations,
                                             List<StateMutation> consumptions) {
        StagedStore recorded = new StagedStore(action);
        ReplayWindow.BlockWork work = window.open(StagedStore.window(recorded), context.timestamp());
        ReplayWindow.Admission admission = work.insert(authorized.intentId().bytes(),
                authorized.envelope().notAfterMs());
        switch (admission) {
            case ADMITTED -> { }
            case REPLAYED -> {
                return Optional.of(Decided.nothing(Disposition.REPLAYED, "REPLAYED", Optional.of(authorized)));
            }
            case EXPIRED, TOO_FAR -> {
                return Optional.of(Decided.nothing(Disposition.UNAUTHENTICATED, "UNAUTHENTICATED",
                        Optional.of(authorized)));
            }
        }
        work.close();
        byte[] marker = window.markerKey(authorized.intentId().bytes());
        for (StateMutation write : recorded.mutations()) {
            (Arrays.equals(write.key(), marker) ? consumptions : mutations).add(write);
        }
        return Optional.empty();
    }

    /**
     * The {@code REJECTED} receipt of a standalone business refusal, with the asset and amount it is about, as the
     * outcome record the driver emits under the intent id (ADR-059 D14, r28).
     */
    TransitionPlan.Outcome refusalReceipt(Decided decided, long height) {
        if (decided.disposition() != Disposition.REFUSED) throw new IllegalArgumentException("not a refusal");
        WalletAuthorizer.Authorized authorized = decided.authorized().orElseThrow();
        IntentEnvelopeV1 envelope = authorized.envelope();
        return new TransitionPlan.Outcome(authorized.intentId().bytes(), new ReceiptV1(authorized.intentId(),
                envelope.accountId(), envelope.action(), decided.asset(), decided.amount(),
                PaymentsRecords.Outcome.REJECTED, decided.code(), height).encode());
    }

    /** ADR-071 D6: the intents' replay window this kernel checks and records into. */
    ReplayWindow window() {
        return window;
    }

    // ------------------------------------------------------------------ the intents (D13, D14)

    record Result(String rejection, Optional<AssetId> asset, BigInteger amount) {
        static Result accepted() {
            return new Result("", Optional.empty(), BigInteger.ZERO);
        }

        static Result rejected(String reason) {
            return new Result(reason, Optional.empty(), BigInteger.ZERO);
        }

        Result about(AssetId asset, BigInteger amount) {
            return new Result(rejection, Optional.of(asset), amount);
        }
    }

    WalletAuthorizer.Authorized authorize(PaymentsMessageV1 message, AssetAccounts.Store state,
                                                  long blockTimeMs, boolean checkClock) {
        WalletAuthorizer.OwnerLookup owners = accountId -> account(state, accountId).map(record ->
                new CardanoCredential(CardanoCredential.Kind.values()[record.credentialKind()], record.keyHash(),
                        settings.addressNetworkId()));
        WalletAuthorizer.GrantLookup grants = grantId ->
                state.get(AssetPaymentsContract.grantKey(grantId)).map(SessionGrantV1::decode);
        WalletAuthorizer auth = checkClock ? authorizer : new WalletAuthorizer(settings.intentDomain(), Long.MAX_VALUE);
        long time = checkClock ? blockTimeMs : 0;
        WalletAuthorizer.Authorized authorized = switch (message) {
            case PaymentsMessageV1.Owner owner -> auth.authorizeOwner(owner.coseSign1(), owner.coseKey(), owners, time);
            case PaymentsMessageV1.Session session ->
                    auth.authorizeSession(session.envelope(), session.signature(), grants, time);
            case PaymentsMessageV1.Rotation rotation -> auth.authorizeRotation(rotation.currentSign1(),
                    rotation.currentKey(), rotation.newSign1(), rotation.newKey(), owners, time);
        };
        if (!supported(authorized.envelope().action())) {
            throw new WalletAuthException("action is not supported by this ledger");
        }
        return authorized;
    }

    private Result execute(StagedStore state, WalletAuthorizer.Authorized authorized, long height,
                           long blockTimeMs) {
        IntentEnvelopeV1 envelope = authorized.envelope();
        byte[] accountId = envelope.accountId();
        // ADR-065 D16, 059-D8g §3: once exit mode is recorded, every intent, reservation and credit is refused.
        if (frozen(state)) return Result.rejected("EXIT_MODE");
        return switch (envelope.action()) {
            case WalletAuthorizer.REGISTER_ACCOUNT -> registerAccount(state, authorized, height);
            case WalletAuthorizer.AUTHORIZE_SESSION -> authorizeSession(state, authorized, blockTimeMs);
            case WalletAuthorizer.REVOKE_SESSION -> revokeSession(state, accountId, envelope.body());
            case WalletAuthorizer.ROTATE_OWNER -> rotateOwner(state, authorized);
            case AssetPaymentsContract.TRANSFER -> transfer(state, authorized, blockTimeMs);
            case AssetPaymentsContract.REQUEST_WITHDRAWAL -> requestWithdrawal(state, authorized, height, blockTimeMs);
            case AssetPaymentsContract.CLAIM_DEPOSIT -> claimDeposit(state, authorized, height);
            case AssetPaymentsContract.RELEASE_DEPOSIT -> releaseDeposit(state, authorized, height);
            default -> Result.rejected("UNSUPPORTED_ACTION");
        };
    }

    private Result registerAccount(StagedStore state, WalletAuthorizer.Authorized authorized, long height) {
        if (!PaymentsBodies.isEmpty(authorized.envelope().body())) return Result.rejected("BAD_BODY");
        byte[] accountId = authorized.envelope().accountId();
        if (account(state, accountId).isPresent()) return Result.accepted(); // idempotent for its owner
        CardanoCredential owner = authorized.owner().orElseThrow();
        state.put(AssetPaymentsContract.accountKey(accountId),
                new AccountRecordV1(owner.kind().code(), owner.keyHash(), height, 0, List.of()).encode());
        return Result.accepted();
    }

    private Result authorizeSession(StagedStore state, WalletAuthorizer.Authorized authorized, long blockTimeMs) {
        PaymentsBodies.AuthorizeSession body;
        try {
            body = PaymentsBodies.AuthorizeSession.decode(authorized.envelope().body());
        } catch (IllegalArgumentException invalid) {
            return Result.rejected("BAD_BODY");
        }
        if (!AssetPaymentsContract.SESSION_ACTIONS.containsAll(body.actions())) {
            return Result.rejected("ACTION_NOT_DELEGABLE");
        }
        for (SessionGrantV1.Limit limit : body.limits()) {
            if (registry(state, limit.vaultId()).isEmpty()) return Result.rejected("UNKNOWN_VAULT");
        }
        if (body.notAfterMs() < blockTimeMs) return Result.rejected("GRANT_EXPIRED");
        byte[] accountId = authorized.envelope().accountId();
        AccountRecordV1 account = pruneExpiredGrants(state, account(state, accountId).orElseThrow(), accountId,
                blockTimeMs);
        if (account.grants().size() >= AssetPaymentsContract.MAX_GRANTS_PER_ACCOUNT) {
            return Result.rejected("TOO_MANY_GRANTS");
        }
        Hash32 grantId = authorized.intentId();
        SessionGrantV1 grant = new SessionGrantV1(grantId, accountId, body.sessionKey(), body.actions(),
                body.limits(), body.recipients(), body.notAfterMs());
        state.put(AssetPaymentsContract.grantKey(grantId), grant.encode());
        List<Hash32> grants = new ArrayList<>(account.grants());
        grants.add(grantId);
        state.put(AssetPaymentsContract.accountKey(accountId), account.withGrants(grants).encode());
        return Result.accepted();
    }

    /**
     * Drops the account's grants that expired before {@code blockTimeMs} (the block timestamp, the
     * only clock), with their usage counters, in the account's own grant order, so an expired grant
     * never holds one of the {@link AssetPaymentsContract#MAX_GRANTS_PER_ACCOUNT} slots. Such a grant
     * can no longer authorize anything ({@link SessionGrantV1#checkPayment} uses the same bound). The
     * writes land in the action's staged store, so they persist only if the new grant is accepted.
     */
    private AccountRecordV1 pruneExpiredGrants(StagedStore state, AccountRecordV1 account, byte[] accountId,
                                               long blockTimeMs) {
        List<Hash32> live = new ArrayList<>();
        for (Hash32 grantId : account.grants()) {
            Optional<SessionGrantV1> grant = state.get(AssetPaymentsContract.grantKey(grantId))
                    .map(SessionGrantV1::decode);
            if (grant.isEmpty()) continue; // no grant record: the id authorizes nothing
            if (grant.get().notAfterMs() < blockTimeMs) {
                deleteGrant(state, grant.get());
            } else {
                live.add(grantId);
            }
        }
        if (live.size() == account.grants().size()) return account;
        AccountRecordV1 pruned = account.withGrants(live);
        state.put(AssetPaymentsContract.accountKey(accountId), pruned.encode());
        return pruned;
    }

    private Result revokeSession(StagedStore state, byte[] accountId, byte[] body) {
        Hash32 grantId;
        try {
            grantId = PaymentsBodies.RevokeSession.decode(body).grantId();
        } catch (IllegalArgumentException invalid) {
            return Result.rejected("BAD_BODY");
        }
        Optional<SessionGrantV1> grant = state.get(AssetPaymentsContract.grantKey(grantId)).map(SessionGrantV1::decode);
        if (grant.isEmpty() || !Arrays.equals(grant.get().accountId(), accountId)) {
            return Result.rejected("UNKNOWN_GRANT");
        }
        AccountRecordV1 account = account(state, accountId).orElseThrow();
        deleteGrant(state, grant.get());
        state.put(AssetPaymentsContract.accountKey(accountId), account.withGrants(
                account.grants().stream().filter(id -> !id.equals(grantId)).toList()).encode());
        return Result.accepted();
    }

    /** D14a: replace the owner, rewrite the key in every exit leaf, revoke every grant. */
    private Result rotateOwner(StagedStore state, WalletAuthorizer.Authorized authorized) {
        byte[] accountId = authorized.envelope().accountId();
        AccountRecordV1 account = account(state, accountId).orElseThrow();
        CardanoCredential next = authorized.owner().orElseThrow();
        if (next.kind().code() == account.credentialKind() && Arrays.equals(next.keyHash(), account.keyHash())) {
            return Result.rejected("SAME_OWNER");
        }
        for (Hash32 grantId : account.grants()) {
            state.get(AssetPaymentsContract.grantKey(grantId)).map(SessionGrantV1::decode)
                    .ifPresent(grant -> deleteGrant(state, grant));
        }
        AssetAccounts accounts = new AssetAccounts(AssetPaymentsContract.PREFIX, state);
        for (Hash32 vaultId : vaultIds(state)) {
            accounts.rotateHolderKey(vaultId, accountId, next.keyHash());
        }
        state.put(AssetPaymentsContract.accountKey(accountId), new AccountRecordV1(next.kind().code(), next.keyHash(),
                account.createdHeight(), account.rotations() + 1, List.of()).encode());
        return Result.accepted();
    }

    private Result transfer(StagedStore state, WalletAuthorizer.Authorized authorized, long blockTimeMs) {
        PaymentsBodies.Transfer body;
        try {
            body = PaymentsBodies.Transfer.decode(authorized.envelope().body());
        } catch (IllegalArgumentException invalid) {
            return Result.rejected("BAD_BODY");
        }
        Optional<RegistryEntryV1> entry = resolve(state, body.asset());
        if (entry.isEmpty()) return Result.rejected("UNKNOWN_ASSET").about(body.asset(), body.amount());
        Hash32 vaultId = entry.get().vaultId();
        if (!entry.get().status().transfersEnabled()) {
            return Result.rejected("TRANSFERS_PAUSED").about(body.asset(), body.amount());
        }
        byte[] from = authorized.envelope().accountId();
        byte[] to = body.toAccount();
        if (Arrays.equals(from, to)) return Result.rejected("SELF_TRANSFER").about(body.asset(), body.amount());
        Optional<AccountRecordV1> recipient = account(state, to);
        if (recipient.isEmpty()) return Result.rejected("UNKNOWN_RECIPIENT").about(body.asset(), body.amount());
        // ADR-066 D4, D5a, D6: an issuer pause, a hold or a freeze of either side refuses the transfer.
        String control = AssetControls.transferRefusal(state, vaultId, from, to, blockTimeMs);
        if (control != null) return Result.rejected(control).about(body.asset(), body.amount());
        if (authorized.grant().isPresent()) {
            SessionGrantV1 grant = authorized.grant().get();
            byte[] usageKey = AssetPaymentsContract.usageKey(grant.grantId(), vaultId);
            BigInteger used = state.get(usageKey).map(PaymentsRecords::decodeAmount).orElse(BigInteger.ZERO);
            try {
                grant.checkPayment(AssetPaymentsContract.TRANSFER, vaultId, body.amount(), used, to, blockTimeMs);
            } catch (WalletAuthException limit) {
                return Result.rejected("SESSION_LIMIT").about(body.asset(), body.amount());
            }
            state.put(usageKey, PaymentsRecords.encodeAmount(Quantities.addU64(used, body.amount(), "usage")));
        }
        AssetAccounts accounts = new AssetAccounts(AssetPaymentsContract.PREFIX, state);
        BigInteger available = accounts.balance(vaultId, from).map(ExitLeafV1::amount).orElse(BigInteger.ZERO);
        if (available.compareTo(body.amount()) < 0) {
            return Result.rejected("INSUFFICIENT_BALANCE").about(body.asset(), body.amount());
        }
        BigInteger received = accounts.balance(vaultId, to).map(ExitLeafV1::amount).orElse(BigInteger.ZERO);
        if (received.add(body.amount()).compareTo(Quantities.MAX_U64) > 0) {
            return Result.rejected("BALANCE_OVERFLOW").about(body.asset(), body.amount());
        }
        accounts.transfer(vaultId, from, to, recipient.get().keyHash(), body.amount());
        return Result.accepted().about(body.asset(), body.amount());
    }

    /**
     * ADR-065 D8 {@code CLAIM_DEPOSIT(depositId)}: owner-signed, never by a session. It credits a held
     * ({@code UNCREDITED(PENDING_LISTING)}) deposit whose beneficiary is the signer, once its lane is listed and
     * creditable and the credit passes the deposit credit checks: the record becomes {@code CREDITED} at the claim's
     * height (I56), the account is credited the amount and the min-ADA credit, and the held entry is removed.
     */
    private Result claimDeposit(StagedStore state, WalletAuthorizer.Authorized authorized, long height) {
        if (authorized.grant().isPresent()) return Result.rejected("OWNER_ONLY");
        Hash32 depositId;
        try {
            depositId = PaymentsBodies.DepositRef.decode(authorized.envelope().body()).depositId();
        } catch (IllegalArgumentException invalid) {
            return Result.rejected("BAD_BODY");
        }
        Optional<DepositRecordV1> found = state.get(depositRecordKey(depositId)).map(DepositRecordV1::decode);
        if (found.isEmpty()) return Result.rejected("UNKNOWN_DEPOSIT");
        DepositRecordV1 record = found.get();
        if (record.status() != DepositRecordV1.Status.UNCREDITED
                || record.reason() != DepositAdmission.Reason.PENDING_LISTING) {
            return Result.rejected("NOT_HELD");
        }
        byte[] accountId = authorized.envelope().accountId();
        if (!Arrays.equals(record.beneficiary(), accountId)) return Result.rejected("NOT_BENEFICIARY");
        Optional<RegistryEntryV1> lane = lane(state, record.vaultId());
        if (lane.isEmpty()) return Result.rejected("LANE_NOT_LISTED");
        AssetId asset = lane.get().asset();
        BigInteger amount = record.registeredQuantity();
        if (!lane.get().status().depositsEnabled()) return Result.rejected("DEPOSITS_PAUSED").about(asset, amount);
        String gate = creditGate(state, lane.get().vaultId());
        if (gate != null) return Result.rejected(gate).about(asset, amount);
        AssetAccounts accounts = new AssetAccounts(AssetPaymentsContract.PREFIX, state);
        DepositAdmission.CreditInstruction credit = new DepositAdmission.CreditInstruction(depositId,
                lane.get().vaultId(), asset, accountId, amount, record.lovelace());
        Optional<DepositAdmission.Reason> refused = refuseCredit(state, accounts, credit);
        if (refused.isPresent()) return Result.rejected(refused.get().name()).about(asset, amount);
        state.put(depositRecordKey(depositId), record.claimed(height).encode());
        accounts.credit(credit.vaultId(), accountId, account(state, accountId).orElseThrow().keyHash(), amount,
                record.lovelace());
        removeHeld(state, accountId, depositId);
        return Result.accepted().about(asset, amount);
    }

    /**
     * ADR-065 D9 {@code RELEASE_DEPOSIT(depositId)}: owner-signed, never by a session. It moves an uncredited
     * open-vault deposit of the signer with a releasable reason to {@code UNCREDITED(RELEASED)} at this height, for a
     * {@code RefundReleased} signed by the deposit's refund key once an anchor covers it, and removes its held entry.
     * A dedicated vault's record never changes.
     */
    private Result releaseDeposit(StagedStore state, WalletAuthorizer.Authorized authorized, long height) {
        if (authorized.grant().isPresent()) return Result.rejected("OWNER_ONLY");
        Hash32 depositId;
        try {
            depositId = PaymentsBodies.DepositRef.decode(authorized.envelope().body()).depositId();
        } catch (IllegalArgumentException invalid) {
            return Result.rejected("BAD_BODY");
        }
        Optional<DepositRecordV1> found = state.get(depositRecordKey(depositId)).map(DepositRecordV1::decode);
        if (found.isEmpty()) return Result.rejected("UNKNOWN_DEPOSIT");
        DepositRecordV1 record = found.get();
        Optional<String> refused = releaseRefusal(record);
        if (refused.isPresent()) return Result.rejected(refused.get());
        byte[] accountId = authorized.envelope().accountId();
        if (!Arrays.equals(record.beneficiary(), accountId)) return Result.rejected("NOT_BENEFICIARY");
        release(state, depositId, record, height);
        return Result.accepted();
    }

    /**
     * {@code REQUEST_WITHDRAWAL}: feasibility, reservation and the claim records, in the intent's staged transition,
     * so a rejection writes nothing but the receipt. Every check reads finalized state or the signed body; nothing
     * depends on local configuration beyond the genesis settings (I13).
     */
    private Result requestWithdrawal(StagedStore state, WalletAuthorizer.Authorized authorized, long height,
                                     long blockTimeMs) {
        PaymentsBodies.RequestWithdrawal body;
        try {
            body = PaymentsBodies.RequestWithdrawal.decode(authorized.envelope().body());
        } catch (IllegalArgumentException invalid) {
            return Result.rejected("BAD_BODY");
        }
        Optional<RegistryEntryV1> entry = registry(state, body.vaultId());
        if (entry.isEmpty()) return Result.rejected("UNKNOWN_VAULT");
        AssetId asset = entry.get().asset();
        BigInteger amount = body.amount();
        BigInteger lovelace = body.vaultLovelace();
        // A session never withdraws (I11); the grant model cannot carry this action, and this keeps it explicit.
        if (authorized.grant().isPresent()) return Result.rejected("OWNER_ONLY").about(asset, amount);
        // Only a payout observer can confirm a claim (D10); without one a reservation could never resolve.
        if (settings.payoutObserverId().isEmpty()) return Result.rejected("WITHDRAWALS_DISABLED").about(asset, amount);
        if (entry.get().status() == PaymentsRecords.AssetStatus.RETIRED) {
            return Result.rejected("ASSET_RETIRED").about(asset, amount);
        }
        // ADR-061 D14: voluntary withdrawals of a held asset are refused; forced withdrawals are not.
        if (entry.get().status().held()) return Result.rejected("ASSET_HELD").about(asset, amount);
        byte[] owner = authorized.envelope().accountId();
        // ADR-066 D4, D5a, D6: an issuer pause, a hold or a freeze refuses a voluntary withdrawal; never a forced one.
        String control = AssetControls.withdrawalRefusal(state, body.vaultId(), owner);
        if (control != null) return Result.rejected(control).about(asset, amount);
        if (!feasible(entry.get(), body.recipient(), amount)) {
            return Result.rejected("INFEASIBLE_RECIPIENT").about(asset, amount);
        }
        BigInteger minAda = BigInteger.valueOf(settings.minAdaPayout());
        if (asset.isAda()) {
            // V5: an ADA claim carries no vaultLovelace; its amount is the payout.
            if (lovelace.signum() != 0) return Result.rejected("BAD_BODY").about(asset, amount);
            if (amount.compareTo(minAda) < 0) return Result.rejected("BELOW_MINIMUM").about(asset, amount);
        } else if (amount.signum() == 0) {
            // A credit-only lovelace claim from a token vault (D11).
            if (lovelace.compareTo(minAda) < 0) return Result.rejected("BELOW_MINIMUM").about(asset, amount);
        } else if (lovelace.compareTo(BigInteger.valueOf(settings.payoutLovelaceCap())) > 0) {
            return Result.rejected("VAULT_LOVELACE_CAP").about(asset, amount);
        }
        byte[] accountId = authorized.envelope().accountId();
        AssetAccounts accounts = new AssetAccounts(AssetPaymentsContract.PREFIX, state);
        Optional<ExitLeafV1> balance = accounts.balance(body.vaultId(), accountId);
        if (balance.map(ExitLeafV1::amount).orElse(BigInteger.ZERO).compareTo(amount) < 0) {
            return Result.rejected("INSUFFICIENT_BALANCE").about(asset, amount);
        }
        if (balance.map(ExitLeafV1::vaultLovelace).orElse(BigInteger.ZERO).compareTo(lovelace) < 0) {
            return Result.rejected("INSUFFICIENT_MIN_ADA_CREDIT").about(asset, amount);
        }
        Hash32 claimId = reserveClaim(state, entry.get(), accountId, body.recipient(), amount, lovelace, height,
                blockTimeMs);
        state.put(AssetPaymentsContract.intentClaimKey(authorized.intentId()), claimId.bytes());
        return Result.accepted().about(asset, amount);
    }

    /**
     * ADR-065 D2: an asset's registry entry by formula, {@code vaultId(asset, 0)} then {@code laneId(asset)}. I29
     * allows at most one hit; no asset index is stored, so a chain without an open vault reads exactly what it read
     * before.
     */
    private Optional<RegistryEntryV1> resolve(AssetAccounts.Store state, AssetId asset) {
        Optional<RegistryEntryV1> dedicated = registry(state, GatewayIds.vaultId(settings.domainId(), asset,
                GatewayIds.DEDICATED_ORDINAL));
        if (dedicated.isPresent() || asset.isAda() || settings.openVault().isEmpty()) return dedicated;
        return lane(state, GatewayIds.laneId(settings.domainId(), asset));
    }

    /** ADR-065 D6: every per-vault loop visits the dedicated vaults, then the listed lanes in listing order. */
    private List<Hash32> vaultIds(AssetAccounts.Store state) {
        List<Hash32> ids = new ArrayList<>();
        settings.vaults().forEach(vault -> ids.add(vault.vaultId()));
        ids.addAll(lanes(state));
        return ids;
    }

    private void deleteGrant(AssetAccounts.Store state, SessionGrantV1 grant) {
        state.delete(AssetPaymentsContract.grantKey(grant.grantId()));
        for (SessionGrantV1.Limit limit : grant.limits()) {
            state.delete(AssetPaymentsContract.usageKey(grant.grantId(), limit.vaultId()));
        }
    }

    // ------------------------------------------------------------------ predicted keys (ADR-067 D13)

    /**
     * ADR-067 D13: the keys {@code message} is predicted to read, from its unverified envelope: the sender's account
     * record and the intent's replay-window marker; for a session intent, the grant; and for a transfer, the
     * recipient's account record, the asset's registry entries, both exit leaves and the controls, holds and freezes
     * of the resolved vault, and a session's usage key. {@code vaults} resolves an asset's vault against the base
     * state. A prediction only steers read-ahead: nothing is verified, and a wrong or missing key changes no outcome.
     * Empty when the message does not decode.
     */
    List<byte[]> predictedKeys(PaymentsMessageV1 message, Function<AssetId, Optional<Hash32>> vaults) {
        List<byte[]> keys = new ArrayList<>(14);
        try {
            byte[] envelopeBytes = unverifiedEnvelope(message);
            IntentEnvelopeV1 envelope = IntentEnvelopeV1.decode(envelopeBytes);
            byte[] from = envelope.accountId();
            keys.add(AssetPaymentsContract.accountKey(from));
            keys.add(window.markerKey(GatewayIds.intentId(envelopeBytes).bytes()));
            Optional<Hash32> grant = envelope.authorizer() instanceof IntentEnvelopeV1.Session session
                    ? Optional.of(session.grantId()) : Optional.empty();
            grant.ifPresent(id -> keys.add(AssetPaymentsContract.grantKey(id)));
            if (!AssetPaymentsContract.TRANSFER.equals(envelope.action())) {
                return keys;
            }
            PaymentsBodies.Transfer body = PaymentsBodies.Transfer.decode(envelope.body());
            byte[] to = body.toAccount();
            keys.add(AssetPaymentsContract.accountKey(to));
            keys.add(AssetPaymentsContract.registryKey(GatewayIds.vaultId(settings.domainId(), body.asset(),
                    GatewayIds.DEDICATED_ORDINAL)));
            if (settings.openVault().isPresent() && !body.asset().isAda()) {
                keys.add(AssetPaymentsContract.registryKey(GatewayIds.laneId(settings.domainId(), body.asset())));
            }
            Optional<Hash32> vault = vaults.apply(body.asset());
            if (vault.isEmpty()) {
                return keys;
            }
            Hash32 vaultId = vault.get();
            AssetAccounts accounts = new AssetAccounts(AssetPaymentsContract.PREFIX, NO_STORE);
            keys.add(accounts.exitLeafKey(vaultId, from));
            keys.add(accounts.exitLeafKey(vaultId, to));
            keys.add(AssetPaymentsContract.controlsKey(vaultId));
            keys.add(AssetPaymentsContract.issuerPauseKey(vaultId));
            keys.add(AssetPaymentsContract.accountHoldKey(from));
            keys.add(AssetPaymentsContract.accountHoldKey(to));
            keys.add(AssetPaymentsContract.frozenKey(vaultId, from));
            keys.add(AssetPaymentsContract.frozenKey(vaultId, to));
            grant.ifPresent(id -> keys.add(AssetPaymentsContract.usageKey(id, vaultId)));
        } catch (RuntimeException | StackOverflowError undecodable) {
            // Predicted no further: the ordered rules decide the message as always. The prediction runs only on a
            // node that reads ahead, so even a decoder's stack overflow on a hostile body stays a prediction failure
            // here; the ordered rules then meet the same body on every node alike.
        }
        return keys;
    }

    /** ADR-065 D2: the vault an asset resolves to in {@code state}, as a transfer resolves it. */
    Optional<Hash32> resolvedVault(AssetAccounts.Store state, AssetId asset) {
        return resolve(state, asset).map(RegistryEntryV1::vaultId);
    }

    /** A store for key derivation only: {@link AssetAccounts} key functions never read it. */
    private static final AssetAccounts.Store NO_STORE = new AssetAccounts.Store() {
        @Override public Optional<byte[]> get(byte[] key) { throw new UnsupportedOperationException(); }
        @Override public void put(byte[] key, byte[] value) { throw new UnsupportedOperationException(); }
        @Override public void delete(byte[] key) { throw new UnsupportedOperationException(); }
    };

    // ------------------------------------------------------------------ the ledger's shared reads and writes

    private static Optional<AccountRecordV1> account(AssetAccounts.Store state, byte[] accountId) {
        return AssetPaymentsStateMachine.account(state, accountId);
    }

    private static Optional<RegistryEntryV1> registry(AssetAccounts.Store state, Hash32 vaultId) {
        return AssetPaymentsStateMachine.registry(state, vaultId);
    }

    private static boolean frozen(AssetAccounts.Store state) {
        return AssetPaymentsStateMachine.frozen(state);
    }

    private static void removeHeld(AssetAccounts.Store state, byte[] accountId, Hash32 depositId) {
        AssetPaymentsStateMachine.removeHeld(state, accountId, depositId);
    }

    private boolean supported(String action) {
        return ledger.supported(action);
    }

    private Optional<RegistryEntryV1> lane(AssetAccounts.Store state, Hash32 laneId) {
        return ledger.lane(state, laneId);
    }

    private byte[] depositRecordKey(Hash32 depositId) {
        return ledger.depositRecordKey(depositId);
    }

    private String creditGate(AssetAccounts.Store state, Hash32 laneId) {
        return ledger.creditGate(state, laneId);
    }

    private Optional<DepositAdmission.Reason> refuseCredit(AssetAccounts.Store state, AssetAccounts accounts,
                                                           DepositAdmission.CreditInstruction candidate) {
        return ledger.refuseCredit(state, accounts, candidate);
    }

    private Optional<String> releaseRefusal(DepositRecordV1 record) {
        return ledger.releaseRefusal(record);
    }

    private void release(AssetAccounts.Store state, Hash32 depositId, DepositRecordV1 record, long height) {
        ledger.release(state, depositId, record, height);
    }

    private boolean feasible(RegistryEntryV1 entry, byte[] recipient, BigInteger amount) {
        return ledger.feasible(entry, recipient, amount);
    }

    private Hash32 reserveClaim(StagedStore state, RegistryEntryV1 entry, byte[] accountId, byte[] recipient,
                                BigInteger amount, BigInteger lovelace, long height, long blockTimeMs) {
        return ledger.reserveClaim(state, entry, accountId, recipient, amount, lovelace, height, blockTimeMs);
    }

    private List<Hash32> lanes(AssetAccounts.Store state) {
        return ledger.lanes(state);
    }

    // ------------------------------------------------------------------ rule facts (D8)

    /** The transfer or withdrawal amount an intent's body carries, when it decodes. */
    private static Optional<BigInteger> amount(String action, byte[] body) {
        try {
            return switch (action) {
                case AssetPaymentsContract.TRANSFER -> Optional.of(PaymentsBodies.Transfer.decode(body).amount());
                case AssetPaymentsContract.REQUEST_WITHDRAWAL ->
                        Optional.of(PaymentsBodies.RequestWithdrawal.decode(body).amount());
                default -> Optional.empty();
            };
        } catch (IllegalArgumentException malformed) {
            return Optional.empty(); // BAD_BODY is the decision's
        }
    }

    /**
     * The verified facts of D8, only for the component-mode kernel (the standalone driver reads nothing beyond what
     * it read before D7). A fact a body does not carry, or that does not decode, is absent; {@code amount} is absent
     * above 2^63-1, where the component-mode decision refuses the intent.
     */
    private Map<String, Object> ruleFacts(WalletAuthorizer.Authorized authorized, AssetAccounts.Store state) {
        if (!componentMode) return Map.of();
        IntentEnvelopeV1 envelope = authorized.envelope();
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("action", envelope.action());
        facts.put("account", envelope.accountId());
        account(state, envelope.accountId()).map(AccountRecordV1::keyHash)
                .or(() -> authorized.owner().map(CardanoCredential::keyHash))
                .ifPresent(keyHash -> facts.put("ownerKeyHash", keyHash));
        facts.put("viaSession", authorized.grant().isPresent());
        try {
            switch (envelope.action()) {
                case AssetPaymentsContract.TRANSFER -> {
                    PaymentsBodies.Transfer body = PaymentsBodies.Transfer.decode(envelope.body());
                    facts.put("asset", body.asset().toString());
                    facts.put("toAccount", body.toAccount());
                    resolve(state, body.asset()).ifPresent(entry -> facts.put("vaultId", entry.vaultId().bytes()));
                }
                case AssetPaymentsContract.REQUEST_WITHDRAWAL -> {
                    PaymentsBodies.RequestWithdrawal body = PaymentsBodies.RequestWithdrawal.decode(envelope.body());
                    facts.put("vaultId", body.vaultId().bytes());
                    facts.put("recipient", body.recipient());
                    registry(state, body.vaultId()).ifPresent(entry -> facts.put("asset", entry.asset().toString()));
                }
                default -> { }
            }
        } catch (IllegalArgumentException malformed) {
            // BAD_BODY is the decision's; the body's facts are absent.
        }
        amount(envelope.action(), envelope.body()).filter(value -> value.compareTo(MAX_INT64) <= 0)
                .ifPresent(value -> facts.put("amount", value.longValueExact()));
        return facts;
    }

    @Override
    public List<RuleFact> ruleFacts() {
        return List.of(new RuleFact("action", RuleFact.Type.TEXT), new RuleFact("account", RuleFact.Type.BYTES),
                new RuleFact("ownerKeyHash", RuleFact.Type.BYTES), new RuleFact("viaSession", RuleFact.Type.BOOLEAN),
                new RuleFact("asset", RuleFact.Type.TEXT), new RuleFact("toAccount", RuleFact.Type.BYTES),
                new RuleFact("vaultId", RuleFact.Type.BYTES), new RuleFact("recipient", RuleFact.Type.BYTES),
                new RuleFact("amount", RuleFact.Type.INTEGER));
    }

    @Override
    public Map<String, Object> ruleFactValues(PaymentsMessageV1 command, TransitionContext context, Facts facts) {
        Map<String, Object> values = new LinkedHashMap<>();
        facts.ruleFacts.forEach((name, value) -> values.put(name, value instanceof byte[] bytes ? bytes.clone()
                : value));
        return values;
    }

    // ------------------------------------------------------------------ value views (D8)

    static final String VIEW_ACCOUNT = "account";
    static final String VIEW_HOLD = "hold";
    static final String VIEW_FROZEN = "frozen";
    static final String VIEW_KYC = "kyc";
    static final String VIEW_BALANCE = "balance";

    /**
     * Exact-key reads (031.4 §1.1): {@code account} (the registration record, key: account id), {@code hold}
     * ({@code ap/account-hold/<account>}, key: account id), {@code frozen} ({@code ap/frozen/<vaultId>/<account>},
     * key: vault id ‖ account id), {@code kyc} ({@code ap/kyc/<account>/<verifier>}, key: account id ‖ verifier) and
     * {@code balance} (the balance leaf, key: vault id ‖ account id). Both balance quantities are {@code u64}: each is
     * a signed 64-bit integer saturated at 2^63-1 with a {@code …Saturated} flag beside it.
     */
    @Override
    public List<RuleValueView> ruleValueViews() {
        return List.of(new RuleValueView(VIEW_ACCOUNT, List.of(integer("credentialKind"), bytes("keyHash"),
                        integer("createdHeight"), integer("rotations"), integer("grants")), List.of()),
                new RuleValueView(VIEW_HOLD, List.of(bytes("reasonHash"), integer("decisionSequence"),
                        integer("height")), List.of()),
                new RuleValueView(VIEW_FROZEN, List.of(bytes("reasonHash"), bytes("commandId"), integer("height")),
                        List.of()),
                new RuleValueView(VIEW_KYC, List.of(integer("seq"), integer("issuedAtMs"), integer("expiresAtMs"),
                        new RuleFact("revoked", RuleFact.Type.BOOLEAN), bytes("claimsHash")), List.of()),
                new RuleValueView(VIEW_BALANCE, List.of(integer("amount"),
                        new RuleFact("amountSaturated", RuleFact.Type.BOOLEAN), integer("minAdaCredit"),
                        new RuleFact("minAdaCreditSaturated", RuleFact.Type.BOOLEAN)), List.of()));
    }

    @Override
    public byte[] ruleValueKey(String namespace, byte[] key) {
        return switch (namespace) {
            case VIEW_ACCOUNT -> AssetPaymentsContract.accountKey(exactly(key, 28));
            case VIEW_HOLD -> AssetPaymentsContract.accountHoldKey(exactly(key, 28));
            case VIEW_FROZEN -> AssetPaymentsContract.frozenKey(Hash32.of(Arrays.copyOf(exactly(key, 60), 32)),
                    Arrays.copyOfRange(key, 32, 60));
            case VIEW_KYC -> AssetPaymentsContract.kycKey(Arrays.copyOf(exactly(key, 56), 28),
                    Arrays.copyOfRange(key, 28, 56));
            case VIEW_BALANCE -> KEYS.exitLeafKey(Hash32.of(Arrays.copyOf(exactly(key, 60), 32)),
                    Arrays.copyOfRange(key, 32, 60));
            default -> throw new IllegalArgumentException("unknown rule value namespace");
        };
    }

    @Override
    public Map<String, Object> ruleValueFields(String namespace, byte[] key, byte[] stored) {
        try {
            return switch (namespace) {
                case VIEW_ACCOUNT -> {
                    AccountRecordV1 account = AccountRecordV1.decode(stored);
                    yield Map.of("credentialKind", (long) account.credentialKind(), "keyHash", account.keyHash(),
                            "createdHeight", account.createdHeight(), "rotations", account.rotations(),
                            "grants", (long) account.grants().size());
                }
                case VIEW_HOLD -> {
                    ControlRecords.AccountHoldV1 hold = ControlRecords.AccountHoldV1.decode(stored);
                    yield Map.of("reasonHash", hold.reasonHash().bytes(), "decisionSequence", hold.decisionSequence(),
                            "height", hold.height());
                }
                case VIEW_FROZEN -> {
                    ControlRecords.IssuerFlagV1 flag = ControlRecords.IssuerFlagV1.decode(stored);
                    yield Map.of("reasonHash", flag.reasonHash().bytes(), "commandId", flag.commandId().bytes(),
                            "height", flag.height());
                }
                case VIEW_KYC -> {
                    KycAttestationV1.EntryV1 entry = KycAttestationV1.EntryV1.decode(stored);
                    yield Map.of("seq", entry.seq(), "issuedAtMs", entry.issuedAtMs(), "expiresAtMs",
                            entry.expiresAtMs(), "revoked", entry.revoked(), "claimsHash", entry.claimsHash().bytes());
                }
                case VIEW_BALANCE -> {
                    ExitLeafV1 leaf = ExitLeafV1.decode(stored);
                    yield Map.of("amount", saturated(leaf.amount()), "amountSaturated", above(leaf.amount()),
                            "minAdaCredit", saturated(leaf.vaultLovelace()), "minAdaCreditSaturated",
                            above(leaf.vaultLovelace()));
                }
                default -> Map.of();
            };
        } catch (RuntimeException undecodable) {
            return Map.of();
        }
    }

    private static byte[] exactly(byte[] key, int length) {
        if (key == null || key.length != length) {
            throw new IllegalArgumentException("rule value key must be " + length + " bytes");
        }
        return key;
    }

    private static long saturated(BigInteger value) {
        return above(value) ? Long.MAX_VALUE : value.longValueExact();
    }

    private static boolean above(BigInteger value) {
        return value.compareTo(MAX_INT64) > 0;
    }

    private static RuleFact integer(String name) {
        return new RuleFact(name, RuleFact.Type.INTEGER);
    }

    private static RuleFact bytes(String name) {
        return new RuleFact(name, RuleFact.Type.BYTES);
    }

    // ------------------------------------------------------------------ wire (D8 "Commands and rules")

    static final String COMMAND_OWNER = "owner";
    static final String COMMAND_SESSION = "session";
    static final String COMMAND_ROTATION = "rotation";

    @Override
    public MessageCodec<PaymentsMessageV1> codec() {
        return new MessageCodec<>() {
            @Override public byte[] encode(PaymentsMessageV1 value) { return value.encode(); }
            @Override public PaymentsMessageV1 decode(byte[] body) { return PaymentsMessageV1.decode(body); }
            @Override public Class<PaymentsMessageV1> type() { return PaymentsMessageV1.class; }
        };
    }

    /**
     * The three wire kinds of {@link PaymentsMessageV1}, {@code [1, kind, …]}: every field, the version and kind
     * among them, is evidence, which a binding may copy from an event field but never build or replace with a
     * constant. The action, asset
     * and amount are inside the signed payload, so rules read them as verified facts, not as command fields.
     */
    @Override
    public List<CommandDescriptor> commands() {
        return List.of(
                new CommandDescriptor(COMMAND_OWNER, CommandDescriptor.Layout.ARRAY, 0, List.of(data("version"),
                        data("kind"), evidence("coseSign1"), evidence("coseKey"))),
                new CommandDescriptor(COMMAND_SESSION, CommandDescriptor.Layout.ARRAY, 0, List.of(data("version"),
                        data("kind"), evidence("envelope"), evidence("signature"))),
                new CommandDescriptor(COMMAND_ROTATION, CommandDescriptor.Layout.ARRAY, 0, List.of(data("version"),
                        data("kind"), evidence("currentSign1"), evidence("currentKey"), evidence("newSign1"),
                        evidence("newKey"))));
    }

    /** The version and kind are evidence too: D8's pass-through copies the whole signed message field by field. */
    private static CommandDescriptor.Field data(String name) {
        return new CommandDescriptor.Field(name, TransitionScalars.Type.INTEGER, true,
                CommandDescriptor.Role.EVIDENCE);
    }

    private static CommandDescriptor.Field evidence(String name) {
        return new CommandDescriptor.Field(name, TransitionScalars.Type.BYTES, true,
                CommandDescriptor.Role.EVIDENCE);
    }

    // ------------------------------------------------------------------ events (D8)

    static final String TRANSFER_ACCEPTED = "asset-payments.transfer.accepted.v1";
    static final String WITHDRAWAL_RESERVED = "asset-payments.withdrawal.reserved.v1";
    static final String SESSION_AUTHORIZED = "asset-payments.session.authorized.v1";

    /**
     * D8: the intent outcome events, only from the component-mode kernel (the standalone driver's plans carry none, so
     * its state, receipts and effects are unchanged). Every account field is the <b>verified</b> account of the
     * envelope, never the submitting node. Component mode refuses amounts above 2^63-1, so every amount is exact.
     */
    @Override
    public List<EventDescriptor> events() {
        return List.of(new EventDescriptor(TRANSFER_ACCEPTED, List.of(field("intentId", TransitionScalars.Type.BYTES),
                        field("from", TransitionScalars.Type.BYTES), field("to", TransitionScalars.Type.BYTES),
                        field("asset", TransitionScalars.Type.TEXT), field("amount", TransitionScalars.Type.INTEGER))),
                new EventDescriptor(WITHDRAWAL_RESERVED, List.of(field("claimId", TransitionScalars.Type.BYTES),
                        field("account", TransitionScalars.Type.BYTES), field("asset", TransitionScalars.Type.TEXT),
                        field("amount", TransitionScalars.Type.INTEGER))),
                new EventDescriptor(SESSION_AUTHORIZED, List.of(field("account", TransitionScalars.Type.BYTES),
                        field("grantId", TransitionScalars.Type.BYTES))));
    }

    /** The approved intent's event, if its action declares one; never fails the decision. */
    private List<TransitionEvent> intentEvents(WalletAuthorizer.Authorized authorized, StagedStore action,
                                               Result result) {
        IntentEnvelopeV1 envelope = authorized.envelope();
        try {
            Map<String, Object> fields = new LinkedHashMap<>();
            String event;
            switch (envelope.action()) {
                case AssetPaymentsContract.TRANSFER -> {
                    PaymentsBodies.Transfer body = PaymentsBodies.Transfer.decode(envelope.body());
                    event = TRANSFER_ACCEPTED;
                    fields.put("intentId", authorized.intentId().bytes());
                    fields.put("from", envelope.accountId());
                    fields.put("to", body.toAccount());
                    fields.put("asset", body.asset().toString());
                    fields.put("amount", body.amount().longValueExact());
                }
                case AssetPaymentsContract.REQUEST_WITHDRAWAL -> {
                    byte[] claimId = action.get(AssetPaymentsContract.intentClaimKey(authorized.intentId()))
                            .orElse(null);
                    if (claimId == null || result.asset().isEmpty()) return List.of();
                    event = WITHDRAWAL_RESERVED;
                    fields.put("claimId", claimId);
                    fields.put("account", envelope.accountId());
                    fields.put("asset", result.asset().get().toString());
                    fields.put("amount", result.amount().longValueExact());
                }
                case WalletAuthorizer.AUTHORIZE_SESSION -> {
                    event = SESSION_AUTHORIZED;
                    fields.put("account", envelope.accountId());
                    fields.put("grantId", authorized.intentId().bytes());
                }
                default -> {
                    return List.of();
                }
            }
            return List.of(new TransitionEvent(event, TransitionScalars.encode(fields)));
        } catch (RuntimeException unrepresentable) {
            return List.of();
        }
    }

    static final String DEPOSIT_RECORDED = "asset-payments.deposit.recorded.v1";
    static final String PAYOUT_CONFIRMED = "asset-payments.payout.confirmed.v1";
    static final String FORCED_RECORDED = "asset-payments.forced.recorded.v1";

    /**
     * D8 "After-commit events from L1-driven steps": recorded by the machine's own {@code apply} after the step
     * commits, only in component mode and only when a binding subscribes ({@link AfterCommitEvents}). Each {@code u64}
     * quantity is carried twice: saturated at 2^63-1 with a {@code …Saturated} flag, and exact as an eight-byte
     * big-endian {@code …U64}. {@code originHeight} and {@code originIndex} are the observation message's block height
     * and index, as provenance. A deposit names no asset for a {@code MIXED_ASSETS} record and no account without a
     * beneficiary; a forced record names no account for a {@code MALFORMED} request.
     */
    @Override
    public List<EventDescriptor> afterCommitEvents() {
        List<CommandDescriptor.Field> origin = List.of(field("originHeight", TransitionScalars.Type.INTEGER),
                field("originIndex", TransitionScalars.Type.INTEGER));
        List<CommandDescriptor.Field> deposit = new ArrayList<>(List.of(
                field("depositId", TransitionScalars.Type.BYTES), optional("account", TransitionScalars.Type.BYTES),
                optional("asset", TransitionScalars.Type.TEXT), field("status", TransitionScalars.Type.TEXT)));
        deposit.addAll(quantity("amount"));
        deposit.addAll(origin);
        List<CommandDescriptor.Field> payout = new ArrayList<>(List.of(
                field("claimId", TransitionScalars.Type.BYTES), field("recipient", TransitionScalars.Type.BYTES),
                field("asset", TransitionScalars.Type.TEXT), field("l1TxId", TransitionScalars.Type.BYTES)));
        payout.addAll(quantity("amount"));
        payout.addAll(origin);
        List<CommandDescriptor.Field> forced = new ArrayList<>(List.of(
                field("requestId", TransitionScalars.Type.BYTES), optional("account", TransitionScalars.Type.BYTES),
                field("outcome", TransitionScalars.Type.TEXT)));
        forced.addAll(origin);
        return List.of(new EventDescriptor(DEPOSIT_RECORDED, deposit), new EventDescriptor(PAYOUT_CONFIRMED, payout),
                new EventDescriptor(FORCED_RECORDED, forced));
    }

    private static List<CommandDescriptor.Field> quantity(String name) {
        return List.of(field(name, TransitionScalars.Type.INTEGER),
                field(name + "Saturated", TransitionScalars.Type.BOOLEAN),
                field(name + "U64", TransitionScalars.Type.BYTES));
    }

    /** A u64 quantity's three event fields: saturated, flag, exact eight bytes big-endian. */
    static Map<String, Object> quantityFields(String name, BigInteger value) {
        if (value.signum() < 0 || value.bitLength() > 64) throw new IllegalArgumentException("not a u64");
        byte[] exact = new byte[8];
        byte[] magnitude = value.toByteArray();
        int length = Math.min(magnitude.length, 8);
        System.arraycopy(magnitude, magnitude.length - length, exact, 8 - length, length);
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put(name, saturated(value));
        fields.put(name + "Saturated", above(value));
        fields.put(name + "U64", exact);
        return fields;
    }

    private static CommandDescriptor.Field field(String name, TransitionScalars.Type type) {
        return new CommandDescriptor.Field(name, type, true, CommandDescriptor.Role.DATA);
    }

    private static CommandDescriptor.Field optional(String name, TransitionScalars.Type type) {
        return new CommandDescriptor.Field(name, type, false, CommandDescriptor.Role.DATA);
    }

    /**
     * D8 framework item 2: the component's committed configuration. Every setting of {@link AssetPaymentsSettings}
     * outside the chain-level observer, anchor and executor settings is declared here; an empty optional means "not
     * configured", so the settings parser applies its own default. The dedicated vaults and the open vault's genesis
     * lanes are each one bounded canonical encoding ({@code vaults}, {@code open-vault.lanes}), so sixteen vaults fit
     * the 64-entry component configuration; the provider expands them for the parser. A payments component needs a
     * non-zero {@code maxEffectsPerBlock} on a chain with effects: its settlement flush emits a batch per block and
     * parks its round-robin cursor on the component quota ({@code EffectLimitExceededException}).
     */
    @Override
    public ConfigurationDescriptor configuration() {
        return AssetPaymentsSettings.componentConfiguration();
    }
}
