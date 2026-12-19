/**
 * Rules of the transaction check kept apart for size: required signers bound to the kind (6), the output allow-list
 * (9), the body allow-list (10, A4, A6), the forced request (11, A1) and the input rule (12). See txcheck.ts.
 */
import { parseAddress } from './address';
import { mapEntrySpans } from './cbor';
import { timeOfSlot, type Deployment } from './deployment';
import { toHex } from './hex';
import type { Ownership } from './ownership';
import { matchForcedDatum } from './plutus';
import type { ActionKind, CheckContext, CheckedOutput, Limits } from './txcheck';
import { sortedInputs, sourceOutput, SPEND, type DecodedTx, type SourceTx, type TxBody } from './txdecode';
import { LOVELACE, lovelaceOf } from './value';

/** Kinds whose support builder sets no required signer: anyone may run them, the wallet only funds the fee. */
const NO_SIGNER: ReadonlySet<ActionKind> = new Set<ActionKind>(['EXIT_CLAIM', 'ACCEPT_PROVED', 'CONSOLIDATE',
  'ENTER_EXIT_MODE', 'FORCED_BURN']);
/** Kinds the holder (BALANCE_EXIT) or the deposit's refund key (REFUND_*) authorises: at most one wallet key. */
const ONE_SIGNER: ReadonlySet<ActionKind> = new Set<ActionKind>(['BALANCE_EXIT', 'REFUND_RELEASED',
  'REFUND_UNCREDITED', 'REFUND_ABSENT']);

/**
 * Rule 6 (A7): the required signers a kind needs, and only those. A signature is an authorisation the scripts act on
 * (a holder-signed balance exit, a refund, a forced request), so a card of one kind must never return a transaction
 * that asks the wallet for another kind's signature.
 */
export function checkSigners(body: TxBody, own: Ownership, context: CheckContext): string[] {
  const signers = body.requiredSigners;
  const problems: string[] = [];
  const unique = new Set(signers);
  if (unique.size !== signers.length) problems.push('a required signer is listed twice');
  if (NO_SIGNER.has(context.kind)) {
    if (signers.length) problems.push(`a ${context.kind} needs no signature, but it asks for ${signers.length}`);
  } else if (ONE_SIGNER.has(context.kind)) {
    if (signers.length > 1) problems.push(`a ${context.kind} needs at most one key, but it asks for ${signers.length}`);
    for (const s of signers) {
      if (!own.paymentKeys.has(s) && !own.stakeKeys.has(s)) {
        problems.push(`required signer ${s} is not this wallet's key`);
      }
    }
  } else {
    const requester = context.request?.requesterKeyHash?.toLowerCase() ?? null;
    if (!requester) problems.push('this page has no requester to compare the signer with');
    else if (!own.paymentKeys.has(requester)) {
      problems.push(`the requester ${requester} is not this wallet's payment key`);
    }
    if (signers.length !== 1 || signers[0] !== requester) {
      problems.push(`a forced request is signed by exactly its requester, but it asks for ${signers.length
        ? signers.join(', ') : 'no signer'}`);
    }
  }
  return problems;
}

/**
 * Rule 9 (A3): every output pays a wallet key address, a manifest script address, or (only output 0 of a payout
 * kind) the wallet's CIP-113 smart wallet. A forced request pays only its one inbox output and wallet key addresses.
 */
export function checkOutputs(outputs: CheckedOutput[], own: Ownership, context: CheckContext): string[] {
  const problems: string[] = [];
  for (const out of outputs) {
    if (out.owner !== 'other') continue;
    problems.push(own.isSmartWallet(out.address)
      ? `output ${out.index} pays a smart-wallet address; only a payout's output 0 may`
      : `output ${out.index} pays an address that is neither yours nor a deployment script`);
  }
  if (context.kind === 'FORCED_WITHDRAW' || context.kind === 'FORCED_RELEASE') {
    const inbox = context.deployment.inboxAddress;
    const scripts = outputs.filter((out) => out.owner === 'script');
    for (const out of scripts) {
      if (toHex(out.address) !== inbox) problems.push(`output ${out.index} pays a script other than the inbox`);
    }
    if (scripts.filter((out) => toHex(out.address) === inbox).length > 1) {
      problems.push('a forced request pays the inbox once');
    }
  }
  return problems;
}

/**
 * Item 36: an address whose stake credential is one of the wallet's keys, such as a CIP-113 smart wallet under any
 * programmable logic base. The keys come from the wallet, not the manifest, so this holds without a pin, when the
 * builder chooses the script list.
 */
