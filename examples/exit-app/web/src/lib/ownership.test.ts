import { describe, expect, it } from 'vitest';
import { base, enterprise, output, PAY_KEY, PLB_SCRIPT, PLB_SCRIPT_2, rewardAddr, SMART_WALLET_ADDR, STAKE_KEY,
  STRANGER_KEY, TX_A, utxo, value, wallet, WALLET_ADDR } from '../test/txfixture';
import { ownershipOf, smartWalletAddress } from './ownership';
import { toHex } from './hex';

describe('which addresses are the wallet\'s', () => {
  it('counts reported key addresses and the enterprise address of a wallet key as key addresses', () => {
    const own = ownershipOf(wallet(), 0, new Set([PLB_SCRIPT]));
    expect(own.isWalletKeyAddress(WALLET_ADDR)).toBe(true);
    expect(own.isWalletKeyAddress(enterprise(PAY_KEY))).toBe(true);
    expect(own.isWalletKeyAddress(enterprise(PAY_KEY, 1))).toBe(false);
    expect(own.isWalletKeyAddress(base(PAY_KEY, STRANGER_KEY))).toBe(false);
    expect(own.isWalletKeyAddress(SMART_WALLET_ADDR)).toBe(false);
  });

  it('never counts a script address as a key address, even one the wallet reported', () => {
    const script = enterprise('dd'.repeat(28), 0, true);
    const own = ownershipOf(wallet({ utxos: [...wallet().utxos, utxo(TX_A, 7, output(script, value(5)))],
      addresses: [WALLET_ADDR, script] }), 0, new Set([PLB_SCRIPT]));
    expect(own.isWalletKeyAddress(script)).toBe(false);
    expect(own.utxos.has(`${TX_A}#7`)).toBe(true);
  });

  it('recognises a smart wallet only under the pinned PLB, the network and a wallet key as stake credential', () => {
    const own = ownershipOf(wallet({ rewardAddresses: [rewardAddr(STAKE_KEY)] }), 0, new Set([PLB_SCRIPT]));
    expect(own.isSmartWallet(smartWalletAddress(PLB_SCRIPT, PAY_KEY, 0))).toBe(true);
    expect(toHex(smartWalletAddress(PLB_SCRIPT, PAY_KEY, 0))).toBe(toHex(SMART_WALLET_ADDR));
    expect(own.isSmartWallet(smartWalletAddress(PLB_SCRIPT, STAKE_KEY, 0))).toBe(true);
    expect(own.isSmartWallet(smartWalletAddress(PLB_SCRIPT, STRANGER_KEY, 0))).toBe(false);
    expect(own.isSmartWallet(smartWalletAddress('99'.repeat(28), PAY_KEY, 0))).toBe(false);
    expect(own.isSmartWallet(smartWalletAddress(PLB_SCRIPT, PAY_KEY, 1))).toBe(false);
    expect(ownershipOf(wallet(), 0, new Set()).isSmartWallet(SMART_WALLET_ADDR)).toBe(false);
  });

  it('recognises any address of a wallet payment key on the network as a payment address, but not as a key address',
    () => {
      const own = ownershipOf(wallet(), 0, new Set());
      const otherStake = base(PAY_KEY, STRANGER_KEY);
      expect(own.isWalletPaymentAddress(otherStake)).toBe(true);
      expect(own.isWalletKeyAddress(otherStake)).toBe(false);
      expect(own.isWalletPaymentAddress(base(PAY_KEY, 'dd'.repeat(28), 0, 2))).toBe(true);
      expect(own.isWalletPaymentAddress(enterprise(PAY_KEY))).toBe(true);
      expect(own.isWalletPaymentAddress(base(PAY_KEY, STRANGER_KEY, 1))).toBe(false);
      expect(own.isWalletPaymentAddress(base(STRANGER_KEY, STAKE_KEY))).toBe(false);
      expect(own.isWalletPaymentAddress(enterprise(PAY_KEY, 0, true))).toBe(false);
      expect(own.isWalletPaymentAddress(rewardAddr(PAY_KEY))).toBe(false);
    });

  it('recognises a smart wallet under any of the pinned PLBs, one per CIP-113 vault (item 25)', () => {
    const own = ownershipOf(wallet(), 0, new Set([PLB_SCRIPT, PLB_SCRIPT_2]));
    expect(own.isSmartWallet(smartWalletAddress(PLB_SCRIPT, PAY_KEY, 0))).toBe(true);
    expect(own.isSmartWallet(smartWalletAddress(PLB_SCRIPT_2, PAY_KEY, 0))).toBe(true);
    expect(own.isSmartWallet(smartWalletAddress(PLB_SCRIPT_2, STRANGER_KEY, 0))).toBe(false);
    expect(own.isSmartWallet(smartWalletAddress('99'.repeat(28), PAY_KEY, 0))).toBe(false);
  });
});
