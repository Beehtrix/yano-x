/**
 * The ADR-059 D14 receipt outcome-proof vectors, the one file the Java ReceiptProofVectorsTest asserts
 * (ledgers/asset-payments/ledger/src/test/resources/asset-payments/receipt-proof-vectors-v1.json): real receipts
 * route answers proved under a real MPF trie, the NOT_INDEXED answer, one mutation per bound field with the Java
 * verifier's verdict, and a record whose inner intent id differs from its lookup key.
 */
import raw from '../../../../ledgers/asset-payments/ledger/src/test/resources/asset-payments/receipt-proof-vectors-v1.json'
  with { type: 'json' };
import type { ReceiptView } from '../lib/api';
import type { Expected, OutcomeProofView } from '../lib/outcomes';

export interface VerifiedReceipt {
  intentId: string; accountId: string; action: string; assetUnit: string | null; amount: string;
  outcome: 'ACCEPTED' | 'REJECTED'; reason: string; height: number;
}

export const RECEIPT_VECTORS = raw as unknown as {
  profile: string; chainId: string; source: string; trustedRoot: string; rootHeight: number; anchorTx: string;
  receipts: { intentId: string; response: ReceiptView; receipt: VerifiedReceipt; bodyHex: string }[];
  notIndexed: ReceiptView;
  mutations: { name: string; proof: OutcomeProofView; expected: Expected; trustedRoot: string; valid: boolean;
    reason: string }[];
  innerMismatch: { intentId: string; trustedRoot: string; proof: OutcomeProofView; genericValid: boolean;
    bodyIntentId: string };
  receiptBodies: { name: string; bodyHex: string; valid: boolean }[];
  boundaries: {
    outcomes: { name: string; proof: OutcomeProofView; lookupKeyHex: string; trustedRoot: string; valid: boolean;
      reason: string }[];
    mpf: { name: string; rootHex: string; keyHex: string; valueHex: string | null; wireHex: string; valid: boolean }[];
  };
  mpf: { root: string; cases: { name: string; rootHex: string; keyHex: string; valueHex: string | null; wireHex: string;
    valid: boolean }[] };
};
