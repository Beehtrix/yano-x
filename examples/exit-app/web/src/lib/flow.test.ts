import { describe, expect, it, vi } from 'vitest';
import { tag } from '../test/cborenc';
import { CIP113_VAULT, CIP113_VAULT_2, deployment, enterprise, INBOX_POLICY, output, PAY_KEY, PLB_SCRIPT, PLB_SCRIPT_2,
  STRANGER_KEY, TOKEN_POLICY, TOKEN_UNIT, TX_A, utxo, value, wallet, WALLET_ADDR } from '../test/txfixture';
import type { Builder, Exit, ManifestResponse } from './api';
import { balanceRecipient, cardAmount, fundingCandidates, MAX_FUNDING_UTXOS, prepare, signAndSubmit, submissionExpired,
  TTL_GRACE_MS, type FlowOptions, type Prepared } from './flow';
import { fromHex, toHex } from './hex';
import { ownershipOf, smartWalletAddress } from './ownership';
import type { Cip30Api } from './wallet';
import { LOVELACE } from './value';

const card = (amount: Exit['amount'], kind: Exit['kind'] = 'FORCED_BURN'): Exit => ({ id: 'x', kind, state: 'READY',
  amount, action: { kind } });

describe('the card amount the payout rule requires', () => {
  it('includes every carried asset of a forced burn, and the lovelace', () => {
    const inbox = INBOX_POLICY + '56'.repeat(32);
    const value = cardAmount(card({ unit: 'lovelace', quantity: '2000000', lovelace: '2000000',
      assets: [{ unit: TOKEN_UNIT, quantity: '40' }, { unit: TOKEN_POLICY + '01', quantity: '3' }] }));
    expect(value).toEqual(new Map([[LOVELACE, 2_000_000n], [TOKEN_UNIT, 40n], [TOKEN_POLICY + '01', 3n]]));
    expect(value!.has(inbox)).toBe(false);
  });

  it('takes a unit listed both as the main unit and in assets once', () => {
    expect(cardAmount(card({ unit: TOKEN_UNIT, quantity: '40', lovelace: '1500000',
      assets: [{ unit: TOKEN_UNIT, quantity: '40' }] }))).toEqual(new Map([[TOKEN_UNIT, 40n], [LOVELACE, 1_500_000n]]));
  });

  it('is null for a maintenance card or a malformed amount (the payout rule then refuses)', () => {
    expect(cardAmount(card(null, 'CONSOLIDATE'))).toBeNull();
    expect(cardAmount(card({ unit: 'unknown', quantity: '5' }))).toBeNull();
    expect(cardAmount(card({ unit: 'lovelace', quantity: '-5' }))).toBeNull();
    expect(cardAmount(card({ unit: 'lovelace', quantity: '5', assets: [{ unit: 'zz', quantity: '1' }] }))).toBeNull();
  });
});

describe('the funding the page offers the builder', () => {
  const own = ownershipOf(wallet(), 0, new Set());
  const plain = (i: number, ada: number, address = WALLET_ADDR) =>
    utxo(TX_A, i, output(address, value(ada * 1_000_000)));

  it('sends lovelace-only UTxOs at wallet key addresses, largest first', () => {
    const tokens = utxo(TX_A, 9, output(WALLET_ADDR, value(90_000_000, { [TOKEN_POLICY]: { '544f4b': 1 } })));
    const script = utxo(TX_A, 8, output(enterprise('dd'.repeat(28), 0, true), value(80_000_000)));
    const picked = fundingCandidates([plain(0, 5), tokens, plain(1, 50), script, plain(2, 20)], own, null);
    expect(picked).toEqual([plain(1, 50), plain(2, 20), plain(0, 5)]);
  });

  it('skips outputs with a datum or a reference script, so 100 of them do not hide a plain one (item 43)', () => {
    const datumHash = fromHex('77'.repeat(32));
    const withDatum = (i: number) => utxo(TX_A, i, output(WALLET_ADDR, value(90_000_000), [[2, [0, datumHash]]]));
    const withScript = utxo(TX_A, 300, output(WALLET_ADDR, value(90_000_000), [[3, tag(24, fromHex('8200'))]]));
    const legacyHash = utxo(TX_A, 301, [WALLET_ADDR, 90_000_000, fromHex('66'.repeat(32))]);
    const many = Array.from({ length: 100 }, (_, i) => withDatum(i));
    expect(fundingCandidates([...many, withScript, legacyHash, plain(200, 5)], own, null)).toEqual([plain(200, 5)]);
  });

  it('puts the requester key\'s UTxOs first and sends at most 100', () => {
    const other = enterprise(STRANGER_KEY);
    const withOther = ownershipOf({ ...wallet(), addresses: [WALLET_ADDR, other] }, 0, new Set());
    const many = Array.from({ length: 150 }, (_, i) => plain(i, 100 + i, other));
    const requester = plain(200, 1);
    const picked = fundingCandidates([...many, requester], withOther, PAY_KEY);
    expect(picked).toHaveLength(MAX_FUNDING_UTXOS);
    expect(picked[0]).toBe(requester);
    expect(picked[1]).toBe(plain(149, 249, other));
  });
});

