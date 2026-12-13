/**
 * The exit app's wallet-export scenario (examples/exit-app/builder/src/test/resources/wallet-export-scenario-v1.json,
 * written and asserted by WalletExportScenarioTest): Java key derivations (standalone and composite), and an anchored
 * open-vault world with every state proof, whose expectedKeys (FrozenSnapshotPlan plus the domain status and the
 * holder's forced request) drive the exit builder's discovery with no node.
 */
import raw from '../../../exit-app/builder/src/test/resources/wallet-export-scenario-v1.json' with { type: 'json' };
import type { ProofEnvelope, VaultOutput } from '../lib/proofsave';

export interface KeyVector {
  layout: string; kind: string; keyHex: string; vaultId?: string; accountId?: string; claimId?: string;
  sequence?: number; requestId?: string; scope?: string; txId?: string; index?: number; units?: string[];
}

export const WALLET_SCENARIO = raw as unknown as {
  keyVectors: KeyVector[];
  scenario: {
    chainId: string; componentId: string | null; domainId: string; openVaultId: string;
    anchor: { height: number; stateRoot: string };
    holder: { keyHash: string; accountId: string };
    vaults: { vaultId: string; kind: 'LANE' | 'DEDICATED'; address: string; asset: { unit: string } }[];
    openVault: { openVaultId: string; address: string };
    forcedInbox: { address: string; policyId: string };
    balances: { vaultId: string; available: string; minAdaCredit: string; reserved: string; reservedMinAda: string }[];
    reservedClaims: Record<string, { unit: string; recipientHex: string; vaultId: string }>;
    outputs: Record<string, (VaultOutput & { lovelace?: string })[]>;
    proofs: Record<string, ProofEnvelope>;
    expectedKeys: string[];
    outpoints: Record<string, string>;
  };
};
