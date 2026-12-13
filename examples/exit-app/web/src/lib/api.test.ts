import { describe, expect, it } from 'vitest';
import { sanitizeDiscovery, triggersOf } from './api';

const action = { kind: 'ACCEPT_PROVED' };

describe('discovery as the page shows it', () => {
  it('keeps maintenance counts in detail and gives the card no amount', () => {
    const { exits } = sanitizeDiscovery({ mode: 'NORMAL', exits: [
      { id: 'a', kind: 'ACCEPT_PROVED', state: 'READY', amount: null, detail: { deposits: 3 }, action },
      { id: 'c', kind: 'CONSOLIDATE', state: 'READY', amount: null, detail: { outputs: 5 },
        action: { kind: 'CONSOLIDATE' } }] });
    expect(exits.map((e) => [e.amount, e.detail])).toEqual([[null, { deposits: 3, outputs: undefined }],
      [null, { deposits: undefined, outputs: 5 }]]);
  });

  it('neutralises an amount without a string unit and decimal quantities', () => {
    const shapes = [{ deposits: 3 }, { unit: 'lovelace' }, { unit: 1, quantity: '1' },
      { unit: 'lovelace', quantity: 5 },
      { unit: 'lovelace', quantity: '1e3' }, { unit: 'lovelace', quantity: '1', lovelace: 'x' },
      { unit: 'lovelace', quantity: '1', assets: [{ unit: 'u' }] }, { unit: 'lovelace', quantity: '1', assets: 'x' }];
    const { exits } = sanitizeDiscovery({ exits: shapes.map((amount, i) => ({ id: `e${i}`, kind: 'EXIT_CLAIM',
      state: 'READY', amount, action: { kind: 'EXIT_CLAIM' } })) });
    expect(exits).toHaveLength(shapes.length);
    expect(exits.every((e) => e.amount === null)).toBe(true);
  });

  it('keeps a well-formed amount with its carried assets', () => {
    const amount = { unit: 'lovelace', quantity: '2000000', lovelace: '2000000',
      assets: [{ unit: 'ab'.repeat(28) + '01', quantity: '7' }] };
    const { exits } = sanitizeDiscovery({ exits: [{ id: 'b', kind: 'FORCED_BURN', state: 'READY', amount,
      action: { kind: 'FORCED_BURN' } }] });
    expect(exits[0].amount).toEqual(amount);
  });

  it('drops a card that is not an object with an id, a known kind and state, and an action', () => {
    const { exits, mode } = sanitizeDiscovery({ mode: 'EXIT', exits: [null, 'x', { id: 1, kind: 'EXIT_CLAIM',
      state: 'READY', action }, { id: 'k', kind: 'STEAL', state: 'READY', action }, { id: 's', kind: 'EXIT_CLAIM',
      state: 'DONE', action }, { id: 'n', kind: 'EXIT_CLAIM', state: 'READY' }, { id: 'v', kind: 'EXIT_CLAIM',
      state: 'READY', vault: { kind: 7 }, action: { kind: 'EXIT_CLAIM' } }] });
    expect(mode).toBe('EXIT');
    expect(exits.map((e) => e.id)).toEqual(['v']);
    expect(exits[0].vault).toBeNull();
  });

  it('reads the accounts discovery looked at', () => {
    const { accounts } = sanitizeDiscovery({ exits: [], accounts: [{ accountId: 'AA', credentialKind: 'STAKE_KEY',
      keyHash: 'BB', forcedRequests: 'BLOCKED', reason: 'why' }, { accountId: 3 }] });
    expect(accounts).toEqual([{ accountId: 'aa', credentialKind: 'STAKE_KEY', keyHash: 'bb', forcedRequests: 'BLOCKED',
      reason: 'why' }]);
  });
});

describe('exit-mode triggers from status', () => {
  it('keeps a censored trigger\'s request outpoint (item 34), lower-case, and drops a malformed one', () => {
    const request = `${'AB'.repeat(32)}#4`;
    const triggers = triggersOf({ mode: 'NORMAL', exitModeTriggers: [
      { name: 'censored', satisfied: true, request }, { name: 'censored', satisfied: true, request: 'nope' },
      { name: 'stale', satisfied: false }] });
    expect(triggers.map((t) => t.request)).toEqual([request.toLowerCase(), undefined, undefined]);
  });
});
