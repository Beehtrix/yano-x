/**
 * The ADR-066 client vectors: the one file the Java contracts' IssuerVectorsTest asserts, shared with the payments
 * client (ledgers/asset-payments/ledger/src/test/resources/asset-payments/issuer-vectors-v1.json).
 */
import raw from '../../../../ledgers/asset-payments/ledger/src/test/resources/asset-payments/issuer-vectors-v1.json'
  with { type: 'json' };
import type { AccountControlsView, Info, VaultControlsView } from '../lib/api';
import type { AccountKycView, KnownVerifiersPage } from '../lib/api';
import type { TestKey } from './testWallet';

export const V = raw as unknown as {
  domainId: string; vaultId: string; commandId: string; notAfterMs: number; reasonHash: string;
  wallets: (TestKey & { accountId: string })[]; authority: { threshold: number; keys: string[] };
  bodies: Record<'FREEZE_ACCOUNT' | 'UNFREEZE_ACCOUNT' | 'FORCED_TRANSFER' | 'FORCED_TRANSFER_SMALL' | 'ROTATE_ADMIN'
    | 'SET_ROLE' | 'SET_ROLE_CLEAR' | 'PAUSE_TRANSFERS' | 'RESUME_TRANSFERS' | 'SET_KYC_POLICY', string>;
  boundaries: Record<'forcedTransferZeroAmount' | 'notAfterLongMax' | 'notAfterTwoPow63' | 'kycPolicyDuplicateVerifier'
    | 'authorityDuplicateKey', { bodyHex: string; decodes: boolean }>;
  signed: { body: string; signatures: { coseSign1: string; coseKey: string }[]; message: string };
  forcedTransferRecord: string; issuerReceipt: string; issuerReceiptAccepted: string;
  kyc: { body: string; signature: { coseSign1: string; coseKey: string }; message: string; revocationBody: string };
  responses: {
    aliceAccountId: string; bobAccountId: string; info: Info; vaultControls: VaultControlsView;
    aliceControls: AccountControlsView; bobControls: AccountControlsView; aliceKyc: AccountKycView;
    bobKyc: AccountKycView; kycVerifiers: KnownVerifiersPage;
  };
};
