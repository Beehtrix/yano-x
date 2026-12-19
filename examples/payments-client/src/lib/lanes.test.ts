import { describe, expect, it } from 'vitest';
import { HELD_NEWT, HELD_UNLISTED, NEWT, NEWT_LANE_ID, OPEN_DOMAIN_ID, OPEN_VAULT_ID } from '../test/fixtures';
import { fromHex } from './hex';
import {
  assetNameText, depositId, laneId, laneIdMismatch, openVaultId, payableRefundAddress, unitOf, vaultId
} from './lanes';

describe('ADR-065 D2 identifiers', () => {
  it('match the Java GatewayIds values pinned by the domain API test (and computed with Python hashlib)', () => {
    expect(laneId(OPEN_DOMAIN_ID, { policyId: 'e1'.repeat(28), assetName: '4e455754' })).toBe(NEWT_LANE_ID);
    expect(openVaultId(OPEN_DOMAIN_ID)).toBe(OPEN_VAULT_ID);
    // The unlisted fixture's lane id, computed with Python hashlib.
    expect(laneId(OPEN_DOMAIN_ID, HELD_UNLISTED.asset)).toBe(HELD_UNLISTED.laneId);
  });

  it('never gives a lane the id of the same asset\'s dedicated vault', () => {
    const asset = { policyId: 'e1'.repeat(28), assetName: '4e455754' };
    expect(vaultId(OPEN_DOMAIN_ID, asset, 0)).not.toBe(laneId(OPEN_DOMAIN_ID, asset));
    expect(() => laneId(OPEN_DOMAIN_ID, { policyId: '', assetName: '' })).toThrow(/native asset/);
  });

  it('flags a lane whose id is not laneId(domain, asset)', () => {
    expect(laneIdMismatch(OPEN_DOMAIN_ID, NEWT)).toBe(false);
    expect(laneIdMismatch(OPEN_DOMAIN_ID, { ...NEWT, vaultId: 'ab'.repeat(32) })).toBe(true);
    expect(laneIdMismatch(undefined, { ...NEWT, vaultId: 'ab'.repeat(32) })).toBe(false);
    expect(laneIdMismatch(OPEN_DOMAIN_ID, { ...NEWT, kind: 'DEDICATED', vaultId: 'ab'.repeat(32) })).toBe(false);
  });

  it('names units and printable asset names', () => {
    expect(unitOf({ policyId: '', assetName: '' })).toBe('lovelace');
    expect(unitOf({ policyId: 'e1'.repeat(28), assetName: '4e' })).toBe('e1'.repeat(28) + '4e');
    expect(assetNameText('4e455754')).toBe('NEWT');
    expect(assetNameText('00ff')).toBeNull();
    expect(assetNameText('')).toBeNull();
  });

  it('computes DepositId as the Java GatewayIds.depositId (pinned there, and with Python hashlib)', () => {
    expect(depositId(NEWT_LANE_ID, 'c1'.repeat(32), 0))
      .toBe('28dead2decba739cde9236004855df5f7672bec71d82f2e998985d65dc53e851');
    expect(depositId(HELD_NEWT.laneId, HELD_NEWT.deposit!.txId!, HELD_NEWT.deposit!.outputIndex!))
      .toBe(HELD_NEWT.depositId);
    expect(depositId(HELD_UNLISTED.laneId, 'c1'.repeat(32), 1)).toBe(HELD_UNLISTED.depositId);
    expect(() => depositId(NEWT_LANE_ID, 'c1'.repeat(32), -1)).toThrow();
  });

  it('accepts only refund addresses the open vault can pay, as CardanoAddresses.payableRefundAddress', () => {
    const open = '0f'.repeat(28);
    const key = '11'.repeat(28);
    expect(payableRefundAddress(fromHex('60' + key), 0, open)).toBe(true);
    expect(payableRefundAddress(fromHex('00' + key + key), 0, open)).toBe(true);
    expect(payableRefundAddress(fromHex('61' + key), 0, open)).toBe(false); // another network
    expect(payableRefundAddress(fromHex('e0' + key), 0, open)).toBe(false); // a reward address
    expect(payableRefundAddress(fromHex('70' + open), 0, open)).toBe(false); // the open vault's own credential
    expect(payableRefundAddress(fromHex('70' + key), 0, open)).toBe(true); // another script
    expect(payableRefundAddress(fromHex('60' + key + '00'), 0, open)).toBe(false); // trailing bytes
    expect(payableRefundAddress(fromHex('40' + key + '010203'), 0, open)).toBe(true); // a canonical pointer
    expect(payableRefundAddress(fromHex('40' + key + '80010203'), 0, open)).toBe(false); // a padded natural
    expect(payableRefundAddress(fromHex('40' + key + '0102'), 0, open)).toBe(false); // a missing natural
    expect(payableRefundAddress(fromHex('40' + key + '9080808000' + '0203'), 0, open)).toBe(false); // slot >= 2^32
    expect(payableRefundAddress(fromHex('40' + key + '01' + '848000' + '03'), 0, open)).toBe(false); // index >= 2^16
  });
});
