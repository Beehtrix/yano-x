package org.yanoproject.x.exitapp;

import org.yanoproject.x.walletauth.CardanoCredential;
import org.yanoproject.x.walletauth.WalletAuthorizer;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Who the wallet is, from the addresses it reported ({@code getUsedAddresses()}, {@code getChangeAddress()}, the
 * reward address): its payment key hashes (claim recipients, refund and holder keys), its stake key hashes, and the
 * account ids those keys own (ADR-059 D14a, {@code blake2b-224("acct\0" ‖ kind ‖ keyHash)}, computed by
 * {@link WalletAuthorizer#accountId}, the ledger's own derivation). Script, Byron and other-network addresses are
 * ignored; so are pointer stake parts.
 */
public record WalletIdentity(List<byte[]> addresses, List<byte[]> paymentKeys, List<byte[]> stakeKeys,
                             List<byte[]> accountIds) {
    public WalletIdentity {
        addresses = copy(addresses);
        paymentKeys = copy(paymentKeys);
        stakeKeys = copy(stakeKeys);
        accountIds = copy(accountIds);
    }

    /** The identity of {@code addresses} (raw Shelley bytes) on {@code networkId}, plus {@code extraAccounts}. */
    public static WalletIdentity of(List<byte[]> addresses, int networkId, List<byte[]> extraAccounts) {
        List<byte[]> kept = new ArrayList<>();
        List<byte[]> payment = new ArrayList<>();
        List<byte[]> stake = new ArrayList<>();
        for (byte[] address : addresses) {
            if (address.length < 29 || (address[0] & 0x0f) != networkId) continue;
            int type = (address[0] & 0xff) >>> 4;
            boolean keyed = false;
            if (type == 0 || type == 2 || type == 4 || type == 6) {
                try {
                    add(payment, CardanoCredential.fromAddress(address).keyHash());
                    keyed = true;
                } catch (IllegalArgumentException malformed) {
                    continue;
                }
            }
            if ((type == 0 || type == 1) && address.length == 57) {
                add(stake, Arrays.copyOfRange(address, 29, 57));
                keyed = true;
            }
            if (type == 14 && address.length == 29) {
                add(stake, Arrays.copyOfRange(address, 1, 29));
                keyed = true;
            }
            if (keyed) add(kept, address);
        }
        List<byte[]> accounts = new ArrayList<>();
        for (byte[] key : payment) {
            add(accounts, WalletAuthorizer.accountId(new CardanoCredential(CardanoCredential.Kind.PAYMENT_KEY, key,
                    networkId)));
        }
        for (byte[] key : stake) {
            add(accounts, WalletAuthorizer.accountId(new CardanoCredential(CardanoCredential.Kind.STAKE_KEY, key,
                    networkId)));
        }
        for (byte[] account : extraAccounts) {
            if (account.length != CardanoCredential.KEY_HASH_BYTES) {
                throw new IllegalArgumentException("an account id is 28 bytes");
            }
            add(accounts, account);
        }
        return new WalletIdentity(kept, payment, stake, accounts);
    }

    /** The account id a payment key owns. */
    public static byte[] paymentAccount(byte[] keyHash, int networkId) {
        return WalletAuthorizer.accountId(new CardanoCredential(CardanoCredential.Kind.PAYMENT_KEY, keyHash,
                networkId));
    }

    /** The account id a stake key owns. */
    public static byte[] stakeAccount(byte[] keyHash, int networkId) {
        return WalletAuthorizer.accountId(new CardanoCredential(CardanoCredential.Kind.STAKE_KEY, keyHash,
                networkId));
    }

    public boolean paymentKey(byte[] keyHash) {
        return contains(paymentKeys, keyHash);
    }

    public boolean stakeKey(byte[] keyHash) {
        return contains(stakeKeys, keyHash);
    }

    public boolean anyKey(byte[] keyHash) {
        return paymentKey(keyHash) || stakeKey(keyHash);
    }

    public boolean account(byte[] accountId) {
        return contains(accountIds, accountId);
    }

    /** A reported address whose payment credential is {@code keyHash}, if any. */
    public java.util.Optional<byte[]> addressOf(byte[] keyHash) {
        return addresses.stream().filter(address -> {
            int type = (address[0] & 0xff) >>> 4;
            return (type == 0 || type == 2 || type == 4 || type == 6)
                    && Arrays.equals(Arrays.copyOfRange(address, 1, 29), keyHash);
        }).findFirst().map(byte[]::clone);
    }

    static boolean contains(List<byte[]> list, byte[] value) {
        return list.stream().anyMatch(v -> Arrays.equals(v, value));
    }

    private static void add(List<byte[]> list, byte[] value) {
        if (!contains(list, value)) list.add(value.clone());
    }

    private static List<byte[]> copy(List<byte[]> list) {
        return list.stream().map(byte[]::clone).toList();
    }
}
