package org.yanoproject.x.exitapp;

import com.bloxbean.cardano.client.address.AddressProvider;
import com.bloxbean.cardano.client.address.Credential;
import com.bloxbean.cardano.client.common.model.Networks;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.walletauth.CardanoCredential;
import org.yanoproject.x.walletauth.WalletAuthorizer;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The wallet's identity from its CIP-30 addresses: payment keys, stake keys and the account ids they own, computed
 * exactly as the ledger and the QA tool do ({@code WalletAuthorizer.accountId(CardanoCredential.fromAddress(...))}).
 */
class WalletIdentityTest {
    static final byte[] PAYMENT = filled(0x11);
    static final byte[] STAKE = filled(0x22);
    static final byte[] SCRIPT = filled(0x33);

    static byte[] filled(int value) {
        byte[] out = new byte[28];
        Arrays.fill(out, (byte) value);
        return out;
    }

    @Test
    void accountIdsAreTheLedgersForThePaymentAndTheStakeKey() {
        byte[] base = AddressProvider.getBaseAddress(Credential.fromKey(PAYMENT), Credential.fromKey(STAKE),
                Networks.testnet()).getBytes();
        byte[] reward = AddressProvider.getRewardAddress(Credential.fromKey(STAKE), Networks.testnet()).getBytes();
        byte[] enterprise = AddressProvider.getEntAddress(Credential.fromKey(PAYMENT), Networks.testnet()).getBytes();

        WalletIdentity identity = WalletIdentity.of(List.of(base, reward, enterprise), 0, List.of());

        assertThat(identity.paymentKeys()).singleElement().isEqualTo(PAYMENT);
        assertThat(identity.stakeKeys()).singleElement().isEqualTo(STAKE);
        // The QA tool's accountId: WalletAuthorizer.accountId(CardanoCredential.fromAddress(raw address)).
        byte[] fromEnterprise = WalletAuthorizer.accountId(CardanoCredential.fromAddress(enterprise));
        byte[] fromReward = WalletAuthorizer.accountId(CardanoCredential.fromAddress(reward));
        assertThat(identity.accountIds()).hasSize(2);
        assertThat(identity.account(fromEnterprise)).isTrue();
        assertThat(identity.account(fromReward)).isTrue();
        assertThat(WalletIdentity.paymentAccount(PAYMENT, 0)).isEqualTo(fromEnterprise);
        assertThat(WalletIdentity.stakeAccount(STAKE, 0)).isEqualTo(fromReward);
        assertThat(identity.addressOf(PAYMENT)).contains(base);
    }

    @Test
    void scriptOtherNetworkAndMalformedAddressesAreIgnoredAndEnteredAccountsAreChecked() {
        byte[] script = AddressProvider.getEntAddress(Credential.fromScript(SCRIPT), Networks.testnet()).getBytes();
        byte[] mainnet = AddressProvider.getEntAddress(Credential.fromKey(PAYMENT), Networks.mainnet()).getBytes();
        byte[] scriptBase = AddressProvider.getBaseAddress(Credential.fromScript(SCRIPT), Credential.fromKey(STAKE),
                Networks.testnet()).getBytes();
        byte[] entered = filled(0x44);

        WalletIdentity identity = WalletIdentity.of(List.of(script, mainnet, scriptBase, new byte[] {0x60}), 0,
                List.of(entered));

        assertThat(identity.paymentKeys()).isEmpty();
        assertThat(identity.stakeKeys()).singleElement().isEqualTo(STAKE);
        assertThat(identity.account(entered)).isTrue();
        assertThatThrownBy(() -> WalletIdentity.of(List.of(), 0, List.of(new byte[27])))
                .hasMessageContaining("28 bytes");
    }
}
