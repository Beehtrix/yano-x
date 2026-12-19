import { describe, expect, it } from 'vitest';
import { manifestPin } from './deployment';
import { dataAvailabilityOf, proofSourcesText } from './trust';

describe('the data-availability field (ADR-059 D8g §9, r28)', () => {
  it('names each mode with its meaning, from the pinned manifest', () => {
    expect(dataAvailabilityOf({ dataAvailability: { mode: 'published' } }).label).toBe('PUBLISHED');
    expect(dataAvailabilityOf({ dataAvailability: { mode: 'member-retention' } }).meaning)
      .toMatch(/one member organization survives/);
    expect(dataAvailabilityOf({ dataAvailability: { mode: 'none' } }).label).toBe('OPERATORS_ONLY');
    expect(dataAvailabilityOf({}).label).toBe('UNSTATED');
    expect(dataAvailabilityOf({ dataAvailability: { mode: 'toString' } }).label).toBe('INVALID');
  });

  it('shows the store notices and never promises independent stores for a file-only demo (P5-5)', () => {
    const demo = dataAvailabilityOf({ dataAvailability: { mode: 'published', notices: ['local files only (demo)',
      'no independent store declared'] } });
    expect(demo.label).toBe('PUBLISHED');
    expect(demo.meaning).not.toMatch(/independent stores/);
    expect(demo.meaning).toMatch(/does not outlive the operators/);
    expect(demo.notices).toHaveLength(2);
    expect(demo.notices[0]).toMatch(/^Local files only \(demo\)/);
    expect(demo.notices[1]).toMatch(/^No independent store declared/);
    const plain = dataAvailabilityOf({ dataAvailability: { mode: 'published' } });
    expect(plain.meaning).toMatch(/only a store run independently of the operators outlives them/);
    expect(plain.notices).toEqual([]);
    expect(dataAvailabilityOf({ dataAvailability: { mode: 'published', notices: 'x' } }).notices).toEqual([]);
  });

  it('never takes the label from the builder\'s unpinned description', () => {
    const served = { dataAvailability: { mode: 'none' }, dataAvailabilityLabel: { label: 'PUBLISHED' } };
    expect(dataAvailabilityOf(served).label).toBe('OPERATORS_ONLY');
  });

  it('leaves the builder\'s own sources out of the pin', () => {
    const base = { chainId: 'x', dataAvailability: { mode: 'published' } };
    expect(manifestPin({ ...base, proofSources: { published: true }, dataAvailabilityLabel: { label: 'A' } }))
      .toBe(manifestPin(base));
    expect(manifestPin({ ...base, dataAvailability: { mode: 'none' } })).not.toBe(manifestPin(base));
  });

  it('says what this builder reads proofs from', () => {
    expect(proofSourcesText({ proofSources: { published: true, nodes: true } }))
      .toBe('This builder takes proofs from your saved snapshot, published data rebuilt from L1, the configured nodes.'
        + ' Every proof is checked against the root on L1.');
    expect(proofSourcesText({})).toMatch(/your saved snapshot\./);
  });
});
