import { describe, expect, it } from 'vitest';
import { summaryText } from './format';

describe('summaryText', () => {
  it('shows the builder\'s summary object as text, as the live builder returns it', () => {
    expect(summaryText({ kind: 'FORCED_WITHDRAW', mode: 'NORMAL', height: 1430, vault: { kind: 'OPEN_LANE' },
      requestId: null, lockedLovelace: '1788650' }))
      .toBe('kind: FORCED_WITHDRAW · mode: NORMAL · height: 1430 · vault: {"kind":"OPEN_LANE"} · lockedLovelace: 1788650');
  });

  it('keeps a string and drops anything else', () => {
    expect(summaryText('Exit claim 1')).toBe('Exit claim 1');
    expect(summaryText(['a'])).toBe('');
    expect(summaryText(42)).toBe('');
    expect(summaryText(null)).toBe('');
  });
});