function stakedToWallet(address: Uint8Array, own: Ownership): boolean {
  try {
    const stake = parseAddress(address).stake;
    return stake?.kind === 'key' && (own.paymentKeys.has(stake.hash) || own.stakeKeys.has(stake.hash));
  } catch {
    return false;
  }
}

/**
 * Rule 12 (items 22, 23): every input the wallet did not report is a UTxO at a pinned deployment script address, and
 * that is proved here, not taken from the builder. The body commits only to outpoints, so each such input is resolved
 * from the bytes of the transaction that created it ({@code inputTxs}): the blake2b-256 of that transaction's body must
 * be the input's tx id, and its output at the input's index must pay an address in {@code deployment.scriptAddresses}.
 * A UTxO at one of the wallet's keys that the wallet did not list (this app pays burn refunds and releases to the key's
 * enterprise address) is therefore refused, and so is the user's own CIP-113 smart wallet, which is not a manifest
 * script address: their value would otherwise move outside rule 1 under the wallet's signature. An input at an
 * address staked to one of the wallet's keys is refused even when the manifest lists it (item 36: without a pin the
 * builder chooses that list). A source output this page cannot decode refuses only an input that spends it (item 38).
 * Each such input also carries a spend redeemer at its index in the ledger's sorted input order. A forced request
 * (FORCED_WITHDRAW, FORCED_RELEASE) spends only wallet funding, so it may spend no input the wallet did not report.
 *
 * An input whose creating transaction did not come with the build (the builder's L1 API does not serve
 * {@code txs/{h}/cbor}: a Yano node's REST API, a Yaci Store with CBOR saving off) is not refused: it is returned in
 * {@code unverified}, and the page shows a warning the user must accept before signing. Every other check still
 * applies to it (a spend redeemer, which the ledger refuses on a key-locked input; never a forced request).
 */
export function checkInputs(decoded: DecodedTx, own: Ownership, deployment: Deployment, kind: ActionKind,
                            inputTxs: readonly string[]): { problems: string[]; unverified: string[] } {
  const problems: string[] = [];
  const unverified: string[] = [];
  const sources = new Map<string, SourceTx>();
  inputTxs.forEach((hex, i) => {
    try {
      const source = sourceOutput(hex);
      sources.set(source.txId, source);
    } catch (error) {
      problems.push(`source transaction ${i} cannot be read (${error instanceof Error ? error.message : error})`);
    }
  });
  const spends = new Set(decoded.redeemers.filter((r) => r.tag === SPEND).map((r) => r.index));
  const forced = kind === 'FORCED_WITHDRAW' || kind === 'FORCED_RELEASE';
  sortedInputs(decoded.body.inputs).forEach((input, index) => {
    if (own.utxos.has(input)) return;
    if (forced) {
      problems.push(`input ${input} is not one of your wallet's UTxOs; a forced request spends only your wallet's`);
      return;
    }
    const [txId, ix] = input.split('#');
    const source = sources.get(txId);
    const spent = source?.outputs[Number(ix)];
    if (!source) {
      unverified.push(input);
    } else if (spent === undefined) {
      problems.push(`input ${input} is not one of your wallet's UTxOs, and its source transaction has no output ${ix}`);
    } else if (spent === null) {
      problems.push(`input ${input} is not one of your wallet's UTxOs, and its source output cannot be read`);
    } else {
      if (!deployment.scriptAddresses.has(toHex(spent.address))) {
        problems.push(`input ${input} is at ${toHex(spent.address)}, which is neither one of your wallet's UTxOs nor `
          + 'a deployment script address');
      }
      if (stakedToWallet(spent.address, own)) {
        problems.push(`input ${input} is at an address staked to your key (your smart wallet); this page never `
          + 'spends it');
      }
    }
    if (!spends.has(index)) problems.push(`input ${input} is not one of your wallet's UTxOs and has no spend redeemer`);
  });
  return { problems, unverified };
}

const FIELD_NAMES: Record<string, string> = {
  4: 'certificates', 6: 'protocol updates', 7: 'an auxiliary data hash', 19: 'votes', 20: 'proposals',
  21: 'a treasury value', 22: 'a treasury donation'
};

/** Body keys a user transaction may carry (A4). */
const ALLOWED_KEYS = new Set([0, 1, 2, 3, 5, 8, 9, 11, 13, 14, 15, 16, 17, 18].map(String));

