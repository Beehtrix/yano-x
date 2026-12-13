// @vitest-environment jsdom
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { Exit, ManifestResponse } from '../lib/api';
import { deploymentOf } from '../lib/deployment';
import { toHex } from '../lib/hex';
import { accountId, PAYMENT_KEY, STAKE_KEY } from '../lib/ids';
import { enterpriseAddress, smartWalletAddress } from '../lib/ownership';
import { manifest } from '../test/scenario';
import { accountOptions, ForcedPanel } from './ForcedPanel';

const KEY = 'ab'.repeat(28);
const DEPOSIT = 'da'.repeat(32);
const ADDRESS = toHex(enterpriseAddress(KEY, 0));

function releaseCard(requester: string, account = accountId(PAYMENT_KEY, KEY)): Exit {
  return { id: 'FORCED_RELEASE:ff#0', kind: 'FORCED_RELEASE', state: 'READY', signer: requester,
    amount: { unit: 'lovelace', quantity: '2000000', lovelace: '2000000' },
    action: { kind: 'FORCED_RELEASE', accountId: account, depositId: DEPOSIT, requesterKeyHash: requester } };
}

function panel(release: Exit, onAct = vi.fn()) {
  render(<ForcedPanel manifest={manifest() as unknown as ManifestResponse} deployment={deploymentOf(manifest())}
    keys={{ addresses: [ADDRESS], paymentKeys: [KEY], stakeKeys: [] }} extraAccountIds={[]} releases={[release]}
    burns={[]} now={Date.now()} onAct={onAct} />);
  return onAct;
}

afterEach(() => cleanup());

