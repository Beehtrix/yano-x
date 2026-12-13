import { describe, expect, it } from 'vitest';
import { cbor, map, tag, type Cbor } from '../test/cborenc';
import { ADA, base, deployment, DELEGATE_SCRIPT, encodeTx, enterprise, exitClaim, get, input, INBOX_ADDR, INBOX_POLICY,
  output, PAY_KEY, PLB_SCRIPT, PLB_SCRIPT_2, response, rewardAddr, set, SHARD_ADDR, SMART_WALLET_ADDR, STAKE_KEY, STRANGER_ADDR,
  STRANGER_KEY, sourceTx, TOKEN_POLICY, TOKEN_UNIT, TX_A, TX_B, TX_V, utxo, value, VAULT_ADDR, VAULT_SOURCE, wallet,
  WALLET_ADDR, type TxParts } from '../test/txfixture';
import { concat } from './cbor';
import { deploymentOf } from './deployment';
import { fromHex, toHex } from './hex';
import type { WalletView } from './ownership';
import type { ForcedRequestSpec } from './plutus';
import { checkTransaction, type BuildResponse, type CheckContext, type CheckReport, type RuleId } from './txcheck';
import { sortedInputs } from './txdecode';
import { LOVELACE } from './value';

const ada = (n: number) => new Map([[LOVELACE, BigInt(Math.round(n * ADA))]]);

function context(overrides: Partial<CheckContext> = {}): CheckContext {
  return { kind: 'EXIT_CLAIM', deployment: deployment(), nowSlot: 600n, cardAmount: ada(10), ...overrides };
}

function check(parts: TxParts, ctx: Partial<CheckContext> = {}, resp: Partial<BuildResponse> = {},
               view: WalletView = wallet()): CheckReport {
  return checkTransaction(response(parts, resp), view, context(ctx));
}

function failing(report: CheckReport): RuleId[] {
  return report.rules.filter((rule) => !rule.ok).map((rule) => rule.id);
}

function outputs(parts: TxParts): Cbor[] {
  return get(parts, 1) as Cbor[];
}

describe('a well-formed exit passes every rule', () => {
  it('accepts the EXIT_CLAIM fixture and reports what the wallet gains', () => {
    const report = check(exitClaim());
    expect(failing(report)).toEqual([]);
    expect(report.ok).toBe(true);
    expect(report.walletNet.get(LOVELACE)).toBe(9_700_000n);
    expect(report.supplement).toBe(0n);
    expect(report.outputs.map((o) => o.owner)).toEqual(['you', 'script', 'you']);
  });

  it('accepts a payout to the CIP-113 smart-wallet address the page chose (BALANCE_EXIT)', () => {
    const parts = set(exitClaim(), 1, [
      output(SMART_WALLET_ADDR, value(2 * ADA, { [TOKEN_POLICY]: { '544f4b': 40 } })),
      output(VAULT_ADDR, value(90 * ADA)),
      [WALLET_ADDR, value(50 * ADA - 300_000 - 2 * ADA)]
    ]);
    const card = new Map([[TOKEN_UNIT, 40n], [LOVELACE, 2_000_000n]]);
    const report = check(parts, { kind: 'BALANCE_EXIT', cardAmount: card, recipient: toHex(SMART_WALLET_ADDR) });
    expect(failing(report)).toEqual([]);
  });

  it('accepts an exit claim paid to the smart wallet of a second CIP-113 vault\'s PLB (item 25)', () => {
    const second = base(PLB_SCRIPT_2, PAY_KEY, 0, 1);
    const parts = set(exitClaim(), 1, [output(second, value(10 * ADA)), ...outputs(exitClaim()).slice(1)]);
    const report = check(parts);
    expect(failing(report)).toEqual([]);
    expect(report.outputs[0].owner).toBe('smart-wallet');
    expect(failing(check(parts, { deployment: deployment({ plbScriptHashes: new Set([PLB_SCRIPT]) }) })))
      .toEqual(['payout', 'outputs']);
  });

  it('allows a stake-key holder signing a balance exit, and a withdrawal from the delegate script', () => {
    const parts = set(exitClaim(), 14, tag(258, [fromHex(STAKE_KEY)]));
    expect(failing(check(parts, { kind: 'BALANCE_EXIT', recipient: toHex(WALLET_ADDR) }))).toEqual([]);
    expect(failing(check(set(exitClaim(), 5, map([rewardAddr(DELEGATE_SCRIPT, true), 0]))))).toEqual([]);
  });
});