describe('the balance-exit recipient', () => {
  const exit = (vaultId: string, kind: 'CIP113' | 'DEDICATED' = 'CIP113'): Exit => ({ id: 'b', kind: 'BALANCE_EXIT',
    state: 'READY', signer: PAY_KEY, vault: { kind, unit: 'lovelace', vaultId }, action: { kind: 'BALANCE_EXIT' } });
  const change = toHex(WALLET_ADDR);

  it('is the smart wallet of the selected CIP-113 vault\'s own PLB (item 25)', () => {
    expect(balanceRecipient(exit(CIP113_VAULT), change, deployment()))
      .toBe(toHex(smartWalletAddress(PLB_SCRIPT, PAY_KEY, 0)));
    expect(balanceRecipient(exit(CIP113_VAULT_2.toUpperCase()), change, deployment()))
      .toBe(toHex(smartWalletAddress(PLB_SCRIPT_2, PAY_KEY, 0)));
    expect(balanceRecipient(exit('11'.repeat(32), 'DEDICATED'), change, deployment())).toBe(change);
  });

  it('is the smart wallet for a vault the pinned manifest lists as CIP-113, whatever the card\'s kind', () => {
    expect(balanceRecipient(exit(CIP113_VAULT, 'DEDICATED'), change, deployment()))
      .toBe(toHex(smartWalletAddress(PLB_SCRIPT, PAY_KEY, 0)));
  });

  it('is refused for a CIP-113 vault the pinned manifest gives no PLB', () => {
    expect(() => balanceRecipient(exit('9e'.repeat(32)), change, deployment())).toThrow(/no programmable logic base/);
  });
});

describe('prepare', () => {
  function options(build = vi.fn()): FlowOptions {
    const view = wallet();
    const api = {
      getNetworkId: async () => 0,
      getUtxos: async () => view.utxos,
      getCollateral: async () => view.collateral,
      getChangeAddress: async () => toHex(WALLET_ADDR),
      getUsedAddresses: async () => [toHex(WALLET_ADDR)],
      getRewardAddresses: async () => [],
      signTx: async () => ''
    } as Cip30Api;
    return { builder: { build } as unknown as Builder, wallet: { key: 'w', name: 'w', api, networkId: 0 },
      deployment: deployment(), manifest: { networkId: 0 } as ManifestResponse, snapshot: null,
      maxFeeLovelace: 10_000_000n };
  }

  it('refuses a card whose displayed kind differs from its action\'s, before asking the builder', async () => {
    const build = vi.fn();
    const exit: Exit = { id: 'c', kind: 'CONSOLIDATE', state: 'READY', action: { kind: 'BALANCE_EXIT' } };
    await expect(prepare({ action: exit.action, exit, title: 't' }, options(build))).rejects
      .toThrow(/CONSOLIDATE.*BALANCE_EXIT/);
    expect(build).not.toHaveBeenCalled();
  });

  it('sends the bounded funding selection, not the whole wallet', async () => {
    const build = vi.fn().mockRejectedValue(new Error('stop'));
    const exit: Exit = { id: 'c', kind: 'EXIT_CLAIM', state: 'READY', action: { kind: 'EXIT_CLAIM' },
      amount: { unit: 'lovelace', quantity: '1' } };
    await expect(prepare({ action: exit.action, exit, title: 't' }, options(build))).rejects.toThrow('stop');
    const sent = build.mock.calls[0][0].wallet.utxos as string[];
    // The fixture wallet: 50 and 60 ADA plain, and 2 ADA with a token (left out).
    expect(sent).toEqual([wallet().utxos[2], wallet().utxos[0]]);
    expect(sent.every((hex) => !hex.includes(TOKEN_POLICY))).toBe(true);
  });

  it('does not sign a transaction with unverified inputs unless the user accepted the warning', async () => {
    const signTx = vi.fn();
    const opts = options(vi.fn());
    opts.wallet.api.signTx = signTx;
    const prepared = { input: { action: { kind: 'EXIT_CLAIM' }, title: 't' }, build: { unsignedTxCborHex: '84a0a0f5f6' },
      report: { ok: true, decoded: {}, txId: '00'.repeat(32), unverifiedInputs: ['11'.repeat(32) + '#0'] } } as unknown as
      Prepared;
    await expect(signAndSubmit(prepared, opts)).rejects.toThrow(/could not be verified/);
    expect(signTx).not.toHaveBeenCalled();
  });
});

describe('a submitted transaction that never lands', () => {
  const manifest = {} as ManifestResponse;
  const dep = deployment();
  const slotMs = (slot: number) => slot * 1000;
  it('is awaited until its TTL slot has passed by the grace period', () => {
    expect(submissionExpired(100n, dep, manifest, slotMs(100))).toBe(false);
    expect(submissionExpired(100n, dep, manifest, slotMs(100) + TTL_GRACE_MS)).toBe(false);
    expect(submissionExpired(100n, dep, manifest, slotMs(101) + TTL_GRACE_MS)).toBe(true);
  });
  it('is never declared expired without a TTL', () => {
    expect(submissionExpired(null, dep, manifest, slotMs(10_000_000))).toBe(false);
  });
});
