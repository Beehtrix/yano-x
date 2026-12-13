import { describe, expect, it } from 'vitest';
import { cbor } from '../test/cborenc';
import { base, enterprise, PAY_KEY, rewardAddr, STAKE_KEY, STRANGER_KEY, TX_A, WALLET_ADDR } from '../test/txfixture';
import { fromHex, toHex } from './hex';
import { allUtxos, COLLATERAL_AMOUNT_CBOR, collateralUtxos, readWalletView, type Cip30Api } from './wallet';

const utxoAt = (i: number) => toHex(cbor([[fromHex(TX_A), i], [WALLET_ADDR, 1_000_000]]));

function api(total: number, unpaged: number, paginates: boolean): Cip30Api {
  const all = Array.from({ length: total }, (_, i) => utxoAt(i));
  return {
    getUtxos: async (_amount, paginate) => {
      if (!paginate) return all.slice(0, unpaged);
      if (!paginates) throw new Error('pagination unsupported');
      return all.slice(paginate.page * paginate.limit, (paginate.page + 1) * paginate.limit);
    }
  } as Cip30Api;
}

describe('reading the wallet\'s UTxOs (A8)', () => {
  it('reads every page when the unpaged answer is truncated', async () => {
    expect(await allUtxos(api(120, 50, true))).toHaveLength(120);
  });

  it('falls back to the unpaged answer when the wallet does not paginate', async () => {
    expect(await allUtxos(api(30, 30, false))).toHaveLength(30);
  });
});

describe('collateral (CIP-30 getCollateral)', () => {
  it('asks with a CBOR-encoded 5 ADA, and again with no parameters if the wallet refuses that', async () => {
    expect(COLLATERAL_AMOUNT_CBOR).toBe(toHex(cbor(5_000_000)));
    const calls: unknown[] = [];
    const strict = { getCollateral: async (params?: { amount: string }) => {
      calls.push(params);
      if (params) throw new Error('unsupported');
      return [utxoAt(1)];
    } } as unknown as Cip30Api;
    expect(await collateralUtxos(strict)).toEqual([utxoAt(1)]);
    expect(calls).toEqual([{ amount: '1a004c4b40' }, undefined]);
  });
});

describe('the addresses sent to discovery', () => {
  it('include unused addresses and the addresses of the wallet\'s UTxOs', async () => {
    const fresh = base(PAY_KEY, STRANGER_KEY);
    const atUtxo = enterprise(PAY_KEY);
    const wallet = {
      getUtxos: async () => [toHex(cbor([[fromHex(TX_A), 0], [atUtxo, 1_000_000]]))],
      getCollateral: async () => [],
      getChangeAddress: async () => toHex(WALLET_ADDR),
      getUsedAddresses: async () => [toHex(WALLET_ADDR)],
      getUnusedAddresses: async () => [toHex(fresh)],
      getRewardAddresses: async () => [toHex(rewardAddr(STAKE_KEY))]
    } as unknown as Cip30Api;
    const view = await readWalletView(wallet);
    expect(view.addressHex).toEqual([WALLET_ADDR, fresh, rewardAddr(STAKE_KEY), atUtxo].map(toHex));
  });
});
