import { describe, expect, it } from 'vitest';
import { addressToBech32 } from './bech32';
import { canonicalJson, deploymentOf, manifestPin, pinnedView, slotAt, timeOfSlot, type Manifest } from './deployment';
import { toHex } from './hex';
import { enterprise, rewardAddr } from '../test/txfixture';

describe('reading the deployment manifest', () => {
  const vault = enterprise('dd'.repeat(28), 0, true);
  const anchor = enterprise('a0'.repeat(28), 0, true);
  const manifest = {
    format: 'yano-x-exit-manifest/v1', networkId: 0, chainId: 'gw-1',
    slotConfig: { zeroTimeMs: 1_000, zeroSlot: 10, slotLengthMs: 1_000 },
    forcedInbox: { policyId: 'EE'.repeat(28), address: toHex(enterprise('ef'.repeat(28), 0, true)) },
    anchor: { address: toHex(anchor) },
    vaults: [{ kind: 'DEDICATED', address: addressToBech32(vault), shardAddress: toHex(enterprise('de'.repeat(28), 0,
      true)), changeAddress: toHex(enterprise('cc'.repeat(28))) },
    { kind: 'OPEN', address: toHex(enterprise('d0'.repeat(28), 1, true)), exitDelegateHash: 'd1'.repeat(28) }],
    cip113: { withdrawalScriptHashes: ['d2'.repeat(28)],
      scriptAddresses: [toHex(enterprise('d3'.repeat(28), 0, true))] },
    // The builder's scalar (the first vault's PLB) is not read: each CIP-113 vault names its own.
    programmableLogicBaseScriptHash: 'f0'.repeat(28),
    cip113Vaults: [{ vaultId: '9C'.repeat(32), deployment: { plbHash: 'f0'.repeat(28) } },
      { vaultId: '9d'.repeat(32), deployment: { plbHash: 'F2'.repeat(28) } }]
  };

  it('collects script addresses, withdrawal credentials, the inbox and the smart-wallet credential', () => {
    const d = deploymentOf(manifest);
    expect(d.networkId).toBe(0);
    expect(d.inboxPolicyId).toBe('ee'.repeat(28));
    expect([...d.scriptAddresses].sort()).toEqual([toHex(vault), toHex(enterprise('de'.repeat(28), 0, true)),
      toHex(enterprise('ef'.repeat(28), 0, true)), toHex(enterprise('d3'.repeat(28), 0, true))].sort());
    expect([...d.withdrawalScriptHashes].sort()).toEqual(['d1'.repeat(28), 'd2'.repeat(28)]);
    expect(d.plbByVault).toEqual(new Map([['9c'.repeat(32), 'f0'.repeat(28)], ['9d'.repeat(32), 'f2'.repeat(28)]]));
    expect(d.plbScriptHashes).toEqual(new Set(['f0'.repeat(28), 'f2'.repeat(28)]));
    // A key address, the anchor and an address on another network are never allow-listed outputs.
    expect(d.scriptAddresses.has(toHex(anchor))).toBe(false);
    expect(d.scriptAddresses.has(toHex(rewardAddr('d1'.repeat(28), true)))).toBe(false);
  });

  it('reads no PLB from the scalar, and none for a vault named twice with different PLBs (item 25)', () => {
    expect(deploymentOf({ networkId: 0, programmableLogicBaseScriptHash: 'f0'.repeat(28) }).plbScriptHashes.size)
      .toBe(0);
    const twice = deploymentOf({ networkId: 0, cip113Vaults: [
      { vaultId: '9c'.repeat(32), deployment: { plbHash: 'f0'.repeat(28) } },
      { vaultId: '9c'.repeat(32), deployment: { plbHash: 'f2'.repeat(28) } }] });
    expect(twice.plbByVault.has('9c'.repeat(32))).toBe(false);
  });

  it('converts slots and times with the Shelley-era linear rule', () => {
    const config = deploymentOf(manifest).slotConfig!;
    expect(slotAt(config, 11_000)).toBe(20n);
    expect(timeOfSlot(config, 20n)).toBe(11_000);
  });

  it('refuses a manifest without a network id', () => {
    expect(() => deploymentOf({ chainId: 'x' })).toThrow(/network id/);
  });
});

describe('the manifest pin', () => {
  const served = { format: 'yano-x-exit-manifest/v1', networkId: 0, chainId: 'gw-1',
    vaults: [{ kind: 'DEDICATED', vaultId: '11'.repeat(32) }], programmableLogicBaseScriptHash: 'f0'.repeat(28) };

  it('is the sha256 of canonical JSON, independent of key order and of l1, builderVersion and nodes', () => {
    const reordered = { programmableLogicBaseScriptHash: 'f0'.repeat(28), vaults: [{ vaultId: '11'.repeat(32),
      kind: 'DEDICATED' }], chainId: 'gw-1', networkId: 0, format: 'yano-x-exit-manifest/v1',
    l1: { tipSlot: 9 }, builderVersion: '2', nodes: ['http://n'] };
    expect(manifestPin(served)).toMatch(/^[0-9a-f]{64}$/);
    expect(manifestPin(reordered)).toBe(manifestPin(served));
    expect(canonicalJson({ b: [1, { d: null, c: 'x' }], a: true })).toBe('{"a":true,"b":[1,{"c":"x","d":null}]}');
  });

  it('ignores l1, nodes and builderVersion for both the pin and the deployment (they are never searched)', () => {
    const full = { ...served, forcedInbox: { policyId: 'ee'.repeat(28), address: toHex(enterprise('ef'.repeat(28), 0,
      true)) } };
    const extraAddress = toHex(enterprise('99'.repeat(28), 0, true));
    const smuggled = { ...full, builderVersion: '9',
      l1: { networkId: 0, tipSlot: 9, extraAddress, programmableLogicBaseScriptHash: 'f9'.repeat(28),
        withdrawalScriptHashes: ['98'.repeat(28)] },
      nodes: [{ address: extraAddress, programmableLogicBaseScriptHash: 'f8'.repeat(28), exitDelegateHash:
        '97'.repeat(28) }] };
    expect(manifestPin(smuggled)).toBe(manifestPin(full));
    expect(deploymentOf(smuggled)).toEqual(deploymentOf(full));
    expect(deploymentOf(smuggled).scriptAddresses.has(extraAddress)).toBe(false);
    expect(pinnedView(smuggled)).toEqual(full);
  });

  it('hashes a "__proto__" key as an own field and never reads through it (item 37)', () => {
    const plain = { networkId: 0, chainId: 'gw-1' };
    const parsed = JSON.parse(`{"__proto__":{"cip113Vaults":[{"vaultId":"${'9c'.repeat(32)}",`
      + `"deployment":{"plbHash":"${'f0'.repeat(28)}"}}],"networkId":1},"networkId":0,"chainId":"gw-1"}`) as Manifest;
    expect(Object.getPrototypeOf(pinnedView(parsed))).toBe(Object.prototype);
    expect(manifestPin(parsed)).not.toBe(manifestPin(plain));
    const d = deploymentOf(parsed);
    expect(d.networkId).toBe(0);
    expect(d.plbScriptHashes.size).toBe(0);
    expect(d.plbByVault.size).toBe(0);
  });

  it('changes with anything else the manifest decides', () => {
    expect(manifestPin({ ...served, programmableLogicBaseScriptHash: 'f1'.repeat(28) })).not.toBe(manifestPin(served));
    expect(manifestPin({ ...served, vaults: [] })).not.toBe(manifestPin(served));
  });
});
