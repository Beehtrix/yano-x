// @vitest-environment jsdom
import { cleanup, fireEvent, render, screen, within } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { sanitizeDiscovery, type StatusResponse } from '../lib/api';
import { ExitsPanel, HelpVaultPanel } from './Exits';

afterEach(() => cleanup());

const VAULT = { kind: 'OPEN_LANE', unit: 'lovelace', vaultId: '7a'.repeat(32) };

// Builder JSON as it arrives, through the same sanitising the page's discover call applies.
const discovered = sanitizeDiscovery({ mode: 'NORMAL', exits: [
  { id: 'claim', kind: 'EXIT_CLAIM', state: 'READY', vault: VAULT, amount: { unit: 'lovelace', quantity: '10000000',
    lovelace: '10000000' }, action: { kind: 'EXIT_CLAIM' } },
  { id: 'refund', kind: 'REFUND_ABSENT', state: 'READY', amount: { unit: 'lovelace', quantity: '2000000',
    lovelace: '2000000', assets: [{ unit: 'ab'.repeat(28) + '544f4b', quantity: '7' }] },
  action: { kind: 'REFUND_ABSENT' } },
  { id: 'bad', kind: 'EXIT_CLAIM', state: 'BLOCKED', amount: { outputs: 2 }, reason: 'no proof',
    action: { kind: 'EXIT_CLAIM' } },
  { id: 'accept', kind: 'ACCEPT_PROVED', state: 'READY', vault: VAULT, amount: null, detail: { deposits: 3 },
    action: { kind: 'ACCEPT_PROVED' } },
  { id: 'consolidate', kind: 'CONSOLIDATE', state: 'READY', vault: VAULT, amount: null, detail: { outputs: 1 },
    action: { kind: 'CONSOLIDATE' } }] }).exits;

const status: StatusResponse = { mode: 'NORMAL', exitModeTriggers: [] };

describe('the exits screen with maintenance cards', () => {
  it('renders every card: payouts with all their assets, maintenance counts, and a malformed amount as none', () => {
    render(<ExitsPanel exits={discovered} loading={false} error={null} connected now={Date.now()} onAct={vi.fn()} />);
    expect(within(screen.getByTestId('exit-claim')).getByTestId('exit-amount').textContent).toBe('10 ADA');
    expect(within(screen.getByTestId('exit-refund')).getByTestId('exit-amount').textContent)
      .toBe('2 ADA + 7 TOK · abababab…');
    expect(within(screen.getByTestId('exit-bad')).queryByTestId('exit-amount')).toBeNull();
    render(<HelpVaultPanel exits={discovered} status={status} connected now={Date.now()} onAct={vi.fn()} />);
    expect(within(screen.getByTestId('exit-accept')).getByTestId('exit-amount').textContent).toBe('3 deposits');
    expect(within(screen.getByTestId('exit-consolidate')).getByTestId('exit-amount').textContent).toBe('1 output');
  });
});

describe('entering exit mode for a named censored request', () => {
  it('acts with the request outpoint the user entered, and refuses a malformed one', () => {
    const onAct = vi.fn();
    render(<HelpVaultPanel exits={[]} status={status} connected now={Date.now()} onAct={onAct} />);
    const outpoint = screen.getByTestId('censored-request-outpoint');
    fireEvent.change(outpoint, { target: { value: 'nope' } });
    fireEvent.click(screen.getByTestId('censored-request-act'));
    expect(screen.getByTestId('censored-request').textContent).toMatch(/64 hex transaction id/);
    const request = `${'AB'.repeat(32)}#3`;
    fireEvent.change(outpoint, { target: { value: request } });
    fireEvent.click(screen.getByTestId('censored-request-act'));
    expect(onAct).toHaveBeenCalledTimes(1);
    expect(onAct.mock.calls[0][0]).toMatchObject({ kind: 'ENTER_EXIT_MODE',
      action: { kind: 'ENTER_EXIT_MODE', trigger: 'censored', request: request.toLowerCase() } });
  });

  it('keeps a satisfied censored trigger\'s request from status, one card per request (item 34)', () => {
    const a = `${'aa'.repeat(32)}#0`;
    const b = `${'bb'.repeat(32)}#1`;
    const fromStatus: StatusResponse = { mode: 'NORMAL', exitModeTriggers: [
      { name: 'stale', satisfied: false }, { name: 'censored', satisfied: true, request: a.toUpperCase() },
      { name: 'censored', satisfied: true, request: b },
      { name: 'censored', satisfied: false, request: `${'cc'.repeat(32)}#2` }] };
    const onAct = vi.fn();
    // Discovery already offers b's card: it is not offered again from status.
    const discoveredB = { id: `ENTER_EXIT_MODE:censored:${b}`, kind: 'ENTER_EXIT_MODE' as const,
      state: 'READY' as const, action: { kind: 'ENTER_EXIT_MODE' as const, trigger: 'censored', request: b } };
    render(<HelpVaultPanel exits={[discoveredB]} status={fromStatus} connected now={Date.now()} onAct={onAct} />);
    const card = screen.getByTestId(`exit-enter-censored-${a}`);
    expect(screen.queryByTestId(`exit-enter-censored-${b}`)).toBeNull();
    expect(screen.getByTestId(`exit-ENTER_EXIT_MODE:censored:${b}`)).toBeTruthy();
    expect(screen.queryByTestId('exit-enter-censored')).toBeNull();
    fireEvent.click(within(card).getByTestId('exit-act'));
    expect(onAct.mock.calls[0][0].action).toEqual({ kind: 'ENTER_EXIT_MODE', trigger: 'censored', request: a });
  });

  it('is not offered in exit mode', () => {
    render(<HelpVaultPanel exits={[]} status={{ mode: 'EXIT' }} connected now={Date.now()} onAct={vi.fn()} />);
    expect(screen.queryByTestId('censored-request')).toBeNull();
  });
});