describe('rule 1: wallet value', () => {
  it('refuses an output to a stranger taking wallet value', () => {
    const parts = set(exitClaim(), 1, [...outputs(exitClaim()).slice(0, 2),
      [WALLET_ADDR, value(47 * ADA - 300_000)], output(STRANGER_ADDR, value(3 * ADA))]);
    expect(failing(check(parts))).toEqual(expect.arrayContaining(['outputs']));
  });

  it('refuses wallet value moved to a deployment script beyond the supplement cap', () => {
    const parts = set(exitClaim(), 1, [outputs(exitClaim())[0], output(VAULT_ADDR, value(96 * ADA)),
      [WALLET_ADDR, value(44 * ADA - 300_000)]]);
    const report = check(parts);
    expect(failing(report)).toEqual(['wallet-value']);
    expect(report.rules.find((r) => r.id === 'wallet-value')!.detail.join()).toMatch(/supplement cap|above the cap/);
  });

  it('accepts a min-UTxO supplement under the cap and reports it', () => {
    const parts = set(exitClaim(), 1, [outputs(exitClaim())[0], output(VAULT_ADDR, value(90 * ADA)),
      output(SHARD_ADDR, value(1_500_000)), [WALLET_ADDR, value(50 * ADA - 300_000 - 1_500_000)]]);
    const report = check(parts);
    expect(failing(report)).toEqual([]);
    expect(report.supplement).toBe(1_500_000n);
  });

  it('refuses spending an extra wallet token that does not come back', () => {
    const parts = set(exitClaim(), 0, tag(258, [input(TX_V, 0), input(TX_A, 0), input(TX_A, 1)]));
    const withChange = set(parts, 1, [...outputs(exitClaim()).slice(0, 2), [WALLET_ADDR, value(52 * ADA - 300_000)]]);
    const report = check(withChange);
    expect(failing(report)).toContain('wallet-value');
    expect(report.rules.find((r) => r.id === 'wallet-value')!.detail.join()).toMatch(new RegExp(TOKEN_UNIT));
  });
});

