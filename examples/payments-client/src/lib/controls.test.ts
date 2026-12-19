import { describe, expect, it } from 'vitest';
import { accountControls, USDM, USDM_CONTROLS } from '../test/fixtures';
import {
  authorityRows, controlLabels, kycSummary, restrictionOf, restrictionText, transferRefusal, trustLabelText,
  withdrawalRefusal
} from './controls';
import { describeCode, setNodeRefusals } from './errors';

const OTHER = 'cd'.repeat(28);

describe('the controls pre-check (ADR-066 D4, D5a, D6), in AssetControls.transferRefusal\'s order', () => {
  it('lets an unrestricted transfer and withdrawal through', () => {
    expect(transferRefusal(accountControls(), accountControls({}, OTHER), USDM.vaultId)).toBeNull();
    expect(withdrawalRefusal(accountControls(), USDM.vaultId)).toBeNull();
  });

  it('refuses the issuer pause first, then the sender\'s hold and freeze, then the recipient\'s', () => {
    const all = accountControls({ held: true, frozen: true, issuerPaused: true });
    expect(transferRefusal(all, accountControls({ held: true }, OTHER), USDM.vaultId)).toBe('ASSET_PAUSED_BY_ISSUER');
    expect(transferRefusal(accountControls({ held: true, frozen: true }), null, USDM.vaultId)).toBe('ACCOUNT_HELD');
    expect(transferRefusal(accountControls({ frozen: true }), null, USDM.vaultId)).toBe('ACCOUNT_FROZEN');
    expect(transferRefusal(accountControls(), accountControls({ held: true, frozen: true }, OTHER), USDM.vaultId))
      .toBe('RECIPIENT_HELD');
    expect(transferRefusal(accountControls(), accountControls({ frozen: true }, OTHER), USDM.vaultId))
      .toBe('RECIPIENT_FROZEN');
    expect(withdrawalRefusal(accountControls({ frozen: true }), USDM.vaultId)).toBe('ACCOUNT_FROZEN');
  });

  it('applies a freeze to its asset only, and a hold to every asset', () => {
    const frozen = accountControls({ frozen: true });
    expect(transferRefusal(frozen, null, '01'.repeat(32))).toBeNull();
    expect(withdrawalRefusal(accountControls({ held: true }), '01'.repeat(32))).toBe('ACCOUNT_HELD');
  });

  it('reads the members\' status and transfersEnabled first, and a false canSend or canReceive as missing KYC', () => {
    expect(transferRefusal(accountControls(), null, USDM.vaultId, { vault: { status: 'TRANSFERS_PAUSED' } }))
      .toBe('TRANSFERS_PAUSED');
    // Both pauses at once: the members' status is checked first, as the ledger does.
    expect(transferRefusal(accountControls({ issuerPaused: true }), null, USDM.vaultId,
      { vault: { status: 'WIND_DOWN' } })).toBe('TRANSFERS_PAUSED');
    expect(transferRefusal(accountControls(), null, USDM.vaultId, { vault: { status: 'ACTIVE',
      transfersEnabled: false } })).toBe('TRANSFERS_PAUSED');
    const noKyc = accountControls();
    noKyc.assets[0] = { ...noKyc.assets[0], canSend: false, canReceive: false };
    expect(transferRefusal(noKyc, accountControls({}, OTHER), USDM.vaultId)).toBe('KYC_REQUIRED');
    expect(transferRefusal(accountControls(), noKyc, USDM.vaultId)).toBe('RECIPIENT_KYC_REQUIRED');
    // KYC and the members' pause never gate a withdrawal.
    expect(withdrawalRefusal(noKyc, USDM.vaultId, { status: 'TRANSFERS_PAUSED' })).toBeNull();
  });

  it('describes a restriction and every new refusal code in plain words', () => {
    expect(restrictionText(restrictionOf(accountControls({ frozen: true }), USDM.vaultId)))
      .toBe('The issuer has frozen this account for this asset. Sending and voluntary withdrawals are refused.');
    expect(restrictionText(restrictionOf(accountControls(), USDM.vaultId))).toBeNull();
    // ControlsJson.REFUSALS' codes (AssetControlsDomainApiTest checks the node serves each one).
    for (const code of ['ACCOUNT_FROZEN', 'RECIPIENT_FROZEN', 'ACCOUNT_HELD', 'RECIPIENT_HELD', 'ASSET_PAUSED_BY_ISSUER',
      'ISSUER_POWER_ABSENT', 'THRESHOLD_TOO_LOW', 'NO_ESCAPE_HATCH', 'KYC_REQUIRED', 'RECIPIENT_KYC_REQUIRED',
      'TRANSFERS_PAUSED', 'ASSET_HELD', 'EXIT_MODE', 'BELOW_MINIMUM', 'BALANCE_OVERFLOW', 'INSUFFICIENT_BALANCE',
      'NOT_FROZEN', 'NOT_PAUSED']) {
      expect(describeCode(code), code).toBeTruthy();
    }
    expect(describeCode('ACCOUNT_FROZEN')).toMatch(/never block deposits, forced withdrawals or exits; the asset's own L1 rules/);
  });
});

describe('the trust label additions (ADR-066 D9)', () => {
  it('lists each authority\'s M-of-N, the admin\'s for a role it holds, and skips a role whose power is not set', () => {
    expect(authorityRows(USDM_CONTROLS).map((row) => [row.role, row.mOfN, row.note])).toEqual([
      ['Issuer admin', '2-of-3', expect.stringContaining('holds every role')],
      ['Freezer', '1-of-1', 'or the admin'],
      ['Forced transfer', '2-of-2', 'or the admin'],
      ['Pauser', '2-of-3', 'held by the admin'],
    ]);
  });

  it('names the powers in plain words and keeps the asset-kind label apart', () => {
    expect(controlLabels(['ISSUER_CONTROLLED', ...USDM_CONTROLS.trustLabels]).map(trustLabelText)).toEqual([
      'Issuer can freeze accounts', 'Issuer can force transfers', 'Issuer can pause transfers']);
    expect(controlLabels(undefined)).toEqual([]);
  });
});

describe('KYC that the node cannot judge (no committed block time)', () => {
  it('is unknown: never shown as unverified, never a refusal', () => {
    const unknown = accountControls();
    unknown.assets[0] = { ...unknown.assets[0], canSend: null, canReceive: null, kycVerified: null };
    expect(transferRefusal(unknown, unknown, USDM.vaultId)).toBeNull();
    const view = { accountId: 'aa', committed: { height: 3, stateRoot: '' }, checkedAtBlockTimeMs: null,
      checkedAtHeight: 3, assets: [{ vaultId: USDM.vaultId, asset: USDM.asset, ticker: 'USDM', decimals: 6,
        kycEnabled: true, requireSender: true, requireReceiver: false, verified: null, canSendByKyc: null,
        canReceiveByKyc: true, attestations: [] }] };
    expect(transferRefusal(accountControls(), null, USDM.vaultId, { senderKyc: view })).toBeNull();
    expect(kycSummary(view, USDM.vaultId)).toMatchObject({ verified: null, text: expect.stringMatching(/unknown/) });
  });

  it('prefers the node\'s refusal words, keeping the client\'s table as the fallback', () => {
    setNodeRefusals({ RECIPIENT_FROZEN: 'Node words.', KYC_REQUIRED: 'Node words for KYC.' });
    expect(describeCode('RECIPIENT_FROZEN')).toBe('Node words.');
    // W10: the codes that qualify what still works keep this client's scoped text until the node words it so.
    expect(describeCode('KYC_REQUIRED')).toMatch(/KYC never gates deposits/);
    expect(describeCode('ACCOUNT_FROZEN')).toMatch(/frozen this account/);
    setNodeRefusals(undefined);
    expect(describeCode('RECIPIENT_FROZEN')).toMatch(/frozen the recipient/);
  });
});
