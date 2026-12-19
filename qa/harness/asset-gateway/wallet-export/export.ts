// ADR-059 M4a criterion 15 (QA only): the payments client's own proof saving, run headless. It calls the same code the
// "Exit proofs" panel runs after each anchored root (buildSavedProofs over apiSources) and writes the set its Export
// button downloads: the exit app's snapshot file (version 1, ANCHORED), public data only.
//
//   node export.mjs <nodeApiV1> <chainId> <l1ApiV1> <accountIdHex> <keyHashHex> <outFile>
//
// Bundle with the payments client's esbuild (build-export.sh); nothing is fetched from the network.
import { writeFileSync } from 'node:fs';
import { PaymentsApi } from '../../../../examples/payments-client/src/lib/api';
import { apiSources, buildSavedProofs } from '../../../../examples/payments-client/src/lib/proofsave';

const [node, chainId, l1, accountId, keyHash, out] = process.argv.slice(2);
if (!out) {
  console.error('usage: export.mjs <nodeApiV1> <chainId> <l1ApiV1> <accountIdHex> <keyHashHex> <outFile>');
  process.exit(2);
}
const api = new PaymentsApi(node.replace(/\/$/, ''), chainId);
const info = await api.info();
const saved = await buildSavedProofs(info, { accountId, keyHashes: [keyHash] }, apiSources(api, info, l1), {});
if (!saved) {
  console.error('no anchored root to save under yet');
  process.exit(1);
}
writeFileSync(out, JSON.stringify(saved, null, 2));
console.log(JSON.stringify({ file: out, height: saved.height, stateRoot: saved.stateRoot, frozen: saved.frozen,
  complete: saved.complete, proofs: Object.keys(saved.proofs).length, claims: Object.keys(saved.claims).length,
  notes: (saved as unknown as { notes?: string[] }).notes ?? [] }));
