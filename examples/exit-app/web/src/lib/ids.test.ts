import { describe, expect, it } from 'vitest';
import { accountId, parseAccountIds, PAYMENT_KEY, STAKE_KEY } from './ids';

describe('account ids', () => {
  it('derive as blake2b-224("acct\\0" || kind || key hash)', () => {
    // Computed independently with Python's hashlib.blake2b(digest_size=28).
    expect(accountId(PAYMENT_KEY, 'aa'.repeat(28))).toBe('dce223746eea984e2eaccb1a308cbb1210e896b58f332e5d9033ce86');
    expect(accountId(STAKE_KEY, 'aa'.repeat(28))).toBe('a0a0bdbdeadc9b2e3f5ff0a7e42f99322778bf249aec010b57613ad0');
  });

  it('parse a typed list and refuse anything else', () => {
    expect(parseAccountIds(` 0x${'AB'.repeat(28)},\n${'cd'.repeat(28)} `)).toEqual(['ab'.repeat(28), 'cd'.repeat(28)]);
    expect(() => parseAccountIds('acct_test1xyz')).toThrow(/hex account id/);
  });
});
