import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { describe, expect, it } from 'vitest';
import { recoveryText, type Guidance } from './recovery';

/** The Java DepositRecovery's guidance for every case: the shape this client renders. */
const VECTORS = fileURLToPath(new URL(
  '../../../../ledgers/asset-payments/ledger/src/test/resources/asset-payments/recovery-vectors-v1.json',
  import.meta.url));
const vectors = JSON.parse(readFileSync(VECTORS, 'utf8')) as {
  cases: { name: string; input: { frozen: boolean; dedicated: boolean }; guidance: Guidance }[];
};

describe('rendering the node\'s recovery guidance', () => {
  it('covers every case of the vectors', () => {
    expect(vectors.cases.length).toBeGreaterThanOrEqual(35);
  });

  for (const entry of vectors.cases) {
    it(entry.name, () => {
      const text = recoveryText(entry.guidance) ?? '';
      for (const option of entry.guidance.options) expect(text.length).toBeGreaterThan(option.action.length);
      if (entry.input.frozen) expect(text).not.toMatch(/RELEASE_DEPOSIT|RefundReleased|CLAIM_DEPOSIT/);
      if (entry.input.dedicated) expect(text).not.toMatch(/RELEASE_DEPOSIT/);
      if (entry.guidance.refundNeeds === 'VALID_REFUND_ADDRESS_AND_KEY') {
        expect(text).toMatch(/refund address and refund key are valid/);
      }
    });
  }

  it('states every frozen-root alternative without picking one, and says when a credit left the balance', () => {
    const both = vectors.cases.find((entry) => entry.name === 'exit-frozen-height-unknown-claimed')!;
    expect(recoveryText(both.guidance)).toMatch(
      /BalanceExit if the frozen root records it credited.*RefundUncredited.*uncredited.*RefundAbsent.*no record/);
    const moved = vectors.cases.find((entry) => entry.name === 'exit-credited-balance-moved')!;
    expect(recoveryText(moved.guidance)).toMatch(/no longer in this holder's exit balance/);
  });

  it('never shows a release height it does not have (A20)', () => {
    const released: Guidance = { mode: 'NORMAL', options: [{ action: 'REFUND_RELEASED', when: 'ONCE_ANCHORED' }],
      refundNeeds: 'PAYABLE_REFUND_ADDRESS', anchorHeight: null };
    expect(recoveryText(released)).not.toMatch(/height 0|\(height/);
    expect(recoveryText({ ...released, anchorHeight: 12 })).toMatch(/\(height 12\)/);
  });
});