describe('the forced panel', () => {
  it('offers a discovered held deposit for a forced release, with the request the datum is checked against', () => {
    const onAct = panel(releaseCard(KEY));
    fireEvent.click(screen.getByTestId('exit-FORCED_RELEASE:ff#0').querySelector('[data-testid="exit-act"]')!);
    expect(onAct).toHaveBeenCalledWith({
      action: { kind: 'FORCED_RELEASE', accountId: accountId(PAYMENT_KEY, KEY), depositId: DEPOSIT,
        requesterKeyHash: KEY },
      request: { accountId: accountId(PAYMENT_KEY, KEY), vaultId: DEPOSIT, amount: null, requesterKeyHash: KEY,
        recipient: ADDRESS },
      title: 'Forced deposit release'
    });
  });

  it('does not take a card whose requester or account is not the wallet\'s', () => {
    const onAct = panel(releaseCard('cd'.repeat(28)));
    fireEvent.click(screen.getByTestId('exit-FORCED_RELEASE:ff#0').querySelector('[data-testid="exit-act"]')!);
    expect(screen.getByText(/not this wallet's/)).toBeTruthy();
    cleanup();
    const other = panel(releaseCard(KEY, 'ee'.repeat(28)));
    fireEvent.click(screen.getByTestId('exit-FORCED_RELEASE:ff#0').querySelector('[data-testid="exit-act"]')!);
    expect(screen.getByText(/account that is not this wallet's/)).toBeTruthy();
    expect(onAct).not.toHaveBeenCalled();
    expect(other).not.toHaveBeenCalled();
  });
});

describe('the forced request form binds the requester to the account (item 8)', () => {
  const OTHER = 'cd'.repeat(28);
  const STAKE = 'ef'.repeat(28);
  const PLB = 'f0'.repeat(28);
  const PLB_2 = 'f2'.repeat(28);
  const CIP113_VAULT = '9c'.repeat(32);
  const CIP113_VAULT_2 = '9d'.repeat(32);
  const CIP113_BARE = '9e'.repeat(32);
  // Two CIP-113 vaults on different PLBs; the builder's scalar names only the first.
  const withCip113 = { ...manifest(), vaults: [...manifest().vaults,
    ...[CIP113_VAULT, CIP113_VAULT_2, CIP113_BARE].map((vaultId) => ({ kind: 'CIP113', vaultId,
      unit: 'ab'.repeat(28) + '01' }))],
  programmableLogicBaseScriptHash: PLB,
  cip113Vaults: [{ vaultId: CIP113_VAULT, deployment: { plbHash: PLB } },
    { vaultId: CIP113_VAULT_2, deployment: { plbHash: PLB_2 } }] } as unknown as ManifestResponse;

  function form(extraAccountIds: string[] = [], onAct = vi.fn(), accounts = [] as { accountId: string;
    credentialKind: string; reason?: string }[]) {
    render(<ForcedPanel manifest={withCip113} deployment={deploymentOf(withCip113)} accounts={accounts}
      keys={{ addresses: [ADDRESS], paymentKeys: [KEY, OTHER], stakeKeys: [STAKE] }} extraAccountIds={extraAccountIds}
      burns={[]} now={Date.now()} onAct={onAct} />);
    return onAct;
  }

  const fill = (vault: string) => {
    fireEvent.change(screen.getByTestId('forced-vault'), { target: { value: vault } });
    fireEvent.change(screen.getByTestId('forced-amount'), { target: { value: '5' } });
  };

  it('requests with the key that owns the selected payment-key account, not the first key', () => {
    const onAct = form();
    fireEvent.change(screen.getByTestId('forced-account'), { target: { value: accountId(PAYMENT_KEY, OTHER) } });
    fill(DEPOSIT);
    fireEvent.click(screen.getByTestId('forced-submit'));
    expect(onAct.mock.calls[0][0].request).toMatchObject({ accountId: accountId(PAYMENT_KEY, OTHER),
      requesterKeyHash: OTHER });
    expect(onAct.mock.calls[0][0].action).toMatchObject({ requesterKeyHash: OTHER });
  });

  it('disables a stake-key account with discovery\'s reason', () => {
    const onAct = form([], vi.fn(), [{ accountId: accountId(STAKE_KEY, STAKE), credentialKind: 'STAKE_KEY',
      reason: 'funded at the stake key, which a wallet cannot hold' }]);
    fireEvent.change(screen.getByTestId('forced-account'), { target: { value: accountId(STAKE_KEY, STAKE) } });
    expect(screen.getByTestId('forced-submit').hasAttribute('disabled')).toBe(true);
    expect(screen.getByTestId('forced').textContent).toMatch(/which a wallet cannot hold/);
    expect(onAct).not.toHaveBeenCalled();
  });

  it('asks which payment key requests for an entered (rotated) account', () => {
    const rotated = '77'.repeat(28);
    const onAct = form([rotated]);
    fireEvent.change(screen.getByTestId('forced-account'), { target: { value: rotated } });
    fireEvent.change(screen.getByTestId('forced-requester'), { target: { value: OTHER } });
    fill(DEPOSIT);
    fireEvent.click(screen.getByTestId('forced-submit'));
    expect(onAct.mock.calls[0][0].request).toMatchObject({ accountId: rotated, requesterKeyHash: OTHER });
  });

  it('lets an entered account that is an old wallet key\'s account pick its current requester (item 27)', () => {
    // The account was KEY's and rotated to OTHER; both keys are still in the wallet.
    const rotated = accountId(PAYMENT_KEY, KEY);
    const options = accountOptions({ addresses: [ADDRESS], paymentKeys: [KEY, OTHER], stakeKeys: [] }, [rotated]);
    expect(options.filter((o) => o.id === rotated)).toEqual([expect.objectContaining({ kind: 'ENTERED', key: KEY })]);
    const onAct = form([rotated]);
    fireEvent.change(screen.getByTestId('forced-account'), { target: { value: rotated } });
    const picker = screen.getByTestId('forced-requester') as HTMLSelectElement;
    expect(picker.value).toBe(KEY);
    fireEvent.change(picker, { target: { value: OTHER } });
    fill(DEPOSIT);
    fireEvent.click(screen.getByTestId('forced-submit'));
    expect(onAct.mock.calls[0][0].request).toMatchObject({ accountId: rotated, requesterKeyHash: OTHER });
    expect(onAct.mock.calls[0][0].action).toMatchObject({ accountId: rotated, requesterKeyHash: OTHER });
  });

  it('treats an entered id that is a stake key\'s account as entered, not blocked (item 40)', () => {
    const rotated = accountId(STAKE_KEY, STAKE);
    const options = accountOptions({ addresses: [ADDRESS], paymentKeys: [KEY, OTHER], stakeKeys: [STAKE] }, [rotated]);
    expect(options.filter((o) => o.id === rotated)).toEqual([expect.objectContaining({ kind: 'ENTERED', key: null,
      blocked: null })]);
    const onAct = form([rotated]);
    fireEvent.change(screen.getByTestId('forced-account'), { target: { value: rotated } });
    const picker = screen.getByTestId('forced-requester') as HTMLSelectElement;
    expect(picker.value).toBe(KEY);
    fireEvent.change(picker, { target: { value: OTHER } });
    fill(DEPOSIT);
    expect(screen.getByTestId('forced-submit').hasAttribute('disabled')).toBe(false);
    fireEvent.click(screen.getByTestId('forced-submit'));
    expect(onAct.mock.calls[0][0].request).toMatchObject({ accountId: rotated, requesterKeyHash: OTHER });
  });

  it('releases a held deposit of an entered account with the requesting key chosen in the form (item 40)', () => {
    // The account was KEY's and rotated to OTHER; the card's requester is KEY, the key that derives the account.
    const rotated = accountId(PAYMENT_KEY, KEY);
    const onAct = vi.fn();
    render(<ForcedPanel manifest={withCip113} deployment={deploymentOf(withCip113)} extraAccountIds={[rotated]}
      keys={{ addresses: [ADDRESS], paymentKeys: [OTHER, KEY], stakeKeys: [STAKE] }} releases={[releaseCard(KEY)]}
      burns={[]} now={Date.now()} onAct={onAct} />);
    const act = () => fireEvent.click(screen.getByTestId('exit-FORCED_RELEASE:ff#0')
      .querySelector('[data-testid="exit-act"]')!);
    // Another account is selected: the page selects this one and asks for its requesting key first.
    expect((screen.getByTestId('forced-account') as HTMLSelectElement).value).toBe(accountId(PAYMENT_KEY, OTHER));
    act();
    expect(onAct).not.toHaveBeenCalled();
    expect(screen.getByText(/entered by id: choose its requesting key above, then press Request again/)).toBeTruthy();
    expect((screen.getByTestId('forced-account') as HTMLSelectElement).value).toBe(rotated);
    fireEvent.change(screen.getByTestId('forced-requester'), { target: { value: OTHER } });
    act();
    expect(onAct).toHaveBeenCalledWith({
      action: { kind: 'FORCED_RELEASE', accountId: rotated, depositId: DEPOSIT, requesterKeyHash: OTHER },
      request: { accountId: rotated, vaultId: DEPOSIT, amount: null, requesterKeyHash: OTHER,
        recipient: toHex(enterpriseAddress(OTHER, 0)) },
      title: 'Forced deposit release'
    });
  });

  it('pays a CIP-113 withdrawal to the requester\'s smart wallet and hides "Pay to"', () => {
    const onAct = form();
    fill(CIP113_VAULT);
    expect(screen.queryByTestId('forced-recipient')).toBeNull();
    expect(screen.getByTestId('forced-smart-wallet')).toBeTruthy();
    fireEvent.click(screen.getByTestId('forced-submit'));
    const recipient = toHex(smartWalletAddress(PLB, KEY, 0));
    expect(onAct.mock.calls[0][0].request).toMatchObject({ recipient, requesterKeyHash: KEY, amount: 5n });
    expect(onAct.mock.calls[0][0].action).toMatchObject({ recipient });
  });

  it('pays a second CIP-113 vault\'s withdrawal under that vault\'s own PLB (item 25)', () => {
    const onAct = form();
    fill(CIP113_VAULT_2);
    fireEvent.click(screen.getByTestId('forced-submit'));
    const recipient = toHex(smartWalletAddress(PLB_2, KEY, 0));
    expect(onAct.mock.calls[0][0].request).toMatchObject({ recipient, vaultId: CIP113_VAULT_2 });
  });

  it('refuses a CIP-113 withdrawal from a vault the pinned manifest gives no PLB', () => {
    const onAct = form();
    fill(CIP113_BARE);
    fireEvent.click(screen.getByTestId('forced-submit'));
    expect(screen.getByText(/names no programmable logic base/)).toBeTruthy();
    expect(onAct).not.toHaveBeenCalled();
  });
});
