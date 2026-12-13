package org.yanoproject.x.exitapp;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * What {@code POST /api/build} builds; discovery returns exactly this as each exit's {@code action}. Bytes are
 * lowercase hex, amounts decimal strings, outpoints {@code txId#index}.
 *
 * @param kind             the exit kind
 * @param vault            the vault (or open-vault lane) it targets ({@code EXIT_CLAIM}, {@code BALANCE_EXIT},
 *                         {@code ACCEPT_PROVED}, {@code CONSOLIDATE}); for refunds it is informative only
 * @param claimId          {@code EXIT_CLAIM}: the claim
 * @param outpoint         {@code REFUND_*}: the deposit output
 * @param holderAccountId  {@code BALANCE_EXIT}: the account whose exit leaf leaves
 * @param signerKeyHash    {@code BALANCE_EXIT}: the leaf's holder key (payment or stake), which signs
 * @param recipient        {@code BALANCE_EXIT}: the address paid, supplied by the browser and used verbatim;
 *                         {@code FORCED_WITHDRAW}: the claim's recipient
 * @param trigger          {@code ENTER_EXIT_MODE}: {@code stale}, {@code censored} or {@code paused}
 * @param request          {@code ENTER_EXIT_MODE censored}: the censored request's inbox output
 * @param requestId        {@code FORCED_BURN}: the request
 * @param maxInputs        {@code CONSOLIDATE}: how many custody outputs to merge (default 8)
 * @param accountId        {@code FORCED_*}: the account the request is for (a release's deposit beneficiary)
 * @param vaultId          {@code FORCED_WITHDRAW}: the vault or lane id withdrawn from
 * @param depositId        {@code FORCED_RELEASE}: the held open-vault deposit
 * @param amount           {@code FORCED_WITHDRAW}: a decimal amount or {@code ALL}
 * @param requesterKeyHash {@code FORCED_*}: the payment key that mints, funds and signs the request
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ExitAction(Kind kind, VaultRef vault, String claimId, String outpoint, String holderAccountId,
                         String signerKeyHash, String recipient, String trigger, String request, String requestId,
                         Integer maxInputs, String accountId, String vaultId, String depositId, String amount,
                         String requesterKeyHash) {
    public enum Kind {
        EXIT_CLAIM, BALANCE_EXIT, REFUND_RELEASED, REFUND_UNCREDITED, REFUND_ABSENT, ACCEPT_PROVED, CONSOLIDATE,
        ENTER_EXIT_MODE, FORCED_WITHDRAW, FORCED_RELEASE, FORCED_BURN
    }

    /** A vault or lane: {@code index} for dedicated and CIP-113 vaults, {@code unit} and {@code vaultId} always. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record VaultRef(Deployment.VaultKind kind, Integer index, String unit, String vaultId) {
        static VaultRef of(Deployment.Target target) {
            return new VaultRef(target.kind(), target.kind() == Deployment.VaultKind.OPEN_LANE ? null
                    : target.index(), Codec.unit(target.asset()), target.vaultId().hex());
        }
    }

    static Builder of(Kind kind, Deployment.Target target) {
        Builder builder = new Builder();
        builder.kind = kind;
        builder.vault = target == null ? null : VaultRef.of(target);
        return builder;
    }

    /** Assembles an action field by field. */
    static final class Builder {
        Kind kind;
        VaultRef vault;
        String claimId;
        String outpoint;
        String holderAccountId;
        String signerKeyHash;
        String recipient;
        String trigger;
        String request;
        String requestId;
        Integer maxInputs;
        String accountId;
        String vaultId;
        String depositId;
        String amount;
        String requesterKeyHash;

        Builder claimId(String value) {
            claimId = value;
            return this;
        }

        Builder outpoint(String value) {
            outpoint = value;
            return this;
        }

        Builder holder(String account, String signer, String to) {
            holderAccountId = account;
            signerKeyHash = signer;
            recipient = to;
            return this;
        }

        Builder trigger(String value, String requestOutpoint) {
            trigger = value;
            request = requestOutpoint;
            return this;
        }

        Builder requestId(String value) {
            requestId = value;
            return this;
        }

        Builder maxInputs(int value) {
            maxInputs = value;
            return this;
        }

        Builder release(String account, String deposit, String requester) {
            accountId = account;
            depositId = deposit;
            requesterKeyHash = requester;
            return this;
        }

        Builder withdraw(String account, String vault, String quantity, String to, String requester) {
            accountId = account;
            vaultId = vault;
            amount = quantity;
            recipient = to;
            requesterKeyHash = requester;
            return this;
        }

        ExitAction build() {
            return new ExitAction(kind, vault, claimId, outpoint, holderAccountId, signerKeyHash, recipient, trigger,
                    request, requestId, maxInputs, accountId, vaultId, depositId, amount, requesterKeyHash);
        }
    }
}