export function checkBody(decoded: DecodedTx, deployment: Deployment): string[] {
  const problems: string[] = [];
  const body = decoded.body;
  const present: string[] = [...body.unknownKeys];
  if (body.certificates > 0) present.push('4');
  if (body.auxiliaryDataHash !== null) present.push('7');
  if (body.votingProcedures) present.push('19');
  if (body.proposalProcedures) present.push('20');
  if (body.treasury !== null) present.push('21');
  if (body.donation !== null) present.push('22');
  for (const key of present) {
    if (!ALLOWED_KEYS.has(key)) problems.push(`it carries ${FIELD_NAMES[key] ?? `body field ${key}`}`);
  }
  for (const withdrawal of body.withdrawals) {
    let hash: string | null = null;
    try {
      const view = parseAddress(withdrawal.rewardAddress);
      hash = view.payment === null && view.stake?.kind === 'script' ? view.stake.hash : null;
    } catch {
      hash = null;
    }
    if (!hash || !deployment.withdrawalScriptHashes.has(hash)) {
      problems.push(`it withdraws from reward account ${toHex(withdrawal.rewardAddress)}, which is not a deployment `
        + 'script');
    }
  }
  if (!decoded.isValid) problems.push('it is marked invalid (it would only take collateral)');
  if (decoded.auxiliaryData) problems.push('it carries auxiliary data');
  let witnessKeys: number[] = [];
  try {
    witnessKeys = mapEntrySpans(decoded.witnessSetBytes).entries
      .map(({ key }) => (key.kind === 'uint' ? Number(key.value) : -1));
  } catch {
    problems.push('the builder\'s witness set is not a definite map, so signatures cannot be added to it');
  }
  for (const key of witnessKeys) {
    if (key === 0 || key === 1 || key === 2) {
      problems.push(`the builder's witness set already has ${['key signatures', 'native scripts',
        'bootstrap signatures'][key]}`);
    }
  }
  const seen = new Set<string>();
  for (const input of body.inputs) {
    if (seen.has(input)) problems.push(`it spends ${input} twice`);
    seen.add(input);
  }
  return problems;
}

/**
 * A1: exactly one output carries inbox tokens; it is at the inbox address, carries exactly one inbox token and the
 * datum rebuilt from what the user entered, with postedAtMs inside the validity window, and at most the deposit cap.
 */
export function checkRequest(body: TxBody, outputs: CheckedOutput[], context: CheckContext, limits: Limits):
  { problems: string[]; deposit: bigint } {
  const problems: string[] = [];
  const { deployment, request } = context;
  const policy = deployment.inboxPolicyId;
  if (!policy || !deployment.inboxAddress) {
    return { problems: ['the deployment pins no forced inbox policy and address'], deposit: 0n };
  }
  const carriers = outputs.filter((out) => [...out.value.keys()].some((unit) => unit !== LOVELACE
    && unit.startsWith(policy)));
  if (carriers.length !== 1) {
    return { problems: [`${carriers.length} outputs carry inbox tokens; a request has exactly one`], deposit: 0n };
  }
  const inbox = carriers[0];
  const deposit = lovelaceOf(inbox.value);
  if (toHex(inbox.address) !== deployment.inboxAddress) problems.push('the request output is not at the inbox address');
  const tokens = [...inbox.value.entries()].filter(([unit]) => unit.startsWith(policy));
  if (tokens.length !== 1 || tokens[0][1] !== 1n) problems.push('the request output does not carry exactly one token');
  if (deposit > limits.maxRequestDepositLovelace) {
    problems.push(`the request locks ${deposit} lovelace, above the cap of ${limits.maxRequestDepositLovelace}`);
  }
  const datum = body.outputs[inbox.index].datum;
  if (!request) {
    problems.push('this page has no request to compare the datum with');
  } else if (!datum || datum.kind !== 'inline') {
    problems.push('the request output has no inline datum');
  } else {
    const match = matchForcedDatum(datum.bytes, request);
    if (typeof match === 'string') {
      problems.push(match);
    } else if (!deployment.slotConfig || body.ttl === null) {
      problems.push('the posting time cannot be checked without the slot configuration and a TTL');
    } else {
      const from = body.validityStart === null ? -Infinity : timeOfSlot(deployment.slotConfig, body.validityStart);
      const to = timeOfSlot(deployment.slotConfig, body.ttl);
      const posted = Number(match.postedAtMs);
      if (posted < from || posted > to) problems.push(`the request's posting time ${posted} is outside the validity `
        + `window ${from}..${to}`);
    }
  }
  return { problems, deposit };
}