describe('rule 1 is independent of the card', () => {
  it('refuses an understated card whose payout output 0 also takes a wallet input (diverted)', () => {
    // The vault pays 10 ADA, but the card claims 1 ADA. The builder also spends the wallet's 60 ADA input and routes it
    // into output 0, the wallet's smart wallet (controlled by the manifest's script, not the wallet's key).
    const parts = set(set(exitClaim(), 0, tag(258, [input(TX_V, 0), input(TX_A, 0), input(TX_A, 2)])), 1, [
      output(SMART_WALLET_ADDR, value(70 * ADA)), output(VAULT_ADDR, value(90 * ADA)),
      [WALLET_ADDR, value(50 * ADA - 300_000)]]);
    const witnessed = { ...parts, witnesses: [[5, [[0, 2, tag(121, []), [1, 2]]]]] as [number, Cbor][] };
    const report = check(witnessed, { kind: 'BALANCE_EXIT', cardAmount: ada(1), recipient: toHex(SMART_WALLET_ADDR) });
    expect(failing(report)).toEqual(['wallet-value']);
    expect(report.rules.find((r) => r.id === 'wallet-value')!.detail.join()).toMatch(/60300000 lovelace/);
  });

  it('refuses change to a smart-wallet address: it never counts toward the wallet and only output 0 may use it', () => {
    const parts = set(exitClaim(), 1, [...outputs(exitClaim()).slice(0, 2),
      output(SMART_WALLET_ADDR, value(50 * ADA - 300_000))]);
    const report = check(parts);
    expect(failing(report)).toEqual(['wallet-value', 'outputs']);
    expect(report.rules.find((r) => r.id === 'outputs')!.detail.join()).toMatch(/only a payout's output 0/);
    expect(report.outputs[2].owner).toBe('other');
  });

  it('refuses a collateral return to the smart wallet', () => {
    expect(failing(check(set(exitClaim(), 16, output(SMART_WALLET_ADDR, value(5 * ADA - 450_000))))))
      .toEqual(['collateral']);
  });

  it('refuses a smart-wallet output 0 for a kind that pays nothing', () => {
    const parts = set(exitClaim(), 1, [output(SMART_WALLET_ADDR, value(2 * ADA)), ...outputs(exitClaim()).slice(1)]);
    expect(failing(check(parts, { kind: 'CONSOLIDATE', cardAmount: null }))).toContain('outputs');
  });

  it('counts a key-address payout in what the wallet gains, but not in the rule', () => {
    const report = check(exitClaim());
    expect(report.walletNet.get(LOVELACE)).toBe(9_700_000n);
    expect(report.rules.find((r) => r.id === 'wallet-value')!.detail.join()).toMatch(/-300000 lovelace/);
  });
});

describe('rule 4: output 0 is the payout', () => {
  it('accepts a payout to a wallet payment key under another stake credential, only as output 0 (item 26)', () => {
    const otherStake = base(PAY_KEY, STRANGER_KEY);
    const parts = set(exitClaim(), 1, [output(otherStake, value(10 * ADA)), ...outputs(exitClaim()).slice(1)]);
    const report = check(parts);
    expect(failing(report)).toEqual([]);
    expect(report.outputs[0].owner).toBe('you');
    // Not as change, not as a collateral return, not on another network, not for a kind that pays nothing.
    const asChange = set(exitClaim(), 1, [...outputs(exitClaim()).slice(0, 2),
      [otherStake, value(50 * ADA - 300_000)]]);
    expect(failing(check(asChange))).toEqual(['wallet-value', 'outputs']);
    expect(failing(check(set(exitClaim(), 16, output(otherStake, value(5 * ADA - 450_000)))))).toEqual(['collateral']);
    const mainnet = set(exitClaim(), 1, [output(base(PAY_KEY, STRANGER_KEY, 1), value(10 * ADA)),
      ...outputs(exitClaim()).slice(1)]);
    expect(failing(check(mainnet))).toEqual(['payout', 'outputs']);
    expect(failing(check(parts, { kind: 'CONSOLIDATE', cardAmount: null }))).toEqual(['outputs']);
  });

  it('refuses a payout at another index than 0', () => {
    const [payout, vault, change] = outputs(exitClaim());
    const report = check(set(exitClaim(), 1, [vault, payout, change]));
    expect(failing(report)).toContain('payout');
    expect(report.rules.find((r) => r.id === 'payout')!.detail.join()).toMatch(/output 0 does not pay one of your/);
  });

  it('refuses a balance exit whose output 0 is not exactly the recipient the page chose, even another wallet address',
    () => {
      const report = check(exitClaim(), { kind: 'BALANCE_EXIT', recipient: toHex(SMART_WALLET_ADDR) });
      expect(failing(report)).toEqual(['payout']);
      expect(report.rules.find((r) => r.id === 'payout')!.detail.join()).toMatch(/recipient this page chose/);
      expect(failing(check(exitClaim(), { kind: 'BALANCE_EXIT', recipient: null }))).toEqual(['payout']);
    });

  it('requires every carried token of the card at output 0', () => {
    const card = new Map([[LOVELACE, 2_000_000n], [TOKEN_UNIT, 5n]]);
    const refund = enterprise(PAY_KEY);
    const parts = set(exitClaim(), 1, [output(refund, value(10 * ADA)), ...outputs(exitClaim()).slice(1)]);
    const report = check(parts, { kind: 'REFUND_RELEASED', cardAmount: card });
    expect(failing(report)).toEqual(['payout']);
  });

  it('refuses a declared payout for a kind that pays nothing', () => {
    const expected = { payTo: toHex(WALLET_ADDR), value: { lovelace: String(10 * ADA) } };
    expect(failing(check(exitClaim(), { kind: 'ACCEPT_PROVED', cardAmount: null }, { expected }))).toEqual(['payout']);
  });
});

describe('rule 6: required signers bound to the kind', () => {
  const signed = (...keys: string[]) => set(exitClaim(), 14, tag(258, keys.map((k) => fromHex(k))));

  it('refuses any required signer for a permissionless kind', () => {
    for (const kind of ['EXIT_CLAIM', 'ACCEPT_PROVED', 'CONSOLIDATE', 'ENTER_EXIT_MODE'] as const) {
      const ctx = kind === 'EXIT_CLAIM' ? {} : { kind, cardAmount: null };
      expect(failing(check(signed(PAY_KEY), ctx)), kind).toContain('signers');
    }
  });

  it('refuses a consolidate, accept or enter card that returns a holder-signed balance exit', () => {
    const balanceExit = signed(PAY_KEY);
    const expected = { payTo: toHex(WALLET_ADDR), value: { lovelace: String(10 * ADA) } };
    for (const kind of ['ACCEPT_PROVED', 'CONSOLIDATE', 'ENTER_EXIT_MODE'] as const) {
      const report = check(balanceExit, { kind, cardAmount: null }, { expected });
      expect(failing(report), kind).toEqual(['payout', 'signers']);
    }
  });

  it('allows at most one wallet key for a balance exit or a refund', () => {
    const balance = { kind: 'BALANCE_EXIT' as const, recipient: toHex(WALLET_ADDR) };
    expect(failing(check(signed(PAY_KEY), balance))).toEqual([]);
    expect(failing(check(signed(PAY_KEY, STAKE_KEY), balance))).toEqual(['signers']);
    expect(failing(check(signed(STRANGER_KEY), balance))).toEqual(['signers']);
    for (const kind of ['REFUND_RELEASED', 'REFUND_UNCREDITED', 'REFUND_ABSENT'] as const) {
      expect(failing(check(signed(PAY_KEY), { kind })), kind).toEqual([]);
      expect(failing(check(signed(PAY_KEY, STAKE_KEY), { kind })), kind).toEqual(['signers']);
      expect(failing(check(signed(STRANGER_KEY), { kind })), kind).toEqual(['signers']);
    }
  });

  it('refuses a burn that asks for a signature', () => {
    expect(failing(check(signed(PAY_KEY), { kind: 'FORCED_BURN' }))).toContain('signers');
  });
});

describe('rule 12: inputs', () => {
  it('refuses an input the wallet did not report that carries no spend redeemer', () => {
    // A key-locked UTxO the page never saw (it sorts last, so the vault's redeemer index is unchanged).
    const unseen = 'f1'.repeat(32);
    const parts = set(exitClaim(), 0, tag(258, [input(TX_V, 0), input(TX_A, 0), input(unseen, 7)]));
    const report = check(parts);
    expect(failing(report)).toEqual(['inputs']);
    expect(report.rules.find((r) => r.id === 'inputs')!.detail.join()).toMatch(new RegExp(`${unseen}#7`));
  });

  it('refuses a script input whose redeemer points at another index in the sorted input set', () => {
    const misplaced = { ...exitClaim(), witnesses: [[5, [[0, 0, tag(121, []), [1, 2]]]]] as [number, Cbor][] };
    expect(failing(check(misplaced))).toEqual(['inputs']);
    const mintOnly = { ...exitClaim(), witnesses: [[5, [[1, 1, tag(121, []), [1, 2]]]]] as [number, Cbor][] };
    expect(failing(check(mintOnly))).toEqual(['inputs']);
  });

  it('accepts the redeemer in the Conway map form', () => {
    const asMap = { ...exitClaim(), witnesses: [[5, map([[0, 1], [tag(121, []), [1, 2]]])]] as [number, Cbor][] };
    expect(failing(check(asMap))).toEqual([]);
  });

  const inputsDetail = (report: CheckReport) => report.rules.find((r) => r.id === 'inputs')!.detail.join(' | ');

  it('warns, without refusing, on a script input whose creating transaction did not come with the build', () => {
    for (const inputTxs of [[], undefined]) {
      const report = check(exitClaim(), {}, { inputTxs });
      expect(failing(report)).toEqual([]);
      expect(report.ok).toBe(true);
      expect(report.unverifiedInputs).toEqual([`${TX_V}#0`]);
      const rule = report.rules.find((r) => r.id === 'inputs')!;
      expect(rule.warning).toBe(true);
      expect(inputsDetail(report)).toMatch(new RegExp(`Not verified: 1 input.*txs/\\{hash\\}/cbor.*${TX_V}#0`));
    }
    // With its source, nothing is left to accept.
    expect(check(exitClaim()).unverifiedInputs).toEqual([]);
    expect(check(exitClaim()).rules.find((r) => r.id === 'inputs')!.warning).toBeUndefined();
  });

  it('still refuses an unverified input with no spend redeemer, or any unreported input of a forced request', () => {
    const noRedeemer = { ...exitClaim(), witnesses: [[5, []]] as [number, Cbor][] };
    const report = check(noRedeemer, {}, { inputTxs: [] });
    expect(failing(report)).toEqual(['inputs']);
    expect(report.unverifiedInputs).toEqual([]);
    expect(inputsDetail(report)).toMatch(/has no spend redeemer/);
  });

  it('refuses a source transaction with another id, one without the output, and one that does not decode', () => {
    // The same outputs in another body: its id is not the input's, so it proves nothing about TX_V#0.
    const other = sourceTx(outputs(exitClaim()).slice(1, 2), 1_000_000);
    expect(other.txId).not.toBe(TX_V);
    const report = check(exitClaim(), {}, { inputTxs: [other.hex] });
    expect(failing(report)).toEqual([]);
    expect(report.unverifiedInputs).toEqual([`${TX_V}#0`]);
    const missing = set(exitClaim(), 0, tag(258, [input(TX_V, 5), input(TX_A, 0)]));
    expect(inputsDetail(check(missing))).toMatch(new RegExp(`${TX_V}#5 .*has no output 5`));
    const junk = check(exitClaim(), {}, { inputTxs: [VAULT_SOURCE.hex, '8100'] });
    expect(failing(junk)).toEqual(['inputs']);
    expect(inputsDetail(junk)).toMatch(/source transaction 1 cannot be read/);
  });

  /** Adds {@code extra} to the exit claim's inputs, with a spend redeemer for every non-wallet input. */
  function spending(parts: TxParts, extra: string[]): TxParts {
    const inputs = [`${TX_V}#0`, `${TX_A}#0`, ...extra];
    const sorted = sortedInputs(inputs);
    const redeemers = sorted.flatMap((op, index) => op.startsWith(TX_A) ? [] : [[0, index, tag(121, []), [1, 2]]]);
    const withInputs = set(parts, 0, tag(258, inputs.map((op) => input(op.split('#')[0], Number(op.split('#')[1])))));
    return { ...withInputs, witnesses: [[5, redeemers]] as [number, Cbor][] };
  }

  it('refuses an unreported UTxO at a wallet key, even with a redeemer, moved into a script output (item 22)', () => {
    // The page pays burn refunds and releases to the key's enterprise address; the wallet does not list this one.
    const unseen = sourceTx([output(enterprise(PAY_KEY), value(40 * ADA))]);
    const parts = spending(set(exitClaim(), 1, [outputs(exitClaim())[0], output(VAULT_ADDR, value(130 * ADA)),
      outputs(exitClaim())[2]]), [`${unseen.txId}#0`]);
    const report = check(parts, {}, { inputTxs: [VAULT_SOURCE.hex, unseen.hex] });
    expect(failing(report)).toEqual(['inputs']);
    expect(inputsDetail(report)).toMatch(new RegExp(`${unseen.txId}#0 is at ${toHex(enterprise(PAY_KEY))}, which is `
      + 'neither'));
    // With no source at all it cannot be told apart from a script input: only the warning stands between them.
    const bare = check(parts);
    expect(failing(bare)).toEqual([]);
    expect(bare.unverifiedInputs).toEqual([`${unseen.txId}#0`]);
  });

  it('refuses the wallet\'s own CIP-113 smart wallet as an input of a balance exit (item 23)', () => {
    const smart = sourceTx([output(SMART_WALLET_ADDR, value(2 * ADA, { [TOKEN_POLICY]: { '544f4b': 40 } }))]);
    let parts = set(exitClaim(), 1, [outputs(exitClaim())[0],
      output(VAULT_ADDR, value(92 * ADA, { [TOKEN_POLICY]: { '544f4b': 40 } })), outputs(exitClaim())[2]]);
    parts = set(spending(parts, [`${smart.txId}#0`]), 14, tag(258, [fromHex(PAY_KEY)]));
    const report = check(parts, { kind: 'BALANCE_EXIT', recipient: toHex(WALLET_ADDR) },
      { inputTxs: [VAULT_SOURCE.hex, smart.hex] });
    expect(failing(report)).toEqual(['inputs']);
    expect(inputsDetail(report)).toMatch(new RegExp(`${smart.txId}#0 is at ${toHex(SMART_WALLET_ADDR)}`));
  });

  it('refuses a smart wallet even when an unpinned manifest lists it as a script address (item 36)', () => {
    // An unpinned builder chooses the script list: here it names the user's smart wallet, under a PLB the page does
    // not know, as one of its script addresses. The input rule refuses it by the wallet's own key.
    const unknownPlb = 'f9'.repeat(28);
    const smartAddress = base(unknownPlb, PAY_KEY, 0, 1);
    const false_ = deploymentOf({ networkId: 0, chainId: 'exit-test', forcedInbox: { policyId: INBOX_POLICY,
      address: toHex(INBOX_ADDR) }, vaults: [{ address: toHex(VAULT_ADDR), shardAddress: toHex(SHARD_ADDR) }],
    smartWalletAddress: toHex(smartAddress) });
    expect(false_.scriptAddresses.has(toHex(smartAddress))).toBe(true);
    const smart = sourceTx([output(smartAddress, value(2 * ADA, { [TOKEN_POLICY]: { '544f4b': 40 } }))]);
    let parts = set(exitClaim(), 1, [outputs(exitClaim())[0],
      output(VAULT_ADDR, value(92 * ADA, { [TOKEN_POLICY]: { '544f4b': 40 } })), outputs(exitClaim())[2]]);
    parts = set(spending(parts, [`${smart.txId}#0`]), 14, tag(258, [fromHex(PAY_KEY)]));
    const ctx = { kind: 'BALANCE_EXIT' as const, recipient: toHex(WALLET_ADDR), deployment: false_ };
    const report = check(parts, ctx, { inputTxs: [VAULT_SOURCE.hex, smart.hex] });
    expect(failing(report)).toEqual(['inputs']);
    expect(inputsDetail(report)).toMatch(new RegExp(`${smart.txId}#0 is at an address staked to your key`));
    expect(inputsDetail(report)).not.toMatch(/neither one of your wallet's UTxOs nor/);
    // Staked to the wallet's stake key, it is refused too.
    const byStake = sourceTx([output(base(unknownPlb, STAKE_KEY, 0, 1), value(2 * ADA))]);
    const stakeParts = set(spending(exitClaim(), [`${byStake.txId}#0`]), 1, [outputs(exitClaim())[0],
      output(VAULT_ADDR, value(92 * ADA)), outputs(exitClaim())[2]]);
    const scripts = new Set([...false_.scriptAddresses, toHex(base(unknownPlb, STAKE_KEY, 0, 1))]);
    expect(inputsDetail(check(stakeParts, { deployment: { ...false_, scriptAddresses: scripts } },
      { inputTxs: [VAULT_SOURCE.hex, byStake.hex] }))).toMatch(/staked to your key/);
  });

  it('refuses an input whose source output does not decode, and ignores an undecodable sibling (item 38)', () => {
    const mixed = sourceTx([[VAULT_ADDR], output(VAULT_ADDR, value(40 * ADA))]);
    const spendBroken = spending(set(exitClaim(), 1, [outputs(exitClaim())[0], output(VAULT_ADDR, value(130 * ADA)),
      outputs(exitClaim())[2]]), [`${mixed.txId}#0`]);
    const broken = check(spendBroken, {}, { inputTxs: [VAULT_SOURCE.hex, mixed.hex] });
    expect(failing(broken)).toEqual(['inputs']);
    expect(inputsDetail(broken)).toMatch(new RegExp(`${mixed.txId}#0 .*its source output cannot be read`));
    const spendGood = spending(set(exitClaim(), 1, [outputs(exitClaim())[0], output(VAULT_ADDR, value(130 * ADA)),
      outputs(exitClaim())[2]]), [`${mixed.txId}#1`]);
    expect(failing(check(spendGood, {}, { inputTxs: [VAULT_SOURCE.hex, mixed.hex] }))).toEqual([]);
  });

  it('refuses any input the wallet did not report in a forced posting, even a proved deployment script input', () => {
    for (const kind of ['FORCED_WITHDRAW', 'FORCED_RELEASE'] as const) {
      const parts = { ...set(forcedRequest(), 0, tag(258, [input(TX_A, 0), input(TX_V, 0)])),
        witnesses: [[5, [[0, 1, tag(121, []), [1, 2]], [1, 0, tag(121, []), [1, 2]]]]] as [number, Cbor][] };
      const report = check(parts, request({ kind }));
      expect(failing(report), kind).toEqual(['inputs']);
      expect(inputsDetail(report)).toMatch(new RegExp(`${TX_V}#0 .*a forced request spends only your wallet's`));
    }
  });
});

describe('rule 2: fee', () => {
  it('refuses a fee above the cap', () => {
    let parts = set(exitClaim(), 2, 11 * ADA);
    parts = set(parts, 1, [...outputs(exitClaim()).slice(0, 2), [WALLET_ADDR, value(39 * ADA)]]);
    expect(failing(check(parts))).toEqual(['fee']);
  });

  it('honours a lower configured cap', () => {
    expect(failing(check(exitClaim(), { limits: { maxFeeLovelace: 200_000n } }))).toContain('fee');
  });

  it('refuses a fee that differs from the body\'s fee field', () => {
    expect(failing(check(exitClaim(), {}, { fee: '200000' }))).toEqual(['fee']);
  });
});

describe('rule 3: collateral', () => {
  it('refuses collateral that is not the wallet\'s', () => {
    expect(failing(check(set(exitClaim(), 13, [input(TX_V, 5)])))).toContain('collateral');
  });

  it('refuses a collateral return to a stranger', () => {
    expect(failing(check(set(exitClaim(), 16, output(STRANGER_ADDR, value(4_550_000)))))).toContain('collateral');
  });

  it('refuses total collateral above the cap', () => {
    const big = utxo(TX_B, 1, output(WALLET_ADDR, value(80 * ADA)));
    let parts = set(exitClaim(), 13, [input(TX_B, 1)]);
    parts = set(parts, 16, output(WALLET_ADDR, value(55 * ADA)));
    parts = set(parts, 17, 25 * ADA);
    expect(failing(check(parts, {}, {}, wallet({ collateral: [big] })))).toEqual(['collateral']);
  });

  it('reports the collateral at risk from the inputs and the return, not the total field (item 42)', () => {
    expect(check(exitClaim()).collateralAtRisk).toBe(450_000n);
    // 5 ADA of collateral, no return and no total-collateral field: all 5 ADA are at risk.
    const bare = check(set(set(exitClaim(), 16, undefined), 17, undefined));
    expect(failing(bare)).toEqual([]);
    expect(bare.collateralAtRisk).toBe(5n * BigInt(ADA));
    expect(check(set(set(exitClaim(), 13, undefined), 16, undefined)).collateralAtRisk).toBe(0n);
  });
});

describe('rule 4: payout', () => {
  it('refuses a missing expected payout', () => {
    const expected = { payTo: toHex(enterprise(PAY_KEY)), value: { lovelace: String(10 * ADA) } };
    expect(failing(check(exitClaim(), {}, { expected }))).toEqual(['payout']);
  });

  it('refuses a payout below the card\'s amount even when change could cover it', () => {
    // Before: found by rule 1 (the change counted as the payout). Now output 0 is the payout, so rule 4 refuses it.
    const parts = set(exitClaim(), 1, [output(WALLET_ADDR, value(5 * ADA)), output(VAULT_ADDR, value(95 * ADA)),
      [WALLET_ADDR, value(50 * ADA - 300_000)]]);
    const report = check(parts);
    expect(report.ok).toBe(false);
    expect(failing(report)).toEqual(['payout']);
  });

  it('lets the builder\'s expected raise the bar but not lower it', () => {
    const raised = { payTo: toHex(WALLET_ADDR), value: { lovelace: String(12 * ADA) } };
    expect(failing(check(exitClaim(), {}, { expected: raised }))).toEqual(['payout']);
    const lowered = { payTo: toHex(WALLET_ADDR), value: { lovelace: '1' } };
    const parts = set(exitClaim(), 1, [output(WALLET_ADDR, value(ADA)), output(VAULT_ADDR, value(99 * ADA)),
      [WALLET_ADDR, value(50 * ADA - 300_000)]]);
    expect(check(parts, {}, { expected: lowered }).ok).toBe(false);
  });

  it('refuses a declared payout to an address that is not the wallet\'s', () => {
    const expected = { payTo: toHex(STRANGER_ADDR), value: { lovelace: String(10 * ADA) } };
    expect(failing(check(exitClaim(), {}, { expected }))).toContain('payout');
  });

  it('refuses a payout kind with no amount to require, and a payout to another recipient than the page chose', () => {
    expect(failing(check(exitClaim(), { cardAmount: null }))).toContain('payout');
    const other = toHex(base(PAY_KEY, STRANGER_KEY));
    expect(failing(check(exitClaim(), { kind: 'BALANCE_EXIT', recipient: other }))).toContain('payout');
  });
});

describe('rule 5: minting', () => {
  it('refuses an unexpected mint', () => {
    const parts = set(exitClaim(), 9, map([fromHex(TOKEN_POLICY), map([fromHex('01'), 1])]));
    expect(failing(check(parts))).toContain('mint');
  });
});

describe('rule 6: required signers', () => {
  it('refuses a required signer that is not the wallet\'s key', () => {
    const parts = set(exitClaim(), 14, tag(258, [fromHex(PAY_KEY), fromHex(STRANGER_KEY)]));
    expect(failing(check(parts))).toEqual(['signers']);
  });
});

describe('rule 7: network and validity', () => {
  it('refuses a body network id that is not the deployment\'s', () => {
    expect(failing(check(set(exitClaim(), 15, 1)))).toContain('network');
  });

  it('refuses a wallet output on another network', () => {
    const mainnet = base(PAY_KEY, STAKE_KEY, 1);
    const parts = set(exitClaim(), 1, [...outputs(exitClaim()).slice(0, 2), [mainnet, value(50 * ADA - 300_000)]]);
    expect(failing(check(parts, {}, {}, wallet({ addresses: [WALLET_ADDR, mainnet] })))).toContain('network');
  });

  it('refuses an expired TTL and a missing one', () => {
    expect(failing(check(exitClaim(), { nowSlot: 1000n }))).toEqual(['network']);
    expect(failing(check(set(exitClaim(), 3, undefined)))).toEqual(['network']);
  });
});

describe('rule 8: transaction id', () => {
  it('refuses a body changed after the id was computed', () => {
    const original = response(exitClaim());
    const tampered = response(set(exitClaim(), 18, tag(258, [input(TX_V, 9)])));
    const report = checkTransaction({ ...tampered, txId: original.txId }, wallet(), context());
    expect(failing(report)).toEqual(['tx-id']);
  });
});

describe('rule 9: output allow-list', () => {
  it('refuses an output to a script the deployment does not pin, and a smart wallet staked to a stranger', () => {
    const unknownScript = enterprise('99'.repeat(28), 0, true);
    const parts = set(exitClaim(), 1, [...outputs(exitClaim()), output(unknownScript, value(ADA))]);
    expect(failing(check(parts))).toContain('outputs');
    const strangerSmart = base(PLB_SCRIPT, STRANGER_KEY, 0, 1);
    const smart = set(exitClaim(), 1, [...outputs(exitClaim()), output(strangerSmart, value(ADA))]);
    expect(failing(check(smart))).toContain('outputs');
  });
});

describe('rule 10: body allow-list', () => {
  it('refuses certificates, votes, proposals, donations and auxiliary data', () => {
    expect(failing(check(set(exitClaim(), 4, [[0, [0, fromHex(STAKE_KEY)]]])))).toEqual(['body']);
    expect(failing(check(set(exitClaim(), 19, map())))).toEqual(['body']);
    expect(failing(check(set(exitClaim(), 20, [])))).toEqual(['body']);
    expect(failing(check(set(exitClaim(), 22, 1)))).toContain('body');
    expect(failing(check({ ...exitClaim(), aux: map() }))).toEqual(['body']);
  });

  it('refuses withdrawals from a key reward account or an unpinned script', () => {
    expect(failing(check(set(exitClaim(), 5, map([rewardAddr(STAKE_KEY), 0]))))).toEqual(['body']);
    expect(failing(check(set(exitClaim(), 5, map([rewardAddr('98'.repeat(28), true), 0]))))).toEqual(['body']);
  });

  it('refuses a builder witness set that is an indefinite-length map', () => {
    const { tx } = encodeTx(exitClaim());
    const hex = toHex(tx);
    const witness = toHex(cbor(map(...exitClaim().witnesses)));
    const indefinite = hex.replace(witness, 'bf' + witness.slice(2) + 'ff');
    const report = checkTransaction({ ...response(exitClaim()), unsignedTxCborHex: indefinite }, wallet(), context());
    expect(failing(report)).toEqual(['body']);
  });

  it('refuses a transaction marked invalid and a builder witness set with key signatures', () => {
    expect(failing(check({ ...exitClaim(), valid: false }))).toEqual(['body']);
    const witnessed = { ...exitClaim(), witnesses: [[0, [[fromHex('11'.repeat(32)), fromHex('22'.repeat(64))]]],
      ...exitClaim().witnesses] as [number, Cbor][] };
    expect(failing(check(witnessed))).toEqual(['body']);
  });
});

// ------------------------------------------------------------------ forced requests (rules 5 and 11)

const SPEC: ForcedRequestSpec = { accountId: '12'.repeat(28), vaultId: '34'.repeat(32), amount: 500n,
  recipient: toHex(WALLET_ADDR), requesterKeyHash: PAY_KEY };
const REQUEST_ID = '56'.repeat(32);

function forcedDatum(spec: ForcedRequestSpec, postedAtMs: number): Uint8Array {
  return cbor(tag(121, [fromHex(spec.accountId), fromHex(spec.vaultId),
    spec.amount === null ? tag(122, []) : tag(121, [spec.amount]), fromHex(spec.recipient),
    fromHex(spec.requesterKeyHash), postedAtMs]));
}

function forcedRequest(datum = forcedDatum(SPEC, 1_000_000), inboxLovelace = 2 * ADA): TxParts {
  return {
    body: [
      [0, tag(258, [input(TX_A, 0)])],
      [1, [
        output(INBOX_ADDR, value(inboxLovelace, { [INBOX_POLICY]: { [REQUEST_ID]: 1 } }), [[2, [1, tag(24, datum)]]]),
        [WALLET_ADDR, value(50 * ADA - inboxLovelace - 400_000)]
      ]],
      [2, 400_000], [3, 1000], [8, 900],
      [9, map([fromHex(INBOX_POLICY), map([fromHex(REQUEST_ID), 1])])],
      [11, fromHex('5d'.repeat(32))],
      [13, [input(TX_B, 0)]],
      [14, tag(258, [fromHex(PAY_KEY)])]
    ],
    witnesses: [[5, [[1, 0, tag(121, []), [1, 2]]]]],
    valid: true,
    aux: null
  };
}

const request = (ctx: Partial<CheckContext> = {}) => ({ kind: 'FORCED_WITHDRAW' as const, cardAmount: null,
  request: SPEC, ...ctx });

describe('forced requests', () => {
  it('accepts the request the user entered, minting one inbox token', () => {
    const report = check(forcedRequest(), request());
    expect(failing(report)).toEqual([]);
    expect(report.requestDeposit).toBe(2_000_000n);
  });

  it('reads the datum from any serialization, such as indefinite-length lists', () => {
    const fields = [fromHex(SPEC.accountId), fromHex(SPEC.vaultId), tag(121, [500]), fromHex(SPEC.recipient),
      fromHex(PAY_KEY), 1_000_000].map((f) => cbor(f));
    const indefinite = concat(fromHex('d8799f'), ...fields, fromHex('ff'));
    expect(failing(check(forcedRequest(indefinite), request()))).toEqual([]);
  });

  it('refuses a datum that differs from what the user entered', () => {
    const report = check(forcedRequest(forcedDatum({ ...SPEC, amount: 900n }, 1_000_000)), request());
    expect(failing(report)).toEqual(['request']);
    expect(report.rules.find((r) => r.id === 'request')!.detail.join()).toMatch(/amount/);
    expect(failing(check(forcedRequest(forcedDatum({ ...SPEC, recipient: toHex(STRANGER_ADDR) }, 1_000_000)),
      request()))).toEqual(['request']);
  });

  it('refuses a posting time outside the validity window', () => {
    expect(failing(check(forcedRequest(forcedDatum(SPEC, 2_000_000)), request()))).toEqual(['request']);
  });

  it('refuses an inbox deposit above the cap', () => {
    expect(failing(check(forcedRequest(undefined, 6 * ADA), request()))).toContain('request');
  });

  it('refuses two inbox outputs and an inbox output elsewhere than the inbox address', () => {
    const twice = set(forcedRequest(), 1, [...outputs(forcedRequest()), output(INBOX_ADDR,
      value(ADA, { [INBOX_POLICY]: { [REQUEST_ID]: 1 } }))]);
    expect(failing(check(twice, request()))).toContain('request');
    const parts = forcedRequest();
    const moved = set(parts, 1, [output(VAULT_ADDR, value(2 * ADA, { [INBOX_POLICY]: { [REQUEST_ID]: 1 } }),
      [[2, [1, tag(24, forcedDatum(SPEC, 1_000_000))]]]), outputs(parts)[1]]);
    expect(failing(check(moved, request()))).toContain('request');
  });

  it('refuses a request minting two tokens or under another policy', () => {
    const two = set(forcedRequest(), 9, map([fromHex(INBOX_POLICY), map([fromHex(REQUEST_ID), 2])]));
    expect(failing(check(two, request()))).toContain('mint');
    const foreign = set(forcedRequest(), 9, map([fromHex(INBOX_POLICY), map([fromHex(REQUEST_ID), 1])],
      [fromHex(TOKEN_POLICY), map([fromHex('01'), 1])]));
    expect(failing(check(foreign, request()))).toContain('mint');
  });

  it('signs a request with exactly its requester, a key of this wallet', () => {
    expect(failing(check(set(forcedRequest(), 14, undefined), request()))).toEqual(['signers']);
    expect(failing(check(set(forcedRequest(), 14, tag(258, [fromHex(STAKE_KEY)])), request()))).toEqual(['signers']);
    expect(failing(check(set(forcedRequest(), 14, tag(258, [fromHex(PAY_KEY), fromHex(STAKE_KEY)])), request())))
      .toEqual(['signers']);
    const stranger = { ...SPEC, requesterKeyHash: STRANGER_KEY };
    const strangerTx = set(forcedRequest(forcedDatum(stranger, 1_000_000)), 14, tag(258, [fromHex(STRANGER_KEY)]));
    expect(failing(check(strangerTx, request({ request: stranger })))).toEqual(['signers']);
  });

  it('pays only the inbox and wallet key addresses', () => {
    const extra = set(forcedRequest(), 1, [...outputs(forcedRequest()), output(VAULT_ADDR, value(2 * ADA))]);
    expect(failing(check(extra, request()))).toContain('outputs');
  });

  it('accepts a burn refunding the requester\'s key address, and refuses a burn that mints', () => {
    const refund = enterprise(PAY_KEY);
    const burn: TxParts = {
      ...forcedRequest(),
      body: [
        [0, tag(258, [input(TX_V, 2), input(TX_A, 0)])],
        [1, [output(refund, value(2 * ADA)), [WALLET_ADDR, value(50 * ADA - 400_000)]]],
        [2, 400_000], [3, 1000],
        [9, map([fromHex(INBOX_POLICY), map([fromHex(REQUEST_ID), -1])])],
        [13, [input(TX_B, 0)]]
      ],
      // The inbox input TX_V#2 sorts after the wallet's TX_A#0: its spend redeemer has index 1.
      witnesses: [[5, [[0, 1, tag(121, []), [1, 2]], [1, 0, tag(122, []), [1, 2]]]]]
    };
    expect(failing(check(burn, { kind: 'FORCED_BURN', cardAmount: ada(2) }))).toEqual([]);
    const minting = set(burn, 9, map([fromHex(INBOX_POLICY), map([fromHex(REQUEST_ID), 1])]));
    expect(failing(check(minting, { kind: 'FORCED_BURN', cardAmount: ada(2) }))).toContain('mint');
  });
});

describe('a transaction that does not decode', () => {
  it('fails the decode rule and nothing else is claimed', () => {
    const report = checkTransaction({ ...response(exitClaim()), unsignedTxCborHex: toHex(cbor([1, 2])) }, wallet(),
      context());
    expect(report.ok).toBe(false);
    expect(report.rules.map((r) => r.id)).toEqual(['decode']);
  });
});
